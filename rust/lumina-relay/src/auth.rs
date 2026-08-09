//! Password hashing and ID generation.

use base64::Engine;
use rand::RngExt;

pub fn hash_password(plain: &str) -> String {
    let salt: [u8; 16] = rand::rng().random();
    let log_n = scrypt_log_n();
    // Params are fixed constants known to be valid for the scrypt crate; panic
    // rather than fall back to storing plaintext if construction ever fails.
    let params =
        scrypt::Params::new(log_n, 8, 1, 32).unwrap_or_else(|_| scrypt::Params::recommended());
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
    let Ok(params) = scrypt::Params::new(log_n, 8, 1, 32) else {
        return false;
    };
    let mut actual = vec![0u8; expected.len()];
    if scrypt::scrypt(plain.as_bytes(), &salt, &params, &mut actual).is_err() {
        return false;
    }
    constant_time_eq(&actual, &expected)
}

fn minimum_scrypt_log_n() -> u8 {
    if cfg!(debug_assertions) {
        8
    } else {
        14
    }
}

fn scrypt_log_n() -> u8 {
    #[cfg(debug_assertions)]
    if let Ok(value) = std::env::var("LUMINA_TEST_SCRYPT_LOG_N") {
        if let Ok(value) = value.parse::<u8>() {
            if (minimum_scrypt_log_n()..=14).contains(&value) {
                return value;
            }
        }
    }
    14
}

/// Hash a password without occupying an async request worker. Scrypt is
/// intentionally CPU- and memory-expensive; running it directly inside an
/// Axum handler can stall unrelated health, signaling, and session requests.
pub async fn hash_password_off_thread(plain: String) -> Option<String> {
    tokio::task::spawn_blocking(move || hash_password(&plain))
        .await
        .ok()
}

/// Verify a password on Tokio's blocking pool for the same reason as
/// [`hash_password_off_thread`]. A failed worker is treated as authentication
/// failure rather than allowing a request through.
pub async fn verify_password_off_thread(plain: String, stored: String) -> bool {
    tokio::task::spawn_blocking(move || verify_password(&plain, &stored))
        .await
        .unwrap_or(false)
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
const TOTP_STEP_SEC: u64 = 30;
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
    for ch in input.chars() {
        if ch == '=' {
            continue;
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
    use crate::util::constant_time_eq;
    let counter = time_sec / TOTP_STEP_SEC;
    let supplied = code.trim();
    let mut matched = false;
    // All three candidates are evaluated unconditionally (no early return) so the
    // response time is independent of which step matched.
    for delta in [-1_i64, 0, 1] {
        let step = counter.saturating_add_signed(delta);
        if let Some(value) = totp_raw(secret_base32, step) {
            let expected = format!("{value:0width$}", width = TOTP_DIGITS as usize);
            matched |= constant_time_eq(supplied.as_bytes(), expected.as_bytes());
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
