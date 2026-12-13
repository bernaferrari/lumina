//! One-shot trust and pairing commands, and the private credential files they read.

use base64::Engine;
use lumina_crypto::keys::KeyPair;
use lumina_transport::tls;

use crate::cli::Args;
use crate::pairing_validation;
use crate::trust_store::{self, DeviceTrustStore, TrustedCredential};

pub(crate) fn read_private_credential(path: &std::path::Path) -> anyhow::Result<String> {
    use std::io::Read as _;
    let before = std::fs::symlink_metadata(path)?;
    if !before.is_file() || before.file_type().is_symlink() {
        anyhow::bail!("credential file must be a regular private file");
    }
    let file = std::fs::File::open(path)?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::{MetadataExt, PermissionsExt};
        let opened = file.metadata()?;
        if before.dev() != opened.dev()
            || before.ino() != opened.ino()
            || opened.permissions().mode() & 0o077 != 0
        {
            anyhow::bail!("credential file must be unchanged and private (mode 0600)");
        }
    }
    let mut bytes = Vec::new();
    file.take(4_097).read_to_end(&mut bytes)?;
    if bytes.len() > 4_096 {
        anyhow::bail!("credential file is empty or too large");
    }
    let credential = String::from_utf8(bytes)?.trim().to_owned();
    if credential.is_empty() {
        return Err(anyhow::anyhow!("credential file is empty or too large"));
    }
    Ok(credential)
}

pub(crate) fn generate_device_credential() -> anyhow::Result<String> {
    // KeyPair generation supplies fresh cryptographic randomness without
    // exposing a private key. The public encoding is used only as a high
    // entropy opaque access credential and is stored in the private trust file.
    Ok(KeyPair::generate()?.public_key_base64())
}

pub(crate) fn export_pairing_profile(
    args: &Args,
    identity: &tls::SelfSigned,
    device_trust: &mut DeviceTrustStore,
) -> anyhow::Result<()> {
    let path = args
        .export_pairing
        .as_ref()
        .ok_or_else(|| anyhow::anyhow!("Missing pairing output path"))?;
    if let Some(relay_id) = args.relay_device_id.as_deref()
        && (relay_id.len() != 9 || !relay_id.bytes().all(|byte| byte.is_ascii_digit()))
    {
        anyhow::bail!("Invalid relay routing id; expected the relay's 9-digit device code");
    }
    let address = args
        .advertise_address
        .as_deref()
        .ok_or_else(|| anyhow::anyhow!("--advertise-address is required with --export-pairing"))?;
    if let Some(ip) = args.pairing_tailscale_ip
        && !matches!(ip.octets(), [100, 64..=127, _, _])
    {
        anyhow::bail!("Invalid Tailscale pairing address");
    }
    let device_id = args.pairing_device_id.as_deref().ok_or_else(|| {
        anyhow::anyhow!("Create an independent pairing with --pairing-device-id; old shared credentials cannot connect.")
    })?;
    let relay_url = args
        .relay
        .as_deref()
        .map(validate_pairing_relay)
        .transpose()?;
    let routing_password = args
        .relay_routing_password_file
        .as_deref()
        .map(read_private_credential)
        .transpose()?;
    if (relay_url.is_some() || routing_password.is_some()) && args.relay_device_id.is_none() {
        anyhow::bail!("Relay pairing needs its registered --relay-device-id");
    }
    if routing_password.is_some() && relay_url.is_none() {
        anyhow::bail!("Relay routing credentials need --relay for the pairing destination");
    }
    if routing_password.as_ref().is_some_and(|password| {
        password.len() > 512 || !password.bytes().all(|byte| byte.is_ascii_graphic())
    }) {
        anyhow::bail!("Relay routing credential is invalid or too large");
    }
    let credential = generate_device_credential()?;
    let device_name = args
        .pairing_device_name
        .as_deref()
        .unwrap_or("Paired device");
    let scopes = exported_pairing_scopes(args);
    device_trust.enroll(device_id, device_name, &credential, &scopes)?;
    let mut payload = serde_json::json!({"version":1,"name":args.host_name,"address":address,"certificate":base64::engine::general_purpose::STANDARD.encode(identity.cert().as_ref()),"credential":credential});
    if let Some(relay_id) = args.relay_device_id.as_deref() {
        payload["relayDeviceId"] = serde_json::Value::String(relay_id.to_owned());
    }
    if let Some(relay_url) = relay_url {
        payload["relayUrl"] = serde_json::Value::String(relay_url);
    }
    if let Some(password) = routing_password {
        payload["relayRoutingPassword"] = serde_json::Value::String(password);
    }
    if let Some(ip) = args.pairing_tailscale_ip {
        payload["tailscaleIp"] = serde_json::Value::String(ip.to_string());
    }
    payload["platform"] = serde_json::Value::String(std::env::consts::OS.to_owned());
    payload["deviceId"] = serde_json::Value::String(device_id.to_owned());
    payload["deviceName"] = serde_json::Value::String(device_name.to_owned());
    payload["permissions"] = serde_json::to_value(&scopes)?;
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    // Create privately from the first byte; never follow an existing temp symlink.
    let tmp = path.with_extension(format!("{}.tmp", std::process::id()));
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut output = options.open(&tmp)?;
    use std::io::Write as _;
    let direct_only = payload.get("relayDeviceId").is_none();
    if direct_only {
        // Pairing v2: the certificate's SHA-256 fingerprint instead of the certificate
        // itself, and plain query fields instead of base64 JSON, so the QR code stays
        // small enough to scan from across a desk.
        let hex = lumina_crypto::cert_fingerprint_hex(identity.cert().as_ref());
        let fingerprint = (0..hex.len() / 2)
            .map(|index| u8::from_str_radix(&hex[index * 2..index * 2 + 2], 16))
            .collect::<Result<Vec<u8>, _>>()?;
        let field = |value: &str| {
            url::form_urlencoded::byte_serialize(value.as_bytes()).collect::<String>()
        };
        write!(
            output,
            "lumina://pair?n={}&a={}&f={}&c={}&d={}&p={}&o={}",
            field(&args.host_name),
            field(address),
            base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(&fingerprint),
            field(&credential),
            field(device_id),
            field(&scopes.join(",")),
            std::env::consts::OS,
        )?;
        if let Some(ip) = args.pairing_tailscale_ip {
            write!(output, "&t={ip}")?;
        }
        writeln!(output)?;
    } else {
        writeln!(
            output,
            "lumina://host?data={}",
            base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(serde_json::to_vec(&payload)?)
        )?;
    }
    output.sync_all()?;
    std::fs::rename(tmp, path)?;
    println!("Pairing profile written to {}", path.display());
    Ok(())
}

