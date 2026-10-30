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
            *self.0.0.lock() = rows;
            self.0.1.notify_all();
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
    let owner =
        crate::session_api::NativeViewerSession::open("busy-local-owner".into(), None, "{}".into())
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
    assert!(
        crate::received_file::publish_local_received_file(
            &task.transport,
            &task.received_owner_active,
            &task.received_task_active,
            "file.txt".into(),
            receipt.clone()
        )
        .is_none()
    );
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
    use crate::engine::{ENGINE, lock_engine_tests, retire_closed_control_for};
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
