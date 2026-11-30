//! Actual owned folder calls and pumps over pinned, authenticated loopback QUIC.
//! Host records use the production file actor; child receipts are genuine EOFs.
use super::{ENGINE, NativeViewerSession, Noop, lock_engine_tests};
use crate::transport_registry::NativeTransportKind;
use crate::types::{
    FileTransferCallback, LuminaFileTransfer, LuminaFileTransferState as State,
    LuminaFolderConfirmation, LuminaTransferItemKind as Kind,
};
use lumina_core::control::{ControlMessage, MSG_LIST_DIR};
use lumina_core::file_browser::{FolderTransferCapability, home_directory, list_directory};
use lumina_core::file_transfer::PrivateReceiveDirectory;
use lumina_core::viewer_lifecycle::ConnectionPhase;
use lumina_transport::file_transfers::{
    FileTransferActor, FileTransferSender, FileTransferSession,
};
use lumina_transport::quic::{QuicClient, QuicConfig, QuicServer};
use std::os::unix::fs::{DirBuilderExt, MetadataExt};
use std::{
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
        mpsc,
    },
    time::{Duration, Instant},
};

const WAIT: Duration = Duration::from_secs(15);
struct FolderProgress(mpsc::Sender<Vec<LuminaFileTransfer>>);
impl FileTransferCallback for FolderProgress {
    fn on_transfers_changed(&self, transfers: Vec<LuminaFileTransfer>) {
        let _ = self.0.send(transfers);
    }
}
struct FolderPeer {
    owner: Arc<NativeViewerSession>,
    runtime: Arc<tokio::runtime::Runtime>,
    host: Option<tokio::task::JoinHandle<Result<(), String>>>,
    stop: tokio::sync::mpsc::Sender<()>,
    progress: mpsc::Receiver<Vec<LuminaFileTransfer>>,
    allowed: Arc<AtomicBool>,
    scratch: PathBuf,
    receive_cache: PathBuf,
    exported: PathBuf,
    tokens: Vec<String>,
    tasks: Option<Arc<crate::file_tasks::FileTasks>>,
    transport_generation: Option<u64>,
    pump_join: Arc<parking_lot::Mutex<Option<std::thread::JoinHandle<()>>>>,
    endpoint_drain_join: Arc<parking_lot::Mutex<Option<std::thread::JoinHandle<()>>>>,
    pump_started: bool,
    host_started: bool,
    connection_installed: bool,
    client_disconnected: Option<bool>,
    scratch_identity: Option<(u64, u64, u32, u32)>,
    retirement_attempted: bool,
}
/// Each result comes from an actual owner join or owned filesystem observation.
/// Failed/uncertain cleanup never authorizes recursive fixture deletion.
struct FolderPeerRetirement {
    disconnected: Result<(), &'static str>,
    host_joined: Result<(), &'static str>,
    endpoint_drain_joined: Result<(), &'static str>,
    pump_joined: Result<(), &'static str>,
    supervisors_joined: Result<usize, &'static str>,
    receipts_retired: Result<(), &'static str>,
    host_cache_empty: bool,
    receive_cache_empty: bool,
    owned_root_unchanged: bool,
    fixture_removed: bool,
}
impl FolderPeerRetirement {
    fn owners_joined(&self) -> bool {
        self.disconnected.is_ok()
            && self.host_joined.is_ok()
            && self.endpoint_drain_joined.is_ok()
            && self.pump_joined.is_ok()
            && self.supervisors_joined.is_ok()
    }
    fn assert_complete(&self) {
        assert!(
            self.owners_joined(),
            "actual client/host/endpoint-drain/pump/supervisor joins must succeed before causal assertions; uncertain fixture retained"
        );
        assert!(
            self.receipts_retired.is_ok() && self.host_cache_empty && self.receive_cache_empty,
            "real private receipts and caches must retire; uncertain fixture retained"
        );
        assert!(
            self.owned_root_unchanged && self.fixture_removed,
            "only the exact owned fixture tree may retire after actual joins"
        );
    }
}
fn mkdir(path: &Path) {
    std::fs::DirBuilder::new().mode(0o700).create(path).unwrap();
}
impl FolderPeer {
    fn new() -> Self {
        Self::new_with_join_capture(None, None)
    }
    fn new_with_join_capture(
        pump_join: Option<Arc<parking_lot::Mutex<Option<std::thread::JoinHandle<()>>>>>,
        endpoint_drain_join: Option<Arc<parking_lot::Mutex<Option<std::thread::JoinHandle<()>>>>>,
    ) -> Self {
        let owner =
            NativeViewerSession::open("owned-folder-fixture".into(), None, "{}".into()).unwrap();
        let scratch = home_directory()
            .expect("real host source policy requires HOME")
            .join(format!(
                "Lumina-folder-owner-{}-{}",
                std::process::id(),
                owner.generation()
            ));
        let receive_cache = scratch.join("receive-cache");
        let exported = scratch.join("exported");
        let runtime = Arc::new(
            tokio::runtime::Builder::new_multi_thread()
                .worker_threads(2)
                .enable_all()
                .build()
                .unwrap(),
        );
        let (stop, mut stopping) = tokio::sync::mpsc::channel(1);
        let (events, progress) = mpsc::channel();
        let allowed = Arc::new(AtomicBool::new(true));
        let pump_join = pump_join.unwrap_or_else(|| Arc::new(parking_lot::Mutex::new(None)));
        let endpoint_drain_join =
            endpoint_drain_join.unwrap_or_else(|| Arc::new(parking_lot::Mutex::new(None)));
        // Publish the RAII owner before creating the fixture or starting any
        // asynchronous network worker. Setup unwind uses the same real joins.
        let mut peer = Self {
            owner,
            runtime,
            host: None,
            stop,
            progress,
            allowed,
            scratch,
            receive_cache,
            exported,
            tokens: vec![],
            tasks: None,
            transport_generation: None,
            pump_join,
            endpoint_drain_join,
            pump_started: false,
            host_started: false,
            connection_installed: false,
            client_disconnected: None,
            scratch_identity: None,
            retirement_attempted: false,
        };
        mkdir(&peer.scratch);
        let identity = std::fs::symlink_metadata(&peer.scratch).unwrap();
        peer.scratch_identity = Some((
            identity.dev(),
            identity.ino(),
            identity.uid(),
            identity.mode() & 0o777,
        ));
        mkdir(&peer.receive_cache);
        let host_cache_path = peer.scratch.join("host-cache");
        mkdir(&host_cache_path);
        let host_cache = Arc::new(PrivateReceiveDirectory::open(&host_cache_path).unwrap());
        mkdir(&peer.exported);
        let permission = peer.allowed.clone();
        let (server, address, client) = peer.runtime.block_on(async {
            let server = QuicServer::new(QuicConfig {
                bind_addr: "127.0.0.1:0".parse().unwrap(),
                ..QuicConfig::default()
            })
            .unwrap();
            let address = server.local_addr().unwrap();
            let client =
                QuicClient::new(QuicConfig::client_for(address), server.identity()).unwrap();
            (server, address, client)
        });
        // Retain the host handle before client connect/handshake can fail.
        peer.host_started = true;
        peer.host = Some(peer.runtime.spawn(async move {
            let connection = tokio::select! {
                _ = stopping.recv() => return Ok(()),
                connection = server.accept() => connection.map_err(|_| "accept")?,
            };
            let mut control = connection.accept_control_stream().await.map_err(|_| "control")?;
            lumina_transport::server_handshake(&mut control, b"owned-folder-private-credential").await.map_err(|_| "auth")?;
            lumina_transport::session_intent::server_with_media_policy(&mut control, false).await.map_err(|_| "intent")?;
            if !connection.file_transfer_status_enabled() { return Err("file-status".into()); }
            let sender = control.split_sender();
            let active = Arc::new(AtomicBool::new(true)); let captured = active.clone();
            let session = FileTransferSession::new(FileTransferSender::Quic(sender.clone()), true)
                .with_admission_guard(Arc::new(move || captured.load(Ordering::Acquire)))
                .with_private_folder_cache(host_cache);
            let mut files = FileTransferActor::new(session);
            let result = loop {
                tokio::select! {
                    _ = stopping.recv() => break Ok(()),
                    outcome = files.wait_finished() => break outcome.map_err(|_| "owned-file-actor-terminal".into()),
                    message = control.recv_message() => {
                        let message = match message { Ok(value) => value, Err(_) => break Ok(()) };
                        if message.kind == MSG_LIST_DIR {
                            let requested = match message.parse_list_dir() { Ok(value) => value, Err(_) => break Err("list-request".into()) };
                            let mut listing = list_directory(&requested.path);
                            listing.folder_transfer = Some(FolderTransferCapability { version: 1, download: true, upload: true });
                            if sender.send_message(&ControlMessage::dir_list(&listing)).await.is_err() { break Err("list-reply".into()); }
                        } else if files.try_submit(&message, permission.load(Ordering::Acquire)).is_err() {
                            break Err("file-ingress".into());
                        }
                    }
                }
            };
            active.store(false, Ordering::Release);
            files.shutdown().await.map_err(|_| "joined-file-cleanup")?;
            drop(control);
            result
        }));
        let (connection, control) = peer.runtime.block_on(async move {
            let connection = client.connect(address).await.unwrap();
            let mut control = connection.open_control_stream().await.unwrap();
            lumina_transport::client_handshake(&mut control, b"owned-folder-private-credential")
                .await
                .unwrap();
            lumina_transport::session_intent::client_versioned(&mut control, false)
                .await
                .unwrap();
            assert!(connection.file_transfer_status_enabled());
            (connection, control)
        });
        let (send, receive) = control.into_split().unwrap();
        // Mark expected ownership before installation: an interrupted/failed
        // installation cannot make an absent join handle look like clean setup.
        peer.connection_installed = true;
        let (tasks, generation) = {
            let mut registry = ENGINE.lock();
            let lease = registry
                .session_by_generation(peer.owner.generation())
                .unwrap();
            let transport = registry
                .install_transport(&lease, NativeTransportKind::Quic)
                .unwrap();
            let generation = transport.generation();
            let tasks = registry
                .with_session_mut(&lease, |state| {
                    state.connection = ConnectionPhase::Connected;
                    state.runtime = Some(peer.runtime.clone());
                    state.quic_connection = Some(connection);
                    state.control_stream = Some(Arc::new(tokio::sync::Mutex::new(send)));
                    state.control_receiver = Some(receive);
                    state.control_transport = Some(transport);
                    state.test_control_pump_join = Some(peer.pump_join.clone());
                    state.test_endpoint_drain_join = Some(peer.endpoint_drain_join.clone());
                    state.file_tasks.clone()
                })
                .unwrap();
            (tasks, generation)
        };
        peer.tasks = Some(tasks);
        peer.transport_generation = Some(generation);
        peer.pump_started = true;
        peer.owner
            .start_control_pump(
                Box::new(Noop),
                Box::new(FolderProgress(events)),
                Box::new(Noop),
                Box::new(Noop),
                Box::new(Noop),
            )
            .unwrap();
        let listing = peer
            .owner
            .fetch_remote_directory(peer.scratch.to_string_lossy().into_owned())
            .unwrap();
        assert!(
            listing
                .folder_transfer
                .is_some_and(|cap| cap.version == 1 && cap.download && cap.upload)
        );
        peer
    }
    fn source(&self, name: &str, files: usize) -> PathBuf {
        let path = self.scratch.join(name);
        mkdir(&path);
        mkdir(&path.join("empty ü"));
        mkdir(&path.join("nested"));
        for index in 0..files {
            std::fs::write(
                path.join(format!("item {index} 👋.txt")),
                format!("real source {index}"),
            )
            .unwrap();
        }
        std::fs::write(path.join("nested/zero.txt"), []).unwrap();
        path
    }
    fn terminal_with_wait(
        &mut self,
        id: &str,
        wait: Duration,
    ) -> Result<LuminaFileTransfer, &'static str> {
        let end = Instant::now() + wait;
        loop {
            let remaining = end
                .checked_duration_since(Instant::now())
                .ok_or("real folder job terminal deadline")?;
            let snapshot = self
                .progress
                .recv_timeout(remaining)
                .map_err(|_| "real owned callback")?;
            if let Some(record) = snapshot
                .into_iter()
                .find(|record| record.transfer_id == id && record.state.is_terminal())
            {
                if let Some(token) = &record.received_folder_token {
                    self.tokens.push(token.clone());
                }
                return Ok(record);
            }
        }
    }
    fn joined_result(&self) -> Result<(), &'static str> {
        let tasks = self
            .tasks
            .as_ref()
            .ok_or("actual FileTasks owner missing")?;
        let generation = self
            .transport_generation
            .ok_or("actual transport generation missing")?;
        self.runtime.block_on(async {
            let joining = tasks.join_folder_supervisors_for_test(generation);
            tokio::pin!(joining);
            match tokio::time::timeout(Duration::from_secs(3), &mut joining).await {
                Ok(result) => result.map(|_| ()),
                Err(_) => {
                    // Observe the real join even when the existing gate fails.
                    // Waiting for a settled job must not revoke this live
                    // transport's capability before a fresh folder admission.
                    let _actual_join = joining.await;
                    Err("actual folder supervisor join deadline expired")
                }
            }
        })
    }
    fn disconnect_client(&mut self) -> Result<(), &'static str> {
        if let Some(closed) = self.client_disconnected {
            return if closed {
                Ok(())
            } else {
                Err("actual client disconnect failed")
            };
        }
        let result = self
            .owner
            .disconnect()
            .map_err(|_| "actual client disconnect failed");
        self.client_disconnected = Some(result.is_ok());
        result
    }
    fn retire_actual_owners(&mut self) -> FolderPeerRetirement {
        self.retirement_attempted = true;
        let disconnected = self.disconnect_client();
        let _ = self.stop.try_send(());
        let host_joined = match self.host.take() {
            Some(mut host) => self.runtime.block_on(async {
                // Preserve the existing three-second host cleanup gate. If it
                // expires, still await the owned task before returning; the gate
                // remains failed and cannot authorize fixture deletion.
                match tokio::time::timeout(Duration::from_secs(3), &mut host).await {
                    Ok(joined) => joined
                        .map_err(|_| "actual host task panicked")
                        .and_then(|result| result.map_err(|_| "actual host owned cleanup failed")),
                    Err(_) => {
                        let _actual_join = host.await;
                        Err("actual host terminal deadline expired")
                    }
                }
            }),
            None if !self.host_started => Ok(()),
            None => Err("actual host join handle missing"),
        };
        let actual_drain = self.endpoint_drain_join.lock().take();
        let endpoint_drain_joined = match actual_drain {
            Some(drain) => drain
                .join()
                .map_err(|_| "actual endpoint drain thread panicked"),
            None if !self.connection_installed => Ok(()),
            None => Err("actual endpoint drain join handle missing"),
        };
        let actual_pump = self.pump_join.lock().take();
        let pump_joined = match actual_pump {
            Some(pump) => pump
                .join()
                .map_err(|_| "actual control pump thread panicked"),
            None if !self.pump_started => Ok(()),
            None => Err("actual control pump join handle missing"),
        };
        let supervisors_joined = match (&self.tasks, self.transport_generation) {
            (Some(tasks), Some(generation)) => self
                .runtime
                .block_on(tasks.join_folder_supervisors_for_test(generation)),
            (None, None) if !self.connection_installed => Ok(0),
            _ => Err("actual folder supervisor owner missing"),
        };
        let mut retirement = FolderPeerRetirement {
            disconnected,
            host_joined,
            endpoint_drain_joined,
            pump_joined,
            supervisors_joined,
            receipts_retired: Ok(()),
            host_cache_empty: false,
            receive_cache_empty: false,
            owned_root_unchanged: false,
            fixture_removed: false,
        };
        // Do not revoke/destruct data while any real source/receiver owner is
        // unconfirmed. Preserve the exact fixture for diagnosis in that case.
        if retirement.owners_joined() {
            let mut tokens = std::mem::take(&mut self.tokens);
            if let Some(tasks) = &self.tasks {
                tokens.extend(
                    tasks
                        .snapshot()
                        .into_iter()
                        .filter_map(|record| record.received_folder_token),
                );
            }
            tokens.sort();
            tokens.dedup();
            for token in tokens {
                // A scenario may already have forgotten this token. Observe
                // absence first; do not treat an unexpected cleanup error as success.
                if crate::received_folder::open_local_received_folder(token.clone()).is_ok()
                    && crate::received_folder::forget_local_received_folder(token).is_err()
                {
                    retirement.receipts_retired =
                        Err("actual private folder receipt cleanup failed");
                }
            }
            retirement.host_cache_empty = std::fs::read_dir(self.scratch.join("host-cache"))
                .map(|entries| entries.count() == 0)
                .unwrap_or(false);
            retirement.receive_cache_empty = std::fs::read_dir(&self.receive_cache)
                .map(|entries| entries.count() == 0)
                .unwrap_or(false);
            retirement.owned_root_unchanged = self.scratch_identity.is_some_and(|expected| {
                std::fs::symlink_metadata(&self.scratch).is_ok_and(|actual| {
                    actual.is_dir()
                        && (
                            actual.dev(),
                            actual.ino(),
                            actual.uid(),
                            actual.mode() & 0o777,
                        ) == expected
                })
            });
        }
        retirement
    }
    fn remove_exact_fixture(&self, retirement: &mut FolderPeerRetirement) {
        // Recheck the original exclusive root and empty caches immediately
        // before deletion. No failed join can authorize deleting this tree.
        let original_root = self.scratch_identity.is_some_and(|expected| {
            std::fs::symlink_metadata(&self.scratch).is_ok_and(|actual| {
                actual.is_dir()
                    && (
                        actual.dev(),
                        actual.ino(),
                        actual.uid(),
                        actual.mode() & 0o777,
                    ) == expected
            })
        });
        let cache_empty = std::fs::read_dir(self.scratch.join("host-cache"))
            .map(|entries| entries.count() == 0)
            .unwrap_or(false)
            && std::fs::read_dir(&self.receive_cache)
                .map(|entries| entries.count() == 0)
                .unwrap_or(false);
        if retirement.owners_joined()
            && retirement.receipts_retired.is_ok()
            && retirement.host_cache_empty
            && retirement.receive_cache_empty
            && retirement.owned_root_unchanged
            && original_root
            && cache_empty
        {
            retirement.fixture_removed = std::fs::remove_dir_all(&self.scratch).is_ok()
                && !self.scratch.exists()
                && !self.scratch.is_symlink();
        }
        if !retirement.fixture_removed {
            eprintln!("folder_fixture_retirement confirmed=false fixture_preserved=true");
        }
    }
}
impl Drop for FolderPeer {
    fn drop(&mut self) {
        // Setup/unwind crosses the same genuine owner joins. An explicit failed
        // retirement is sticky: Drop cannot later erase the diagnostic fixture.
        if !self.retirement_attempted {
            let mut retirement = self.retire_actual_owners();
            self.remove_exact_fixture(&mut retirement);
        }
    }
}

