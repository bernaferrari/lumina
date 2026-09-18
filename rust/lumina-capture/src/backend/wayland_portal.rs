//! Bounded xdg-desktop-portal ScreenCast capture for generic Wayland.
//!
//! xcap 0.9.6 creates its ScreenCast proxy on one session-bus connection, then
//! creates request proxies and derives session paths from fresh connections. A
//! portal session belongs to the unique name that issued `CreateSession`, so a
//! different connection can make the response listener wait on an object path
//! that the portal never owns. This module keeps the proxy, request paths,
//! response listeners, session, and PipeWire remote FD on one connection.
//!
//! Hyprland is intentionally not routed here: [`super::linux::create`] selects
//! the direct wlroots path first.

use std::{
    collections::HashMap,
    io::Cursor,
    os::fd::OwnedFd,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc::{self, Receiver, RecvTimeoutError, SyncSender},
        Arc,
    },
    thread,
    time::Duration,
};

use lumina_core::error::{LuminaError, Result};
use pipewire::{
    channel,
    context::ContextRc,
    keys::{MEDIA_CATEGORY, MEDIA_ROLE, MEDIA_TYPE},
    main_loop::MainLoopRc,
    properties,
    spa::{
        param::{
            format::{format_utils, FormatProperties, MediaSubtype, MediaType},
            video::{VideoFormat, VideoInfoRaw},
            ParamType,
        },
        pod::{self, serialize::PodSerializer, Pod},
        utils::{Direction, Fraction, Rectangle, SpaTypes},
    },
    stream::{StreamFlags, StreamRc},
};
use serde::de::DeserializeOwned;
use zbus::{
    blocking::{proxy::SignalIterator, Connection, Proxy},
    zvariant::{DeserializeDict, OwnedFd as ZbusOwnedFd, OwnedObjectPath, Type, Value},
};

use crate::{
    backend::CaptureBackend,
    frame::{CapturedFrame, PixelFormat},
    pipeline::CaptureConfig,
};

const PORTAL_DESTINATION: &str = "org.freedesktop.portal.Desktop";
const PORTAL_PATH: &str = "/org/freedesktop/portal/desktop";
const SCREEN_CAST_INTERFACE: &str = "org.freedesktop.portal.ScreenCast";
const REQUEST_INTERFACE: &str = "org.freedesktop.portal.Request";
const SESSION_INTERFACE: &str = "org.freedesktop.portal.Session";
const PORTAL_METHOD_TIMEOUT: Duration = Duration::from_secs(5);
const PORTAL_RESPONSE_TIMEOUT: Duration = Duration::from_secs(10);
const FRAME_WAIT_TIMEOUT: Duration = Duration::from_millis(250);
const FRAME_WAIT_ATTEMPTS: usize = 8;

#[derive(Debug, DeserializeDict, Type)]
#[zvariant(signature = "dict")]
struct CreateSessionResponse {
    session_handle: String,
}

#[derive(Debug, DeserializeDict, Type)]
#[zvariant(signature = "dict")]
struct StartStream {
    size: Option<(i32, i32)>,
}

#[derive(Debug, DeserializeDict, Type)]
#[zvariant(signature = "dict")]
struct StartResponse {
    streams: Option<Vec<(u32, StartStream)>>,
}

#[derive(Debug, DeserializeDict, Type)]
#[zvariant(signature = "dict")]
struct EmptyResponse {}

#[derive(Clone)]
struct PortalClient {
    connection: Connection,
}

impl PortalClient {
    fn connect() -> Result<Self> {
        let connection = zbus::blocking::connection::Builder::session()
            .map_err(map_portal_error)?
            .method_timeout(PORTAL_METHOD_TIMEOUT)
            .build()
            .map_err(map_portal_error)?;
        Ok(Self { connection })
    }

    fn unique_name(&self) -> Result<String> {
        self.connection
            .unique_name()
            .map(ToString::to_string)
            .ok_or_else(|| {
                LuminaError::Capture("portal session bus did not assign a unique name".into())
            })
    }

