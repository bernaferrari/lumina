use std::fs;
use std::path::Path;
use std::sync::{Arc, LazyLock};
use std::time::Duration;

use lumina_core::error::{LuminaError, Result};
use quinn::congestion::BbrConfig;
use quinn::rustls::pki_types::{CertificateDer, PrivateKeyDer};
use rcgen::{CertificateParams, DnType, KeyPair, SanType};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::WebPkiSupportedAlgorithms;
use rustls::pki_types::{ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, SignatureScheme};

#[derive(Clone)]
pub struct SelfSigned {
    cert_bytes: Vec<u8>,
    key_bytes: Vec<u8>,
}

impl SelfSigned {
    pub fn from_der(cert_bytes: Vec<u8>, key_bytes: Vec<u8>) -> Result<Self> {
        if cert_bytes.is_empty() || key_bytes.is_empty() {
            return Err(LuminaError::Transport("empty host identity".into()));
        }
        Ok(Self {
            cert_bytes,
            key_bytes,
        })
    }
    pub fn cert(&self) -> CertificateDer<'static> {
        CertificateDer::from(self.cert_bytes.clone())
    }

    pub fn key(&self) -> PrivateKeyDer<'static> {
        PrivateKeyDer::Pkcs8(self.key_bytes.clone().into())
    }
}

pub fn load_identity(cert_path: &Path, key_path: &Path) -> Result<SelfSigned> {
    let cert = fs::read(cert_path).map_err(|e| LuminaError::Transport(e.to_string()))?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        if fs::metadata(key_path)
            .map_err(|e| LuminaError::Transport(e.to_string()))?
            .permissions()
            .mode()
            & 0o077
            != 0
        {
            return Err(LuminaError::Transport(
                "host private key must have owner-only permissions".into(),
            ));
        }
    }
    let key = fs::read(key_path).map_err(|e| LuminaError::Transport(e.to_string()))?;
    let identity = SelfSigned::from_der(cert, key)?;
    server_config(&identity)?;
    Ok(identity)
}

pub fn write_identity(cert_path: &Path, key_path: &Path, identity: &SelfSigned) -> Result<()> {
    if let Some(parent) = cert_path.parent() {
        fs::create_dir_all(parent).map_err(|e| LuminaError::Transport(e.to_string()))?;
    }
    if let Some(parent) = key_path.parent() {
        fs::create_dir_all(parent).map_err(|e| LuminaError::Transport(e.to_string()))?;
    }
    use std::io::Write as _;
    let mut cert = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(cert_path)
        .map_err(|e| LuminaError::Transport(e.to_string()))?;
    cert.write_all(&identity.cert_bytes)
        .map_err(|e| LuminaError::Transport(e.to_string()))?;
    #[cfg(unix)]
    {
        use std::fs::OpenOptions;
        use std::io::Write;
        use std::os::unix::fs::OpenOptionsExt;
        let mut options = OpenOptions::new();
        options.write(true).create_new(true).mode(0o600);
        let mut file = options
            .open(key_path)
            .map_err(|e| LuminaError::Transport(e.to_string()))?;
        file.write_all(&identity.key_bytes)
            .map_err(|e| LuminaError::Transport(e.to_string()))?;
    }
    #[cfg(not(unix))]
    fs::write(key_path, &identity.key_bytes).map_err(|e| LuminaError::Transport(e.to_string()))?;
    Ok(())
}

pub fn generate_self_signed() -> Result<SelfSigned> {
    let mut params = CertificateParams::new(vec!["lumina.local".to_string()])
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    params.distinguished_name.push(DnType::CommonName, "Lumina");
    params.subject_alt_names.push(SanType::DnsName(
        "lumina.local".try_into().expect("dns name"),
    ));
    let key_pair =
        KeyPair::generate().map_err(|error| LuminaError::Transport(error.to_string()))?;
    let cert = params
        .self_signed(&key_pair)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    Ok(SelfSigned {
        cert_bytes: cert.der().to_vec(),
        key_bytes: key_pair.serialized_der().to_vec(),
    })
}

pub fn write_certificate(path: &Path, identity: &SelfSigned) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent).map_err(|error| LuminaError::Transport(error.to_string()))?;
    }
    fs::write(path, &identity.cert_bytes).map_err(|error| LuminaError::Transport(error.to_string()))
}

