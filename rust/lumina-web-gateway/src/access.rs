//! Who may drive the gateway: the access token, the WebSocket handshake's
//! Host/Origin policy and the viewer URL that hands the token to a browser.
//!
//! The gateway owns a paired, authenticated host session, so every bind
//! (loopback included) requires a token. Loopback alone is not a boundary:
//! other local users, local processes and any page a browser loads from
//! `http://localhost:*` can reach a loopback socket.
use std::io::{ErrorKind, Read as _, Write as _};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU32, Ordering};
use std::time::Duration;

use anyhow::{Context as _, bail};
use base64::{Engine as _, engine::general_purpose::URL_SAFE_NO_PAD};

pub(crate) const ACCESS_TOKEN_ENV: &str = "LUMINA_GATEWAY_ACCESS_TOKEN";
/// 256 bits of CSPRNG output, URL-safe base64 without padding (43 chars).
const GENERATED_TOKEN_BYTES: usize = 32;
const MIN_RECOMMENDED_TOKEN_LEN: usize = 16;
const MAX_TOKEN_FILE: u64 = 4 * 1024;

pub(crate) const ARGV_TOKEN_WARNING: &str = "--access-token puts the gateway token in the process \
     arguments, where other local users can read it (ps, /proc). Use the LUMINA_GATEWAY_ACCESS_TOKEN \
     environment variable or --access-token-file instead.";

#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum TokenSource {
    Environment,
    File(PathBuf),
    /// `--access-token-file` named a missing file: a token was generated and
    /// written there (owner-only) so later runs and scripts can reuse it.
    GeneratedFile(PathBuf),
    CommandLine,
    Generated,
}

pub(crate) struct ResolvedToken {
    pub(crate) token: String,
    pub(crate) source: TokenSource,
    pub(crate) warnings: Vec<String>,
}

impl std::fmt::Debug for ResolvedToken {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("ResolvedToken")
            .field("token", &"<redacted>")
            .field("source", &self.source)
            .field("warnings", &self.warnings)
            .finish()
    }
}

/// Raw token inputs, gathered by the caller so resolution stays testable
/// without touching the process environment.
#[derive(Default)]
pub(crate) struct TokenInputs<'a> {
    /// `LUMINA_GATEWAY_ACCESS_TOKEN`.
    pub(crate) env: Option<&'a str>,
    /// `--access-token-file` / `LUMINA_GATEWAY_ACCESS_TOKEN_FILE`.
    pub(crate) file: Option<&'a Path>,
    /// `--access-token` (argv only; visible in `ps`).
    pub(crate) argv: Option<&'a str>,
}

/// Picks the token by priority: environment, then token file, then argv,
/// otherwise a freshly generated one. A token file path that doesn't exist
/// yet receives a generated token (mode 0600 on Unix).
pub(crate) fn resolve_access_token(inputs: TokenInputs<'_>) -> anyhow::Result<ResolvedToken> {
    let mut warnings = Vec::new();
    if inputs.argv.is_some() {
        warnings.push(ARGV_TOKEN_WARNING.to_owned());
    }
    let env = match inputs.env {
        Some(value) if value.trim().is_empty() => {
            warnings.push(format!("{ACCESS_TOKEN_ENV} is set but empty; ignoring it."));
            None
        }
        other => other,
    };

    if let Some(token) = env {
        if inputs.file.is_some() || inputs.argv.is_some() {
            warnings.push(format!(
                "{ACCESS_TOKEN_ENV} takes priority; ignoring --access-token-file/--access-token."
            ));
        }
        return Ok(checked(
            token.to_owned(),
            TokenSource::Environment,
            warnings,
        ));
    }

    if let Some(path) = inputs.file {
        if inputs.argv.is_some() {
            warnings.push("--access-token-file takes priority; ignoring --access-token.".into());
        }
        return match read_token_file(path)? {
            Some(token) => Ok(checked(token, TokenSource::File(path.to_owned()), warnings)),
            None => {
                let token = generate_access_token()?;
                write_new_token_file(path, &token)?;
                Ok(ResolvedToken {
                    token,
                    source: TokenSource::GeneratedFile(path.to_owned()),
                    warnings,
                })
            }
        };
    }

    if let Some(token) = inputs.argv {
        if token.trim().is_empty() {
            bail!("--access-token must not be empty.");
        }
        return Ok(checked(
            token.to_owned(),
            TokenSource::CommandLine,
            warnings,
        ));
    }

    Ok(ResolvedToken {
        token: generate_access_token()?,
        source: TokenSource::Generated,
        warnings,
    })
}

