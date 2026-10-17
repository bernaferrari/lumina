# Lumina for Omarchy

Lumina lives in Omarchy the way Tailscale does: a widget in the bar, rows in the
Omarchy menu, and firewall rules that open only to your own networks.

```bash
curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | bash
```

[`install.sh`](install.sh) verifies the signed stable release and installs `lumina-host-agent` into
`~/.local/bin`, adds the bar with `lumina-omarchy install`, and checks prerequisites with `doctor --json`.
It also installs signed GitHub release updates in the bar. Automatic installation
is opt-in and waits for connections to end; pairing is retained. See
[release updates](../docs/updates.md). Reinstalls require sharing to be off.
From a checkout, `omarchy/bin/lumina-omarchy install` does only the Omarchy part.

The installer requires a published stable Linux release; it never silently falls back
to an unverified download or a source build. Developers can explicitly build `main`:

```bash
curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | LUMINA_INSTALL_FROM_SOURCE=1 bash
```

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

Menu edits are validated before replacement. Customized entries and comments are
preserved across installation, update and removal. A failed refresh restores the
previous file; if the file changed in the meantime, the backup is retained and its
path is reported. Malformed originals or conflicting unmanaged Lumina IDs are
left intact with an error.

That adds:

- **The bar widget** (`lumina`, an Omarchy shell plugin), placed beside Tailscale.
  - Left click opens the panel; right click turns sharing on or off.
  - The monitor is hollow while sharing is off and lit while it's on. A dot in its
    corner means someone is watching right now.
- **The panel**, built from the same parts as Omarchy's Tailscale panel, and kept to
  what you need:
  - a sharing switch, how many devices are watching, and the security code
  - while sharing, a large QR code to scan with Lumina on a phone, drawn natively
    in the theme's text colour; it appears as soon as the panel opens
  - one address to type instead (Tailscale if you have it), with a Copy button
  - with `--ask-to-connect`, a device that asks: the name it gave (marked unverified),
    its address, a six-digit code to match on the device, and Decline, View only,
    Full control or Control + files. The cursor starts on Decline.
  - Keys: `j`/`k` move, Enter acts, `t` toggles sharing, `p` makes a new code, `c`
    copies the address, `l` copies the pairing link, `n` toggles nearby, `r`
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
lumina-omarchy remove
```

Or use **Remove › Services › Lumina**. This stops sharing and removes the widget,
the menu block and the tagged firewall rules. This computer's identity and paired
devices stay in `~/.local/share/lumina`; delete that folder to forget them.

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
| `plugin/Service.qml` | State, from `lumina-host-agent share status` |
| `plugin/LuminaIcon.qml` | The pixel monitor, drawn natively |
| `plugin/bin/lumina-pair-qr` | Pairing link plus its QR matrix, for the panel |
| `plugin/bin/lumina-addresses` | Tailscale and local addresses |
| `bin/lumina-omarchy` | install / remove / pair, and the menu's guards |

Check the manifest against Omarchy's own validator before publishing:
`omarchy plugin validate omarchy/plugin`.
