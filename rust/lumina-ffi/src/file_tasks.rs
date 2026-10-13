//! Bounded transfer state owned by one native viewer. No callback runs under ENGINE.
use crate::transport_registry::TransportLease;
use crate::types::LuminaFileTransferDirection as Direction;
use crate::types::{
    FileTransferCallback, LuminaFileTransfer, LuminaFileTransferFailure as Failure,
    LuminaFileTransferState as State,
};
use lumina_core::control::{
    FileStartPayload, FileTransferFailure as WireFailure, FileTransferResponse,
    FileTransferState as WireState,
};
use lumina_core::file_transfer::FileTransferReceiver;
use lumina_transport::file_transfers::FileTransferCredit;
use parking_lot::{Condvar, Mutex};
use std::collections::VecDeque;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};
use std::time::{Duration, Instant};

#[cfg(unix)]
mod folders;

const RETAINED: usize = 64;
const ACTIVE: usize = 8;
const RECEIVER_DEADLINE: Duration = Duration::from_secs(30);

pub(crate) struct FileTask {
    pub(crate) transport: TransportLease,
    cancelled: AtomicBool,
    changed: Condvar,
    sender_credit: Mutex<FileTransferCredit>,
    worker_active: AtomicBool,
    total_known: AtomicBool,
    receiver: Mutex<FileTransferReceiver>,
    received_owner_active: Arc<Mutex<bool>>,
    received_task_active: Mutex<bool>,
    last_progress: Mutex<Instant>,
    record: Mutex<LuminaFileTransfer>,
    publication_accepted: AtomicBool,
    self_ref: std::sync::OnceLock<std::sync::Weak<FileTask>>,
    #[cfg(unix)]
    publication_notifier: DownloadPublicationNotifier,
    unpublished_receipt: Mutex<Option<Arc<lumina_core::file_transfer::CommittedReceivedFile>>>,
    #[cfg(unix)]
    receipt_reservation: Option<crate::received_catalog::PublicationReservation>,
    deferred_terminal: Mutex<Option<LuminaFileTransfer>>,
    #[cfg(unix)]
    folder_changed: tokio::sync::Notify,
}
impl FileTask {
    pub(crate) fn id(&self) -> String {
        self.record.lock().transfer_id.clone()
    }
    pub(crate) fn is_folder(&self) -> bool {
        self.record.lock().item_kind == crate::types::LuminaTransferItemKind::Folder
    }
    pub(crate) fn cancelled(&self) -> bool {
        self.cancelled.load(Ordering::Acquire)
    }
    pub(crate) fn cancel(&self) {
        if self.publication_accepted.load(Ordering::Acquire) {
            return;
        }
        self.cancelled.store(true, Ordering::Release);
        #[cfg(unix)]
        self.folder_changed.notify_waiters();
    }
    pub(crate) fn timed_out(&self) -> bool {
        self.record.lock().error == Some(Failure::TimedOut)
    }
}
pub(crate) struct FileTasks {
    entries: Arc<Mutex<VecDeque<Arc<FileTask>>>>,
    callback: Arc<Mutex<Option<Arc<dyn FileTransferCallback>>>>,
    received_owner_active: Arc<Mutex<bool>>,
    notifications: Arc<FileNotifications>,
    #[cfg(test)]
    notification_probe: Arc<Mutex<Option<Arc<NotificationSnapshotHold>>>>,
    #[cfg(test)]
    notification_attempt_watch:
        Mutex<Option<(String, std::sync::mpsc::Sender<LuminaFileTransfer>)>>,
    #[cfg(unix)]
    folders: folders::FolderJobs,
}
impl Default for FileTasks {
    fn default() -> Self {
        let entries = Arc::new(Mutex::new(VecDeque::new()));
        let callback = Arc::new(Mutex::new(None));
        let received_owner_active = Arc::new(Mutex::new(true));
        #[cfg(test)]
        let notification_probe = Arc::new(Mutex::new(None));
        let notifications = Arc::new(FileNotifications {
            entries: Arc::downgrade(&entries),
            callback: Arc::downgrade(&callback),
            owner: Arc::downgrade(&received_owner_active),
            pending: AtomicBool::new(false),
            delivery: Mutex::new(NotificationDelivery { last: None }),
            #[cfg(test)]
            probe: Arc::downgrade(&notification_probe),
        });
        Self {
            entries,
            callback,
            received_owner_active,
            notifications,
            #[cfg(test)]
            notification_probe,
            #[cfg(test)]
            notification_attempt_watch: Mutex::new(None),
            #[cfg(unix)]
            folders: folders::FolderJobs::default(),
        }
    }
}
impl FileTasks {
    /// Only a short publication gate is taken; no task record, receiver, or filesystem operation.
    pub(crate) fn retire_received_owner(&self) {
        *self.received_owner_active.lock() = false;
    }
    pub(crate) fn set_callback(&self, callback: Arc<dyn FileTransferCallback>) {
        let retired = self.callback.lock().replace(callback);
        drop(retired);
        self.notify();
    }
    pub(crate) fn snapshot(&self) -> Vec<LuminaFileTransfer> {
        self.entries
            .lock()
            .iter()
            .map(|task| task.record.lock().clone())
            .collect()
    }
    pub(crate) fn admit(
        &self,
        record: LuminaFileTransfer,
        transport: TransportLease,
        worker: bool,
    ) -> Result<Arc<FileTask>, crate::errors::LuminaFfiError> {
        let mut entries = self.entries.lock();
        if entries
            .iter()
            .filter(|task| !task.record.lock().state.is_terminal())
            .count()
            >= ACTIVE
        {
            return Err(crate::errors::LuminaFfiError::FileTransfer);
        }
        while entries.len() >= RETAINED {
            let index = entries
                .iter()
                .position(|task| task.record.lock().state.is_terminal())
                .ok_or(crate::errors::LuminaFfiError::FileTransfer)?;
            if let Some(retired) = entries.remove(index) {
                retired.receiver.lock().revoke_committed_files();
            }
        }
        #[cfg(unix)]
        let receipt_reservation = if record.direction == Direction::Download
            && record.item_kind == crate::types::LuminaTransferItemKind::File
        {
            Some(crate::received_catalog::reserve_download_completion(
                transport.generation(),
            )?)
        } else {
            None
        };
        let task = Arc::new(FileTask {
            transport,
            cancelled: AtomicBool::new(false),
            changed: Condvar::new(),
            sender_credit: Mutex::new(FileTransferCredit::new(record.total_bytes)),
            worker_active: AtomicBool::new(worker),
            total_known: AtomicBool::new(
                record.direction == crate::types::LuminaFileTransferDirection::Upload,
            ),
            receiver: Mutex::new(FileTransferReceiver::default()),
            received_owner_active: self.received_owner_active.clone(),
            received_task_active: Mutex::new(true),
            last_progress: Mutex::new(Instant::now()),
            record: Mutex::new(record),
            publication_accepted: AtomicBool::new(false),
            self_ref: std::sync::OnceLock::new(),
            #[cfg(unix)]
            publication_notifier: DownloadPublicationNotifier {
                notifications: Arc::downgrade(&self.notifications),
            },
            unpublished_receipt: Mutex::new(None),
            #[cfg(unix)]
            receipt_reservation,
            deferred_terminal: Mutex::new(None),
            #[cfg(unix)]
            folder_changed: tokio::sync::Notify::new(),
        });
        let _ = task.self_ref.set(Arc::downgrade(&task));
        entries.push_back(task.clone());
        drop(entries);
        self.notify();
        Ok(task)
    }
    pub(crate) fn find(&self, id: &str) -> Option<Arc<FileTask>> {
        self.entries
            .lock()
            .iter()
            .find(|task| task.record.lock().transfer_id == id)
            .cloned()
    }
    pub(crate) fn cancel(&self, id: &str) -> Result<Arc<FileTask>, crate::errors::LuminaFfiError> {
        let task = self
            .find(id)
            .ok_or(crate::errors::LuminaFfiError::FileTransfer)?;
        let mut record = task.record.lock();
        if task.publication_accepted.load(Ordering::Acquire) {
            return Err(crate::errors::LuminaFfiError::InvalidInput(
                "This download has completed and is finishing. It cannot be cancelled.".into(),
            ));
        }
        if record.state.is_terminal() || task.deferred_terminal.lock().is_some() {
            return Err(crate::errors::LuminaFfiError::FileTransfer);
        }
        task.cancel();
        record.state = State::Cancelling;
        if record.item_kind == crate::types::LuminaTransferItemKind::Folder {
            *task.received_task_active.lock() = false;
        } else if record.direction == Direction::Download {
            if task.total_known.load(Ordering::Acquire) {
                let response = task.receiver.lock().cancel(id);
                Self::apply_response_locked(&task, &mut record, &response, true);
            } else {
                // No destination or worker exists before FILE_START. Late starts are rejected
                // by this same retained terminal task instead of opening a new local file.
                record.state = State::Cancelled;
                record.error = None;
                record.can_cancel = false;
            }
        }
        drop(record);
        self.notify();
        Ok(task)
    }
    pub(crate) fn receive_start(
        &self,
        transport: &TransportLease,
        start: &FileStartPayload,
    ) -> FileTransferResponse {
        let Some(task) = self.download_task(transport, &start.transfer_id) else {
            return unknown(&start.transfer_id, start.total_bytes);
        };
        let mut record = task.record.lock();
        let response = if record.state.is_terminal()
            || task.deferred_terminal.lock().is_some()
            || task.total_known.load(Ordering::Acquire)
        {
            task.receiver.lock().reject(
                &start.transfer_id,
                record.total_bytes,
                WireFailure::InvalidTransfer,
            )
        } else {
            record.total_bytes = start.total_bytes;
            record.file_name = start.file_name.clone();
            task.total_known.store(true, Ordering::Release);
            let mut receiver = task.receiver.lock();
            let accepted = receiver.start(start, None);
            if task.cancelled() && accepted.state == WireState::Accepted {
                receiver.cancel(&start.transfer_id)
            } else {
                accepted
            }
        };
        Self::apply_response_locked(&task, &mut record, &response, true);
        drop(record);
        self.notify();
        response
    }
    pub(crate) fn receive_chunk(
        &self,
        transport: &TransportLease,
        id: &str,
        offset: u64,
        eof: bool,
        data: &[u8],
    ) -> FileTransferResponse {
        let Some(task) = self.download_task(transport, id) else {
            return unknown(id, 0);
        };
        let mut record = task.record.lock();
        let response = if record.state.is_terminal() || task.deferred_terminal.lock().is_some() {
            task.receiver
                .lock()
                .reject(id, record.total_bytes, WireFailure::InvalidTransfer)
        } else if task.cancelled() {
            task.receiver.lock().cancel(id)
        } else {
            task.receiver.lock().chunk(id, offset, eof, data)
        };
        Self::apply_response_locked(&task, &mut record, &response, true);
        drop(record);
        self.notify();
        response
    }
    pub(crate) fn receive_cancel(
        &self,
        transport: &TransportLease,
        id: &str,
    ) -> FileTransferResponse {
        let Some(task) = self.download_task(transport, id) else {
            return unknown(id, 0);
        };
        let mut record = task.record.lock();
        let response = task.receiver.lock().cancel(id);
        Self::apply_response_locked(&task, &mut record, &response, true);
        drop(record);
        self.notify();
        response
    }
    fn download_task(&self, transport: &TransportLease, id: &str) -> Option<Arc<FileTask>> {
        let task = self.find(id)?;
        let valid = task.transport.generation() == transport.generation() && {
            let record = task.record.lock();
            record.direction == Direction::Download
                && record.item_kind == crate::types::LuminaTransferItemKind::File
        };
        valid.then_some(task)
    }
    pub(crate) fn response(&self, transport: &TransportLease, response: FileTransferResponse) {
        let Some(task) = self.find(&response.transfer_id) else {
            return;
        };
        if task.transport.generation() != transport.generation() || response.validate().is_err() {
            return;
        }
        let mut record = task.record.lock();
        if record.state.is_terminal()
            || task.deferred_terminal.lock().is_some()
            || record.item_kind == crate::types::LuminaTransferItemKind::Folder
        {
            return;
        }
        let response = if record.direction == Direction::Download {
            // Only a local receiver can certify completion. A sending peer may abort it.
            if !matches!(response.state, WireState::Failed | WireState::Cancelled) {
                return;
            }
            task.receiver.lock().remote_terminal(response)
        } else {
            if !task.sender_credit.lock().acknowledge(&response) {
                return;
            }
            response
        };
        Self::apply_response_locked(&task, &mut record, &response, false);
        drop(record);
        self.notify();
    }
    fn apply_response_locked(
        task: &FileTask,
        record: &mut LuminaFileTransfer,
        response: &FileTransferResponse,
        local_receiver: bool,
    ) {
        let download = record.direction == Direction::Download;
        if task.publication_accepted.load(Ordering::Acquire)
            || response.validate().is_err()
            || (local_receiver && !download)
            || (download
                && !local_receiver
                && !matches!(response.state, WireState::Failed | WireState::Cancelled))
            || record.state.is_terminal()
            || task.deferred_terminal.lock().is_some()
            || (task.total_known.load(Ordering::Acquire)
                && response.total_bytes != record.total_bytes)
            || (!task.total_known.load(Ordering::Acquire)
                && !matches!(response.state, WireState::Failed | WireState::Cancelled))
            || response.bytes_received < record.bytes_transferred
        {
            return;
        }
        let mut next = record.clone();
        next.total_bytes = response.total_bytes;
        next.bytes_transferred = response.bytes_received;
        next.state = match response.state {
            WireState::Accepted | WireState::Progress => State::Transferring,
            WireState::Completed => State::Completed,
            WireState::Failed => State::Failed,
            WireState::Cancelled => State::Cancelled,
        };
        next.error = response.error.map(Failure::from);
        next.received_file_token = None;
        if download && local_receiver && next.state == State::Completed {
            let receipt = task
                .receiver
                .lock()
                .take_committed_file(&record.transfer_id);
            #[cfg(unix)]
            {
                let accepted = receipt.as_ref().is_some_and(|receipt| {
                    let Some(reservation) = &task.receipt_reservation else {
                        return false;
                    };
                    let weak = task.self_ref.get().cloned().unwrap_or_default();
                    let notifier = task.publication_notifier.clone();
                    reservation.accept(
                        &task.transport,
                        &task.received_owner_active,
                        &task.received_task_active,
                        record.file_name.clone(),
                        receipt.clone(),
                        Arc::new(move |result| finish_local_download(&weak, &notifier, result)),
                    )
                });
                if accepted {
                    task.publication_accepted.store(true, Ordering::Release);
                    next.state = State::SavingReceivedFile;
                    next.error = None;
                    next.can_cancel = false;
                } else {
                    *task.unpublished_receipt.lock() = receipt;
                    next.state = State::Interrupted;
                    next.error = Some(Failure::Disconnected);
                    next.can_cancel = false;
                }
            }
            #[cfg(not(unix))]
            {
                next.received_file_token = receipt.and_then(|receipt| {
                    crate::received_file::publish_local_received_file(
                        &task.transport,
                        &task.received_owner_active,
                        &task.received_task_active,
                        record.file_name.clone(),
                        receipt,
                    )
                });
                if next.received_file_token.is_none() {
                    next.state = State::Interrupted;
                    next.error = Some(Failure::Disconnected);
                }
                next.can_cancel = false;
            }
        }

        if !task.cancelled()
            && (next.bytes_transferred > record.bytes_transferred
                || (response.state == WireState::Accepted
                    && matches!(record.state, State::Pending | State::WaitingForReceiver)))
        {
            *task.last_progress.lock() = Instant::now();
        }
        if next.state.is_terminal() {
            #[cfg(unix)]
            if let Some(reservation) = &task.receipt_reservation {
                reservation.release_reserved();
            }
            next.can_cancel = false;
            task.cancel();
            if task.worker_active.load(Ordering::Acquire) {
                *task.deferred_terminal.lock() = Some(next);
                record.can_cancel = false;
                return;
            }
        } else if record.state == State::Cancelling
            && !task.publication_accepted.load(Ordering::Acquire)
        {
            next.state = State::Cancelling;
        }
        *record = next;
    }
    pub(crate) fn failed(&self, task: &FileTask, state: State, failure: Failure) {
        let mut record = task.record.lock();
        Self::fail_locked(task, &mut record, state, failure);
        drop(record);
        self.notify();
    }
    fn fail_locked(
        task: &FileTask,
        record: &mut LuminaFileTransfer,
        state: State,
        failure: Failure,
    ) {
        if task.publication_accepted.load(Ordering::Acquire) {
            return;
        }
        #[cfg(unix)]
        if let Some(reservation) = &task.receipt_reservation {
            reservation.release_reserved();
        }

        if record.state.is_terminal() || task.deferred_terminal.lock().is_some() {
            return;
        }
        let mut terminal = record.clone();
        terminal.state = state;
        terminal.error = Some(failure);
        terminal.can_cancel = false;
        task.cancel();
        if task.worker_active.load(Ordering::Acquire) || record.direction == Direction::Download {
            *task.deferred_terminal.lock() = Some(terminal);
            record.can_cancel = false;
        } else {
            *record = terminal;
        }
    }
    pub(crate) fn worker_finished(&self, task: &FileTask) {
        let mut record = task.record.lock();
        task.worker_active.store(false, Ordering::Release);
        if let Some(terminal) = task.deferred_terminal.lock().take() {
            if !record.state.is_terminal() {
                *record = terminal;
            }
        } else if !record.state.is_terminal() && record.state != State::Cancelling {
            record.state = State::WaitingForReceiver;
        }
        drop(record);
        self.notify();
    }
    pub(crate) fn wait_upload_credit(
        &self,
        task: &FileTask,
        offset: u64,
        length: usize,
        eof: bool,
    ) -> Result<(), crate::errors::LuminaFfiError> {
        let mut record = task.record.lock();
        loop {
            if !task.transport.is_active() {
                Self::fail_locked(task, &mut record, State::Interrupted, Failure::Disconnected);
                drop(record);
                self.notify();
                return Err(crate::errors::LuminaFfiError::NotInitialized);
            }
            if task.cancelled()
                || record.state.is_terminal()
                || task.deferred_terminal.lock().is_some()
            {
                return Err(crate::errors::LuminaFfiError::FileTransfer);
            }
            if task
                .sender_credit
                .lock()
                .reserve(offset, length, eof)
                .map_err(|_| crate::errors::LuminaFfiError::FileTransfer)?
            {
                return Ok(());
            }
            let end = *task.last_progress.lock() + RECEIVER_DEADLINE;
            let now = Instant::now();
            if now >= end {
                Self::fail_locked(task, &mut record, State::Failed, Failure::TimedOut);
                drop(record);
                self.notify();
                return Err(crate::errors::LuminaFfiError::Timeout(
                    "File receiver stopped acknowledging progress.".into(),
                ));
            }
            // Transport retirement is also observed within the existing 100 ms
            // bound. Valid ACK/cancel callbacks wake this exact task immediately.
            task.changed
                .wait_for(&mut record, (end - now).min(Duration::from_millis(100)));
        }
    }
    pub(crate) fn wait_terminal(&self, task: &FileTask) {
        self.wait_terminal_for(task, RECEIVER_DEADLINE);
    }
    pub(crate) fn wait_terminal_for(&self, task: &FileTask, inactivity: Duration) {
        let mut record = task.record.lock();
        while !record.state.is_terminal() {
            if !task.transport.is_active() {
                Self::fail_locked(task, &mut record, State::Interrupted, Failure::Disconnected);
                drop(record);
                self.notify();
                return;
            }
            let end = *task.last_progress.lock() + inactivity;
            let now = Instant::now();
            if now >= end {
                // Mark expiry while holding the same lock as accepted local progress.
                Self::fail_locked(task, &mut record, State::Failed, Failure::TimedOut);
                drop(record);
                self.notify();
                return;
            }
            task.changed
                .wait_for(&mut record, (end - now).min(Duration::from_millis(100)));
        }
    }
    pub(crate) fn interrupt_transport(&self, generation: u64) {
        let tasks: Vec<_> = self.entries.lock().iter().cloned().collect();
        // Reject a racing EOF before waiting for any receiver/record disk operation,
        // even when a pump has not explicitly invalidated its transport lease yet.
        for task in &tasks {
            if task.transport.generation() == generation {
                *task.received_task_active.lock() = false;
            }
        }
        for task in &tasks {
            if task.transport.generation() == generation {
                if task.publication_accepted.load(Ordering::Acquire) {
                    continue;
                }
                let mut record = task.record.lock();
                if task.publication_accepted.load(Ordering::Acquire) {
                    continue;
                }
                task.receiver.lock().revoke_committed_files();
                if !record.state.is_terminal() {
                    task.cancel();
                    let mut terminal = record.clone();
                    terminal.state = State::Interrupted;
                    terminal.error = Some(Failure::Disconnected);
                    terminal.can_cancel = false;
                    if task.worker_active.load(Ordering::Acquire)
                        || record.direction == Direction::Download
                    {
                        let mut pending = task.deferred_terminal.lock();
                        if pending.is_none() {
                            *pending = Some(terminal);
                        }
                        record.can_cancel = false;
                    } else {
                        *record = terminal;
                    }
                }
            }
        }
        for task in &tasks {
            task.changed.notify_all();
        }
    }
    fn finalize_downloads(&self) {
        // Called outside ENGINE; release the task table before filesystem work or foreign callbacks.
        let tasks: Vec<_> = self.entries.lock().iter().cloned().collect();
        for task in tasks {
            let mut record = task.record.lock();
            if record.direction != Direction::Download
                || record.item_kind == crate::types::LuminaTransferItemKind::Folder
                || task.worker_active.load(Ordering::Acquire)
                || task.publication_accepted.load(Ordering::Acquire)
            {
                continue;
            }
            let Some(mut terminal) = task.deferred_terminal.lock().take() else {
                continue;
            };
            if record.state.is_terminal() {
                continue;
            }
            let wanted = if terminal.error == Some(Failure::TimedOut) {
                WireFailure::TimedOut
            } else {
                WireFailure::InvalidTransfer
            };
            let response =
                task.receiver
                    .lock()
                    .reject(&record.transfer_id, record.total_bytes, wanted);
            terminal.bytes_transferred = response.bytes_received;
            terminal.total_bytes = response.total_bytes;
            match response.state {
                WireState::Completed => {
                    terminal.state = State::Completed;
                    terminal.error = None;
                }
                WireState::Cancelled => {
                    terminal.state = State::Cancelled;
                    terminal.error = None;
                }
                _ if response.error != Some(wanted) => {
                    terminal.state = State::Failed;
                    terminal.error = response.error.map(Failure::from);
                }
                _ => {}
            }
            *record = terminal;
        }
    }
    pub(crate) fn notify(&self) {
        self.finalize_downloads();
        // Failed publication owns one genuine EOF reader until all task/authority gates release.
        let tasks: Vec<_> = self.entries.lock().iter().cloned().collect();
        for task in tasks {
            let unpublished = task.unpublished_receipt.lock().take();
            if let Some(receipt) = unpublished {
                receipt.revoke();
            }
        }
        for task in self.entries.lock().iter() {
            task.changed.notify_all();
        }
        #[cfg(test)]
        let failed_attempt = self.capture_failed_notification_attempt_for_test();
        self.notifications.notify();
        #[cfg(test)]
        if let Some((returned, genuine_terminal)) = failed_attempt {
            let _ = returned.send(genuine_terminal);
        }
    }
}

