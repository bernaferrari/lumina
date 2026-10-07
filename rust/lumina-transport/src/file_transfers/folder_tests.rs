// Included inside the existing actual encrypted QUIC tests module.
// No compositor/input/services/identity configuration is constructed.
#[cfg(unix)]
mod folder_flows {
    use super::*;
    use lumina_core::control::{FolderHeader, FolderOperation, FolderOutcome, FolderRequest, MSG_FOLDER_RESPONSE};
    use lumina_core::folder_transfer::{Admission, FolderDownloadPlan, FolderEntryKind, FolderManifest, ReceivedFolderBuilder};
    use lumina_core::file_transfer::PrivateReceiveDirectory;
    use std::os::unix::fs::{DirBuilderExt, PermissionsExt};
    use std::path::Path;

    // Real setup enumeration uses the same bounded admission as the host.
    static SERIAL: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

    fn cache(dir: &Directory) -> PathBuf {
        std::fs::set_permissions(&dir.0, std::fs::Permissions::from_mode(0o700)).unwrap();
        let path = dir.0.join("private-cache");
        std::fs::DirBuilder::new().mode(0o700).create(&path).unwrap();
        path
    }
    fn guard() -> Admission { Arc::new(|| true) }
    fn manifest(dir: &Directory) -> FolderManifest {
        FolderDownloadPlan::prepare(&dir.0, Path::new("source 📁"), guard()).unwrap().manifest().clone()
    }
    fn source_tree(dir: &Directory) {
        std::fs::create_dir(dir.0.join("source 📁")).unwrap();
        std::fs::create_dir(dir.0.join("source 📁/.empty")).unwrap();
        std::fs::create_dir(dir.0.join("source 📁/日本語")).unwrap();
        std::fs::write(dir.0.join("source 📁/日本語/ Résumé 🦀.txt"), b"authentic nested bytes").unwrap();
        std::fs::write(dir.0.join("source 📁/zero"), []).unwrap();
        std::fs::create_dir(dir.0.join("destination")).unwrap();
    }
    async fn send_request(pair: &mut Pair, files: &mut FileTransferSession, operation: FolderOperation, id: &str, permitted: bool) {
        let message = ControlMessage::folder_request(&FolderRequest { version: 1, request_id: id.into(), operation }).unwrap();
        pair.viewer.send_message(&message).await.unwrap();
        let received = tokio::time::timeout(DEADLINE, pair.host.recv_message()).await.unwrap().unwrap();
        assert_eq!(received, message, "Actual authenticated control bytes");
        assert!(files.handle(&received, permitted).await.unwrap());
    }
    async fn outcome(pair: &mut Pair, id: &str) -> FolderOutcome {
        let response = tokio::time::timeout(DEADLINE, pair.viewer.recv_message()).await.unwrap().unwrap();
        assert_eq!(response.kind, MSG_FOLDER_RESPONSE);
        let response = response.parse_folder_response().unwrap();
        assert_eq!(response.request_id, id); response.outcome
    }
    async fn operation(pair: &mut Pair, files: &mut FileTransferSession, op: FolderOperation, id: &str) -> FolderOutcome {
        send_request(pair, files, op, id, true).await; outcome(pair, id).await
    }
    async fn prepare_upload(pair: &mut Pair, files: &mut FileTransferSession, dir: &Directory, manifest: &FolderManifest) -> String {
        let header = FolderHeader { root_name: manifest.root_name.clone(), total_entries: manifest.entries.len() as u32, total_bytes: manifest.total_bytes };
        let prepared = operation(pair, files, FolderOperation::BeginUpload { destination: dir.0.join("destination").to_string_lossy().into_owned(), header: header.clone() }, "begin").await;
        let FolderOutcome::Prepared { group_id, header: received } = prepared else { panic!("actual upload prepare failed: {prepared:?}"); };
        assert_eq!(received, header);
        let mut cursor = 0;
        while cursor < manifest.entries.len() {
            let page = manifest.page(cursor).unwrap();
            assert_eq!(operation(pair, files, FolderOperation::UploadPage { group_id: group_id.clone(), cursor: cursor as u32, entries: page.entries.to_vec() }, "page").await,
                FolderOutcome::Ready { group_id: group_id.clone() });
            cursor += page.entries.len();
        }
        assert_eq!(operation(pair, files, FolderOperation::SealUpload { group_id: group_id.clone() }, "seal").await, FolderOutcome::Ready { group_id: group_id.clone() });
        group_id
    }
    async fn wire_file(pair: &mut Pair, files: &mut FileTransferSession, message: ControlMessage) -> Response {
        pair.request(files, message, true).await
    }

