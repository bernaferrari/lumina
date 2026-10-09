# Why Lumina

**Omarchy, anywhere.** Your Omarchy desktop, from your phone, your laptop or a browser,
made for Hyprland and dressed in your theme.

What Lumina does better, for the people it's built for: Omarchy and Hyprland users.
Every claim is backed by this repository or by the competitor's own documentation
(see [research/remote-desktop-competitors.md](research/remote-desktop-competitors.md)).
Claims we can't back yet are listed at the end; they stay out of marketing.

## 1. It works on Hyprland. Most remote desktops don't.

| Tool | Hosting a Hyprland / Wayland desktop, per its own docs |
|---|---|
| AnyDesk | Incoming sessions require Xorg. Wayland is outgoing only. |
| RustDesk | Wayland is experimental. On Hyprland it needs the RemoteDesktop portal, which xdg-desktop-portal-hyprland doesn't implement (Omarchy's own remote plan rejects it for this). |
| TeamViewer | Experimental, compositor by compositor. |
| VNC (wayvnc) | Works, but unencrypted by default and software-encoded. |
| Sunshine | Works. It's a game streamer: browser admin, PIN pairing, no desktop controls. |
| **Lumina** | Captures through Hyprland's own screencopy: no portal prompt, no XWayland, no monitor chooser. |

**Line:** *Made for Hyprland, where the big names aren't.*

## 2. It understands your desktop, not just its pixels.

Every other tool sends a picture and a mouse. Lumina also talks to Hyprland directly. It
knows your workspaces, windows, keybinds, Omarchy menu, theme, notifications and lock screen.

- **From a phone, that's the difference between usable and not.** No pinching to find a
  2-pixel workspace number: tap the workspace, tap the window, swipe to the next one.
- **It keeps working when the picture doesn't.** Desktop control runs on its own tiny,
  authenticated channel. It works with video off, on a bad connection, or next to Sunshine.
- **Safe by design.** The phone sends actions ("focus this window"), never shell commands.
  The host re-checks each one against the live desktop before doing it.

**Line:** *Not a picture of your desktop. Your desktop.*

## 3. Setup takes one command, and then it lives in your bar.

What Omarchy's own remote plan says about Sunshine today: browser admin over a self-signed
certificate, invented credentials, a PIN typed into a web form, no menu entries, and
firewall rules that break if Tailscale is installed second.

Lumina:
- `lumina-omarchy install` adds a bar widget beside Tailscale, Omarchy menu entries, and
  firewall rules for your own networks and Tailscale only, whatever the install order.
- Pair by scanning a QR code, or by reading a 9-digit Lumina ID. You confirm a security
  code on first contact; nothing goes through a browser.

**Line:** *One command. Then it's in your bar.*

## 4. Private by default.

- No account. No vendor cloud. (AnyDesk and TeamViewer route through theirs, and their
  free tiers are personal-use only.)
- End-to-end encrypted over QUIC, with each computer's identity pinned at pairing.
- On Tailscale it just works. Away from home, a Lumina ID goes through a connection
  server you run yourself.
- Open source, in Rust.

**Line:** *No account. No cloud. Yours.*

## 5. It looks like Omarchy, because it is.

All 22 Omarchy themes, following the computer's theme live. Keyboard-first like Omarchy:
Ctrl+Alt+Space search, Ctrl+Alt+1–9 workspaces. One app on Omarchy, macOS, Windows,
Android, iOS and the web.

**Line:** *It wears your theme.*

## Not claimed (yet)

- **Speed versus others.** Our numbers are QUIC loopback (11 ms handshake), not
  glass-to-glass. Don't say "faster" until a matched bakeoff exists (QUALITY_SCORECARD.md).
- **Login screen, reboot and headless.** These aren't verified.
- **Physical-device acceptance everywhere.** It's an engineering beta; say so.