// Opt-in acceptance probe holds a genuinely captured nonterminal snapshot.
// It never changes task state or callback data, and owns no production thread.
#[cfg(test)]
pub(crate) struct NotificationSnapshotHold {
    id: String,
    state: Mutex<(bool, bool)>,
    changed: Condvar,
}
#[cfg(test)]
impl NotificationSnapshotHold {
    pub(crate) fn wait_until_entered(&self, bound: Duration) -> bool {
        let end = Instant::now() + bound;
        let mut state = self.state.lock();
        while !state.0 {
            let Some(remaining) = end.checked_duration_since(Instant::now()) else {
                return false;
            };
            self.changed.wait_for(&mut state, remaining);
        }
        true
    }
    pub(crate) fn release(&self) {
        self.state.lock().1 = true;
        self.changed.notify_all();
    }
    fn hold(&self) {
        let mut state = self.state.lock();
        state.0 = true;
        self.changed.notify_all();
        while !state.1 {
            self.changed.wait(&mut state);
        }
    }
}
#[cfg(test)]
fn hold_notification_snapshot(
    probe: &Mutex<Option<Arc<NotificationSnapshotHold>>>,
    snapshot: &[LuminaFileTransfer],
) {
    let hold = {
        let mut probe = probe.lock();
        if probe.as_ref().is_some_and(|hold| {
            snapshot
                .iter()
                .any(|row| row.transfer_id == hold.id && !row.state.is_terminal())
        }) {
            probe.take()
        } else {
            None
        }
    };
    if let Some(hold) = hold {
        hold.hold();
    }
}
#[cfg(test)]
impl FileTasks {
    /// Observe one exact-ID genuine Failed notification attempt returning.
    /// The row is read before invoking the unchanged delivery algorithm; it is
    /// never substituted for callback data, and no record/state is modified.
    pub(crate) fn watch_failed_notification_return_for_test(
        &self,
        id: &str,
    ) -> std::sync::mpsc::Receiver<LuminaFileTransfer> {
        let (send, receive) = std::sync::mpsc::channel();
        *self.notification_attempt_watch.lock() = Some((id.into(), send));
        receive
    }
    fn capture_failed_notification_attempt_for_test(
        &self,
    ) -> Option<(
        std::sync::mpsc::Sender<LuminaFileTransfer>,
        LuminaFileTransfer,
    )> {
        let mut watch = self.notification_attempt_watch.lock();
        let (id, _) = watch.as_ref()?;
        let row = self
            .snapshot()
            .into_iter()
            .find(|row| &row.transfer_id == id && row.state == State::Failed)?;
        let (_, returned) = watch.take()?;
        Some((returned, row))
    }
    pub(crate) fn hold_next_notification_snapshot_for_test(
        &self,
        id: &str,
    ) -> Arc<NotificationSnapshotHold> {
        let hold = Arc::new(NotificationSnapshotHold {
            id: id.into(),
            state: Mutex::new((false, false)),
            changed: Condvar::new(),
        });
        *self.notification_probe.lock() = Some(hold.clone());
        hold
    }
}