fn checked(token: String, source: TokenSource, mut warnings: Vec<String>) -> ResolvedToken {
    if token.len() < MIN_RECOMMENDED_TOKEN_LEN {
        warnings.push(format!(
            "The gateway access token is shorter than {MIN_RECOMMENDED_TOKEN_LEN} characters; \
             omit it to let the gateway generate a strong one."
        ));
    }
    ResolvedToken {
        token,
        source,
        warnings,
    }
}

/// `Ok(None)` when the file doesn't exist. Rejects symlinks, non-regular
/// files, files owned by another user or accessible to other users (Unix),
/// oversized and empty files.
///
/// On Windows only the symlink, regular-file and size checks apply: the
/// file's owner and ACL are not inspected, so keep it in a directory only
/// the gateway's account can read (for example under `%LOCALAPPDATA%`).
fn read_token_file(path: &Path) -> anyhow::Result<Option<String>> {
    let before = match std::fs::symlink_metadata(path) {
        Ok(metadata) => metadata,
        Err(error) if error.kind() == ErrorKind::NotFound => return Ok(None),
        Err(error) => {
            return Err(error)
                .with_context(|| format!("Can't read access token file {}", path.display()));
        }
    };
    if !before.is_file() {
        bail!(
            "Access token file {} must be a regular file (not a symlink).",
            path.display()
        );
    }
    let file = std::fs::File::open(path)
        .with_context(|| format!("Can't open access token file {}", path.display()))?;
    let metadata = file.metadata()?;
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if metadata.ino() != before.ino() || metadata.dev() != before.dev() {
            bail!(
                "Access token file {} changed while it was opened.",
                path.display()
            );
        }
        check_token_file_owner(path, metadata.uid(), rustix::process::geteuid().as_raw())?;
        if metadata.mode() & 0o077 != 0 {
            bail!(
                "Access token file {} is accessible to other users (mode {:o}); run `chmod 600` on it.",
                path.display(),
                metadata.mode() & 0o777
            );
        }
    }
    if metadata.len() > MAX_TOKEN_FILE {
        bail!("Access token file {} is too large.", path.display());
    }
    let mut contents = String::new();
    file.take(MAX_TOKEN_FILE + 1)
        .read_to_string(&mut contents)
        .with_context(|| format!("Access token file {} isn't UTF-8 text", path.display()))?;
    let token = contents.trim();
    if token.is_empty() {
        bail!("Access token file {} is empty.", path.display());
    }
    Ok(Some(token.to_owned()))
}

/// Another account that owns the token file can rewrite it even at mode
/// 0600, so only the gateway's effective user may own it.
#[cfg(unix)]
fn check_token_file_owner(path: &Path, owner: u32, effective_user: u32) -> anyhow::Result<()> {
    if owner != effective_user {
        bail!(
            "Access token file {} is owned by uid {owner}, not the gateway's user (uid {effective_user}).",
            path.display()
        );
    }
    Ok(())
}

fn write_new_token_file(path: &Path, token: &str) -> anyhow::Result<()> {
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        options.mode(0o600);
    }
    let mut file = options
        .open(path)
        .with_context(|| format!("Can't create access token file {}", path.display()))?;
    file.write_all(token.as_bytes())?;
    file.write_all(b"\n")?;
    file.sync_all()?;
    Ok(())
}

pub(crate) fn generate_access_token() -> anyhow::Result<String> {
    let mut bytes = [0u8; GENERATED_TOKEN_BYTES];
    rustls::crypto::ring::default_provider()
        .secure_random
        .fill(&mut bytes)
        .map_err(|_| anyhow::anyhow!("The system random generator failed."))?;
    Ok(URL_SAFE_NO_PAD.encode(bytes))
}

pub(crate) fn constant_time_eq(left: &str, right: &str) -> bool {
    let left = left.as_bytes();
    let right = right.as_bytes();
    let mut difference = u8::from(left.len() != right.len());
    for index in 0..left.len().min(right.len()) {
        difference |= left[index] ^ right[index];
    }
    difference == 0
}

