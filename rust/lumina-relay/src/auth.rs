//! Password hashing and ID generation.

use std::sync::{Arc, LazyLock};
use std::time::Duration;

use base64::Engine;
use rand::RngExt;
use tokio::sync::Semaphore;

pub fn hash_password(plain: &str) -> String {
    let salt: [u8; 16] = rand::rng().random();
    let log_n = scrypt_log_n();
    // Params are fixed constants known to be valid for the scrypt crate; panic
    // rather than fall back to storing plaintext if construction ever fails.
    let params = scrypt::Params::new(log_n, 8, 1).unwrap_or(scrypt::Params::RECOMMENDED);
    let mut derived = [0u8; 32];
    scrypt::scrypt(plain.as_bytes(), &salt, &params, &mut derived)
        .expect("scrypt with recommended params must succeed");
    let salt_b64 = base64::engine::general_purpose::STANDARD.encode(salt);
    let digest_b64 = base64::engine::general_purpose::STANDARD.encode(derived);
    format!("scrypt${log_n}${salt_b64}${digest_b64}")
}

pub fn verify_password(plain: &str, stored: &str) -> bool {
    use crate::util::constant_time_eq;

    let Some(rest) = stored.strip_prefix("scrypt$") else {
        // Reject legacy plaintext / bare-password storage. Only scrypt$ is valid.
        return false;
    };
    let mut parts = rest.splitn(3, '$');
    let (Some(log_n), Some(salt_b64), Some(digest_b64)) =
        (parts.next(), parts.next(), parts.next())
    else {
        return false;
    };
    let Ok(log_n) = log_n.parse::<u8>() else {
        return false;
    };
    if !(minimum_scrypt_log_n()..=14).contains(&log_n) {
        return false;
    }
    let Ok(salt) = base64::engine::general_purpose::STANDARD.decode(salt_b64) else {
        return false;
    };
    let Ok(expected) = base64::engine::general_purpose::STANDARD.decode(digest_b64) else {
        return false;
    };
    if !(16..=64).contains(&salt.len()) || expected.len() != 32 {
        return false;
    }
    let Ok(params) = scrypt::Params::new(log_n, 8, 1) else {
        return false;
    };
    let mut actual = vec![0u8; expected.len()];
    if scrypt::scrypt(plain.as_bytes(), &salt, &params, &mut actual).is_err() {
        return false;
    }
    constant_time_eq(&actual, &expected)
}

fn minimum_scrypt_log_n() -> u8 {
    if cfg!(debug_assertions) { 8 } else { 14 }
}

fn scrypt_log_n() -> u8 {
    #[cfg(debug_assertions)]
    if let Ok(value) = std::env::var("LUMINA_TEST_SCRYPT_LOG_N")
        && let Ok(value) = value.parse::<u8>()
        && (minimum_scrypt_log_n()..=14).contains(&value)
    {
        return value;
    }
    14
}

/// Failure to schedule password work.
#[derive(Debug, PartialEq, Eq)]
pub enum PasswordWorkError {
    /// Every password slot stayed busy for the whole queue timeout. Callers
    /// answer 503 so a flood of password attempts degrades into fast refusals
    /// instead of unbounded memory use.
    Busy,
    /// The blocking worker panicked or was cancelled (answer 500).
    WorkerFailed,
}

impl std::fmt::Display for PasswordWorkError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Busy => f.write_str("password verification capacity exhausted"),
            Self::WorkerFailed => f.write_str("password worker failed"),
        }
    }
}

/// Global cap on concurrent scrypt computations.
///
/// Each hash/verify allocates ~16 MiB (N = 2^14, r = 8) and saturates a core.
/// Without a cap, Tokio's 512-thread blocking pool would let concurrent login
/// attempts consume ~8 GiB. The gate admits `available_parallelism()` jobs at
/// once; further jobs wait up to `queue_timeout` asynchronously (holding no
/// thread and no memory) and are then refused as [`PasswordWorkError::Busy`].
pub struct PasswordGate {
    slots: Arc<Semaphore>,
    queue_timeout: Duration,
}

impl PasswordGate {
    pub fn new(parallelism: usize, queue_timeout: Duration) -> Self {
        Self {
            slots: Arc::new(Semaphore::new(parallelism.max(1))),
            queue_timeout,
        }
    }

