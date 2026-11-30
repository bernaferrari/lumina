use std::io::Write;
use std::net::TcpStream;
use std::sync::{Arc, LazyLock, Mutex};

use anyhow::Context as _;
use ring::digest::{SHA256, digest};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::WebPkiSupportedAlgorithms;
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{
    ClientConfig, ClientConnection, DigitallySignedStruct, Error, SignatureScheme, StreamOwned,
};
use x509_cert::der::Decode as _;

pub type TlsStream = StreamOwned<ClientConnection, TcpStream>;

#[derive(Debug, thiserror::Error)]
#[error("{0}")]
pub(crate) struct CertificateTrustError(String);

/// Verify a configured pin or the platform trust chain and hostname before CredSSP.
pub fn upgrade_with_fingerprint(
    stream: TcpStream,
    server_name: String,
    pinned: Option<&str>,
) -> anyhow::Result<(TlsStream, Vec<u8>, String)> {
    let rejection = Arc::new(Mutex::new(None));
    let verifier = Arc::new(RdpCertVerifier {
        pinned: pinned.map(str::to_string),
        platform: pinned.is_none().then(default_verifier).flatten(),
        rejection: rejection.clone(),
    });
    let mut config = ClientConfig::builder()
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_no_client_auth();
    config.resumption = rustls::client::Resumption::disabled();
    let config = Arc::new(config);
    let name =
        ServerName::try_from(server_name).map_err(|error| anyhow::anyhow!(error.to_string()))?;
    let client = ClientConnection::new(config, name)?;
    let mut tls_stream = StreamOwned::new(client, stream);
    if let Err(error) = tls_stream.flush() {
        if let Some(message) = rejection
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .take()
        {
            return Err(CertificateTrustError(message).into());
        }
        return Err(error.into());
    }
    let cert = tls_stream
        .conn
        .peer_certificates()
        .and_then(|certificates| certificates.first())
        .context("peer certificate is missing")?;
    let server_public_key = extract_tls_server_public_key(cert.as_ref())?;
    let fingerprint = cert_fingerprint_hex(cert.as_ref());
    Ok((tls_stream, server_public_key, fingerprint))
}

fn extract_tls_server_public_key(cert: &[u8]) -> anyhow::Result<Vec<u8>> {
    let cert = x509_cert::Certificate::from_der(cert)?;
    let server_public_key = cert
        .tbs_certificate()
        .subject_public_key_info()
        .subject_public_key
        .as_bytes()
        .context("subject public key BIT STRING is not aligned")?
        .to_owned();
    Ok(server_public_key)
}

/// Lowercase hex SHA-256 fingerprint of a DER-encoded certificate.
pub fn cert_fingerprint_hex(cert_der: &[u8]) -> String {
    digest(&SHA256, cert_der)
        .as_ref()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

#[derive(Debug)]
struct RdpCertVerifier {
    pinned: Option<String>,
    platform: Option<Arc<dyn ServerCertVerifier>>,
    rejection: Arc<Mutex<Option<String>>>,
}

#[cfg(not(target_os = "android"))]
fn default_verifier() -> Option<Arc<dyn ServerCertVerifier>> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    rustls_platform_verifier::Verifier::new(provider)
        .ok()
        .map(|verifier| Arc::new(verifier) as Arc<dyn ServerCertVerifier>)
}

#[cfg(target_os = "android")]
fn default_verifier() -> Option<Arc<dyn ServerCertVerifier>> {
    use rustls::client::WebPkiServerVerifier;
    // The Rust bridge has no Java trust-manager context. Validate against the
    // public roots here, while separately supporting explicit private pins.
    let mut roots = rustls::RootCertStore::empty();
    roots.add_parsable_certificates(webpki_root_certs::TLS_SERVER_ROOT_CERTS.iter().cloned());
    WebPkiServerVerifier::builder_with_provider(
        Arc::new(roots),
        Arc::new(rustls::crypto::ring::default_provider()),
    )
    .build()
    .ok()
    .map(|verifier| verifier as Arc<dyn ServerCertVerifier>)
}