/// Decides whether a WebSocket upgrade may proceed, before any token check.
///
/// * Host: blocks DNS rebinding. Accepted are `localhost`, loopback IP
///   literals, the bound IP, any IP literal when bound to an unspecified
///   address (a rebinding attack always carries the attacker's DNS name), and
///   explicitly allowed host names. Any port.
/// * Origin: browsers always send one, so only the viewer's origin and
///   explicitly allowed origins pass. Other localhost pages are cross-site.
///   Requests without an Origin (non-browser clients) proceed and still
///   need the token.
#[derive(Debug, Clone)]
pub(crate) struct HandshakePolicy {
    bind_ip: IpAddr,
    allowed_hosts: Vec<(String, Option<u16>)>,
    allowed_origins: Vec<String>,
}

impl HandshakePolicy {
    pub(crate) fn new(
        bind: SocketAddr,
        allowed_hosts: &[String],
        allowed_origins: &[String],
        viewer_url: &str,
    ) -> anyhow::Result<Self> {
        let allowed_hosts = allowed_hosts
            .iter()
            .map(|entry| entry.trim())
            .filter(|entry| !entry.is_empty())
            .map(|entry| {
                split_host_port(entry).ok_or_else(|| {
                    anyhow::anyhow!("--allowed-host {entry:?} must be a host name or host:port.")
                })
            })
            .collect::<anyhow::Result<Vec<_>>>()?;
        let mut origins = vec![viewer_origin(viewer_url)?];
        for entry in allowed_origins
            .iter()
            .map(|entry| entry.trim())
            .filter(|entry| !entry.is_empty())
        {
            origins.push(normalize_origin(entry).ok_or_else(|| {
                anyhow::anyhow!("--allowed-origin {entry:?} must look like https://app.example.")
            })?);
        }
        Ok(Self {
            bind_ip: bind.ip(),
            allowed_hosts,
            allowed_origins: origins,
        })
    }

    /// `Err` carries a short reason for the 403 body.
    pub(crate) fn check(
        &self,
        host: Option<&str>,
        origin: Option<&str>,
    ) -> Result<(), &'static str> {
        let host = host.ok_or("missing host header")?;
        if !self.host_allowed(host) {
            return Err("host not allowed");
        }
        if let Some(origin) = origin
            && !self.origin_allowed(origin)
        {
            return Err("origin not allowed");
        }
        Ok(())
    }

    fn host_allowed(&self, header: &str) -> bool {
        let Some((host, port)) = split_host_port(header.trim()) else {
            return false;
        };
        if host == "localhost" {
            return true;
        }
        if let Ok(ip) = host.parse::<IpAddr>()
            && (ip.is_loopback() || ip == self.bind_ip || self.bind_ip.is_unspecified())
        {
            return true;
        }
        self.allowed_hosts.iter().any(|(allowed, allowed_port)| {
            *allowed == host && allowed_port.is_none_or(|expected| Some(expected) == port)
        })
    }

    fn origin_allowed(&self, origin: &str) -> bool {
        normalize_origin(origin).is_some_and(|origin| self.allowed_origins.contains(&origin))
    }
}

/// Splits an HTTP Host value (or `--allowed-host` entry) into a lowercase
/// host (IPv6 without brackets) and optional port.
fn split_host_port(value: &str) -> Option<(String, Option<u16>)> {
    let (host, port) = if let Some(rest) = value.strip_prefix('[') {
        let (host, after) = rest.split_once(']')?;
        host.parse::<Ipv6Addr>().ok()?;
        let port = match after {
            "" => None,
            _ => Some(after.strip_prefix(':')?),
        };
        (host, port)
    } else {
        match value.split_once(':') {
            Some((host, port)) => (host, Some(port)),
            None => (value, None),
        }
    };
    if host.is_empty()
        || !host
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'.' | b'-' | b':'))
    {
        return None;
    }
    let port = match port {
        Some(port) => Some(port.parse::<u16>().ok()?),
        None => None,
    };
    Some((host.to_ascii_lowercase(), port))
}

/// `scheme://host[:port]`, lowercase, default port and trailing `/` removed.
/// `None` for opaque (`null`) or malformed origins.
fn normalize_origin(origin: &str) -> Option<String> {
    let origin = origin.trim();
    let origin = origin.strip_suffix('/').unwrap_or(origin);
    let (scheme, authority) = origin.split_once("://")?;
    let scheme = scheme.to_ascii_lowercase();
    if scheme.is_empty()
        || !scheme
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'+' | b'-' | b'.'))
    {
        return None;
    }
    let (host, port) = split_host_port(authority)?;
    let port = match (scheme.as_str(), port) {
        ("http", Some(80)) | ("https", Some(443)) => None,
        (_, port) => port,
    };
    let host = if host.contains(':') {
        format!("[{host}]")
    } else {
        host
    };
    Some(match port {
        Some(port) => format!("{scheme}://{host}:{port}"),
        None => format!("{scheme}://{host}"),
    })
}

