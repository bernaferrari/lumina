//! Cursor-only SHM capture. Independent Wayland connection, no DRM/DMA-BUF/EGL.
use lumina_core::{
    error::{LuminaError, Result},
    remote_cursor::{CursorShape, RemoteCursorUpdate, MAX_CURSOR_EDGE},
};
use memmap2::MmapMut;
use std::{
    fs::File,
    os::fd::{AsFd, AsRawFd},
    time::{Duration, Instant},
};
use wayland_client::{
    delegate_noop,
    protocol::{wl_buffer, wl_output, wl_pointer, wl_registry, wl_seat, wl_shm, wl_shm_pool},
    Connection, Dispatch, EventQueue, QueueHandle, WEnum,
};
use wayland_protocols::ext::{
    image_capture_source::v1::client::{
        ext_image_capture_source_v1 as source,
        ext_output_image_capture_source_manager_v1 as sources,
    },
    image_copy_capture::v1::client::{
        ext_image_copy_capture_cursor_session_v1 as cursor,
        ext_image_copy_capture_frame_v1 as frame, ext_image_copy_capture_manager_v1 as manager,
        ext_image_copy_capture_session_v1 as session,
    },
};

#[derive(Default)]
struct State {
    shm: Option<wl_shm::WlShm>,
    manager: Option<manager::ExtImageCopyCaptureManagerV1>,
    sources: Option<sources::ExtOutputImageCaptureSourceManagerV1>,
    seat: Option<wl_seat::WlSeat>,
    pointer: Option<wl_pointer::WlPointer>,
    outputs: Vec<Output>,
    width: u32,
    height: u32,
    format: Option<wl_shm::Format>,
    constraints: bool,
    updating_constraints: bool,
    ready: bool,
    failed: bool,
    stopped: bool,
    visible: bool,
    x: i32,
    y: i32,
    hotspot: (i32, i32),
}
impl State {
    fn begin_constraints(&mut self) {
        if !self.updating_constraints {
            self.updating_constraints = true;
            self.constraints = false;
            // Each batch replaces the advertised formats. Keeping a format
            // from the previous image can attach an unsupported SHM buffer.
            self.format = None;
            self.width = 0;
            self.height = 0;
        }
    }

    fn capture_health(&self) -> Result<()> {
        if self.stopped {
            return Err(error("cursor capture stopped"));
        }
        if self.failed {
            // Reset the optional channel and rebind instead of continuing to
            // publish the preceding shape after an unsuccessful capture.
            return Err(error("cursor frame capture failed"));
        }
        if self.constraints && self.format.is_none() {
            return Err(error("cursor has no supported SHM format"));
        }
        Ok(())
    }
}
struct Output {
    id: u32,
    proxy: wl_output::WlOutput,
    name: String,
    width: i32,
    height: i32,
    scale: i32,
    rotated: bool,
}
struct Buffer {
    _file: File,
    memory: MmapMut,
    proxy: wl_buffer::WlBuffer,
    pool: wl_shm_pool::WlShmPool,
    width: u32,
    height: u32,
    format: wl_shm::Format,
}
impl Drop for Buffer {
    fn drop(&mut self) {
        self.proxy.destroy();
        self.pool.destroy();
    }
}
struct Pending {
    frame: frame::ExtImageCopyCaptureFrameV1,
    buffer: Buffer,
}
impl Drop for Pending {
    fn drop(&mut self) {
        self.frame.destroy();
    }
}

pub struct CursorCapture {
    connection: Connection,
    queue: EventQueue<State>,
    state: State,
    _source: source::ExtImageCaptureSourceV1,
    cursor: cursor::ExtImageCopyCaptureCursorSessionV1,
    session: session::ExtImageCopyCaptureSessionV1,
    pending: Option<Pending>,
    display_index: u32,
    output_id: u32,
    image: crate::cursor_image::CursorImage,
    last: Option<RemoteCursorUpdate>,
    opened: Instant,
    theme: crate::cursor_theme::ThemeCursors,
}
impl CursorCapture {
    pub fn new(display_index: usize) -> Result<Self> {
        Self::open(display_index, None)
    }

    pub fn for_output(display_index: usize, name: &str) -> Result<Self> {
        Self::open(display_index, Some(name))
    }

