use std::io::{Read, Write};

use des::cipher::{Block, BlockCipherEncrypt, KeyInit};
use des::Des;

use lumina_core::error::{LuminaError, Result};

use crate::protocol::read_u32_be;

pub const SECURITY_ARD: u8 = 30;

/// Fixed 128-bit prime used by macOS Screen Sharing / ARD.
const DH_PRIME: [u8; 16] = [
    0xd4, 0x1c, 0xb4, 0x0e, 0x93, 0xbd, 0x0e, 0xb8, 0x46, 0xec, 0x9e, 0x59, 0x09, 0x70, 0x8d, 0x31,
];

/// Upper bound for the server-provided failure reason before allocating.
const MAX_REASON_BYTES: usize = 64 * 1024 * 1024;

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
    getrandom::fill(&mut client_private).map_err(|error| LuminaError::Crypto(error.to_string()))?;
    let client_public = mod_pow_u128(bytes_to_be_u128(&client_private), generator as u128);

    let mut request = Vec::with_capacity(8 + key_bytes);
    request.extend_from_slice(&generator.to_be_bytes());
    request.extend_from_slice(&key_length.to_be_bytes());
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
        let mut block = Block::<Des>::try_from(chunk).expect("chunks are DES block-sized");
        cipher.encrypt_block(&mut block);
        encrypted.extend_from_slice(block.as_slice());
    }
    let mut msg = Vec::with_capacity(4 + encrypted.len());
    msg.extend_from_slice(&(encrypted.len() as u32).to_be_bytes());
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
    if length > MAX_REASON_BYTES {
        return Err(LuminaError::Other(format!(
            "ARD reason length {length} exceeds limit"
        )));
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
    debug_assert!(modulus > 1);
    let mut product = mul_wide(a % modulus, b % modulus);
    rem_in_place(&mut product, modulus);
    debug_assert!(
        product[2] == 0 && product[3] == 0,
        "result fits in 128 bits"
    );
    product[0] as u128 | ((product[1] as u128) << 64)
}

/// Full 256-bit product of two 128-bit values as little-endian u64 limbs.
/// Every partial product fits in a u128, so nothing can overflow.
fn mul_wide(a: u128, b: u128) -> [u64; 4] {
    let a0 = a as u64;
    let a1 = (a >> 64) as u64;
    let b0 = b as u64;
    let b1 = (b >> 64) as u64;

    let mut limbs = [0u64; 4];
    let low = a0 as u128 * b0 as u128;
    limbs[0] = low as u64;
    limbs[1] = (low >> 64) as u64;
    add_shifted(&mut limbs, a0 as u128 * b1 as u128, 1);
    add_shifted(&mut limbs, a1 as u128 * b0 as u128, 1);
    add_shifted(&mut limbs, a1 as u128 * b1 as u128, 2);
    limbs
}

/// Adds `value << (64 * shift)` into a 256-bit little-endian limb array.
fn add_shifted(limbs: &mut [u64; 4], value: u128, shift: usize) {
    let mut carry = value;
    for limb in limbs.iter_mut().skip(shift) {
        if carry == 0 {
            return;
        }
        let sum = *limb as u128 + (carry & u64::MAX as u128);
        *limb = sum as u64;
        carry = (carry >> 64) + (sum >> 64);
    }
    debug_assert!(carry == 0, "product fits in 256 bits");
}

/// Reduces `value` modulo `modulus` in place by repeated subtraction of
/// shifted multiples (binary long division). The DH prime's top bit is set,
/// so only ~128 shifted multiples ever need to be considered.
fn rem_in_place(value: &mut [u64; 4], modulus: u128) {
    let bit_length = 128 - modulus.leading_zeros() as usize;
    let mut shifts = 256 - bit_length; // the modulus' top bit lands on bit 255
    let mut subtrahend = [modulus as u64, (modulus >> 64) as u64, 0, 0];
    shl_limbs(&mut subtrahend, shifts as u32);
    loop {
        if limbs_ge(value, &subtrahend) {
            limbs_sub(value, &subtrahend);
        }
        if shifts == 0 {
            return;
        }
        shr_limbs(&mut subtrahend, 1);
        shifts -= 1;
    }
}

fn limbs_ge(a: &[u64; 4], b: &[u64; 4]) -> bool {
    for index in (0..4).rev() {
        if a[index] != b[index] {
            return a[index] > b[index];
        }
    }
    true
}

fn limbs_sub(a: &mut [u64; 4], b: &[u64; 4]) {
    let mut borrow = 0u64;
    for index in 0..4 {
        let (difference, underflow) = a[index].overflowing_sub(b[index]);
        let (difference, borrow_underflow) = difference.overflowing_sub(borrow);
        a[index] = difference;
        borrow = (underflow as u64) | (borrow_underflow as u64);
    }
}

fn shl_limbs(limbs: &mut [u64; 4], bits: u32) {
    debug_assert!(bits < 256);
    let words = (bits / 64) as usize;
    if words > 0 {
        limbs.copy_within(..4 - words, words);
        for limb in limbs.iter_mut().take(words) {
            *limb = 0;
        }
    }
    let bits = bits % 64;
    if bits > 0 {
        let mut carry = 0u64;
        for limb in limbs.iter_mut() {
            let next = *limb >> (64 - bits);
            *limb = (*limb << bits) | carry;
            carry = next;
        }
    }
}