/// Validates `--viewer-url` and returns its origin.
pub(crate) fn viewer_origin(viewer_url: &str) -> anyhow::Result<String> {
    let invalid = || {
        anyhow::anyhow!(
            "--viewer-url {viewer_url:?} must be an http(s) URL without credentials or a fragment."
        )
    };
    if viewer_url.contains('#') {
        return Err(invalid());
    }
    let (scheme, rest) = viewer_url.split_once("://").ok_or_else(invalid)?;
    if !scheme.eq_ignore_ascii_case("http") && !scheme.eq_ignore_ascii_case("https") {
        return Err(invalid());
    }
    let authority = rest.split(['/', '?']).next().unwrap_or_default();
    if authority.contains('@') {
        return Err(invalid());
    }
    normalize_origin(&format!("{scheme}://{authority}")).ok_or_else(invalid)
}

/// WebSocket address a browser on this machine can dial.
pub(crate) fn browser_ws_url(bind: SocketAddr) -> String {
    let ip = match bind.ip() {
        IpAddr::V4(ip) if ip.is_unspecified() => IpAddr::V4(Ipv4Addr::LOCALHOST),
        IpAddr::V6(ip) if ip.is_unspecified() => IpAddr::V6(Ipv6Addr::LOCALHOST),
        ip => ip,
    };
    format!("ws://{}", SocketAddr::new(ip, bind.port()))
}

/// `<viewer-url>#gateway=<ws url>&gatewayToken=<token>`. A fragment never
/// reaches the static server's request logs.
pub(crate) fn viewer_launch_url(viewer_url: &str, bind: SocketAddr, token: &str) -> String {
    format!(
        "{viewer_url}#gateway={}&gatewayToken={}",
        percent_encode(&browser_ws_url(bind)),
        percent_encode(token)
    )
}

/// Percent-encodes everything but RFC 3986 unreserved characters.
fn percent_encode(value: &str) -> String {
    let mut encoded = String::with_capacity(value.len());
    for byte in value.bytes() {
        if byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'.' | b'_' | b'~') {
            encoded.push(char::from(byte));
        } else {
            encoded.push_str(&format!("%{byte:02X}"));
        }
    }
    encoded
}

/// Slows down repeated failed authentications process-wide. Tokens are long,
/// so this mostly bounds guessing of weak operator-chosen tokens and log
/// noise; a success resets the backoff.
#[derive(Default)]
pub(crate) struct AuthBackoff {
    consecutive_failures: AtomicU32,
}

impl AuthBackoff {
    /// Records a failure and returns how long to hold the connection before
    /// closing it.
    pub(crate) fn record_failure(&self) -> Duration {
        let failures = self
            .consecutive_failures
            .fetch_add(1, Ordering::Relaxed)
            .saturating_add(1);
        failure_delay(failures)
    }

    pub(crate) fn record_success(&self) {
        self.consecutive_failures.store(0, Ordering::Relaxed);
    }
}

