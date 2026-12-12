//! Bound, host-signed handshake over an in-memory channel pair.

use super::*;
use tokio::sync::mpsc;

type Tamper = Box<dyn FnMut(&mut ControlMessage) + Send>;

/// One end of an in-memory control channel. `tamper` rewrites every message
/// this end sends, standing in for a relay on the path.
struct MemoryIo {
    tx: mpsc::UnboundedSender<ControlMessage>,
    rx: mpsc::UnboundedReceiver<ControlMessage>,
    tamper: Option<Tamper>,
    crypto_enabled: bool,
}

impl HandshakeIo for MemoryIo {
    fn send_msg<'a>(
        &'a mut self,
        message: &'a ControlMessage,
    ) -> Pin<Box<dyn Future<Output = Result<()>> + Send + 'a>> {
        Box::pin(async move {
            let mut message = message.clone();
            if let Some(tamper) = self.tamper.as_mut() {
                tamper(&mut message);
            }
            self.tx
                .send(message)
                .map_err(|_| LuminaError::Transport("control stream closed".into()))
        })
    }

    fn recv_msg<'a>(
        &'a mut self,
    ) -> Pin<Box<dyn Future<Output = Result<ControlMessage>> + Send + 'a>> {
        Box::pin(async move {
            self.rx
                .recv()
                .await
                .ok_or_else(|| LuminaError::Transport("control stream closed".into()))
        })
    }

    fn enable_control_crypto(&mut self, _send: &[u8; 32], _recv: &[u8; 32]) -> Result<()> {
        self.crypto_enabled = true;
        Ok(())
    }
}

fn pair() -> (MemoryIo, MemoryIo) {
    let (viewer_tx, host_rx) = mpsc::unbounded_channel();
    let (host_tx, viewer_rx) = mpsc::unbounded_channel();
    (
        MemoryIo {
            tx: viewer_tx,
            rx: viewer_rx,
            tamper: None,
            crypto_enabled: false,
        },
        MemoryIo {
            tx: host_tx,
            rx: host_rx,
            tamper: None,
            crypto_enabled: false,
        },
    )
}

const CREDENTIAL: &[u8] = b"bound-handshake-fixture-credential";

fn credentials() -> Vec<(String, Vec<u8>)> {
    vec![("viewer-1".to_owned(), CREDENTIAL.to_vec())]
}

fn identity() -> (crate::tls::SelfSigned, HostIdentity) {
    let identity = crate::tls::generate_self_signed().unwrap();
    let host = HostIdentity::new(&identity).unwrap();
    (identity, host)
}

struct Outcome {
    viewer: Result<SessionSecret>,
    host: Result<AuthenticatedSession>,
    viewer_crypto: bool,
    host_crypto: bool,
}

async fn run(
    mut viewer: MemoryIo,
    mut host: MemoryIo,
    pin: &HostPin,
    viewer_binding: [u8; 32],
    host_proof: Option<HostProof<'_>>,
) -> Outcome {
    let credentials = credentials();
    let (viewer_result, host_result) = tokio::join!(
        async {
            let result = client_handshake_io_bound(
                &mut viewer,
                CREDENTIAL,
                ViewerExpectation {
                    host_pin: pin,
                    channel_binding: viewer_binding,
                },
            )
            .await;
            // Like a real transport, a finished side closes its end.
            viewer.tx = mpsc::unbounded_channel().0;
            result
        },
        async {
            let result = server_handshake_io_bound(&mut host, &credentials, host_proof).await;
            host.tx = mpsc::unbounded_channel().0;
            result
        },
    );
    Outcome {
        viewer: viewer_result,
        host: host_result,
        viewer_crypto: viewer.crypto_enabled,
        host_crypto: host.crypto_enabled,
    }
}