    /// Process-wide gate used by the relay handlers.
    pub fn global() -> &'static PasswordGate {
        static GATE: LazyLock<PasswordGate> = LazyLock::new(|| {
            let cores = std::thread::available_parallelism()
                .map(std::num::NonZeroUsize::get)
                .unwrap_or(2);
            PasswordGate::new(cores.clamp(1, 16), Duration::from_secs(5))
        });
        &GATE
    }

    /// Run `work` on the blocking pool once a slot is free.
    pub async fn run<T: Send + 'static>(
        &self,
        work: impl FnOnce() -> T + Send + 'static,
    ) -> Result<T, PasswordWorkError> {
        let slot =
            tokio::time::timeout(self.queue_timeout, Arc::clone(&self.slots).acquire_owned())
                .await
                .map_err(|_| PasswordWorkError::Busy)?
                .map_err(|_| PasswordWorkError::Busy)?;
        tokio::task::spawn_blocking(move || {
            let _slot = slot;
            work()
        })
        .await
        .map_err(|_| PasswordWorkError::WorkerFailed)
    }

    /// Slots currently free (diagnostics/tests).
    pub fn available(&self) -> usize {
        self.slots.available_permits()
    }
}

/// Hash a password without occupying an async request worker (scrypt is
/// intentionally CPU- and memory-expensive), bounded by the global
/// [`PasswordGate`].
pub async fn hash_password_off_thread(plain: String) -> Result<String, PasswordWorkError> {
    PasswordGate::global()
        .run(move || hash_password(&plain))
        .await
}

/// Verify a password on the blocking pool, bounded by the global
/// [`PasswordGate`]. A scheduling failure is an error, never "verified".
pub async fn verify_password_off_thread(
    plain: String,
    stored: String,
) -> Result<bool, PasswordWorkError> {
    PasswordGate::global()
        .run(move || verify_password(&plain, &stored))
        .await
}

/// Generate a fresh 9-digit device id that does not already exist. Uniqueness
/// is decided by the caller-supplied `exists` predicate, typically backed by
/// the registry store so ids are unique across persistence, not just in memory.
pub fn generate_device_id(exists: impl Fn(&str) -> bool) -> String {
    let mut rng = rand::rng();
    loop {
        let id: String = (0..9)
            .map(|_| char::from(b'0' + rng.random_range(0..10)))
            .collect();
        if !exists(&id) {
            return id;
        }
    }
}

pub fn generate_password() -> String {
    const ALPHABET: &[u8] = b"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    let mut rng = rand::rng();
    (0..12)
        .map(|_| ALPHABET[rng.random_range(0..ALPHABET.len())] as char)
        .collect()
}

pub fn generate_support_code(exists: impl Fn(&str) -> bool) -> String {
    let mut rng = rand::rng();
    loop {
        let code: String = (0..6)
            .map(|_| char::from(b'0' + rng.random_range(0..10)))
            .collect();
        if !exists(&code) {
            return code;
        }
    }
}

// --- TOTP (RFC 6238) -------------------------------------------------------
//
// Time-based one-time passwords for relay 2FA. Implemented directly on
// `ring::hmac` (HMAC-SHA1, as mandated by RFC 4226/6238) plus a self-contained
// RFC 4648 base32 codec — authenticator apps consume the shared secret in
// base32 inside `otpauth://` provisioning URLs, so no extra dependency is added.

/// RFC 4648 base32 alphabet (no padding) — what authenticator apps expect.
const BASE32_ALPHABET: &[u8; 32] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
/// TOTP time step in seconds (RFC 6238 default).
pub const TOTP_STEP_SEC: u64 = 30;
/// TOTP code length in decimal digits (RFC 6238 default).
const TOTP_DIGITS: u32 = 6;
/// Length of a generated secret in bytes (160 bits, RFC 6238 §4 recommendation).
const TOTP_SECRET_BYTES: usize = 20;

/// Encode bytes as unpadded RFC 4648 base32.
pub fn base32_encode(input: &[u8]) -> String {
    let mut out = String::with_capacity(input.len() * 8 / 5 + 1);
    let mut buffer: u64 = 0;
    let mut bits: u32 = 0;
    for &byte in input {
        buffer = (buffer << 8) | byte as u64;
        bits += 8;
        while bits >= 5 {
            bits -= 5;
            out.push(BASE32_ALPHABET[((buffer >> bits) & 0x1f) as usize] as char);
        }
    }
    if bits > 0 {
        out.push(BASE32_ALPHABET[((buffer << (5 - bits)) & 0x1f) as usize] as char);
    }
    out
}

