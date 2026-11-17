//! Headless end-to-end session loop: the real `lumina-host-agent` binary and
//! the real native viewer engine (`lumina-ffi`, the same API the Kotlin
//! clients drive), over loopback QUIC.
//!
//! Only two seams differ from a shipping host, both behind the test-only
//! `e2e-test-hooks` feature: frames come from a synthetic test pattern instead
//! of a compositor, and injected input is recorded to a file instead of being
//! delivered to the OS. Everything in between is production code: pairing
//! export and certificate pinning, the authenticated E2EE handshake, viewer
//! admission, capture fan-out, AV1 encode, video transport, decode, control
//! dispatch, input permissions and mapping, and session teardown.
//!
//! The loop, run twice against a host that admits a single viewer so a leaked
//! slot fails the second pass:
//!   pair -> connect -> decoded frames match the pattern -> input reaches the
//!   host sink exactly -> disconnect -> host reports zero viewers.
//!
//! Run: `cargo test -p lumina-host-agent --features e2e-test-hooks --test e2e_session_loop`
//! Real-desktop coverage stays in shared/engine NativeVisualInputAcceptanceTest.

use std::fs;
use std::io::{BufRead, BufReader};
use std::net::UdpSocket;
use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::Mutex;
use std::sync::mpsc::{self, Receiver, Sender};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use base64::Engine as _;
use lumina_core::capabilities::{CapabilitySet, TransportKind, VideoCodec};
use lumina_ffi::{
    AudioCallback, ChatCallback, ClipboardCallback, CollabCallback, FileTransferCallback,
    FrameCallback, LuminaFileTransfer, LuminaVideoFrame, NativeViewerSession,
};
use serde_json::{Value, json};

const HOST_BIN: &str = env!("CARGO_BIN_EXE_lumina-host-agent");
const WIDTH: u32 = 320;
/// The smallest stream profile session negotiation accepts (320x240).
const HEIGHT: u32 = 240;
const DEVICE_ID: &str = "e2e-viewer";
const STEP_TIMEOUT: Duration = Duration::from_secs(30);
/// Same constants as lumina_capture::TestPattern; the host renders them.
const LEFT_RGB: [u8; 3] = [32, 192, 32];
const RIGHT_RGB: [u8; 3] = [32, 32, 192];
/// AV1 at a low bitrate is lossy; flat regions stay well within this.
const CHANNEL_TOLERANCE: i32 = 40;

struct Workspace {
    root: PathBuf,
}