// One bounded latest-snapshot lane serves normal task changes and asynchronous
// receipt publication. No delivery queue or extra worker is introduced.
struct NotificationDelivery {
    // Weak callback custody cannot retain a replaced foreign callback owner.
    last: Option<(
        std::sync::Weak<dyn FileTransferCallback>,
        Vec<LuminaFileTransfer>,
    )>,
}
struct FileNotifications {
    entries: std::sync::Weak<Mutex<VecDeque<Arc<FileTask>>>>,
    callback: std::sync::Weak<Mutex<Option<Arc<dyn FileTransferCallback>>>>,
    owner: std::sync::Weak<Mutex<bool>>,
    pending: AtomicBool,
    delivery: Mutex<NotificationDelivery>,
    #[cfg(test)]
    probe: std::sync::Weak<Mutex<Option<Arc<NotificationSnapshotHold>>>>,
}
impl FileNotifications {
    fn notify(&self) {
        self.pending.store(true, Ordering::Release);
        loop {
            // Concurrent and reentrant producers leave one dirty bit and return;
            // no control/source/catalog worker waits for foreign callback code.
            let Some(mut delivery) = self.delivery.try_lock() else {
                return;
            };
            while self.pending.swap(false, Ordering::AcqRel) {
                let Some(owner) = self.owner.upgrade() else {
                    continue;
                };
                if !*owner.lock() {
                    continue;
                }
                let Some(entries) = self.entries.upgrade() else {
                    continue;
                };
                let Some(callback_slot) = self.callback.upgrade() else {
                    continue;
                };
                let Some(callback) = callback_slot.lock().clone() else {
                    continue;
                };
                // Capture under the unique delivery owner, then release every
                // table/record/authority guard before touching foreign code.
                let snapshot: Vec<_> = entries
                    .lock()
                    .iter()
                    .map(|task| task.record.lock().clone())
                    .collect();
                #[cfg(test)]
                if let Some(probe) = self.probe.upgrade() {
                    hold_notification_snapshot(&probe, &snapshot);
                }
                if !*owner.lock() {
                    continue;
                }
                let still_current = callback_slot
                    .lock()
                    .as_ref()
                    .is_some_and(|current| Arc::ptr_eq(current, &callback));
                if !still_current {
                    // set_callback marks dirty too; retain the latest request
                    // even if replacement raced with the captured snapshot.
                    self.pending.store(true, Ordering::Release);
                    continue;
                }
                let weak = Arc::downgrade(&callback);
                if delivery.last.as_ref().is_some_and(|(last_callback, last)| {
                    last_callback.ptr_eq(&weak) && last == &snapshot
                }) {
                    // An unchanged reentrant notify must stop rather than
                    // repeatedly calling the same foreign callback forever.
                    continue;
                }
                delivery.last = Some((weak, snapshot.clone()));
                // Retirement observed above rejects obsolete work before
                // admission. An admitted call may still race later retirement.
                callback.on_transfers_changed(snapshot);
            }
            // A producer may mark pending after our final swap but lose
            // try_lock before this unlock. Recheck after releasing the lane;
            // otherwise that final update could have no delivery owner.
            drop(delivery);
            if !self.pending.load(Ordering::Acquire) {
                return;
            }
        }
    }
}

