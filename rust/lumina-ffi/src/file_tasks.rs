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
        self.cancelled.store(true, Ordering::Release);
        #[cfg(unix)]
        self.folder_changed.notify_waiters();
    }
    pub(crate) fn timed_out(&self) -> bool {
        self.record.lock().error == Some(Failure::TimedOut)
    }
}
pub(crate) struct FileTasks {
    entries: Mutex<VecDeque<Arc<FileTask>>>,
    callback: Mutex<Option<Arc<dyn FileTransferCallback>>>,
    received_owner_active: Arc<Mutex<bool>>,
    #[cfg(unix)]
    folders: folders::FolderJobs,
}
impl Default for FileTasks {
    fn default() -> Self {
        Self {
            entries: Mutex::new(VecDeque::new()),
            callback: Mutex::new(None),
            received_owner_active: Arc::new(Mutex::new(true)),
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
        *self.callback.lock() = Some(callback);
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
            deferred_terminal: Mutex::new(None),
            #[cfg(unix)]
            folder_changed: tokio::sync::Notify::new(),
        });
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
        if response.validate().is_err()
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
        next.received_file_token = if download && local_receiver && next.state == State::Completed {
            let receipt = task
                .receiver
                .lock()
                .take_committed_file(&record.transfer_id);
            receipt.and_then(|receipt| {
                crate::received_file::publish_local_received_file(
                    &task.transport,
                    &task.received_owner_active,
                    &task.received_task_active,
                    record.file_name.clone(),
                    receipt,
                )
            })
        } else {
            None
        };
        if !task.cancelled()
            && (next.bytes_transferred > record.bytes_transferred
                || (response.state == WireState::Accepted
                    && matches!(record.state, State::Pending | State::WaitingForReceiver)))
        {
            *task.last_progress.lock() = Instant::now();
        }
        if next.state.is_terminal() {
            next.can_cancel = false;
            task.cancel();
            if task.worker_active.load(Ordering::Acquire) {
                *task.deferred_terminal.lock() = Some(next);
                record.can_cancel = false;
                return;
            }
        } else if record.state == State::Cancelling {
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
                let mut record = task.record.lock();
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
        for task in self.entries.lock().iter() {
            task.changed.notify_all();
        }
        let callback = self.callback.lock().clone();
        if let Some(callback) = callback {
            callback.on_transfers_changed(self.snapshot());
        }
    }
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
    #[cfg(unix)]
    #[test]
    fn actual_owner_close_does_not_wait_for_busy_receiver_or_revoke_completed_app_data() {
        let _serial = crate::engine::lock_engine_tests();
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
}