impl Workspace {
    fn new() -> Self {
        let root = std::env::temp_dir().join(format!(
            "lumina-e2e-{}-{}",
            std::process::id(),
            SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        let _ = fs::remove_dir_all(&root);
        fs::create_dir_all(root.join("home")).unwrap();
        fs::create_dir_all(root.join("identity")).unwrap();
        Self { root }
    }
    fn path(&self, name: &str) -> PathBuf {
        self.root.join(name)
    }
}

impl Drop for Workspace {
    fn drop(&mut self) {
        if !std::thread::panicking() {
            let _ = fs::remove_dir_all(&self.root);
        } else {
            eprintln!("e2e workspace kept for inspection: {}", self.root.display());
        }
    }
}

/// The host process this test started. Only this child is ever signalled.
struct Host {
    child: Child,
    log: PathBuf,
}

impl Host {
    fn log(&self) -> String {
        fs::read_to_string(&self.log).unwrap_or_default()
    }
}

impl Drop for Host {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
        if std::thread::panicking() {
            eprintln!("---- host log ----\n{}", self.log());
        }
    }
}

/// A command isolated from the developer's desktop and configuration.
fn host_command(workspace: &Workspace) -> Command {
    let mut command = Command::new(HOST_BIN);
    command
        .env("HOME", workspace.path("home"))
        .env("XDG_CONFIG_HOME", workspace.path("home/.config"))
        .env("XDG_DATA_HOME", workspace.path("home/.local/share"))
        .env("XDG_STATE_HOME", workspace.path("home/.local/state"))
        .env("RUST_LOG", "lumina=debug,info")
        .env_remove("DISPLAY")
        .env_remove("WAYLAND_DISPLAY")
        .env_remove("HYPRLAND_INSTANCE_SIGNATURE")
        .env_remove("XDG_SESSION_TYPE")
        .env_remove("LUMINA_RELAY_URL")
        .current_dir(&workspace.root);
    command
}

fn identity_args(workspace: &Workspace) -> Vec<String> {
    vec![
        "--identity-dir".into(),
        workspace.path("identity").display().to_string(),
        "--trust-store".into(),
        workspace
            .path("identity/device-trust.json")
            .display()
            .to_string(),
        "--cert-out".into(),
        workspace.path("host-cert.der").display().to_string(),
        "--host-name".into(),
        "e2e-host".into(),
    ]
}

fn free_udp_port() -> u16 {
    UdpSocket::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap()
        .port()
}

struct Invitation {
    credential: String,
    fingerprint_hex: String,
    device_id: String,
    permissions: Vec<String>,
}

/// Pair exactly as `lumina-host-agent share pair` does, through the CLI.
fn export_pairing(workspace: &Workspace, address: &str) -> Invitation {
    export_pairing_as(workspace, address, DEVICE_ID)
}

fn export_pairing_as(workspace: &Workspace, address: &str, device_id: &str) -> Invitation {
    let invitation_path = workspace.path("invitation.txt");
    let output = host_command(workspace)
        .args(identity_args(workspace))
        .args(["--export-pairing", &invitation_path.display().to_string()])
        .args(["--pairing-device-id", device_id])
        .args(["--pairing-device-name", "End-to-end viewer"])
        .args(["--advertise-address", address])
        .output()
        .expect("run pairing export");
    assert!(
        output.status.success(),
        "pairing export failed: {}",
        String::from_utf8_lossy(&output.stderr)
    );
    let raw = fs::read_to_string(&invitation_path).unwrap();
    let url = url::Url::parse(raw.trim()).expect("invitation is a URL");
    assert_eq!((url.scheme(), url.host_str()), ("lumina", Some("pair")));
    let field = |name: &str| {
        url.query_pairs()
            .find(|(key, _)| key == name)
            .map(|(_, value)| value.into_owned())
            .unwrap_or_else(|| panic!("invitation lacks {name}"))
    };
    assert_eq!(field("a"), address);
    let fingerprint = base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(field("f"))
        .expect("fingerprint is base64url");
    assert_eq!(fingerprint.len(), 32, "SHA-256 certificate fingerprint");
    Invitation {
        credential: field("c"),
        fingerprint_hex: fingerprint.iter().map(|b| format!("{b:02x}")).collect(),
        device_id: field("d"),
        permissions: field("p").split(',').map(str::to_owned).collect(),
    }
}

fn start_host(workspace: &Workspace, port: u16, desktop: bool) -> Host {
    let log = workspace.path("host.log");
    let stdout = fs::File::create(&log).unwrap();
    let stderr = stdout.try_clone().unwrap();
    let mut command = host_command(workspace);
    if desktop {
        for name in [
            "WAYLAND_DISPLAY",
            "HYPRLAND_INSTANCE_SIGNATURE",
            "XDG_SESSION_TYPE",
        ] {
            command.env(name, std::env::var_os(name).expect(name));
        }
    }
    let child = command
        .args(identity_args(workspace))
        .args(["--bind", &format!("127.0.0.1:{port}")])
        .args(["--no-nearby", "--require-pairing", "--disable-clipboard"])
        .args(["--max-viewers", if desktop { "2" } else { "1" }])
        .args([
            "--sharing-state",
            &workspace.path("state.json").display().to_string(),
        ])
        .args(["--source", if desktop { "screen" } else { "test-pattern" }])
        .args([
            "--test-input-log",
            &workspace.path("input.jsonl").display().to_string(),
        ])
        .args(["--codec", "av1", "--encoder", "cpu", "--fps", "20"])
        .args(["--bitrate-kbps", "1500"])
        .args([
            "--max-width",
            &WIDTH.to_string(),
            "--max-height",
            &HEIGHT.to_string(),
        ])
        .stdout(Stdio::from(stdout))
        .stderr(Stdio::from(stderr))
        .spawn()
        .expect("spawn host agent");
    let mut host = Host { child, log };
    wait_for(STEP_TIMEOUT, "host to publish its sharing state", || {
        if let Some(status) = host.child.try_wait().unwrap() {
            panic!("host exited early with {status}:\n{}", host.log());
        }
        sharing_state(workspace).filter(|state| state["port"] == json!(port))
    });
    host
}

fn sharing_state(workspace: &Workspace) -> Option<Value> {
    serde_json::from_slice(&fs::read(workspace.path("state.json")).ok()?).ok()
}

fn wait_for<T>(timeout: Duration, what: &str, mut probe: impl FnMut() -> Option<T>) -> T {
    let deadline = Instant::now() + timeout;
    loop {
        if let Some(value) = probe() {
            return value;
        }
        assert!(Instant::now() < deadline, "timed out waiting for {what}");
        std::thread::sleep(Duration::from_millis(50));
    }
}

struct Frames(Mutex<Sender<LuminaVideoFrame>>);

impl FrameCallback for Frames {
    fn on_frame(&self, frame: LuminaVideoFrame) {
        let _ = self.0.lock().unwrap().send(frame);
    }
}

/// The control pump also routes companion replies (the control lease). This
/// test asserts on none of its other callbacks.
struct IgnoredControl;

impl ClipboardCallback for IgnoredControl {
    fn on_clipboard(&self, _text: String) {}
    fn on_clipboard_image(&self, _mime_type: String, _data: Vec<u8>) {}
}
impl FileTransferCallback for IgnoredControl {
    fn on_transfers_changed(&self, _transfers: Vec<LuminaFileTransfer>) {}
}
impl CollabCallback for IgnoredControl {
    fn on_cursor(&self, _id: String, _name: String, _x: f32, _y: f32, _active: bool) {}
    fn on_participant(&self, _id: String, _name: String, _joined: bool) {}
}
impl AudioCallback for IgnoredControl {
    fn on_audio_frame(&self, _timestamp_us: u64, _rate: u32, _channels: u8, _samples: Vec<u8>) {}
}
impl ChatCallback for IgnoredControl {
    fn on_chat(&self, _text: String, _from_host: bool, _timestamp_us: u64) {}
}

fn rgb_at(frame: &LuminaVideoFrame, x: u32, y: u32) -> [u8; 3] {
    let offset = (y * frame.stride + x * 4) as usize;
    [
        frame.data[offset],
        frame.data[offset + 1],
        frame.data[offset + 2],
    ]
}

fn close_to(actual: [u8; 3], expected: [u8; 3]) -> bool {
    actual
        .iter()
        .zip(expected)
        .all(|(a, e)| (i32::from(*a) - i32::from(e)).abs() <= CHANNEL_TOLERANCE)
}

/// A decoded frame proves the full media path only if its pixels are the
/// pattern the host rendered, not merely that some bytes arrived.
fn frame_matches_pattern(frame: &LuminaVideoFrame) -> bool {
    if (frame.width, frame.height) != (WIDTH, HEIGHT)
        || frame.stride < WIDTH * 4
        || frame.data.len() < (frame.stride * HEIGHT) as usize
    {
        return false;
    }
    let lower = HEIGHT * 3 / 4;
    [WIDTH / 8, WIDTH / 4, WIDTH * 3 / 8]
        .into_iter()
        .all(|x| close_to(rgb_at(frame, x, lower), LEFT_RGB))
        && [WIDTH * 5 / 8, WIDTH * 3 / 4, WIDTH * 7 / 8]
            .into_iter()
            .all(|x| close_to(rgb_at(frame, x, lower), RIGHT_RGB))
}

fn await_pattern_frames(frames: &Receiver<LuminaVideoFrame>, count: usize) -> u64 {
    let deadline = Instant::now() + STEP_TIMEOUT;
    let mut matched = 0;
    let mut last_timestamp = None;
    while matched < count {
        let remaining = deadline.saturating_duration_since(Instant::now());
        let frame = frames
            .recv_timeout(remaining)
            .unwrap_or_else(|_| panic!("only {matched}/{count} decoded pattern frames arrived"));
        if frame_matches_pattern(&frame) {
            if let Some(previous) = last_timestamp {
                assert!(frame.timestamp_us > previous, "frames must advance");
            }
            last_timestamp = Some(frame.timestamp_us);
            matched += 1;
        }
    }
    last_timestamp.unwrap()
}

fn recorded_input(workspace: &Workspace) -> Vec<Value> {
    let Ok(file) = fs::File::open(workspace.path("input.jsonl")) else {
        return Vec::new();
    };
    BufReader::new(file)
        .lines()
        .map(|line| serde_json::from_str(&line.unwrap()).expect("recorded input is JSON"))
        .collect()
}

fn assert_lease_applied(kind: &str, response: &Value) {
    let failed = response.get("error").is_some()
        || response.get("ok") == Some(&json!(false))
        || response.get("status").and_then(Value::as_str) == Some("rejected");
    assert!(!failed, "{kind} was refused: {response}");
    println!("{kind}: {response}");
}

fn capabilities(port: u16, cert: &Path) -> String {
    let caps = CapabilitySet {
        transport: TransportKind::Quic,
        video_codec: VideoCodec::Av1,
        bidirectional_audio: false,
        max_fps: 20,
        max_width: WIDTH,
        max_height: HEIGHT,
        bitrate_kbps: 1500,
        color_space: "SRGB".into(),
        ..CapabilitySet::default()
    };
    let mut value = serde_json::to_value(caps).unwrap();
    value["host_addr"] = json!(format!("127.0.0.1:{port}"));
    value["cert_path"] = json!(cert.display().to_string());
    value.to_string()
}

/// One complete viewer session. Returns the input events the host recorded
/// for it, in order.
fn run_session(
    workspace: &Workspace,
    host: &Host,
    port: u16,
    pass: usize,
    invitation: &Invitation,
) -> Vec<Value> {
    let cert = workspace.path("identity/host-cert.der");
    let session = NativeViewerSession::open(
        format!("e2e-session-{pass}"),
        None,
        capabilities(port, &cert),
    )
    .expect("open native viewer session");
    session
        .set_credential(Some(invitation.credential.clone()))
        .unwrap();
    session.connect().unwrap_or_else(|error| {
        panic!("viewer connect failed: {error:?}\n{}", host.log());
    });
    assert!(session.is_connected());
    assert_eq!(
        session.connected_endpoint().as_deref(),
        Some(format!("127.0.0.1:{port}").as_str())
    );
    assert_eq!(session.negotiated_video_codec().as_deref(), Some("AV1"));

    session
        .start_control_pump(
            Box::new(IgnoredControl),
            Box::new(IgnoredControl),
            Box::new(IgnoredControl),
            Box::new(IgnoredControl),
            Box::new(IgnoredControl),
        )
        .unwrap();
    let (tx, frames) = mpsc::channel();
    session
        .start_frame_pump(Box::new(Frames(Mutex::new(tx))))
        .unwrap();
    await_pattern_frames(&frames, 5);
    wait_for(STEP_TIMEOUT, "host to count the viewer", || {
        sharing_state(workspace).filter(|state| state["viewers"] == json!(1))
    });

    // The host admits one viewer (--max-viewers 1): while this session holds
    // the slot a second, correctly paired viewer is refused. The next pass can
    // only connect if disconnect really returned the slot.
    let competing = NativeViewerSession::open(
        format!("e2e-session-{pass}-competing"),
        None,
        capabilities(port, &cert),
    )
    .unwrap();
    competing
        .set_credential(Some(invitation.credential.clone()))
        .unwrap();
    assert!(
        competing.connect().is_err(),
        "a second viewer must not get a slot while one is held"
    );
    drop(competing);
    assert!(
        session.is_connected(),
        "a refused viewer must not disturb the admitted one"
    );

    // Viewing needs no authority; raw input requires this session to own the
    // host's control lease, exactly as Kotlin's NativeControlLease does it.
    for kind in ["control_lease_acquire", "control_lease_renew"] {
        let action = json!({"type": kind, "target": "{\"ttl_millis\":30000}"});
        let response: Value =
            serde_json::from_str(&session.desktop_companion_request(action.to_string()))
                .expect("companion response is JSON");
        assert_lease_applied(kind, &response);
    }

    let before = recorded_input(workspace).len();
    // Kotlin's RustBridgeSerializer wire shapes, including a carried
    // reference frame on the motion event.
    let events = [
        json!({"type": "mouse_move", "x": 80, "y": 60, "ref_width": WIDTH, "ref_height": HEIGHT}),
        json!({"type": "mouse_button", "button": 0, "pressed": true}),
        json!({"type": "mouse_button", "button": 0, "pressed": false}),
        json!({"type": "key", "code": 0x41, "pressed": true, "mods": 0}),
        json!({"type": "key", "code": 0x41, "pressed": false, "mods": 0}),
        json!({"type": "mouse_scroll", "dx": 0, "dy": -3}),
        json!({"type": "text", "text": format!("lumina-e2e-{pass}")}),
    ];
    for event in &events {
        session.send_input(event.to_string()).unwrap();
    }
    let expected = vec![
        json!({"event": "move", "x": 80, "y": 60, "width": WIDTH, "height": HEIGHT}),
        json!({"event": "button", "button": 0, "pressed": true}),
        json!({"event": "button", "button": 0, "pressed": false}),
        json!({"event": "key", "code": 0x41, "pressed": true}),
        json!({"event": "key", "code": 0x41, "pressed": false}),
        json!({"event": "scroll", "dx": 0, "dy": -3}),
        json!({"event": "text", "text": format!("lumina-e2e-{pass}")}),
    ];
    let received = wait_for(
        STEP_TIMEOUT,
        "host input sink to receive every event",
        || {
            let all = recorded_input(workspace);
            (all.len() >= before + expected.len()).then(|| all[before..].to_vec())
        },
    );
    // Video keeps flowing after input (the session is still healthy).
    await_pattern_frames(&frames, 2);
    // Exactly these events: nothing dropped, reordered, duplicated or invented.
    std::thread::sleep(Duration::from_millis(300));
    assert_eq!(recorded_input(workspace)[before..].to_vec(), received);
    assert_eq!(
        received, expected,
        "host sink must receive exactly the sent input"
    );

    session.disconnect().unwrap();
    assert!(!session.is_connected());
    assert!(
        !session.is_active(),
        "the viewer registry slot must be released"
    );
    assert!(
        session.send_input(events[1].to_string()).is_err(),
        "a closed session must not dispatch input"
    );
    wait_for(STEP_TIMEOUT, "host to release the viewer", || {
        sharing_state(workspace).filter(|state| state["viewers"] == json!(0))
    });
    drop(session);
    received
}

#[test]
fn paired_viewer_streams_decodes_injects_and_tears_down_cleanly() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let workspace = Workspace::new();
    let port = free_udp_port();
    let address = format!("127.0.0.1:{port}");