#[cfg(unix)]
#[derive(Clone)]
struct DownloadPublicationNotifier {
    notifications: std::sync::Weak<FileNotifications>,
}
#[cfg(unix)]
impl DownloadPublicationNotifier {
    fn notify(&self) {
        // Accepted publication belongs to local storage after receipt acceptance.
        // A network interruption must not hide its actual outcome from the UI.
        // FileNotifications still checks live owner and callback custody before delivery.
        if let Some(notifications) = self.notifications.upgrade() {
            notifications.notify();
        }
    }
}
#[cfg(unix)]
fn finish_local_download(
    weak: &std::sync::Weak<FileTask>,
    notifier: &DownloadPublicationNotifier,
    result: Result<String, crate::errors::LuminaFfiError>,
) {
    let Some(task) = weak.upgrade() else {
        return;
    };
    {
        let mut record = task.record.lock();
        if !task.publication_accepted.load(Ordering::Acquire) {
            return;
        }
        match result {
            Ok(token) => {
                record.state = State::Completed;
                record.error = None;
                record.received_file_token = Some(token);
            }
            Err(_) => {
                record.state = State::SavingReceivedFile;
                record.error = Some(Failure::WriteFailed);
            }
        }
        record.can_cancel = false;
    }
    task.changed.notify_all();
    notifier.notify();
}

