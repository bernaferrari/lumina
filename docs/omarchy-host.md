# Omarchy / Hyprland host

Omarchy running a logged-in Hyprland session is the first Linux host target.
This is an engineering preview: it is not yet a replacement for a tested remote
access setup. Capture, input, and encoding are separate capabilities. Linux
backend selection depends on the session and available APIs, not the distribution
name, so Ubuntu and Debian can reuse the same implementations later.

## In the Omarchy bar and menu

Once `lumina-host-agent` is built and on `PATH`, one command puts Lumina where
Omarchy users look for things:

```bash
omarchy/bin/lumina-omarchy install
```

- **Bar:** a widget beside Tailscale. Click it to share this computer, see who is
  watching, copy its address, or show a pairing QR for your phone.
- **Menu:** Trigger › Share › Screen, and Setup › Lumina.
- **Firewall:** UFW rules for your own networks and Tailscale.

[`omarchy/README.md`](../omarchy/README.md) has the details.
`lumina-omarchy remove` undoes it.

## Build and inspect

Build the headless Rust host; the Compose app does not need to stay open on the
host. From the repository root, on Arch/Omarchy:

```bash
sudo pacman -S --needed --noconfirm base-devel clang pkgconf nasm yasm \
  wayland libxcb libxrandr dbus pipewire libvpx opus dav1d openssl \
  mesa libglvnd alsa-lib
cargo build --release -p lumina-host-agent --manifest-path rust/Cargo.toml
./rust/target/release/lumina-host-agent doctor
```

Then share it and pair a device. `share pair` finds this computer's Tailscale or
local address and prints a `lumina://` link to paste into Lumina's **Add computer**:

```bash
./rust/target/release/lumina-host-agent share start
./rust/target/release/lumina-host-agent share pair
```

Run the inspector from a terminal inside Hyprland, as the same user who will run
the host. It does not start capture, inject input, create certificates, or open a
network listener. `doctor --json` prints a versioned machine-readable
report. Exit status 1 means a prerequisite is blocked; exit status 0 means no
known prerequisite blocker was detected. It does **not** mean a remote session
has been verified. `present` reports only the evidence described in that check;
`unverified` requires a real session test.