#[test]
fn owned_seventy_child_download_is_one_authentic_folder_and_can_save_after_disconnect() {
    let _serial = lock_engine_tests();
    let mut peer = FolderPeer::new();
    let mut other = None;
    let observed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let source = peer.source("source ü 👋", 70);
        let other_owner = NativeViewerSession::open("other-folder-owner".into(), None, "{}".into())
            .map_err(|_| "other public owner admission")?;
        other = Some(other_owner.clone());
        other_owner
            .activate()
            .map_err(|_| "other public owner activation")?;
        let id = peer
            .owner
            .request_remote_folder_download(
                source.to_string_lossy().into_owned(),
                peer.receive_cache.to_string_lossy().into_owned(),
            )
            .map_err(|_| "public folder download admission")?;
        let complete = peer.terminal_with_wait(&id, WAIT)?;
        let token = complete
            .received_folder_token
            .clone()
            .ok_or("actual folder receipt missing")?;
        let wrong_open_denied =
            crate::received_file::open_local_received_file(token.clone()).is_err();
        let wrong_forget_denied =
            crate::received_file::forget_local_received_file(token.clone()).is_err();
        let public_tasks = peer
            .owner
            .file_transfers()
            .map_err(|_| "original owner task snapshot")?;
        let other_tasks = other_owner
            .file_transfers()
            .map_err(|_| "other owner task snapshot")?;
        peer.joined_result()?;
        peer.disconnect_client()?;
        let folder = crate::received_folder::open_local_received_folder(token.clone())
            .map_err(|_| "offline authentic folder open")?;
        let first = folder
            .manifest_page(0)
            .map_err(|_| "authentic folder manifest page")?;
        let saved = folder
            .save_to(
                peer.exported.to_string_lossy().into_owned(),
                "saved ü 👋".into(),
            )
            .map_err(|_| "actual offline folder save")?;
        let saved_bytes: Vec<_> = (0..70)
            .map(|index| {
                std::fs::read(Path::new(&saved.saved_path).join(format!("item {index} 👋.txt")))
            })
            .collect();
        let saved_empty = Path::new(&saved.saved_path).join("empty ü").is_dir();
        let overwrite_denied = folder
            .save_to(
                peer.exported.to_string_lossy().into_owned(),
                "saved ü 👋".into(),
            )
            .is_err();
        crate::received_folder::forget_local_received_folder(token)
            .map_err(|_| "actual explicit folder forget")?;
        let forgotten = folder.validate().is_err();
        let incoming_empty =
            std::fs::read_dir(&peer.receive_cache).map(|entries| entries.count() == 0);
        Ok::<_, &'static str>((
            complete,
            wrong_open_denied,
            wrong_forget_denied,
            public_tasks,
            other_tasks,
            first,
            saved.confirmation,
            saved_bytes,
            saved_empty,
            overwrite_denied,
            forgotten,
            incoming_empty,
        ))
    }));
    let other_closed = other.map_or(Ok(()), |owner| owner.disconnect());
    let mut retirement = peer.retire_actual_owners();
    peer.remove_exact_fixture(&mut retirement);
    retirement.assert_complete();
    assert!(
        other_closed.is_ok(),
        "actual unrelated public owner retired before causal assertions"
    );
    let (
        complete,
        wrong_open_denied,
        wrong_forget_denied,
        public_tasks,
        other_tasks,
        first,
        saved_confirmation,
        saved_bytes,
        saved_empty,
        overwrite_denied,
        forgotten,
        incoming_empty,
    ) = match observed {
        Ok(result) => result.expect("actual original folder download/offline Save scenario"),
        Err(failure) => std::panic::resume_unwind(failure),
    };
    assert_eq!(complete.state, State::Completed);
    assert_eq!(complete.item_kind, Kind::Folder);
    assert_eq!(complete.bytes_transferred, complete.total_bytes);
    assert!(complete.received_file_token.is_none());
    assert_eq!(
        complete.folder_confirmation,
        Some(LuminaFolderConfirmation::Confirmed)
    );
    assert!(wrong_open_denied, "wrong receipt kind cannot open data");
    assert!(
        wrong_forget_denied,
        "wrong-kind forget cannot revoke the folder"
    );
    assert_eq!(
        public_tasks.len(),
        1,
        "private children never exhaust public task slots"
    );
    assert!(
        other_tasks.is_empty(),
        "current facade cannot acquire another owner job"
    );
    assert_eq!(first.total_entries, 73);
    assert_eq!(saved_confirmation, LuminaFolderConfirmation::Confirmed);
    assert_eq!(saved_bytes.len(), 70);
    for (index, bytes) in saved_bytes.iter().enumerate() {
        assert_eq!(
            bytes.as_ref().unwrap(),
            format!("real source {index}").as_bytes()
        );
    }
    assert!(saved_empty);
    assert!(overwrite_denied, "explicit no overwrite policy");
    assert!(forgotten);
    assert!(incoming_empty.unwrap());
}

