//! Build `moq_native_ietf::tls::Config` from Lumina host certificate (DER).

use std::io::Cursor;

use anyhow::Context;
use lumina_transport::tls;
use moq_native_ietf::tls::{Args as TlsArgs, Config as MoqTlsConfig};
use rustls::pki_types::CertificateDer;
use rustls_pemfile::certs;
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

/// Parse PEM chain for moq-native server (relay-sidecar on host).
#[allow(dead_code)]
pub fn server_tls_from_pem(cert_pem: &Path, key_pem: &Path) -> anyhow::Result<MoqTlsConfig> {
    TlsArgs {
        cert: vec![cert_pem.to_path_buf()],
        key: vec![key_pem.to_path_buf()],
        root: vec![],
        disable_verify: false,
    }
    .load()
}

#[allow(dead_code)]
pub fn read_certs_from_pem(path: &Path) -> anyhow::Result<Vec<CertificateDer<'static>>> {
    let mut file = Cursor::new(std::fs::read(path)?);
    let certs: Vec<CertificateDer<'static>> = certs(&mut file)
        .collect::<Result<Vec<_>, _>>()
        .context("parse pem certs")?;
    Ok(certs)
}