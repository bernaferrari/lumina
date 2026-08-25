use lumina_core::control::{ControlMessage, FileStartPayload, FILE_CHUNK_SIZE};
use lumina_core::error::Result;
use lumina_core::file_browser::resolve_download_file;
use lumina_transport::quic::SharedControlSender;
use lumina_transport::webrtc::WebRtcConnection;
use std::fs::File;
use std::io::Read;

pub async fn send_file_to_viewer(
    stream: &mut SharedControlSender,
    requested_path: &str,
    transfer_id: &str,
) -> Result<()> {
    let (path, file_name, total_bytes) = resolve_download_file(requested_path)?;
    stream
        .send_message(&ControlMessage::file_start(&FileStartPayload {
            transfer_id: transfer_id.to_string(),
            file_name,
            total_bytes,
            direction: "DOWNLOAD".to_string(),
            remote_path: None,
        }))
        .await?;

    let mut file = File::open(&path).map_err(lumina_core::error::LuminaError::Io)?;
    let mut offset = 0u64;
    let mut buffer = vec![0u8; FILE_CHUNK_SIZE];
    loop {
        let read_len = file
            .read(&mut buffer)
            .map_err(lumina_core::error::LuminaError::Io)?;
        if read_len == 0 {
            break;
        }
        let chunk = &buffer[..read_len];
        let chunk_len = u64::try_from(read_len).unwrap_or(u64::MAX);
        offset = offset.saturating_add(chunk_len);
        let eof = offset >= total_bytes;
        stream
            .send_message(&ControlMessage::file_chunk(
                transfer_id,
                offset.saturating_sub(chunk_len),
                chunk,
                eof,
            ))
            .await?;
        if eof {
            break;
        }
    }
    Ok(())
}

pub async fn send_file_over_webrtc(
    connection: &WebRtcConnection,
    requested_path: &str,
    transfer_id: &str,
) -> Result<()> {
    let (path, file_name, total_bytes) = resolve_download_file(requested_path)?;
    connection
        .send_control(
            &ControlMessage::file_start(&FileStartPayload {
                transfer_id: transfer_id.to_string(),
                file_name,
                total_bytes,
                direction: "DOWNLOAD".to_string(),
                remote_path: None,
            })
            .encode(),
        )
        .await?;

    let mut file = File::open(&path).map_err(lumina_core::error::LuminaError::Io)?;
    let mut offset = 0u64;
    // Encoded FILE_CHUNK messages ride the WebRTC data channel, whose SCTP
    // max message size (64 KiB in webrtc-rs) is below the QUIC-path constant
    // once the 9-byte frame + id/offset/eof overhead is added.
    let mut buffer = vec![0u8; 63 * 1024];
    loop {
        let read_len = file
            .read(&mut buffer)
            .map_err(lumina_core::error::LuminaError::Io)?;
        if read_len == 0 {
            break;
        }
        let chunk = &buffer[..read_len];
        let chunk_len = u64::try_from(read_len).unwrap_or(u64::MAX);
        offset = offset.saturating_add(chunk_len);
        let eof = offset >= total_bytes;
        connection
            .send_control(
                &ControlMessage::file_chunk(
                    transfer_id,
                    offset.saturating_sub(chunk_len),
                    chunk,
                    eof,
                )
                .encode(),
            )
            .await?;
        if eof {
            break;
        }
    }
    Ok(())
}
