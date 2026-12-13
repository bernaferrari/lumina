<h1 align="center">
  <img src="store-listing/en-US/readme/hero.jpg" width="100%" alt="Lumina: saved computers, a live Omarchy session above the phone keyboard, and the Appearance picker with Omarchy themes">
</h1>

<p align="center"><strong>Omarchy, anywhere.</strong></p>

<p align="center">
  Your Hyprland desktop on your phone, tablet, another computer, or a browser.<br>
  No Lumina account required. Connect directly on your network.
</p>

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.lumina.app"><img src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" height="80" alt="Get it on Google Play"></a>
</p>

<p align="center">
  <a href="omarchy/README.md">Omarchy setup</a> ·
  <a href="docs/SECURITY.md">Security</a> ·
  <a href="docs/ARCHITECTURE.md">Architecture</a> ·
  <a href="CHANGELOG.md">Changelog</a>
</p>

> Lumina is a remote desktop that speaks Hyprland — workspaces, windows, keybinds, and the Omarchy menu, not just a picture and a mouse.

## Like other remote desktops. Until it isn't.

Most remote desktops stream pixels and a pointer. Lumina also talks to Hyprland, so the phone knows the same desktop you do.

<p align="center">
  <img src="store-listing/en-US/readme/tools.jpg" width="100%" alt="Verified pairing with a security code, windows grouped by workspace, and the Omarchy menu opened from the phone">
</p>

- **Workspaces and windows.** Tap a workspace or a window. Swipe to move between them. Open Windows, then Arrange, to move, swap, resize, or close.
- **Keyboard and trackpad.** Type from your phone, send Super shortcuts and desktop keys, or switch to a trackpad.
- **Omarchy menu.** Open the host menu from the phone and pin the actions you use most. The controls keep working with the video off.

## The app matches the computer's colours

Connect to a Tokyo Night machine and Lumina turns Tokyo Night. Change the host to Catppuccin or Gruvbox and the app follows — or pick any Omarchy theme yourself.

That is the point of the Appearance screen in the hero: same colours as the desktop you are on, so you always know which computer you are looking at.

## On a tablet

The whole desktop fits on screen. Keep the window list beside it, and put the keyboard on your phone if you like.

<p align="center">
  <img src="store-listing/en-US/readme/big-screen.jpg" width="100%" alt="An Omarchy desktop on a landscape tablet with the window list beside it, and a phone showing Lumina's keyboard">
</p>

## Set up the computer

Lumina is in pre-release. A public signed Omarchy package is pending. If you
have access to the repository, you can build the host from a checkout now.

1. From your Lumina checkout on Omarchy, run:

   ```bash
   bash omarchy/install-source.sh --from-checkout
   ```

   The installer builds the host and **Lumina Sharing**, checks capture and input prerequisites, and adds Lumina to your Omarchy bar and menu. Open Lumina Sharing from the launcher to see who’s watching and manage paired devices.

2. Click the Lumina icon in the bar to start sharing. It shows a pairing QR code.
3. In the app, choose **Add computer** and scan the code.

Stuck? `lumina-omarchy check` reports anything left to do. The [Omarchy setup guide](omarchy/README.md) covers permissions, removal, and command-line controls.

Connect over the same network or use Tailscale across networks. The Omarchy installer limits firewall access to those networks. You can also [host a connection server](docs/DISTRIBUTION.md#self-host-relay-operators). Lumina also runs on macOS, Windows, iPhone, iPad, and in the browser; the [development guide](docs/DEVELOPMENT.md#run-it) lists what each platform does.

### Control a Mac away from home

1. Connect the Mac and viewer to the same Tailscale network. Keep the Mac awake, signed in and running Lumina.
2. Start sharing on the Mac. In **System Settings → Privacy & Security**, allow screen recording for viewing and Accessibility for mouse and keyboard control. Restart sharing after changing permissions.
3. Choose **Pair a device**. Check that the invitation uses the Mac’s Tailscale IPv4 address and sharing port, typically `100.x.y.z:4433`. An invitation made with a home LAN address can stop working when you leave Wi-Fi. Send the new invitation privately.
4. On the viewer, choose **Add computer → ID or address** and paste the invitation. Before leaving, switch the viewer to cellular and test typing, moving the pointer and reconnecting.

If you import both a LAN invitation and a Tailscale invitation for the same Mac, Lumina remembers the latest address for each network. A relay-only invitation clears both saved addresses.

If you use access rules, allow the viewer to reach the Mac’s sharing port over UDP on the tailnet. A direct Tailscale connection usually feels faster than a relayed one. See [Tailscale connection types](https://tailscale.com/docs/reference/connection-types).

## Private by default

- **Direct connections** work without a Lumina account or a relay.
- **Optional relay sessions** use a connection server you run. By default it advertises Google STUN for address discovery. Google can see the public IP address of clients that use it. STUN does not carry the screen stream. Set `STUN_URLS` to an empty string to disable the default or supply your own STUN server. Configure TURN separately if needed.
- **Paired, then encrypted.** You confirm the computer's security code once; every session after that is end-to-end encrypted to that computer.
- **Actions, never commands.** The phone asks for things like "focus this window", and the computer checks each one against the live desktop. It never runs shell commands from the phone.

Browser connections have different trust boundaries. The [security guide](docs/SECURITY.md) has the details; report vulnerabilities through the [private advisory form](https://github.com/bernaferrari/lumina/security/advisories/new).

<sub>Building from source, the Omarchy host from `main`, releases, or contributing? See [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md). MIT licensed.</sub>
