//! UniFFI interface for a single owned Gliff session.
use crate::LuminaFfiError;
use base64::{Engine as _, engine::general_purpose::STANDARD_NO_PAD};
use lumina_gliff::{
    Event,
    protocol::{Axis, ClientMsg, ClipboardItem, ServerMsg, clipboard},
    session::{Session, SessionEvent},
    ssh::{self, HostKeyAlgorithm},
};
use std::sync::{Arc, Mutex};

#[derive(uniffi::Record)]
pub struct GliffHostKey {
    pub algorithm: String,
    pub fingerprint: String,
}

fn algorithm_name(algorithm: HostKeyAlgorithm) -> &'static str {
    match algorithm {
        HostKeyAlgorithm::Ed25519 => "ed25519",
        HostKeyAlgorithm::Rsa => "rsa",
        HostKeyAlgorithm::EcdsaP256 => "ecdsa-p256",
        HostKeyAlgorithm::EcdsaP384 => "ecdsa-p384",
        HostKeyAlgorithm::EcdsaP521 => "ecdsa-p521",
    }
}
fn parse_algorithm(value: &str) -> Result<HostKeyAlgorithm, LuminaFfiError> {
    match value {
        "ed25519" => Ok(HostKeyAlgorithm::Ed25519),
        "rsa" => Ok(HostKeyAlgorithm::Rsa),
        "ecdsa-p256" => Ok(HostKeyAlgorithm::EcdsaP256),
        "ecdsa-p384" => Ok(HostKeyAlgorithm::EcdsaP384),
        "ecdsa-p521" => Ok(HostKeyAlgorithm::EcdsaP521),
        _ => Err(LuminaFfiError::InvalidInput(
            "unknown SSH host key type".into(),
        )),
    }
}
#[uniffi::export]
pub fn gliff_probe(host: String, port: u16) -> Result<GliffHostKey, LuminaFfiError> {
    let key = ssh::probe(&host, port).map_err(|_| LuminaFfiError::ConnectionFailed)?;
    Ok(GliffHostKey {
        algorithm: algorithm_name(key.algorithm).into(),
        fingerprint: format!("SHA256:{}", STANDARD_NO_PAD.encode(key.sha256)),
    })
}

#[derive(uniffi::Record)]
pub struct GliffEvent {
    /// config, frame, cursor-shape, cursor-position, or error.
    pub kind: String,
    pub width: u32,
    pub height: u32,
    pub view_width: u32,
    pub view_height: u32,
    pub scale_milli: u32,
    pub frame_id: u64,
    pub timestamp_us: u64,
    pub keyframe: bool,
    pub data: Vec<u8>,
    pub x: f64,
    pub y: f64,
    pub hot_x: i32,
    pub hot_y: i32,
    pub visible: bool,
    pub message: String,
}
impl GliffEvent {
    fn new(kind: &str) -> Self {
        Self {
            kind: kind.into(),
            width: 0,
            height: 0,
            view_width: 0,
            view_height: 0,
            scale_milli: 0,
            frame_id: 0,
            timestamp_us: 0,
            keyframe: false,
            data: vec![],
            x: 0.0,
            y: 0.0,
            hot_x: 0,
            hot_y: 0,
            visible: false,
            message: String::new(),
        }
    }
}

#[derive(uniffi::Object)]
pub struct NativeGliffSession {
    session: Mutex<Option<Session>>,
    clipboard: Mutex<ClipboardState>,
}

#[derive(Default)]
struct ClipboardState {
    serial: u32,
    local: Vec<u8>,
    local_mime: String,
    next_id: u32,
    incoming: Option<(u32, String, Vec<u8>)>,
    outgoing: Option<ClipboardSend>,
}

impl ClipboardState {
    fn request_item(&mut self, serial: u32, mime: String) -> ClientMsg {
        // Gliff assigns odd transfer IDs to the client and even IDs to the server.
        let id = self.next_id | 1;
        self.next_id = id.wrapping_add(2);
        self.incoming = Some((id, mime.clone(), Vec::new()));
        ClientMsg::ClipboardRequest {
            id,
            serial,
            item: ClipboardItem::Mime(mime),
        }
    }

    fn can_serve(&self, id: u32, serial: u32, item: &ClipboardItem) -> bool {
        id.is_multiple_of(2)
            && serial == self.serial
            && matches!(item, ClipboardItem::Mime(mime) if mime == &self.local_mime || (clipboard::is_text_mime(mime) && clipboard::is_text_mime(&self.local_mime)))
    }
}

fn supported_clipboard_mime(mime: &str) -> bool {
    clipboard::is_text_mime(mime) || matches!(mime, "image/png" | "image/jpeg" | "image/webp")
}

