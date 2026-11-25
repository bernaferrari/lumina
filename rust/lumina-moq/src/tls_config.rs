//! Build `moq_native_ietf::tls::Config` from Lumina host certificate (DER).

use anyhow::Context;
use lumina_transport::tls;
use moq_native_ietf::tls::{Args as TlsArgs, Config as MoqTlsConfig};
use rustls::pki_types::CertificateDer;
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};

static NEXT_ROOT_PEM_SEQ: AtomicU64 = AtomicU64::new(0);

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

    let seq = NEXT_ROOT_PEM_SEQ.fetch_add(1, Ordering::Relaxed);
    let temp =
        std::env::temp_dir().join(format!("lumina-moq-root-{}-{seq}.pem", std::process::id()));
    std::fs::write(&temp, &pem).context("write temp root pem")?;

    let args = TlsArgs {
        cert: vec![],
        key: vec![],
        root: vec![temp.clone()],
        disable_verify: false,
    };
    let result = args.load();
    let _ = std::fs::remove_file(&temp);
    result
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

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicU64, Ordering};

    static NEXT_TEMP: AtomicU64 = AtomicU64::new(0);

    fn temp_cert_path(label: &str) -> std::path::PathBuf {
        let seq = NEXT_TEMP.fetch_add(1, Ordering::Relaxed);
        std::env::temp_dir().join(format!(
            "lumina-moq-tls-test-{label}-{}-{seq}.der",
            std::process::id()
        ))
    }

    #[test]
    fn base64_pem_block_wraps_lines_at_64_chars_and_round_trips() {
        let raw: Vec<u8> = (0u8..=200).collect();
        let mut pem = Vec::new();
        base64_pem_block(&raw, &mut pem);
        let text = std::str::from_utf8(&pem).expect("ascii pem");
        let lines: Vec<&str> = text.lines().collect();
        assert!(lines.len() >= 4);
        for line in &lines[..lines.len() - 1] {
            assert_eq!(line.len(), 64);
        }
        assert!(lines.last().unwrap().len() <= 64);

        let joined: String = lines.concat();
        let decoded = base64::Engine::decode(&base64::engine::general_purpose::STANDARD, joined)
            .expect("base64 decode");
        assert_eq!(decoded, raw);
    }

    #[test]
    fn client_tls_trust_der_accepts_generated_cert_and_rejects_corrupt_der() {
        let identity = tls::generate_self_signed().expect("self-signed cert");
        assert!(client_tls_trust_der(&identity.cert()).is_ok());

        let empty = CertificateDer::from(Vec::<u8>::new());
        assert!(client_tls_trust_der(&empty).is_err());

        let garbage = CertificateDer::from(vec![0x30, 0x01, 0xFF, 0xDE, 0xAD]);
        assert!(client_tls_trust_der(&garbage).is_err());
    }

    #[test]
    fn client_tls_trust_host_cert_loads_der_file_and_rejects_missing_or_invalid_files() {
        let identity = tls::generate_self_signed().expect("self-signed cert");
        let valid_path = temp_cert_path("valid");
        tls::write_certificate(&valid_path, &identity).expect("write cert");
        assert!(client_tls_trust_host_cert(&valid_path).is_ok());
        assert!(crate::tls_trust_cert_path(&valid_path).is_ok());
        let _ = std::fs::remove_file(&valid_path);

        let missing_path = temp_cert_path("missing");
        assert!(client_tls_trust_host_cert(&missing_path).is_err());

        let corrupt_path = temp_cert_path("corrupt");
        std::fs::write(&corrupt_path, b"not-a-der-cert").unwrap();
        assert!(client_tls_trust_host_cert(&corrupt_path).is_err());
        let _ = std::fs::remove_file(&corrupt_path);
    }

    #[test]
    fn client_tls_insecure_dev_builds_config() {
        assert!(client_tls_insecure_dev().is_ok());
    }
}
