# Lumina for Omarchy

Lumina lives in Omarchy the way Tailscale does: a widget in the bar, rows in the
Omarchy menu, and firewall rules that open only to your own networks.

```bash
bash omarchy/install-source.sh --from-checkout
```

Run this from your Lumina checkout on the host. The public signed host release is pending.

The source installer adds **Lumina Sharing** to the Omarchy launcher. This Rust app
uses [Omarchy UI for GPUI](https://github.com/omacom/omarchy-ui/blob/main/docs/using-gpui.md)
and follows your desktop theme. Start or stop sharing, see how many devices are
watching, and forget a paired device. **Pair a device** and **Review request** open
the bar panel, where you can compare the six digits and choose permissions.
The panel uses the shell’s own Quickshell controls.

**Open viewer** appears when the separate `lumina` viewer is on your PATH.
The source installer doesn’t install the viewer. Set `LUMINA_HOST_ONLY=1` to
skip building the GPUI app and keep the host and bar integration.

### Preview the interface

From the repository root, run the following commands to fetch the pinned SDK
and render sample devices without reading host data. The GPUI renderer needs a
Vulkan or GL driver. Mesa software rendering works.

```bash
bash app/omarchy/sdk.sh
OMARCHY_UI_THEME_DIR="$PWD/app/omarchy/target/omarchy-ui/fixtures/themes/tokyo-night" \
  cargo run --locked --manifest-path app/omarchy/Cargo.toml --features snap -- --snap /tmp/lumina.png
```

For the connection request, install the SDK’s [Qt modules](https://github.com/omacom/omarchy-ui/blob/main/docs/using-qt.md)
and run `scripts/preview-omarchy-request.sh tokyo-night` or
`scripts/preview-omarchy-request.sh catppuccin-latte`. The script renders the
panel’s QML with the SDK imports and saves the PNG under `build/omarchy/`.

### Installation options

[`install.sh`](install.sh) verifies the signed stable release and installs `lumina-host-agent` into
`~/.local/bin`, adds the bar with `lumina-omarchy install`, and checks prerequisites with `doctor --json`.
It also installs signed GitHub release updates in the bar. Automatic installation
is opt-in and waits for connections to end; pairing is retained. See
[release updates](../docs/updates.md). Reinstalls require sharing to be off.
From a checkout, `omarchy/bin/lumina-omarchy install` does only the Omarchy part.

The signed installer requires a published stable Linux release. Once releases
are available, `LUMINA_REF=v1.2.3` selects a specific signed release.

A source build uses the newest `vX.Y.Z` release tag, or `main` when there is no
release yet. Set `LUMINA_REF` to a tag, branch or full 40-character commit to build
something else; running again with a different `LUMINA_REF` switches the existing
checkout in `~/.local/share/lumina/src`.

The installer runs as your desktop user and refuses to run as root; it asks for
administrator approval only for system packages, firewall rules and, separately,
`setup-input`. It installs only missing packages with `pacman -S --needed` and never
runs `pacman -Sy`, which would be a partial upgrade. If pacman cannot find or download
a package, update the whole system with `sudo pacman -Syu` and run the installer again.
The script does nothing until it has been downloaded completely.

The installer exits with status 2 when installation completed but prerequisites still
need attention. It does not call that a working remote session.

If keyboard and mouse permission is missing:

```bash
lumina-omarchy setup-input
# Log out and back in to refresh your group membership, then:
lumina-omarchy check
```

`setup-input` asks for administrator approval and gives your desktop user access to
`/dev/uinput` through the dedicated `lumina-input` group. It does not grant access
to physical input devices. The ordinary installer does not change those permissions.
The bar displays sharing status; it does not run the prerequisite inspector.

### Virtual input permission: what it grants and why

This is a deliberate trade-off; read it before running `setup-input`.

- **What it grants.** A udev rule (`/etc/udev/rules.d/70-lumina-uinput.rules`) makes
  `/dev/uinput` owned by group `lumina-input` with mode `0660`, `uinput` is loaded at
  boot (`/etc/modules-load.d/lumina-uinput.conf`), and your user joins that group.
  Any process running as your user can then create virtual keyboards and mice.
- **Why Lumina needs it.** Hyprland and other Wayland compositors give ordinary
  programs no way to type or move the pointer for another app. The host injects the
  remote device's keys and pointer through a kernel `uinput` device, which requires
  write access to `/dev/uinput`.
- **The risk.** The permission belongs to your user, not to the Lumina host. Any
  program running as you (a malicious package, a compromised browser helper) can
  synthesize keystrokes and clicks into your session, even when Lumina is not
  running. A same-user compromise can already read your files and talk to your
  session, so this adds little for an attacker who already runs code as you, but it
  is a real broadening: it makes input injection straightforward and it persists
  after the host stops.
- **Mitigations.** Nothing changes until you run `setup-input` and approve it. The
  group is granted only to the user who ran it, and only `/dev/uinput` (no physical
  keyboards, mice or `/dev/input/*`). `lumina-omarchy remove` deletes the rule, the
  module file and the group, and re-applies the udev rules to `/dev/uinput` (it asks first). Without the
  permission, Lumina still shares the screen; remote keyboard and mouse are off.
- **A narrower design is not implemented.** A small privileged helper (for example a
  socket-activated system service) could open `/dev/uinput` and hand the descriptor
  only to a verified Lumina host process, so other programs running as you would not
  get input injection. Lumina does not ship that today; it is considered future work.

Menu edits are validated before replacement. Customized entries and comments are
preserved across installation, update and removal. A failed refresh restores the
previous file; if the file changed in the meantime, the backup is retained and its
path is reported. Malformed originals or conflicting unmanaged Lumina IDs are
left intact with an error.

That adds:

- **The bar widget** (`lumina`, an Omarchy shell plugin), placed beside Tailscale.
  - Left click opens the panel; right click turns sharing on or off.
  - Lumina’s frame is empty while sharing is off. The star lights up when sharing starts. A dot in its
    corner means someone is watching right now.
- **The panel**, built from the same parts as Omarchy's Tailscale panel, and kept to
  what you need:
  - a sharing switch, how many devices are watching, and the security code
  - while sharing, a large QR code to scan with Lumina on a phone, drawn natively
    in the theme’s text colour. When Tailscale is connected, the automatic invitation
    includes both the LAN and Tailscale addresses so you can reconnect after leaving Wi-Fi.
  - one address to type instead (Tailscale if you have it), with a Copy button
  - with `--ask-to-connect`, a dedicated request showing the unverified device name,
    address and six-digit code. Match the code on both devices. Choose **Allow viewing**
    for view-only pairing, or enable **Remote control** and optionally **File transfer**
    before choosing **Pair device**. Each request starts on **Decline**.
  - Keys: arrow keys or `h`/`j`/`k`/`l` move, Enter acts, `t` toggles sharing, `p` makes a new code, `c`
    copies the address, `y` copies the pairing link, `n` toggles nearby, `r`
    refreshes, Esc closes.
- **Menu entries** in `~/.config/omarchy/extensions/omarchy-menu.jsonc`, between
  `lumina:begin` / `lumina:end` markers:
  - **Trigger › Share › Screen**, beside Clipboard, File and Folder
  - **Setup › Lumina**: Share this computer ✓, Pair a device, Visible nearby, Open panel
  - **Remove › Services › Lumina**
- **Firewall rules** (`ufw`, tagged `lumina`): Lumina's QUIC port and mDNS, from
  private networks (10/8, 172.16/12, 192.168/16) and `tailscale0` only.
  - Never the internet.
  - The Tailscale rule is added even before Tailscale is up, so install order
    doesn't matter.

Sharing itself is the same per-user service the Lumina desktop app and the terminal
control (`lumina-host-agent share …`). The bar, the app and the CLI can't disagree.

## Remove

```bash
lumina-omarchy remove                   # asks before deleting anything
lumina-omarchy remove --keep-pairings   # keep this computer's identity and paired devices
lumina-omarchy remove --yes             # no questions (also LUMINA_ASSUME_YES=1)
```

Or use **Remove › Services › Lumina**. It lists what it will delete, asks, and then
removes everything Lumina installed:

- sharing and every Lumina user service: `lumina-sharing.service`, the
  `lumina-update.timer`/`.service` updater (so nothing reinstalls Lumina later), and
  the older `lumina-host-agent.service`
- the bar widget and the menu block
- `lumina-host-agent`, `lumina-update` and `lumina-omarchy` in `~/.local/bin`
- `~/.local/share/lumina-updater`, `~/.local/share/lumina-omarchy`, the source build
  in `~/.local/share/lumina/src`, and `~/.cache/lumina`
- `~/.config/lumina`, including this computer's identity and paired devices; every
  device has to pair again. With `--keep-pairings`, `~/.config/lumina/sharing` (identity,
  trusted devices and sharing settings) is kept and everything else is removed.

The tagged firewall rules and the virtual input permission (udev rule, module file
and `lumina-input` group) need administrator approval, so it asks about those
separately. If you decline, they stay and the exact commands to remove them are
printed. Files received from your devices in `~/.lumina` are kept. Running `remove`
again is safe.

## From a terminal or a keybinding

```bash
omarchy-shell lumina toggle          # open or close the panel
omarchy-shell lumina toggleSharing   # start or stop sharing
omarchy-shell lumina pair            # open the panel on a fresh pairing code
lumina-omarchy pair                  # pairing QR and link right in the terminal
```

## Requirements

- Omarchy with the Quickshell shell (`omarchy-shell`), and `lumina-host-agent` on
  `PATH`. See [docs/omarchy-host.md](../docs/omarchy-host.md).
- Python 3 for validated menu edits and prerequisite reporting.
- `qrencode` and `wl-copy`, both part of Omarchy's base install.

## Files

| Path | What |
|---|---|
| `plugin/manifest.json` | Omarchy plugin manifest (`id: lumina`, a `bar-widget`) |
| `plugin/Panel.qml` | Bar button and keyboard panel |
| `plugin/ConnectionRequest.qml` | Verification code and permission controls |
| `../app/omarchy/` | Lumina Sharing desktop app and pinned SDK setup |
| `plugin/Service.qml` | State, from `lumina-host-agent share status` |
| `plugin/LuminaIcon.qml` | Lumina’s frame and star, drawn in the shell theme |
| `plugin/bin/lumina-pair-qr` | Pairing link plus its QR matrix, for the panel |
| `plugin/bin/lumina-addresses` | Tailscale and local addresses |
| `bin/lumina-omarchy` | install / remove / pair, and the menu's guards |

Check the manifest against Omarchy's own validator before publishing:
`omarchy plugin validate omarchy/plugin`.

### Check a shell update

From the Lumina checkout, point the offscreen tests at local Omarchy source
directories. They exercise the upstream keyboard dispatcher, menu extension
and shell entry points, then render and decode Lumina invitations. Repeat
with `QT_SCALE_FACTOR=1.25` or `2` to check display scaling.

```bash
uv run --no-project --with PySide6-Essentials --with pillow --with qrcode --with zxing-cpp \
  python scripts/test-omarchy-qt.py /path/to/omarchy-4.5.0 /path/to/omarchy-4.6.0 /path/to/omarchy-4.6.1
```

On a live desktop, also verify the widget opens in both tiling and desktop
modes, scan the code with a phone, and check sharing stops from the bar.