#[test]
fn owned_upload_uses_genuine_group_eof_and_one_terminal_without_a_local_receipt() {
    let _serial = lock_engine_tests();
    let mut peer = FolderPeer::new();
    let observed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let source = peer.source("upload ü", 70);
        let destination = peer.scratch.join("remote-destination");
        mkdir(&destination);
        let id = peer
            .owner
            .upload_folder(
                source.to_string_lossy().into_owned(),
                destination.to_string_lossy().into_owned(),
            )
            .map_err(|_| "public folder upload admission")?;
        let complete = peer.terminal_with_wait(&id, WAIT)?;
        let tasks = peer
            .owner
            .file_transfers()
            .map_err(|_| "actual public task snapshot")?;
        peer.joined_result()?;
        let bytes: Vec<_> = (0..70)
            .map(|index| std::fs::read(destination.join(format!("upload ü/item {index} 👋.txt"))))
            .collect();
        let empty = destination.join("upload ü/empty ü").is_dir();
        // The host retains the exact finished upload group so a lost Finish
        // reply can be recovered by Cancel. Only its empty private namespace
        // remains; retire_actual_owners below must remove it after genuine joins.
        let host_cache = std::fs::read_dir(peer.scratch.join("host-cache")).map(|entries| {
            entries
                .map(|entry| {
                    let entry = entry?;
                    let metadata = std::fs::symlink_metadata(entry.path())?;
                    Ok::<_, std::io::Error>((
                        metadata.is_dir(),
                        metadata.mode() & 0o777,
                        std::fs::read_dir(entry.path())?.count(),
                    ))
                })
                .collect::<Result<Vec<_>, std::io::Error>>()
        });
        Ok::<_, &'static str>((complete, tasks, bytes, empty, host_cache))
    }));
    let mut retirement = peer.retire_actual_owners();
    peer.remove_exact_fixture(&mut retirement);
    retirement.assert_complete();
    let (complete, tasks, bytes, empty, host_cache) = match observed {
        Ok(result) => result.expect("actual original folder upload scenario"),
        Err(failure) => std::panic::resume_unwind(failure),
    };
    assert_eq!(complete.state, State::Completed);
    assert_eq!(complete.item_kind, Kind::Folder);
    assert!(complete.received_file_token.is_none() && complete.received_folder_token.is_none());
    assert_eq!(
        complete.folder_confirmation,
        Some(LuminaFolderConfirmation::Confirmed)
    );
    assert_eq!(tasks.len(), 1);
    assert_eq!(bytes.len(), 70);
    for (index, bytes) in bytes.iter().enumerate() {
        assert_eq!(
            bytes.as_ref().unwrap(),
            format!("real source {index}").as_bytes()
        );
    }
    assert!(empty);
    assert_eq!(host_cache.unwrap().unwrap(), vec![(true, 0o700, 0)]);
}

