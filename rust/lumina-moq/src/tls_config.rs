//! Build `moq_native_ietf::tls::Config` from Lumina host certificate (DER).

use anyhow::Context;
use lumina_transport::tls;
use moq_native_ietf::tls::{Args as TlsArgs, Config as MoqTlsConfig};
use rustls::pki_types::CertificateDer;
use std::path::Path;

/// Trust a single Lumina host cert (DER file) for MoQT client connections.
pub fn client_tls_trust_host_cert(cert_path: &Path) -> anyhow::Result<MoqTlsConfig> {
    let der = tls::load_certificate(cert_path).context("load host cert")?;
    client_tls_trust_der(&der)
}

pub fn client_tls_trust_der(der: &CertificateDer<'static>) -> anyhow::Result<MoqTlsConfig> {
    let mut pem = Vec::new();
    pem.extend_from_slice(b"-----BEGIN CERTIFICATE-----\n");
    base64_pem_block(der.as_ref(), &mut pem);
    pem.extend_from_slice(b"-----END CERTIFICATE-----\n");

    let temp = std::env::temp_dir().join(format!(
        "lumina-moq-root-{}.pem",
        std::process::id()
    ));
    std::fs::write(&temp, &pem).context("write temp root pem")?;

    let args = TlsArgs {
        cert: vec![],
        key: vec![],
        root: vec![temp],
        disable_verify: false,
    };
    args.load()
}

pub fn client_tls_insecure_dev() -> anyhow::Result<MoqTlsConfig> {
    TlsArgs {
        disable_verify: true,
        ..Default::default()
    }
    .load()
}

fn base64_pem_block(data: &[u8], out: &mut Vec<u8>) {
    use base64::Engine;
    let b64 = base64::engine::general_purpose::STANDARD.encode(data);
    for chunk in b64.as_bytes().chunks(64) {
        out.extend_from_slice(chunk);
        out.push(b'\n');
    }
}