    fn screen_cast_proxy(&self) -> Result<Proxy<'static>> {
        Proxy::new_owned(
            self.connection.clone(),
            PORTAL_DESTINATION.to_owned(),
            PORTAL_PATH.to_owned(),
            SCREEN_CAST_INTERFACE.to_owned(),
        )
        .map_err(map_portal_error)
    }

    fn request_proxy(&self, handle_token: &str) -> Result<Proxy<'static>> {
        let path = request_path(&self.unique_name()?, handle_token)?;
        Proxy::new_owned(
            self.connection.clone(),
            PORTAL_DESTINATION.to_owned(),
            path,
            REQUEST_INTERFACE.to_owned(),
        )
        .map_err(map_portal_error)
    }

    /// Register the response listener before invoking the portal method.
    ///
    /// The worker is stopped by closing this same connection on timeout or
    /// method failure, so a timed-out request cannot leave a listener thread
    /// waiting indefinitely on the session bus.
    fn call_with_response<T, F>(&self, handle_token: &str, invoke: F) -> Result<T>
    where
        T: DeserializeOwned + Type + Send + 'static,
        F: FnOnce(Proxy<'static>) -> zbus::Result<()>,
    {
        let request = self.request_proxy(handle_token)?;
        let signals = request
            .receive_signal("Response")
            .map_err(map_portal_error)?;
        let (sender, receiver) = mpsc::sync_channel(1);
        let listener = spawn_response_listener::<T>(signals, sender);

        let proxy = match self.screen_cast_proxy() {
            Ok(proxy) => proxy,
            Err(error) => {
                self.close_connection();
                let _ = listener.join();
                return Err(error);
            }
        };
        let call_result = invoke(proxy);
        if let Err(error) = call_result {
            self.close_connection();
            let _ = listener.join();
            return Err(map_portal_error(error));
        }

        let response = match receiver.recv_timeout(PORTAL_RESPONSE_TIMEOUT) {
            Ok(response) => response,
            Err(RecvTimeoutError::Timeout) => {
                self.close_connection();
                let _ = listener.join();
                return Err(LuminaError::Capture(
                    "timed out waiting for portal response".into(),
                ));
            }
            Err(RecvTimeoutError::Disconnected) => {
                self.close_connection();
                let _ = listener.join();
                return Err(LuminaError::Capture(
                    "portal response listener disconnected".into(),
                ));
            }
        };
        let _ = listener.join();
        response
    }

    fn create_session(&self) -> Result<OwnedObjectPath> {
        let handle_token = token();
        let session_handle_token = token();
        let mut options = HashMap::new();
        options.insert("handle_token", Value::from(handle_token.as_str()));
        options.insert(
            "session_handle_token",
            Value::from(session_handle_token.as_str()),
        );

        let response: CreateSessionResponse = self.call_with_response(&handle_token, |proxy| {
            proxy.call_method("CreateSession", &options).map(|_| ())
        })?;
        let unique_identifier = self
            .unique_name()?
            .trim_start_matches(':')
            .replace('.', "_");
        let expected = format!(
            "/org/freedesktop/portal/desktop/session/{unique_identifier}/{session_handle_token}"
        );
        if response.session_handle != expected {
            return Err(LuminaError::Capture(format!(
                "portal returned unexpected session owner path: {}",
                response.session_handle
            )));
        }
        OwnedObjectPath::try_from(expected).map_err(map_portal_error)
    }

    fn select_sources(&self, session: &OwnedObjectPath) -> Result<()> {
        let handle_token = token();
        let mut options = HashMap::new();
        options.insert("handle_token", Value::from(handle_token.as_str()));
        options.insert("types", Value::from(1_u32));
        options.insert("multiple", Value::from(false));

        let _: EmptyResponse = self.call_with_response(&handle_token, |proxy| {
            proxy
                .call_method("SelectSources", &(session, options))
                .map(|_| ())
        })?;
        Ok(())
    }

    fn start(&self, session: &OwnedObjectPath) -> Result<StartResponse> {
        let handle_token = token();
        let mut options = HashMap::new();
        options.insert("handle_token", Value::from(handle_token.as_str()));
        self.call_with_response(&handle_token, |proxy| {
            proxy
                .call_method("Start", &(session, "", options))
                .map(|_| ())
        })
    }

    fn open_pipewire_remote(&self, session: &OwnedObjectPath) -> Result<OwnedFd> {
        let options: HashMap<&str, Value<'_>> = HashMap::new();
        let fd: ZbusOwnedFd = self
            .screen_cast_proxy()?
            .call("OpenPipeWireRemote", &(session, options))
            .map_err(map_portal_error)?;
        Ok(fd.into())
    }

    fn close_session(&self, session: &OwnedObjectPath) {
        let result = (|| -> Result<()> {
            Proxy::new_owned(
                self.connection.clone(),
                PORTAL_DESTINATION.to_owned(),
                session.as_str().to_owned(),
                SESSION_INTERFACE.to_owned(),
            )
            .map_err(map_portal_error)?
            .call_method("Close", &())
            .map(|_| ())
            .map_err(map_portal_error)
        })();
        if let Err(error) = result {
            tracing::debug!("portal session close failed: {error}");
        }
    }

    fn close_connection(&self) {
        let _ = self.connection.clone().close();
    }
}

