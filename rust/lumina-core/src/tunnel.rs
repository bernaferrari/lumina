//! TCP tunnel framing over QUIC bi-streams.
//!
//! A tunnel bi-stream begins with a single header frame:
//! `[magic:1][host_len:2 BE][host: host_len][port:2 BE]`. After the header the
//! stream carries raw TCP bytes in both directions, bridged by each endpoint
//! with `tokio::io::copy`.

use crate::error::{LuminaError, Result};
use tokio::io::{AsyncRead, AsyncReadExt};

/// Magic byte (`'T'`) prefixing every tunnel header frame.
pub const TUNNEL_MAGIC: u8 = 0x54;

/// Maximum accepted host string length (covers IPv6 text form and DNS labels).
const MAX_TUNNEL_HOST_LEN: usize = 255;

/// Encode a tunnel header frame: `magic + host_len + host + port`.
pub fn encode_tunnel_header(host: &str, port: u16) -> Vec<u8> {
    let mut buf = Vec::with_capacity(1 + 2 + host.len() + 2);
    buf.push(TUNNEL_MAGIC);
    buf.extend_from_slice(&(host.len() as u16).to_be_bytes());
    buf.extend_from_slice(host.as_bytes());
    buf.extend_from_slice(&port.to_be_bytes());
    buf
}

/// Decode a complete tunnel header frame (magic + len + host + port) from a
/// buffer. Validates the magic byte, bounds the host length, and UTF-8 checks
/// the host string.
pub fn decode_tunnel_header(buf: &[u8]) -> Result<(String, u16)> {
    // magic(1) + len(2) + at least one host byte + port(2)
    if buf.len() < 6 {
        return Err(LuminaError::Other(format!(
            "tunnel header too short: {} bytes",
            buf.len()
        )));
    }
    if buf[0] != TUNNEL_MAGIC {
        return Err(LuminaError::Other(format!(
            "invalid tunnel magic: 0x{:02x}",
            buf[0]
        )));
    }
    let host_len = u16::from_be_bytes([buf[1], buf[2]]) as usize;
    if host_len == 0 || host_len > MAX_TUNNEL_HOST_LEN {
        return Err(LuminaError::Other(format!(
            "invalid tunnel host length: {host_len}"
        )));
    }
    let needed = 1 + 2 + host_len + 2;
    if buf.len() < needed {
        return Err(LuminaError::Other(format!(
            "tunnel header truncated: have {}, need {needed}",
            buf.len()
        )));
    }
    let host = std::str::from_utf8(&buf[3..3 + host_len])
        .map_err(|e| LuminaError::Other(format!("invalid tunnel host: {e}")))?;
    let port = u16::from_be_bytes([buf[3 + host_len], buf[4 + host_len]]);
    Ok((host.to_string(), port))
}

/// Read and decode a tunnel header frame from an async byte stream. Reads the
/// length prefix first so the host/port tail is read in a single `read_exact`,
/// then defers parsing to [`decode_tunnel_header`].
pub async fn read_tunnel_header<R>(reader: &mut R) -> Result<(String, u16)>
where
    R: AsyncRead + Unpin,
{
    // magic(1) + host_len(2)
    let mut prefix = [0u8; 3];
    reader.read_exact(&mut prefix).await?;

    let host_len = u16::from_be_bytes([prefix[1], prefix[2]]) as usize;
    // Early bounds check so a hostile length cannot drive a huge allocation.
    if host_len == 0 || host_len > MAX_TUNNEL_HOST_LEN {
        return Err(LuminaError::Other(format!(
            "invalid tunnel host length: {host_len}"
        )));
    }

    let mut frame = Vec::with_capacity(3 + host_len + 2);
    frame.extend_from_slice(&prefix);
    let mut rest = vec![0u8; host_len + 2];
    reader.read_exact(&mut rest).await?;
    frame.extend_from_slice(&rest);

    decode_tunnel_header(&frame)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_domain() {
        let encoded = encode_tunnel_header("example.com", 443);
        let (host, port) = decode_tunnel_header(&encoded).unwrap();
        assert_eq!(host, "example.com");
        assert_eq!(port, 443);
    }

    #[test]
    fn roundtrip_ipv6() {
        let encoded = encode_tunnel_header("::1", 8080);
        let (host, port) = decode_tunnel_header(&encoded).unwrap();
        assert_eq!(host, "::1");
        assert_eq!(port, 8080);
    }

    #[test]
    fn rejects_bad_magic() {
        let mut bad = encode_tunnel_header("example.com", 80);
        bad[0] = 0x00;
        assert!(decode_tunnel_header(&bad).is_err());
    }

    #[test]
    fn rejects_truncated() {
        let encoded = encode_tunnel_header("example.com", 80);
        assert!(decode_tunnel_header(&encoded[..encoded.len() - 1]).is_err());
    }
}