struct ClipboardSend {
    id: u32,
    data: Vec<u8>,
    window: clipboard::SendWindow,
    finished: bool,
}

fn send_clipboard_chunks(
    session: &Session,
    send: &mut ClipboardSend,
) -> Result<(), LuminaFfiError> {
    while !send.finished && send.window.may_send() {
        let offset = send.window.offset as usize;
        let end = (offset + clipboard::CHUNK).min(send.data.len());
        let payload = send.data[offset..end].to_vec();
        let done = end == send.data.len();
        session
            .send_payload(
                ClientMsg::ClipboardData {
                    id: send.id,
                    offset: offset as u64,
                    data_len: payload.len() as u32,
                    done,
                },
                payload,
            )
            .map_err(|_| LuminaFfiError::Transport)?;
        send.window.on_sent(end - offset);
        send.finished = done;
    }
    Ok(())
}

#[uniffi::export]
impl NativeGliffSession {
    #[uniffi::constructor]
    #[allow(clippy::too_many_arguments)]
    pub fn open(
        host: String,
        port: u16,
        username: String,
        password: String,
        algorithm: String,
        fingerprint: String,
        width: u32,
        height: u32,
        software_capture: bool,
    ) -> Result<Arc<Self>, LuminaFfiError> {
        let key = STANDARD_NO_PAD
            .decode(fingerprint.strip_prefix("SHA256:").unwrap_or(&fingerprint))
            .map_err(|_| LuminaFfiError::InvalidInput("invalid SSH fingerprint".into()))?;
        let key: [u8; 32] = key
            .try_into()
            .map_err(|_| LuminaFfiError::InvalidInput("invalid SSH fingerprint".into()))?;
        let session = Session::open(
            &ssh::Config {
                host: &host,
                port,
                username: &username,
                password: &password,
                host_key_sha256: key,
                host_key_algorithm: parse_algorithm(&algorithm)?,
                software_capture,
            },
            width,
            height,
        )
        .map_err(|error| match error {
            lumina_gliff::session::Error::Ssh(ssh::Error::Authentication) => {
                LuminaFfiError::AuthFailed
            }
            _ => LuminaFfiError::NegotiationFailed(error.to_string()),
        })?;
        Ok(Arc::new(Self {
            session: Mutex::new(Some(session)),
            clipboard: Mutex::new(ClipboardState::default()),
        }))
    }
    pub fn disconnect(&self) {
        if let Ok(mut session) = self.session.lock() {
            session.take();
        }
    }
    pub fn poll(&self) -> Result<Option<GliffEvent>, LuminaFfiError> {
        let guard = self.session.lock().map_err(|_| LuminaFfiError::Transport)?;
        let session = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
        loop {
            let Some(event) = session.poll().map_err(|_| LuminaFfiError::Transport)? else {
                return Ok(None);
            };
            let out = match event {
                SessionEvent::Failed(message) => {
                    let mut e = GliffEvent::new("error");
                    e.message = message;
                    e
                }
                SessionEvent::Message(Event::Config(c)) => {
                    let mut e = GliffEvent::new("config");
                    e.width = c.width;
                    e.height = c.height;
                    e.view_width = c.view_width;
                    e.view_height = c.view_height;
                    e.scale_milli = c.scale_milli;
                    e.data = c.extradata;
                    e
                }
                SessionEvent::Message(Event::Picture {
                    id,
                    pts_us,
                    keyframe,
                    data,
                }) => {
                    let mut e = GliffEvent::new("frame");
                    e.frame_id = id;
                    e.timestamp_us = pts_us;
                    e.keyframe = keyframe;
                    e.data = data;
                    e
                }
                SessionEvent::Message(Event::Payload {
                    message:
                        ServerMsg::CursorShape {
                            width,
                            height,
                            hot_x,
                            hot_y,
                            ..
                        },
                    data,
                }) => {
                    let mut e = GliffEvent::new("cursor-shape");
                    e.width = width;
                    e.height = height;
                    e.hot_x = hot_x;
                    e.hot_y = hot_y;
                    e.data = data;
                    e
                }
                SessionEvent::Message(Event::Other(ServerMsg::CursorPos {
                    x, y, visible, ..
                })) => {
                    let mut e = GliffEvent::new("cursor-position");
                    e.x = x;
                    e.y = y;
                    e.visible = visible;
                    e
                }
                SessionEvent::Message(Event::Other(ServerMsg::ClipboardOffer {
                    serial,
                    mime_types,
                    ..
                })) => {
                    let mut state = self
                        .clipboard
                        .lock()
                        .map_err(|_| LuminaFfiError::Transport)?;
                    if let Some((previous, _, _)) = state.incoming.take() {
                        session
                            .send(ClientMsg::ClipboardAbort { id: previous })
                            .map_err(|_| LuminaFfiError::Transport)?;
                    }
                    let Some(mime) = mime_types
                        .into_iter()
                        .find(|mime| supported_clipboard_mime(mime))
                    else {
                        continue;
                    };
                    session
                        .send(state.request_item(serial, mime))
                        .map_err(|_| LuminaFfiError::Transport)?;
                    continue;
                }
                SessionEvent::Message(Event::Other(ServerMsg::ClipboardRequest {
                    id,
                    serial,
                    item,
                })) => {
                    let mut state = self
                        .clipboard
                        .lock()
                        .map_err(|_| LuminaFfiError::Transport)?;
                    if state.can_serve(id, serial, &item) {
                        if let Some(previous) = state.outgoing.take() {
                            session
                                .send(ClientMsg::ClipboardAbort { id: previous.id })
                                .map_err(|_| LuminaFfiError::Transport)?;
                        }
                        let mut send = ClipboardSend {
                            id,
                            data: state.local.clone(),
                            window: clipboard::SendWindow::default(),
                            finished: false,
                        };
                        send_clipboard_chunks(session, &mut send)?;
                        state.outgoing = Some(send);
                    } else {
                        session
                            .send(ClientMsg::ClipboardAbort { id })
                            .map_err(|_| LuminaFfiError::Transport)?;
                    }
                    continue;
                }
                SessionEvent::Message(Event::Payload {
                    message:
                        ServerMsg::ClipboardData {
                            id, offset, done, ..
                        },
                    data,
                }) => {
                    let mut state = self
                        .clipboard
                        .lock()
                        .map_err(|_| LuminaFfiError::Transport)?;
                    let Some((expected_id, _, bytes)) = state.incoming.as_mut() else {
                        continue;
                    };
                    if *expected_id != id {
                        session
                            .send(ClientMsg::ClipboardAbort { id })
                            .map_err(|_| LuminaFfiError::Transport)?;
                        continue;
                    }
                    if offset != bytes.len() as u64
                        || data.len() > clipboard::CHUNK
                        || bytes.len() + data.len() > clipboard::MAX_ITEM as usize
                    {
                        state.incoming = None;
                        session
                            .send(ClientMsg::ClipboardAbort { id })
                            .map_err(|_| LuminaFfiError::Transport)?;
                        continue;
                    }
                    bytes.extend_from_slice(&data);
                    let received = bytes.len() as u64;
                    session
                        .send(ClientMsg::ClipboardAck { id, received })
                        .map_err(|_| LuminaFfiError::Transport)?;
                    if !done {
                        continue;
                    }
                    let Some((_, mime, bytes)) = state.incoming.take() else {
                        continue;
                    };
                    if clipboard::is_text_mime(&mime) {
                        let Ok(text) = String::from_utf8(bytes) else {
                            continue;
                        };
                        let mut e = GliffEvent::new("clipboard");
                        e.message = text;
                        e
                    } else {
                        let mut e = GliffEvent::new("clipboard-image");
                        e.message = mime;
                        e.data = bytes;
                        e
                    }
                }
                SessionEvent::Message(Event::Other(ServerMsg::ClipboardAbort { id })) => {
                    let mut state = self
                        .clipboard
                        .lock()
                        .map_err(|_| LuminaFfiError::Transport)?;
                    if state
                        .incoming
                        .as_ref()
                        .is_some_and(|(active, _, _)| *active == id)
                    {
                        state.incoming = None;
                    }
                    if state.outgoing.as_ref().is_some_and(|send| send.id == id) {
                        state.outgoing = None;
                    }
                    continue;
                }
                SessionEvent::Message(Event::Other(ServerMsg::ClipboardAck { id, received })) => {
                    let mut state = self
                        .clipboard
                        .lock()
                        .map_err(|_| LuminaFfiError::Transport)?;
                    if let Some(send) = state.outgoing.as_mut().filter(|send| send.id == id) {
                        if send.window.on_ack(received).is_err() {
                            state.outgoing = None;
                            session
                                .send(ClientMsg::ClipboardAbort { id })
                                .map_err(|_| LuminaFfiError::Transport)?;
                        } else if send.finished && received == send.data.len() as u64 {
                            state.outgoing = None;
                        } else {
                            send_clipboard_chunks(session, send)?;
                        }
                    }
                    continue;
                }
                _ => continue,
            };
            return Ok(Some(out));
        }
    }
    pub fn key(&self, code: u32, pressed: bool) -> Result<(), LuminaFfiError> {
        self.send(ClientMsg::Key {
            keycode: code,
            pressed,
        })
    }
    pub fn pointer(&self, x: f64, y: f64) -> Result<(), LuminaFfiError> {
        self.send(ClientMsg::PointerMotion { x, y })
    }
    pub fn button(&self, button: u32, pressed: bool) -> Result<(), LuminaFfiError> {
        self.send(ClientMsg::PointerButton { button, pressed })
    }
    pub fn scroll(&self, horizontal: bool, value: f64) -> Result<(), LuminaFfiError> {
        self.send(ClientMsg::PointerAxis {
            axis: if horizontal {
                Axis::Horizontal
            } else {
                Axis::Vertical
            },
            value,
            discrete: None,
            stop: false,
        })
    }
    pub fn acknowledge(&self, frame_id: u64, decoded_at_ms: u64) -> Result<(), LuminaFfiError> {
        self.send(ClientMsg::FrameAck {
            frame_id,
            decoded_at_ms,
        })
    }
    pub fn request_keyframe(&self) -> Result<(), LuminaFfiError> {
        self.send(ClientMsg::RequestKeyframe)
    }