    #[tokio::test]
    async fn authentic_folder_upload_real_eof_and_atomic_export_preserve_unicode_empty_and_zero() {
        let _serial = SERIAL.lock().await;
        let dir = Directory::new(); let private = cache(&dir); source_tree(&dir);
        let manifest = manifest(&dir);
        let source = FolderDownloadPlan::prepare(&dir.0, Path::new("source 📁"), guard()).unwrap();
        let mut pair = Pair::new().await; let mut files = pair.files().with_folder_cache(&private);
        let group_id = prepare_upload(&mut pair, &mut files, &dir, &manifest).await;
        for entry in manifest.entries.iter().filter(|entry| entry.kind == FolderEntryKind::File) {
            let id = format!("real-folder-upload-{}", entry.id);
            assert_eq!(operation(&mut pair, &mut files, FolderOperation::UploadEntry { group_id: group_id.clone(), entry_id: entry.id, transfer_id: id.clone() }, "bind").await,
                FolderOutcome::Bound { group_id: group_id.clone(), entry_id: entry.id, transfer_id: id.clone() });
            let accepted = wire_file(&mut pair, &mut files, ControlMessage::file_start(&FileStartPayload { transfer_id: id.clone(),
                file_name: "../untrusted wire name 🦀".into(), total_bytes: entry.size, direction: "UPLOAD".into(), remote_path: None })).await;
            assert_eq!(accepted.state, State::Accepted);
            let (mut reader, _, _) = source.open_file(entry.id).unwrap();
            let mut chunks = FileChunker::new(FILE_CHUNK_SIZE / 2);
            while let Some((offset, eof, bytes)) = chunks.next_chunk(&mut reader).unwrap() {
                let response = wire_file(&mut pair, &mut files, ControlMessage::file_chunk(&id, offset, bytes, eof)).await;
                assert_eq!(response.state, if eof { State::Completed } else { State::Progress });
                assert_eq!(response.total_bytes, entry.size);
            }
            assert!(!dir.0.join("destination/source 📁").exists(), "No visible incomplete destination");
        }
        assert_eq!(operation(&mut pair, &mut files, FolderOperation::Finish { group_id: group_id.clone() }, "finish").await,
            FolderOutcome::Completed { group_id: group_id.clone(), total_bytes: manifest.total_bytes });
        assert_eq!(std::fs::read(dir.0.join("destination/source 📁/日本語/ Résumé 🦀.txt")).unwrap(), b"authentic nested bytes");
        assert!(dir.0.join("destination/source 📁/.empty").is_dir());
        assert_eq!(std::fs::read(dir.0.join("destination/source 📁/zero")).unwrap(), b"");
        // A late cancellation joins actual Finished and reports the real commit.
        assert_eq!(operation(&mut pair, &mut files, FolderOperation::Cancel { group_id: group_id.clone() }, "late-cancel").await,
            FolderOutcome::Completed { group_id, total_bytes: manifest.total_bytes });
        assert_eq!(std::fs::read_dir(private).unwrap().count(), 0, "Only owned private cache was retired");
    }

