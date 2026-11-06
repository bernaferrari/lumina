//! Gliff wire client over an already authenticated stream.
pub mod bridge;
pub mod session;
pub mod ssh;
pub use gliff_proto as protocol;
use gliff_proto::{ChromaMode, ClientCaps, ClientMsg, Codec, PROTOCOL_VERSION, ServerMsg};
use gliff_transport::Framed;
use std::sync::Arc;
use tokio::io::{AsyncRead, AsyncWrite};
use tokio::sync::Mutex;

#[derive(Debug, thiserror::Error)]
pub enum Error {
    #[error(transparent)]
    Transport(#[from] gliff_transport::Error),
    #[error("Gliff protocol: {0}")]
    Protocol(String),
}
pub type Result<T> = std::result::Result<T, Error>;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct StreamConfig {
    pub width: u32,
    pub height: u32,
    pub view_width: u32,
    pub view_height: u32,
    pub scale_milli: u32,
    pub extradata: Vec<u8>,
}
#[derive(Debug)]
pub enum Event {
    Config(StreamConfig),
    Picture {
        id: u64,
        pts_us: u64,
        keyframe: bool,
        data: Vec<u8>,
    },
    Payload {
        message: ServerMsg,
        data: Vec<u8>,
    },
    Other(ServerMsg),
}

pub struct Client<R, W> {
    reader: Framed<R>,
    writer: Arc<Mutex<Framed<W>>>,
    configured: bool,
}

/// A separate writer lets input proceed while a video read is pending. The
/// mutex serializes complete framed messages, including replies to pings.
pub struct ClientSender<W> {
    writer: Arc<Mutex<Framed<W>>>,
}

impl<W> Clone for ClientSender<W> {
    fn clone(&self) -> Self {
        Self {
            writer: Arc::clone(&self.writer),
        }
    }
}

impl<W: AsyncWrite + Unpin> ClientSender<W> {
    pub async fn send(&self, message: &ClientMsg) -> Result<()> {
        self.writer.lock().await.write_msg(message).await?;
        Ok(())
    }

    pub async fn send_payload(&self, message: &ClientMsg, payload: &[u8]) -> Result<()> {
        self.writer
            .lock()
            .await
            .write_msg_with_payloads(message, &[payload])
            .await?;
        Ok(())
    }
}
impl<R: AsyncRead + Unpin, W: AsyncWrite + Unpin> Client<R, W> {
    /// Advertise a single H.264 4:2:0 stream suitable for a mobile decoder.
    pub async fn connect(reader: R, writer: W, width: u32, height: u32) -> Result<Self> {
        if width == 0 || height == 0 || width > 4096 || height > 4096 {
            return Err(Error::Protocol("invalid requested dimensions".into()));
        }
        let mut client = Self {
            reader: Framed::new(reader),
            writer: Arc::new(Mutex::new(Framed::new(writer))),
            configured: false,
        };
        client
            .writer
            .lock()
            .await
            .write_msg(&ClientMsg::Hello {
                version: PROTOCOL_VERSION,
                keymap: String::new(),
                caps: ClientCaps {
                    codecs: vec![Codec::H264],
                    max_width: width,
                    max_height: height,
                    chroma: vec![ChromaMode::Single420],
                    features: vec![],
                },
            })
            .await?;
        match client.reader.read_msg::<ServerMsg>().await? {
            ServerMsg::HelloAck { version, .. } if version == PROTOCOL_VERSION => Ok(client),
            ServerMsg::HelloAck { version, .. } => Err(Error::Protocol(format!(
                "unsupported server version {version}"
            ))),
            ServerMsg::Error { code, message, .. } => {
                Err(Error::Protocol(format!("server error {code}: {message}")))
            }
            _ => Err(Error::Protocol("expected server greeting".into())),
        }
    }
    pub fn sender(&self) -> ClientSender<W> {
        ClientSender {
            writer: Arc::clone(&self.writer),
        }
    }
    pub async fn send(&self, message: &ClientMsg) -> Result<()> {
        self.sender().send(message).await
    }
    pub async fn next(&mut self) -> Result<Event> {
        loop {
            match self.reader.read_msg::<ServerMsg>().await? {
                ServerMsg::Ping { t } => self.send(&ClientMsg::Pong { t }).await?,
                ServerMsg::StreamConfig {
                    codec,
                    chroma,
                    width,
                    height,
                    scale_milli,
                    view_width,
                    view_height,
                    extradata,
                    ..
                } => {
                    if codec != Codec::H264
                        || chroma != ChromaMode::Single420
                        || width == 0
                        || height == 0
                        || width > 4096
                        || height > 4096
                        || scale_milli == 0
                        || view_width == 0
                        || view_height == 0
                        || view_width > 8192
                        || view_height > 8192
                    {
                        return Err(Error::Protocol(
                            "unsupported or invalid stream configuration".into(),
                        ));
                    }
                    self.configured = true;
                    return Ok(Event::Config(StreamConfig {
                        width,
                        height,
                        view_width,
                        view_height,
                        scale_milli,
                        extradata,
                    }));
                }
                ServerMsg::VideoFrame {
                    frame_id,
                    pts_us,
                    keyframe,
                    data_len,
                    aux_len,
                    ..
                } => {
                    if !self.configured || data_len == 0 || aux_len != 0 {
                        return Err(Error::Protocol("invalid video frame".into()));
                    }
                    let data = self.reader.read_payload(data_len).await?.to_vec();
                    return Ok(Event::Picture {
                        id: frame_id,
                        pts_us,
                        keyframe,
                        data,
                    });
                }
                ServerMsg::Error { code, message, .. } => {
                    return Err(Error::Protocol(format!("server error {code}: {message}")));
                }
                message @ ServerMsg::CursorShape { argb_len, .. }
                | message @ ServerMsg::ClipboardData {
                    data_len: argb_len, ..
                } => {
                    let data = self.reader.read_payload(argb_len).await?.to_vec();
                    return Ok(Event::Payload { message, data });
                }
                other => return Ok(Event::Other(other)),
            }
        }
    }
}
