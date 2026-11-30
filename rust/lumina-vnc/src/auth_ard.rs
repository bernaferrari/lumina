//! Apple Remote Desktop / macOS login authentication (RFB security type 30).
//!
//! The exchange, as implemented by macOS Screen Sharing and by
//! LibVNCClient's `HandleARDAuth` and noVNC's `_negotiateARDAuth`:
//!
//! 1. Server: generator (u16 BE), key length `n` (u16 BE), prime modulus
//!    (`n` bytes BE), server public key (`n` bytes BE).
//! 2. Client: random private key `x`, public key `g^x mod p` and shared
//!    secret `server^x mod p`, both left-padded to `n` bytes.
//! 3. AES-128 key = MD5(shared secret as `n` bytes).
//! 4. Credentials: 64-byte username field + 64-byte password field, each
//!    the UTF-8 string, a NUL, then random fill. Encrypted with AES-128-ECB
//!    (8 blocks, no padding).
//! 5. Client sends the 128-byte ciphertext followed by its `n`-byte public
//!    key. The server then sends the ordinary SecurityResult, which the
//!    caller reads.
//!
//! A username or password longer than 63 bytes is rejected rather than
//! truncated: the reference client silently drops the NUL terminator in that
//! case, which would send a different credential than the one entered.

use std::io::{Read, Write};

use aes::Aes128;
use aes::cipher::{Block, BlockCipherEncrypt, Key, KeyInit};
use crypto_bigint::{BoxedUint, Odd};

use lumina_core::error::{LuminaError, Result};

pub const SECURITY_ARD: u8 = 30;

/// Smallest accepted modulus: 1024 bits, which is what macOS sends. Anything
/// shorter is breakable by a passive observer.
const MIN_KEY_BYTES: usize = 128;
/// Largest accepted modulus: 8192 bits. Bounds the allocation and the
/// exponentiation cost a hostile server can demand.
const MAX_KEY_BYTES: usize = 1024;

const CREDENTIAL_FIELD_BYTES: usize = 64;
const CREDENTIAL_BLOCK_BYTES: usize = 2 * CREDENTIAL_FIELD_BYTES;
/// Longest username or password that still leaves room for the NUL.
const MAX_CREDENTIAL_BYTES: usize = CREDENTIAL_FIELD_BYTES - 1;

/// Runs the ARD key exchange and sends the encrypted credentials. The caller
/// reads the SecurityResult that follows.
pub fn authenticate_ard(
    stream: &mut (impl Read + Write),
    username: &str,
    password: &str,
) -> Result<()> {
    // Check the credentials before reading anything so a too-long value fails
    // the same way regardless of what the server sends.
    let mut fill = [0u8; CREDENTIAL_BLOCK_BYTES];
    random_fill(&mut fill)?;
    let mut credentials = credential_block(username, password, fill)?;

    let challenge = ArdChallenge::read(stream)?;
    let mut private_key = vec![0u8; challenge.key_bytes];
    random_fill(&mut private_key)?;
    let response = challenge.respond(&private_key, &credentials);
    wipe_bytes(&mut credentials);
    private_key.fill(0);
    let response = response?;
    stream
        .write_all(&response)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    stream
        .flush()
        .map_err(|error| LuminaError::Transport(error.to_string()))
}

/// The server's Diffie-Hellman parameters, validated.
#[derive(Debug)]
struct ArdChallenge {
    key_bytes: usize,
    generator: BoxedUint,
    modulus: Odd<BoxedUint>,
    server_public: BoxedUint,
}

impl ArdChallenge {
    fn read(stream: &mut impl Read) -> Result<Self> {
        let mut header = [0u8; 4];
        read_exact(stream, &mut header)?;
        let generator = u16::from_be_bytes([header[0], header[1]]);
        let key_bytes = usize::from(u16::from_be_bytes([header[2], header[3]]));
        // Validate the length before allocating for the two key fields.
        check_key_length(key_bytes)?;
        let mut material = vec![0u8; 2 * key_bytes];
        read_exact(stream, &mut material)?;
        let (modulus, server_public) = material.split_at(key_bytes);
        Self::parse(generator, modulus, server_public)
    }

    fn parse(generator: u16, modulus: &[u8], server_public: &[u8]) -> Result<Self> {
        let key_bytes = modulus.len();
        check_key_length(key_bytes)?;
        if server_public.len() != key_bytes {
            return Err(rejected(
                "server public key length differs from the modulus",
            ));
        }
        // The modulus must use its full advertised width: a leading zero byte
        // means a weaker group than the key length claims (and covers 0 and 1).
        if modulus[0] == 0 {
            return Err(rejected("modulus is shorter than its key length"));
        }
        if modulus[key_bytes - 1] & 1 == 0 {
            return Err(rejected("modulus is even"));
        }
        let bits = precision_bits(key_bytes);
        let modulus = BoxedUint::from_be_slice(modulus, bits)
            .map_err(|error| rejected(&format!("modulus: {error:?}")))?;
        let modulus = Option::<Odd<BoxedUint>>::from(Odd::new(modulus))
            .ok_or_else(|| rejected("modulus is even"))?;

        // The modulus is at least 2^1016, so any u16 generator is below p - 1.
        if generator < 2 {
            return Err(rejected("generator must be at least 2"));
        }
        let generator = BoxedUint::from_be_slice(&generator.to_be_bytes(), bits)
            .map_err(|error| rejected(&format!("generator: {error:?}")))?;

        // 0, 1 and p - 1 force the shared secret into a trivial subgroup;
        // values >= p are not group elements.
        let server_public = BoxedUint::from_be_slice(server_public, bits)
            .map_err(|error| rejected(&format!("server public key: {error:?}")))?;
        let two = BoxedUint::from_be_slice(&[2], bits)
            .map_err(|error| rejected(&format!("constant: {error:?}")))?;
        let upper = modulus.as_ref().wrapping_sub(&two);
        if server_public < two || server_public > upper {
            return Err(rejected("server public key is outside 2..=p-2"));
        }

        Ok(Self {
            key_bytes,
            generator,
            modulus,
            server_public,
        })
    }