    #[tokio::test]
    async fn authentic_folder_download_uses_real_credit_eof_group_and_rejects_foreign_seal() {
        let _serial = SERIAL.lock().await;
        let dir = Directory::new(); let private = cache(&dir); source_tree(&dir);
        let mut pair = Pair::new().await; let mut files = pair.files().with_folder_cache(&private);
        let prepared = operation(&mut pair, &mut files, FolderOperation::PrepareDownload { path: dir.0.join("source 📁").to_string_lossy().into_owned() }, "prepare").await;
        let FolderOutcome::Prepared { group_id, header } = prepared else { panic!("actual download prepare failed: {prepared:?}"); };
        // Invalid cross-phase command does not drop/replace the held source plan.
        assert!(matches!(operation(&mut pair, &mut files, FolderOperation::SealUpload { group_id: "foreign-group".into() }, "foreign-seal").await, FolderOutcome::Failed { .. }));
        let mut entries = vec![]; let mut cursor = 0;
        loop {
            let page = operation(&mut pair, &mut files, FolderOperation::Page { group_id: group_id.clone(), cursor }, "manifest").await;
            let FolderOutcome::Manifest { entries: part, next_cursor, .. } = page else { panic!("held plan was lost: {page:?}"); };
            entries.extend(part); if let Some(next) = next_cursor { cursor = next; } else { break; }
        }
        let manifest = FolderManifest { version: 1, root_name: header.root_name, entries, total_bytes: header.total_bytes };
        assert_eq!(manifest.entries.len(), header.total_entries as usize); manifest.validate().unwrap();
        let namespace = Arc::new(PrivateReceiveDirectory::create_in(&private).unwrap());
        let mut builder = ReceivedFolderBuilder::create_private(namespace.clone(), "actual-group", manifest.clone(), guard()).unwrap();
        let mut receiver = FileTransferReceiver::default();
        for entry in manifest.entries.iter().filter(|entry| entry.kind == FolderEntryKind::File) {
            let id = format!("real-folder-download-{}", entry.id);
            send_request(&mut pair, &mut files, FolderOperation::DownloadEntry { group_id: group_id.clone(), entry_id: entry.id, transfer_id: id.clone() }, "entry", true).await;
            let mut bound = false; let mut eof = false;
            while !bound || !eof {
                let message = tokio::time::timeout(DEADLINE, pair.viewer.recv_message()).await.unwrap().unwrap();
                if message.kind == MSG_FOLDER_RESPONSE {
                    let response = message.parse_folder_response().unwrap(); assert_eq!(response.request_id, "entry");
                    assert_eq!(response.outcome, FolderOutcome::Bound { group_id: group_id.clone(), entry_id: entry.id, transfer_id: id.clone() }); bound = true; continue;
                }
                let response = if message.kind == MSG_FILE_START {
                    let start = message.parse_file_start().unwrap(); assert_eq!(start.transfer_id, id); assert_eq!(start.total_bytes, entry.size);
                    receiver.start_private(&start, namespace.clone())
                } else {
                    assert_eq!(message.kind, MSG_FILE_CHUNK);
                    let (wire_id, offset, final_chunk, data) = message.parse_file_chunk().unwrap(); assert_eq!(wire_id, id);
                    eof = final_chunk; receiver.chunk(&id, offset, eof, &data)
                };
                assert!(matches!(response.state, State::Accepted | State::Progress | State::Completed));
                pair.viewer.send_message(&ControlMessage::file_transfer_response(&response)).await.unwrap();
                let actual = tokio::time::timeout(DEADLINE, pair.host.recv_message()).await.unwrap().unwrap();
                assert!(files.handle(&actual, true).await.unwrap());
            }
            builder.import(entry.id, receiver.take_committed_file(&id).expect("actual local EOF")).unwrap();
        }
        let group = builder.finish().unwrap();
        assert_eq!(operation(&mut pair, &mut files, FolderOperation::Finish { group_id: group_id.clone() }, "finish").await,
            FolderOutcome::Completed { group_id, total_bytes: manifest.total_bytes });
        let data = manifest.entries.iter().find(|entry| entry.components.last().is_some_and(|name| name == " Résumé 🦀.txt")).unwrap();
        assert_eq!(group.read_at(data.id, 0, 64).unwrap(), b"authentic nested bytes");
        drop(files); drop(pair); drop(receiver); drop(namespace);
        group.revoke().unwrap(); assert_eq!(std::fs::read_dir(private).unwrap().count(), 0);
    }