/// Decode an RFC 4648 base32 string (padded or unpadded, case-insensitive).
/// Returns `None` on any character outside the alphabet.
pub fn base32_decode(input: &str) -> Option<Vec<u8>> {
    let mut out = Vec::with_capacity(input.len() * 5 / 8 + 1);
    let mut buffer: u64 = 0;
    let mut bits: u32 = 0;
    let mut seen_padding = false;
    for ch in input.chars() {
        if ch == '=' {
            seen_padding = true;
            continue;
        }
        if seen_padding {
            return None;
        }
        let value = match ch {
            'A'..='Z' => (ch as u32) - (b'A' as u32),
            'a'..='z' => (ch as u32) - (b'a' as u32),
            '2'..='7' => 26 + (ch as u32) - (b'2' as u32),
            _ => return None,
        };
        buffer = (buffer << 5) | value as u64;
        bits += 5;
        if bits >= 8 {
            bits -= 8;
            out.push(((buffer >> bits) & 0xff) as u8);
        }
    }
    Some(out)
}

/// Compute the raw (un-padded) RFC 6238 TOTP value for a given step `counter`,
/// keyed by the decoded base32 `secret`. `None` if the secret is not valid base32
/// or decodes to empty bytes.
fn totp_raw(secret_base32: &str, counter: u64) -> Option<u32> {
    let key_bytes = base32_decode(secret_base32)?;
    if key_bytes.is_empty() {
        return None;
    }
    // HMAC-SHA1 — required by RFC 4226 HOTP which RFC 6238 builds on.
    let key = ring::hmac::Key::new(ring::hmac::HMAC_SHA1_FOR_LEGACY_USE_ONLY, &key_bytes);
    let tag = ring::hmac::sign(&key, &counter.to_be_bytes());
    let digest: &[u8] = tag.as_ref();
    // Dynamic truncation (RFC 4226 §5.3): offset from the low nibble of the last
    // byte; SHA-1 digest is 20 bytes so offset+3 stays in bounds (≤19).
    let offset = (digest[digest.len() - 1] & 0x0f) as usize;
    let truncated = u32::from_be_bytes([
        digest[offset] & 0x7f,
        digest[offset + 1],
        digest[offset + 2],
        digest[offset + 3],
    ]);
    Some(truncated % 10u32.pow(TOTP_DIGITS))
}

/// Compute the 6-digit TOTP string for `secret` at `time_sec` (epoch seconds).
/// The relay only *verifies* codes (it never generates them for users — that is
/// the authenticator app's job). This helper exists for tests and is not gated
/// to `cfg(test)` because the integration tests in `tests/` build the lib
/// without it.
pub fn totp_code(secret_base32: &str, time_sec: u64) -> Option<String> {
    let value = totp_raw(secret_base32, time_sec / TOTP_STEP_SEC)?;
    Some(format!("{value:0width$}", width = TOTP_DIGITS as usize))
}

/// Verify a user-supplied 6-digit code against the stored base32 secret.
/// Accepts ±1 step (±30s) of clock skew. Digit comparison is constant-time so a
/// wrong code leaks nothing about how close it was.
pub fn verify_totp(secret_base32: &str, code: &str, time_sec: u64) -> bool {
    verify_totp_step(secret_base32, code, time_sec).is_some()
}

/// [`verify_totp`] that also returns the time step the code matched, so a
/// caller can refuse a code that was already used.
pub fn verify_totp_step(secret_base32: &str, code: &str, time_sec: u64) -> Option<u64> {
    use crate::util::constant_time_eq;
    let counter = time_sec / TOTP_STEP_SEC;
    let supplied = code.trim();
    let mut matched = None;
    // All three candidates are evaluated unconditionally (no early return) so the
    // response time is independent of which step matched.
    for delta in [-1_i64, 0, 1] {
        let step = counter.saturating_add_signed(delta);
        if let Some(value) = totp_raw(secret_base32, step) {
            let expected = format!("{value:0width$}", width = TOTP_DIGITS as usize);
            if constant_time_eq(supplied.as_bytes(), expected.as_bytes()) {
                matched = Some(step);
            }
        }
    }
    matched
}