#[tokio::test]
async fn bound_handshake_authenticates_the_pinned_host_by_certificate_or_fingerprint() {
    let (certificate, host_identity) = identity();
    for pin in [
        HostPin::new(certificate.cert().to_vec()).unwrap(),
        HostPin::new(host_identity.fingerprint().to_vec()).unwrap(),
    ] {
        let (viewer, host) = pair();
        let outcome = run(
            viewer,
            host,
            &pin,
            [7; 32],
            Some(HostProof {
                identity: &host_identity,
                channel_binding: [7; 32],
            }),
        )
        .await;
        let viewer = outcome.viewer.expect("viewer must accept the pinned host");
        let host = outcome.host.expect("host must accept the paired viewer");
        assert!(host.bound);
        assert_eq!(host.credential_id, "viewer-1");
        assert_eq!(
            viewer.key(lumina_crypto::LABEL_VIDEO_S2C),
            host.secret.key(lumina_crypto::LABEL_VIDEO_S2C)
        );
        assert!(outcome.viewer_crypto && outcome.host_crypto);
    }
}

#[tokio::test]
async fn a_credential_holder_without_the_pinned_key_cannot_impersonate_the_host() {
    let (certificate, _) = identity();
    let (impostor_certificate, impostor) = identity();
    let pin = HostPin::new(certificate.cert().to_vec()).unwrap();

    // The impostor knows the credential and the channel binding (it controls
    // signalling). With its own certificate the transcripts already differ.
    let (viewer, host) = pair();
    let outcome = run(
        viewer,
        host,
        &pin,
        [7; 32],
        Some(HostProof {
            identity: &impostor,
            channel_binding: [7; 32],
        }),
    )
    .await;
    assert!(outcome.viewer.is_err());
    assert!(!outcome.viewer_crypto, "nothing may run over the session");

    // Presenting the pinned (public) certificate does not help without its
    // private key: the signature does not verify.
    let forged = HostIdentity::new(
        &crate::tls::SelfSigned::from_der(
            certificate.cert().to_vec(),
            impostor_certificate.key().secret_der().to_vec(),
        )
        .unwrap(),
    )
    .unwrap();
    let (viewer, host) = pair();
    let outcome = run(
        viewer,
        host,
        &pin,
        [7; 32],
        Some(HostProof {
            identity: &forged,
            channel_binding: [7; 32],
        }),
    )
    .await;
    assert!(
        outcome.host.is_ok(),
        "the impostor holds the credential, so the viewer's proof verifies"
    );
    assert!(
        matches!(outcome.viewer, Err(LuminaError::Auth(_))),
        "the viewer must refuse a host that cannot sign for the pinned certificate"
    );
    assert!(!outcome.viewer_crypto, "nothing may run over the session");
}

#[tokio::test]
async fn a_relay_that_splices_two_channels_breaks_the_handshake() {
    let (certificate, host_identity) = identity();
    let pin = HostPin::new(certificate.cert().to_vec()).unwrap();
    let (viewer, host) = pair();
    // Different DTLS fingerprints on each leg give different bindings.
    let outcome = run(
        viewer,
        host,
        &pin,
        [1; 32],
        Some(HostProof {
            identity: &host_identity,
            channel_binding: [2; 32],
        }),
    )
    .await;
    assert!(matches!(outcome.host, Err(LuminaError::Auth(_))));
    assert!(outcome.viewer.is_err());
    assert!(!outcome.viewer_crypto && !outcome.host_crypto);
}

#[tokio::test]
async fn a_stripped_or_altered_host_signature_is_refused() {
    let (certificate, host_identity) = identity();
    let pin = HostPin::new(certificate.cert().to_vec()).unwrap();
    let tampers: Vec<Tamper> = vec![
        // Remove the bound host-signature fields from the host's final message.
        Box::new(|message: &mut ControlMessage| {
            if let Ok(mut proof) = serde_json::from_slice::<AuthProof>(&message.payload)
                && proof.signature.is_some()
            {
                proof.certificate = None;
                proof.signature = None;
                proof.signature_scheme = None;
                message.payload = serde_json::to_vec(&proof).unwrap();
            }
        }),
        // Flip one signature byte.
        Box::new(|message: &mut ControlMessage| {
            if let Ok(mut proof) = serde_json::from_slice::<AuthProof>(&message.payload)
                && let Some(signature) = proof.signature.as_deref()
            {
                let mut raw = lumina_crypto::handshake::b64_decode(signature).unwrap();
                raw[10] ^= 1;
                proof.signature = Some(lumina_crypto::handshake::b64_encode(&raw));
                message.payload = serde_json::to_vec(&proof).unwrap();
            }
        }),
    ];
    for tamper in tampers {
        let (viewer, mut host) = pair();
        host.tamper = Some(tamper);
        let outcome = run(
            viewer,
            host,
            &pin,
            [7; 32],
            Some(HostProof {
                identity: &host_identity,
                channel_binding: [7; 32],
            }),
        )
        .await;
        assert!(matches!(outcome.viewer, Err(LuminaError::Auth(_))));
        assert!(!outcome.viewer_crypto);
    }
}