    #[tokio::test]
    async fn authenticated_folder_cancel_before_start_and_during_real_partial_remove_only_owned_cache() {
        let _serial = SERIAL.lock().await;
        for partial in [false, true] {
            let dir = Directory::new(); let private = cache(&dir); source_tree(&dir);
            std::fs::write(dir.0.join("unrelated"), b"keep").unwrap();
            let manifest = manifest(&dir); let mut pair = Pair::new().await; let mut files = pair.files().with_folder_cache(&private);
            let group_id = prepare_upload(&mut pair, &mut files, &dir, &manifest).await;
            let entry = manifest.entries.iter().find(|entry| entry.kind == FolderEntryKind::File && entry.size > 0).unwrap();
            let id = "owned-partial".to_owned();
            assert!(matches!(operation(&mut pair, &mut files, FolderOperation::UploadEntry { group_id: group_id.clone(), entry_id: entry.id, transfer_id: id.clone() }, "bind").await, FolderOutcome::Bound { .. }));
            if partial {
                assert_eq!(wire_file(&mut pair, &mut files, ControlMessage::file_start(&FileStartPayload { transfer_id: id.clone(), file_name: "wire".into(), total_bytes: entry.size, direction: "upload".into(), remote_path: None })).await.state, State::Accepted);
                assert_eq!(wire_file(&mut pair, &mut files, ControlMessage::file_chunk(&id, 0, b"auth", false)).await.state, State::Progress);
            }
            assert_eq!(operation(&mut pair, &mut files, FolderOperation::Cancel { group_id: group_id.clone() }, "cancel").await, FolderOutcome::Cancelled { group_id });
            assert!(!dir.0.join("destination/source 📁").exists());
            assert_eq!(std::fs::read_dir(private).unwrap().count(), 0);
            assert_eq!(std::fs::read(dir.0.join("unrelated")).unwrap(), b"keep");
        }
    }