    pub fn clipboard_text(&self, text: String) -> Result<(), LuminaFfiError> {
        self.offer_clipboard(clipboard::TEXT_MIME.into(), text.into_bytes())
    }

    pub fn clipboard_image(&self, mime: String, data: Vec<u8>) -> Result<(), LuminaFfiError> {
        if !matches!(mime.as_str(), "image/png" | "image/jpeg" | "image/webp") {
            return Err(LuminaFfiError::InvalidInput(
                "Unsupported clipboard image format".into(),
            ));
        }
        self.offer_clipboard(mime, data)
    }
}
impl NativeGliffSession {
    fn offer_clipboard(&self, mime: String, data: Vec<u8>) -> Result<(), LuminaFfiError> {
        if data.len() > clipboard::MAX_ITEM as usize {
            return Err(LuminaFfiError::InvalidInput(
                "Clipboard item is too large".into(),
            ));
        }
        let guard = self.session.lock().map_err(|_| LuminaFfiError::Transport)?;
        let session = guard.as_ref().ok_or(LuminaFfiError::NotInitialized)?;
        let mut state = self
            .clipboard
            .lock()
            .map_err(|_| LuminaFfiError::Transport)?;
        if let Some(previous) = state.outgoing.take() {
            session
                .send(ClientMsg::ClipboardAbort { id: previous.id })
                .map_err(|_| LuminaFfiError::Transport)?;
        }
        state.serial = state.serial.wrapping_add(1).max(1);
        state.local = data;
        state.local_mime = mime.clone();
        session
            .send(ClientMsg::ClipboardOffer {
                serial: state.serial,
                mime_types: vec![mime],
                files: vec![],
            })
            .map_err(|_| LuminaFfiError::Transport)
    }

