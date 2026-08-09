use des::cipher::{BlockEncrypt, KeyInit};
use des::Des;
use generic_array::GenericArray;

pub fn encrypt_challenge(password: &str, challenge: &[u8]) -> lumina_core::error::Result<[u8; 16]> {
    if challenge.len() != 16 {
        return Err(lumina_core::error::LuminaError::Other(
            "VNC challenge must be 16 bytes".into(),
        ));
    }
    let key = build_vnc_des_key(password);
    let cipher = Des::new_from_slice(&key)
        .map_err(|error| lumina_core::error::LuminaError::Crypto(error.to_string()))?;
    let mut output = [0u8; 16];
    let mut block = GenericArray::from(challenge_first_block(challenge));
    cipher.encrypt_block(&mut block);
    output[..8].copy_from_slice(block.as_slice());
    let mut block = GenericArray::from(challenge_second_block(challenge));
    cipher.encrypt_block(&mut block);
    output[8..].copy_from_slice(block.as_slice());
    Ok(output)
}

fn build_vnc_des_key(password: &str) -> [u8; 8] {
    let mut key = [0u8; 8];
    let bytes = password.as_bytes();
    for (index, byte) in bytes.iter().take(8).enumerate() {
        key[index] = reverse_bits(*byte);
    }
    key
}

fn challenge_first_block(challenge: &[u8]) -> [u8; 8] {
    let mut block = [0u8; 8];
    block.copy_from_slice(&challenge[..8]);
    block
}

fn challenge_second_block(challenge: &[u8]) -> [u8; 8] {
    let mut block = [0u8; 8];
    block.copy_from_slice(&challenge[8..16]);
    block
}

fn reverse_bits(byte: u8) -> u8 {
    let mut value = byte;
    value = ((value & 0xF0) >> 4) | ((value & 0x0F) << 4);
    value = ((value & 0xCC) >> 2) | ((value & 0x33) << 2);
    value = ((value & 0xAA) >> 1) | ((value & 0x55) << 1);
    value
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn encrypts_known_challenge() {
        let challenge = [
            0x47, 0x2b, 0x5e, 0x2a, 0x45, 0x1e, 0x3b, 0x0d, 0x2e, 0x5a, 0x4f, 0x3c, 0x5f, 0x2d,
            0x3e, 0x1f,
        ];
        let response = encrypt_challenge("password", &challenge).expect("encrypt");
        let expected = [
            0xdf, 0xf7, 0x33, 0xac, 0x17, 0x29, 0x1f, 0x2e, 0x9e, 0xd0, 0xea, 0x84, 0x60, 0xc8,
            0xaa, 0x62,
        ];
        assert_eq!(response, expected);
    }
}
