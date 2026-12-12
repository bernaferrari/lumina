# Omarchy / Hyprland host

Lumina's primary host is an Arch/Omarchy x86_64 computer in a logged-in Hyprland
session. The native host provides video, input and Omarchy controls; Sunshine is
not required. Other Linux compositors, login-screen access and headless hosting
need separate validation. See the [distribution boundaries](DISTRIBUTION.md) and
[capability evidence](CAPABILITY_EVIDENCE.md).

## Install and pair

When a stable Linux release is published:

```bash
curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | bash
```

The installer verifies the signed release before executing its contents. It adds
`lumina-host-agent`, the bar/menu integration and the deferred updater. Reinstalls
require sharing to be off and keep the computer's identity and paired devices.
The command cannot download a private repository or an unpublished draft.

Open Lumina in the Omarchy bar, turn sharing on, and scan its pairing QR from
**Add computer** on the other device. Both devices must be on the same network or
an existing Tailscale network. Send invitations privately and revoke devices you
no longer use.

If installation reports missing keyboard/mouse permission:

```bash
lumina-omarchy setup-input
# Log out and back in, then:
lumina-omarchy check
```

This explicit action asks for administrator approval and adds your desktop user
to the dedicated `lumina-input` group for `/dev/uinput`. It does not grant access
to physical input devices or silently broaden permissions. It does let any program
running as your user create virtual keyboards and mice, even while Lumina is not
running; read [the virtual input trade-off](../omarchy/README.md#virtual-input-permission-what-it-grants-and-why)
before approving it. The readiness check reads prerequisites; verify actual clicks
and typing in a remote session too.

See [Omarchy setup](../omarchy/README.md) for menu installation, firewall rules
and removal, and [release updates](updates.md) for automatic-update behavior.

## In the Omarchy bar and menu

- **Bar:** sharing, pairing, connection requests, device removal and updates.
- **Menu:** Trigger › Share › Screen, and Setup › Lumina.
- **Firewall:** UFW rules scoped to private networks and Tailscale when UFW is installed.

`lumina-omarchy remove` uninstalls Lumina: sharing and the update timer, every
Lumina user service, the bar and menu entries, the host and updater, the source
build, and `~/.config/lumina` including this computer's identity and paired devices.
It lists what it deletes and asks first. `--keep-pairings` keeps the identity and
paired devices; `--yes` skips the questions. Firewall rules and the virtual input
permission need administrator approval and are asked about separately. See
[Remove](../omarchy/README.md#remove).

## Desktop sharing from the app or command line

The bar, **Share this computer** and these commands control
`lumina-sharing.service`:

```bash
lumina-host-agent share start
lumina-host-agent share status
lumina-host-agent share pair
lumina-host-agent share stop
```

The service runs for the current graphical session. Closing the Lumina app keeps
Linux sharing running; **Stop sharing** ends it. It is not enabled automatically
at login. Run commands as your logged-in desktop user, with a systemd user manager
and the Hyprland session environment available.

New Linux installations built with software H.264 support use H.264 CPU encoding
for managed sharing. Existing saved settings are retained, including explicit
encoder choices. The package also includes VA-API support, but compiling an
encoder is not evidence that every GPU is qualified. Hardware modes need their
own acceptance run; they are not required for the default path.

To change picture settings, stop sharing first:

```bash
lumina-host-agent share stop
lumina-host-agent share start -- --codec h264 --encoder cpu \
  --fps 30 --max-width 1920 --max-height 1080
```

Explicit options replace the stored option list, so include any permission flags
or other advanced options you want to retain. Later plain `share start` calls
reuse that list. The host accepts `--encoder cpu|auto|gpu`; `auto` may try hardware
with a same-codec CPU fallback, and `gpu` fails if the encoder is unavailable.

Nearby visibility announces the host's IPv4 endpoint. Use a manual address or a
paired route for IPv6-only listeners. Discovery does not remove authentication
or revoke pairings. Stop sharing before changing it:

```bash
lumina-host-agent share stop
lumina-host-agent share nearby off
lumina-host-agent share start
```

Tailscale uses the same listener. Both devices must be connected to the tailnet
and its policy must allow the host port. A visible Tailscale peer does not establish
that Lumina is running there. Status reports the actual listener port.

For a specific reachable address:

```bash
lumina-host-agent share pair --address YOUR_HOST:4433 --output ./lumina-pairing.json
```

Transfer the invitation privately and import it on the viewer. A LAN address,
Tailscale IP or reachable DNS name can be used.

## Controls and permissions

Workspace/window controls work independently of video. Turning video off does
not require running a second host or Sunshine. Theme and app commands are validated
against the live desktop; arbitrary menu shell expressions are not executed remotely.

Some companion capabilities require explicit host options:

```bash
lumina-host-agent share start -- --codec h264 --encoder cpu \
  --allow-app-launch --allow-theme --allow-system
```

Stop sharing first if it is running. These options allow app launch, theme changes
and system controls respectively. Invitations carry only the capabilities enabled
when created. A device paired earlier does not gain a new grant automatically;
pair it again to extend access. Turning a capability off removes it from effective
permissions for every device.

Unpaired requests are off by default. With `--ask-to-connect` enabled, compare the
six-digit security code on both devices. Both sides create the code together for
each request, and it covers the TLS session each side sees, so a mismatch means
someone is in between. The requesting device supplies its own name.
**Decline** has initial keyboard focus. **Allow viewing** pairs the device for
viewing only. Enable **Remote control** for input and clipboard access and,
optionally, **File transfer** to send and receive files. Confirm with **Pair device**.
These permissions persist until you forget the device. No choice grants app
launch, theme, system controls, administration or LAN tunnels. Up to three devices
can wait at once, and the panel shows them one at a time. From a terminal, answer
with `lumina-host-agent share answer decline|view|control|files`. See
[Security](SECURITY.md#ask-to-connect-first-contact) for the protocol.

File access needs its own grant. Hidden configuration, credentials, application
state, startup folders and Lumina's sharing directory are protected, including
inside folder transfers. Device grants use authenticated encryption. Keep the
entire private sharing directory, including `device-trust.key`, when backing up
pairings; encrypted records alone cannot restore them.

## Troubleshooting

Run these inside the logged-in Hyprland session:

```bash
lumina-omarchy check
lumina-host-agent doctor
lumina-host-agent share status
systemctl --user status lumina-sharing.service
journalctl --user -u lumina-sharing.service -n 50 --no-pager
```

`doctor --json` emits a versioned prerequisite report. Passing it still needs a
real screen/input test. The inspector does not start capture, inject input or
open a network listener.

| Symptom | First check |
| --- | --- |
| No stable release found | Confirm the repository and stable release are public; a draft cannot serve the anonymous installer. |
| Keyboard/mouse unavailable | Run `setup-input`, log out/back in, then check again. |
| Screen unavailable or capture denied | Run `doctor` and inspect sharing logs; review [Hyprland capture permissions](https://wiki.hypr.land/Configuring/Permissions/). |
| Host unreachable | Confirm sharing is running, the displayed port is reachable and Tailscale is connected on both devices. |
| Update waits for a session | End connections and transfers. Older hosts may need sharing turned off once. |
| Another installer manages the host | Use that installer's flow; do not run competing services. |

From a source checkout, `./scripts/diagnose-omarchy-host.sh --endpoint=YOUR_HOST:4433 --json`
checks the listener, route and available firewall/Tailscale inspection tools.
It changes no firewall rules; `--probe` explicitly adds one bounded UDP send.

## Developer and compatibility paths

From your Lumina checkout on the Omarchy computer, build and install the local source:

```bash
bash omarchy/install-source.sh --from-checkout
```

To fetch a specific tag, branch, or full commit instead, set `LUMINA_REF` and run
`LUMINA_INSTALL_FROM_SOURCE=1 bash omarchy/install.sh`.

To build and inspect without installing a service:

```bash
sudo pacman -S --needed base-devel clang pkgconf nasm yasm \
  wayland libxcb libxrandr dbus pipewire libvpx opus dav1d openssl \
  mesa libglvnd alsa-lib libva libdrm
cargo build --locked --release -j2 --manifest-path rust/Cargo.toml \
  -p lumina-host-agent --features linux-software-h264,linux-vaapi
./rust/target/release/lumina-host-agent doctor
```

Direct Hyprland capture uses the compositor's screencopy protocol and native
output discovery; it does not require XWayland or a monitor chooser. Generic
Wayland uses a separate portal/PipeWire backend that needs compositor-specific
consent and runtime validation. See the [native engine guide](native-cpu-engine.md)
for implementations and historical measurements.

A separate screen sized for the viewer (the companion's "screen for this device"
and app mode) is created with Hyprland's classic `output create headless` and
`keyword monitor` IPC commands. Hyprland releases configured in Lua (newer than
0.55) have no supported equivalent wired in yet, so on those hosts the host
refuses the request with "this Hyprland setup doesn't support creating a screen
for this device yet" instead of sending commands it cannot verify. Workspace,
focus and window controls already use the Lua dispatchers there. This is a
deliberate limitation, not a fallback path: it changes only when the `hl.*`
output API is implemented and tested on a Lua-configured host.

Sunshine has separate pairing and interoperability requirements. The older
`scripts/setup-omarchy.sh` companion service and standalone native CPU package
manage different services from the bar. Existing users should use their matching
installer, rather than layering those services over managed sharing.

## Validate a candidate

Qualify the exact package on a clean host and the actual viewer devices:

- Pair, view the screen, click and type in a native Wayland application.
- Check physical shortcuts, live typing, emoji/paste, drag and scroll.
- Ensure disconnect/focus loss releases held keys and mouse buttons.
- Use windows/workspaces, clipboard and file round trips within the intended grants.
- Resize the viewer, background/resume it, interrupt the route and reconnect.
- Confirm update deferral, identity retention and recovery with the same package.

Short probes and source tests do not replace sustained-use or physical-device
acceptance. Record results and remaining limits using the
[release checklist](RELEASE_CHECKLIST.md).
