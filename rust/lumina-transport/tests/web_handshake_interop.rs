//! Explicit Node/WebCrypto gate; tests the production Rust handshake and both
//! directions of the browser handshake, control AEAD and canonical media AAD.
use lumina_core::{
    control::ControlMessage,
    error::{LuminaError, Result},
    protocol::VideoPacket,
};
use lumina_crypto::{Decryptor, Encryptor, LABEL_VIDEO_S2C};
use lumina_transport::handshake::{HandshakeIo, client_handshake_io, server_handshake_io};
use std::{future::Future, path::PathBuf, pin::Pin, process::Stdio};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader, Lines};
use tokio::process::{ChildStdin, ChildStdout, Command};

struct BrowserIo {
    input: ChildStdin,
    output: Lines<BufReader<ChildStdout>>,
    records: Option<(Encryptor, Decryptor)>,
}
impl BrowserIo {
    async fn send_binary(&mut self, bytes: &[u8]) -> Result<()> {
        let mut line = serde_json::to_vec(bytes)?;
        line.push(b'\n');
        self.input.write_all(&line).await?;
        self.input.flush().await?;
        Ok(())
    }
    async fn recv_binary(&mut self) -> Result<Vec<u8>> {
        let line = tokio::time::timeout(std::time::Duration::from_secs(4), self.output.next_line())
            .await
            .map_err(|_| LuminaError::Transport("browser fixture timed out".into()))??
            .ok_or_else(|| LuminaError::Transport("browser fixture closed".into()))?;
        if line.len() > 128 * 1024 {
            return Err(LuminaError::Transport(
                "browser fixture frame exceeds bound".into(),
            ));
        }
        Ok(serde_json::from_str(&line)?)
    }
}
impl HandshakeIo for BrowserIo {
    fn send_msg<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>> {
        Box::pin(async move {
            let plain = message.encode();
            let wire = match self.records.as_mut() {
                Some((send, _)) => send.encrypt(&plain)?,
                None => plain,
            };
            self.send_binary(&wire).await
        })
    }
    fn recv_msg<'a>(
        &'a mut self,
    ) -> Pin<Box<dyn Future<Output = Result<ControlMessage>> + Send + 'a>> {
        Box::pin(async move {
            let wire = self.recv_binary().await?;
            let plain = match self.records.as_mut() {
                Some((_, receive)) => receive.decrypt_packet(&wire)?,
                None => wire,
            };
            ControlMessage::decode(&plain)
        })
    }
    fn enable_control_crypto(&mut self, send: &[u8; 32], receive: &[u8; 32]) -> Result<()> {
        self.records = Some((Encryptor::new(send), Decryptor::new(receive)));
        Ok(())
    }
}

impl lumina_transport::session_intent::SessionIntentIo for BrowserIo {
    fn crypto_enabled(&self) -> bool {
        self.records.is_some()
    }
}

#[tokio::test]
#[ignore = "requires Node with WebCrypto X25519; run explicitly as browser/native interoperability gate"]
async fn rust_browser_endpoint_proofs_control_records_and_video_header_aad_interoperate() {
    for role in ["viewer", "host"] {
        let fixture = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../app/web/test/fixtures/native-peer.mjs");
        let mut child = Command::new("node")
            .arg(fixture)
            .arg(role)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .kill_on_drop(true)
            .spawn()
            .expect("Node interoperability runtime must be installed for this explicit gate");
        let mut io = BrowserIo {
            input: child.stdin.take().unwrap(),
            output: BufReader::new(child.stdout.take().unwrap()).lines(),
            records: None,
        };
        let credential = b"owner-only-native-browser-interop-fixture";
        let secret = if role == "viewer" {
            server_handshake_io(&mut io, credential).await.unwrap()
        } else {
            client_handshake_io(&mut io, credential).await.unwrap()
        };
        let profile = lumina_core::control::StreamConfigPayload {
            max_width: 1920,
            max_height: 1080,
            bitrate_kbps: 4_000,
            max_fps: 30,
            color_space: "SRGB".into(),
        };
        if role == "viewer" {
            let (_, cursor, accepted) =
                lumina_transport::session_intent::server_with_cursor_codec_and_profile(
                    &mut io,
                    true,
                    lumina_core::capabilities::VideoCodec::Vp8,
                    false,
                    profile.clone(),
                )
                .await
                .unwrap();
            assert!(!cursor);
            assert_eq!(accepted, Some(profile));
        } else {
            let (codec, cursor, accepted) =
                lumina_transport::session_intent::client_with_cursor_codec_and_profile(
                    &mut io,
                    profile.clone(),
                )
                .await
                .unwrap();
            assert_eq!(codec, lumina_core::capabilities::VideoCodec::Vp8);
            assert!(!cursor);
            assert_eq!(accepted, profile);
        }
        let browser_control = io.recv_msg().await.unwrap();
        assert_eq!(browser_control.payload, b"browser-owned-control");
        io.send_msg(&ControlMessage {
            kind: 1,
            payload: b"native-owned-control".to_vec(),
        })
        .await
        .unwrap();
        if role == "viewer" {
            let mut packet = VideoPacket {
                width: 1920,
                height: 1080,
                timestamp_us: 47,
                keyframe: true,
                encrypted: false,
                payload: vec![7, 8, 9],
            };
            lumina_crypto::encrypt_video_packet(
                &mut Encryptor::new(&secret.key(LABEL_VIDEO_S2C)),
                &mut packet,
                &[],
            )
            .unwrap();
            io.send_binary(&packet.encode()).await.unwrap();
        } else {
            let packet = VideoPacket::decode(&io.recv_binary().await.unwrap()).unwrap();
            let mut decoder = Decryptor::new(&secret.key(LABEL_VIDEO_S2C));
            let mut forged = packet.clone();
            forged.width += 1;
            assert!(lumina_crypto::decrypt_video_packet(&mut decoder, &forged).is_err());
            assert_eq!(
                lumina_crypto::decrypt_video_packet(&mut decoder, &packet).unwrap(),
                [7, 8, 9]
            );
        }
        assert!(
            tokio::time::timeout(std::time::Duration::from_secs(4), child.wait())
                .await
                .unwrap()
                .unwrap()
                .success()
        );
    }
}