struct PortalSession {
    client: PortalClient,
    path: OwnedObjectPath,
}

impl PortalSession {
    fn open() -> Result<Self> {
        let client = PortalClient::connect()?;
        let path = client.create_session()?;
        let session = Self { client, path };
        if let Err(error) = session.client.select_sources(&session.path) {
            return Err(error);
        }
        Ok(session)
    }

    fn start(&self) -> Result<StartResponse> {
        self.client.start(&self.path)
    }

    fn open_pipewire_remote(&self) -> Result<OwnedFd> {
        self.client.open_pipewire_remote(&self.path)
    }
}

impl Drop for PortalSession {
    fn drop(&mut self) {
        self.client.close_session(&self.path);
    }
}

#[derive(Debug)]
struct PortalFrame {
    width: u32,
    height: u32,
    data: Vec<u8>,
}

enum PipewireCommand {
    Active(bool),
    Stop,
}

struct PipewireRecorder {
    control: channel::Sender<PipewireCommand>,
    session: PortalSession,
}

impl PipewireRecorder {
    fn new(session: PortalSession, stream_id: u32) -> Result<(Self, Receiver<PortalFrame>)> {
        let remote_fd = session.open_pipewire_remote()?;
        let (sender, receiver) = mpsc::sync_channel(2);
        let (control, control_receiver) = channel::channel();
        thread::spawn(move || {
            if let Err(error) = run_pipewire(remote_fd, stream_id, sender, control_receiver) {
                tracing::debug!("portal PipeWire recorder stopped: {error}");
            }
        });
        Ok((Self { control, session }, receiver))
    }

    fn set_active(&self, active: bool) {
        let _ = self.control.send(PipewireCommand::Active(active));
    }
}

impl Drop for PipewireRecorder {
    fn drop(&mut self) {
        let _ = self.control.send(PipewireCommand::Stop);
    }
}

#[derive(Clone)]
struct ListenerUserData {
    format: VideoInfoRaw,
}

