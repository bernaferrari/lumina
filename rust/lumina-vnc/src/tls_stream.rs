use std::io::{Read, Write};
use std::sync::{Arc, LazyLock, Mutex};

use lumina_core::error::{LuminaError, Result};
use ring::digest::{SHA256, digest};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::WebPkiSupportedAlgorithms;
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, ClientConnection, DigitallySignedStruct, StreamOwned};

pub struct TlsVncStream {
    inner: StreamOwned<ClientConnection, Box<dyn ReadWriteStream>>,
}

trait ReadWriteStream: Read + Write + Send {}
impl<T: Read + Write + Send> ReadWriteStream for T {}

impl TlsVncStream {
    /// Complete TLS and check the explicitly trusted key before RFB sign-in.
    pub fn connect_with_fingerprint<S: Read + Write + Send + 'static>(
        host: &str,
        mut stream: S,
        pinned: Option<&str>,
    ) -> Result<Self> {
        let pinned = pinned
            .map(str::trim)
            .filter(|pin| !pin.is_empty())
            .map(str::to_string);
        let rejection = Arc::new(Mutex::new(None));
        let verifier = Arc::new(TofuCertVerifier::new(
            pinned.clone(),
            Arc::clone(&rejection),
        ));
        let mut config = ClientConfig::builder()
            .dangerous()
            .with_custom_certificate_verifier(verifier)
            .with_no_client_auth();
        config.resumption = rustls::client::Resumption::disabled();
        let server_name = ServerName::try_from(host.to_string())
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        let mut connection = ClientConnection::new(Arc::new(config), server_name)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        while connection.is_handshaking() {
            if let Err(error) = connection.complete_io(&mut stream) {
                if let Some(message) = rejection
                    .lock()
                    .unwrap_or_else(|error| error.into_inner())
                    .take()
                {
                    return Err(LuminaError::Config(message));
                }
                return Err(LuminaError::Transport(error.to_string()));
            }
        }
        let cert = connection
            .peer_certificates()
            .and_then(|certs| certs.first())
            .ok_or_else(|| {
                LuminaError::Config("The VNC server did not provide a TLS certificate".into())
            })?;
        let actual = cert_fingerprint_hex(cert.as_ref());
        match pinned {
            Some(expected) if expected.eq_ignore_ascii_case(&actual) => {}
            Some(_) => {
                return Err(LuminaError::Config(format!(
                    "The VNC TLS certificate changed. Verify the new SHA-256 fingerprint before editing this computer: {actual}"
                )));
            }
            None => {
                return Err(LuminaError::Config(format!(
                    "Verify this VNC TLS certificate SHA-256 fingerprint and save it in the computer settings: {actual}"
                )));
            }
        }
        Ok(Self {
            inner: StreamOwned::new(connection, Box::new(stream)),
        })
    }

    /// SHA-256 fingerprint of the peer's end-entity certificate, available
    /// once the handshake has completed. Returns `None` before that.
    pub fn peer_fingerprint(&self) -> Option<String> {
        let cert = self.inner.conn.peer_certificates()?.first()?;
        Some(cert_fingerprint_hex(cert.as_ref()))
    }
}

impl Read for TlsVncStream {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        self.inner.read(buf)
    }
}

impl Write for TlsVncStream {
    fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
        self.inner.write(buf)
    }

    fn flush(&mut self) -> std::io::Result<()> {
        self.inner.flush()
    }
}

/// Lowercase hex SHA-256 fingerprint of a DER-encoded certificate.
pub fn cert_fingerprint_hex(cert_der: &[u8]) -> String {
    digest(&SHA256, cert_der)
        .as_ref()
        .iter()
        .map(|byte| format!("{byte:02x}"))
        .collect()
}

/// A trust-on-first-use fingerprint mismatch surfaced to the caller/UI.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TofuMismatch {
    /// Fingerprint the caller expected (previously recorded) for this host.
    pub expected: String,
    /// Fingerprint the server actually presented.
    pub actual: String,
}

/// Pure trust-on-first-use verification decision.
///
/// * `pinned = None`  — first connection: accept, returning the computed
///   fingerprint so the caller can record it.
/// * `pinned = Some`  — require the computed fingerprint to equal `pinned`
///   exactly; otherwise return a [`TofuMismatch`].
pub fn tofu_verify(
    cert_der: &[u8],
    pinned: Option<&str>,
) -> std::result::Result<String, TofuMismatch> {
    let actual = cert_fingerprint_hex(cert_der);
    match pinned.map(str::trim) {
        None => Ok(actual),
        Some(expected) if expected.eq_ignore_ascii_case(&actual) => Ok(actual),
        Some(expected) => Err(TofuMismatch {
            expected: expected.to_string(),
            actual,
        }),
    }
}

/// rustls certificate verifier implementing TOFU fingerprint pinning plus real
/// handshake-signature verification (never an unconditional `Ok`).
#[derive(Debug, Clone)]
struct TofuCertVerifier {
    pinned: Option<String>,
    rejection: Arc<Mutex<Option<String>>>,
}