    let invitation = export_pairing(&workspace, &address);
    assert_eq!(invitation.device_id, DEVICE_ID);
    assert!(invitation.permissions.iter().any(|scope| scope == "input"));
    assert!(!invitation.credential.is_empty());
    let pinned = lumina_ffi::cert_fingerprint_from_path(
        workspace
            .path("identity/host-cert.der")
            .display()
            .to_string(),
    )
    .unwrap();
    assert_eq!(
        pinned.replace(':', "").to_ascii_lowercase(),
        invitation.fingerprint_hex,
        "the invitation must pin the host's real certificate"
    );

    let mut host = start_host(&workspace, port, false);
    for pass in 0..2 {
        run_session(&workspace, &host, port, pass, &invitation);
    }
    assert_eq!(recorded_input(&workspace).len(), 14);
    assert!(
        host.child.try_wait().unwrap().is_none(),
        "host must survive viewer teardown:\n{}",
        host.log()
    );

    // A wrong credential is refused and leaves the host serving.
    let rejected = NativeViewerSession::open(
        "e2e-session-wrong-credential".into(),
        None,
        capabilities(port, &workspace.path("identity/host-cert.der")),
    )
    .unwrap();
    rejected
        .set_credential(Some("not-the-paired-credential".into()))
        .unwrap();
    assert!(rejected.connect().is_err(), "unpaired credential must fail");
    assert!(!rejected.is_connected());
    drop(rejected);
    assert_eq!(recorded_input(&workspace).len(), 14);
    assert!(host.child.try_wait().unwrap().is_none());
    let state = sharing_state(&workspace).unwrap();
    assert_eq!(state["viewers"], json!(0));
    assert_eq!(state["serviceRunning"], json!(true));
}

