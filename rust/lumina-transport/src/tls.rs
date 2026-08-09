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
    pub fn cert(&self) -> CertificateDer<'static> {
        CertificateDer::from(self.cert_bytes.clone())
    }

    pub fn key(&self) -> PrivateKeyDer<'static> {
        PrivateKeyDer::Pkcs8(self.key_bytes.clone().into())
    }
}

pub fn generate_self_signed() -> Result<SelfSigned> {
    let mut params = CertificateParams::new(vec!["lumina.local".to_string()])
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    params
        .distinguished_name
        .push(DnType::CommonName, "LuminaFlex");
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
    transport.keep_alive_interval(Some(Duration::from_secs(2)));
    Arc::new(transport)
}

pub fn server_config(identity: &SelfSigned) -> Result<quinn::ServerConfig> {
    server_config_with_transport(identity, transport_config(true, 30_000))
}

pub fn server_config_with_transport(
    identity: &SelfSigned,
    transport: Arc<quinn::TransportConfig>,
) -> Result<quinn::ServerConfig> {
    let mut server_crypto = rustls::ServerConfig::builder()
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
    client_config_from_cert_with_transport(cert, transport_config(true, 30_000))
}

pub fn client_config_from_cert_with_transport(
    cert: &CertificateDer<'static>,
    transport: Arc<quinn::TransportConfig>,
) -> Result<quinn::ClientConfig> {
    let trusted = cert.as_ref().to_vec();
    let verifier = Arc::new(TrustedCertVerifier { trusted });
    let mut client_crypto = ClientConfig::builder()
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

#[derive(Debug, Clone)]
struct TrustedCertVerifier {
    trusted: Vec<u8>,
}

/// Signature-verification algorithms from the `ring` crypto provider (enabled on
/// rustls via the `ring` feature). Built once and reused for every handshake.
/// Mirrors `lumina-rdp` / `lumina-vnc` TOFU verifiers — never accept signatures
/// unconditionally.
static SIGNATURE_ALGS: LazyLock<WebPkiSupportedAlgorithms> =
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
        if end_entity.as_ref() == self.trusted.as_slice() {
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
