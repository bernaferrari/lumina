use lumina_core::control::{ControlMessage, FileStartPayload, FILE_CHUNK_SIZE};
use lumina_core::error::Result;
use lumina_core::file_browser::open_download_file;
use lumina_core::file_transfer::FileChunker;
use lumina_transport::quic::SharedControlSender;
use lumina_transport::webrtc::WebRtcConnection;

pub async fn send_file_to_viewer(
    stream: &mut SharedControlSender,
    requested_path: &str,
    transfer_id: &str,
) -> Result<()> {
    let (mut file, file_name, total_bytes) = open_download_file(requested_path)?;
    stream
        .send_message(&ControlMessage::file_start(&FileStartPayload {
            transfer_id: transfer_id.to_string(),
            file_name,
            total_bytes,
            direction: "DOWNLOAD".to_string(),
            remote_path: None,
        }))
        .await?;

    // eof is read-driven (one chunk of lookahead inside FileChunker), never
    // derived from `total_bytes`: a file that grew or shrank after open must
    // neither truncate a "complete" transfer nor end without an eof chunk.
    let mut chunker = FileChunker::new(FILE_CHUNK_SIZE);
    while let Some((offset, eof, chunk)) = chunker
        .next_chunk(&mut file)
        .map_err(lumina_core::error::LuminaError::Io)?
    {
        stream
            .send_message(&ControlMessage::file_chunk(transfer_id, offset, chunk, eof))
            .await?;
    }
    Ok(())
}

pub async fn send_file_over_webrtc(
    connection: &WebRtcConnection,
    requested_path: &str,
    transfer_id: &str,
) -> Result<()> {
    let (mut file, file_name, total_bytes) = open_download_file(requested_path)?;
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

    // Encoded FILE_CHUNK messages ride the WebRTC data channel, whose SCTP
    // max message size (64 KiB in webrtc-rs) is below the QUIC-path constant
    // once the 9-byte frame + id/offset/eof overhead is added. eof stays
    // read-driven exactly like the QUIC path.
    let mut chunker = FileChunker::new(63 * 1024);
    while let Some((offset, eof, chunk)) = chunker
        .next_chunk(&mut file)
        .map_err(lumina_core::error::LuminaError::Io)?
    {
        connection
            .send_control(&ControlMessage::file_chunk(transfer_id, offset, chunk, eof).encode())
            .await?;
    }
    Ok(())
}
