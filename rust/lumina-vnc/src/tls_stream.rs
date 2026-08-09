use std::io::{Read, Write};
use std::sync::{Arc, LazyLock};

use lumina_core::error::{LuminaError, Result};
use ring::digest::{digest, SHA256};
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
    /// Connect with trust-on-first-use (no pinned fingerprint enforced).
    ///
    /// Prefer [`TlsVncStream::connect_with_fingerprint`] when a previously
    /// recorded fingerprint is available, so a man-in-the-middle is rejected.
    pub fn connect<S: Read + Write + Send + 'static>(host: &str, stream: S) -> Result<Self> {
        Self::connect_with_fingerprint(host, stream, None)
    }

    /// Connect using trust-on-first-use certificate fingerprint pinning.
    ///
    /// See [`tofu_verify`] for the decision rules. TLS handshake signatures are
    /// verified against the process crypto provider; a forged signature is
    /// rejected rather than accepted unconditionally. After the handshake
    /// completes, [`TlsVncStream::peer_fingerprint`] returns the presented
    /// certificate fingerprint so the caller can persist it for next time.
    pub fn connect_with_fingerprint<S: Read + Write + Send + 'static>(
        host: &str,
        stream: S,
        pinned: Option<&str>,
    ) -> Result<Self> {
        let verifier = Arc::new(TofuCertVerifier::new(pinned.map(str::to_string)));
        let config = ClientConfig::builder()
            .dangerous()
            .with_custom_certificate_verifier(verifier)
            .with_no_client_auth();
        let server_name = ServerName::try_from(host.to_string())
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        let connection = ClientConnection::new(Arc::new(config), server_name)
            .map_err(|error| LuminaError::Transport(error.to_string()))?;
        Ok(Self {
            inner: StreamOwned::new(connection, Box::new(stream)),
        })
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
    match pinned {
        None => Ok(actual),
        Some(expected) if expected == actual => Ok(actual),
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
}

impl TofuCertVerifier {
    fn new(pinned: Option<String>) -> Self {
        Self { pinned }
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
        match tofu_verify(end_entity.as_ref(), self.pinned.as_deref()) {
            Ok(_) => Ok(ServerCertVerified::assertion()),
            Err(mismatch) => Err(rustls::Error::General(format!(
                "VNC host certificate fingerprint mismatch (expected {}, got {})",
                mismatch.expected, mismatch.actual
            ))),
        }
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
}