    #[tokio::test]
    async fn authenticated_folder_rejects_old_ordinary_receipt_identity_and_permission_denial() {
        let _serial = SERIAL.lock().await;
        let dir = Directory::new(); let private = cache(&dir); source_tree(&dir);
        let manifest = manifest(&dir); let mut pair = Pair::new().await; let mut files = pair.files().with_folder_cache(&private);
        let old = FileStartPayload { transfer_id: "old-ordinary".into(), file_name: "old.txt".into(), total_bytes: b"authentic nested bytes".len() as u64,
            direction: "upload".into(), remote_path: Some(dir.0.join("destination").to_string_lossy().into_owned()) };
        assert_eq!(wire_file(&mut pair, &mut files, ControlMessage::file_start(&old)).await.state, State::Accepted);
        assert_eq!(wire_file(&mut pair, &mut files, ControlMessage::file_chunk(&old.transfer_id, 0, b"authentic nested bytes", true)).await.state, State::Completed);
        let group_id = prepare_upload(&mut pair, &mut files, &dir, &manifest).await;
        let entry = manifest.entries.iter().find(|entry| entry.kind == FolderEntryKind::File && entry.size == b"authentic nested bytes".len() as u64).unwrap();
        assert!(matches!(operation(&mut pair, &mut files, FolderOperation::UploadEntry { group_id: group_id.clone(), entry_id: entry.id, transfer_id: old.transfer_id }, "reused-id").await,
            FolderOutcome::Failed { error: lumina_core::control::FolderFailure::InvalidEntry }));
        assert!(matches!(operation(&mut pair, &mut files, FolderOperation::Finish { group_id: group_id.clone() }, "unfinished").await, FolderOutcome::Failed { .. }));
        assert_eq!(operation(&mut pair, &mut files, FolderOperation::Cancel { group_id: group_id.clone() }, "cancel").await, FolderOutcome::Cancelled { group_id });
        send_request(&mut pair, &mut files, FolderOperation::PrepareDownload { path: dir.0.join("source 📁").to_string_lossy().into_owned() }, "denied", false).await;
        assert!(matches!(outcome(&mut pair, "denied").await, FolderOutcome::Failed { error: lumina_core::control::FolderFailure::PermissionDenied }));
        assert!(!dir.0.join("destination/source 📁").exists());
        assert_eq!(std::fs::read(dir.0.join("destination/old.txt")).unwrap(), b"authentic nested bytes");
        assert_eq!(std::fs::read_dir(private).unwrap().count(), 0);
    }
    #[tokio::test]
    async fn genuine_eof_replay_cannot_publish_cached_success_while_owned_import_is_paused_or_failed() {
        let _serial = SERIAL.lock().await;
        let dir = Directory::new(); let private = cache(&dir); source_tree(&dir);
        let manifest = manifest(&dir); let gate = Arc::new(super::super::folders::ImportGate::default());
        let mut pair = Pair::new().await;
        let mut files = pair.files().with_folder_cache(&private).with_folder_import_gate(gate.clone());
        let group_id = prepare_upload(&mut pair, &mut files, &dir, &manifest).await;
        let entry = manifest.entries.iter().find(|entry| entry.kind == FolderEntryKind::File && entry.size > 0).unwrap();
        let id = "actual-gated-eof".to_owned();
        assert!(matches!(operation(&mut pair, &mut files, FolderOperation::UploadEntry { group_id: group_id.clone(), entry_id: entry.id, transfer_id: id.clone() }, "bind").await, FolderOutcome::Bound { .. }));
        assert_eq!(wire_file(&mut pair, &mut files, ControlMessage::file_start(&FileStartPayload { transfer_id: id.clone(), file_name: "wire".into(), total_bytes: entry.size, direction: "upload".into(), remote_path: None })).await.state, State::Accepted);
        let eof = ControlMessage::file_chunk(&id, 0, b"authentic nested bytes", true);
        pair.viewer.send_message(&eof).await.unwrap();
        let received = tokio::time::timeout(DEADLINE, pair.host.recv_message()).await.unwrap().unwrap();
        files.handle(&received, true).await.unwrap();
        tokio::time::timeout(DEADLINE, gate.entered.notified()).await.expect("The real owned import has captured authentic EOF");
        // Fresh encrypted send of the same application record reaches retained
        // receiver Completed; import is still genuinely held before its FS copy.
        pair.viewer.send_message(&eof).await.unwrap();
        let replay = tokio::time::timeout(DEADLINE, pair.host.recv_message()).await.unwrap().unwrap();
        files.handle(&replay, true).await.unwrap();
        assert!(tokio::time::timeout(Duration::from_millis(100), pair.viewer.recv_message()).await.is_err(),
            "A cached child EOF must not bypass the actual pending import");
        let namespace = files.folder_private_path().expect("exact owned fixture namespace");
        std::fs::set_permissions(&namespace, std::fs::Permissions::from_mode(0o755)).unwrap();
        gate.resume.notify_one();
        let failed = tokio::time::timeout(DEADLINE, pair.viewer.recv_message()).await.unwrap().unwrap().parse_file_transfer_response().unwrap();
        assert_eq!(failed.state, State::Failed); assert_eq!(failed.error, Some(Failure::WriteFailed));
        let duplicate = wire_file(&mut pair, &mut files, eof).await;
        assert_eq!(duplicate, failed, "Failed import remains truthful on later cached EOF");
        std::fs::set_permissions(&namespace, std::fs::Permissions::from_mode(0o700)).unwrap();
        assert_eq!(operation(&mut pair, &mut files, FolderOperation::Cancel { group_id: group_id.clone() }, "cancel").await, FolderOutcome::Cancelled { group_id });
        assert!(!dir.0.join("destination/source 📁").exists());
        assert_eq!(std::fs::read_dir(private).unwrap().count(), 0, "Joined cleanup retires only genuine owned cache");
    }

    #[tokio::test]
    async fn authenticated_cancel_joins_real_eof_import_without_false_child_completion() {
        let _serial = SERIAL.lock().await;
        let dir = Directory::new(); let private = cache(&dir); source_tree(&dir);
        let manifest = manifest(&dir); let gate = Arc::new(super::super::folders::ImportGate::default());
        let mut pair = Pair::new().await;
        let mut files = pair.files().with_folder_cache(&private).with_folder_import_gate(gate.clone());
        let group_id = prepare_upload(&mut pair, &mut files, &dir, &manifest).await;
        let entry = manifest.entries.iter().find(|entry| entry.kind == FolderEntryKind::File && entry.size > 0).unwrap();
        let id = "cancel-owned-eof".to_owned();
        assert!(matches!(operation(&mut pair, &mut files, FolderOperation::UploadEntry { group_id: group_id.clone(), entry_id: entry.id, transfer_id: id.clone() }, "bind").await, FolderOutcome::Bound { .. }));
        assert_eq!(wire_file(&mut pair, &mut files, ControlMessage::file_start(&FileStartPayload { transfer_id: id.clone(), file_name: "wire".into(), total_bytes: entry.size, direction: "upload".into(), remote_path: None })).await.state, State::Accepted);
        pair.viewer.send_message(&ControlMessage::file_chunk(&id, 0, b"authentic nested bytes", true)).await.unwrap();
        let received = tokio::time::timeout(DEADLINE, pair.host.recv_message()).await.unwrap().unwrap();
        files.handle(&received, true).await.unwrap();
        tokio::time::timeout(DEADLINE, gate.entered.notified()).await.expect("Owned import holds a genuine EOF receipt");
        assert_eq!(operation(&mut pair, &mut files, FolderOperation::Cancel { group_id: group_id.clone() }, "cancel-during-import").await, FolderOutcome::Cancelled { group_id });
        assert!(tokio::time::timeout(Duration::from_millis(100), pair.viewer.recv_message()).await.is_err(), "Retired import cannot report Completed");
        assert!(!dir.0.join("destination/source 📁").exists());
        assert_eq!(std::fs::read_dir(private).unwrap().count(), 0, "Actual worker joined before namespace retirement");
    }

