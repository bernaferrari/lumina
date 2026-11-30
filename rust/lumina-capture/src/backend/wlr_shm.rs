//! CPU-only wlr-screencopy. Never binds DMA-BUF or opens a DRM/EGL device.
//! Every compositor wait has a deadline, including output enumeration.

use std::{
    fs::File,
    os::fd::{AsFd, AsRawFd},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};

use image::{DynamicImage, RgbaImage};
use lumina_core::error::{LuminaError, Result};
use memmap2::MmapMut;
use wayland_client::{
    Connection, Dispatch, EventQueue, Proxy, QueueHandle, WEnum, delegate_noop,
    protocol::{wl_buffer, wl_callback, wl_output, wl_registry, wl_shm, wl_shm_pool},
};
use wayland_protocols_wlr::screencopy::v1::client::{
    zwlr_screencopy_frame_v1 as frame, zwlr_screencopy_manager_v1 as manager,
};

pub(super) use wl_output::Transform;
const WAIT_LIMIT: Duration = Duration::from_secs(2);
const MAX_BUFFER_BYTES: usize = 256 * 1024 * 1024;

#[derive(Clone)]
pub(super) struct OutputInfo {
    pub name: String,
    pub description: String,
    pub physical_size: Size,
    pub transform: Transform,
    global: u32,
    output: wl_output::WlOutput,
}
#[derive(Clone, Copy, Default)]
pub(super) struct Size {
    pub width: u32,
    pub height: u32,
}

#[derive(Clone, Copy, Debug, PartialEq)]
struct Layout {
    format: wl_shm::Format,
    width: u32,
    height: u32,
    stride: u32,
}
impl Layout {
    fn bytes(self) -> Result<usize> {
        let row = self
            .width
            .checked_mul(4)
            .ok_or_else(|| error("frame row overflow"))?;
        let bytes = u64::from(self.stride) * u64::from(self.height);
        if self.width == 0
            || self.height == 0
            || self.width > 16_384
            || self.height > 16_384
            || self.stride < row
            || bytes > MAX_BUFFER_BYTES as u64
            || !matches!(
                self.format,
                wl_shm::Format::Argb8888
                    | wl_shm::Format::Xrgb8888
                    | wl_shm::Format::Abgr8888
                    | wl_shm::Format::Xbgr8888
            )
        {
            return Err(error("unsupported or oversized CPU frame layout"));
        }
        Ok(bytes as usize)
    }
}

#[derive(Default)]
struct State {
    outputs: Vec<OutputInfo>,
    shm: Option<wl_shm::WlShm>,
    manager: Option<manager::ZwlrScreencopyManagerV1>,
    synced: bool,
    frame: FrameState,
    generation: u64,
}
#[derive(Default)]
struct FrameState {
    layout: Option<Layout>,
    buffer_done: bool,
    ready: bool,
    failed: bool,
    inverted: bool,
}
struct Storage {
    layout: Layout,
    file: File,
    memory: MmapMut,
}
impl Storage {
    fn new(layout: Layout) -> Result<Self> {
        let length = layout.bytes()?;
        // Anonymous 0600 file; pixels are never saved to a named path.
        let file = tempfile::tempfile().map_err(error)?;
        file.set_len(length as u64).map_err(error)?;
        // SAFETY: length is validated and file stays alive with the mapping.
        // Read only after compositor Ready; no local mutation during a copy.
        let memory = unsafe { MmapMut::map_mut(&file) }.map_err(error)?;
        Ok(Self {
            layout,
            file,
            memory,
        })
    }
}

pub(super) struct CpuScreencopy {
    connection: Connection,
    queue: EventQueue<State>,
    state: State,
    storage: Option<Storage>,
    cancelled: Option<Arc<AtomicBool>>,
}
impl CpuScreencopy {
    pub fn new() -> Result<Self> {
        Self::new_cancellable(None)
    }

