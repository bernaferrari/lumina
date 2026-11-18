use std::io::{Read, Write};

use lumina_core::error::{LuminaError, Result};

pub const SECURITY_VENCRYPT: u8 = 19;

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum CertificateAuth {
    None = 260,
    VncPassword = 261,
    UsernamePassword = 262,
}

/// VeNCrypt 0.2 negotiates one certificate-backed TLS/authentication pair.
pub fn negotiate_vencrypt(
    stream: &mut (impl Read + Write),
    preferred: &[CertificateAuth],
) -> Result<CertificateAuth> {
    let mut version = [0u8; 2];
    stream.read_exact(&mut version)?;
    if version < [0, 2] {
        return Err(LuminaError::Config(format!(
            "Unsupported VeNCrypt version {}.{}",
            version[0], version[1]
        )));
    }
    stream.write_all(&[0, 2])?;
    stream.flush()?;

    let mut agreed = [0u8; 2];
    stream.read_exact(&mut agreed[..1])?;
    if agreed[0] != 0 {
        return Err(LuminaError::Config(
            "VNC server rejected VeNCrypt 0.2".into(),
        ));
    }
    stream.read_exact(&mut agreed[1..])?;
    let mut types = vec![0; usize::from(agreed[1]) * 4];
    stream.read_exact(&mut types)?;
    let (offered_types, _) = types.as_chunks::<4>();
    let chosen = preferred.iter().copied().find(|subtype| {
        let wire = (*subtype as u32).to_be_bytes();
        offered_types.contains(&wire)
    }).ok_or_else(|| LuminaError::Config(
        "The VNC server does not offer a certificate-backed TLS subtype for this sign-in method".into(),
    ))?;
    stream.write_all(&(chosen as u32).to_be_bytes())?;
    stream.flush()?;

    let mut ack = [0u8; 1];
    stream.read_exact(&mut ack)?;
    if ack[0] != 1 {
        return Err(LuminaError::Config(
            "VNC server refused the VeNCrypt subtype".into(),
        ));
    }
    Ok(chosen)
}
