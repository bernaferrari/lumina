//! Owned folder uploads: credit, child file transfers and the upload body.

use super::*;

pub(super) struct UploadSource {
    pub(super) reader: FolderSourceFile,
    pub(super) chunks: FileChunker,
}
pub(super) async fn receive_credit(
    job: &FolderJob,
    queue: &mut mpsc::Receiver<ControlMessage>,
    id: &str,
    credit: &mut FileTransferCredit,
    completed: u64,
    name: &str,
    total: u64,
) -> Result<FileTransferResponse, JobError> {
    loop {
        let end = credit.last_progress() + FOLDER_WAIT;
        let remaining = end
            .checked_duration_since(Instant::now())
            .ok_or(JobError::Failed(Failure::TimedOut))?;
        let message = next(job, queue, false, remaining).await?;
        if message.kind != MSG_FILE_ACK {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        let response = message
            .parse_file_transfer_response()
            .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
        if response.transfer_id != id {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        if !credit.acknowledge(&response) {
            continue;
        }
        if let Some(files) = job.files.upgrade() {
            files.folder_progress(&job.task, name, completed + response.bytes_received, total);
        }
        return match response.state {
            WireState::Failed => Err(JobError::Failed(
                response
                    .error
                    .map(Failure::from)
                    .unwrap_or(Failure::InvalidResponse),
            )),
            WireState::Cancelled => Err(JobError::Failed(Failure::Incomplete)),
            _ => Ok(response),
        };
    }
}
pub(super) async fn upload_child(
    job: &Arc<FolderJob>,
    queue: &mut mpsc::Receiver<ControlMessage>,
    sender: &FileControlSender,
    plan: Arc<FolderDownloadPlan>,
    group_id: &str,
    entry: &FolderEntry,
    completed: u64,
) -> Result<(), JobError> {
    let id = crate::file_api::next_id(&job.task.transport.session())
        .map_err(|_| JobError::Disconnected)?;
    *job.expected_child.lock() = Some(id.clone());
    let bound = request(
        job,
        queue,
        sender,
        FolderOperation::UploadEntry {
            group_id: group_id.into(),
            entry_id: entry.id,
            transfer_id: id.clone(),
        },
        false,
    )
    .await?;
    if !matches!(bound, FolderOutcome::Bound { group_id: ref group, entry_id, transfer_id: ref child }
        if group == group_id && entry_id == entry.id && child == &id)
    {
        return Err(JobError::Failed(Failure::InvalidResponse));
    }
    let entry_id = entry.id;
    let source_plan = plan.clone();
    let chunk_size = sender.chunk_size();
    let mut source = tokio::task::spawn_blocking(move || {
        source_plan
            .open_file(entry_id)
            .map(|(reader, _, _)| UploadSource {
                reader,
                chunks: FileChunker::new(chunk_size),
            })
    })
    .await
    .map_err(|_| JobError::Failed(Failure::SourceReadFailed))?
    .map_err(|_| JobError::Failed(Failure::SourceReadFailed))?;
    if let Some(error) = job.error() {
        drop(source);
        return Err(error);
    }
    let start = FileStartPayload {
        transfer_id: id.clone(),
        file_name: entry
            .components
            .last()
            .cloned()
            .ok_or(JobError::Failed(Failure::InvalidResponse))?,
        total_bytes: entry.size,
        direction: "upload".into(),
        remote_path: None,
    };
    sender
        .send_async(ControlMessage::file_start(&start))
        .await
        .map_err(|_| JobError::Disconnected)?;
    let mut credit = FileTransferCredit::new(entry.size);
    let accepted = receive_credit(
        job,
        queue,
        &id,
        &mut credit,
        completed,
        &plan.manifest().root_name,
        plan.manifest().total_bytes,
    )
    .await?;
    if accepted.state != WireState::Accepted {
        return Err(JobError::Failed(Failure::InvalidResponse));
    }
    loop {
        if let Some(error) = job.error() {
            return Err(error);
        }
        let result = tokio::task::spawn_blocking(move || {
            let chunk = source
                .chunks
                .next_chunk(&mut source.reader)
                .map(|chunk| chunk.map(|(offset, eof, data)| (offset, eof, data.to_vec())));
            (source, chunk)
        })
        .await
        .map_err(|_| JobError::Failed(Failure::SourceReadFailed))?;
        source = result.0;
        if let Some(error) = job.error() {
            drop(source);
            return Err(error);
        }
        let chunk = result
            .1
            .map_err(|_| JobError::Failed(Failure::SourceReadFailed))?;
        let Some((offset, eof, bytes)) = chunk else {
            return Err(JobError::Failed(Failure::Incomplete));
        };
        if !credit
            .reserve(offset, bytes.len(), eof)
            .map_err(|_| JobError::Failed(Failure::InvalidResponse))?
        {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        sender
            .send_async(ControlMessage::file_chunk(&id, offset, &bytes, eof))
            .await
            .map_err(|_| JobError::Disconnected)?;
        let response = receive_credit(
            job,
            queue,
            &id,
            &mut credit,
            completed,
            &plan.manifest().root_name,
            plan.manifest().total_bytes,
        )
        .await?;
        if eof {
            if response.state != WireState::Completed {
                return Err(JobError::Failed(Failure::Incomplete));
            }
            break;
        }
        if response.state != WireState::Progress
            || response.bytes_received != offset + bytes.len() as u64
        {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
    }
    // The held real source is released before group terminal and staging reuse.
    drop(source);
    *job.expected_child.lock() = None;
    Ok(())
}
pub(super) async fn run_upload_body(
    job: Arc<FolderJob>,
    queue: &mut mpsc::Receiver<ControlMessage>,
    sender: &FileControlSender,
    path: String,
    destination: String,
) -> Result<Completion, JobError> {
    if let Some(error) = job.error() {
        return Err(error);
    }
    let selected = PathBuf::from(path);
    if !selected.is_absolute() {
        return Err(JobError::Failed(Failure::SourceReadFailed));
    }
    let anchor = selected
        .parent()
        .ok_or(JobError::Failed(Failure::SourceReadFailed))?
        .to_owned();
    let leaf = selected
        .file_name()
        .and_then(|leaf| leaf.to_str())
        .ok_or(JobError::Failed(Failure::SourceReadFailed))?
        .to_owned();
    let admission = job.admission();
    let plan = Arc::new(
        tokio::task::spawn_blocking(move || {
            FolderDownloadPlan::prepare(&anchor, Path::new(&leaf), admission)
        })
        .await
        .map_err(|_| JobError::Failed(Failure::SourceReadFailed))?
        .map_err(|_| {
            job.error()
                .unwrap_or(JobError::Failed(Failure::SourceReadFailed))
        })?,
    );
    let manifest = plan.manifest();
    if let Some(files) = job.files.upgrade() {
        files.folder_progress(&job.task, &manifest.root_name, 0, manifest.total_bytes);
    }
    let header = FolderHeader {
        root_name: manifest.root_name.clone(),
        total_entries: manifest.entries.len() as u32,
        total_bytes: manifest.total_bytes,
    };
    let prepared = request(
        &job,
        queue,
        sender,
        FolderOperation::BeginUpload {
            destination,
            header: header.clone(),
        },
        false,
    )
    .await?;
    let FolderOutcome::Prepared {
        group_id,
        header: actual_header,
    } = prepared
    else {
        return Err(JobError::Failed(Failure::InvalidResponse));
    };
    if actual_header != header {
        return Err(JobError::Failed(Failure::InvalidResponse));
    }
    *job.remote_group.lock() = Some(group_id.clone());
    let mut cursor = 0;
    while cursor < manifest.entries.len() {
        let page = manifest
            .page(cursor)
            .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
        let result = request(
            &job,
            queue,
            sender,
            FolderOperation::UploadPage {
                group_id: group_id.clone(),
                cursor: cursor as u32,
                entries: page.entries.to_vec(),
            },
            false,
        )
        .await?;
        if !matches!(result, FolderOutcome::Ready { group_id: ref actual } if actual == &group_id) {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        cursor += page.entries.len();
    }
    let sealed = request(
        &job,
        queue,
        sender,
        FolderOperation::SealUpload {
            group_id: group_id.clone(),
        },
        false,
    )
    .await?;
    if !matches!(sealed, FolderOutcome::Ready { group_id: ref actual } if actual == &group_id) {
        return Err(JobError::Failed(Failure::InvalidResponse));
    }
    let mut completed = 0u64;
    for entry in manifest
        .entries
        .iter()
        .filter(|entry| entry.kind == FolderEntryKind::File)
    {
        upload_child(
            &job,
            queue,
            sender,
            plan.clone(),
            &group_id,
            entry,
            completed,
        )
        .await?;
        completed += entry.size;
    }
    let response = request(
        &job,
        queue,
        sender,
        FolderOperation::Finish {
            group_id: group_id.clone(),
        },
        false,
    )
    .await?;
    let FolderOutcome::Completed {
        group_id: actual,
        total_bytes,
        confirmation,
    } = response
    else {
        return Err(JobError::Failed(Failure::InvalidResponse));
    };
    if actual != group_id || total_bytes != manifest.total_bytes {
        return Err(JobError::Failed(Failure::InvalidResponse));
    }
    drop(plan);
    Ok(Completion::Upload(confirmation))
}
pub(super) async fn run_upload(
    job: Arc<FolderJob>,
    mut queue: mpsc::Receiver<ControlMessage>,
    sender: Arc<FileControlSender>,
    path: String,
    destination: String,
) -> Result<Completion, JobError> {
    let result = run_upload_body(job.clone(), &mut queue, &sender, path, destination).await;
    if result.is_err() {
        *job.expected_child.lock() = None;
        let group_id = job.remote_group.lock().clone();
        if let Some(group_id) = group_id.filter(|_| job.task.transport.is_active()) {
            let outcome = request(
                &job,
                &mut queue,
                &sender,
                FolderOperation::Cancel {
                    group_id: group_id.clone(),
                },
                true,
            )
            .await;
            match outcome {
                // A correlated remote reply proves publication independently of
                // why the preceding request failed. A lost Finish response or
                // local timeout cannot erase this authentic saved result.
                Ok(FolderOutcome::Completed {
                    group_id: actual,
                    total_bytes,
                    confirmation,
                }) if actual == group_id && total_bytes == job.task.record.lock().total_bytes => {
                    return Ok(Completion::Upload(confirmation));
                }
                Ok(FolderOutcome::Cancelled { group_id: actual }) if actual == group_id => {}
                _ if matches!(&result, Err(JobError::Cancelled)) => {
                    return Err(JobError::Failed(Failure::TimedOut));
                }
                _ => {}
            }
        } else if job.task.transport.is_active() {
            let preparation = { job.preparation_request.lock().clone() };
            if let Some(original) = preparation {
                let outcome = request(
                    &job,
                    &mut queue,
                    &sender,
                    FolderOperation::CancelPending {
                        request_id: original.clone(),
                    },
                    true,
                )
                .await;
                match outcome {
                    Ok(FolderOutcome::Completed {
                        total_bytes,
                        confirmation,
                        ..
                    }) if job.task.total_known.load(Ordering::Acquire)
                        && total_bytes == job.task.record.lock().total_bytes =>
                    {
                        return Ok(Completion::Upload(confirmation));
                    }
                    Ok(FolderOutcome::CancelledPending { request_id })
                        if request_id == original => {}
                    _ if matches!(&result, Err(JobError::Cancelled)) => {
                        return Err(JobError::Failed(Failure::TimedOut));
                    }
                    _ => {}
                }
            }
        }
    }
    result
}
