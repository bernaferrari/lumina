<h1 align="center">
  <img src="store-listing/en-US/readme/hero.jpg" width="100%" alt="Lumina: the list of saved computers, a live Omarchy session above Lumina's keyboard, and the Omarchy themes Lumina can wear">
</h1>

<p align="center"><strong>Your Hyprland desktop, in your pocket.</strong></p>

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

## Not a picture of your desktop. Your desktop.

<p align="center">
  <img src="store-listing/en-US/readme/tools.jpg" width="100%" alt="Adding a computer with its identity to verify, the windows grouped by workspace, and the Omarchy menu opened from the phone">
</p>

Most remote desktops send a picture and a mouse. Lumina also speaks Hyprland, so the phone knows your workspaces, windows, keybinds, menu and theme.

- **Workspaces and windows.** Tap a workspace, tap a window, swipe to the next one. Hold a window in the picture to move, swap, resize or close it.
- **Keyboard and pointer.** Type with your phone keyboard, send Super shortcuts and desktop keys, or switch to a trackpad.
- **Apps and commands.** Open the host's Omarchy menu and pin the actions you use most. The controls keep working with the video off.
- **Your theme.** Lumina wears the computer's Omarchy theme while you're connected, or pick Tokyo Night, Catppuccin, Gruvbox or any other Omarchy theme yourself.

## On a tablet

The whole desktop fits on screen, with the window list pinned beside it and the keyboard on your phone if you like.

<p align="center">
  <img src="store-listing/en-US/readme/big-screen.jpg" width="100%" alt="Room for every window: an Omarchy desktop on a landscape tablet with the window list beside it, and a phone with Lumina's keyboard in front">
</p>

## Set up the computer

1. On the Omarchy computer, run:

   ```bash
   curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | bash
   ```

   It installs the latest stable host, checks capture and input permissions, and adds Lumina to your Omarchy bar and menu.
2. Click the Lumina icon in the bar to turn sharing on. It shows a pairing QR code.
3. In the app, choose **Add computer** and scan the code.

Stuck? `lumina-omarchy check` reports anything left to do, and the [Omarchy setup guide](omarchy/README.md) covers permissions, removal and command-line controls.

Connect over the same network or Tailscale; the installer only opens the firewall to those. Reaching a computer anywhere else goes through a [connection server you run yourself](docs/DISTRIBUTION.md#self-host-relay-operators). Lumina also runs on macOS, Windows, iPhone, iPad and in the browser; the [development guide](docs/DEVELOPMENT.md#platforms-and-connections) lists what each platform does.

## Private by default

- **No account, no cloud.** Nothing goes through a Lumina server.
- **Paired, then encrypted.** You confirm the computer's security code once; every session after that is end-to-end encrypted to that computer.
- **Actions, never commands.** The phone asks for things like "focus this window", and the computer checks each one against the live desktop. It never runs shell commands from the phone.

Browser connections have different trust boundaries. The [security guide](docs/SECURITY.md) has the details; report vulnerabilities through the [private advisory form](https://github.com/bernaferrari/lumina/security/advisories/new).

<sub>Building from source, the Omarchy host from `main`, releases or contributing? See [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md). MIT licensed.</sub>