    pub fn new_cancellable(cancelled: Option<Arc<AtomicBool>>) -> Result<Self> {
        let connection = Connection::connect_to_env().map_err(error)?;
        let queue = connection.new_event_queue();
        connection.display().get_registry(&queue.handle(), ());
        let mut capture = Self {
            connection,
            queue,
            state: State::default(),
            storage: None,
            cancelled,
        };
        // First sync discovers globals; second receives the bound output properties.
        capture.refresh_outputs()?;
        capture.refresh_outputs()?;
        if capture.state.shm.is_none() || capture.state.manager.is_none() {
            return Err(error(
                "compositor must support wl_shm and wlr-screencopy v3",
            ));
        }
        Ok(capture)
    }
    pub fn get_all_outputs(&self) -> &[OutputInfo] {
        &self.state.outputs
    }
    pub fn refresh_outputs(&mut self) -> Result<()> {
        self.state.synced = false;
        self.connection.display().sync(&self.queue.handle(), ());
        self.wait_until(Instant::now() + WAIT_LIMIT, |s| s.synced)
    }
    pub fn screenshot_single_output(
        &mut self,
        output: &OutputInfo,
        cursor: bool,
    ) -> Result<DynamicImage> {
        self.state.frame = FrameState::default();
        self.state.generation = self.state.generation.wrapping_add(1);
        let proxy = self
            .state
            .manager
            .as_ref()
            .ok_or_else(|| error("capture manager unavailable"))?
            .capture_output(
                i32::from(cursor),
                &output.output,
                &self.queue.handle(),
                self.state.generation,
            );
        let guard = FrameGuard(proxy);
        let result = self.copy_frame(&guard.0);
        if result.is_err() {
            // A timed-out compositor may still hold its fd. Never reuse that
            // storage for a later frame; the server keeps its own fd alive.
            self.storage = None;
        }
        result
    }
    fn copy_frame(&mut self, proxy: &frame::ZwlrScreencopyFrameV1) -> Result<DynamicImage> {
        let deadline = Instant::now() + WAIT_LIMIT;
        self.wait_until(deadline, |s| s.frame.buffer_done || s.frame.failed)?;
        if self.state.frame.failed {
            return Err(error("compositor rejected CPU capture"));
        }
        let layout =
            self.state.frame.layout.ok_or_else(|| {
                error("no supported shared-memory frame; GPU fallback is disabled")
            })?;
        let bytes = layout.bytes()?;
        if self.storage.as_ref().is_none_or(|s| s.layout != layout) {
            self.storage = Some(Storage::new(layout)?);
        }
        let storage = self
            .storage
            .as_ref()
            .ok_or_else(|| error("shared-memory storage unavailable"))?;
        let shm = self
            .state
            .shm
            .as_ref()
            .ok_or_else(|| error("shared memory unavailable"))?;
        let pool = shm.create_pool(storage.file.as_fd(), bytes as i32, &self.queue.handle(), ());
        let buffer = pool.create_buffer(
            0,
            layout.width as i32,
            layout.height as i32,
            layout.stride as i32,
            layout.format,
            &self.queue.handle(),
            (),
        );
        let _buffer_guard = BufferGuard {
            buffer: buffer.clone(),
            pool,
        };
        proxy.copy(&buffer);
        self.wait_until(deadline, |s| s.frame.ready || s.frame.failed)?;
        if self.state.frame.failed {
            return Err(error("compositor failed CPU frame copy"));
        }
        let storage = self
            .storage
            .as_ref()
            .ok_or_else(|| error("shared-memory storage unavailable"))?;
        let rgba = unpack_rgba(layout, &storage.memory, self.state.frame.inverted)?;
        let image = RgbaImage::from_raw(layout.width, layout.height, rgba)
            .ok_or_else(|| error("invalid RGBA dimensions"))?;
        Ok(DynamicImage::ImageRgba8(image))
    }
    fn wait_until(&mut self, deadline: Instant, done: impl Fn(&State) -> bool) -> Result<()> {
        loop {
            self.queue
                .dispatch_pending(&mut self.state)
                .map_err(error)?;
            if done(&self.state) {
                return Ok(());
            }
            if Instant::now() >= deadline {
                return Err(error("compositor did not respond within 2 seconds"));
            }
            let Some(read) = self.queue.prepare_read() else {
                continue;
            };
            self.connection.flush().map_err(error)?;
            wait_readable(
                read.connection_fd().as_raw_fd(),
                deadline,
                self.cancelled.as_deref(),
            )?;
            read.read().map_err(error)?;
        }
    }
}

// Each frame/pool/buffer is destroyed on success AND every early error path.
struct FrameGuard(frame::ZwlrScreencopyFrameV1);
impl Drop for FrameGuard {
    fn drop(&mut self) {
        self.0.destroy();
    }
}
struct BufferGuard {
    buffer: wl_buffer::WlBuffer,
    pool: wl_shm_pool::WlShmPool,
}
impl Drop for BufferGuard {
    fn drop(&mut self) {
        self.buffer.destroy();
        self.pool.destroy();
    }
}
impl Drop for CpuScreencopy {
    fn drop(&mut self) {
        if let Some(manager) = &self.state.manager {
            manager.destroy();
        }
        for output in &self.state.outputs {
            output.output.release();
        }
    }
}