/// Scopes recorded for an exported pairing. `tunnels` is never implied by
/// the host's `--allow-tunnels`; the operator grants it per device with
/// `--pairing-allow-tunnels`.
pub(crate) fn exported_pairing_scopes(args: &Args) -> Vec<String> {
    let mut scopes = vec![
        "view".to_owned(),
        "input".to_owned(),
        "clipboard".to_owned(),
        "file_transfer".to_owned(),
    ];
    scopes.extend(pairing_companion_scopes(
        args.allow_app_launch,
        args.allow_theme,
        args.allow_system,
    ));
    if args.pairing_allow_tunnels {
        scopes.push(trust_store::TUNNELS_SCOPE.to_owned());
    }
    scopes
}

pub(crate) fn validate_pairing_relay(raw: &str) -> anyhow::Result<String> {
    if raw.len() > 2_048 {
        anyhow::bail!("Relay address is too large");
    }
    let url = url::Url::parse(raw).map_err(|_| anyhow::anyhow!("Relay address is invalid"))?;
    let loopback = match url.host() {
        Some(url::Host::Domain("localhost")) => true,
        Some(url::Host::Ipv4(address)) => address.is_loopback(),
        Some(url::Host::Ipv6(address)) => address.is_loopback(),
        _ => false,
    };
    if url.host().is_none()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.query().is_some()
        || url.fragment().is_some()
        || !(url.scheme() == "https" || (url.scheme() == "http" && loopback))
    {
        anyhow::bail!("Use an HTTPS relay address, or loopback HTTP for local development");
    }
    Ok(url.to_string())
}

/// Application hosts may bind before their first pairing, but have no
/// anonymous candidate. The bare loopback CLI remains a development tool.
pub(crate) fn anonymous_development_allowed(
    args: &Args,
    store: &DeviceTrustStore,
) -> anyhow::Result<bool> {
    let unconfigured = store.list().next().is_none();
    let anonymous = !args.require_pairing && unconfigured;
    if anonymous && !args.bind.ip().is_loopback() {
        anyhow::bail!(
            "Pairing is required for a network listener. Use --require-pairing and export a viewer profile with --pairing-device-id; anonymous development is limited to loopback."
        );
    }
    if args.moq_relay.is_some() && !anonymous {
        anyhow::bail!(
            "Paired sharing uses per-device QUIC or WebRTC. Shared MoQ publication does not support paired device authorization; remove --moq-relay."
        );
    }
    Ok(anonymous)
}

/// Companion-capability scopes a pairing export includes: exactly the ones
/// the host operator enabled via `--allow-app-launch` / `--allow-theme` /
/// `--allow-system`. Disabled capabilities stay absent, so a paired device
/// can never widen them later — the host-side permission intersection
/// remains the authority even for exports made while enabled.
pub(crate) fn pairing_companion_scopes(
    allow_app_launch: bool,
    allow_theme: bool,
    allow_system: bool,
) -> Vec<String> {
    [
        (allow_app_launch, "app_launch"),
        (allow_theme, "theme"),
        (allow_system, "system"),
    ]
    .into_iter()
    .filter(|(enabled, _)| *enabled)
    .map(|(_, scope)| scope.to_owned())
    .collect()
}