#[tokio::test]
async fn a_pinned_viewer_never_falls_back_to_the_unbound_handshake() {
    let (certificate, _) = identity();
    let pin = HostPin::new(certificate.cert().to_vec()).unwrap();

    // A host without an identity (or an older one) refuses the bound hello;
    // the viewer reports it clearly instead of retrying unbound.
    let (viewer, host) = pair();
    let outcome = run(viewer, host, &pin, [7; 32], None).await;
    assert!(matches!(
        outcome.host,
        Err(LuminaError::NegotiationFailed(_))
    ));
    match outcome.viewer {
        Err(LuminaError::Transport(message)) => {
            assert!(message.contains("update"), "{message}")
        }
        other => panic!("expected a clear update error, got {:?}", other.err()),
    }

    // A relay rewriting the host's hello to strip `bound` is refused too.
    let (viewer, mut host) = pair();
    host.tamper = Some(Box::new(|message: &mut ControlMessage| {
        if let Ok(mut hello) = serde_json::from_slice::<ServerHello>(&message.payload) {
            hello.bound = false;
            message.payload = serde_json::to_vec(&hello).unwrap();
        }
    }));
    let (_, host_identity) = identity();
    let outcome = run(
        viewer,
        host,
        &pin,
        [7; 32],
        Some(HostProof {
            identity: &host_identity,
            channel_binding: [7; 32],
        }),
    )
    .await;
    assert!(matches!(
        outcome.viewer,
        Err(LuminaError::NegotiationFailed(_))
    ));
    assert!(!outcome.viewer_crypto);
}

#[tokio::test]
async fn a_bound_host_still_answers_unbound_viewers() {
    let (_, host_identity) = identity();
    let (mut viewer, mut host) = pair();
    let credentials = credentials();
    let (viewer_result, host_result) = tokio::join!(
        client_handshake_io(&mut viewer, CREDENTIAL),
        server_handshake_io_bound(
            &mut host,
            &credentials,
            Some(HostProof {
                identity: &host_identity,
                channel_binding: [7; 32],
            }),
        ),
    );
    viewer_result.expect("browser and unpinned viewers keep working");
    assert!(!host_result.unwrap().bound);
}

#[tokio::test]
async fn the_host_finds_the_matching_credential_in_any_slot() {
    let stored: Vec<(String, Vec<u8>)> = (0..256)
        .map(|n| {
            (
                format!("viewer-{n}"),
                format!("credential-{n}").into_bytes(),
            )
        })
        .collect();
    for slot in [0, 128, 255] {
        let (mut viewer, mut host) = pair();
        let credential = stored[slot].1.clone();
        let (viewer_result, host_result) = tokio::join!(
            async {
                let result = client_handshake_io(&mut viewer, &credential).await;
                viewer.tx = mpsc::unbounded_channel().0;
                result
            },
            async {
                let result = server_handshake_io_with_credentials(&mut host, &stored).await;
                host.tx = mpsc::unbounded_channel().0;
                result
            },
        );
        let viewer_secret = viewer_result.unwrap();
        let host_session = host_result.unwrap();
        assert_eq!(host_session.credential_id, format!("viewer-{slot}"));
        assert_eq!(
            viewer_secret.key(LABEL_CTRL_C2S),
            host_session.secret.key(LABEL_CTRL_C2S)
        );
    }

    // A credential the host does not hold still fails after trying them all.
    let (mut viewer, mut host) = pair();
    let (_, host_result) = tokio::join!(
        async {
            let result = client_handshake_io(&mut viewer, b"unknown").await;
            viewer.tx = mpsc::unbounded_channel().0;
            result
        },
        async {
            let result = server_handshake_io_with_credentials(&mut host, &stored).await;
            host.tx = mpsc::unbounded_channel().0;
            result
        },
    );
    assert!(matches!(host_result, Err(LuminaError::Auth(_))));
    assert!(!host.crypto_enabled);
}