    #[tokio::test]
    async fn seventy_authentic_children_use_one_spool_and_reject_a_reused_folder_id() {
        let _serial = SERIAL.lock().await;
        let dir = Directory::new(); let private = cache(&dir); source_tree(&dir);
        std::fs::remove_file(dir.0.join("source 📁/zero")).unwrap();
        std::fs::remove_file(dir.0.join("source 📁/日本語/ Résumé 🦀.txt")).unwrap();
        for index in 0..70 { std::fs::write(dir.0.join(format!("source 📁/file {index} 🦀")), [index as u8]).unwrap(); }
        let manifest = manifest(&dir);
        let source = FolderDownloadPlan::prepare(&dir.0, Path::new("source 📁"), guard()).unwrap();
        let mut pair = Pair::new().await; let mut files = pair.files().with_folder_cache(&private);
        let group_id = prepare_upload(&mut pair, &mut files, &dir, &manifest).await;
        let entries: Vec<_> = manifest.entries.iter().filter(|entry| entry.kind == FolderEntryKind::File).collect();
        assert_eq!(entries.len(), 70);
        let first_id = "genuine-folder-child-0".to_owned();
        for (index, entry) in entries.iter().enumerate() {
            let id = format!("genuine-folder-child-{index}");
            if index == 1 {
                assert_eq!(operation(&mut pair, &mut files, FolderOperation::UploadEntry { group_id: group_id.clone(), entry_id: entry.id, transfer_id: first_id.clone() }, "reused-child" ).await,
                    FolderOutcome::Failed { error: lumina_core::control::FolderFailure::InvalidEntry });
            }
            assert!(matches!(operation(&mut pair, &mut files, FolderOperation::UploadEntry { group_id: group_id.clone(), entry_id: entry.id, transfer_id: id.clone() }, "bind" ).await, FolderOutcome::Bound { .. }));
            assert_eq!(wire_file(&mut pair, &mut files, ControlMessage::file_start(&FileStartPayload { transfer_id: id.clone(), file_name: "wire".into(), total_bytes: entry.size, direction: "upload".into(), remote_path: None })).await.state, State::Accepted);
            let (mut reader, _, _) = source.open_file(entry.id).unwrap();
            let mut chunker = FileChunker::new(FILE_CHUNK_SIZE / 2);
            while let Some((offset, eof, data)) = chunker.next_chunk(&mut reader).unwrap() {
                assert_eq!(wire_file(&mut pair, &mut files, ControlMessage::file_chunk(&id, offset, data, eof)).await.state, if eof { State::Completed } else { State::Progress });
            }
        }
        assert_eq!(operation(&mut pair, &mut files, FolderOperation::Finish { group_id: group_id.clone() }, "finish" ).await, FolderOutcome::Completed { group_id: group_id.clone(), total_bytes: 70 });
        assert_eq!(operation(&mut pair, &mut files, FolderOperation::Cancel { group_id: group_id.clone() }, "retire" ).await, FolderOutcome::Completed { group_id, total_bytes: 70 });
        for index in 0..70 { assert_eq!(std::fs::read(dir.0.join(format!("destination/source 📁/file {index} 🦀"))).unwrap(), [index as u8]); }
        assert_eq!(std::fs::read_dir(private).unwrap().count(), 0);
    }

}