#[test]
fn owned_folder_permission_denial_has_no_receipt_or_partial_destination() {
    let _serial = lock_engine_tests();
    let mut peer = FolderPeer::new();
    let observed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let source = peer.source("denied", 1);
        peer.allowed.store(false, Ordering::Release);
        let id = peer
            .owner
            .request_remote_folder_download(
                source.to_string_lossy().into_owned(),
                peer.receive_cache.to_string_lossy().into_owned(),
            )
            .map_err(|_| "public denied folder admission")?;
        let denied = peer.terminal_with_wait(&id, WAIT)?;
        peer.joined_result()?;
        let incoming = std::fs::read_dir(&peer.receive_cache).map(|entries| entries.count());
        Ok::<_, &'static str>((denied, incoming))
    }));
    let mut retirement = peer.retire_actual_owners();
    peer.remove_exact_fixture(&mut retirement);
    retirement.assert_complete();
    let (denied, incoming) = match observed {
        Ok(result) => result.expect("actual original folder denial scenario"),
        Err(failure) => std::panic::resume_unwind(failure),
    };
    assert_eq!(denied.state, State::Failed);
    assert_eq!(
        denied.error,
        Some(crate::types::LuminaFileTransferFailure::PermissionDenied)
    );
    assert!(denied.received_file_token.is_none() && denied.received_folder_token.is_none());
    assert_eq!(incoming.unwrap(), 0);
}