/// Signature-verification algorithms from the `ring` crypto provider (enabled on
/// rustls via the `ring` feature). Built once and reused for every handshake.
static SIGNATURE_ALGS: LazyLock<WebPkiSupportedAlgorithms> =
    LazyLock::new(|| rustls::crypto::ring::default_provider().signature_verification_algorithms);

impl ServerCertVerifier for RdpCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        intermediates: &[CertificateDer<'_>],
        server_name: &ServerName<'_>,
        ocsp_response: &[u8],
        now: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
        let actual = cert_fingerprint_hex(end_entity.as_ref());
        let message = if let Some(expected) = &self.pinned {
            if expected.eq_ignore_ascii_case(&actual) {
                return Ok(ServerCertVerified::assertion());
            }
            format!(
                "RDP server certificate changed. Verify SHA-256 fingerprint {actual} with the administrator before updating this computer."
            )
        } else {
            if let Some(platform) = &self.platform
                && let Ok(verified) = platform.verify_server_cert(
                    end_entity,
                    intermediates,
                    server_name,
                    ocsp_response,
                    now,
                )
            {
                return Ok(verified);
            }
            format!(
                "RDP server identity could not be verified. Verify and save SHA-256 fingerprint {actual} in the computer settings."
            )
        };
        *self
            .rejection
            .lock()
            .unwrap_or_else(|error| error.into_inner()) = Some(message.clone());
        Err(Error::General(message))
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        rustls::crypto::verify_tls12_signature(message, cert, dss, &SIGNATURE_ALGS)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        rustls::crypto::verify_tls13_signature(message, cert, dss, &SIGNATURE_ALGS)
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        vec![
            SignatureScheme::RSA_PKCS1_SHA256,
            SignatureScheme::RSA_PKCS1_SHA384,
            SignatureScheme::RSA_PKCS1_SHA512,
            SignatureScheme::ECDSA_NISTP256_SHA256,
            SignatureScheme::ECDSA_NISTP384_SHA384,
            SignatureScheme::ED25519,
            SignatureScheme::RSA_PSS_SHA256,
            SignatureScheme::RSA_PSS_SHA384,
            SignatureScheme::RSA_PSS_SHA512,
        ]
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rdp_rejects_untrusted_certificate_before_credentials() {
        let certificate = CertificateDer::from(b"fixture certificate".as_slice());
        let observed = cert_fingerprint_hex(certificate.as_ref());
        let name = ServerName::try_from("rdp.example.test").unwrap();
        let verify = |pinned: Option<String>| {
            let rejection = Arc::new(Mutex::new(None));
            let verifier = RdpCertVerifier {
                pinned,
                platform: None,
                rejection: rejection.clone(),
            };
            let result =
                verifier.verify_server_cert(&certificate, &[], &name, &[], UnixTime::now());
            let reason = rejection
                .lock()
                .unwrap_or_else(|error| error.into_inner())
                .take();
            (result.is_ok(), reason)
        };
        let (accepted, reason) = verify(None);
        assert!(!accepted);
        assert!(reason.unwrap().contains(&observed));
        assert!(!verify(Some("00".repeat(32))).0);
        assert!(verify(Some(observed.to_uppercase())).0);
    }

    #[derive(Debug)]
    struct StubPlatformVerifier {
        accept: bool,
    }

    impl ServerCertVerifier for StubPlatformVerifier {
        fn verify_server_cert(
            &self,
            _end_entity: &CertificateDer<'_>,
            _intermediates: &[CertificateDer<'_>],
            _server_name: &ServerName<'_>,
            _ocsp_response: &[u8],
            _now: UnixTime,
        ) -> Result<ServerCertVerified, Error> {
            if self.accept {
                Ok(ServerCertVerified::assertion())
            } else {
                Err(Error::General("platform rejected".into()))
            }
        }

        fn verify_tls12_signature(
            &self,
            _message: &[u8],
            _cert: &CertificateDer<'_>,
            _dss: &DigitallySignedStruct,
        ) -> Result<HandshakeSignatureValid, Error> {
            Ok(HandshakeSignatureValid::assertion())
        }

        fn verify_tls13_signature(
            &self,
            _message: &[u8],
            _cert: &CertificateDer<'_>,
            _dss: &DigitallySignedStruct,
        ) -> Result<HandshakeSignatureValid, Error> {
            Ok(HandshakeSignatureValid::assertion())
        }

        fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
            vec![SignatureScheme::ED25519]
        }
    }

    #[test]
    fn cert_fingerprint_hex_matches_known_sha256_vectors() {
        // SHA-256("") = e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855
        let empty = cert_fingerprint_hex(b"");
        assert_eq!(
            empty,
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        assert_eq!(empty.len(), 64);
        assert!(empty.chars().all(|c| matches!(c, '0'..='9' | 'a'..='f')));
    }

    #[test]
    fn mismatched_pin_rejects_even_when_platform_verifier_would_accept() {
        let certificate = CertificateDer::from(b"rotated server cert".as_slice());
        let observed = cert_fingerprint_hex(certificate.as_ref());
        let name = ServerName::try_from("rdp.example.test").unwrap();
        let rejection = Arc::new(Mutex::new(None));
        let verifier = RdpCertVerifier {
            pinned: Some("ff".repeat(32)),
            platform: Some(Arc::new(StubPlatformVerifier { accept: true })),
            rejection: rejection.clone(),
        };
        let err = verifier
            .verify_server_cert(&certificate, &[], &name, &[], UnixTime::now())
            .unwrap_err();
        assert!(err.to_string().contains("changed"));
        let recorded = rejection
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .take()
            .expect("rejection message");
        assert!(recorded.contains(&observed));
        assert!(recorded.contains("changed"));
    }

    #[test]
    fn unpinned_verifier_delegates_to_platform_and_records_rejection_on_failure() {
        let certificate = CertificateDer::from(b"ca-signed cert".as_slice());
        let observed = cert_fingerprint_hex(certificate.as_ref());
        let name = ServerName::try_from("rdp.example.test").unwrap();

        // Platform accepts -> handshake allowed, no rejection recorded.
        let ok_rejection = Arc::new(Mutex::new(None));
        let ok_verifier = RdpCertVerifier {
            pinned: None,
            platform: Some(Arc::new(StubPlatformVerifier { accept: true })),
            rejection: ok_rejection.clone(),
        };
        assert!(
            ok_verifier
                .verify_server_cert(&certificate, &[], &name, &[], UnixTime::now())
                .is_ok()
        );
        assert!(
            ok_rejection
                .lock()
                .unwrap_or_else(|error| error.into_inner())
                .is_none()
        );

        // Platform rejects -> fails with guidance containing observed SHA-256.
        let fail_rejection = Arc::new(Mutex::new(None));
        let fail_verifier = RdpCertVerifier {
            pinned: None,
            platform: Some(Arc::new(StubPlatformVerifier { accept: false })),
            rejection: fail_rejection.clone(),
        };
        assert!(
            fail_verifier
                .verify_server_cert(&certificate, &[], &name, &[], UnixTime::now())
                .is_err()
        );
        let msg = fail_rejection
            .lock()
            .unwrap_or_else(|error| error.into_inner())
            .take()
            .unwrap();
        assert!(msg.contains("could not be verified"));
        assert!(msg.contains(&observed));
    }

    #[test]
    fn extract_public_key_rejects_malformed_der_and_verifier_lists_modern_schemes() {
        assert!(extract_tls_server_public_key(b"").is_err());
        assert!(extract_tls_server_public_key(b"not a valid x509 cert").is_err());

        let verifier = RdpCertVerifier {
            pinned: None,
            platform: None,
            rejection: Arc::new(Mutex::new(None)),
        };
        let schemes = verifier.supported_verify_schemes();
        assert!(schemes.contains(&SignatureScheme::ECDSA_NISTP256_SHA256));
        assert!(schemes.contains(&SignatureScheme::ED25519));
        assert!(schemes.contains(&SignatureScheme::RSA_PSS_SHA256));
    }
}