fn wait_readable(fd: i32, deadline: Instant, cancelled: Option<&AtomicBool>) -> Result<()> {
    loop {
        if cancelled.is_some_and(|flag| flag.load(Ordering::Acquire)) {
            return Err(error("capture cancelled"));
        }
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(error("compositor did not respond within 2 seconds"));
        }
        let millis = remaining.as_millis().clamp(
            1,
            if cancelled.is_some() {
                50
            } else {
                i32::MAX as u128
            },
        ) as i32;
        let mut descriptor = libc::pollfd {
            fd,
            events: libc::POLLIN,
            revents: 0,
        };
        // SAFETY: valid pointer to one pollfd for the duration of the call.
        let status = unsafe { libc::poll(&mut descriptor, 1, millis) };
        if status == 0 {
            continue;
        }
        if status < 0 {
            let io = std::io::Error::last_os_error();
            if io.kind() == std::io::ErrorKind::Interrupted {
                continue;
            }
            return Err(error(io));
        }
        if descriptor.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
            return Err(error("compositor connection closed"));
        }
        if descriptor.revents & libc::POLLIN != 0 {
            return Ok(());
        }
    }
}
fn error(value: impl std::fmt::Display) -> LuminaError {
    LuminaError::Capture(format!("CPU screencopy: {value}"))
}

fn unpack_rgba(layout: Layout, source: &[u8], inverted: bool) -> Result<Vec<u8>> {
    let bytes = layout.bytes()?;
    if source.len() < bytes {
        return Err(error("truncated shared-memory frame"));
    }
    let mut rgba = vec![0; layout.width as usize * layout.height as usize * 4];
    let bgra = matches!(
        layout.format,
        wl_shm::Format::Argb8888 | wl_shm::Format::Xrgb8888
    );
    for y in 0..layout.height as usize {
        let source_y = if inverted {
            layout.height as usize - 1 - y
        } else {
            y
        };
        let row = &source[source_y * layout.stride as usize..][..layout.width as usize * 4];
        let target = &mut rgba[y * layout.width as usize * 4..][..layout.width as usize * 4];
        for (src, dst) in row
            .as_chunks::<4>()
            .0
            .iter()
            .zip(target.as_chunks_mut::<4>().0.iter_mut())
        {
            let pixel = if bgra {
                [src[2], src[1], src[0], 255]
            } else {
                [src[0], src[1], src[2], 255]
            };
            dst.copy_from_slice(&pixel);
        }
    }
    Ok(rgba)
}