#[test]
fn owned_cancel_during_folder_start_joins_remote_plan_and_keeps_no_false_completed() {
    let _serial = lock_engine_tests();
    let mut peer = FolderPeer::new();
    let observed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let source = peer.source("cancelled", 70);
        let id = peer
            .owner
            .request_remote_folder_download(
                source.to_string_lossy().into_owned(),
                peer.receive_cache.to_string_lossy().into_owned(),
            )
            .map_err(|_| "public cancelled folder admission")?;
        peer.owner
            .cancel_file_transfer(id.clone())
            .map_err(|_| "actual public folder cancellation")?;
        let cancelled = peer.terminal_with_wait(&id, WAIT)?;
        peer.joined_result()?;
        let incoming = std::fs::read_dir(&peer.receive_cache).map(|entries| entries.count());
        let restart = peer
            .owner
            .request_remote_folder_download(
                source.to_string_lossy().into_owned(),
                peer.receive_cache.to_string_lossy().into_owned(),
            )
            .map_err(|_| "actual fresh public folder admission")?;
        let restarted = peer.terminal_with_wait(&restart, WAIT)?;
        peer.joined_result()?;
        Ok::<_, &'static str>((cancelled, incoming, restarted))
    }));
    let mut retirement = peer.retire_actual_owners();
    peer.remove_exact_fixture(&mut retirement);
    retirement.assert_complete();
    let (cancelled, incoming, restarted) = match observed {
        Ok(result) => result.expect("actual original cancellation/fresh-download scenario"),
        Err(failure) => std::panic::resume_unwind(failure),
    };
    assert_eq!(cancelled.state, State::Cancelled);
    assert!(cancelled.received_file_token.is_none() && cancelled.received_folder_token.is_none());
    assert_eq!(incoming.unwrap(), 0);
    assert_eq!(
        restarted.state,
        State::Completed,
        "previous group and enumeration must really retire"
    );
}

