//! Owned folder downloads: the per-job IO, child file transfers and the
//! catalog-driven download body.

use super::*;

pub(super) struct DownloadIo {
    pub(super) namespace: Arc<PrivateReceiveDirectory>,
    pub(super) builder: Option<ReceivedFolderBuilder>,
    pub(super) receiver: FileTransferReceiver,
    pub(super) child: Option<String>,
    pub(super) started: bool,
    pub(super) name: String,
    pub(super) total: u64,
    pub(super) settled: bool,
}
impl DownloadIo {
    pub(super) fn create(
        manifest: FolderManifest,
        admission: Admission,
        cache: PathBuf,
    ) -> Result<Self, JobError> {
        let cache = PrivateReceiveDirectory::open(&cache)
            .map_err(|_| JobError::Failed(Failure::DestinationUnavailable))?;
        let namespace = Arc::new(
            PrivateReceiveDirectory::create_under(&cache)
                .map_err(|_| JobError::Failed(Failure::DestinationUnavailable))?,
        );
        let name = manifest.root_name.clone();
        let total = manifest.total_bytes;
        let builder = ReceivedFolderBuilder::create_private(
            namespace.clone(),
            "folder-spool",
            manifest,
            admission,
        )
        .map_err(|_| JobError::Failed(Failure::WriteFailed))?;
        Ok(Self {
            namespace,
            builder: Some(builder),
            receiver: FileTransferReceiver::default(),
            child: None,
            started: false,
            name,
            total,
            settled: false,
        })
    }
    pub(super) fn message(
        &mut self,
        message: &ControlMessage,
        id: &str,
        size: u64,
    ) -> Result<FileTransferResponse, JobError> {
        let response = match message.kind {
            MSG_FILE_START => {
                let start = message
                    .parse_file_start()
                    .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
                if self.started
                    || start.transfer_id != id
                    || start.total_bytes != size
                    || start.remote_path.is_some()
                    || !start.direction.eq_ignore_ascii_case("download")
                {
                    return Err(JobError::Failed(Failure::InvalidResponse));
                }
                self.started = true;
                self.receiver.start_private(&start, self.namespace.clone())
            }
            MSG_FILE_CHUNK => {
                let (received_id, offset, eof, bytes) = message
                    .parse_file_chunk()
                    .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
                if !self.started || received_id != id {
                    return Err(JobError::Failed(Failure::InvalidResponse));
                }
                self.receiver.chunk(id, offset, eof, &bytes)
            }
            MSG_FILE_CANCEL => self.receiver.cancel(id),
            MSG_FILE_ACK => {
                let response = message
                    .parse_file_transfer_response()
                    .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
                if response.transfer_id != id
                    || !matches!(response.state, WireState::Failed | WireState::Cancelled)
                {
                    return Err(JobError::Failed(Failure::InvalidResponse));
                }
                self.receiver.remote_terminal(response)
            }
            _ => return Err(JobError::Failed(Failure::InvalidResponse)),
        };
        if response.total_bytes != size {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        Ok(response)
    }
    pub(super) fn cleanup(&mut self) -> Result<(), JobError> {
        let failed = self.child.as_ref().is_some_and(|id| {
            self.receiver.cancel(id).error == Some(FileTransferFailure::WriteFailed)
        });
        let builder = self
            .builder
            .take()
            .map_or(Ok(()), ReceivedFolderBuilder::abort);
        let namespace = self.namespace.retire();
        if failed || builder.is_err() || namespace.is_err() {
            Err(JobError::Failed(Failure::WriteFailed))
        } else {
            Ok(())
        }
    }
    pub(super) fn abort(mut self) -> Result<(), JobError> {
        let result = self.cleanup();
        self.settled = true;
        result
    }
}
impl Drop for DownloadIo {
    fn drop(&mut self) {
        if !self.settled && self.cleanup().is_err() {
            tracing::warn!("Owned folder receive cleanup could not be confirmed");
        }
    }
}

pub(super) async fn download_child(
    job: &Arc<FolderJob>,
    queue: &mut mpsc::Receiver<ControlMessage>,
    sender: &FileControlSender,
    mut io: DownloadIo,
    group_id: &str,
    entry: &FolderEntry,
    completed: u64,
) -> (Option<DownloadIo>, Result<(), JobError>) {
    let id = match crate::file_api::next_id(&job.task.transport.session()) {
        Ok(id) => id,
        Err(_) => return (Some(io), Err(JobError::Disconnected)),
    };
    *job.expected_child.lock() = Some(id.clone());
    io.child = Some(id.clone());
    io.started = false;
    let pending = match begin_request(
        job,
        sender,
        FolderOperation::DownloadEntry {
            group_id: group_id.into(),
            entry_id: entry.id,
            transfer_id: id.clone(),
        },
    )
    .await
    {
        Ok(id) => id,
        Err(error) => return (Some(io), Err(error)),
    };
    let mut bound = false;
    let mut received = false;
    while !bound || !received {
        let message = match next(job, queue, false, FOLDER_WAIT).await {
            Ok(message) => message,
            Err(error) => return (Some(io), Err(error)),
        };
        if message.kind == MSG_FOLDER_RESPONSE {
            let response = match message.parse_folder_response() {
                Ok(response) => response,
                Err(_) => return (Some(io), Err(JobError::Failed(Failure::InvalidResponse))),
            };
            if response.request_id != pending {
                return (Some(io), Err(JobError::Failed(Failure::InvalidResponse)));
            }
            match response.outcome {
                FolderOutcome::Bound {
                    group_id: group,
                    entry_id,
                    transfer_id,
                } if group == group_id && entry_id == entry.id && transfer_id == id => {
                    bound = true;
                    *job.pending_request.lock() = None;
                }
                FolderOutcome::Failed { error } => return (Some(io), Err(folder_error(error))),
                _ => return (Some(io), Err(JobError::Failed(Failure::InvalidResponse))),
            }
            continue;
        }
        if received {
            return (Some(io), Err(JobError::Failed(Failure::InvalidResponse)));
        }
        let work_id = id.clone();
        let entry_id = entry.id;
        let size = entry.size;
        let work = tokio::task::spawn_blocking(move || {
            let response = io.message(&message, &work_id, size);
            let response = response.and_then(|response| {
                if response.state == WireState::Completed {
                    let receipt = io
                        .receiver
                        .take_committed_file(&work_id)
                        .ok_or(JobError::Failed(Failure::Incomplete))?;
                    io.builder
                        .as_mut()
                        .ok_or(JobError::Failed(Failure::Incomplete))?
                        .import(entry_id, receipt)
                        .map_err(|_| JobError::Failed(Failure::WriteFailed))?;
                }
                Ok(response)
            });
            (io, response)
        })
        .await;
        let (returned, response) = match work {
            Ok(work) => work,
            Err(_) => return (None, Err(JobError::Failed(Failure::WriteFailed))),
        };
        io = returned;
        let response = match response {
            Ok(response) => response,
            Err(error) => return (Some(io), Err(error)),
        };
        match response.state {
            WireState::Failed => {
                return (
                    Some(io),
                    Err(JobError::Failed(
                        response
                            .error
                            .map(Failure::from)
                            .unwrap_or(Failure::InvalidResponse),
                    )),
                );
            }
            WireState::Cancelled => return (Some(io), Err(JobError::Failed(Failure::Incomplete))),
            _ => {}
        }
        if sender
            .send_async(ControlMessage::file_transfer_response(&response))
            .await
            .is_err()
        {
            return (Some(io), Err(JobError::Disconnected));
        }
        // The real ACK byte count drives progress on this captured owner.
        // Never reacquire whichever session happens to be globally active.
        if let Some(files) = job.files.upgrade() {
            files.folder_progress(
                &job.task,
                &io.name,
                completed + response.bytes_received,
                io.total,
            );
        }
        received = response.state == WireState::Completed;
    }
    *job.expected_child.lock() = None;
    io.child = None;
    (Some(io), Ok(()))
}
pub(super) async fn run_download_body(
    job: Arc<FolderJob>,
    queue: &mut mpsc::Receiver<ControlMessage>,
    sender: &FileControlSender,
    path: String,
    cache: PathBuf,
) -> Result<Completion, JobError> {
    let prepared = request(
        &job,
        queue,
        sender,
        FolderOperation::PrepareDownload { path },
        false,
    )
    .await?;
    let FolderOutcome::Prepared { group_id, header } = prepared else {
        return Err(JobError::Failed(Failure::InvalidResponse));
    };
    *job.remote_group.lock() = Some(group_id.clone());
    header
        .validate()
        .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
    let empty_manifest = FolderManifest {
        version: 1,
        root_name: header.root_name.clone(),
        total_bytes: header.total_bytes,
        entries: vec![],
    };
    let mut manifest_bytes = serde_json::to_vec(&empty_manifest)
        .map_err(|_| JobError::Failed(Failure::InvalidResponse))?
        .len();
    let mut entries = Vec::new();
    let mut cursor = 0u32;
    loop {
        let page = request(
            &job,
            queue,
            sender,
            FolderOperation::Page {
                group_id: group_id.clone(),
                cursor,
            },
            false,
        )
        .await?;
        let FolderOutcome::Manifest {
            group_id: group,
            cursor: received_cursor,
            entries: part,
            next_cursor,
        } = page
        else {
            return Err(JobError::Failed(Failure::InvalidResponse));
        };
        if group != group_id
            || received_cursor != cursor
            || entries.len() + part.len() > header.total_entries as usize
        {
            return Err(JobError::Failed(Failure::InvalidResponse));
        }
        let next = entries
            .len()
            .checked_add(part.len())
            .ok_or(JobError::Failed(Failure::InvalidResponse))?;
        for entry in &part {
            let bytes = serde_json::to_vec(entry)
                .map_err(|_| JobError::Failed(Failure::InvalidResponse))?
                .len();
            manifest_bytes = manifest_bytes
                .checked_add(bytes)
                .and_then(|value| value.checked_add(usize::from(!entries.is_empty())))
                .ok_or(JobError::Failed(Failure::InvalidResponse))?;
            if manifest_bytes > lumina_core::folder_transfer::MAX_FOLDER_MANIFEST_BYTES {
                return Err(JobError::Failed(Failure::InvalidResponse));
            }
            entries.push(entry.clone());
        }
        match next_cursor {
            Some(value) if value as usize == next && value > cursor => cursor = value,
            Some(_) => return Err(JobError::Failed(Failure::InvalidResponse)),
            None => break,
        }
    }
    if entries.len() != header.total_entries as usize {
        return Err(JobError::Failed(Failure::Incomplete));
    }
    let manifest = FolderManifest {
        version: 1,
        root_name: header.root_name,
        total_bytes: header.total_bytes,
        entries,
    };
    manifest
        .validate()
        .map_err(|_| JobError::Failed(Failure::InvalidResponse))?;
    if let Some(files) = job.files.upgrade() {
        files.folder_progress(&job.task, &manifest.root_name, 0, manifest.total_bytes);
    }
    let active = job.admission();
    let io_manifest = manifest.clone();
    let mut io =
        tokio::task::spawn_blocking(move || DownloadIo::create(io_manifest, active, cache))
            .await
            .map_err(|_| JobError::Failed(Failure::WriteFailed))??;
    let mut completed = 0u64;
    let mut result = Ok(());
    for entry in manifest
        .entries
        .iter()
        .filter(|entry| entry.kind == FolderEntryKind::File)
    {
        let (returned, step) =
            download_child(&job, queue, sender, io, &group_id, entry, completed).await;
        let Some(returned) = returned else {
            return Err(step.err().unwrap_or(JobError::Failed(Failure::WriteFailed)));
        };
        io = returned;
        if let Err(error) = step {
            result = Err(error);
            break;
        }
        completed += entry.size;
    }
    if result.is_ok() {
        result = match request(
            &job,
            queue,
            sender,
            FolderOperation::Finish {
                group_id: group_id.clone(),
            },
            false,
        )
        .await
        {
            Ok(FolderOutcome::Completed {
                group_id: group,
                total_bytes,
                ..
            }) if group == group_id && total_bytes == manifest.total_bytes => Ok(()),
            Ok(_) => Err(JobError::Failed(Failure::InvalidResponse)),
            Err(error) => Err(error),
        };
    }
    if let Err(error) = result {
        *job.expected_child.lock() = None;
        let cleanup = tokio::task::spawn_blocking(move || io.abort())
            .await
            .map_err(|_| JobError::Failed(Failure::WriteFailed))?;
        cleanup?;
        return Err(error);
    }
    let receipt = tokio::task::spawn_blocking(move || {
        let builder = io
            .builder
            .take()
            .ok_or(JobError::Failed(Failure::Incomplete))?;
        let receipt = builder
            .finish()
            .map_err(|_| JobError::Failed(Failure::WriteFailed))?;
        io.settled = true;
        drop(io);
        // Namespace lifetime moves with the authentic spool. It is retired on
        // unpublished failure or explicit forget, not while valid data exists.
        Ok(Completion::Download(receipt))
    })
    .await
    .map_err(|_| JobError::Failed(Failure::WriteFailed))??;
    Ok(receipt)
}

pub(super) async fn run_download(
    job: Arc<FolderJob>,
    mut queue: mpsc::Receiver<ControlMessage>,
    sender: Arc<FileControlSender>,
    path: String,
    cache: PathBuf,
) -> Result<Completion, JobError> {
    let result = run_download_body(job.clone(), &mut queue, &sender, path, cache).await;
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
            if matches!(&result, Err(JobError::Cancelled))
                && !matches!(outcome, Ok(FolderOutcome::Cancelled { group_id: ref actual }) if actual == &group_id)
            {
                return Err(JobError::Failed(Failure::TimedOut));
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
                if matches!(&result, Err(JobError::Cancelled))
                    && !matches!(outcome, Ok(FolderOutcome::CancelledPending { request_id }) if request_id == original)
                {
                    return Err(JobError::Failed(Failure::TimedOut));
                }
            }
        }
    }
    result
}