impl Dispatch<wl_registry::WlRegistry, ()> for State {
    fn event(
        state: &mut Self,
        registry: &wl_registry::WlRegistry,
        event: wl_registry::Event,
        _: &(),
        _: &Connection,
        qh: &QueueHandle<Self>,
    ) {
        match event {
            wl_registry::Event::Global {
                name,
                interface,
                version,
            } => match interface.as_str() {
                "wl_shm" => state.shm = Some(registry.bind(name, 1, qh, ())),
                "zwlr_screencopy_manager_v1" if version >= 3 => {
                    state.manager = Some(registry.bind(name, 3, qh, ()))
                }
                "wl_output" if version >= 4 => {
                    let output = registry.bind(name, 4, qh, name);
                    state.outputs.push(OutputInfo {
                        name: String::new(),
                        description: String::new(),
                        physical_size: Size::default(),
                        transform: Transform::Normal,
                        global: name,
                        output,
                    });
                }
                _ => (),
            },
            wl_registry::Event::GlobalRemove { name } => {
                state.outputs.retain(|output| {
                    if output.global == name {
                        output.output.release();
                        false
                    } else {
                        true
                    }
                });
            }
            _ => (),
        }
    }
}
impl Dispatch<wl_output::WlOutput, u32> for State {
    fn event(
        state: &mut Self,
        _: &wl_output::WlOutput,
        event: wl_output::Event,
        id: &u32,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        let Some(output) = state.outputs.iter_mut().find(|o| o.global == *id) else {
            return;
        };
        match event {
            wl_output::Event::Name { name } => output.name = name,
            wl_output::Event::Description { description } => output.description = description,
            wl_output::Event::Geometry {
                transform: WEnum::Value(transform),
                ..
            } => output.transform = transform,
            wl_output::Event::Mode {
                flags: WEnum::Value(flags),
                width,
                height,
                ..
            } if flags.contains(wl_output::Mode::Current) => {
                output.physical_size = Size {
                    width: width.max(0) as u32,
                    height: height.max(0) as u32,
                };
            }
            _ => (),
        }
    }
}
impl Dispatch<wl_callback::WlCallback, ()> for State {
    fn event(
        state: &mut Self,
        _: &wl_callback::WlCallback,
        _: wl_callback::Event,
        _: &(),
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        state.synced = true;
    }
}
impl Dispatch<frame::ZwlrScreencopyFrameV1, u64> for State {
    fn event(
        state: &mut Self,
        proxy: &frame::ZwlrScreencopyFrameV1,
        event: frame::Event,
        generation: &u64,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        if *generation != state.generation || !proxy.is_alive() {
            return;
        }
        match event {
            frame::Event::Buffer {
                format: WEnum::Value(format),
                width,
                height,
                stride,
            } => {
                let layout = Layout {
                    format,
                    width,
                    height,
                    stride,
                };
                if layout.bytes().is_ok() {
                    state.frame.layout = Some(layout);
                }
            }
            frame::Event::BufferDone => state.frame.buffer_done = true,
            frame::Event::Ready { .. } => state.frame.ready = true,
            frame::Event::Failed => state.frame.failed = true,
            frame::Event::Flags {
                flags: WEnum::Value(flags),
            } => state.frame.inverted = flags.contains(frame::Flags::YInvert),
            // DMA-BUF formats are deliberately ignored, never bound or copied.
            _ => (),
        }
    }
}
delegate_noop!(State: ignore wl_shm::WlShm);
delegate_noop!(State: ignore wl_shm_pool::WlShmPool);
delegate_noop!(State: ignore wl_buffer::WlBuffer);
delegate_noop!(State: ignore manager::ZwlrScreencopyManagerV1);

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn cancellation_interrupts_a_compositor_that_never_replies() {
        use std::os::unix::net::UnixStream;
        let (socket, _peer) = UnixStream::pair().unwrap();
        let cancelled = Arc::new(AtomicBool::new(false));
        let signal = cancelled.clone();
        let worker = std::thread::spawn(move || {
            std::thread::sleep(Duration::from_millis(10));
            signal.store(true, Ordering::Release);
        });
        let started = Instant::now();
        let failure =
            wait_readable(socket.as_raw_fd(), started + WAIT_LIMIT, Some(&cancelled)).unwrap_err();
        assert!(failure.to_string().contains("cancelled"));
        assert!(started.elapsed() < Duration::from_millis(200));
        worker.join().unwrap();
    }

    #[test]
    fn padded_bgra_rows_and_y_inversion_are_converted_without_padding() {
        let layout = Layout {
            format: wl_shm::Format::Xrgb8888,
            width: 1,
            height: 2,
            stride: 8,
        };
        let bytes = [3, 2, 1, 0, 99, 99, 99, 99, 6, 5, 4, 0, 99, 99, 99, 99];
        assert_eq!(
            unpack_rgba(layout, &bytes, false).unwrap(),
            [1, 2, 3, 255, 4, 5, 6, 255]
        );
        assert_eq!(
            unpack_rgba(layout, &bytes, true).unwrap(),
            [4, 5, 6, 255, 1, 2, 3, 255]
        );
        assert!(unpack_rgba(layout, &bytes[..15], false).is_err());
    }
    #[test]
    fn unsafe_layouts_fail_before_allocation() {
        for (width, height, stride) in [
            (0, 1, 4),
            (2, 1, 4),
            (u32::MAX, 1, 4),
            (16384, 16384, 65536),
        ] {
            assert!(
                Layout {
                    format: wl_shm::Format::Xrgb8888,
                    width,
                    height,
                    stride
                }
                .bytes()
                .is_err()
            );
        }
    }
    #[test]
    fn compositor_wait_times_out_and_detects_disconnect() {
        use std::os::unix::net::UnixStream;
        let (socket, peer) = UnixStream::pair().unwrap();
        let start = Instant::now();
        assert!(
            wait_readable(socket.as_raw_fd(), start + Duration::from_millis(25), None).is_err()
        );
        assert!(start.elapsed() < Duration::from_secs(1));
        drop(peer);
        assert!(wait_readable(socket.as_raw_fd(), Instant::now() + WAIT_LIMIT, None).is_err());
    }
}
