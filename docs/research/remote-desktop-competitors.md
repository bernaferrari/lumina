# Remote desktop competitor evidence

Date: 2026-10-03

## Evidence boundary

These are published capabilities and limitations from first-party documentation,
not measured results from a matched competitor test. We have not run the listed
products on the same hosts, clients, networks, versions, or workloads. Marketing
claims about speed, reliability, safety, or scale are not proof of superiority.
Feature availability also depends on the edition, host OS, client OS, compositor,
permissions, hardware, and installed drivers. An undocumented capability is
unknown rather than absent.

This note supplies comparison requirements for Lumina. It does not assign numeric
product ratings or establish that Lumina beats any competitor. Lumina's current
assessment and engineering evidence belong in [QUALITY_SCORECARD.md](../QUALITY_SCORECARD.md).

## Connection, deployment, and commercial boundaries

| Product / edition | Documented connection and setup | Edition boundary |
| --- | --- | --- |
| RustDesk client + Server OSS | Public infrastructure works by default; users connect using ID/password. Self-hosted `hbbs` handles rendezvous/signaling and `hbbr` relays when direct connectivity fails. Clients need the server address/key configured. | Client is open source; OSS server supplies the basic connection infrastructure. Self-hosting alone does not imply a managed enterprise service. [Client guide](https://rustdesk.com/docs/en/client/), [OSS server](https://rustdesk.com/docs/en/self-host/rustdesk-server-oss/), [client repository/license](https://github.com/rustdesk/rustdesk). |
| RustDesk Server Pro | Self-hosted commercial server built around the same core; Docker/script installation, licensing, HTTPS, and client configuration are explicit setup steps. | Adds accounts, web console/API, OIDC/LDAP/2FA, address books, device management, policy synchronization, access controls, logs, multiple relays, custom client generator, and self-hosted web client. These must be compared separately from OSS. [Pro documentation](https://rustdesk.com/docs/en/self-host/rustdesk-server-pro/). |
| AnyDesk | Cloud service for ordinary clients; unattended access uses a configured password. Ultimate On-Premises hosts a private appliance with custom clients and can operate without internet when both endpoints reach it. | Free use covers personal, noncommercial activity; work-related access requires a license. On-Premises is Ultimate; SSO and deployment features vary by plan. [Unattended setup](https://support.anydesk.com/docs/unattended-access), [On-Premises](https://support.anydesk.com/docs/on-premises), [use boundary](https://anydesk.com/en/professional-use), [plans](https://anydesk.com/en). |
| TeamViewer Remote / Tensor | Uses master-server handshake, then direct UDP/TCP or routed fallback; vendor documentation says ports need not be opened. Attended setup supports session invitations and a desktop/web client. | Free is for personal use; managed devices, concurrency, mobile support, and administration vary by license. Tensor includes enterprise identity/policy capabilities. [Connection/security statement](https://www.teamviewer.com/en/global/support/knowledge-base/teamviewer-remote/security/security-statement/), [setup](https://www.teamviewer.com/en/products/remote/get-started/), [product editions](https://www.teamviewer.com/en-au/legal/product-descriptions/teamviewer-remote/). |
| Screens 5 (Edovia) | Apple clients connect to Mac screen sharing or VNC servers on Windows/Linux/Raspberry Pi. Library supports nearby discovery, Screens Connect, and Tailscale devices; SSH tunneling/keys are available. | Apple client platforms only: Mac, iPhone, iPad, Vision Pro. It is not a Windows/Linux client. Screens Connect requires an account; router/manual setup remains relevant. [Current product](https://edovia.com/en/screens), [library/setup](https://help.edovia.com/en/screens-5/getting-started/basics). |
| NoMachine 10 | Direct IP access uses a host installation and client/player. NoMachine Network is a separate subscription for machine-ID connectivity without managing IP/network setup. | The formerly free server was discontinued in v10; server requires subscription or evaluation. Clients remain free. Personal Edition, Enterprise Desktop, Linux terminal/virtual desktop products, Cloud Server, and Network are distinct offerings. [Current FAQ](https://www.nomachine.com/support/faq), [edition comparison](https://www.nomachine.com/everybody/compare-features). |
| Moonlight + Sunshine | Self-hosted Sunshine host with browser configuration and PIN pairing; Moonlight client discovers/adds host. Internet setup uses UPnP, port forwarding, IPv6, or an overlay such as Tailscale. | Moonlight is free, open source, GPLv3; Sunshine is a separate host. Current Sunshine documentation also describes an optional paid Windows Virtual HID Driver; core input can fall back to SendInput and some gamepads to ViGEmBus. [Moonlight](https://moonlight-stream.org/), [setup](https://github.com/moonlight-stream/moonlight-docs/wiki/Setup-Guide), [Sunshine installation/input](https://docs.lizardbyte.dev/projects/sunshine/latest/md_docs_2getting__started.html). |

## Input, desktop workflow, and media

- **RustDesk:** Client documentation exposes audio, recording, clipboard, password,
  and hardware codec settings. Advanced settings document text clipboard, file
  copy/paste (the listed UI labels it Windows-only), displays in separate windows,
  use of all local displays, 4:4:4 color, image-quality controls, and configurable
  FPS up to 120. Supported codecs include VP8/VP9/AV1 software and H.264/H.265
  hardware. Configuration ranges are not achieved frame-rate measurements.
  [Client](https://rustdesk.com/docs/en/client/),
  [advanced settings](https://rustdesk.com/docs/en/self-host/client-configuration/advanced-settings/),
  [codec overview](https://rustdesk.com/docs/en/).
- **AnyDesk:** Documents input, clipboard/file clipboard, file manager, audio,
  restart, recording, and per-session permission profiles. Multiple remote
  displays can be switched; simultaneous viewing uses multiple windows/connections.
  Remote audio is documented; macOS audio transmission requires macOS 13+ and
  AnyDesk 7.2+. Android control may require an accessibility control plugin.
  [Permissions](https://support.anydesk.com/docs/command-line-interface-for-windows),
  [multiple displays](https://support.anydesk.com/how-do-i-work-with-multiple-displays),
  [audio](https://support.anydesk.com/Audio),
  [macOS](https://support.anydesk.com/docs/anydesk-for-macos),
  [Android](https://support.anydesk.com/docs/anydesk-for-android).
- **TeamViewer:** Documents unattended access, multiple monitors, file transfer,
  UAC control, and session recording. Free-license file transfer is limited to one
  file at a time in its feature overview. File transfer can run without screen
  control; drag/drop is documented for Windows. Product descriptions list remote
  sound, clipboard, and input features, but this review does not establish audio
  parity on every host/client OS pair.
  [Free features](https://www.teamviewer.com/en/global/support/knowledge-base/teamviewer-remote/licenses/licenses-and-features/free-license-feature-overview/),
  [file transfer](https://www.teamviewer.com/en/solutions/use-cases/file-transfer/),
  [product description](https://www.teamviewer.com/en-au/legal/product-descriptions/teamviewer-remote/).
- **Screens:** Documents touch/trackpad modes, physical pointing devices/keyboards,
  Apple Pencil, international keyboard controls, and adaptive quality. Rich
  clipboard is supported with remote Macs; Windows/Linux/Raspberry Pi use plain
  text. Files transfer between Apple clients and a remote Mac. Remote audio is
  explicitly unavailable. Multiple displays can be selected or shown together on
  remote Macs. [Product capabilities](https://edovia.com/en/screens),
  [input features](https://help.edovia.com/en/screens-5/features/),
  [audio limitation](https://help.edovia.com/en/screens-5/faq/audio-video).
- **NoMachine:** Lists audio/video, H.264/VP8, display switching, clipboard/file
  workflows, disk mapping, printing, USB forwarding, recording, and reconnect.
  Enterprise adds browser access and broader administration. H.264 includes
  hardware acceleration and software fallback; exact hardware/edition/platform
  availability matters. [Feature comparison](https://www.nomachine.com/everybody/compare-features),
  [codec details](https://www.nomachine.com/support/faq).
- **Moonlight/Sunshine:** Moonlight publishes up-to-4K HDR and PC-client 120 FPS
  support. Keyboard/mouse/touchscreen and gamepads are documented; the PC client
  can type clipboard text on the host. This is not proof of bidirectional rich
  clipboard or file transfer. Sunshine supplies software/GPU encoding, host audio,
  and monitor-switch shortcuts. HEVC/AV1 profiles depend on encoder/client
  support. Do not infer support-desk file management or simultaneous independent
  multi-monitor windows from game streaming capability.
  [Moonlight capabilities](https://moonlight-stream.org/),
  [input guide](https://github.com/moonlight-stream/moonlight-docs/wiki/Setup-Guide),
  [Sunshine compatibility](https://docs.lizardbyte.dev/projects/sunshine/latest/),
  [configuration](https://docs.lizardbyte.dev/projects/sunshine/latest/md_docs_2configuration.html),
  [audio/monitor setup](https://docs.lizardbyte.dev/projects/sunshine/latest/md_docs_2getting__started.html).

## Linux: capture is different from login and unattended access

| Product | Published Linux limits and capabilities |
| --- | --- |
| RustDesk OSS / Pro | Wayland support remains experimental. Access to the login screen after reboot/logout requires X11. Pro administration does not remove this client/platform limitation. [Linux guide](https://rustdesk.com/docs/en/client/linux/). |
| AnyDesk | Incoming sessions require an Xorg graphical desktop. Wayland supports outgoing sessions only. Official support is limited to listed, unmodified distributions. [Supported OS](https://support.anydesk.com/docs/supported-operating-systems), [Linux guide](https://support.anydesk.com/docs/anydesk-for-linux-raspberry-pi). |
| TeamViewer | Experimental, compositor-specific support. GNOME portal sessions require approval and do not expose lock/login screens; GNOME is single-monitor. Stored portal permissions can permit semi-unattended sessions. Tested wlroots integration on Sway/labwc/Wayfire provides unattended access. KDE behavior depends on version; the article says login control stops from KDE 6.8. Vendor still recommends Xorg for robust unattended use. [Current first-party Wayland article](https://community.teamviewer.com/English/discussion/122410/teamviewer-support-on-wayland-experimental-state). |
| Screens | Linux requires a VNC server; capabilities of that server/compositor determine capture, login, and unattended behavior. The cited Screens documentation does not establish uniform Wayland support. [Requirements](https://edovia.com/en/screens). |
| NoMachine | Physical Wayland desktops supported since v6.1, EGL capture enabled by default since v8. D-Bus/PipeWire required for multiple monitors, blanking, cursor tracking, and resize. Physical Wayland note lists no headless support, automatic lock at disconnect, or file drag/drop; warns of cursor/clipboard problems and autorepeat under delay. v10 separately adds Wayland virtual desktops/custom sessions for GNOME 49+. [Physical Wayland limits](https://kb.nomachine.com/AR02P00969), [v10 release](https://kb.nomachine.com/SU07X00282). |
| Sunshine | Documents KMS/DRM, wlroots Wayland, XDG portal, KWin, and X11 capture. KMS requires `cap_sys_admin`; AppImage/Flatpak do not support KMS. Input needs appropriate input-group permissions. Listed capture support is not evidence of every login manager, lock screen, headless system, or reboot path. [Compatibility](https://docs.lizardbyte.dev/projects/sunshine/latest/), [capture configuration](https://docs.lizardbyte.dev/projects/sunshine/latest/md_docs_2configuration.html), [packages/input](https://docs.lizardbyte.dev/projects/sunshine/latest/md_docs_2getting__started.html). |

## Security and enterprise comparisons

RustDesk documents NaCl-based end-to-end encrypted P2P connections. Server Pro
adds centralized access controls, identity integration, policy and logs.
Self-hosting and code availability are deployment attributes rather than evidence
of an independently verified security advantage.
[RustDesk security feature](https://rustdesk.com/docs/en/),
[Pro controls](https://rustdesk.com/docs/en/self-host/rustdesk-server-pro/).

AnyDesk publishes TLS 1.3/AES, permission controls, 2FA, session logs, deployment
packages, SSO, and On-Premises. TeamViewer publishes endpoint encryption; Tensor
adds SSO/MFA, conditional access, SCIM provisioning, and audit/governance controls.
These set a wider enterprise baseline than encrypted video alone. Exact
cryptography and entitlement must be read for the deployed version/edition;
vendor assurances do not substitute for threat-model and implementation review.
[AnyDesk security](https://anydesk.com/en/security?debugCountry=DE),
[AnyDesk editions](https://anydesk.com/en),
[TeamViewer security](https://www.teamviewer.com/en/global/support/knowledge-base/teamviewer-remote/security/security-statement/),
[Tensor](https://www.teamviewer.com/en-us/products/tensor/).

Screens offers SSH tunneling and custom keys. NoMachine publishes encrypted
traffic, 2FA, OS authentication and enterprise identity integration; v10 adds
OAuth/OIDC SSO to enterprise products. Sunshine has browser credentials and client
pairing, with separately configurable stream encryption: documented defaults are
LAN disabled and WAN enabled when the client supports it; mandatory encryption is
mode 2. Do not label every Sunshine stream encrypted without checking negotiated
policy.
[Screens](https://edovia.com/en/screens),
[NoMachine controls](https://www.nomachine.com/everybody/compare-features),
[NoMachine v10 identity](https://kb.nomachine.com/SU07X00282),
[Sunshine encryption configuration](https://docs.lizardbyte.dev/projects/sunshine/latest/md_docs_2configuration.html).

## What a defensible Lumina comparison needs

Use scenario results for each supported host/client pair: first connection,
direct and forced-relay routes, off-site/mobile-network access, touch and physical
input, Unicode/layouts/modifiers, clipboard directions/types, file interruption
and resume, host audio, monitor selection/resize, and recovery after sleep,
reboot, logout, lock, and network loss. Measure input-to-photon latency, frame
delivery, text readability at matched bandwidth, resource use, and sustained
session failure rates on matched hardware and network conditions. Preserve
versions, edition, setup steps, traces, and outcomes. Run both the default
experience (normal installation/settings, user effort and connection success)
and matched-profile measurements (same resolution/FPS target, network budget,
hardware, workload, and comparable quality settings). Optimizing one product
while leaving another at its defaults cannot establish a speed/quality win.

Practical win conditions are complete, repeatable workflows: fewer setup steps
with successful off-site connection; reliable Wayland input/clipboard across the
declared compositors; recovery without stuck input or lost work; readable text
and stable audio at the same bandwidth; and auditable access policy for the
declared deployment. Measure each against the relevant competitor edition rather
than treating a single feature as victory across the product.

A universal numeric ranking is unsupported by this research. A useful rating
must identify the category, scenario, edition, supported OS pair, acceptance
criteria, measured result, and confidence. Lumina's source-level implementation,
unit tests, live acceptance, and matched competitor measurements are separate
evidence levels. Documented competitor limits reveal opportunities; only
completed Lumina acceptance and matched measurements establish a win.