/// Requires a second, differently shaped Hyprland output. Captures real
/// screens while recording native input commands instead of clicking them.
#[test]
#[ignore = "requires a Hyprland desktop and a temporary second output"]
fn hyprland_viewers_choose_displays_independently() {
    let _ = rustls::crypto::ring::default_provider().install_default();
    let workspace = Workspace::new();
    let port = free_udp_port();
    let address = format!("127.0.0.1:{port}");
    let invitation = export_pairing(&workspace, &address);
    let viewing_invitation = export_pairing_as(&workspace, &address, "e2e-observer");
    let host = start_host(&workspace, port, true);
    let cert = workspace.path("identity/host-cert.der");
    let connect = |id: &str, invitation: &Invitation| {
        let session =
            NativeViewerSession::open(id.into(), None, capabilities(port, &cert)).unwrap();
        session
            .set_credential(Some(invitation.credential.clone()))
            .unwrap();
        session
            .connect()
            .unwrap_or_else(|error| panic!("{error:?}\n{}", host.log()));
        session
            .start_control_pump(
                Box::new(IgnoredControl),
                Box::new(IgnoredControl),
                Box::new(IgnoredControl),
                Box::new(IgnoredControl),
                Box::new(IgnoredControl),
            )
            .unwrap();
        let (tx, rx) = mpsc::channel();
        session
            .start_frame_pump(Box::new(Frames(Mutex::new(tx))))
            .unwrap();
        (session, rx)
    };
    let (controller, controlling_frames) = connect("controller", &invitation);
    let (observer, observing_frames) = connect("observer", &viewing_invitation);
    let displays = wait_for(STEP_TIMEOUT, "two real outputs", || {
        controller
            .displays()
            .ok()
            .filter(|outputs| outputs.len() == 2)
    });
    let primary = &displays[0];
    let secondary = &displays[1];
    assert_ne!(
        primary.width * secondary.height,
        secondary.width * primary.height
    );
    let receive = |rx: &Receiver<LuminaVideoFrame>| rx.recv_timeout(STEP_TIMEOUT).unwrap();
    let shape = |frame: &LuminaVideoFrame| (frame.width, frame.height);
    let old_frame = receive(&controlling_frames);
    let old_observer = receive(&observing_frames);
    assert_eq!(shape(&old_frame), shape(&old_observer));
    observer.select_display(secondary.index).unwrap();
    let await_other = |rx: &Receiver<LuminaVideoFrame>| {
        let deadline = Instant::now() + STEP_TIMEOUT;
        loop {
            let frame = rx
                .recv_timeout(deadline.saturating_duration_since(Instant::now()))
                .unwrap_or_else(|error| panic!("{error:?}\n{}", host.log()));
            if shape(&frame) != shape(&old_frame) {
                break frame;
            }
        }
    };
    let second_frame = await_other(&observing_frames);
    controller.request_video_recovery().unwrap();
    let deadline = Instant::now() + STEP_TIMEOUT;
    loop {
        let frame = controlling_frames
            .recv_timeout(deadline.saturating_duration_since(Instant::now()))
            .unwrap();
        assert_eq!(shape(&frame), shape(&old_frame));
        if frame.timestamp_us >= second_frame.timestamp_us {
            break;
        }
    }
    let action = json!({"type": "control_lease_acquire", "target": "{\"ttl_millis\":30000}"});
    let response: Value =
        serde_json::from_str(&controller.desktop_companion_request(action.to_string())).unwrap();
    assert_lease_applied("control_lease_acquire", &response);
    controller.select_display(secondary.index).unwrap();
    let newer = await_other(&controlling_frames);
    assert_eq!(shape(&newer), shape(&second_frame));
    for (x, timestamp) in [(21, old_frame.timestamp_us), (45, newer.timestamp_us)] {
        for event in [
            json!({"type": "mouse_move", "x": x, "y": 30,
                   "ref_width": newer.width, "ref_height": newer.height,
                   "presented_frame_us": timestamp}),
            json!({"type": "mouse_button", "button": 0, "pressed": true, "presented_frame_us": timestamp}),
            json!({"type": "mouse_button", "button": 0, "pressed": false, "presented_frame_us": timestamp}),
        ] {
            controller.send_input(event.to_string()).unwrap();
        }
    }
    let recorded = wait_for(STEP_TIMEOUT, "input mapped to the second output", || {
        let all = recorded_input(&workspace);
        (all.len() >= 3).then_some(all)
    });
    assert_eq!(recorded.len(), 3, "{recorded:?}");
    assert_eq!(
        recorded[0]["output"],
        format!("name:{}", secondary.name),
        "{recorded:?}"
    );
    assert_eq!(recorded[0]["width"], secondary.width);
    assert_eq!(recorded[0]["height"], secondary.height);
    assert_eq!(recorded[1]["pressed"], true, "{recorded:?}");
    assert_eq!(recorded[2]["pressed"], false, "{recorded:?}");

    let set_video = |viewer: &NativeViewerSession, enabled: bool| {
        let action = json!({"type": "video_intent", "target": enabled.to_string()});
        let response: Value =
            serde_json::from_str(&viewer.desktop_companion_request(action.to_string())).unwrap();
        assert_eq!(response["outcome"], "applied", "{response}");
    };
    set_video(&observer, false);
    set_video(&controller, false);
    std::thread::sleep(Duration::from_millis(2500));

    let encoder_switches = || -> Vec<u64> {
        let tasks = format!("/proc/{}/task", host.child.id());
        let mut threads = fs::read_dir(tasks)
            .unwrap()
            .map(|entry| entry.unwrap().path())
            .collect::<Vec<_>>();
        threads.sort_unstable();
        threads
            .into_iter()
            .filter_map(|thread| {
                let status = fs::read_to_string(thread.join("status")).ok()?;
                if status.lines().next()?.split_whitespace().nth(1)? != "lumina-viewer-e" {
                    return None;
                }
                Some(
                    status
                        .lines()
                        .filter_map(|line| {
                            let (key, value) = line.split_once(':')?;
                            key.ends_with("voluntary_ctxt_switches")
                                .then(|| value.trim().parse::<u64>().unwrap())
                        })
                        .sum(),
                )
            })
            .collect()
    };
    let before = encoder_switches();
    std::thread::sleep(Duration::from_millis(500));
    let after = encoder_switches();
    // Codec helper threads can inherit the encoder's OS thread name.
    assert!(before.len() >= 2, "{before:?}");
    assert_eq!(after.len(), before.len(), "{before:?} -> {after:?}");
    assert!(
        after
            .iter()
            .zip(&before)
            .all(|(after, before)| after.saturating_sub(*before) <= 2),
        "paused encoder threads still polling: {before:?} -> {after:?}"
    );
    eprintln!("paused encoder context switches over 500 ms: {before:?} -> {after:?}");
    while controlling_frames.try_recv().is_ok() {}
    set_video(&controller, true);
    let resumed = receive(&controlling_frames);
    assert_eq!(shape(&resumed), shape(&second_frame));
    assert!(resumed.timestamp_us > newer.timestamp_us);
}