fn failure_delay(consecutive_failures: u32) -> Duration {
    if consecutive_failures == 0 {
        return Duration::ZERO;
    }
    Duration::from_millis(250 << (consecutive_failures - 1).min(4))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn temp_dir() -> PathBuf {
        static NEXT: AtomicU32 = AtomicU32::new(0);
        let directory = std::env::temp_dir().join(format!(
            "lumina-gateway-token-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        std::fs::create_dir(&directory).unwrap();
        directory
    }

    #[cfg(unix)]
    fn write_private(path: &Path, contents: &str, mode: u32) {
        use std::os::unix::fs::PermissionsExt;
        std::fs::write(path, contents).unwrap();
        std::fs::set_permissions(path, std::fs::Permissions::from_mode(mode)).unwrap();
    }

    #[test]
    fn generated_tokens_are_long_url_safe_and_unique() {
        let tokens: std::collections::HashSet<String> =
            (0..64).map(|_| generate_access_token().unwrap()).collect();
        assert_eq!(tokens.len(), 64);
        for token in &tokens {
            assert_eq!(token.len(), 43, "256 bits as unpadded base64");
            assert!(URL_SAFE_NO_PAD.decode(token).unwrap().len() * 8 >= 128);
            assert!(
                token
                    .bytes()
                    .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'-' | b'_'))
            );
        }
    }

    #[test]
    fn no_configured_token_generates_one() {
        let resolved = resolve_access_token(TokenInputs::default()).unwrap();
        assert_eq!(resolved.source, TokenSource::Generated);
        assert_eq!(resolved.token.len(), 43);
        assert!(resolved.warnings.is_empty());
        assert!(!format!("{resolved:?}").contains(&resolved.token));
    }

    #[test]
    fn environment_wins_and_argv_always_warns() {
        let resolved = resolve_access_token(TokenInputs {
            env: Some("env-token-0123456789"),
            file: Some(Path::new("/nonexistent/should-not-be-read")),
            argv: Some("argv-token-0123456789"),
        })
        .unwrap();
        assert_eq!(resolved.token, "env-token-0123456789");
        assert_eq!(resolved.source, TokenSource::Environment);
        assert!(resolved.warnings.iter().any(|w| w == ARGV_TOKEN_WARNING));
        assert!(
            resolved
                .warnings
                .iter()
                .any(|w| w.contains("takes priority"))
        );
    }

    #[test]
    fn argv_token_still_works_with_a_ps_warning() {
        let resolved = resolve_access_token(TokenInputs {
            argv: Some("argv-token-0123456789"),
            ..Default::default()
        })
        .unwrap();
        assert_eq!(resolved.token, "argv-token-0123456789");
        assert_eq!(resolved.source, TokenSource::CommandLine);
        assert_eq!(resolved.warnings, [ARGV_TOKEN_WARNING]);
        assert!(
            resolve_access_token(TokenInputs {
                argv: Some(" "),
                ..Default::default()
            })
            .is_err()
        );
    }

    #[test]
    fn empty_environment_is_ignored_and_short_tokens_warn() {
        let resolved = resolve_access_token(TokenInputs {
            env: Some(""),
            ..Default::default()
        })
        .unwrap();
        assert_eq!(resolved.source, TokenSource::Generated);
        assert!(resolved.warnings[0].contains("empty"));
        let short = resolve_access_token(TokenInputs {
            env: Some("short"),
            ..Default::default()
        })
        .unwrap();
        assert!(short.warnings.iter().any(|w| w.contains("shorter")));
    }

    #[cfg(unix)]
    #[test]
    fn token_file_is_trimmed_and_must_be_private_regular_and_non_empty() {
        use std::os::unix::fs::{PermissionsExt, symlink};
        let directory = temp_dir();
        let path = directory.join("token");
        write_private(&path, "  file-token-0123456789\n", 0o600);
        let resolved = resolve_access_token(TokenInputs {
            file: Some(&path),
            argv: Some("argv-token-0123456789"),
            ..Default::default()
        })
        .unwrap();
        assert_eq!(resolved.token, "file-token-0123456789");
        assert_eq!(resolved.source, TokenSource::File(path.clone()));
        assert!(resolved.warnings.iter().any(|w| w == ARGV_TOKEN_WARNING));

        for mode in [0o640, 0o604, 0o660, 0o644] {
            std::fs::set_permissions(&path, std::fs::Permissions::from_mode(mode)).unwrap();
            let error = resolve_access_token(TokenInputs {
                file: Some(&path),
                ..Default::default()
            })
            .unwrap_err();
            assert!(error.to_string().contains("chmod 600"), "mode {mode:o}");
        }

        write_private(&path, " \n\t", 0o600);
        assert!(
            resolve_access_token(TokenInputs {
                file: Some(&path),
                ..Default::default()
            })
            .is_err()
        );

        write_private(&path, "file-token-0123456789", 0o600);
        let link = directory.join("link");
        symlink(&path, &link).unwrap();
        assert!(
            resolve_access_token(TokenInputs {
                file: Some(&link),
                ..Default::default()
            })
            .is_err()
        );
        assert!(
            resolve_access_token(TokenInputs {
                file: Some(&directory),
                ..Default::default()
            })
            .is_err()
        );
        std::fs::remove_dir_all(directory).unwrap();
    }

    #[cfg(unix)]
    #[test]
    fn token_file_owned_by_another_user_is_refused() {
        let me = rustix::process::geteuid().as_raw();
        let path = Path::new("token");
        assert!(check_token_file_owner(path, me, me).is_ok());
        let error = check_token_file_owner(path, me.wrapping_add(1), me).unwrap_err();
        assert!(error.to_string().contains("owned by uid"), "{error}");
        assert!(check_token_file_owner(path, 0, 1000).is_err());
    }

    #[test]
    fn missing_token_file_receives_a_generated_private_token() {
        let directory = temp_dir();
        let path = directory.join("token");
        let generated = resolve_access_token(TokenInputs {
            file: Some(&path),
            ..Default::default()
        })
        .unwrap();
        assert_eq!(generated.source, TokenSource::GeneratedFile(path.clone()));
        assert_eq!(
            std::fs::read_to_string(&path).unwrap(),
            format!("{}\n", generated.token)
        );
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(&path).unwrap().permissions().mode();
            assert_eq!(mode & 0o777, 0o600);
        }
        let reused = resolve_access_token(TokenInputs {
            file: Some(&path),
            ..Default::default()
        })
        .unwrap();
        assert_eq!(reused.token, generated.token);
        assert_eq!(reused.source, TokenSource::File(path.clone()));
        std::fs::remove_dir_all(directory).unwrap();
    }

    #[test]
    fn token_comparison_is_exact() {
        assert!(constant_time_eq("abc", "abc"));
        assert!(!constant_time_eq("abc", "abd"));
        assert!(!constant_time_eq("abc", "abcd"));
        assert!(!constant_time_eq("", "a"));
    }

    fn policy(bind: &str, hosts: &[&str], origins: &[&str]) -> HandshakePolicy {
        HandshakePolicy::new(
            bind.parse().unwrap(),
            &hosts.iter().map(|s| s.to_string()).collect::<Vec<_>>(),
            &origins.iter().map(|s| s.to_string()).collect::<Vec<_>>(),
            "http://127.0.0.1:8080/",
        )
        .unwrap()
    }

    #[test]
    fn host_header_blocks_dns_rebinding() {
        let loopback = policy("127.0.0.1:8090", &[], &[]);
        let lan = policy("192.168.1.5:8090", &["gateway.lan"], &[]);
        let any = policy("0.0.0.0:8090", &["Gateway.LAN:8090"], &[]);
        let cases: &[(&HandshakePolicy, Option<&str>, bool)] = &[
            (&loopback, Some("127.0.0.1:8090"), true),
            (&loopback, Some("localhost:8090"), true),
            (&loopback, Some("LOCALHOST:8090"), true),
            (&loopback, Some("localhost"), true),
            (&loopback, Some("[::1]:8090"), true),
            (&loopback, Some("[::1]"), true),
            (&loopback, Some("127.0.0.2:8090"), true),
            (&loopback, Some("evil.example:8090"), false),
            (&loopback, Some("evil.example"), false),
            (&loopback, Some("localhost.evil.example:8090"), false),
            (&loopback, Some("127.0.0.1.evil.example"), false),
            (&loopback, Some("evil@127.0.0.1:8090"), false),
            (&loopback, Some("192.168.1.5:8090"), false),
            (&loopback, Some("127.0.0.1:notaport"), false),
            (&loopback, Some("::1"), false),
            (&loopback, Some(""), false),
            (&loopback, None, false),
            (&lan, Some("192.168.1.5:8090"), true),
            (&lan, Some("gateway.lan:9999"), true),
            (&lan, Some("GATEWAY.lan"), true),
            (&lan, Some("10.0.0.7:8090"), false),
            (&lan, Some("gateway.lan.evil.example"), false),
            (&any, Some("10.0.0.7:8090"), true),
            (&any, Some("gateway.lan:8090"), true),
            (&any, Some("gateway.lan:8091"), false),
            (&any, Some("evil.example:8090"), false),
        ];
        for (policy, host, expected) in cases {
            assert_eq!(
                policy.check(*host, None).is_ok(),
                *expected,
                "host {host:?} for bind {}",
                policy.bind_ip
            );
        }
        assert_eq!(loopback.check(None, None), Err("missing host header"));
        assert_eq!(
            loopback.check(Some("evil.example:8090"), None),
            Err("host not allowed")
        );
    }

    #[test]
    fn only_the_viewer_and_configured_origins_may_open_the_gateway() {
        let policy = policy(
            "127.0.0.1:8090",
            &[],
            &["https://app.lumina.example/", "chrome-extension://abcdef"],
        );
        let host = Some("127.0.0.1:8090");
        let cases: &[(Option<&str>, bool)] = &[
            (None, true),
            (Some("http://127.0.0.1:8080"), true),
            (Some("HTTP://127.0.0.1:8080"), true),
            (Some("https://app.lumina.example"), true),
            (Some("https://app.lumina.example:443"), true),
            (Some("chrome-extension://abcdef"), true),
            (Some("http://localhost:3000"), false),
            (Some("http://localhost:8080"), false),
            (Some("http://127.0.0.1:3000"), false),
            (Some("https://127.0.0.1:8080"), false),
            (Some("http://[::1]:8080"), false),
            (Some("https://localhost.evil.example"), false),
            (Some("https://app.lumina.example.evil"), false),
            (Some("http://app.lumina.example"), false),
            (Some("null"), false),
            (Some(""), false),
        ];
        for (origin, expected) in cases {
            assert_eq!(
                policy.check(host, *origin).is_ok(),
                *expected,
                "origin {origin:?}"
            );
        }
        assert_eq!(
            policy.check(host, Some("http://localhost:3000")),
            Err("origin not allowed")
        );
    }

    #[test]
    fn viewer_url_must_be_plain_http_and_defines_the_origin() {
        assert_eq!(
            viewer_origin("http://127.0.0.1:8080/").unwrap(),
            "http://127.0.0.1:8080"
        );
        assert_eq!(
            viewer_origin("https://Viewer.Example:443/app/?x=1").unwrap(),
            "https://viewer.example"
        );
        assert_eq!(
            viewer_origin("http://[::1]:8080").unwrap(),
            "http://[::1]:8080"
        );
        for invalid in [
            "127.0.0.1:8080",
            "ftp://127.0.0.1/",
            "http://user:pw@127.0.0.1/",
            "http://127.0.0.1:8080/#gateway=x",
            "http:///path",
        ] {
            assert!(viewer_origin(invalid).is_err(), "{invalid}");
        }
        assert!(
            HandshakePolicy::new(
                "127.0.0.1:8090".parse().unwrap(),
                &["bad/host".into()],
                &[],
                "http://127.0.0.1:8080/"
            )
            .is_err()
        );
        assert!(
            HandshakePolicy::new(
                "127.0.0.1:8090".parse().unwrap(),
                &[],
                &["not an origin".into()],
                "http://127.0.0.1:8080/"
            )
            .is_err()
        );
    }

    #[test]
    fn launch_url_carries_gateway_and_token_in_the_fragment() {
        let url = viewer_launch_url(
            "http://127.0.0.1:8080/",
            "127.0.0.1:8090".parse().unwrap(),
            "abc_DEF-123",
        );
        assert_eq!(
            url,
            "http://127.0.0.1:8080/#gateway=ws%3A%2F%2F127.0.0.1%3A8090&gatewayToken=abc_DEF-123"
        );
        let url = viewer_launch_url(
            "http://127.0.0.1:8080/",
            "0.0.0.0:8090".parse().unwrap(),
            "a+b/c=&d e",
        );
        assert_eq!(
            url,
            "http://127.0.0.1:8080/#gateway=ws%3A%2F%2F127.0.0.1%3A8090&gatewayToken=a%2Bb%2Fc%3D%26d%20e"
        );
        assert_eq!(
            browser_ws_url("[::]:8090".parse().unwrap()),
            "ws://[::1]:8090"
        );
        assert_eq!(
            browser_ws_url("[fe80::1]:8090".parse().unwrap()),
            "ws://[fe80::1]:8090"
        );
        assert_eq!(
            browser_ws_url("192.168.1.5:9000".parse().unwrap()),
            "ws://192.168.1.5:9000"
        );
    }

    #[test]
    fn failed_authentication_backs_off_until_a_success() {
        assert_eq!(failure_delay(0), Duration::ZERO);
        assert_eq!(failure_delay(1), Duration::from_millis(250));
        assert_eq!(failure_delay(2), Duration::from_millis(500));
        assert_eq!(failure_delay(5), Duration::from_secs(4));
        assert_eq!(failure_delay(u32::MAX), Duration::from_secs(4));
        let backoff = AuthBackoff::default();
        assert_eq!(backoff.record_failure(), Duration::from_millis(250));
        assert_eq!(backoff.record_failure(), Duration::from_millis(500));
        backoff.record_success();
        assert_eq!(backoff.record_failure(), Duration::from_millis(250));
    }
}
