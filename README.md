<p align="center">
  <img src="app/web/icons/icon-192.png" width="88" height="88" alt="Lumina icon">
</p>

<h1 align="center">Lumina</h1>

<p align="center"><strong>Omarchy, anywhere.</strong></p>

<p align="center">A remote desktop made for Omarchy and Hyprland. Your workspaces, windows, keyboard and Omarchy menu, from your phone, tablet, another computer or a browser. No account, no cloud.</p>

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.lumina.app"><img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" height="80" alt="Get it on Google Play"></a>
</p>

<p align="center">
  <a href="omarchy/README.md">Omarchy setup</a> ·
  <a href="docs/SECURITY.md">Security</a> ·
  <a href="docs/ARCHITECTURE.md">Architecture</a> ·
  <a href="CHANGELOG.md">Changelog</a>
</p>

<p align="center">
  <img src="store-listing/en-US/readme/hero.jpg" width="100%" alt="Lumina on three phones connected to an Omarchy desktop: the window list, a live session with Lumina's keyboard, and the Omarchy menu">
</p>

## Not a picture of your desktop. Your desktop.

<table>
  <tr>
    <td width="25%"><img src="store-listing/en-US/phone/phone-02-windows.jpg" alt="Windows grouped by workspace, drawn from their real layout"></td>
    <td width="25%"><img src="store-listing/en-US/phone/phone-03-menu.jpg" alt="The Omarchy menu, opened from the phone"></td>
    <td width="25%"><img src="store-listing/en-US/phone/phone-04-keyboard.jpg" alt="An editor on the Omarchy desktop above Lumina's keyboard with Ctrl, Super and Alt"></td>
    <td width="25%"><img src="store-listing/en-US/phone/phone-06-pair.jpg" alt="Adding a computer from its QR code, with its identity to verify"></td>
  </tr>
</table>

Most remote desktops send a picture and a mouse. Lumina also speaks Hyprland, so the phone knows your workspaces, windows, keybinds, menu and theme.

- **Workspaces and windows.** Tap a workspace, tap a window, swipe to the next one. Hold a window in the picture to move, swap, resize or close it.
- **Keyboard and pointer.** Type with your phone keyboard, send Super shortcuts and desktop keys, or switch to a trackpad.
- **Apps and commands.** Open the host's Omarchy menu and pin the actions you use most. The controls keep working with the video off.

## On a tablet

The whole desktop fits on screen, with the window list beside it.

<p align="center">
  <img src="store-listing/en-US/tablet10/tablet10-01-session.jpg" width="80%" alt="Lumina on a landscape tablet showing an Omarchy desktop with the window list pinned beside it">
</p>

## Set up the computer

Run this on the Omarchy computer you want to reach:

```bash
curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | bash
```

The installer verifies and installs the latest stable host, checks capture and input permissions, and adds Lumina to your Omarchy bar and menu with firewall rules for your own networks and Tailscale only. Click the bar icon to turn sharing on and show a pairing QR code; `lumina-omarchy check` reports anything left to do. Then choose **Add computer** in the app and scan the code. The [Omarchy setup guide](omarchy/README.md) covers input permissions, removal and command-line controls.

Use the same network or Tailscale. A Lumina ID outside those networks goes through a [connection server you run yourself](docs/DISTRIBUTION.md#self-host-relay-operators). Lumina also runs on macOS, Windows, iPhone, iPad and in the browser; the [development guide](docs/DEVELOPMENT.md#platforms-and-connections) lists what each platform does.

## Private by default

There is no account and no vendor cloud. You pair by QR code and confirm the computer's security code on first contact; after that, sessions are end-to-end encrypted over QUIC against the identity pinned at pairing, with separate encrypted channels for control, video and audio. The phone sends actions such as "focus this window", never shell commands, and the computer checks each one against the live desktop. Browser connections have different trust boundaries; read the [security guide](docs/SECURITY.md) before exposing a gateway, and report vulnerabilities through the [private advisory form](https://github.com/bernaferrari/lumina/security/advisories/new).

<sub>Building from source, the Omarchy host from `main`, releases or contributing? See [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md). MIT licensed.</sub>