    fn send(&self, message: ClientMsg) -> Result<(), LuminaFfiError> {
        self.session
            .lock()
            .map_err(|_| LuminaFfiError::Transport)?
            .as_ref()
            .ok_or(LuminaFfiError::NotInitialized)?
            .send(message)
            .map_err(|_| LuminaFfiError::Transport)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clipboard_request_ids_are_odd_and_wrap_to_the_client_namespace() {
        let mut state = ClipboardState::default();
        for expected in [1, 3] {
            let message = state.request_item(7, "image/png".into());
            assert_eq!(
                message,
                ClientMsg::ClipboardRequest {
                    id: expected,
                    serial: 7,
                    item: ClipboardItem::Mime("image/png".into()),
                }
            );
            assert_eq!(
                state
                    .incoming
                    .as_ref()
                    .map(|(id, mime, bytes)| (*id, mime.as_str(), bytes.len())),
                Some((expected, "image/png", 0)),
            );
        }

        state.next_id = u32::MAX;
        for expected in [u32::MAX, 1] {
            let message = state.request_item(7, "image/png".into());
            assert_eq!(
                message,
                ClientMsg::ClipboardRequest {
                    id: expected,
                    serial: 7,
                    item: ClipboardItem::Mime("image/png".into()),
                }
            );
            assert_eq!(
                state
                    .incoming
                    .as_ref()
                    .map(|(id, mime, bytes)| (*id, mime.as_str(), bytes.len())),
                Some((expected, "image/png", 0)),
            );
        }
    }

    #[test]
    fn clipboard_service_requires_even_server_id_current_serial_and_compatible_mime() {
        let state = ClipboardState {
            serial: 7,
            local_mime: clipboard::TEXT_MIME.into(),
            ..ClipboardState::default()
        };
        let canonical = ClipboardItem::Mime(clipboard::TEXT_MIME.into());
        assert!(!state.can_serve(1, 7, &canonical));
        assert!(state.can_serve(2, 7, &canonical));
        assert!(!state.can_serve(2, 6, &canonical));
    }
}