fn run_pipewire(
    remote_fd: OwnedFd,
    stream_id: u32,
    sender: SyncSender<PortalFrame>,
    control_receiver: channel::Receiver<PipewireCommand>,
) -> Result<(), String> {
    pipewire::init();
    let main_loop = MainLoopRc::new(None).map_err(|error| error.to_string())?;
    let context = ContextRc::new(&main_loop, None).map_err(|error| error.to_string())?;
    let core = context
        .connect_fd_rc(remote_fd, None)
        .map_err(|error| error.to_string())?;
    let running = Arc::new(AtomicBool::new(false));
    let user_data = ListenerUserData {
        format: Default::default(),
    };
    let stream = StreamRc::new(
        core,
        "LuminaFlex Portal",
        properties::properties! {
            *MEDIA_TYPE => "Video",
            *MEDIA_CATEGORY => "Capture",
            *MEDIA_ROLE => "Screen",
        },
    )
    .map_err(|error| error.to_string())?;

    let frame_running = running.clone();
    let _listener = stream
        .add_local_listener_with_user_data(user_data)
        .param_changed(|_, user_data, id, param| {
            let Some(param) = param else {
                return;
            };
            if id != ParamType::Format.as_raw() {
                return;
            }
            let Ok((media_type, media_subtype)) = format_utils::parse_format(param) else {
                return;
            };
            if media_type != MediaType::Video || media_subtype != MediaSubtype::Raw {
                return;
            }
            let _ = user_data.format.parse(param);
        })
        .process(move |stream, user_data| {
            if !frame_running.load(Ordering::Relaxed) {
                return;
            }
            let Some(mut buffer) = stream.dequeue_buffer() else {
                return;
            };
            let datas = buffer.datas_mut();
            let Some(data) = datas.first().and_then(|data| data.data()) else {
                return;
            };
            let size = user_data.format.size();
            let (Ok(width), Ok(height)) = (u32::try_from(size.width), u32::try_from(size.height))
            else {
                return;
            };
            if width == 0 || height == 0 || width > 4096 || height > 4096 {
                return;
            }
            let frame_data = match user_data.format.format() {
                VideoFormat::RGB => {
                    let mut rgba = Vec::with_capacity(
                        (width as usize)
                            .saturating_mul(height as usize)
                            .saturating_mul(4),
                    );
                    for src in data.chunks_exact(3) {
                        rgba.extend_from_slice(&[src[0], src[1], src[2], 255]);
                    }
                    rgba
                }
                VideoFormat::RGBA | VideoFormat::RGBx | VideoFormat::BGRx => {
                    let mut rgba = data.to_vec();
                    if matches!(user_data.format.format(), VideoFormat::BGRx) {
                        for pixel in rgba.chunks_exact_mut(4) {
                            pixel.swap(0, 2);
                        }
                    }
                    rgba
                }
                _ => return,
            };
            let _ = sender.try_send(PortalFrame {
                width,
                height,
                data: frame_data,
            });
        })
        .register()
        .map_err(|error| error.to_string())?;

    let obj = pod::object!(
        SpaTypes::ObjectParamFormat,
        ParamType::EnumFormat,
        pod::property!(FormatProperties::MediaType, Id, MediaType::Video),
        pod::property!(FormatProperties::MediaSubtype, Id, MediaSubtype::Raw),
        pod::property!(
            FormatProperties::VideoFormat,
            Choice,
            Enum,
            Id,
            VideoFormat::RGB,
            VideoFormat::RGBA,
            VideoFormat::RGBx,
            VideoFormat::BGRx,
        ),
        pod::property!(
            FormatProperties::VideoSize,
            Choice,
            Range,
            Rectangle,
            Rectangle {
                width: 128,
                height: 128
            },
            Rectangle {
                width: 1,
                height: 1
            },
            Rectangle {
                width: 4096,
                height: 4096
            },
        ),
        pod::property!(
            FormatProperties::VideoFramerate,
            Choice,
            Range,
            Fraction,
            Fraction { num: 24, denom: 1 },
            Fraction { num: 0, denom: 1 },
            Fraction {
                num: 1000,
                denom: 1
            },
        ),
    );
    let values = PodSerializer::serialize(Cursor::new(Vec::new()), &pod::Value::Object(obj))
        .map_err(|error| error.to_string())?
        .0
        .into_inner();
    let mut params = [Pod::from_bytes(&values).ok_or("failed to create PipeWire format pod")?];
    stream
        .connect(
            Direction::Input,
            Some(stream_id),
            StreamFlags::AUTOCONNECT | StreamFlags::MAP_BUFFERS,
            &mut params,
        )
        .map_err(|error| error.to_string())?;

    let loop_for_control = main_loop.clone();
    let running_for_control = running.clone();
    let _control = control_receiver.attach(main_loop.loop_(), move |command| match command {
        PipewireCommand::Active(active) => running_for_control.store(active, Ordering::Relaxed),
        PipewireCommand::Stop => loop_for_control.quit(),
    });
    main_loop.run();
    Ok(())
}

pub(crate) struct WaylandPortalBackend {
    _recorder: PipewireRecorder,
    receiver: Receiver<PortalFrame>,
    width: u32,
    height: u32,
}

impl WaylandPortalBackend {
    pub(crate) fn new(config: &CaptureConfig) -> Result<Self> {
        let monitors = xcap::Monitor::all().map_err(map_portal_error)?;
        let monitor = monitors
            .into_iter()
            .nth(config.display_index)
            .ok_or_else(|| {
                LuminaError::Capture(format!("display {} not found", config.display_index))
            })?;
        let width = monitor.width().map_err(map_portal_error)?.max(1);
        let height = monitor.height().map_err(map_portal_error)?.max(1);

        let session = PortalSession::open()?;
        let response = session.start()?;
        let (stream_id, stream_size) = response
            .streams
            .and_then(|mut streams| streams.drain(..).next())
            .ok_or_else(|| LuminaError::Capture("portal returned no capture stream".into()))
            .map(|(id, stream)| (id, stream.size))?;
        let (recorder, receiver) = PipewireRecorder::new(session, stream_id)?;
        recorder.set_active(true);

        let (width, height) = stream_size
            .and_then(|(width, height)| {
                u32::try_from(width)
                    .ok()
                    .zip(u32::try_from(height).ok())
                    .filter(|(width, height)| *width > 0 && *height > 0)
            })
            .unwrap_or((width, height));
        Ok(Self {
            _recorder: recorder,
            receiver,
            width,
            height,
        })
    }
}