#[test]
fn owned_upload_finish_timeout_preserves_actual_correlated_cancel_publication() {
    let _serial = lock_engine_tests();
    let pump_join = Arc::new(parking_lot::Mutex::new(None));
    let endpoint_drain_join = Arc::new(parking_lot::Mutex::new(None));
    let mut peer = FolderPeer::new_with_join_capture(
        Some(pump_join.clone()),
        Some(endpoint_drain_join.clone()),
    );
    let source = peer.source("timeout published ü", 2);
    let destination = peer.scratch.join("remote-destination");
    mkdir(&destination);
    let source_original = peer.scratch.join("unrelated original");
    std::fs::write(&source_original, b"unrelated original preserved").unwrap();
    let scratch = peer.scratch.clone();
    let (tasks, transport) = {
        let registry = ENGINE.lock();
        let lease = registry
            .session_by_generation(peer.owner.generation())
            .unwrap();
        registry
            .with_session(&lease, |state| {
                (
                    state.file_tasks.clone(),
                    state.control_transport.as_ref().unwrap().clone(),
                )
            })
            .unwrap()
    };
    let held = tasks.hold_next_folder_finish_reply();
    let admitted = peer.owner.upload_folder(
        source.to_string_lossy().into_owned(),
        destination.to_string_lossy().into_owned(),
    );
    let (held_entered, terminal) = match &admitted {
        Ok(id) => {
            let entered = peer.runtime.block_on(async {
                tokio::time::timeout(WAIT, held.wait_until_held())
                    .await
                    .is_ok()
            });
            // Existing per-request deadline remains the genuine 30 seconds.
            // Normal QUIC keepalive (2 seconds) keeps this real transport alive.
            // This 45-second
            // supervisor bound diagnoses a missing terminal; it never substitutes
            // for the real joins performed below on either RED or GREEN.
            (
                entered,
                peer.terminal_with_wait(id, Duration::from_secs(45)),
            )
        }
        Err(_) => (false, Err("public upload admission failed")),
    };
    let observation = held.take_observation();
    // Join the actual client/host/control-pump/drain/folder supervisors first.
    // Real source/cache/publication observations then precede fixture removal.
    let mut retirement = peer.retire_actual_owners();
    let saved_bytes: Vec<_> = (0..2)
        .map(|index| {
            std::fs::read(destination.join(format!("timeout published ü/item {index} 👋.txt")))
        })
        .collect();
    let source_bytes: Vec<_> = (0..2)
        .map(|index| std::fs::read(source.join(format!("item {index} 👋.txt"))))
        .collect();
    let saved_empty = destination.join("timeout published ü/empty ü").is_dir();
    let saved_zero = std::fs::read(destination.join("timeout published ü/nested/zero.txt"));
    let original_bytes = std::fs::read(&source_original);
    let host_cache_empty =
        std::fs::read_dir(peer.scratch.join("host-cache")).map(|entries| entries.count() == 0);
    let receive_cache_empty =
        std::fs::read_dir(&peer.receive_cache).map(|entries| entries.count() == 0);
    let records = tasks.snapshot();
    drop(held);
    drop(tasks);
    drop(transport);
    peer.remove_exact_fixture(&mut retirement);
    let fixture_removed = retirement.fixture_removed && !scratch.exists();
    retirement.assert_complete();

    assert!(
        retirement.disconnected.is_ok()
            && retirement.host_joined.is_ok()
            && retirement.endpoint_drain_joined.is_ok()
            && retirement.pump_joined.is_ok(),
        "actual client/host/endpoint-drain/pump stopped and joined before causal assertions"
    );
    assert_eq!(
        retirement.supervisors_joined,
        Ok(1),
        "exact public job supervisor and all awaited source workers genuinely joined"
    );
    assert!(
        fixture_removed,
        "only exact fixture tree was retired before causal assertions"
    );
    assert!(
        held_entered,
        "authentic Finish reply reached the real decoding/routing seam"
    );
    let finish = observation
        .finish
        .expect("actual authenticated Finish record")
        .parse_folder_response()
        .unwrap();
    let recovery = observation
        .recovery
        .expect("actual authenticated recovery record")
        .parse_folder_response()
        .unwrap();
    let (deadline_request, deadline) = observation
        .finish_deadline
        .expect("actual unchanged request deadline");
    let (cancel_request, cancel_group, cancel_sent) =
        observation.cancel_request.expect("actual recovery request");
    assert_eq!(
        finish.request_id,
        observation
            .finish_request
            .expect("actual Finish request before authentic reply")
    );
    assert_eq!(finish.request_id, deadline_request);
    assert_eq!(recovery.request_id, cancel_request);
    assert_ne!(
        finish.request_id, recovery.request_id,
        "actual independently correlated Cancel response"
    );
    assert!(
        cancel_sent >= deadline,
        "real30second Finish deadline expired before recovery; no paused clock or shortened budget"
    );
    let (group, total, confirmation) = match finish.outcome {
        lumina_core::control::FolderOutcome::Completed {
            group_id,
            total_bytes,
            confirmation,
        } => (group_id, total_bytes, confirmation),
        outcome => panic!("real Finish did not publish: {outcome:?}"),
    };
    assert_eq!(group, cancel_group);
    assert_eq!(
        recovery.outcome,
        lumina_core::control::FolderOutcome::Completed {
            group_id: group,
            total_bytes: total,
            confirmation
        }
    );
    assert_eq!(
        confirmation,
        lumina_core::control::FolderConfirmation::Confirmed
    );
    for index in 0..2 {
        assert_eq!(
            saved_bytes[index].as_ref().unwrap(),
            format!("real source {index}").as_bytes()
        );
        assert_eq!(
            source_bytes[index].as_ref().unwrap(),
            format!("real source {index}").as_bytes()
        );
    }
    assert!(saved_empty && saved_zero.unwrap().is_empty());
    assert_eq!(original_bytes.unwrap(), b"unrelated original preserved");
    assert!(host_cache_empty.unwrap() && receive_cache_empty.unwrap());
    let complete = terminal.expect("actual public callback must settle");
    assert_eq!(
        complete.state,
        State::Completed,
        "a prior real Finish timeout cannot erase proven remote publication"
    );
    assert_eq!(complete.item_kind, Kind::Folder);
    assert_eq!(complete.bytes_transferred, total);
    assert_eq!(complete.total_bytes, total);
    assert_eq!(
        complete.folder_confirmation,
        Some(LuminaFolderConfirmation::Confirmed)
    );
    assert!(complete.error.is_none() && !complete.can_cancel);
    assert!(complete.received_file_token.is_none() && complete.received_folder_token.is_none());
    assert_eq!(records.len(), 1);
    assert_eq!(
        records[0].state,
        State::Completed,
        "later disconnect cannot replace this published completion with Cancelled/Failed"
    );
}

