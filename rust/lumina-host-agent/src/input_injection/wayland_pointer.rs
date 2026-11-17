//! Output-bound absolute movement with real Wayland pointer frames.
//! IPC cursor warps in Hyprland 0.56 omit wl_pointer.frame and leave GTK hover stale.
use std::{
    collections::HashMap,
    io,
    os::fd::AsRawFd,
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};
use wayland_client::{
    Connection, Dispatch, EventQueue, QueueHandle, delegate_noop,
    protocol::{wl_callback, wl_output, wl_registry},
};
use wayland_protocols_wlr::virtual_pointer::v1::client::{
    zwlr_virtual_pointer_manager_v1 as manager, zwlr_virtual_pointer_v1 as pointer,
};
const TIMEOUT: Duration = Duration::from_secs(2);
#[derive(Default)]
struct State {
    manager: Option<(u32, manager::ZwlrVirtualPointerManagerV1)>,
    outputs: HashMap<u32, wl_output::WlOutput>,
    names: HashMap<u32, String>,
    pointers: HashMap<u32, pointer::ZwlrVirtualPointerV1>,
}
impl State {
    fn remove_output(&mut self, id: u32) {
        if let Some(pointer) = self.pointers.remove(&id) {
            pointer.destroy();
        }
        self.names.remove(&id);
        if let Some(output) = self.outputs.remove(&id) {
            output.release();
        }
    }
    fn output_id(&self, name: &str) -> io::Result<u32> {
        let mut matching = self
            .names
            .iter()
            .filter(|(_, n)| n.as_str() == name)
            .map(|(id, _)| *id);
        let id = matching.next().ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::NotFound,
                "selected Wayland output is unavailable",
            )
        })?;
        if matching.next().is_some() {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "selected Wayland output name is ambiguous",
            ));
        }
        Ok(id)
    }
}
pub(super) struct WaylandPointer {
    connection: Connection,
    queue: EventQueue<State>,
    state: State,
    placement_pending: Option<u32>,
}
impl WaylandPointer {
    pub(super) fn new() -> io::Result<Self> {
        let connection = connect()?;
        let queue = connection.new_event_queue();
        connection.display().get_registry(&queue.handle(), ());
        let mut this = Self {
            connection,
            queue,
            state: State::default(),
            placement_pending: None,
        };
        // Registry events bind outputs; a second barrier receives their names.
        let deadline = Instant::now() + TIMEOUT;
        this.barrier(deadline)?;
        this.barrier(deadline)?;
        if this.state.manager.is_none() {
            return Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "output-bound Wayland pointer protocol v2 is unavailable",
            ));
        }
        Ok(this)
    }
    pub(super) fn move_on_output(
        &mut self,
        identity: &str,
        x: i32,
        y: i32,
        width: u32,
        height: u32,
    ) -> io::Result<()> {
        let name = output_name(identity)?;
        let (x, y) = coordinates(x, y, width, height)?;
        self.drain_ready_events()?;
        if self.state.output_id(name).is_err() {
            self.barrier(Instant::now() + TIMEOUT)?;
        }
        let manager = &self
            .state
            .manager
            .as_ref()
            .ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::BrokenPipe,
                    "Wayland pointer manager was removed",
                )
            })?
            .1;
        let id = self.state.output_id(name)?;
        if !self.state.pointers.contains_key(&id) {
            let output = self.state.outputs.get(&id).ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::NotFound,
                    "selected Wayland output was removed",
                )
            })?;
            let pointer = manager.create_virtual_pointer_with_output(
                None,
                Some(output),
                &self.queue.handle(),
                (),
            );
            self.state.pointers.insert(id, pointer);
        }
        let pointer = &self.state.pointers[&id];
        pointer.motion_absolute(monotonic_millis()?, x, y, width, height);
        pointer.frame();
        self.placement_pending = Some(id);
        self.connection.flush().map_err(io::Error::other)
    }

    /// uinput edges use a separate connection and must observe Wayland placement.
    pub(super) fn confirm_placement(&mut self) -> io::Result<()> {
        if let Some(output) = self.placement_pending {
            self.barrier(Instant::now() + TIMEOUT)?;
            if !self.state.pointers.contains_key(&output) {
                return Err(io::Error::new(
                    io::ErrorKind::NotFound,
                    "selected Wayland output was removed",
                ));
            }
            self.placement_pending = None;
        }
        Ok(())
    }

    fn drain_ready_events(&mut self) -> io::Result<()> {
        self.queue
            .dispatch_pending(&mut self.state)
            .map_err(io::Error::other)?;
        if let Some(read) = self.queue.prepare_read() {
            let mut fd = libc::pollfd {
                fd: read.connection_fd().as_raw_fd(),
                events: libc::POLLIN,
                revents: 0,
            };
            // SAFETY: the descriptor is initialized and this poll does not wait.
            let result = unsafe { libc::poll(&mut fd, 1, 0) };
            if result < 0 {
                return Err(io::Error::last_os_error());
            }
            if fd.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
                return Err(io::Error::new(
                    io::ErrorKind::BrokenPipe,
                    "Wayland pointer connection closed",
                ));
            }
            if fd.revents & libc::POLLIN != 0 {
                read.read().map_err(io::Error::other)?;
            }
        }
        self.queue
            .dispatch_pending(&mut self.state)
            .map_err(io::Error::other)?;
        Ok(())
    }
    fn barrier(&mut self, deadline: Instant) -> io::Result<()> {
        let done = Arc::new(AtomicBool::new(false));
        let _callback = self
            .connection
            .display()
            .sync(&self.queue.handle(), done.clone());
        while !done.load(Ordering::Acquire) {
            self.queue
                .dispatch_pending(&mut self.state)
                .map_err(io::Error::other)?;
            if done.load(Ordering::Acquire) {
                break;
            }
            let remaining = deadline
                .checked_duration_since(Instant::now())
                .ok_or_else(|| {
                    io::Error::new(
                        io::ErrorKind::TimedOut,
                        "Wayland pointer acknowledgment timed out",
                    )
                })?;
            if let Some(read) = self.queue.prepare_read() {
                self.connection.flush().map_err(io::Error::other)?;
                let mut fd = libc::pollfd {
                    fd: read.connection_fd().as_raw_fd(),
                    events: libc::POLLIN,
                    revents: 0,
                };
                // SAFETY: one initialized descriptor; every wait is deadline bounded.
                let result =
                    unsafe { libc::poll(&mut fd, 1, remaining.as_millis().min(25) as i32) };
                if result < 0 {
                    let e = io::Error::last_os_error();
                    if e.kind() == io::ErrorKind::Interrupted {
                        continue;
                    }
                    return Err(e);
                }
                if fd.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL) != 0 {
                    return Err(io::Error::new(
                        io::ErrorKind::BrokenPipe,
                        "Wayland pointer connection closed",
                    ));
                }
                if result > 0 {
                    read.read().map_err(io::Error::other)?;
                }
            }
        }
        Ok(())
    }
}
impl Drop for WaylandPointer {
    fn drop(&mut self) {
        for (_, p) in self.state.pointers.drain() {
            p.destroy();
        }
        for (_, o) in self.state.outputs.drain() {
            o.release();
        }
        if let Some((_, m)) = self.state.manager.take() {
            m.destroy();
        }
        let _ = self.connection.flush();
    }
}
fn output_name(identity: &str) -> io::Result<&str> {
    identity
        .strip_prefix("name:")
        .filter(|n| !n.is_empty() && n.len() <= 128 && !n.chars().any(char::is_control))
        .ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::InvalidInput,
                "absolute pointer requires a named output",
            )
        })
}
fn monotonic_millis() -> io::Result<u32> {
    let mut time = libc::timespec {
        tv_sec: 0,
        tv_nsec: 0,
    };
    // SAFETY: valid initialized output for the compositor/libinput clock domain.
    if unsafe { libc::clock_gettime(libc::CLOCK_MONOTONIC, &mut time) } != 0 {
        return Err(io::Error::last_os_error());
    }
    Ok((time.tv_sec as u64 * 1000 + time.tv_nsec as u64 / 1_000_000) as u32)
}
fn coordinates(x: i32, y: i32, width: u32, height: u32) -> io::Result<(u32, u32)> {
    if width == 0
        || height == 0
        || width > 65536
        || height > 65536
        || x < 0
        || y < 0
        || x as u32 >= width
        || y as u32 >= height
    {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "pointer position is outside the selected output",
        ));
    }
    Ok((x as u32, y as u32))
}
fn connect() -> io::Result<Connection> {
    if std::env::var_os("WAYLAND_SOCKET").is_some() {
        return Connection::connect_to_env().map_err(io::Error::other);
    }
    use socket2::{Domain, SockAddr, Socket, Type};
    let display = std::env::var_os("WAYLAND_DISPLAY").unwrap_or_else(|| "wayland-0".into());
    let path = std::path::PathBuf::from(display);
    let path = if path.is_absolute() {
        path
    } else {
        std::path::PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR").ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::NotFound,
                "Wayland runtime directory is unavailable",
            )
        })?)
        .join(path)
    };
    let socket = Socket::new(Domain::UNIX, Type::STREAM, None)?;
    socket.set_nonblocking(true)?;
    if let Err(error) = socket.connect(&SockAddr::unix(path)?) {
        if error.kind() != io::ErrorKind::WouldBlock
            && error.raw_os_error() != Some(libc::EINPROGRESS)
        {
            return Err(error);
        }
        let mut fd = libc::pollfd {
            fd: socket.as_raw_fd(),
            events: libc::POLLOUT,
            revents: 0,
        };
        // SAFETY: one initialized descriptor; bounded local socket connection.
        let result = unsafe { libc::poll(&mut fd, 1, TIMEOUT.as_millis() as i32) };
        if result <= 0 {
            return Err(if result == 0 {
                io::Error::new(
                    io::ErrorKind::TimedOut,
                    "Wayland pointer connection timed out",
                )
            } else {
                io::Error::last_os_error()
            });
        }
        if let Some(error) = socket.take_error()? {
            return Err(error);
        }
    }
    let fd: std::os::fd::OwnedFd = socket.into();
    let stream = std::os::unix::net::UnixStream::from(fd);
    Connection::from_socket(stream).map_err(io::Error::other)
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
            } if interface == "zwlr_virtual_pointer_manager_v1" && version >= 2 => {
                state.manager = Some((name, registry.bind(name, 2, qh, ())));
            }
            wl_registry::Event::Global {
                name,
                interface,
                version,
            } if interface == "wl_output" && version >= 4 => {
                state.outputs.insert(name, registry.bind(name, 4, qh, name));
            }
            wl_registry::Event::GlobalRemove { name } => {
                state.remove_output(name);
                if state.manager.as_ref().is_some_and(|(id, _)| *id == name) {
                    for (_, p) in state.pointers.drain() {
                        p.destroy();
                    }
                    if let Some((_, m)) = state.manager.take() {
                        m.destroy();
                    }
                }
            }
            _ => {}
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
        if let wl_output::Event::Name { name } = event {
            state.names.insert(*id, name);
        }
    }
}
impl Dispatch<wl_callback::WlCallback, Arc<AtomicBool>> for State {
    fn event(
        _: &mut Self,
        _: &wl_callback::WlCallback,
        _: wl_callback::Event,
        done: &Arc<AtomicBool>,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        done.store(true, Ordering::Release);
    }
}
delegate_noop!(State: ignore manager::ZwlrVirtualPointerManagerV1);
delegate_noop!(State: ignore pointer::ZwlrVirtualPointerV1);
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn selected_logical_coordinates_keep_exact_extents() {
        assert_eq!(coordinates(480, 270, 1920, 1080).unwrap(), (480, 270));
        assert_eq!(coordinates(1919, 1079, 1920, 1080).unwrap(), (1919, 1079));
        for point in [
            (-1, 0, 1920, 1080),
            (1920, 0, 1920, 1080),
            (0, 1080, 1920, 1080),
            (0, 0, 0, 1080),
        ] {
            assert!(coordinates(point.0, point.1, point.2, point.3).is_err());
        }
        assert_eq!(output_name("name:DP-1").unwrap(), "DP-1");
        assert!(output_name("id:0").is_err());
    }
    #[test]
    fn output_names_never_retarget_a_removed_or_ambiguous_slot() {
        let mut state = State::default();
        state.names.insert(3, "DP-1".into());
        assert_eq!(state.output_id("DP-1").unwrap(), 3);
        state.remove_output(3);
        state.names.insert(3, "DP-2".into());
        assert!(state.output_id("DP-1").is_err());
        state.names.insert(5, "DP-2".into());
        assert!(state.output_id("DP-2").is_err());
    }
}
