use std::io::Write;
use std::net::TcpStream;
use std::sync::{Arc, LazyLock};

use anyhow::Context as _;
use ring::digest::{digest, SHA256};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::WebPkiSupportedAlgorithms;
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{
    ClientConfig, ClientConnection, DigitallySignedStruct, Error, SignatureScheme, StreamOwned,
};
use x509_cert::der::Decode as _;

pub type TlsStream = StreamOwned<ClientConnection, TcpStream>;

/// Upgrade a plain RDP TCP stream to TLS, accepting the server certificate on a
/// trust-on-first-use basis (no pinned fingerprint is enforced).
///
/// Prefer [`upgrade_with_fingerprint`] when a previously recorded fingerprint is
/// available, so a man-in-the-middle presenting a different certificate is rejected.
pub fn upgrade(stream: TcpStream, server_name: String) -> anyhow::Result<(TlsStream, Vec<u8>)> {
    let (tls_stream, server_public_key, _fingerprint) =
        upgrade_with_fingerprint(stream, server_name, None)?;
    Ok((tls_stream, server_public_key))
}

/// Upgrade a plain RDP TCP stream to TLS using trust-on-first-use certificate
/// fingerprint pinning.
///
/// * `pinned = None`  — first connection: the server certificate is accepted and
///   its SHA-256 fingerprint is returned so the caller can persist it.
/// * `pinned = Some`  — subsequent connection: the end-entity certificate's
///   SHA-256 fingerprint MUST match `pinned` exactly; otherwise the handshake
///   fails with a distinct fingerprint-mismatch error so the UI can prompt.
///
/// TLS handshake signatures are verified against the process crypto provider, so
/// a forged `CertificateVerify` is rejected instead of accepted unconditionally.
pub fn upgrade_with_fingerprint(
    stream: TcpStream,
    server_name: String,
    pinned: Option<&str>,
) -> anyhow::Result<(TlsStream, Vec<u8>, String)> {
    let verifier = Arc::new(TofuCertVerifier::new(pinned.map(str::to_string)));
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
    tls_stream.flush()?;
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
        .tbs_certificate
        .subject_public_key_info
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
pub fn tofu_verify(cert_der: &[u8], pinned: Option<&str>) -> Result<String, TofuMismatch> {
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
    ) -> Result<ServerCertVerified, Error> {
        match tofu_verify(end_entity.as_ref(), self.pinned.as_deref()) {
            Ok(_) => Ok(ServerCertVerified::assertion()),
            Err(mismatch) => Err(Error::General(format!(
                "RDP host certificate fingerprint mismatch (expected {}, got {})",
                mismatch.expected, mismatch.actual
            ))),
        }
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
    fn tofu_first_use_accepts_and_records_fingerprint() {
        let cert = b"fake-rdp-server-cert-der";
        let fingerprint = tofu_verify(cert, None).expect("first use accepts the cert");
        assert_eq!(fingerprint, cert_fingerprint_hex(cert));
    }

    #[test]
    fn tofu_matching_fingerprint_accepts() {
        let cert = b"fake-rdp-server-cert-der";
        let fingerprint = cert_fingerprint_hex(cert);
        let accepted = tofu_verify(cert, Some(&fingerprint));
        assert_eq!(accepted.unwrap(), fingerprint);
    }

    #[test]
    fn tofu_mismatching_fingerprint_rejects() {
        let cert = b"fake-rdp-server-cert-der";
        let mismatch = tofu_verify(cert, Some("deadbeef")).unwrap_err();
        assert_eq!(mismatch.expected, "deadbeef");
        assert_ne!(mismatch.actual, "deadbeef");
        assert_eq!(mismatch.actual, cert_fingerprint_hex(cert));
    }

    #[test]
    fn cert_fingerprint_is_stable_and_lowercase_hex() {
        let a = cert_fingerprint_hex(b"abc");
        let b = cert_fingerprint_hex(b"abc");
        assert_eq!(a, b);
        assert_eq!(a.len(), 64);
        assert!(a
            .chars()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase()));
    }
}