/// Only the original held directory is changed. Mutating the spool itself would
/// change its committed ctime and would not be a reversible validation control.
struct HeldFolderParentMode {
    directory: std::fs::File,
    original: std::fs::Permissions,
    identity: (u64, u64, u32),
    restored: bool,
}
impl HeldFolderParentMode {
    fn invalidate(cache: &Path) -> Result<(Self, PathBuf), &'static str> {
        use std::os::unix::fs::PermissionsExt;
        // This is the exclusive fixture-owned receive cache after the real
        // folder supervisor has joined, never a receipt import/path authority.
        let mut entries =
            std::fs::read_dir(cache).map_err(|_| "actual owned receive cache listing")?;
        let path = entries
            .next()
            .ok_or("actual receive namespace missing")?
            .map_err(|_| "actual namespace entry")?
            .path();
        if entries.next().is_some() {
            return Err("expected one actual folder namespace");
        }
        let original = std::fs::symlink_metadata(&path).map_err(|_| "actual namespace identity")?;
        if !original.is_dir() || original.mode() & 0o777 != 0o700 {
            return Err("original namespace is not an exclusive private directory");
        }
        let directory = std::fs::File::open(&path).map_err(|_| "actual namespace directory FD")?;
        let held = directory
            .metadata()
            .map_err(|_| "actual held namespace identity")?;
        let identity = (original.dev(), original.ino(), original.uid());
        if !held.is_dir()
            || (held.dev(), held.ino(), held.uid()) != identity
            || held.mode() & 0o777 != 0o700
        {
            return Err("held namespace is not the original private directory");
        }
        let guard = Self {
            directory,
            original: held.permissions(),
            identity,
            restored: false,
        };
        // The outer exclusive fixture and app cache stay0700. Only the exact
        // held namespace mode changes; no source bytes or receipt tokens change.
        guard
            .directory
            .set_permissions(std::fs::Permissions::from_mode(0o750))
            .map_err(|_| "actual held namespace permission change")?;
        Ok((guard, path))
    }
    fn restore(&mut self) -> Result<(), &'static str> {
        self.directory
            .set_permissions(self.original.clone())
            .map_err(|_| "original namespace permissions could not be restored")?;
        let held = self
            .directory
            .metadata()
            .map_err(|_| "restored held namespace identity")?;
        if !held.is_dir()
            || (held.dev(), held.ino(), held.uid()) != self.identity
            || held.mode() & 0o777 != 0o700
        {
            return Err("original held namespace identity was not restored");
        }
        self.restored = true;
        Ok(())
    }
}
impl Drop for HeldFolderParentMode {
    fn drop(&mut self) {
        if !self.restored && self.restore().is_err() {
            // Common07 retirement preserves the fixture if this authentic
            // receipt/cache can no longer validate or retire cleanly.
            eprintln!("folder_reopen_control restored=false fixture_retirement_required=true");
        }
    }
}

fn committed_spool_identity(
    metadata: &std::fs::Metadata,
) -> (u64, u64, u32, u32, u64, i64, i64, i64, i64) {
    (
        metadata.dev(),
        metadata.ino(),
        metadata.uid(),
        metadata.mode(),
        metadata.len(),
        metadata.mtime(),
        metadata.mtime_nsec(),
        metadata.ctime(),
        metadata.ctime_nsec(),
    )
}