Hyprland capture uses the compositor's direct screencopy protocol, with native
output discovery. It does not require XWayland, a ScreenCast portal session, or a
monitor chooser. Output names are sorted consistently for enumeration and capture.
The compositor still controls screencopy permission; Lumina never changes that
permission automatically. See [Hyprland permissions](https://wiki.hypr.land/Configuring/Permissions/).

The current implementation transfers frames through CPU memory. It establishes a
working capture baseline; DMA-BUF/zero-copy and hardware encoding remain separate
performance work. PipeWire/WirePlumber are relevant to audio and the generic
portal backend, but are not prerequisites for direct Hyprland screen capture.

Other Wayland compositors use Lumina's bounded portal/PipeWire backend rather
than xcap's recorder. It keeps the ScreenCast proxy, request listeners, session
path, and PipeWire remote FD on one D-Bus connection, registers each response
listener before issuing its request, and closes the session on timeout or
failure. Source-level ownership and timeout tests pass, but portal consent,
PipeWire negotiation, and live capture on a non-Hyprland compositor remain
unvalidated. A failure under Wayland never falls back to X11 capture. Ubuntu
and Debian support require validation of their particular compositor, rather
than changing a distro check.

## Phone companion and Sunshine

Sunshine compatibility is the primary streaming integration direction. Lumina owns
its phone interface and semantic desktop controls; Sunshine supplies capture,
encoding, and virtual input for the current viewer path. Sunshine audio is
validated and bounded in the native session, decoded through a bounded PCM
pipeline, and played by the Android, iOS, and desktop source adapters. A future native
Lumina host remains an optional backend. The companion does not embed Moonlight or
require launching its app.

The current milestone adds an authenticated **control-only** connection. On the
host, inside the logged-in Hyprland session:

```bash
./rust/target/release/lumina-host-agent companion \
  --bind 0.0.0.0:4433 --cert-out host-cert.der \
  --device-password 'choose-a-strong-password' --on-disconnect none
```

Use **Open companion** on the host card in Lumina. This mode skips capture and
encoder startup and never subscribes to video. It can run alongside Sunshine.
The phone shows the active Omarchy theme, workspaces, windows and a bounded action
catalog. Tap or swipe workspaces, focus a window, or search available actions.
Read-only sessions can inspect the desktop but cannot change it. Snapshot polling
does not count as user input for the host idle policy.

Theme discovery supports Omarchy's current state directory and its older config
location. Hyprland semantic control uses its local IPC socket. Host-defined shell
commands and arbitrary Lua bindings are not exposed as executable phone actions.
The Menu tab navigates host-provided items locally, with search and breadcrumbs.
It imports supported entries from Omarchy's default JSONC menu and its
`~/.config/omarchy/extensions/omarchy-menu.jsonc` override (honoring `XDG_CONFIG_HOME`).
Labels and hierarchy follow that metadata. Supported branches currently include
Style → Theme and Trigger → Toggle (notifications, nightlight, menu bar, window
gaps). Only installed themes and fixed executable actions are exposed. Arbitrary
shell expressions, conditional guards, and provider scripts are not executed;
unsupported and empty branches stay hidden. The legacy menu shortcut still opens
the desktop menu.

Theme/toggle operations are serialized and report running, succeeded or failed.
They finish independently of the requesting phone connection, so disconnecting
does not terminate a partially applied theme. The next snapshot reports the latest
operation status. Theme and toggle effects still need physical-phone acceptance;
the live smoke check only reads their catalog and refocuses the current window.
Unsupported compositors return an explicit unavailable state.

The Sunshine integration includes bounded `/serverinfo` discovery, native pairing,
app listing and an Android streaming/decoder path. On September 17, 2026, the
Omarchy host delivered 1,799 HEVC and 1,800 H.264 encoded frames in separate
30-second native protocol checks over Tailscale. Android emulator pairing and
live HEVC decoding were observed. Preview expansion exposed an input timeout;
fixed decoder-buffer dimensions and reduced UI invalidation are implemented,
but sustained playback through expansion and rotation still needs acceptance.
Codec selection prefers AV1, then HEVC, then H.264,
using the intersection of host capabilities and local decoder support. The iOS
source path supports H.264/HEVC presentation; its simulator evidence is partial,
and the current release XCFramework was rebuilt locally on September 18 with
source/header/static-library consistency checks. Desktop Sunshine now
has a bounded Rust-decoder/Compose playback path, but no live desktop acceptance
run is recorded. Sunshine audio playback is wired for Android and desktop source
builds, and the iOS source path drains generated PCM through a bounded native
audio queue. The native session negotiates Sunshine's RI-key control/video/audio
media modes and fails closed on unsupported mandatory flags. Physical-device,
mandatory-media interoperability, and sustained playback evidence remain open.
Legacy Sunshine
input remains encrypted even when media encryption is disabled. The companion
continues working independently when streaming is unavailable.

For daily use, install a matching versioned host executable as a graphical-session
user service. The installer checks the binary version against the repository
release contract before replacing the service, and preserves the pairing identity
and password across reinstalls:

```bash
./scripts/setup-omarchy.sh --binary=/path/to/lumina-host-agent \
  --bind=YOUR_TAILSCALE_IP:4433 --address=YOUR_TAILSCALE_IP:4433 \
  --pairing="$HOME/.config/lumina/pairing.txt"
systemctl --user status lumina-host-agent.service
```

The normal path does not require Rust. A source build is an explicit development
fallback only:

```bash
./scripts/setup-omarchy.sh --build-from-source \
  --bind=127.0.0.1:4433
```

Before pairing, run the read-only route and firewall checklist. It checks the
local UDP listener, LAN route, optional Tailscale daemon state, and available
firewall inspection tools; it never changes firewall rules. Add --probe only
when you want one bounded UDP send:

```bash
./scripts/diagnose-omarchy-host.sh --endpoint=YOUR_TAILSCALE_IP:4433
./scripts/diagnose-omarchy-host.sh --endpoint=YOUR_TAILSCALE_IP:4433 --json
```

Run this inside the logged-in Hyprland session. `--bind` controls the listening
interface; `--address` is the reachable address exported to the phone. Omitting
`--bind` listens on all IPv4 interfaces. Share the pairing file only with your
phone: it contains a credential. The installer replaces the executable atomically
and restarts the service while retaining the saved identity. Signed consumer
binary distribution and off-site acceptance are still pending.

Both direct clients and hosts must be rebuilt together: after authentication they
now explicitly negotiate whether the session requires video. Older direct clients
do not implement this acknowledgement. This avoids deadlocking a control-only
connection while waiting for a video stream.

The companion smoke probe checks snapshot correlation, reconnect and absence of a
video stream. Its optional exercise only refocuses the current workspace/window:

```bash
LUMINA_DEVICE_PASSWORD='your-host-password' cargo run -p lumina-host-agent \
  --manifest-path rust/Cargo.toml --example companion_probe -- \
  --host HOST_IP:4433 --cert /path/to/host-cert.der --exercise-current
```

## Tailscale connections

Use an existing Tailscale installation on the host and phone; Lumina does not join
or administer the tailnet. Save the host's Tailscale address or MagicDNS name with
its Lumina port. The native QUIC connection resolves DNS with a deadline, fails
instead of reusing a stale address, and uses an ephemeral client socket in the
correct IP family. IPv6 endpoints use `[address]:port` notation.

With Tailscale enabled and preferred over LAN, registered peer names can resolve
to Tailscale addresses while retaining the configured port. Desktop discovery
reads bounded CLI status (including the macOS app bundle); Android only reports
Tailscale when it finds relevant interface evidence. iOS cannot introspect the
other app's VPN state and reports status unavailable; explicit addresses and
MagicDNS names can still connect through the OS network stack.

A successful name lookup does not establish reachability. Tailnet access rules,
firewalls and the listening address still apply. The integration does not change
those policies. Current resolution prefers an IPv4 DNS result when both families
are returned; automatic racing/fallback across all returned addresses is not yet
implemented.

On September 17, the Mac-to-Omarchy authenticated companion probe passed twice on
each Tailscale address family, including menu parent validation and current
workspace/window actions, without any video stream or firewall modification.
This test used two machines on the same LAN through their Tailscale addresses;
it does not establish off-site or DERP-relayed performance. A separate Tailscale
IPv4 video probe also decoded three authenticated 640×360 AV1 frames, disconnected,
and repeated successfully.

Encoded access units now use small FIFO queues rather than latest-frame slots in
FFI and gateway paths. If queue pressure or expiry can break an encoded
dependency chain, the viewer flushes the chain, requests a fresh keyframe at a
bounded rate, and withholds dependent frames until resynchronization. Decoded
presentation frames can still be coalesced. These are correctness changes, not a
measured latency claim; real congestion and decoder-continuity acceptance
remains outstanding.

## Virtual input access

The Wayland input backend uses `/dev/uinput`. Give the host user access through a
dedicated group instead of running the host as root or granting access to all
physical input devices. The source installer reports this as an unfinished setup
step; it does not silently change permissions. With the Omarchy integration installed:

```bash
lumina-omarchy setup-input
# Log out and back in, then check from your desktop session:
lumina-omarchy check
```

This asks for administrator approval. For manual setup, these commands install a
rule for the uinput device only:

```bash
sudo groupadd --system --force lumina-input
sudo usermod -aG lumina-input "$(id -un)"
printf '%s\n' 'uinput' | sudo tee /etc/modules-load.d/lumina-uinput.conf
printf '%s\n' 'KERNEL=="uinput", SUBSYSTEM=="misc", GROUP="lumina-input", MODE="0660", OPTIONS+="static_node=uinput"' \
  | sudo tee /etc/udev/rules.d/70-lumina-uinput.rules
sudo modprobe uinput
sudo udevadm control --reload-rules
sudo udevadm trigger --subsystem-match=misc --sysname-match=uinput
```

Log out and back in to refresh group membership, then run `lumina-host-agent doctor` again.
Membership allows programs running as your user to create virtual input devices.
The inspector checks whether the device can be opened; only a live test establishes
that Hyprland accepts the keyboard and pointer. This follows the same Linux
virtual-input mechanism documented by [Sunshine](https://docs.lizardbyte.dev/projects/sunshine/latest/md_docs_2getting__started.html).

The host also inherits `HYPRLAND_INSTANCE_SIGNATURE` and `XDG_RUNTIME_DIR` from
the desktop. It uses Hyprland's IPC to wait for the new input device to appear
before sending events, preventing the first click or keypress from being lost
during device registration.

## Validate a session

Use the existing [source launch instructions](../README.md#get-started) to
connect a viewer on LAN, then repeat using the host's Tailscale address. Start with
one monitor and a conservative stream size/frame rate. Verify:

- A native Wayland application is visible and accepts clicks and typing.
- Ctrl, Alt, Shift and Super remain held across multiple input events.
- A drag remains active until release; disconnecting mid-drag or mid-shortcut
  releases the held inputs.
- Scroll preference stays with its controlling session.
- Reconnecting works and a denied compositor capture permission produces a useful error.

To isolate capture from networking and encoding, run the probe in the desktop
session. It requests three frames and prints dimensions without saving pixels or
opening a network listener:

```bash
timeout 60s cargo run -p lumina-capture --manifest-path rust/Cargo.toml --example probe -- 0
```

The final argument is the display index from the sorted output list. On generic
Wayland portal backends, source selection is still controlled by the portal.

For a default AV1 host, the authenticated session probe receives and decodes
three images, disconnects, then repeats after an idle interval. It requires the
host's certificate and device password; it does not inject input or save pixels:

```bash
LUMINA_DEVICE_PASSWORD='your-host-password' cargo run -p lumina-host-agent \
  --manifest-path rust/Cargo.toml --example session_probe -- \
  --host HOST_IP:4433 --cert /path/to/host-cert.der
```

The host and viewer must both use the updated protocol: the viewer opens the
control stream and authenticates before receiving video. A firewall must allow
the configured UDP port from the viewer. Scope any LAN rule to the intended
viewer or trusted network.

## Verified baseline (September 17, 2026)

On a real Arch/Omarchy machine with Hyprland 0.56.2 and PipeWire 1.6.8:

- Direct capture returned 1920×1080 RGBA frames with `DISPLAY` unset.
- Hyprland registered the virtual keyboard and pointer. An immediate pointer
  move after registration worked; the original cursor position was restored.
- A Mac received and decoded authenticated 640×360 AV1 video over LAN, then
  disconnected and repeated successfully after idle time.
- Linux unit tests passed for capture, encoding, host, core and transport.
- The companion probe authenticated twice, read one workspace/four windows and
  eleven actions, refocused the current workspace/window, and received no video
  stream. The host ran with capture and encoding disabled.
- Android compilation, desktop engine/UI tests, and FFI request-correlation tests
  passed. The themed deck was rendered and visually checked with fixture data.
  Physical-phone interaction and the rebuilt iOS framework remain unverified.

This is a functional smoke test, not a frame-rate or latency benchmark. Active-app
typing, fractional scaling, multiple outputs, Tailscale, audio, and full viewer
interaction have not passed the real-device acceptance gate. AV1 currently keeps
feeding frames while a viewer is connected because rav1e buffers input; static
frame skipping must account for that buffering before it can save idle CPU.

Current limits include software AV1 encoding, fractional scaling/multi-monitor
input mapping, keyboard layouts and Unicode text,
and compositor restart recovery. Linux VA-API is an unimplemented integration
seam; installing GPU drivers does not enable Lumina hardware encoding. Measured
hardware encoding and complete end-to-end real-device acceptance are
required before calling Omarchy support production-ready.

## Pair a phone with the development build

Install the Android debug APK built by `./gradlew :app:android:assembleDebug`.
Its Rust JNI library must be rebuilt from the same checkout (see
`scripts/build-rust-mobile.sh`); old binaries do not expose the companion APIs.

After installing the host build dependencies above, run from a terminal inside
your Omarchy session and the repository root:

```bash
./scripts/setup-omarchy.sh --address=YOUR_HOST:4433 --pairing="$HOME/lumina-pairing.txt"
```

Replace `YOUR_HOST` with the computer's LAN address, Tailscale address, or MagicDNS
name reachable by the phone. With Tailscale, both devices must already belong to
your tailnet and its policy must allow the host port. This does not configure
Tailscale or change the firewall. If you already built/downloaded a matching host,
pass `--binary=/absolute/path/to/lumina-host-agent` to skip compilation.

The script installs a user service, retains its certificate and password across
reinstalls, and writes a private pairing file. Transfer that file privately to the
phone. In Lumina, choose **Add computer**, paste the link, review the computer, and
choose **Add & open controls**. Android also opens `lumina://host` links directly
into that review. The pairing link is a credential: do not publish it or paste it
into a shared chat. The phone stores its password in CredentialVault.

The companion experience opens Desktop and Menu controls without video, while the
separate Sunshine viewer path is available in source on Android and iOS. Setup is
currently a source-build workflow; a signed, packaged one-click installer and
physical-phone/off-site acceptance remain release work. See the
[capability/evidence manifest](CAPABILITY_EVIDENCE.md) for what is verified versus
unknown.

For service diagnostics:

```bash
systemctl --user status lumina-host-agent
journalctl --user -u lumina-host-agent -n 50
```

Run setup from the active graphical session so the service receives Hyprland's
session environment. To stop and disable the companion:

```bash
systemctl --user disable --now lumina-host-agent
```

## Desktop sharing from the app or command line

`Share this computer` and the Linux command below control the same per-user
`lumina-sharing.service`. This is separate from the existing companion-only
`lumina-host-agent.service` used with Sunshine.

```sh
lumina-host-agent share start
lumina-host-agent share status
lumina-host-agent share stop
lumina-host-agent share nearby off
lumina-host-agent share start
```

Start runs in the background for the current graphical session. Closing the
Lumina window keeps Linux sharing running; **Stop sharing** or `sharing stop`
stops it. It is not enabled automatically at login. A systemd user manager and
a supported desktop capture/input environment are required. Run
`lumina-host-agent doctor` for prerequisite checks and
`journalctl --user -u lumina-sharing.service -n 50 --no-pager` for startup errors.

Nearby visibility announces an endpoint using mDNS. Turning it off does not
block direct connections or revoke paired devices. Stop sharing first to change
this setting. Tailscale addresses work through the same listener; Tailscale must
be connected on both devices and its ACL must permit the host port. A visible
Tailscale peer is not evidence that Lumina is running there.

The managed sharing command generates a private credential and persistent
identity under `$XDG_CONFIG_HOME/lumina/sharing` (normally `~/.config/lumina/sharing`).
Visibility never removes the credential requirement. To pair another device:

```sh
lumina-host-agent share pair --address 192.168.1.20:4433 --output ./lumina-pairing.json
```

Import that file on the viewer. It contains a new device credential and must be
transferred privately. A Tailscale IP or DNS name can replace the LAN address.
Status emits JSON with `running`, `nearbyEnabled`, `nearbyReady`, and actual
listener `port`; `running` requires a ready host process, not only a systemd job.

Advanced streaming options can be supplied after `--`, for example:

```sh
lumina-host-agent share start -- --fps 30 --max-width 1920 --max-height 1080
```

These settings persist for subsequent CLI starts. Desktop starts apply the app's
streaming settings. Secret values and identity overrides are not accepted as
service arguments. The existing low-level `lumina-host-agent` foreground command
retains its development options; use managed sharing for authenticated defaults.

### Phone companion capabilities

Each phone-companion capability is off until the host operator opts in through
the managed sharing command:

```sh
lumina-host-agent share start -- --allow-app-launch --allow-theme --allow-system
```

`--allow-app-launch` lets paired phones launch apps, `--allow-theme` lets them
switch the host theme, and `--allow-system` lets them run host system controls
from the companion deck. The flags persist in
`$XDG_CONFIG_HOME/lumina/sharing/config.json` and are re-applied on every
service restart and upgrade, exactly like the other sharing options.

Pairing files created afterwards include only the enabled capabilities. A phone
paired before a capability was enabled does not gain it when the flag turns on;
pair it again to extend its grant. Turning a flag off removes the capability
for every device, including those whose grant includes it, at the next
permission check.

## Connection requests and file access

Pairing invitations are the default. Requests from devices that have not paired are disabled unless the owner explicitly adds `--ask-to-connect` to the managed sharing configuration or host command.

When requests are enabled, both devices compare the same four groups of hexadecimal characters. This comparison comes from the current TLS session, not a reusable six-digit certificate label. Decline is the default. **View only** grants viewing; **Allow control** grants viewing, keyboard, mouse and clipboard. Neither choice grants files, administration or LAN tunnels.

File access must be granted separately. Even with file permission, browsing and folder transfers exclude hidden configuration, credentials, application state, startup directories and Lumina's sharing directory. Host pairing records are stored in an authenticated encrypted envelope; legacy records migrate on first load. Keep the accompanying `device-trust.key` with the sharing state when making a private host backup. Copying only the encrypted records cannot restore pairings.
