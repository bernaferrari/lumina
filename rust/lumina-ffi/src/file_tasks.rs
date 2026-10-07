//! Bounded transfer state owned by one native viewer. No callback runs under ENGINE.
use crate::transport_registry::TransportLease;
use crate::types::{
    FileTransferCallback, LuminaFileTransfer, LuminaFileTransferFailure as Failure,
    LuminaFileTransferState as State,
};
use lumina_core::control::{FileTransferResponse, FileTransferState as WireState};
use parking_lot::{Condvar, Mutex};
use std::collections::VecDeque;
use std::sync::{
    atomic::{AtomicBool, Ordering},
    Arc,
};
use std::time::{Duration, Instant};

const RETAINED: usize = 64;
const ACTIVE: usize = 8;
const RECEIVER_DEADLINE: Duration = Duration::from_secs(30);

pub(crate) struct FileTask {
    pub(crate) transport: TransportLease,
    cancelled: AtomicBool,
    worker_active: AtomicBool,
    total_known: AtomicBool,
    record: Mutex<LuminaFileTransfer>,
    deferred_terminal: Mutex<Option<LuminaFileTransfer>>,
}
impl FileTask {
    pub(crate) fn id(&self) -> String {
        self.record.lock().transfer_id.clone()
    }
    pub(crate) fn cancelled(&self) -> bool {
        self.cancelled.load(Ordering::Acquire)
    }
    pub(crate) fn cancel(&self) {
        self.cancelled.store(true, Ordering::Release);
    }
    pub(crate) fn timed_out(&self) -> bool {
        self.record.lock().error == Some(Failure::TimedOut)
    }
}
#[derive(Default)]
pub(crate) struct FileTasks {
    entries: Mutex<VecDeque<Arc<FileTask>>>,
    callback: Mutex<Option<Arc<dyn FileTransferCallback>>>,
    changed: Condvar,
}
impl FileTasks {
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
            entries.remove(index);
        }
        let task = Arc::new(FileTask {
            transport,
            cancelled: AtomicBool::new(false),
            worker_active: AtomicBool::new(worker),
            total_known: AtomicBool::new(
                record.direction == crate::types::LuminaFileTransferDirection::Upload,
            ),
            record: Mutex::new(record),
            deferred_terminal: Mutex::new(None),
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
        if record.state.is_terminal() {
            return Err(crate::errors::LuminaFfiError::FileTransfer);
        }
        task.cancel();
        record.state = State::Cancelling;
        drop(record);
        self.notify();
        Ok(task)
    }
    pub(crate) fn begin_download(
        &self,
        transport: &TransportLease,
        start: &lumina_core::control::FileStartPayload,
    ) -> bool {
        let Some(task) = self.find(&start.transfer_id) else {
            return false;
        };
        if task.transport.generation() != transport.generation() {
            return false;
        }
        let mut record = task.record.lock();
        if record.state.is_terminal()
            || record.direction != crate::types::LuminaFileTransferDirection::Download
        {
            return false;
        }
        if task.total_known.load(Ordering::Acquire) {
            return false;
        }
        record.total_bytes = start.total_bytes;
        record.file_name = start.file_name.clone();
        task.total_known.store(true, Ordering::Release);
        true
    }
    pub(crate) fn response(&self, transport: &TransportLease, response: FileTransferResponse) {
        self.apply_response(transport, response, false);
    }
    pub(crate) fn receiver_response(
        &self,
        transport: &TransportLease,
        response: FileTransferResponse,
    ) {
        self.apply_response(transport, response, true);
    }
    fn apply_response(
        &self,
        transport: &TransportLease,
        response: FileTransferResponse,
        local_receiver: bool,
    ) {
        let Some(task) = self.find(&response.transfer_id) else {
            return;
        };
        if task.transport.generation() != transport.generation() || response.validate().is_err() {
            return;
        }
        let mut record = task.record.lock();
        let download = record.direction == crate::types::LuminaFileTransferDirection::Download;
        if (local_receiver && !download)
            || (download
                && !local_receiver
                && !matches!(response.state, WireState::Failed | WireState::Cancelled))
        {
            return;
        }
        if record.state.is_terminal()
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
            WireState::Accepted => State::Transferring,
            WireState::Progress => State::Transferring,
            WireState::Completed => State::Completed,
            WireState::Failed => State::Failed,
            WireState::Cancelled => State::Cancelled,
        };
        next.error = response.error.map(Failure::from);
        if next.state.is_terminal() {
            next.can_cancel = false;
            task.cancel();
            if task.worker_active.load(Ordering::Acquire) {
                *task.deferred_terminal.lock() = Some(next);
                record.can_cancel = false;
                drop(record);
                self.changed.notify_all();
                return;
            }
        } else if record.state == State::Cancelling {
            next.state = State::Cancelling;
        }
        *record = next;
        drop(record);
        self.notify();
    }
    pub(crate) fn failed(&self, task: &FileTask, state: State, failure: Failure) {
        let mut record = task.record.lock();
        if record.state.is_terminal() {
            return;
        }
        if task.deferred_terminal.lock().is_some() {
            return;
        }
        let mut terminal = record.clone();
        terminal.state = state;
        terminal.error = Some(failure);
        terminal.can_cancel = false;
        task.cancel();
        if task.worker_active.load(Ordering::Acquire) {
            *task.deferred_terminal.lock() = Some(terminal);
            record.can_cancel = false;
        } else {
            *record = terminal;
        }
        drop(record);
        self.notify();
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
    pub(crate) fn wait_terminal(&self, task: &FileTask) {
        let end = Instant::now() + RECEIVER_DEADLINE;
        let mut record = task.record.lock();
        while !record.state.is_terminal() {
            if !task.transport.is_active() {
                drop(record);
                self.failed(task, State::Interrupted, Failure::Disconnected);
                return;
            }
            if Instant::now() >= end {
                drop(record);
                self.failed(task, State::Failed, Failure::TimedOut);
                return;
            }
            self.changed
                .wait_for(&mut record, Duration::from_millis(100));
        }
    }
    pub(crate) fn interrupt_transport(&self, generation: u64) {
        for task in self.entries.lock().iter() {
            if task.transport.generation() == generation {
                let mut record = task.record.lock();
                if !record.state.is_terminal() {
                    task.cancel();
                    let mut terminal = record.clone();
                    terminal.state = State::Interrupted;
                    terminal.error = Some(Failure::Disconnected);
                    terminal.can_cancel = false;
                    if task.worker_active.load(Ordering::Acquire) {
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
        self.changed.notify_all();
    }
    pub(crate) fn notify(&self) {
        self.changed.notify_all();
        let callback = self.callback.lock().clone();
        if let Some(callback) = callback {
            callback.on_transfers_changed(self.snapshot());
        }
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
                    transfer_id: "terminal-order".into(),
                    bytes_transferred: 0,
                    total_bytes: 4,
                    state: State::Pending,
                    error: None,
                    file_name: "owned.txt".into(),
                    direction: LuminaFileTransferDirection::Upload,
                    can_cancel: true,
                },
                transport,
                worker,
            )
            .unwrap();
        (tasks, task, registry)
    }
    #[test]
    fn accepted_receiver_completion_survives_transport_interruption_before_worker_release() {
        let (tasks, task, _registry) = task(true);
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
}