fn unknown(id: &str, total: u64) -> FileTransferResponse {
    FileTransferResponse {
        transfer_id: id.into(),
        bytes_received: 0,
        total_bytes: total,
        state: WireState::Failed,
        error: Some(WireFailure::UnknownTransfer),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::engine::SessionLease;
    use crate::transport_registry::{NativeTransportKind, TransportRegistry};
    use crate::types::LuminaFileTransferDirection;
    fn task(worker: bool) -> (FileTasks, Arc<FileTask>, TransportRegistry) {
        let mut registry = TransportRegistry::default();
        let transport = registry
            .open(SessionLease::new(70001), NativeTransportKind::Quic)
            .unwrap();
        let tasks = FileTasks::default();
        let task = tasks
            .admit(
                LuminaFileTransfer {
                    item_kind: crate::types::LuminaTransferItemKind::File,
                    folder_confirmation: None,
                    received_folder_token: None,
                    transfer_id: "terminal-order".into(),
                    bytes_transferred: 0,
                    total_bytes: 4,
                    state: State::Pending,
                    error: None,
                    file_name: "owned.txt".into(),
                    direction: LuminaFileTransferDirection::Upload,
                    can_cancel: true,
                    received_file_token: None,
                },
                transport,
                worker,
            )
            .unwrap();
        (tasks, task, registry)
    }
    #[cfg(unix)]
    fn committed_app_fixture(
        task: &FileTask,
    ) -> (
        Arc<lumina_core::file_transfer::CommittedReceivedFile>,
        std::path::PathBuf,
    ) {
        static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(1);
        let directory = std::env::temp_dir().join(format!(
            "lumina-receipt-app-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        let start = FileStartPayload {
            transfer_id: task.id(),
            file_name: "file.txt".into(),
            total_bytes: 4,
            direction: "download".into(),
            remote_path: None,
        };
        let mut receiver = task.receiver.lock();
        assert_eq!(
            receiver.start(&start, Some(&directory)).state,
            WireState::Accepted
        );
        assert_eq!(
            receiver.chunk(&start.transfer_id, 0, true, b"data").state,
            WireState::Completed
        );
        (
            receiver.take_committed_file(&start.transfer_id).unwrap(),
            directory,
        )
    }
    #[cfg(unix)]
    struct PublishedToken(String);
    #[cfg(unix)]
    impl Drop for PublishedToken {
        fn drop(&mut self) {
            let _ = crate::received_file::forget_local_received_file(self.0.clone());
        }
    }
    #[cfg(not(unix))]
    #[test]
    fn non_unix_genuine_completed_download_retains_same_process_offline_reader() {
        let _serial = crate::engine::lock_engine_tests();
        struct RestoreIncoming(std::path::PathBuf);
        impl Drop for RestoreIncoming {
            fn drop(&mut self) {
                let _ = lumina_core::file_transfer::set_incoming_directory(&self.0);
            }
        }
        let previous = RestoreIncoming(lumina_core::file_transfer::incoming_directory().unwrap());
        let directory =
            std::env::temp_dir().join(format!("lumina-nonunix-received-{}", std::process::id()));
        std::fs::create_dir_all(&directory).unwrap();
        lumina_core::file_transfer::set_incoming_directory(&directory).unwrap();
        let mut registry = TransportRegistry::default();
        let transport = registry
            .open(SessionLease::new(72820), NativeTransportKind::Quic)
            .unwrap();
        let tasks = FileTasks::default();
        let id = "nonunix-genuine-eof";
        tasks
            .admit(
                LuminaFileTransfer {
                    item_kind: crate::types::LuminaTransferItemKind::File,
                    folder_confirmation: None,
                    received_folder_token: None,
                    transfer_id: id.into(),
                    bytes_transferred: 0,
                    total_bytes: 4,
                    state: State::Pending,
                    error: None,
                    file_name: "source.txt".into(),
                    direction: Direction::Download,
                    can_cancel: true,
                    received_file_token: None,
                },
                transport.clone(),
                false,
            )
            .unwrap();
        let start = FileStartPayload {
            transfer_id: id.into(),
            file_name: "source.txt".into(),
            total_bytes: 4,
            direction: "download".into(),
            remote_path: None,
        };
        assert_eq!(
            tasks.receive_start(&transport, &start).state,
            WireState::Accepted
        );
        assert_eq!(
            tasks.receive_chunk(&transport, id, 0, true, b"data").state,
            WireState::Completed
        );
        let completed = tasks.snapshot().remove(0);
        assert_eq!(completed.state, State::Completed);
        assert!(!completed.can_cancel);
        let token = completed.received_file_token.unwrap();
        registry.close(&transport);
        tasks.interrupt_transport(transport.generation());
        let reader = crate::received_file::open_local_received_file(token.clone()).unwrap();
        assert_eq!(reader.read_chunk(4).unwrap(), b"data");
        crate::received_file::forget_local_received_file(token).unwrap();
        assert!(reader.validate().is_err());
        drop(reader);
        drop(previous);
        std::fs::remove_dir_all(directory).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn genuine_download_accepted_eof_rejects_late_cancel_until_actual_finish() {
        let _serial = crate::engine::lock_engine_tests();
        let catalog = crate::received_catalog::TemporaryCatalog::new();
        struct RestoreIncoming(std::path::PathBuf);
        impl Drop for RestoreIncoming {
            fn drop(&mut self) {
                let _ = lumina_core::file_transfer::set_incoming_directory(&self.0);
            }
        }
        let previous = RestoreIncoming(lumina_core::file_transfer::incoming_directory().unwrap());
        lumina_core::file_transfer::set_incoming_directory(catalog.incoming()).unwrap();
        let mut registry = TransportRegistry::default();
        let transport = registry
            .open(SessionLease::new(72819), NativeTransportKind::Quic)
            .unwrap();
        let tasks = FileTasks::default();
        struct Captured(Arc<(Mutex<Vec<LuminaFileTransfer>>, Condvar)>);
        impl FileTransferCallback for Captured {
            fn on_transfers_changed(&self, rows: Vec<LuminaFileTransfer>) {
                *self.0 .0.lock() = rows;
                self.0 .1.notify_all();
            }
        }
        let snapshots = Arc::new((Mutex::new(Vec::new()), Condvar::new()));
        tasks.set_callback(Arc::new(Captured(snapshots.clone())));
        let id = "accepted-actual-eof";
        let task = tasks
            .admit(
                LuminaFileTransfer {
                    item_kind: crate::types::LuminaTransferItemKind::File,
                    folder_confirmation: None,
                    received_folder_token: None,
                    transfer_id: id.into(),
                    bytes_transferred: 0,
                    total_bytes: 4,
                    state: State::Pending,
                    error: None,
                    file_name: "source.txt".into(),
                    direction: Direction::Download,
                    can_cancel: true,
                    received_file_token: None,
                },
                transport.clone(),
                false,
            )
            .unwrap();
        let start = FileStartPayload {
            transfer_id: id.into(),
            file_name: "source.txt".into(),
            total_bytes: 4,
            direction: "download".into(),
            remote_path: None,
        };
        assert_eq!(
            tasks.receive_start(&transport, &start).state,
            WireState::Accepted
        );
        let held = catalog.hold_next_io();
        assert_eq!(
            tasks.receive_chunk(&transport, id, 0, true, b"data").state,
            WireState::Completed
        );
        let entered = held.wait_entered();
        let before = tasks.snapshot().remove(0);
        let cancelled = tasks.cancel(id);
        let after_cancel = tasks.snapshot().remove(0);
        registry.close(&transport);
        assert!(!transport.is_active());
        tasks.interrupt_transport(transport.generation());
        let after_interrupt = tasks.snapshot().remove(0);
        // Always unblock the real worker before assertions or fixture retirement.
        held.release();
        tasks.wait_terminal_for(&task, Duration::from_secs(1));
        let deadline = std::time::Instant::now() + Duration::from_secs(1);
        let mut latest = snapshots.0.lock();
        while !latest
            .iter()
            .any(|row| row.transfer_id == id && row.state == State::Completed)
        {
            let remaining = deadline.saturating_duration_since(std::time::Instant::now());
            if remaining.is_zero() {
                break;
            }
            snapshots.1.wait_for(&mut latest, remaining);
        }
        assert!(
            latest.iter().any(|row| row.transfer_id == id
                && row.state == State::Completed
                && row.received_file_token.is_some()),
            "Accepted local completion must reach the live callback after transport interruption"
        );
        drop(latest);
        let completed = tasks.snapshot().remove(0);
        assert!(entered);
        assert_eq!(before.state, State::SavingReceivedFile);
        assert!(!before.can_cancel);
        assert!(matches!(
            cancelled,
            Err(crate::errors::LuminaFfiError::InvalidInput(_))
        ));
        assert_eq!(after_cancel.state, State::SavingReceivedFile);
        assert_eq!(after_interrupt.state, State::SavingReceivedFile);
        assert!(!after_cancel.can_cancel && !after_interrupt.can_cancel);
        assert_eq!(completed.state, State::Completed);
        assert!(!completed.can_cancel);
        let token = completed.received_file_token.unwrap();
        let reader = crate::received_file::open_local_received_file(token.clone()).unwrap();
        assert_eq!(reader.read_chunk(4).unwrap(), b"data");
        crate::received_file::forget_local_received_file(token).unwrap();
        drop(reader);
        drop(previous);
        drop(catalog);
    }

    #[cfg(unix)]
    #[test]
    fn actual_owner_close_does_not_wait_for_busy_receiver_or_revoke_completed_app_data() {
        let _serial = crate::engine::lock_engine_tests();
        let _catalog = crate::received_catalog::TemporaryCatalog::new();
        let owner = crate::session_api::NativeViewerSession::open(
            "busy-local-owner".into(),
            None,
            "{}".into(),
        )
        .unwrap();
        let (tasks, transport) = {
            let mut engine = crate::engine::ENGINE.lock();
            let session = engine.session_by_generation(owner.generation()).unwrap();
            engine
                .with_session_mut(&session, |state| {
                    let transport = state
                        .install_transport(&session, NativeTransportKind::Quic)
                        .unwrap();
                    (state.file_tasks.clone(), transport)
                })
                .unwrap()
        };
        let task = tasks
            .admit(
                LuminaFileTransfer {
                    item_kind: crate::types::LuminaTransferItemKind::File,
                    folder_confirmation: None,
                    received_folder_token: None,
                    transfer_id: "busy-original-fd".into(),
                    file_name: "Friendly notes.txt".into(),
                    bytes_transferred: 0,
                    total_bytes: 4,
                    state: State::Pending,
                    error: None,
                    direction: Direction::Download,
                    can_cancel: true,
                    received_file_token: None,
                },
                transport,
                false,
            )
            .unwrap();
        let (receipt, directory) = committed_app_fixture(&task);
        let token = PublishedToken(
            crate::received_file::publish_local_received_file(
                &task.transport,
                &task.received_owner_active,
                &task.received_task_active,
                "Friendly notes.txt".into(),
                receipt.clone(),
            )
            .unwrap(),
        );
        let reader = crate::received_file::open_local_received_file(token.0.clone()).unwrap();
        assert_eq!(reader.read_chunk(2).unwrap(), b"da");
        let record = task.record.lock();
        let receiver = task.receiver.lock();
        let (sent, received) = std::sync::mpsc::channel();
        let worker = std::thread::spawn(move || {
            owner.disconnect().unwrap();
            sent.send(()).unwrap();
        });
        let closed = received.recv_timeout(Duration::from_secs(1)).is_ok();
        // Always release and join, including the regression's failure path.
        drop(receiver);
        drop(record);
        worker.join().unwrap();
        assert!(
            closed,
            "Actual ENGINE close must not acquire receiver or record locks"
        );
        assert!(!task.transport.is_active());
        assert!(receipt.is_active());
        assert_eq!(reader.read_chunk(2).unwrap(), b"ta");
        assert_eq!(
            crate::received_file::open_local_received_file(token.0.clone())
                .unwrap()
                .read_chunk(4)
                .unwrap(),
            b"data"
        );
        drop(token);
        assert!(reader.validate().is_err());
        assert_eq!(std::fs::read(directory.join("file.txt")).unwrap(), b"data");
        std::fs::remove_dir_all(directory).unwrap();
    }
    #[cfg(unix)]
    #[test]
    fn interrupted_task_cannot_publish_a_late_real_receipt_on_a_still_active_transport() {
        let (tasks, task, _registry) = task(false);
        task.record.lock().direction = Direction::Download;
        tasks.interrupt_transport(task.transport.generation());
        assert!(
            task.transport.is_active(),
            "Fixture isolates task retirement from transport invalidation"
        );
        let (receipt, directory) = committed_app_fixture(&task);
        assert!(crate::received_file::publish_local_received_file(
            &task.transport,
            &task.received_owner_active,
            &task.received_task_active,
            "file.txt".into(),
            receipt.clone()
        )
        .is_none());
        assert!(!receipt.is_active());
        assert!(receipt.read_at(0, 4).is_err());
        assert_eq!(std::fs::read(directory.join("file.txt")).unwrap(), b"data");
        std::fs::remove_dir_all(directory).unwrap();
    }
    #[test]
    fn accepted_receiver_completion_survives_transport_interruption_before_worker_release() {
        let (tasks, task, _registry) = task(true);
        tasks.response(
            &task.transport,
            FileTransferResponse {
                transfer_id: task.id(),
                bytes_received: 0,
                total_bytes: 4,
                state: WireState::Accepted,
                error: None,
            },
        );
        tasks.wait_upload_credit(&task, 0, 4, true).unwrap();
        tasks.response(
            &task.transport,
            FileTransferResponse {
                transfer_id: task.id(),
                bytes_received: 4,
                total_bytes: 4,
                state: WireState::Completed,
                error: None,
            },
        );
        assert!(
            !tasks.snapshot()[0].state.is_terminal(),
            "source handle has not been retired yet"
        );
        tasks.interrupt_transport(task.transport.generation());
        tasks.worker_finished(&task);
        assert_eq!(tasks.snapshot()[0].state, State::Completed);
        assert_eq!(tasks.snapshot()[0].error, None);
        tasks.failed(&task, State::Interrupted, Failure::Disconnected);
        assert_eq!(tasks.snapshot()[0].state, State::Completed);
    }
    #[test]
    fn failed_cancel_waits_for_worker_release_and_cannot_be_replaced_by_late_progress() {
        let (tasks, task, _registry) = task(true);
        tasks.cancel(&task.id()).unwrap();
        tasks.failed(&task, State::Interrupted, Failure::Disconnected);
        assert_eq!(tasks.snapshot()[0].state, State::Cancelling);
        tasks.response(
            &task.transport,
            FileTransferResponse {
                transfer_id: task.id(),
                bytes_received: 4,
                total_bytes: 4,
                state: WireState::Progress,
                error: None,
            },
        );
        tasks.worker_finished(&task);
        assert_eq!(tasks.snapshot()[0].state, State::Interrupted);
        assert!(!tasks.snapshot()[0].can_cancel);
    }
    #[test]
    fn control_retirement_does_not_hold_engine_while_receiver_record_is_busy() {
        use crate::engine::{lock_engine_tests, retire_closed_control_for, ENGINE};
        use crate::session_api::NativeViewerSession;
        let _serial = lock_engine_tests();
        let _catalog = crate::received_catalog::TemporaryCatalog::new();
        let owner = NativeViewerSession::open("busy-receiver".into(), None, "{}".into()).unwrap();
        let other = NativeViewerSession::open("unrelated-owner".into(), None, "{}".into()).unwrap();
        let (session, other_session, transport, tasks) = {
            let mut registry = ENGINE.lock();
            let session = registry.session_by_generation(owner.generation()).unwrap();
            let other_session = registry.session_by_generation(other.generation()).unwrap();
            let (transport, tasks) = registry
                .with_session_mut(&session, |state| {
                    let transport = state
                        .install_transport(&session, NativeTransportKind::Quic)
                        .unwrap();
                    state.control_generation = 1;
                    state.control_transport = Some(transport.clone());
                    (transport, state.file_tasks.clone())
                })
                .unwrap();
            (session, other_session, transport, tasks)
        };
        let task = tasks
            .admit(
                LuminaFileTransfer {
                    item_kind: crate::types::LuminaTransferItemKind::File,
                    folder_confirmation: None,
                    received_folder_token: None,
                    transfer_id: "busy-receiver-record".into(),
                    bytes_transferred: 0,
                    total_bytes: 0,
                    state: State::Pending,
                    error: None,
                    file_name: "waiting.txt".into(),
                    direction: LuminaFileTransferDirection::Download,
                    can_cancel: true,
                    received_file_token: None,
                },
                transport.clone(),
                false,
            )
            .unwrap();
        // Hold the actual receiver serialization boundary without fabricating a disk error.
        let held = task.record.lock();
        let retired_transport = transport.clone();
        let worker =
            std::thread::spawn(move || retire_closed_control_for(&session, &retired_transport, 1));
        let end = Instant::now() + Duration::from_secs(2);
        while transport.is_active() && Instant::now() < end {
            std::thread::yield_now();
        }
        let exact_transport_retired = !transport.is_active();
        let mut other_owner_reachable = false;
        while Instant::now() < end {
            if let Some(registry) = ENGINE.try_lock() {
                other_owner_reachable = registry.owns_session(&other_session);
                break;
            }
            std::thread::yield_now();
        }
        // Release before asserting even on the original implementation, so the worker retires.
        drop(held);
        assert!(worker.join().unwrap());
        assert!(exact_transport_retired);
        assert!(
            other_owner_reachable,
            "file cleanup must not park the global ENGINE lock"
        );
    }

    #[test]
    fn concurrent_owned_terminal_waits_do_not_share_an_incompatible_condition_variable() {
        let (tasks, first, registry) = task(false);
        let second = tasks
            .admit(
                LuminaFileTransfer {
                    item_kind: crate::types::LuminaTransferItemKind::File,
                    folder_confirmation: None,
                    received_folder_token: None,
                    transfer_id: "concurrent-terminal-order".into(),
                    bytes_transferred: 0,
                    total_bytes: 4,
                    state: State::Pending,
                    error: None,
                    file_name: "second-owned.txt".into(),
                    direction: LuminaFileTransferDirection::Upload,
                    can_cancel: true,
                    received_file_token: None,
                },
                first.transport.clone(),
                false,
            )
            .unwrap();
        let tasks = Arc::new(tasks);
        let gate = Arc::new(std::sync::Barrier::new(3));
        let waits: Vec<_> = [first.clone(), second.clone()]
            .into_iter()
            .map(|record| {
                let tasks = tasks.clone();
                let gate = gate.clone();
                std::thread::spawn(move || {
                    gate.wait();
                    // Unchanged production algorithm, two distinct actual record locks.
                    tasks.wait_terminal_for(&record, Duration::from_secs(1));
                })
            })
            .collect();
        gate.wait();
        let results: Vec<_> = waits.into_iter().map(|wait| wait.join()).collect();
        let failures: Vec<_> = results
            .iter()
            .filter_map(|result| {
                result.as_ref().err().map(|panic| {
                    panic
                        .downcast_ref::<String>()
                        .cloned()
                        .or_else(|| {
                            panic
                                .downcast_ref::<&str>()
                                .map(|reason| (*reason).to_owned())
                        })
                        .unwrap_or_else(|| "non-string panic payload".into())
                })
            })
            .collect();
        // A panicked original waiter can still own a Pending record. Retire the
        // actual transport tasks after joining every thread, before asserting.
        tasks.interrupt_transport(first.transport.generation());
        tasks.notify();
        let all_terminal = tasks
            .snapshot()
            .iter()
            .all(|record| record.state.is_terminal());
        drop(results);
        drop(tasks);
        drop(first);
        drop(second);
        drop(registry);
        eprintln!(
            "concurrent_file_waits callers=2 panics={} reasons={failures:?}",
            failures.len()
        );
        assert!(
            failures.is_empty(),
            "two actual owned terminal waits must not panic: {failures:?}"
        );
        assert!(
            all_terminal,
            "every admitted record must retire after its caller exits"
        );
    }

    #[test]
    fn reentrant_unchanged_notification_has_one_foreign_delivery_owner() {
        use std::sync::atomic::AtomicUsize;
        struct Reentrant {
            tasks: std::sync::Weak<FileTasks>,
            calls: AtomicUsize,
            depth: AtomicUsize,
            maximum: AtomicUsize,
        }
        impl FileTransferCallback for Reentrant {
            fn on_transfers_changed(&self, _transfers: Vec<LuminaFileTransfer>) {
                let depth = self.depth.fetch_add(1, Ordering::AcqRel) + 1;
                self.maximum.fetch_max(depth, Ordering::AcqRel);
                let call = self.calls.fetch_add(1, Ordering::AcqRel);
                if let Some(tasks) = self.tasks.upgrade() {
                    // Real reentry also reads the actual table. No table,
                    // record or owner guard may be held across foreign code.
                    let _current = tasks.snapshot();
                    if call == 0 {
                        tasks.notify();
                    }
                }
                self.depth.fetch_sub(1, Ordering::AcqRel);
            }
        }
        let tasks = Arc::new(FileTasks::default());
        let callback = Arc::new(Reentrant {
            tasks: Arc::downgrade(&tasks),
            calls: AtomicUsize::new(0),
            depth: AtomicUsize::new(0),
            maximum: AtomicUsize::new(0),
        });
        tasks.set_callback(callback.clone());
        let calls = callback.calls.load(Ordering::Acquire);
        let maximum = callback.maximum.load(Ordering::Acquire);
        let depth = callback.depth.load(Ordering::Acquire);
        tasks.retire_received_owner();
        drop(tasks);
        drop(callback);
        assert_eq!(depth, 0);
        assert_eq!(
            maximum, 1,
            "foreign callback reentry must queue latest work, never nest"
        );
        assert_eq!(
            calls, 1,
            "unchanged reentrant work must not spin the delivery lane"
        );
    }

    #[test]
    fn retired_file_owner_cannot_start_a_new_foreign_notification() {
        use std::sync::atomic::AtomicUsize;
        struct Count(AtomicUsize);
        impl FileTransferCallback for Count {
            fn on_transfers_changed(&self, _transfers: Vec<LuminaFileTransfer>) {
                self.0.fetch_add(1, Ordering::AcqRel);
            }
        }
        let tasks = FileTasks::default();
        let callback = Arc::new(Count(AtomicUsize::new(0)));
        tasks.set_callback(callback.clone());
        tasks.retire_received_owner();
        tasks.notify();
        let calls = callback.0.load(Ordering::Acquire);
        drop(tasks);
        drop(callback);
        assert_eq!(
            calls, 1,
            "retired ownership must reject subsequent callback work"
        );
    }

    #[test]
    fn replaced_foreign_callback_destructor_runs_outside_callback_slot_gate() {
        struct ForeignDrop {
            tasks: std::sync::Weak<FileTasks>,
            released: Arc<AtomicBool>,
        }
        impl FileTransferCallback for ForeignDrop {
            fn on_transfers_changed(&self, _transfers: Vec<LuminaFileTransfer>) {}
        }
        impl Drop for ForeignDrop {
            fn drop(&mut self) {
                if let Some(tasks) = self.tasks.upgrade() {
                    // The real Arc destructor must not run under this gate.
                    // try_lock diagnoses the predecessor without deadlocking.
                    let outside = tasks.callback.try_lock().is_some();
                    self.released.store(outside, Ordering::Release);
                }
            }
        }
        struct Replacement;
        impl FileTransferCallback for Replacement {
            fn on_transfers_changed(&self, _transfers: Vec<LuminaFileTransfer>) {}
        }
        let tasks = Arc::new(FileTasks::default());
        let released = Arc::new(AtomicBool::new(false));
        tasks.set_callback(Arc::new(ForeignDrop {
            tasks: Arc::downgrade(&tasks),
            released: released.clone(),
        }));
        tasks.set_callback(Arc::new(Replacement));
        let outside = released.load(Ordering::Acquire);
        tasks.retire_received_owner();
        drop(tasks);
        drop(released);
        assert!(
            outside,
            "foreign callback destruction must not hold its callback slot mutex"
        );
    }
}