    fn open(display_index: usize, name: Option<&str>) -> Result<Self> {
        let connection = Connection::connect_to_env().map_err(error)?;
        let mut queue = connection.new_event_queue();
        let mut state = State::default();
        connection.display().get_registry(&queue.handle(), ());
        // A bounded roundtrip: the worker never parks indefinitely in initialization.
        for _ in 0..2 {
            let done = std::sync::Arc::new(std::sync::atomic::AtomicBool::new(false));
            connection.display().sync(&queue.handle(), done.clone());
            let deadline = Instant::now() + Duration::from_secs(2);
            while !done.load(std::sync::atomic::Ordering::Acquire) {
                dispatch(
                    &connection,
                    &mut queue,
                    &mut state,
                    Duration::from_millis(50),
                )?;
                if Instant::now() >= deadline {
                    return Err(error("cursor initialization timed out"));
                }
            }
        }
        state.outputs.sort_by(|a, b| a.name.cmp(&b.name));
        let selected_index = match name {
            Some(name) => state.outputs.iter().position(|output| output.name == name),
            None => state.outputs.get(display_index).map(|_| display_index),
        }
        .ok_or_else(|| error("selected cursor output unavailable"))?;
        let output = &state.outputs[selected_index];
        if output.width <= 0 || output.height <= 0 || output.scale <= 0 {
            return Err(error("invalid cursor output geometry"));
        }
        let output_id = output.id;
        let qh = queue.handle();
        let src = state
            .sources
            .as_ref()
            .ok_or_else(|| error("cursor source protocol unavailable"))?
            .create_source(&output.proxy, &qh, ());
        let cur = state
            .manager
            .as_ref()
            .ok_or_else(|| error("cursor capture protocol unavailable"))?
            .create_pointer_cursor_session(
                &src,
                state
                    .pointer
                    .as_ref()
                    .ok_or_else(|| error("pointer unavailable"))?,
                &qh,
                (),
            );
        let session = cur.get_capture_session(&qh, ());
        if state.shm.is_none() {
            return Err(error("cursor SHM unavailable"));
        }
        Ok(Self {
            connection,
            queue,
            state,
            _source: src,
            cursor: cur,
            session,
            pending: None,
            display_index: selected_index as u32,
            output_id,
            image: Default::default(),
            last: None,
            opened: Instant::now(),
            theme: Default::default(),
        })
    }
    /// Returns a complete latest snapshot only when something changes. One frame
    /// may be outstanding; waiting for cursor damage never blocks desktop capture.
    pub fn poll(&mut self) -> Result<Option<RemoteCursorUpdate>> {
        dispatch(
            &self.connection,
            &mut self.queue,
            &mut self.state,
            Duration::from_millis(16),
        )?;
        if !self.image.has_image() && self.opened.elapsed() >= Duration::from_secs(3) {
            return Err(error("compositor delivered no cursor image"));
        }
        self.state.capture_health()?;
        if self.state.ready {
            self.state.ready = false;
            if let Some(p) = self.pending.take() {
                let shape = CursorShape {
                    width: p.buffer.width,
                    height: p.buffer.height,
                    // Hotspot metadata is independent of frame readiness. Validate
                    // pixels now, then bind the latest hotspot in CursorImage.
                    hotspot_x: 0,
                    hotspot_y: 0,
                    rgba: straight_rgba(&p.buffer.memory, p.buffer.format)?,
                };
                shape.validate()?;
                self.image.ready(shape, self.state.hotspot, |image| {
                    self.theme
                        .matching(image.width, image.height, image.hotspot_x, image.hotspot_y)
                });
            }
        }
        if self.pending.is_none()
            && self.state.constraints
            && self.state.width > 0
            && self.state.height > 0
        {
            self.pending = Some(self.capture()?);
        }
        let output = self
            .state
            .outputs
            .iter()
            .find(|o| o.id == self.output_id)
            .ok_or_else(|| error("cursor output removed"))?;
        if output.width <= 0 || output.height <= 0 || output.scale <= 0 {
            return Err(error("invalid cursor output geometry"));
        }
        let (width, height) = if output.rotated {
            (output.height, output.width)
        } else {
            (output.width, output.height)
        };
        let logical_size = (
            width as f32 / output.scale as f32,
            height as f32 / output.scale as f32,
        );
        let mut update = RemoteCursorUpdate {
            display_index: self.display_index,
            visible: self.state.visible,
            x: self.state.x as f32 / logical_size.0,
            y: self.state.y as f32 / logical_size.1,
            shape: self.image.snapshot(self.state.hotspot, |image| {
                self.theme
                    .matching(image.width, image.height, image.hotspot_x, image.hotspot_y)
            }),
            reset: false,
        };
        // A Leave must still hide the preceding pointer while a replacement
        // raster waits for its matching hotspot. Keep snapshots self-contained
        // for viewers that subscribe after that Leave.
        if !update.visible && update.shape.is_none() {
            update.shape = self.last.as_ref().and_then(|last| last.shape.clone());
        }
        // Do not publish a guessed arrow before the first actual compositor image.
        if update.shape.is_none() || self.last.as_ref() == Some(&update) {
            return Ok(None);
        }
        self.last = Some(update.clone());
        Ok(Some(update))
    }
    fn capture(&mut self) -> Result<Pending> {
        let s = &self.state;
        if s.width > MAX_CURSOR_EDGE || s.height > MAX_CURSOR_EDGE {
            return Err(error("oversized cursor"));
        }
        let format = s
            .format
            .ok_or_else(|| error("cursor has no supported SHM format"))?;
        let bytes = (s.width * s.height * 4) as usize;
        let file = tempfile::tempfile().map_err(error)?;
        file.set_len(bytes as u64).map_err(error)?;
        // SAFETY: bounded anonymous backing file remains alive until Ready/drop.
        let memory = unsafe { MmapMut::map_mut(&file) }.map_err(error)?;
        let qh = self.queue.handle();
        let pool = s
            .shm
            .as_ref()
            .ok_or_else(|| error("cursor SHM lost"))?
            .create_pool(file.as_fd(), bytes as i32, &qh, ());
        let proxy = pool.create_buffer(
            0,
            s.width as i32,
            s.height as i32,
            (s.width * 4) as i32,
            format,
            &qh,
            (),
        );
        let frame = self.session.create_frame(&qh, ());
        frame.attach_buffer(&proxy);
        frame.damage_buffer(0, 0, s.width as i32, s.height as i32);
        frame.capture();
        self.connection.flush().map_err(error)?;
        Ok(Pending {
            frame,
            buffer: Buffer {
                _file: file,
                memory,
                proxy,
                pool,
                width: s.width,
                height: s.height,
                format,
            },
        })
    }
}
impl Drop for CursorCapture {
    fn drop(&mut self) {
        self.pending = None;
        self.session.destroy();
        self.cursor.destroy();
        self._source.destroy();
    }
}
fn error(e: impl std::fmt::Display) -> LuminaError {
    LuminaError::Capture(format!("cursor SHM: {e}"))
}
fn dispatch(
    c: &Connection,
    q: &mut EventQueue<State>,
    s: &mut State,
    timeout: Duration,
) -> Result<()> {
    q.dispatch_pending(s).map_err(error)?;
    if let Some(read) = q.prepare_read() {
        c.flush().map_err(error)?;
        let mut fd = libc::pollfd {
            fd: read.connection_fd().as_raw_fd(),
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: points to one initialized pollfd; timeout is bounded.
        let n = unsafe { libc::poll(&mut fd, 1, timeout.as_millis().min(50) as i32) };
        if n < 0 {
            let e = std::io::Error::last_os_error();
            if e.kind() != std::io::ErrorKind::Interrupted {
                return Err(error(e));
            }
        }
        if fd.revents & (libc::POLLHUP | libc::POLLERR | libc::POLLNVAL) != 0 {
            return Err(error("cursor socket closed"));
        }
        if n > 0 {
            read.read().map_err(error)?;
        }
    }
    q.dispatch_pending(s).map_err(error)?;
    Ok(())
}
fn straight_rgba(bytes: &[u8], format: wl_shm::Format) -> Result<Vec<u8>> {
    let bgra = matches!(format, wl_shm::Format::Argb8888 | wl_shm::Format::Xrgb8888);
    let opaque = matches!(format, wl_shm::Format::Xrgb8888 | wl_shm::Format::Xbgr8888);
    if !matches!(
        format,
        wl_shm::Format::Argb8888
            | wl_shm::Format::Xrgb8888
            | wl_shm::Format::Abgr8888
            | wl_shm::Format::Xbgr8888
    ) || !bytes.len().is_multiple_of(4)
    {
        return Err(error("unsupported cursor pixels"));
    }
    Ok(bytes
        .as_chunks::<4>()
        .0
        .iter()
        .flat_map(|p| {
            let a = if opaque { 255 } else { p[3] };
            let channel = |v: u8| {
                if a == 0 {
                    0
                } else {
                    ((v as u32 * 255 + a as u32 / 2) / a as u32).min(255) as u8
                }
            };
            [
                channel(p[if bgra { 2 } else { 0 }]),
                channel(p[1]),
                channel(p[if bgra { 0 } else { 2 }]),
                a,
            ]
        })
        .collect())
}
impl Dispatch<wl_registry::WlRegistry, ()> for State {
    fn event(
        s: &mut Self,
        r: &wl_registry::WlRegistry,
        e: wl_registry::Event,
        _: &(),
        _: &Connection,
        q: &QueueHandle<Self>,
    ) {
        if let wl_registry::Event::GlobalRemove { name } = e {
            s.outputs.retain(|o| o.id != name);
            return;
        }
        if let wl_registry::Event::Global {
            name,
            interface,
            version,
        } = e
        {
            match interface.as_str() {
                "wl_shm" => s.shm = Some(r.bind(name, 1, q, ())),
                "wl_seat" if s.seat.is_none() => s.seat = Some(r.bind(name, version.min(7), q, ())),
                "ext_image_copy_capture_manager_v1" => s.manager = Some(r.bind(name, 1, q, ())),
                "ext_output_image_capture_source_manager_v1" => {
                    s.sources = Some(r.bind(name, 1, q, ()))
                }
                "wl_output" if version >= 4 => s.outputs.push(Output {
                    id: name,
                    proxy: r.bind(name, 4, q, name),
                    name: String::new(),
                    width: 0,
                    height: 0,
                    scale: 1,
                    rotated: false,
                }),
                _ => (),
            }
        }
    }
}
impl Dispatch<wl_seat::WlSeat, ()> for State {
    fn event(
        s: &mut Self,
        seat: &wl_seat::WlSeat,
        e: wl_seat::Event,
        _: &(),
        _: &Connection,
        q: &QueueHandle<Self>,
    ) {
        if let wl_seat::Event::Capabilities {
            capabilities: WEnum::Value(c),
        } = e
        {
            if c.contains(wl_seat::Capability::Pointer) && s.pointer.is_none() {
                s.pointer = Some(seat.get_pointer(q, ()));
            }
        }
    }
}
impl Dispatch<wl_output::WlOutput, u32> for State {
    fn event(
        s: &mut Self,
        _: &wl_output::WlOutput,
        e: wl_output::Event,
        id: &u32,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if let Some(o) = s.outputs.iter_mut().find(|o| o.id == *id) {
            match e {
                wl_output::Event::Name { name } => o.name = name,
                wl_output::Event::Mode {
                    width,
                    height,
                    flags: WEnum::Value(flags),
                    ..
                } if flags.contains(wl_output::Mode::Current) => {
                    o.width = width;
                    o.height = height;
                }
                wl_output::Event::Scale { factor } => o.scale = factor,
                wl_output::Event::Geometry {
                    transform: WEnum::Value(t),
                    ..
                } => {
                    o.rotated = matches!(
                        t,
                        wl_output::Transform::_90
                            | wl_output::Transform::_270
                            | wl_output::Transform::Flipped90
                            | wl_output::Transform::Flipped270
                    )
                }
                _ => (),
            }
        }
    }
}
impl
    Dispatch<
        wayland_client::protocol::wl_callback::WlCallback,
        std::sync::Arc<std::sync::atomic::AtomicBool>,
    > for State
{
    fn event(
        _: &mut Self,
        _: &wayland_client::protocol::wl_callback::WlCallback,
        _: wayland_client::protocol::wl_callback::Event,
        done: &std::sync::Arc<std::sync::atomic::AtomicBool>,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        done.store(true, std::sync::atomic::Ordering::Release);
    }
}
impl Dispatch<cursor::ExtImageCopyCaptureCursorSessionV1, ()> for State {
    fn event(
        s: &mut Self,
        _: &cursor::ExtImageCopyCaptureCursorSessionV1,
        e: cursor::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match e {
            cursor::Event::Enter => s.visible = true,
            cursor::Event::Leave => s.visible = false,
            cursor::Event::Position { x, y } => {
                s.x = x;
                s.y = y;
            }
            cursor::Event::Hotspot { x, y } => s.hotspot = (x, y),
            _ => (),
        }
    }
}
impl Dispatch<session::ExtImageCopyCaptureSessionV1, ()> for State {
    fn event(
        s: &mut Self,
        _: &session::ExtImageCopyCaptureSessionV1,
        e: session::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match e {
            session::Event::BufferSize { width, height } => {
                s.begin_constraints();
                s.width = width;
                s.height = height;
            }
            session::Event::ShmFormat { format } => {
                s.begin_constraints();
                if let WEnum::Value(f) = format {
                    if matches!(
                        f,
                        wl_shm::Format::Argb8888
                            | wl_shm::Format::Abgr8888
                            | wl_shm::Format::Xrgb8888
                            | wl_shm::Format::Xbgr8888
                    ) {
                        s.format = Some(f);
                    }
                }
            }
            session::Event::DmabufDevice { .. } | session::Event::DmabufFormat { .. } => {
                s.begin_constraints();
            }
            session::Event::Done => {
                s.updating_constraints = false;
                s.constraints = true;
            }
            session::Event::Stopped => s.stopped = true,
            _ => (),
        }
    }
}
impl Dispatch<frame::ExtImageCopyCaptureFrameV1, ()> for State {
    fn event(
        s: &mut Self,
        _: &frame::ExtImageCopyCaptureFrameV1,
        e: frame::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match e {
            frame::Event::Ready => s.ready = true,
            frame::Event::Failed { .. } => s.failed = true,
            _ => (),
        }
    }
}
delegate_noop!(State: ignore wl_shm::WlShm);
delegate_noop!(State: ignore wl_shm_pool::WlShmPool);
delegate_noop!(State: ignore wl_buffer::WlBuffer);
delegate_noop!(State: ignore wl_pointer::WlPointer);
delegate_noop!(State: ignore source::ExtImageCaptureSourceV1);
delegate_noop!(State: ignore sources::ExtOutputImageCaptureSourceManagerV1);
delegate_noop!(State: ignore manager::ExtImageCopyCaptureManagerV1);
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn preserves_alpha_and_unpremultiplies() {
        assert_eq!(
            straight_rgba(&[32, 64, 128, 128, 0, 0, 0, 0], wl_shm::Format::Argb8888).unwrap(),
            [255, 128, 64, 128, 0, 0, 0, 0]
        );
    }
    #[test]
    fn replacement_constraints_do_not_reuse_previous_shm_format() {
        let mut state = State {
            constraints: true,
            width: 24,
            height: 24,
            format: Some(wl_shm::Format::Argb8888),
            ..State::default()
        };
        state.begin_constraints();
        assert!(!state.constraints);
        assert!(state.format.is_none());
        state.format = Some(wl_shm::Format::Abgr8888);
        // Buffer size can arrive after the format in the same unordered batch.
        state.begin_constraints();
        state.width = 32;
        state.height = 32;
        assert_eq!(state.format, Some(wl_shm::Format::Abgr8888));
        state.updating_constraints = false;
        state.constraints = true;
        assert!(state.capture_health().is_ok());
        state.begin_constraints();
        state.updating_constraints = false;
        state.constraints = true;
        assert!(
            state.capture_health().is_err(),
            "DMA-BUF-only replacement must reset optional cursor capture"
        );
    }
    #[test]
    fn unsuccessful_frame_resets_optional_capture() {
        let state = State {
            failed: true,
            ..State::default()
        };
        assert!(state.capture_health().is_err());
    }
}
