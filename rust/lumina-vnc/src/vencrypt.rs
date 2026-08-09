use std::io::{Read, Write};

use lumina_core::error::{LuminaError, Result};

use crate::protocol::{read_u32_be, read_u8, write_u32_be};

pub const SECURITY_VENCRYPT: u8 = 19;

const VENCRYPT_TLS: u32 = 2;

/// VeNCrypt 0.2 — negotiate TLS subtype then upgrade the stream in-place.
pub fn negotiate_vencrypt(stream: &mut (impl Read + Write)) -> Result<()> {
    let mut version = [0u8; 2];
    stream
        .read_exact(&mut version)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    if version[0] != 0 || version[1] != 2 {
        return Err(LuminaError::Other(format!(
            "unsupported VeNCrypt version {}.{}",
            version[0], version[1]
        )));
    }
    stream
        .write_all(&version)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;

    let mut count_buf = [0u8; 1];
    stream
        .read_exact(&mut count_buf)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    let count = count_buf[0] as usize;
    if count == 0 {
        return Err(LuminaError::Other("VeNCrypt offered no subtypes".into()));
    }
    let mut subtypes = vec![0u8; count * 4];
    stream
        .read_exact(&mut subtypes)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;

    let selected = if subtypes
        .chunks(4)
        .any(|chunk| read_u32_be(chunk, 0) == VENCRYPT_TLS)
    {
        VENCRYPT_TLS
    } else {
        read_u32_be(&subtypes, 0)
    };
    write_u32_be(&mut [0u8; 4], selected);
    stream
        .write_all(&(selected.to_be_bytes()))
        .map_err(|error| LuminaError::Transport(error.to_string()))?;

    let mut ack = [0u8; 1];
    stream
        .read_exact(&mut ack)
        .map_err(|error| LuminaError::Transport(error.to_string()))?;
    if read_u8(&ack, 0) != 1 {
        return Err(LuminaError::Other("VeNCrypt subtype rejected".into()));
    }
    Ok(())
}