pub fn load_certificate(path: &Path) -> Result<CertificateDer<'static>> {
    let bytes = fs::read(path).map_err(|error| LuminaError::Transport(error.to_string()))?;
    Ok(CertificateDer::from(bytes))
}

pub fn transport_config(enable_bbr: bool, max_idle_timeout_ms: u64) -> Arc<quinn::TransportConfig> {
    let mut transport = quinn::TransportConfig::default();
    if enable_bbr {
        transport.congestion_controller_factory(Arc::new(BbrConfig::default()));
    }
    if max_idle_timeout_ms > 0 {
        if let Ok(timeout) =
            quinn::IdleTimeout::try_from(Duration::from_millis(max_idle_timeout_ms))
        {
            transport.max_idle_timeout(Some(timeout));
        }
    }
    // A few datagrams, not megabytes of obsolete video, may wait for QUIC pacing.
    transport.datagram_send_buffer_size(16 * 1024);
    transport.keep_alive_interval(Some(Duration::from_secs(2)));
    Arc::new(transport)
}

pub fn server_config(identity: &SelfSigned) -> Result<quinn::ServerConfig> {
    server_config_with_transport(identity, transport_config(false, 30_000))
}

pub fn server_config_with_transport(
    identity: &SelfSigned,
    transport: Arc<quinn::TransportConfig>,
) -> Result<quinn::ServerConfig> {
    let mut server_crypto = rustls::ServerConfig::builder_with_provider(Arc::new(
        rustls::crypto::ring::default_provider(),
    ))
    .with_protocol_versions(&[&rustls::version::TLS13])
    .map_err(|error| LuminaError::Transport(error.to_string()))?
    .with_no_client_auth()
    .with_single_cert(vec![identity.cert()], identity.key())
    .map_err(|error| LuminaError::Transport(error.to_string()))?;
    server_crypto.alpn_protocols = vec![b"lumina/1".to_vec()];
    let mut server_config = quinn::ServerConfig::with_crypto(Arc::new(
        quinn::crypto::rustls::QuicServerConfig::try_from(server_crypto)
            .map_err(|error| LuminaError::Transport(error.to_string()))?,
    ));
    server_config.transport_config(transport);
    Ok(server_config)
}

pub fn client_config(identity: &SelfSigned) -> Result<quinn::ClientConfig> {
    client_config_from_cert(&identity.cert())
}

pub fn client_config_from_cert(cert: &CertificateDer<'static>) -> Result<quinn::ClientConfig> {
    client_config_from_cert_with_transport(cert, transport_config(false, 30_000))
}

pub fn client_config_from_cert_with_transport(
    cert: &CertificateDer<'static>,
    transport: Arc<quinn::TransportConfig>,
) -> Result<quinn::ClientConfig> {
    let trusted = cert.as_ref().to_vec();
    let verifier = Arc::new(TrustedCertVerifier { trusted });
    let mut client_crypto =
        ClientConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
            .with_protocol_versions(&[&rustls::version::TLS13])
            .map_err(|error| LuminaError::Transport(error.to_string()))?
            .dangerous()
            .with_custom_certificate_verifier(verifier)
            .with_no_client_auth();
    client_crypto.alpn_protocols = vec![b"lumina/1".to_vec()];

    let mut client_config = quinn::ClientConfig::new(Arc::new(
        quinn::crypto::rustls::QuicClientConfig::try_from(client_crypto)
            .map_err(|error| LuminaError::Transport(error.to_string()))?,
    ));
    client_config.transport_config(transport);
    Ok(client_config)
}

#[cfg(test)]
mod identity_tests {
    use super::*;