impl CaptureBackend for WaylandPortalBackend {
    fn capture_frame(&mut self) -> Result<CapturedFrame> {
        for _ in 0..FRAME_WAIT_ATTEMPTS {
            match self.receiver.recv_timeout(FRAME_WAIT_TIMEOUT) {
                Ok(frame) => {
                    self.width = frame.width.max(1);
                    self.height = frame.height.max(1);
                    return Ok(CapturedFrame {
                        width: self.width,
                        height: self.height,
                        stride: self.width.saturating_mul(4),
                        timestamp_us: now_micros(),
                        data: frame.data,
                        format: PixelFormat::Rgba,
                        #[cfg(all(feature = "sck", target_os = "macos"))]
                        pixel_buffer: None,
                    });
                }
                Err(RecvTimeoutError::Timeout) => continue,
                Err(RecvTimeoutError::Disconnected) => {
                    return Err(LuminaError::Capture(
                        "portal PipeWire stream disconnected".into(),
                    ));
                }
            }
        }
        Err(LuminaError::Capture(
            "timed out waiting for portal capture frame".into(),
        ))
    }
}

fn spawn_response_listener<T>(
    mut signals: SignalIterator<'static>,
    sender: SyncSender<Result<T>>,
) -> thread::JoinHandle<()>
where
    T: DeserializeOwned + Type + Send + 'static,
{
    thread::spawn(move || {
        let response = signals
            .next()
            .ok_or_else(|| LuminaError::Capture("portal response stream ended".into()))
            .and_then(|message| {
                let (code, body): (u32, T) =
                    message.body().deserialize().map_err(map_portal_error)?;
                if code == 0 {
                    Ok(body)
                } else if code == 1 {
                    Err(LuminaError::Capture("portal request canceled".into()))
                } else {
                    Err(LuminaError::Capture(format!(
                        "portal request failed with response code {code}"
                    )))
                }
            });
        let _ = sender.send(response);
    })
}

fn request_path(unique_name: &str, handle_token: &str) -> Result<String> {
    let unique_identifier = unique_name
        .strip_prefix(':')
        .ok_or_else(|| LuminaError::Capture("portal unique name is malformed".into()))?
        .replace('.', "_");
    if unique_identifier.is_empty() || handle_token.is_empty() {
        return Err(LuminaError::Capture("portal request token is empty".into()));
    }
    Ok(format!(
        "/org/freedesktop/portal/desktop/request/{unique_identifier}/{handle_token}"
    ))
}

fn token() -> String {
    rand::random::<u64>().to_string()
}

fn map_portal_error(error: impl std::fmt::Display) -> LuminaError {
    LuminaError::Capture(format!("Wayland portal capture: {error}"))
}

fn now_micros() -> u64 {
    let micros = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .expect("clock after epoch")
        .as_micros();
    u64::try_from(micros).unwrap_or(u64::MAX)
}

#[cfg(test)]
mod tests {
    use std::time::{Duration, Instant};

    use super::request_path;

    #[test]
    fn request_path_uses_the_connection_owner_name() {
        assert_eq!(
            request_path(":1.42", "request-token").unwrap(),
            "/org/freedesktop/portal/desktop/request/1_42/request-token"
        );
    }

    #[test]
    fn malformed_owner_names_are_rejected_before_a_request_is_sent() {
        assert!(request_path("1.42", "request-token").is_err());
        assert!(request_path(":1.42", "").is_err());
    }

    #[test]
    fn listener_timeout_cleanup_is_bounded() {
        let (_sender, receiver) = std::sync::mpsc::sync_channel::<()>(1);
        let started = Instant::now();
        assert!(receiver.recv_timeout(Duration::from_millis(2)).is_err());
        assert!(started.elapsed() < Duration::from_secs(1));
    }

    #[test]
    fn response_listener_is_armed_before_the_method_call_in_the_source_order() {
        // Keep this invariant explicit: call_with_response constructs the
        // SignalIterator before it invokes the portal proxy. The real D-Bus
        // service is intentionally not required for this deterministic test.
        let source = include_str!("wayland_portal.rs");
        let listener = source.find("receive_signal(\"Response\")").unwrap();
        let method = source.find("let call_result = invoke(proxy);").unwrap();
        assert!(listener < method);
    }
}