#[test]
fn owned_public_folder_reopen_validation_failure_keeps_same_receipt_for_offline_retry() {
    let _serial = lock_engine_tests();
    let mut peer = FolderPeer::new();
    let observed = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let source = peer.source("reopen source ü", 1);
        let source_original = std::fs::read(source.join("item 0 👋.txt"));
        let id = peer
            .owner
            .request_remote_folder_download(
                source.to_string_lossy().into_owned(),
                peer.receive_cache.to_string_lossy().into_owned(),
            )
            .map_err(|_| "public folder download admission")?;
        let complete = peer.terminal_with_wait(&id, WAIT)?;
        let token = complete
            .received_folder_token
            .clone()
            .ok_or("authentic public folder token missing")?;
        peer.joined_result()?;
        peer.disconnect_client()?;

        // Both handles come from the authentic network-minted token. The
        // internal Arc is an identity witness only; Save uses the public API.
        let original = crate::received_file::LOCAL_RECEIVED_FILES
            .open_folder(&token)
            .map_err(|_| "original authentic registry receipt")?;
        let initial = crate::received_folder::open_local_received_folder(token.clone())
            .map_err(|_| "initial authentic public reopen")?;
        let first = initial
            .manifest_page(0)
            .map_err(|_| "authentic initial manifest")?;
        initial.release_reader();
        drop(initial);
        let wrong_kind = crate::received_file::open_local_received_file(token.clone())
            .map(|reader| reader.release_reader());
        let retained_before = crate::received_file::LOCAL_RECEIVED_FILES.retained_count();
        let mut entries = std::fs::read_dir(&peer.receive_cache)
            .map_err(|_| "original authentic namespace listing")?;
        let namespace = entries
            .next()
            .ok_or("original namespace missing")?
            .map_err(|_| "original namespace entry")?
            .path();
        if entries.next().is_some() {
            return Err("original namespace was not exclusive");
        }
        let spool = namespace.join("folder-spool");
        let before =
            std::fs::symlink_metadata(&spool).map_err(|_| "original authentic spool identity")?;
        if !before.is_file() || before.mode() & 0o777 != 0o600 {
            return Err("original authentic spool is not private regular data");
        }
        let before = committed_spool_identity(&before);
        let (mut control, controlled_namespace) =
            HeldFolderParentMode::invalidate(&peer.receive_cache)?;
        let invalid_parent = control
            .directory
            .metadata()
            .map(|metadata| metadata.is_dir() && metadata.mode() & 0o077 != 0);
        let invalid_reopen = crate::received_folder::open_local_received_folder(token.clone())
            .map(|folder| folder.release_reader());
        let retained_during = crate::received_file::LOCAL_RECEIVED_FILES.retained_count();
        control.restore()?;
        drop(control);
        let after =
            std::fs::symlink_metadata(&spool).map_err(|_| "unchanged authentic spool identity")?;
        let after = committed_spool_identity(&after);
        let reopened_local = crate::received_file::LOCAL_RECEIVED_FILES
            .open_folder(&token)
            .map_err(|_| "same registry receipt after restoration")?;
        let same_receipt = Arc::ptr_eq(&original.receipt, &reopened_local.receipt);
        drop(original);
        drop(reopened_local);
        let reopened = crate::received_folder::open_local_received_folder(token.clone())
            .map_err(|_| "same public token offline retry")?;
        let retry = reopened
            .manifest_page(0)
            .map_err(|_| "retry authentic manifest")?;
        let entry_id = retry
            .entries
            .iter()
            .find(|entry| entry.components.len() == 1 && entry.components[0] == "item 0 👋.txt")
            .ok_or("retry authentic data entry missing")?
            .entry_id;
        let entry = reopened
            .open_entry(entry_id)
            .map_err(|_| "public authentic retry entry")?;
        let retry_bytes = entry
            .read_chunk(65_536)
            .map_err(|_| "public authentic retry data")?;
        let retry_eof = entry
            .read_chunk(1)
            .map_err(|_| "public authentic retry EOF")?;
        entry.release_reader();
        drop(entry);
        let saved = reopened
            .save_to(
                peer.exported.to_string_lossy().into_owned(),
                "retry saved ü".into(),
            )
            .map_err(|_| "actual offline Save after original storage restoration")?;
        let saved_bytes = std::fs::read(Path::new(&saved.saved_path).join("item 0 👋.txt"));
        let saved_zero = std::fs::read(Path::new(&saved.saved_path).join("nested/zero.txt"));
        let saved_empty = Path::new(&saved.saved_path).join("empty ü").is_dir();
        crate::received_folder::forget_local_received_folder(token.clone())
            .map_err(|_| "authentic explicit Forget")?;
        let absent_after_forget = crate::received_folder::open_local_received_folder(token)
            .map(|folder| folder.release_reader());
        let revoked_view = reopened.validate().is_err();
        reopened.release_reader();
        drop(reopened);
        Ok::<_, &'static str>((
            complete,
            source_original,
            first,
            wrong_kind,
            retained_before,
            retained_during,
            controlled_namespace == namespace,
            invalid_parent,
            invalid_reopen,
            before,
            after,
            same_receipt,
            retry,
            retry_bytes,
            retry_eof,
            saved.confirmation,
            saved_bytes,
            saved_zero,
            saved_empty,
            absent_after_forget,
            revoked_view,
        ))
    }));
    // The same actual07 client/host/pump/drain/supervisor/receipt/cache owner
    // joins and exact fixture retirement run on both expectedRED andGREEN.
    let mut retirement = peer.retire_actual_owners();
    peer.remove_exact_fixture(&mut retirement);
    retirement.assert_complete();
    let (
        complete,
        source_original,
        first,
        wrong_kind,
        retained_before,
        retained_during,
        same_namespace,
        invalid_parent,
        invalid_reopen,
        before,
        after,
        same_receipt,
        retry,
        retry_bytes,
        retry_eof,
        saved_confirmation,
        saved_bytes,
        saved_zero,
        saved_empty,
        absent_after_forget,
        revoked_view,
    ) = match observed {
        Ok(result) => result.expect("actual reversible public folder reopen scenario"),
        Err(failure) => std::panic::resume_unwind(failure),
    };
    assert_eq!(
        retirement.supervisors_joined,
        Ok(1),
        "the actual public folder supervisor and all source workers joined"
    );
    assert_eq!(complete.state, State::Completed);
    assert_eq!(complete.item_kind, Kind::Folder);
    assert_eq!(complete.bytes_transferred, complete.total_bytes);
    assert_eq!(
        complete.folder_confirmation,
        Some(LuminaFolderConfirmation::Confirmed)
    );
    assert!(complete.received_file_token.is_none() && complete.received_folder_token.is_some());
    assert!(
        matches!(wrong_kind, Err(crate::errors::LuminaFfiError::FileTransfer)),
        "an authentic folder token cannot open as an ordinary file"
    );
    assert!(
        same_namespace && invalid_parent.unwrap(),
        "the genuine held private storage gate was invalid during reopen"
    );
    assert!(
        matches!(invalid_reopen, Err(crate::errors::LuminaFfiError::InvalidInput(ref message)) if !message.trim().is_empty()),
        "a retained authentic receipt that fails storage validation is unavailable, not absent"
    );
    assert_eq!(
        retained_before, retained_during,
        "validation failure cannot remove retained receipt authority"
    );
    assert_eq!(
        before, after,
        "spool dev/inode/owner/mode/size/mtime/ctime and bytes were never changed by the reversible control"
    );
    assert!(
        same_receipt,
        "retry must reuse the exact genuine committed receipt, never remint path/size authority"
    );
    assert_eq!(first.version, retry.version);
    assert_eq!(first.root_name, retry.root_name);
    assert_eq!(first.total_entries, retry.total_entries);
    assert_eq!(first.total_bytes, retry.total_bytes);
    assert_eq!(first.entries.len(), retry.entries.len());
    for (initial, later) in first.entries.iter().zip(&retry.entries) {
        assert_eq!(initial.entry_id, later.entry_id);
        assert_eq!(initial.components, later.components);
        assert_eq!(initial.kind, later.kind);
        assert_eq!(initial.size, later.size);
    }
    assert_eq!(source_original.unwrap(), b"real source 0");
    assert_eq!(retry_bytes, b"real source 0");
    assert!(retry_eof.is_empty());
    assert_eq!(saved_confirmation, LuminaFolderConfirmation::Confirmed);
    assert_eq!(saved_bytes.unwrap(), b"real source 0");
    assert!(saved_zero.unwrap().is_empty() && saved_empty);
    assert!(
        matches!(
            absent_after_forget,
            Err(crate::errors::LuminaFfiError::FileTransfer)
        ),
        "only genuine Forget retires this token and makes it absent"
    );
    assert!(
        revoked_view,
        "genuine Forget also revokes the previously reopened view"
    );
}
