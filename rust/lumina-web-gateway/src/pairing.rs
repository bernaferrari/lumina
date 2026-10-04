//! A private owner export binds routing, certificate pin and endpoint credential.
use base64::{
    engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD},
    Engine as _,
};
use serde::Deserialize;
use std::net::SocketAddr;

const MAX_PAIRING_FILE: u64 = 64 * 1024;

#[derive(Deserialize)]
struct PairingProfile {
    version: u32,
    address: String,
    certificate: String,
    credential: String,
    #[serde(rename = "deviceId")]
    device_id: String,
    permissions: Vec<String>,
}

pub(crate) struct PairedHost {
    pub(crate) address: String,
    pub(crate) certificate: Vec<u8>,
    pub(crate) credential: String,
}

fn parse_pairing_profile(link: &str) -> anyhow::Result<PairedHost> {
    let data = link
        .trim()
        .strip_prefix("lumina://host?data=")
        .ok_or_else(|| anyhow::anyhow!("Export a pairing profile from the host."))?;
    if data.len() > MAX_PAIRING_FILE as usize {
        anyhow::bail!("Pairing profile is too large.");
    }
    let bytes = URL_SAFE_NO_PAD
        .decode(data)
        .map_err(|_| anyhow::anyhow!("Invalid pairing profile."))?;
    let profile: PairingProfile =
        serde_json::from_slice(&bytes).map_err(|_| anyhow::anyhow!("Invalid pairing profile."))?;
    if profile.version != 1
        || profile.device_id.is_empty()
        || profile.device_id.len() > 128
        || matches!(profile.device_id.as_str(), "legacy" | "anonymous")
        || profile.credential.len() < 32
        || profile.credential.len() > 512
        || !profile
            .credential
            .bytes()
            .all(|byte| byte.is_ascii_graphic())
        || profile.permissions.len() > 8
        || !profile.permissions.iter().any(|scope| scope == "view")
        || profile.permissions.iter().any(|scope| {
            !matches!(
                scope.as_str(),
                "view"
                    | "input"
                    | "clipboard"
                    | "file_transfer"
                    | "admin"
                    | "app_launch"
                    | "theme"
                    | "system"
            )
        })
    {
        anyhow::bail!("Use a current pairing profile with screen access.");
    }
    validate_pairing_address(&profile.address)?;
    let certificate = STANDARD
        .decode(profile.certificate)
        .map_err(|_| anyhow::anyhow!("Invalid host certificate in pairing profile."))?;
    if certificate.is_empty() || certificate.len() > 16 * 1024 {
        anyhow::bail!("Invalid host certificate in pairing profile.");
    }
    Ok(PairedHost {
        address: profile.address,
        certificate,
        credential: profile.credential,
    })
}

fn validate_pairing_address(address: &str) -> anyhow::Result<()> {
    if let Ok(socket) = address.parse::<SocketAddr>() {
        if socket.port() != 0 && !socket.ip().is_unspecified() {
            return Ok(());
        }
    } else if let Some((host, port)) = address.rsplit_once(':') {
        if !host.is_empty()
            && host.len() <= 253
            && host
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'-'))
            && port.parse::<u16>().is_ok_and(|port| port != 0)
        {
            return Ok(());
        }
    }
    anyhow::bail!("Pairing profile needs a reachable host address and port.");
}

pub(crate) fn read_pairing_profile(path: &std::path::Path) -> anyhow::Result<PairedHost> {
    use std::io::Read as _;
    let before = std::fs::symlink_metadata(path)?;
    if !before.is_file() {
        anyhow::bail!("Pairing profile must be a private regular file.");
    }
    let file = std::fs::File::open(path)?;
    let metadata = file.metadata()?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if metadata.mode() & 0o077 != 0
            || metadata.ino() != before.ino()
            || metadata.dev() != before.dev()
        {
            anyhow::bail!("Pairing profile must be private (mode 0600).");
        }
    }
    if metadata.len() > MAX_PAIRING_FILE {
        anyhow::bail!("Pairing profile is too large.");
    }
    let mut link = String::new();
    file.take(MAX_PAIRING_FILE + 1).read_to_string(&mut link)?;
    if link.len() as u64 > MAX_PAIRING_FILE {
        anyhow::bail!("Pairing profile is too large.");
    }
    parse_pairing_profile(&link)
}

#[cfg(test)]
mod tests {
    use super::*;
    fn pairing_value() -> serde_json::Value {
        serde_json::json!({"version":1,"address":"127.0.0.1:4433","certificate":STANDARD.encode([1,2,3]),"credential":"x".repeat(64),"deviceId":"browser-local","permissions":["view","input"]})
    }

    fn pairing_link(value: &serde_json::Value) -> String {
        format!(
            "lumina://host?data={}",
            URL_SAFE_NO_PAD.encode(serde_json::to_vec(value).unwrap())
        )
    }

    #[test]
    fn pairing_file_routes_with_its_own_pin_and_endpoint_credential() {
        let parsed = parse_pairing_profile(&pairing_link(&pairing_value())).unwrap();
        assert_eq!(parsed.address, "127.0.0.1:4433");
        assert_eq!(parsed.certificate, [1, 2, 3]);
        assert_eq!(parsed.credential.len(), 64);
    }

    #[test]
    fn pairing_requires_nonlegacy_screen_grant_and_valid_route() {
        for (field, value) in [
            ("deviceId", serde_json::json!("legacy")),
            ("deviceId", serde_json::json!("anonymous")),
            ("credential", serde_json::json!("")),
            ("version", serde_json::json!(2)),
            ("permissions", serde_json::json!(["input"])),
            ("permissions", serde_json::json!(["view", "unrestricted"])),
            ("certificate", serde_json::json!("")),
            ("address", serde_json::json!("evil@localhost:4433")),
            ("address", serde_json::json!("0.0.0.0:4433")),
        ] {
            let mut profile = pairing_value();
            profile[field] = value;
            assert!(
                parse_pairing_profile(&pairing_link(&profile)).is_err(),
                "invalid {field} accepted"
            );
        }
    }

    #[cfg(unix)]
    #[test]
    fn pairing_file_rejects_public_permissions_symlinks_and_oversize() {
        use std::os::unix::fs::{symlink, PermissionsExt};
        static NEXT: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
        let directory = std::env::temp_dir().join(format!(
            "lumina-gateway-pairing-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        ));
        std::fs::create_dir(&directory).unwrap();
        let path = directory.join("pairing");
        std::fs::write(&path, pairing_link(&pairing_value())).unwrap();
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600)).unwrap();
        assert!(read_pairing_profile(&path).is_ok());
        let link = directory.join("link");
        symlink(&path, &link).unwrap();
        assert!(read_pairing_profile(&link).is_err());
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o644)).unwrap();
        assert!(read_pairing_profile(&path).is_err());
        std::fs::set_permissions(&path, std::fs::Permissions::from_mode(0o600)).unwrap();
        std::fs::write(&path, vec![b'x'; super::MAX_PAIRING_FILE as usize + 1]).unwrap();
        assert!(read_pairing_profile(&path).is_err());
        std::fs::remove_dir_all(directory).unwrap();
    }
}