fn shr_limbs(limbs: &mut [u64; 4], bits: u32) {
    debug_assert!(bits < 64);
    let mut carry = 0u64;
    for limb in limbs.iter_mut().rev() {
        let next = *limb << (64 - bits);
        *limb = (*limb >> bits) | carry;
        carry = next;
    }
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

#[cfg(test)]
mod tests {
    use super::*;

    fn prime() -> u128 {
        bytes_to_be_u128(&DH_PRIME)
    }

    /// Scripted server half of a stream; records what the client sends.
    struct Script {
        server: std::io::Cursor<Vec<u8>>,
        client: Vec<u8>,
    }

    impl Read for Script {
        fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
            self.server.read(buf)
        }
    }

    impl Write for Script {
        fn write(&mut self, buf: &[u8]) -> std::io::Result<usize> {
            self.client.extend_from_slice(buf);
            Ok(buf.len())
        }

        fn flush(&mut self) -> std::io::Result<()> {
            Ok(())
        }
    }

    #[test]
    fn ard_exchange_writes_length_prefixed_messages_without_panicking() {
        // Found by rust/fuzz vnc-rfb: the request and credential headers were
        // written into empty Vecs through the fixed-width slice helper, which
        // panicked on every ARD attempt.
        let mut server = vec![0, 0, 0, 0];
        server.extend_from_slice(&[0x5a; 16]);
        server.extend_from_slice(&[0, 0, 0, 0]);
        let mut stream = Script {
            server: std::io::Cursor::new(server),
            client: Vec::new(),
        };
        authenticate_ard(&mut stream, "user", "password").unwrap();
        let sent = stream.client;
        assert_eq!(read_u32_be(&sent, 0), 2, "generator");
        assert_eq!(read_u32_be(&sent, 4), 128, "key length");
        let username = 8 + 16;
        assert_eq!(read_u32_be(&sent, username), 8);
        let password = username + 4 + 8;
        assert_eq!(read_u32_be(&sent, password), 8);
        assert_eq!(sent.len(), password + 4 + 8);
    }

    #[test]
    fn mul_mod_matches_native_when_product_fits() {
        // Full products below 2^128 can be checked against native `%`.
        let cases = [
            (0u128, 0u128),
            (1, 1),
            (12345, 6789),
            (u32::MAX as u128, u32::MAX as u128),
            ((1u128 << 63) - 1, (1u128 << 63) + 1),
            (u64::MAX as u128 - 2, u64::MAX as u128 - 5),
        ];
        for (a, b) in cases {
            assert_eq!(mul_mod(a, b, prime()), a * b % prime(), "a={a}, b={b}");
        }
    }

    #[test]
    fn mul_mod_commutative_and_reduced_for_full_size_operands() {
        // (p-1)(p-2) = p^2 - 3p + 2 == 2 (mod p).
        assert_eq!(mul_mod(prime() - 1, prime() - 2, prime()), 2);
        assert_eq!(mul_mod(prime() - 1, prime() - 1, prime()), 1);
        let a = prime() - 3;
        let b = prime() - 7;
        assert_eq!(mul_mod(a, b, prime()), mul_mod(b, a, prime()));
        assert!(mul_mod(a, b, prime()) < prime());
    }

    #[test]
    fn mod_pow_small_exact() {
        assert_eq!(mod_pow_u128(5, 3), 125);
        assert_eq!(mod_pow_u128(7, 0), 1);
        assert_eq!(mod_pow_u128(0, 0), 1);
    }

    #[test]
    fn mod_pow_matches_reference_vectors() {
        // Reference values computed independently:
        //   pow(g, e, 0xd41cb40e93bd0eb846ec9e5909708d31)
        let private = 0x0102030405060708_090a0b0c0d0e0f10u128;
        let public = mod_pow_u128(2, private);
        assert_eq!(public, 0x5a8b5a9f9547e5cd_a1c45989fb508883u128);
        assert!(public < prime());
        let a = 0x9e3779b97f4a7c15_f39cc0605cedc834u128;
        assert_eq!(mod_pow_u128(2, a), 0x885c51d221dbd2b4_5c9fe8c55bc8bd90u128);
    }

    #[test]
    fn diffie_hellman_exponentiation_commutes() {
        // g^(a*b) == g^(b*a) (mod prime), checked as (g^a)^b == (g^b)^a.
        let a = 0x9e3779b97f4a7c15_f39cc0605cedc834u128;
        let b = 0x8f1c3a5d7e9b0f2a_4c6d8e0f1a2b3c4du128;
        let left = mod_pow_u128(mod_pow_u128(2, a), b);
        let right = mod_pow_u128(mod_pow_u128(2, b), a);
        assert_eq!(left, right);
        assert_eq!(left, 0x54da6194b4000064_c3d6a9b89cca7174u128);
        assert!(left < prime());
    }
}