impl TofuCertVerifier {
    fn new(pinned: Option<String>, rejection: Arc<Mutex<Option<String>>>) -> Self {
        Self { pinned, rejection }
    }
}

/// Signature-verification algorithms from the `ring` crypto provider (enabled on
/// rustls via the `ring` feature). Built once and reused for every handshake.
static SIGNATURE_ALGS: LazyLock<WebPkiSupportedAlgorithms> =
    LazyLock::new(|| rustls::crypto::ring::default_provider().signature_verification_algorithms);

impl ServerCertVerifier for TofuCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> std::result::Result<ServerCertVerified, rustls::Error> {
        let actual = cert_fingerprint_hex(end_entity.as_ref());
        let message = if let Some(expected) = &self.pinned {
            if tofu_verify(end_entity.as_ref(), Some(expected)).is_ok() {
                return Ok(ServerCertVerified::assertion());
            }
            format!(
                "The VNC TLS certificate changed. Verify the new SHA-256 fingerprint before editing this computer: {actual}"
            )
        } else {
            format!(
                "Verify this VNC TLS certificate SHA-256 fingerprint and save it in the computer settings: {actual}"
            )
        };
        *self
            .rejection
            .lock()
            .unwrap_or_else(|error| error.into_inner()) = Some(message.clone());
        Err(rustls::Error::General(message))
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls12_signature(message, cert, dss, &SIGNATURE_ALGS)
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> std::result::Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(message, cert, dss, &SIGNATURE_ALGS)
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        vec![
            rustls::SignatureScheme::RSA_PKCS1_SHA256,
            rustls::SignatureScheme::RSA_PKCS1_SHA384,
            rustls::SignatureScheme::RSA_PKCS1_SHA512,
            rustls::SignatureScheme::ECDSA_NISTP256_SHA256,
            rustls::SignatureScheme::ECDSA_NISTP384_SHA384,
            rustls::SignatureScheme::ED25519,
            rustls::SignatureScheme::RSA_PSS_SHA256,
            rustls::SignatureScheme::RSA_PSS_SHA384,
            rustls::SignatureScheme::RSA_PSS_SHA512,
        ]
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tofu_first_use_accepts_and_records_fingerprint() {
        let cert = b"fake-vnc-server-cert-der";
        let fingerprint = tofu_verify(cert, None).expect("first use accepts the cert");
        assert_eq!(fingerprint, cert_fingerprint_hex(cert));
    }

    #[test]
    fn tofu_matching_fingerprint_accepts() {
        let cert = b"fake-vnc-server-cert-der";
        let fingerprint = cert_fingerprint_hex(cert);
        let accepted = tofu_verify(cert, Some(&fingerprint));
        assert_eq!(accepted.unwrap(), fingerprint);
    }

    #[test]
    fn tofu_mismatching_fingerprint_rejects() {
        let cert = b"fake-vnc-server-cert-der";
        let mismatch = tofu_verify(cert, Some("deadbeef")).unwrap_err();
        assert_eq!(mismatch.expected, "deadbeef");
        assert_ne!(mismatch.actual, "deadbeef");
        assert_eq!(mismatch.actual, cert_fingerprint_hex(cert));
    }

    #[test]
    fn tofu_verify_accepts_uppercase_and_whitespace_pin() {
        let cert = b"fake-vnc-server-cert-der";
        let fingerprint = cert_fingerprint_hex(cert).to_uppercase();
        let pinned = format!("  {fingerprint}\t");
        assert!(tofu_verify(cert, Some(&pinned)).is_ok());
    }

    #[test]
    fn verifier_rejects_unpinned_and_mismatched_certificates_with_guidance() {
        let cert = CertificateDer::from(b"fake-vnc-server-cert-der".as_slice());
        let actual = cert_fingerprint_hex(cert.as_ref());
        let name = ServerName::try_from("vnc.example.test").unwrap();
        let verify = |pinned: Option<String>| {
            let rejection = Arc::new(Mutex::new(None));
            let verifier = TofuCertVerifier::new(pinned, Arc::clone(&rejection));
            let result = verifier.verify_server_cert(&cert, &[], &name, &[], UnixTime::now());
            let recorded = rejection
                .lock()
                .unwrap_or_else(|error| error.into_inner())
                .take();
            (result, recorded)
        };

        let (result, recorded) = verify(None);
        assert!(result.is_err());
        assert_eq!(
            recorded,
            Some(format!(
                "Verify this VNC TLS certificate SHA-256 fingerprint and save it in the computer settings: {actual}"
            ))
        );

        let (result, recorded) = verify(Some("00".repeat(32)));
        assert!(result.is_err());
        assert_eq!(
            recorded,
            Some(format!(
                "The VNC TLS certificate changed. Verify the new SHA-256 fingerprint before editing this computer: {actual}"
            ))
        );
    }
}
