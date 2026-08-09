use std::io::{Read, Write};

use des::cipher::{BlockEncrypt, KeyInit};
use des::Des;
use generic_array::GenericArray;

use lumina_core::error::{LuminaError, Result};

use crate::protocol::{read_u32_be, write_u32_be};

pub const SECURITY_ARD: u8 = 30;

/// Fixed 128-bit prime used by macOS Screen Sharing / ARD.
const DH_PRIME: [u8; 16] = [
    0xd4, 0x1c, 0xb4, 0x0e, 0x93, 0xbd, 0x0e, 0xb8, 0x46, 0xec, 0x9e, 0x59, 0x09, 0x70, 0x8d, 0x31,
];

/// macOS Screen Sharing / Apple Remote Desktop authentication (RFB security type 30).
pub fn authenticate_ard(
    stream: &mut (impl Read + Write),
    username: &str,
    password: &str,
) -> Result<()> {
    let mut status = [0u8; 4];
    stream
        .read_exact(&mut status)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    if read_u32_be(&status, 0) != 0 {
        return Err(LuminaError::Other("ARD security rejected".into()));
    }

    let generator: u32 = 2;
    let key_length: u32 = 128;
    let key_bytes = key_length as usize / 8;

    let mut client_private = [0u8; 16];
    getrandom::getrandom(&mut client_private)
        .map_err(|error| LuminaError::Crypto(error.to_string()))?;
    let client_public = mod_pow_u128(bytes_to_be_u128(&client_private), generator as u128);

    let mut request = Vec::with_capacity(8 + key_bytes);
    write_u32_be(&mut request, generator);
    write_u32_be(&mut request, key_length);
    request.extend_from_slice(&u128_to_be_bytes(client_public)[16 - key_bytes..]);
    stream
        .write_all(&request)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;

    let mut server_public_bytes = vec![0u8; key_bytes];
    stream
        .read_exact(&mut server_public_bytes)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    let mut padded = [0u8; 16];
    padded[16 - key_bytes..].copy_from_slice(&server_public_bytes);
    let server_public = bytes_to_be_u128(&padded);

    let shared = mod_pow_u128(bytes_to_be_u128(&client_private), server_public);
    let session_key = md5_session_key(shared);

    send_encrypted_credential(stream, username, &session_key)?;
    send_encrypted_credential(stream, password, &session_key)?;

    let mut result = [0u8; 4];
    stream
        .read_exact(&mut result)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    if read_u32_be(&result, 0) != 0 {
        let reason = read_ard_reason(stream)?;
        return Err(LuminaError::Other(format!(
            "ARD authentication failed: {reason}"
        )));
    }
    Ok(())
}

fn send_encrypted_credential(
    stream: &mut impl Write,
    value: &str,
    session_key: &[u8; 8],
) -> Result<()> {
    let mut payload = value.as_bytes().to_vec();
    while !payload.len().is_multiple_of(8) {
        payload.push(0);
    }
    let mut encrypted = Vec::with_capacity(payload.len());
    let cipher =
        Des::new_from_slice(session_key).map_err(|error| LuminaError::Crypto(error.to_string()))?;
    for chunk in payload.chunks(8) {
        let mut block = GenericArray::clone_from_slice(chunk);
        cipher.encrypt_block(&mut block);
        encrypted.extend_from_slice(block.as_slice());
    }
    let mut msg = Vec::with_capacity(4 + encrypted.len());
    write_u32_be(&mut msg, encrypted.len() as u32);
    msg.extend_from_slice(&encrypted);
    stream
        .write_all(&msg)
        .map_err(|error| LuminaError::Transport(error.to_string()))
}

fn read_ard_reason(stream: &mut impl Read) -> Result<String> {
    let mut len_buf = [0u8; 4];
    stream
        .read_exact(&mut len_buf)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    let length = read_u32_be(&len_buf, 0) as usize;
    if length == 0 {
        return Ok("unknown".to_string());
    }
    let mut bytes = vec![0u8; length];
    stream
        .read_exact(&mut bytes)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    Ok(String::from_utf8_lossy(&bytes).to_string())
}

fn md5_session_key(shared: u128) -> [u8; 8] {
    let bytes = u128_to_be_bytes(shared);
    let digest = md5::compute(bytes);
    let mut key = [0u8; 8];
    key.copy_from_slice(&digest[0..8]);
    key
}

fn mod_pow_u128(base: u128, exponent: u128) -> u128 {
    let modulus = bytes_to_be_u128(&DH_PRIME);
    let mut result = 1u128;
    let mut b = base % modulus;
    let mut e = exponent;
    while e > 0 {
        if e & 1 == 1 {
            result = mul_mod(result, b, modulus);
        }
        b = mul_mod(b, b, modulus);
        e >>= 1;
    }
    result
}

fn mul_mod(a: u128, b: u128, modulus: u128) -> u128 {
    ((a % modulus) * (b % modulus)) % modulus
}

fn bytes_to_be_u128(bytes: &[u8]) -> u128 {
    let mut value = 0u128;
    for byte in bytes.iter().take(16) {
        value = (value << 8) | (*byte as u128);
    }
    value
}

fn u128_to_be_bytes(value: u128) -> [u8; 16] {
    let mut bytes = [0u8; 16];
    for (index, byte) in bytes.iter_mut().enumerate() {
        *byte = (value >> (8 * (15 - index))) as u8;
    }
    bytes
}
