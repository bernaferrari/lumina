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
mod tests;