/// Generate a fresh TOTP shared secret: 20 random bytes, base32-encoded.
pub fn generate_totp_secret() -> String {
    let mut rng = rand::rng();
    let mut bytes = [0u8; TOTP_SECRET_BYTES];
    for slot in &mut bytes {
        *slot = rng.random_range(0u16..256) as u8;
    }
    base32_encode(&bytes)
}

/// Percent-encode for a URL component (RFC 3986 unreserved set passes through).
/// Used to build `otpauth://` labels/issuers from device-derived names.
fn percent_encode(input: &str) -> String {
    const HEX: &[u8; 16] = b"0123456789ABCDEF";
    let mut out = String::with_capacity(input.len());
    for &b in input.as_bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'.' | b'_' | b'~') {
            out.push(b as char);
        } else {
            out.push('%');
            out.push(HEX[(b >> 4) as usize] as char);
            out.push(HEX[(b & 0x0f) as usize] as char);
        }
    }
    out
}

/// Build a QR-compatible `otpauth://totp/...` provisioning URL (the format Google
/// Authenticator, 1Password, Aegis, etc. scan from a QR code).
pub fn totp_provisioning_url(secret_base32: &str, issuer: &str, account: &str) -> String {
    // Label is "Issuer:account" per the otpauth Key URI spec.
    let label = format!("{issuer}:{account}");
    format!(
        "otpauth://totp/{label}?secret={secret}&issuer={issuer}&algorithm=SHA1&digits={digits}&period={step}",
        label = percent_encode(&label),
        secret = secret_base32,
        issuer = percent_encode(issuer),
        digits = TOTP_DIGITS,
        step = TOTP_STEP_SEC,
    )
}

#[cfg(test)]
mod password_gate_tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering::SeqCst};

    #[tokio::test]
    async fn saturated_gate_refuses_instead_of_queueing_forever() {
        let gate = PasswordGate::new(1, Duration::from_millis(50));
        let held = Arc::clone(&gate.slots).acquire_owned().await.unwrap();
        assert_eq!(gate.available(), 0);
        assert_eq!(gate.run(|| 1).await, Err(PasswordWorkError::Busy));
        drop(held);
        assert_eq!(gate.run(|| 7).await, Ok(7));
    }

    #[tokio::test(flavor = "multi_thread", worker_threads = 4)]
    async fn gate_never_runs_more_jobs_than_its_parallelism() {
        let gate = Arc::new(PasswordGate::new(2, Duration::from_secs(10)));
        let running = Arc::new(AtomicUsize::new(0));
        let peak = Arc::new(AtomicUsize::new(0));
        let jobs: Vec<_> = (0..8)
            .map(|_| {
                let gate = Arc::clone(&gate);
                let running = Arc::clone(&running);
                let peak = Arc::clone(&peak);
                tokio::spawn(async move {
                    gate.run(move || {
                        let now = running.fetch_add(1, SeqCst) + 1;
                        peak.fetch_max(now, SeqCst);
                        std::thread::sleep(Duration::from_millis(20));
                        running.fetch_sub(1, SeqCst);
                    })
                    .await
                })
            })
            .collect();
        for job in jobs {
            job.await.unwrap().unwrap();
        }
        assert!(peak.load(SeqCst) <= 2, "peak {}", peak.load(SeqCst));
        assert_eq!(gate.available(), 2);
    }
}

#[cfg(test)]
mod hardening_tests {
    use super::*;
    fn stored_with(salt: &[u8], digest: &[u8]) -> String {
        format!(
            "scrypt$14${}${}",
            base64::engine::general_purpose::STANDARD.encode(salt),
            base64::engine::general_purpose::STANDARD.encode(digest)
        )
    }

    #[test]
    fn verify_password_rejects_invalid_salt_and_digest_lengths_before_scrypt() {
        for (salt, digest) in [
            (&[][..], &[0u8; 32][..]),
            (&[0u8; 15][..], &[0u8; 32][..]),
            (&[0u8; 65][..], &[0u8; 32][..]),
            (&[0u8; 16][..], &[][..]),
            (&[0u8; 16][..], &[0u8; 31][..]),
            (&[0u8; 16][..], &[0u8; 33][..]),
        ] {
            assert!(!verify_password("password", &stored_with(salt, digest)));
        }
    }

    #[test]
    fn base32_rejects_padding_before_the_end() {
        assert!(base32_decode("AB=CDEF").is_none());
        assert!(base32_decode("ABCD====").is_some());
        assert!(base32_decode("AB====CD").is_none());
    }
}
