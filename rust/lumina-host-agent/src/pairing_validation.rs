//! Verify both exported invitation formats against the retained host identity and grant.
use crate::trust_store::{DeviceTrustStore, TrustStatus};
use anyhow::{Context, Result, bail};
use base64::Engine;
use std::collections::BTreeMap;

pub(crate) fn verify(invitation: &str, store: &DeviceTrustStore, certificate: &[u8]) -> Result<()> {
    let link = url::Url::parse(invitation).context("Invalid pairing invitation")?;
    if link.scheme() != "lumina" || link.fragment().is_some() || !matches!(link.path(), "" | "/") {
        bail!("Invalid pairing invitation");
    }
    let mut fields = BTreeMap::new();
    for (key, value) in link.query_pairs() {
        if fields
            .insert(key.into_owned(), value.into_owned())
            .is_some()
        {
            bail!("Invitation contains duplicate fields");
        }
    }
    let required = |name: &str| fields.get(name).context("Invitation is incomplete");
    let (device_id, credential, permissions) = match link.host_str() {
        Some("pair") => {
            let fingerprint =
                base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(required("f")?)?;
            let hex: String = fingerprint
                .iter()
                .map(|byte| format!("{byte:02x}"))
                .collect();
            if hex != lumina_crypto::cert_fingerprint_hex(certificate) {
                bail!("Invitation belongs to another host identity");
            }
            (
                required("d")?.clone(),
                required("c")?.clone(),
                required("p")?
                    .split(',')
                    .map(str::to_owned)
                    .collect::<Vec<_>>(),
            )
        }
        Some("host") => {
            let bytes = base64::engine::general_purpose::URL_SAFE_NO_PAD
                .decode(required("data")?.trim_end_matches('='))?;
            let profile: serde_json::Value = serde_json::from_slice(&bytes)?;
            if profile["version"] != 1
                || profile["certificate"].as_str()
                    != Some(&base64::engine::general_purpose::STANDARD.encode(certificate))
            {
                bail!("Invitation belongs to another host identity");
            }
            (
                profile["deviceId"]
                    .as_str()
                    .context("Invitation has no device identity")?
                    .to_owned(),
                profile["credential"]
                    .as_str()
                    .context("Invitation has no credential")?
                    .to_owned(),
                serde_json::from_value::<Vec<String>>(profile["permissions"].clone())?,
            )
        }
        _ => bail!("Invalid pairing invitation"),
    };
    let device = store
        .list()
        .find(|device| device.device_id == device_id)
        .context("Invitation is no longer authorized")?;
    if device.status != TrustStatus::Active
        || credential != device.credential
        || permissions != device.scopes
    {
        bail!("Invitation is no longer authorized");
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn current_exports_verify_after_encrypted_reopen_and_reject_tampering() {
        use clap::Parser;
        let identity = lumina_transport::tls::generate_self_signed().unwrap();
        let root =
            std::env::temp_dir().join(format!("lumina-pairing-validation-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        let trust = root.join("trust.json");
        let output = root.join("pairing.txt");
        let mut store =
            DeviceTrustStore::load_or_migrate(&trust, identity.cert().as_ref(), None).unwrap();
        let mut args = crate::Args::try_parse_from([
            "lumina-host-agent",
            "--pairing-device-id",
            "verification-device",
            "--advertise-address",
            "127.0.0.1:14494",
            "--export-pairing",
            output.to_str().unwrap(),
        ])
        .unwrap();
        crate::pairing_cli::export_pairing_profile(&args, &identity, &mut store).unwrap();
        let compact = std::fs::read_to_string(&output).unwrap();
        assert!(
            url::Url::parse(compact.trim())
                .unwrap()
                .query_pairs()
                .any(|(key, value)| key == "o" && value == std::env::consts::OS)
        );
        let reopened =
            DeviceTrustStore::load_or_migrate(&trust, identity.cert().as_ref(), None).unwrap();
        verify(compact.trim(), &reopened, identity.cert().as_ref()).unwrap();
        for field in ["f", "c", "d", "p"] {
            let mut changed = url::Url::parse(compact.trim()).unwrap();
            let fields: Vec<_> = changed
                .query_pairs()
                .map(|(k, v)| {
                    let value = if k == field {
                        "incorrect".to_owned()
                    } else {
                        v.into_owned()
                    };
                    (k.into_owned(), value)
                })
                .collect();
            changed.query_pairs_mut().clear().extend_pairs(fields);
            assert!(
                verify(changed.as_str(), &reopened, identity.cert().as_ref()).is_err(),
                "accepted changed {field}"
            );
        }
        assert!(
            verify(
                &format!("{}&d=duplicate", compact.trim()),
                &reopened,
                identity.cert().as_ref()
            )
            .is_err()
        );
        args.relay_device_id = Some("123456789".into());
        crate::pairing_cli::export_pairing_profile(&args, &identity, &mut store).unwrap();
        let routed = std::fs::read_to_string(&output).unwrap();
        let reopened =
            DeviceTrustStore::load_or_migrate(&trust, identity.cert().as_ref(), None).unwrap();
        verify(routed.trim(), &reopened, identity.cert().as_ref()).unwrap();
        assert!(
            verify(compact.trim(), &reopened, identity.cert().as_ref()).is_err(),
            "accepted rotated credential"
        );
        let other = lumina_transport::tls::generate_self_signed().unwrap();
        assert!(verify(routed.trim(), &reopened, other.cert().as_ref()).is_err());
        std::fs::remove_dir_all(root).unwrap();
    }
}