/// Trust-store commands (check, revoke, delete, rotate, export) run once and
/// exit with `None`; otherwise returns the store the host serves with.
pub(crate) fn run_trust_commands(
    args: &mut Args,
    identity: &tls::SelfSigned,
) -> anyhow::Result<Option<DeviceTrustStore>> {
    if let Some(path) = args.device_password_file.as_ref() {
        let credential = read_private_credential(path)?;
        if credential.len() > 512 {
            return Err(anyhow::anyhow!(
                "device password file is empty or too large"
            ));
        }
        args.device_password = Some(credential);
    }
    if (args.pairing_device_id.is_some() || args.pairing_device_name.is_some())
        && args.export_pairing.is_none()
    {
        return Err(anyhow::anyhow!(
            "--pairing-device-id/--pairing-device-name require --export-pairing"
        ));
    }
    let mut device_trust = load_trust_waiting_for_unlock(|| {
        DeviceTrustStore::load_or_migrate(
            &args.trust_store,
            identity.cert().as_ref(),
            args.device_password.as_deref(),
        )
    })?;
    if let Some(path) = args.check_pairing.as_ref() {
        let invitation = read_private_credential(path)?;
        pairing_validation::verify(&invitation, &device_trust, identity.cert().as_ref())?;
        println!("Invitation is authorized.");
        return Ok(None);
    }
    let management_count = [
        args.revoke_device.is_some(),
        args.delete_device.is_some(),
        args.rotate_device.is_some(),
    ]
    .into_iter()
    .filter(|selected| *selected)
    .count();
    if management_count > 1 {
        return Err(anyhow::anyhow!(
            "revoke, delete, and rotate device operations are mutually exclusive"
        ));
    }
    if let Some(device_id) = args.revoke_device.as_deref() {
        device_trust.revoke(device_id)?;
        println!("Revoked device trust for {device_id}.");
        return Ok(None);
    }
    if let Some(device_id) = args.delete_device.as_deref() {
        if !device_trust.delete(device_id)? {
            return Err(anyhow::anyhow!("device trust not found: {device_id}"));
        }
        println!("Deleted device trust for {device_id}.");
        return Ok(None);
    }
    if let Some(device_id) = args.rotate_device.as_deref() {
        let supplied = args.rotation_credential_file.as_ref();
        let credential = match supplied {
            Some(path) => {
                let credential = read_private_credential(path)?;
                trust_store::validate_supplied_credential(&credential)?;
                credential
            }
            None => generate_device_credential()?,
        };
        device_trust.rotate(device_id, &credential)?;
        println!(
            "{}",
            trust_store::rotation_report(device_id, &credential, supplied)
        );
        return Ok(None);
    }
    if args.rotation_credential_file.is_some() {
        return Err(anyhow::anyhow!(
            "--rotation-credential-file requires --rotate-device"
        ));
    }

    if args.export_pairing.is_some() {
        return export_pairing_profile(args, identity, &mut device_trust).map(|()| None);
    }
    Ok(Some(device_trust))
}

/// The single anonymous grant of loopback development mode. It has no
/// durable device record; the explicit host flags are its authority.
pub(crate) fn anonymous_development_grant(args: &Args) -> TrustedCredential {
    // Preserve explicit development/ECDHE-only mode when no password
    // was configured. A configured trust store never falls back to it.
    let mut scopes = vec![
        "view".into(),
        "input".into(),
        "clipboard".into(),
        "file_transfer".into(),
    ];
    if args.allow_power_actions || args.enable_vpn {
        // Anonymous development mode has no durable device grant. The
        // existing explicit host flags remain its authority boundary.
        scopes.push("admin".into());
    }
    // The companion capability flags follow the same explicit-flag
    // authority boundary for anonymous development sessions.
    scopes.extend(pairing_companion_scopes(
        args.allow_app_launch,
        args.allow_theme,
        args.allow_system,
    ));
    // Loopback-only development: --allow-tunnels is the explicit grant.
    if args.allow_tunnels {
        scopes.push(trust_store::TUNNELS_SCOPE.into());
    }
    TrustedCredential {
        device_id: "anonymous".to_owned(),
        credential: Vec::new(),
        scopes,
    }
}

/// After a reboot with automatic login the login keyring stays locked until the person
/// unlocks it. The sharing service waits for that instead of failing into a restart loop
/// that systemd gives up on; a command typed in a terminal still fails at once.
fn load_trust_waiting_for_unlock<T>(
    mut load: impl FnMut() -> anyhow::Result<T>,
) -> anyhow::Result<T> {
    let supervised = std::env::var_os("INVOCATION_ID").is_some();
    let mut announced = false;
    loop {
        match load() {
            Err(error) if supervised && format!("{error:#}").contains("unlock it and retry") => {
                if !announced {
                    announced = true;
                    eprintln!("{error:#}; waiting for the keyring to be unlocked");
                }
                std::thread::sleep(std::time::Duration::from_secs(3));
            }
            result => return result,
        }
    }
}
