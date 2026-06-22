//! Password hashing and ID generation.

use std::collections::HashMap;

use base64::Engine;
use rand::RngExt;

use crate::state::DeviceRecord;

pub(crate) fn hash_password(plain: &str) -> String {
    let salt: [u8; 16] = rand::rng().random();
    let params = scrypt::Params::new(14, 8, 1, 32)
        .unwrap_or_else(|_| scrypt::Params::recommended());
    let mut derived = [0u8; 32];
    if scrypt::scrypt(plain.as_bytes(), &salt, &params, &mut derived).is_err() {
        // Fallback: still produce a deterministic-looking marker (should not happen with valid params)
        return format!("plain${}", plain);
    }
    let salt_b64 = base64::engine::general_purpose::STANDARD.encode(salt);
    let digest_b64 = base64::engine::general_purpose::STANDARD.encode(derived);
    format!("scrypt${salt_b64}${digest_b64}")
}

pub(crate) fn verify_password(plain: &str, stored: &str) -> bool {
    if let Some(rest) = stored.strip_prefix("scrypt$") {
        let mut parts = rest.splitn(2, '$');
        let (Some(salt_b64), Some(digest_b64)) = (parts.next(), parts.next()) else {
            return false;
        };
        let Ok(salt) = base64::engine::general_purpose::STANDARD.decode(salt_b64) else {
            return false;
        };
        let Ok(expected) = base64::engine::general_purpose::STANDARD.decode(digest_b64) else {
            return false;
        };
        let Ok(params) = scrypt::Params::new(14, 8, 1, 32) else {
            return false;
        };
        let mut actual = vec![0u8; expected.len()];
        if scrypt::scrypt(plain.as_bytes(), &salt, &params, &mut actual).is_err() {
            return false;
        }
        return actual == expected;
    }
    if let Some(rest) = stored.strip_prefix("plain$") {
        return plain == rest;
    }
    plain == stored
}

pub(crate) fn generate_device_id(devices: &HashMap<String, DeviceRecord>) -> String {
    let mut rng = rand::rng();
    loop {
        let id: String = (0..9)
            .map(|_| char::from(b'0' + rng.random_range(0..10)))
            .collect();
        if !devices.contains_key(&id) {
            return id;
        }
    }
}

pub(crate) fn generate_password() -> String {
    const ALPHABET: &[u8] = b"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    let mut rng = rand::rng();
    (0..12)
        .map(|_| ALPHABET[rng.random_range(0..ALPHABET.len())] as char)
        .collect()
}

pub(crate) fn generate_support_code(existing: &HashMap<String, (String, String, f64)>) -> String {
    let mut rng = rand::rng();
    loop {
        let code: String = (0..6)
            .map(|_| char::from(b'0' + rng.random_range(0..10)))
            .collect();
        if !existing.contains_key(&code) {
            return code;
        }
    }
}