    /// Builds the client's reply: AES-128-ECB(credentials) || client public.
    fn respond(
        &self,
        private_key: &[u8],
        credentials: &[u8; CREDENTIAL_BLOCK_BYTES],
    ) -> Result<Vec<u8>> {
        if private_key.len() != self.key_bytes {
            return Err(LuminaError::Crypto(
                "ARD private key length differs from the modulus".into(),
            ));
        }
        let bits = precision_bits(self.key_bytes);
        let private = BoxedUint::from_be_slice(private_key, bits)
            .map_err(|error| LuminaError::Crypto(format!("ARD private key: {error:?}")))?;
        if bool::from(private.is_zero()) {
            return Err(LuminaError::Crypto("ARD private key is zero".into()));
        }
        let client_public = self.generator.pow_mod(&private, &self.modulus);
        let shared = self.server_public.pow_mod(&private, &self.modulus);
        if bool::from(shared.is_one()) {
            return Err(rejected("shared secret is trivial"));
        }

        let mut shared_bytes = fixed_width_be(&shared, self.key_bytes);
        let mut key = md5::compute(&shared_bytes).0;
        shared_bytes.fill(0);
        let ciphertext = aes128_ecb_encrypt(&key, credentials);
        wipe_bytes(&mut key);

        let mut response = Vec::with_capacity(CREDENTIAL_BLOCK_BYTES + self.key_bytes);
        response.extend_from_slice(&ciphertext);
        response.extend_from_slice(&fixed_width_be(&client_public, self.key_bytes));
        Ok(response)
    }
}

fn check_key_length(key_bytes: usize) -> Result<()> {
    if !(MIN_KEY_BYTES..=MAX_KEY_BYTES).contains(&key_bytes) {
        return Err(rejected(&format!(
            "key length {key_bytes} bytes is outside {MIN_KEY_BYTES}..={MAX_KEY_BYTES}"
        )));
    }
    Ok(())
}

fn rejected(reason: &str) -> LuminaError {
    LuminaError::Auth(format!("ARD server parameters rejected: {reason}"))
}

fn precision_bits(key_bytes: usize) -> u32 {
    // key_bytes <= MAX_KEY_BYTES, so this cannot overflow.
    (key_bytes * 8) as u32
}

/// `value` as exactly `width` big-endian bytes. Every value here is reduced
/// below a modulus of `width` bytes, so only zero bytes are dropped.
fn fixed_width_be(value: &BoxedUint, width: usize) -> Vec<u8> {
    let bytes = value.to_be_bytes();
    let mut out = vec![0u8; width];
    if bytes.len() >= width {
        out.copy_from_slice(&bytes[bytes.len() - width..]);
    } else {
        out[width - bytes.len()..].copy_from_slice(&bytes);
    }
    out
}

/// Lays out the 128-byte plaintext: each field is the string, a NUL, then
/// bytes from `fill` (random in production).
fn credential_block(
    username: &str,
    password: &str,
    mut fill: [u8; CREDENTIAL_BLOCK_BYTES],
) -> Result<[u8; CREDENTIAL_BLOCK_BYTES]> {
    let (user_field, password_field) = fill.split_at_mut(CREDENTIAL_FIELD_BYTES);
    write_credential_field(user_field, username, "username")?;
    write_credential_field(password_field, password, "password")?;
    Ok(fill)
}

fn write_credential_field(field: &mut [u8], value: &str, label: &str) -> Result<()> {
    let bytes = value.as_bytes();
    if bytes.len() > MAX_CREDENTIAL_BYTES {
        return Err(LuminaError::InvalidInput(format!(
            "macOS login {label} is {} bytes; at most {MAX_CREDENTIAL_BYTES} are supported",
            bytes.len()
        )));
    }
    if bytes.contains(&0) {
        return Err(LuminaError::InvalidInput(format!(
            "macOS login {label} contains a NUL character"
        )));
    }
    field[..bytes.len()].copy_from_slice(bytes);
    field[bytes.len()] = 0;
    Ok(())
}

fn wipe_bytes(bytes: &mut [u8]) {
    for byte in bytes.iter_mut() {
        unsafe {
            std::ptr::write_volatile(byte, 0);
        }
    }
    std::sync::atomic::compiler_fence(std::sync::atomic::Ordering::SeqCst);
}

fn aes128_ecb_encrypt(
    key: &[u8; 16],
    plaintext: &[u8; CREDENTIAL_BLOCK_BYTES],
) -> [u8; CREDENTIAL_BLOCK_BYTES] {
    let cipher = Aes128::new(&Key::<Aes128>::from(*key));
    let mut out = *plaintext;
    for chunk in out.as_chunks_mut::<16>().0 {
        let mut block = Block::<Aes128>::from(*chunk);
        cipher.encrypt_block(&mut block);
        chunk.copy_from_slice(&block);
    }
    out
}

fn random_fill(buffer: &mut [u8]) -> Result<()> {
    getrandom::fill(buffer).map_err(|error| LuminaError::Crypto(error.to_string()))
}

fn read_exact(stream: &mut impl Read, buffer: &mut [u8]) -> Result<()> {
    stream
        .read_exact(buffer)
        .map_err(|error| LuminaError::Transport(error.to_string()))
}

#[cfg(test)]
pub(crate) mod tests;