#[tokio::test]
async fn both_peers_reject_incompatible_hellos_before_requiring_hybrid_fields() {
    // Earlier hellos had identical client and server shapes. The same fields
    // with the current version are malformed and must still fail authentication.
    for version in [2, 3, HANDSHAKE_VERSION] {
        let hello = serde_json::json!({
            "version": version,
            "pubkey": KeyPair::generate().unwrap().public_key_base64(),
            "random": lumina_crypto::handshake::b64_encode(&[7; 32]),
        });
        let (mut viewer, mut host) = pair();
        send_handshake(&mut viewer, &hello).await.unwrap();
        let host_result = server_handshake_io(&mut host, CREDENTIAL).await;
        assert!(viewer.rx.try_recv().is_err(), "host sent a reply");

        send_handshake(&mut host, &hello).await.unwrap();
        let viewer_result = client_handshake_io(&mut viewer, CREDENTIAL).await;
        assert!(host.rx.try_recv().is_ok(), "viewer sent its initial hello");
        assert!(
            host.rx.try_recv().is_err(),
            "viewer sent a proof or retried"
        );
        assert!(!viewer.crypto_enabled && !host.crypto_enabled);
        for result in [host_result, viewer_result] {
            if version == HANDSHAKE_VERSION {
                assert!(matches!(result, Err(LuminaError::Auth(_))));
            } else {
                assert!(matches!(result, Err(LuminaError::NegotiationFailed(_))));
            }
        }
    }
}

#[tokio::test]
async fn pinned_handshake_uses_post_quantum_hybrid_and_rejects_tamper() {
    let (certificate, host_identity) = identity();
    let pin = HostPin::new(certificate.cert().to_vec()).unwrap();

    // Happy path: pinned handshake runs version 1 post-quantum hybrid (X25519 + ML-KEM-768).
    let (viewer, host) = pair();
    let outcome = run(
        viewer,
        host,
        &pin,
        [9; 32],
        Some(HostProof {
            identity: &host_identity,
            channel_binding: [9; 32],
        }),
    )
    .await;
    let host_session = outcome.host.expect("host accepts PQ hybrid handshake");
    let viewer_secret = outcome
        .viewer
        .expect("viewer completes PQ hybrid handshake");
    assert!(host_session.bound);
    assert!(outcome.viewer_crypto && outcome.host_crypto);
    assert_eq!(
        viewer_secret.key(LABEL_CTRL_C2S),
        host_session.secret.key(LABEL_CTRL_C2S)
    );

    // Relay rewriting ServerHello version to an unsupported version is rejected.
    let (viewer, mut host) = pair();
    host.tamper = Some(Box::new(|message: &mut ControlMessage| {
        if let Ok(mut hello) = serde_json::from_slice::<ServerHello>(&message.payload) {
            hello.version = 2;
            message.payload = serde_json::to_vec(&hello).unwrap();
        }
    }));
    let outcome = run(
        viewer,
        host,
        &pin,
        [9; 32],
        Some(HostProof {
            identity: &host_identity,
            channel_binding: [9; 32],
        }),
    )
    .await;
    assert!(matches!(
        outcome.viewer,
        Err(LuminaError::NegotiationFailed(_))
    ));
    assert!(!outcome.viewer_crypto);

    // Relay tampering with ML-KEM ciphertext breaks key agreement and fails auth.
    let (viewer, mut host) = pair();
    host.tamper = Some(Box::new(|message: &mut ControlMessage| {
        if let Ok(mut hello) = serde_json::from_slice::<ServerHello>(&message.payload) {
            let mut raw = lumina_crypto::handshake::b64_decode(&hello.kem_ciphertext).unwrap();
            raw[0] ^= 0xFF;
            hello.kem_ciphertext = lumina_crypto::handshake::b64_encode(&raw);
            message.payload = serde_json::to_vec(&hello).unwrap();
        }
    }));
    let outcome = run(
        viewer,
        host,
        &pin,
        [9; 32],
        Some(HostProof {
            identity: &host_identity,
            channel_binding: [9; 32],
        }),
    )
    .await;
    assert!(matches!(outcome.host, Err(LuminaError::Auth(_))));
    assert!(outcome.viewer.is_err());
    assert!(!outcome.viewer_crypto && !outcome.host_crypto);
}