    #[test]
    fn identity_round_trips_and_rejects_partial_files() {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let root = std::env::temp_dir().join(format!("lumina-identity-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let cert = root.join("host-cert.der");
        let key = root.join("host-key.der");
        let identity = generate_self_signed().unwrap();
        write_identity(&cert, &key, &identity).unwrap();
        let loaded = load_identity(&cert, &key).unwrap();
        assert_eq!(loaded.cert().as_ref(), identity.cert().as_ref());
        assert_eq!(loaded.key().secret_der(), identity.key().secret_der());
        fs::remove_file(&key).unwrap();
        assert!(load_identity(&cert, &key).is_err());
        let _ = fs::remove_dir_all(&root);
    }

    #[cfg(unix)]
    #[test]
    fn private_key_is_owner_only() {
        let _ = rustls::crypto::ring::default_provider().install_default();
        use std::os::unix::fs::PermissionsExt;
        let root =
            std::env::temp_dir().join(format!("lumina-identity-mode-{}", std::process::id()));
        let _ = fs::remove_dir_all(&root);
        let identity = generate_self_signed().unwrap();
        let key = root.join("host-key.der");
        write_identity(&root.join("host-cert.der"), &key, &identity).unwrap();
        assert_eq!(
            fs::metadata(key).unwrap().permissions().mode() & 0o777,
            0o600
        );
        let _ = fs::remove_dir_all(&root);
    }
}

/// First contact with a computer that isn't paired: any certificate is accepted (its
/// signatures still checked) and recorded, so the person can compare its security code
/// with the one on the computer before anything is trusted.
#[derive(Debug)]
struct FirstContactVerifier {
    seen: Arc<std::sync::Mutex<Option<Vec<u8>>>>,
}

impl ServerCertVerifier for FirstContactVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> std::result::Result<ServerCertVerified, rustls::Error> {
        if let Ok(mut seen) = self.seen.lock() {
            *seen = Some(end_entity.as_ref().to_vec());
        }
        Ok(ServerCertVerified::assertion())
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

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        TrustedCertVerifier {
            trusted: Vec::new(),
        }
        .supported_verify_schemes()
    }
}

pub type ObservedCertificate = Arc<std::sync::Mutex<Option<Vec<u8>>>>;

/// Client config for [`FirstContactVerifier`]; the returned slot holds the host's certificate.
pub fn first_contact_client_config(
    transport: Arc<quinn::TransportConfig>,
) -> Result<(quinn::ClientConfig, ObservedCertificate)> {
    let seen = Arc::new(std::sync::Mutex::new(None));
    let verifier = Arc::new(FirstContactVerifier { seen: seen.clone() });
    let mut client_crypto =
        ClientConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
            .with_protocol_versions(&[&rustls::version::TLS13])
            .map_err(|error| LuminaError::Transport(error.to_string()))?
            .dangerous()
            .with_custom_certificate_verifier(verifier)
            .with_no_client_auth();
    client_crypto.alpn_protocols = vec![b"lumina/1".to_vec()];
    let mut client_config = quinn::ClientConfig::new(Arc::new(
        quinn::crypto::rustls::QuicClientConfig::try_from(client_crypto)
            .map_err(|error| LuminaError::Transport(error.to_string()))?,
    ));
    client_config.transport_config(transport);
    Ok((client_config, seen))
}

#[derive(Debug, Clone)]
struct TrustedCertVerifier {
    trusted: Vec<u8>,
}

/// Signature-verification algorithms from the `ring` crypto provider (enabled on
/// rustls via the `ring` feature). Built once and reused for every handshake.
/// Mirrors `lumina-rdp` / `lumina-vnc` TOFU verifiers — never accept signatures
/// unconditionally.
pub(crate) static SIGNATURE_ALGS: LazyLock<WebPkiSupportedAlgorithms> =
    LazyLock::new(|| rustls::crypto::ring::default_provider().signature_verification_algorithms);

impl ServerCertVerifier for TrustedCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> std::result::Result<ServerCertVerified, rustls::Error> {
        // A pin is either the host's exact DER certificate or its raw 32-byte SHA-256
        // fingerprint (a DER certificate is never 32 bytes, so the two can't collide).
        // Fingerprints keep pairing links and QR codes short.
        let matches = if self.trusted.len() == 32 {
            let pinned: String = self
                .trusted
                .iter()
                .map(|byte| format!("{byte:02x}"))
                .collect();
            lumina_crypto::cert_fingerprint_hex(end_entity.as_ref()) == pinned
        } else {
            end_entity.as_ref() == self.trusted.as_slice()
        };
        if matches {
            Ok(ServerCertVerified::assertion())
        } else {
            Err(rustls::Error::General("untrusted host certificate".into()))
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
