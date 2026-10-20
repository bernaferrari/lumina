//! One bounded folder plan per authenticated connection. The wire contains
//! opaque entry identities; peer paths never become private staging authority.
use super::*;
use lumina_core::control::{
    FolderConfirmation, FolderFailure as Failure, FolderHeader, FolderOperation, FolderOutcome,
    FolderRequest, FolderResponse,
};
use lumina_core::file_transfer::PrivateReceiveDirectory;
use lumina_core::folder_transfer::{
    Admission, FolderDownloadPlan, FolderEntry, FolderEntryKind, FolderExport,
    FolderExportPublication, FolderManifest, ReceivedFolderBuilder, MAX_FOLDER_MANIFEST_BYTES,
};
use std::collections::HashSet;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};

#[cfg(test)]
type ParentSyncObserver = dyn Fn(&std::fs::File) -> std::io::Result<()> + Send + Sync;

pub(super) struct FolderSession {
    group: Option<Group>,
    cache: Option<Arc<PrivateReceiveDirectory>>,
    #[cfg(test)]
    parent_sync_observer: Option<Arc<ParentSyncObserver>>,
    #[cfg(test)]
    import_gate: Option<Arc<ImportGate>>,
}
#[cfg(test)]
#[derive(Default)]
pub(super) struct ImportGate {
    pub(super) entered: tokio::sync::Notify,
    pub(super) resume: tokio::sync::Notify,
}
enum Group {
    Download {
        id: String,
        plan: Arc<FolderDownloadPlan>,
        active: Arc<AtomicBool>,
        completed: HashSet<u32>,
    },
    Draft {
        id: String,
        destination: PathBuf,
        header: FolderHeader,
        entries: Vec<FolderEntry>,
    },
    Upload(Upload),
}
struct Upload {
    id: String,
    destination: PathBuf,
    manifest: FolderManifest,
    namespace: Arc<PrivateReceiveDirectory>,
    builder: Arc<Mutex<Option<ReceivedFolderBuilder>>>,
    active: Arc<AtomicBool>,
    binding: Option<(String, u32, u64)>,
    completed: HashSet<u32>,
    transfer_ids: HashSet<String>,
    child_outcome: Arc<Mutex<Option<Response>>>,
    publication: Arc<Mutex<Option<FolderExportPublication>>>,
    confirmed: Arc<AtomicBool>,
    started: bool,
    finishing: bool,
    worker: Option<tokio::task::JoinHandle<std::result::Result<WorkerOutcome, Failure>>>,
}
enum WorkerOutcome {
    Imported(u32),
    Finished,
}
impl Drop for Upload {
    fn drop(&mut self) {
        self.active.store(false, Ordering::Release);
    }
}
impl Drop for FolderSession {
    fn drop(&mut self) {
        match &self.group {
            Some(Group::Download { active, .. }) => active.store(false, Ordering::Release),
            Some(Group::Upload(group)) => group.active.store(false, Ordering::Release),
            _ => {}
        }
    }
}
impl FolderSession {
    pub(super) fn new() -> Self {
        Self {
            group: None,
            cache: None,
            #[cfg(test)]
            parent_sync_observer: None,
            #[cfg(test)]
            import_gate: None,
        }
    }
    #[cfg(test)]
    pub(super) fn set_parent_sync_observer(&mut self, observer: Arc<ParentSyncObserver>) {
        self.parent_sync_observer = Some(observer);
    }
    pub(super) fn set_private_cache(&mut self, cache: Arc<PrivateReceiveDirectory>) {
        self.cache = Some(cache);
    }
    #[cfg(test)]
    pub(super) fn set_cache(&mut self, path: &Path) {
        self.cache = Some(Arc::new(
            PrivateReceiveDirectory::open(path).expect("actual private fixture cache"),
        ));
    }
    #[cfg(test)]
    pub(super) fn set_import_gate(&mut self, gate: Arc<ImportGate>) {
        self.import_gate = Some(gate);
    }
    #[cfg(test)]
    pub(super) fn private_path(&self) -> Option<PathBuf> {
        match &self.group {
            Some(Group::Upload(group)) => Some(group.namespace.path().to_owned()),
            _ => None,
        }
    }
    pub(super) fn download_completed(&mut self, group: &str, entry: u32) {
        if let Some(Group::Download { id, completed, .. }) = &mut self.group {
            if id == group {
                completed.insert(entry);
            }
        }
    }
    pub(super) fn private_start(
        &mut self,
        start: &FileStartPayload,
    ) -> Option<std::result::Result<Arc<PrivateReceiveDirectory>, Failure>> {
        let Some(Group::Upload(group)) = &mut self.group else {
            return None;
        };
        let (id, _, size) = group.binding.as_ref()?;
        if id != &start.transfer_id {
            return None;
        }
        Some(
            if group.active.load(Ordering::Acquire)
                && !group.started
                && group.worker.is_none()
                && start.total_bytes == *size
                && start.remote_path.is_none()
                && start.direction.eq_ignore_ascii_case("upload")
            {
                group.started = true;
                Ok(group.namespace.clone())
            } else {
                Err(Failure::InvalidEntry)
            },
        )
    }
    pub(super) fn is_upload_child(&self, id: &str) -> bool {
        matches!(&self.group, Some(Group::Upload(group)) if group.binding.as_ref().is_some_and(|binding| binding.0 == id))
    }
    /// Genuine EOF is moved to the serial owned import worker. No spool copy or
    /// sync runs under a control-pump, registry, FFI record, or publication lock.
    pub(super) fn import_eof(
        &mut self,
        receiver: &mut FileTransferReceiver,
        response: &Response,
        sender: FileTransferSender,
        admission: Admission,
    ) -> bool {
        let Some(Group::Upload(group)) = &mut self.group else {
            return false;
        };
        let Some((transfer_id, entry_id, _)) = group.binding.as_ref() else {
            return false;
        };
        if transfer_id != &response.transfer_id
            || response.state != State::Completed
            || group.worker.is_some()
            || !group.started
        {
            return false;
        }
        let Some(receipt) = receiver.take_committed_file(transfer_id) else {
            return false;
        };
        if !receipt.belongs_to_private_namespace(&group.namespace) {
            receipt.revoke();
            group.active.store(false, Ordering::Release);
            *group.child_outcome.lock() = Some(super::failed(
                &response.transfer_id,
                response.bytes_received,
                response.total_bytes,
                super::Failure::InvalidTransfer,
            ));
            return false;
        }
        let id = *entry_id;
        let response = response.clone();
        let builder = group.builder.clone();
        let worker_builder = builder.clone();
        let active = group.active.clone();
        let check: Admission = Arc::new(move || active.load(Ordering::Acquire) && admission());
        let send_check = check.clone();
        let child_outcome = group.child_outcome.clone();
        #[cfg(test)]
        let import_gate = self.import_gate.clone();
        group.worker = Some(tokio::spawn(async move {
            #[cfg(test)]
            if let Some(gate) = import_gate {
                gate.entered.notify_one();
                loop {
                    tokio::select! {
                        _ = gate.resume.notified() => break,
                        _ = tokio::time::sleep(Duration::from_millis(100)) => { if !send_check() { break; } },
                    }
                }
            }
            let result = tokio::task::spawn_blocking(move || {
                if !check() {
                    receipt
                        .consume_private_staging()
                        .map_err(|_| Failure::WriteFailed)?;
                    return Err(Failure::PermissionDenied);
                }
                let mut builder = worker_builder.lock().take().ok_or(Failure::Incomplete)?;
                let imported = builder
                    .import(id, receipt)
                    .map_err(|_| Failure::WriteFailed);
                // The sole serial worker returns the builder even on error, so
                // owned cancellation can report/retire it rather than losing IO.
                Ok((builder, imported))
            })
            .await;
            let imported = match result {
                Ok(Ok((returned, imported))) => {
                    *builder.lock() = Some(returned);
                    imported
                }
                _ => Err(Failure::WriteFailed),
            };
            if !send_check() {
                return Err(Failure::PermissionDenied);
            }
            let reply = match imported {
                Ok(()) => response,
                Err(_) => super::failed(
                    &response.transfer_id,
                    response.bytes_received,
                    response.total_bytes,
                    super::Failure::WriteFailed,
                ),
            };
            *child_outcome.lock() = Some(reply.clone());
            sender
                .send(ControlMessage::file_transfer_response(&reply))
                .await
                .map_err(|_| Failure::WriteFailed)?;
            imported.map(|()| WorkerOutcome::Imported(id))
        }));
        true
    }
    /// A cached receiver EOF is not folder import completion. Duplicate records
    /// cannot bypass a pending or failed authentic spool import.
    pub(super) fn child_reply(&self, response: &Response) -> Option<Option<Response>> {
        let Some(Group::Upload(group)) = &self.group else {
            return None;
        };
        if !group
            .binding
            .as_ref()
            .is_some_and(|binding| binding.0 == response.transfer_id)
        {
            return None;
        }
        if response.state == State::Completed {
            Some(group.child_outcome.lock().clone())
        } else {
            Some(Some(response.clone()))
        }
    }
    async fn settle(group: &mut Upload) -> std::result::Result<(), Failure> {
        let Some(mut worker) = group.worker.take() else {
            return Ok(());
        };
        match tokio::time::timeout(Duration::from_secs(3), &mut worker).await {
            Ok(Ok(Ok(WorkerOutcome::Imported(id)))) => {
                group.completed.insert(id);
                group.binding = None;
                group.started = false;
                Ok(())
            }
            Ok(Ok(Ok(WorkerOutcome::Finished))) => Ok(()),
            Ok(_) => {
                group.active.store(false, Ordering::Release);
                Err(Failure::WriteFailed)
            }
            Err(_) => {
                group.worker = Some(worker);
                Err(Failure::TimedOut)
            }
        }
    }
    pub(super) async fn retire_joined(
        &mut self,
        files: &mut FileTransferSession,
    ) -> std::result::Result<(), Failure> {
        if let Some(Group::Upload(group)) = &mut self.group {
            group.active.store(false, Ordering::Release);
            if let Some(worker) = group.worker.take() {
                let _ = worker.await;
            }
        }
        self.cancel(files).await
    }
    pub(super) async fn cancel(
        &mut self,
        files: &mut FileTransferSession,
    ) -> std::result::Result<(), Failure> {
        let Some(group) = self.group.take() else {
            return Ok(());
        };
        match group {
            Group::Download {
                id: group_id,
                plan,
                active,
                completed,
            } => {
                active.store(false, Ordering::Release);
                let tasks: Vec<_> = {
                    let mut downloads = files.downloads.lock();
                    let ids: Vec<_> = downloads
                        .iter()
                        .filter(|(_, task)| {
                            task.folder_entry
                                .as_ref()
                                .is_some_and(|(id, _)| id == &group_id)
                        })
                        .map(|(id, _)| id.clone())
                        .collect();
                    ids.into_iter()
                        .filter_map(|id| downloads.remove(&id).map(|task| (id, task)))
                        .collect()
                };
                // Stop every owned worker before awaiting any one of them.
                for (_, task) in &tasks {
                    task.worker.stop();
                    task.changed.notify_waiters();
                }
                let mut pending = Vec::new();
                for (id, mut task) in tasks {
                    if tokio::time::timeout(Duration::from_secs(3), &mut task.worker)
                        .await
                        .is_err()
                    {
                        pending.push((id, task));
                    }
                }
                if !pending.is_empty() {
                    files.downloads.lock().extend(pending);
                    self.group = Some(Group::Download {
                        id: group_id,
                        plan,
                        active,
                        completed,
                    });
                    return Err(Failure::TimedOut);
                }
            }
            Group::Upload(mut group) => {
                group.active.store(false, Ordering::Release);
                let child_cleanup_failed = group.binding.as_ref().is_some_and(|(id, _, _)| {
                    group.started
                        && files.incoming.cancel(id).error == Some(super::Failure::WriteFailed)
                });
                let settled = Self::settle(&mut group).await;
                if let Err(error) = settled {
                    // Preserve the owned live worker/group rather than abandon an
                    // unjoined spool copy and claim cancellation completed.
                    if group.worker.is_some() {
                        self.group = Some(Group::Upload(group));
                        return Err(error);
                    }
                }
                if child_cleanup_failed {
                    self.group = Some(Group::Upload(group));
                    return Err(Failure::WriteFailed);
                }
                let builder = group.builder.lock().take();
                let builder_cleanup = builder.map_or(Ok(()), |builder| builder.abort());
                let namespace_cleanup = group.namespace.retire();
                if builder_cleanup.is_err() || namespace_cleanup.is_err() {
                    // Keep the exact namespace/group for an explicit retry. Unknown
                    // objects are preserved; publication truth is checked by caller.
                    self.group = Some(Group::Upload(group));
                    return Err(Failure::WriteFailed);
                }
            }
            Group::Draft { .. } => {}
        }
        Ok(())
    }
    pub(super) async fn handle(
        &mut self,
        files: &mut FileTransferSession,
        request: FolderRequest,
        permitted: bool,
    ) -> Result<()> {
        if permitted {
            if let FolderOperation::Finish { group_id } = &request.operation {
                if matches!(&self.group, Some(Group::Upload(group)) if group.id == *group_id) {
                    match self
                        .finish_upload(files, group_id.clone(), request.request_id.clone())
                        .await
                    {
                        Ok(()) => return Ok(()), // owned worker sends the correlated terminal
                        Err(error) => {
                            let response = FolderResponse {
                                version: 1,
                                request_id: request.request_id,
                                outcome: FolderOutcome::Failed { error },
                            };
                            return files
                                .sender
                                .send(ControlMessage::folder_response(&response)?)
                                .await;
                        }
                    }
                }
            }
        }
        let original = request.request_id.clone();
        let prepare = matches!(
            &request.operation,
            FolderOperation::PrepareDownload { .. } | FolderOperation::BeginUpload { .. }
        );
        let fence = if prepare {
            files.preparations.lock().active(&original)
        } else {
            None
        };
        let retired_group = match &request.operation {
            FolderOperation::Cancel { group_id } | FolderOperation::Finish { group_id } => {
                Some(group_id.clone())
            }
            _ => None,
        };
        // SealUpload consumes only its exact Draft before validating/materializing.
        // If it fails after that take, no group remains to pin its preparation.
        let consumed_draft = match &request.operation {
            FolderOperation::SealUpload { group_id } if matches!(&self.group, Some(Group::Draft { id, .. }) if id == group_id) => {
                Some(group_id.clone())
            }
            _ => None,
        };
        let mut outcome = if !permitted {
            Err(Failure::PermissionDenied)
        } else {
            self.operation(files, request.operation, fence.clone())
                .await
        };
        if outcome.is_err() && self.group.is_none() {
            if let Some(group) = consumed_draft {
                files.preparations.lock().retire_group(&group);
            }
        }
        if prepare {
            let group = match &outcome {
                Ok(FolderOutcome::Prepared { group_id, .. }) => Some(group_id.clone()),
                _ => None,
            };
            files.preparations.lock().settle(&original, group.clone());
            if fence
                .as_ref()
                .is_some_and(|flag| !flag.load(Ordering::Acquire))
            {
                // Preparation really returned and any bound group is retired
                // before either correlated cancellation response can be sent.
                outcome = if let Some(group) = group {
                    let cancelled = self.cancel(files).await;
                    if cancelled.is_ok() {
                        files.preparations.lock().retire_group(&group);
                    }
                    cancelled.map(|()| FolderOutcome::CancelledPending {
                        request_id: original.clone(),
                    })
                } else {
                    // A rejected/busy prepare owns no group. Never cancel the
                    // unrelated previously prepared group on this connection.
                    Ok(FolderOutcome::CancelledPending {
                        request_id: original.clone(),
                    })
                };
            }
        }
        if let Some(group) = retired_group {
            if self.group.is_none()
                && matches!(
                    &outcome,
                    Ok(FolderOutcome::Completed { .. } | FolderOutcome::Cancelled { .. })
                )
            {
                files.preparations.lock().retire_group(&group);
            }
        }
        let response = FolderResponse {
            version: 1,
            request_id: request.request_id,
            outcome: outcome.unwrap_or_else(|error| FolderOutcome::Failed { error }),
        };
        files
            .sender
            .send(ControlMessage::folder_response(&response)?)
            .await
    }
    async fn retire_finished_upload(
        &mut self,
        files: &mut FileTransferSession,
    ) -> std::result::Result<(), Failure> {
        let Some(Group::Upload(group)) = &mut self.group else {
            return Ok(());
        };
        if !group.finishing {
            return Ok(());
        }
        // Readiness only selects the bounded join; it is never completion proof.
        // The actual successful worker result is awaited before retiring the group.
        if !group
            .worker
            .as_ref()
            .is_some_and(tokio::task::JoinHandle::is_finished)
        {
            return Err(Failure::Busy);
        }
        let id = group.id.clone();
        let result = Self::settle(group).await;
        // The real finish join can have returned an error after publication.
        // Joining alone does not retire the exact receive namespace. Route
        // through the same owned cleanup as Cancel, retaining it on ambiguity.
        let cleanup = self.cancel(files).await;
        if cleanup.is_ok() {
            files.preparations.lock().retire_group(&id);
        }
        cleanup?;
        result
    }
    async fn finish_upload(
        &mut self,
        files: &mut FileTransferSession,
        group_id: String,
        request_id: String,
    ) -> std::result::Result<(), Failure> {
        let Some(Group::Upload(group)) = &mut self.group else {
            return Err(Failure::UnknownGroup);
        };
        if group.id != group_id || group.finishing {
            return Err(Failure::Busy);
        }
        Self::settle(group).await?;
        if group.binding.is_some()
            || group.manifest.entries.iter().any(|entry| {
                entry.kind == FolderEntryKind::File && !group.completed.contains(&entry.id)
            })
        {
            return Err(Failure::Incomplete);
        }
        let builder = group.builder.lock().take().ok_or(Failure::Incomplete)?;
        let destination = group.destination.clone();
        let name = group.manifest.root_name.clone();
        let total_bytes = group.manifest.total_bytes;
        let active = group.active.clone();
        let permission = files.admission.clone();
        let guard: Admission = Arc::new(move || active.load(Ordering::Acquire) && permission());
        let send_guard = guard.clone();
        let sender = files.sender.clone();
        let publication = group.publication.clone();
        let confirmed = group.confirmed.clone();
        let outcome_publication = publication.clone();
        let outcome_confirmed = confirmed.clone();
        #[cfg(test)]
        let parent_sync_observer = self.parent_sync_observer.clone();
        group.finishing = true;
        group.worker = Some(tokio::spawn(async move {
            let result = tokio::task::spawn_blocking(move || {
                let receipt = builder.finish()?;
                let materialized = (|| {
                    let mut export = FolderExport::create(&destination, &name)?;
                    #[cfg(test)]
                    if let Some(observer) = parent_sync_observer {
                        export = export.with_parent_sync_observer(observer);
                    }
                    *publication.lock() = Some(export.publication());
                    export.write_group(receipt.clone(), &guard)?;
                    export.commit(&guard).map(|_| ())
                })();
                let cleanup = receipt.revoke();
                let result = materialized.and(cleanup);
                if result.is_ok() {
                    confirmed.store(true, Ordering::Release);
                }
                result
            })
            .await
            .map_err(|_| Failure::WriteFailed)
            .and_then(|result| {
                result.map_err(|error| {
                    if error.kind() == std::io::ErrorKind::AlreadyExists {
                        Failure::DestinationExists
                    } else {
                        Failure::WriteFailed
                    }
                })
            });
            if !send_guard() {
                return result.map(|()| WorkerOutcome::Finished);
            }
            let published = outcome_publication
                .lock()
                .as_ref()
                .is_some_and(FolderExportPublication::was_published);
            let outcome = if published {
                FolderOutcome::Completed {
                    group_id,
                    total_bytes,
                    confirmation: if outcome_confirmed.load(Ordering::Acquire) {
                        FolderConfirmation::Confirmed
                    } else {
                        FolderConfirmation::PublishedUnconfirmed
                    },
                }
            } else {
                match &result {
                    Ok(()) => FolderOutcome::Completed {
                        group_id,
                        total_bytes,
                        confirmation: FolderConfirmation::Confirmed,
                    },
                    Err(error) => FolderOutcome::Failed { error: *error },
                }
            };
            let response = FolderResponse {
                version: 1,
                request_id,
                outcome,
            };
            // A lost terminal send does not undo a real filesystem commit.
            // Keep the actual successful worker outcome for a racing Cancel.
            let _ = sender
                .send(
                    ControlMessage::folder_response(&response)
                        .map_err(|_| Failure::InvalidManifest)?,
                )
                .await;
            result.map(|()| WorkerOutcome::Finished)
        }));
        Ok(())
    }
    async fn operation(
        &mut self,
        files: &mut FileTransferSession,
        operation: FolderOperation,
        preparation: Option<Arc<AtomicBool>>,
    ) -> std::result::Result<FolderOutcome, Failure> {
        match operation {
            FolderOperation::PrepareDownload { path } => {
                self.retire_finished_upload(files).await?;
                if self.group.is_some() {
                    return Err(Failure::Busy);
                }
                let (anchor, relative) = selected_home(&path, false)?;
                let active = preparation.unwrap_or_else(|| Arc::new(AtomicBool::new(true)));
                let flag = active.clone();
                let permission = files.admission.clone();
                let guard: Admission =
                    Arc::new(move || flag.load(Ordering::Acquire) && permission());
                let plan = tokio::task::spawn_blocking(move || {
                    FolderDownloadPlan::prepare_remote(&anchor, &relative, guard)
                })
                .await
                .map_err(|_| Failure::SourceUnavailable)?
                .map_err(|_| Failure::SourceUnavailable)?;
                if !(files.admission)() || !active.load(Ordering::Acquire) {
                    return Err(Failure::PermissionDenied);
                }
                let id = lumina_core::folder_transfer::new_folder_id()
                    .map_err(|_| Failure::SourceUnavailable)?;
                let header = header(plan.manifest());
                self.group = Some(Group::Download {
                    id: id.clone(),
                    plan: Arc::new(plan),
                    active,
                    completed: HashSet::new(),
                });
                Ok(FolderOutcome::Prepared {
                    group_id: id,
                    header,
                })
            }
            FolderOperation::BeginUpload {
                destination,
                header,
            } => {
                self.retire_finished_upload(files).await?;
                if self.group.is_some() {
                    return Err(Failure::Busy);
                }
                let (anchor, relative) = selected_home(&destination, true)?;
                // Core export opens this lexical path with NOFOLLOW again at use.
                let id = lumina_core::folder_transfer::new_folder_id()
                    .map_err(|_| Failure::DestinationUnavailable)?;
                self.group = Some(Group::Draft {
                    id: id.clone(),
                    destination: anchor.join(relative),
                    header: header.clone(),
                    entries: vec![],
                });
                Ok(FolderOutcome::Prepared {
                    group_id: id,
                    header,
                })
            }
            FolderOperation::UploadPage {
                group_id,
                cursor,
                entries: page,
            } => {
                let Some(Group::Draft {
                    id,
                    header,
                    entries,
                    ..
                }) = &mut self.group
                else {
                    return Err(Failure::UnknownGroup);
                };
                if id != &group_id
                    || cursor as usize != entries.len()
                    || page.is_empty()
                    || entries.len() + page.len() > header.total_entries as usize
                {
                    return Err(Failure::InvalidManifest);
                }
                let previous = entries.len();
                entries.extend(page);
                let draft = FolderManifest {
                    version: 1,
                    root_name: header.root_name.clone(),
                    entries: entries.clone(),
                    total_bytes: header.total_bytes,
                };
                if serde_json::to_vec(&draft)
                    .map_err(|_| Failure::InvalidManifest)?
                    .len()
                    > MAX_FOLDER_MANIFEST_BYTES
                {
                    entries.truncate(previous);
                    return Err(Failure::InvalidManifest);
                }
                Ok(FolderOutcome::Ready { group_id })
            }
            FolderOperation::SealUpload { group_id } => {
                if !matches!(&self.group, Some(Group::Draft { id, header, entries, .. })
                    if id == &group_id && entries.len() == header.total_entries as usize)
                {
                    return Err(Failure::InvalidManifest);
                }
                let Some(Group::Draft {
                    id,
                    header,
                    entries,
                    destination,
                }) = self.group.take()
                else {
                    return Err(Failure::UnknownGroup);
                };
                let manifest = FolderManifest {
                    version: 1,
                    root_name: header.root_name,
                    entries,
                    total_bytes: header.total_bytes,
                };
                manifest.validate().map_err(|_| Failure::InvalidManifest)?;
                // The same per-file and per-connection budgets as single uploads;
                // each child file is enforced again while it streams.
                let largest = manifest
                    .entries
                    .iter()
                    .map(|entry| entry.size)
                    .max()
                    .unwrap_or(0);
                if !files
                    .incoming
                    .admit_declared_upload(manifest.total_bytes, largest)
                {
                    tracing::warn!(
                        "folder upload of {} bytes refused: over the upload limits",
                        manifest.total_bytes
                    );
                    return Err(Failure::WriteFailed);
                }
                let anchor = lumina_core::file_browser::home_directory()
                    .ok_or(Failure::DestinationUnavailable)?;
                let root = destination.join(&manifest.root_name);
                lumina_core::file_browser::validate_remote_file_path(&root, &anchor)
                    .map_err(|_| Failure::PermissionDenied)?;
                for entry in &manifest.entries {
                    let target = entry
                        .components
                        .iter()
                        .fold(root.clone(), |path, component| path.join(component));
                    lumina_core::file_browser::validate_remote_file_path(&target, &anchor)
                        .map_err(|_| Failure::PermissionDenied)?;
                }
                let active = Arc::new(AtomicBool::new(true));
                let a = active.clone();
                let permission = files.admission.clone();
                let guard: Admission = Arc::new(move || a.load(Ordering::Acquire) && permission());
                let cache = self.cache.clone();
                let (namespace, builder) = tokio::task::spawn_blocking({
                    let manifest = manifest.clone();
                    move || {
                        let cache = match cache {
                            Some(cache) => cache,
                            None => Arc::new(PrivateReceiveDirectory::app_cache()?),
                        };
                        let namespace = Arc::new(PrivateReceiveDirectory::create_under(&cache)?);
                        let builder = ReceivedFolderBuilder::create_private(
                            namespace.clone(),
                            "group-spool",
                            manifest,
                            guard,
                        )?;
                        Ok::<_, std::io::Error>((namespace, builder))
                    }
                })
                .await
                .map_err(|_| Failure::DestinationUnavailable)?
                .map_err(|_| Failure::DestinationUnavailable)?;
                self.group = Some(Group::Upload(Upload {
                    id,
                    destination,
                    manifest,
                    namespace,
                    builder: Arc::new(Mutex::new(Some(builder))),
                    active,
                    binding: None,
                    completed: HashSet::new(),
                    transfer_ids: HashSet::new(),
                    child_outcome: Arc::new(Mutex::new(None)),
                    publication: Arc::new(Mutex::new(None)),
                    confirmed: Arc::new(AtomicBool::new(false)),
                    started: false,
                    finishing: false,
                    worker: None,
                }));
                Ok(FolderOutcome::Ready { group_id })
            }
            FolderOperation::Page { group_id, cursor } => {
                let Some(Group::Download { id, plan, .. }) = &self.group else {
                    return Err(Failure::UnknownGroup);
                };
                if id != &group_id {
                    return Err(Failure::UnknownGroup);
                }
                let page = plan
                    .manifest()
                    .page(cursor as usize)
                    .map_err(|_| Failure::InvalidManifest)?;
                Ok(FolderOutcome::Manifest {
                    group_id,
                    cursor,
                    entries: page.entries.to_vec(),
                    next_cursor: page.next_cursor.map(|cursor| cursor as u32),
                })
            }
            FolderOperation::DownloadEntry {
                group_id,
                entry_id,
                transfer_id,
            } => {
                let Some(Group::Download {
                    id,
                    plan,
                    completed,
                    ..
                }) = &self.group
                else {
                    return Err(Failure::UnknownGroup);
                };
                if id != &group_id || completed.contains(&entry_id) {
                    return Err(Failure::InvalidEntry);
                }
                let opened = plan
                    .open_file(entry_id)
                    .map_err(|_| Failure::SourceUnavailable)?;
                if files.downloads.lock().len() >= 8
                    || files.downloads.lock().contains_key(&transfer_id)
                    || files.downloads.lock().values().any(|task| {
                        task.folder_entry
                            .as_ref()
                            .is_some_and(|(id, entry)| id == &group_id && *entry == entry_id)
                    })
                {
                    return Err(Failure::Busy);
                }
                // Install actual credit worker before acknowledgement/FILE_START.
                if !files.spawn_download(
                    transfer_id.clone(),
                    (Box::new(opened.0), opened.1, opened.2),
                    Some((group_id.clone(), entry_id)),
                ) {
                    return Err(Failure::Busy);
                }
                Ok(FolderOutcome::Bound {
                    group_id,
                    entry_id,
                    transfer_id,
                })
            }
            FolderOperation::UploadEntry {
                group_id,
                entry_id,
                transfer_id,
            } => {
                let Some(Group::Upload(group)) = &mut self.group else {
                    return Err(Failure::UnknownGroup);
                };
                if group.id != group_id {
                    return Err(Failure::UnknownGroup);
                }
                Self::settle(group).await?;
                if group.finishing
                    || group.binding.is_some()
                    || group.completed.contains(&entry_id)
                    || !group.active.load(Ordering::Acquire)
                {
                    return Err(Failure::Busy);
                }
                if group.transfer_ids.contains(&transfer_id)
                    || files.incoming.contains_transfer(&transfer_id)
                    || files.downloads.lock().contains_key(&transfer_id)
                {
                    return Err(Failure::InvalidEntry);
                }
                let entry = group
                    .manifest
                    .entries
                    .iter()
                    .find(|entry| entry.id == entry_id && entry.kind == FolderEntryKind::File)
                    .ok_or(Failure::InvalidEntry)?;
                group.transfer_ids.insert(transfer_id.clone());
                *group.child_outcome.lock() = None;
                group.binding = Some((transfer_id.clone(), entry_id, entry.size));
                Ok(FolderOutcome::Bound {
                    group_id,
                    entry_id,
                    transfer_id,
                })
            }
            FolderOperation::Finish { group_id } => {
                match self.group.as_mut() {
                    Some(Group::Download {
                        id,
                        plan,
                        completed,
                        ..
                    }) if id == &group_id => {
                        if plan.manifest().entries.iter().any(|entry| {
                            entry.kind == FolderEntryKind::File && !completed.contains(&entry.id)
                        }) {
                            return Err(Failure::Incomplete);
                        }
                        let total_bytes = plan.manifest().total_bytes;
                        self.group = None;
                        Ok(FolderOutcome::Completed {
                            group_id,
                            total_bytes,
                            confirmation: FolderConfirmation::Confirmed,
                        })
                    }
                    Some(Group::Upload(_)) => Err(Failure::Busy), // finish is owned asynchronous work above
                    _ => Err(Failure::UnknownGroup),
                }
            }
            FolderOperation::CancelPending { request_id } => {
                let bound = files
                    .preparations
                    .lock()
                    .bound_group(&request_id)
                    .ok_or(Failure::UnknownGroup)?;
                if let Some(group) = bound {
                    let matches = match &self.group {
                        Some(Group::Download { id, .. }) | Some(Group::Draft { id, .. }) => {
                            id == &group
                        }
                        Some(Group::Upload(group_state)) => group_state.id == group,
                        None => false,
                    };
                    if !matches {
                        return Err(Failure::UnknownGroup);
                    }
                    let committed = match &self.group {
                        Some(Group::Upload(upload)) => Some((
                            upload.publication.clone(),
                            upload.confirmed.clone(),
                            upload.manifest.total_bytes,
                        )),
                        _ => None,
                    };
                    let cleanup = self.cancel(files).await;
                    if cleanup.is_ok() {
                        files.preparations.lock().retire_group(&group);
                    }
                    if let Some((publication, confirmed, total_bytes)) = committed {
                        if publication
                            .lock()
                            .as_ref()
                            .is_some_and(FolderExportPublication::was_published)
                        {
                            return Ok(FolderOutcome::Completed {
                                group_id: group,
                                total_bytes,
                                confirmation: if cleanup.is_ok()
                                    && confirmed.load(Ordering::Acquire)
                                {
                                    FolderConfirmation::Confirmed
                                } else {
                                    tracing::warn!("Published folder cleanup or durability remains unconfirmed");
                                    FolderConfirmation::PublishedUnconfirmed
                                },
                            });
                        }
                    }
                    cleanup?;
                }
                Ok(FolderOutcome::CancelledPending { request_id })
            }
            FolderOperation::Cancel { group_id } => {
                let matches = match &self.group {
                    Some(Group::Download { id, .. }) | Some(Group::Draft { id, .. }) => {
                        id == &group_id
                    }
                    Some(Group::Upload(group)) => group.id == group_id,
                    None => false,
                };
                if !matches {
                    return Err(Failure::UnknownGroup);
                }
                let committed = match &self.group {
                    Some(Group::Upload(group)) => Some((
                        group.publication.clone(),
                        group.confirmed.clone(),
                        group.manifest.total_bytes,
                    )),
                    _ => None,
                };
                let result = self.cancel(files).await;
                if let Some((publication, confirmed, total_bytes)) = committed {
                    if publication
                        .lock()
                        .as_ref()
                        .is_some_and(FolderExportPublication::was_published)
                    {
                        return Ok(FolderOutcome::Completed {
                            group_id,
                            total_bytes,
                            confirmation: if result.is_ok() && confirmed.load(Ordering::Acquire) {
                                FolderConfirmation::Confirmed
                            } else {
                                tracing::warn!(
                                    "Published folder cleanup or durability remains unconfirmed"
                                );
                                FolderConfirmation::PublishedUnconfirmed
                            },
                        });
                    }
                }
                result.map(|()| FolderOutcome::Cancelled { group_id })
            }
        }
    }
}
fn header(manifest: &FolderManifest) -> FolderHeader {
    FolderHeader {
        root_name: manifest.root_name.clone(),
        total_entries: manifest.entries.len() as u32,
        total_bytes: manifest.total_bytes,
    }
}
fn selected_home(path: &str, allow_home: bool) -> std::result::Result<(PathBuf, PathBuf), Failure> {
    let anchor = lumina_core::file_browser::home_directory().ok_or(Failure::SourceUnavailable)?;
    let requested = Path::new(path);
    let relative = if requested.is_absolute() {
        requested
            .strip_prefix(&anchor)
            .map_err(|_| Failure::SourceUnavailable)?
    } else {
        requested
    };
    if (!allow_home && relative.as_os_str().is_empty())
        || relative
            .components()
            .any(|component| !matches!(component, Component::Normal(_)))
    {
        return Err(Failure::SourceUnavailable);
    }
    lumina_core::file_browser::validate_remote_file_path(&anchor.join(relative), &anchor)
        .map_err(|_| Failure::PermissionDenied)?;
    Ok((anchor, relative.to_owned()))
}
