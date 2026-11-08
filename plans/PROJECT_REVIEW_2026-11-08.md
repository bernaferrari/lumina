# Lumina project review

Reviewed November 8, 2026 against `1d029118`. This is a review, not an implementation change.

## Verdict

**Blocked for a claim of best-in-class remote desktop.** Lumina has a compelling advantage in its structured Omarchy controls, but basic input, recovery, onboarding consistency and current Omarchy compatibility need work before adding more features. Keep the computer-first home, named themes, explicit pairing identity, separate companion channel and capability-gated controls. Those are good foundations.

The most valuable next release would make Omarchy 4.5 feel native from every viewer, while making connection failures and input ownership predictable. Another protocol or another settings page would contribute less.

## Scope and limits

The review covered native screen families and platform shells, browser viewer and extension, website/docs flows, Omarchy companion models/actions, connection resolution, reconnect policy, capture/encoding hotspots, and verification infrastructure. Source findings were checked against their callers where relevant. The native, web and reliability audits ran separately, followed by verification of the findings included below.

I visually inspected the stored phone Home, Windows, Keyboard, Menu, Pairing and Appearance captures, the tablet session capture, and the website's portrait session image. These are existing captures, not new screenshots of this revision. The screen inventory below is source-based; it is not a claim that every screen was exercised on hardware.

Executed validation:

- `node --test app/web/test/*.test.mjs`: 225 passing tests.
- From `website/`, `node scripts/check-docs.mjs`: 13 documentation pages plus exports, links, images, search, 404s and sitemap passed.
- Executed the actual browser global-shortcut handler in isolation: `?` with remote canvas focus opens help and prevents remote typing.
- Executed the quality-scorecard script with in-memory filesystem substitutes: stale device evidence from a different build was accepted when engineering inputs were current.

Not performed: live native walkthroughs, physical phone/tablet accessibility acceptance, an Omarchy 4.5 session, off-site WAN sessions, new latency/thermal/GPU benchmarks, full Rust/Gradle builds, dependency advisory audit, or a line-by-line review of every Rust crate and vendored dependency. No new exploitable security vulnerability was established. This report distinguishes source defects, compatibility gaps, product judgments and missing validation.

## Omarchy 4.5 changes the requirements

Omarchy 4.5 introduces floating workspaces with a dock alongside tiling and scrolling. This is still Hyprland. `Super+L` cycles layouts; `Super+M` minimizes to the dock. Each monitor now has its own workspace slots. See the [official release notes](https://omarchy.org/news/2026/11/omarchy-4-5/).

The upstream implementation matters:

- The [4.5 workspace bar](https://raw.githubusercontent.com/omacom/omarchy/v4.5.0/shell/plugins/bar/widgets/Workspaces.qml) computes workspace IDs from monitor blocks and local slots.
- [Layout lookup](https://raw.githubusercontent.com/omacom/omarchy/v4.5.0/bin/omarchy-hyprland-workspace-layout-current) combines Hyprland's tiled layout with Omarchy's saved mode. A window's `floating` flag alone cannot identify the workspace mode.
- [Layout switching](https://raw.githubusercontent.com/omacom/omarchy/v4.5.0/bin/omarchy-hyprland-workspace-layout-toggle) applies the mode, saves it, refreshes bar/dock state and may load titlebar support. Merely sending a window-floating toggle would miss these semantics.
- [Minimize](https://raw.githubusercontent.com/omacom/omarchy/v4.5.0/bin/omarchy-hyprland-window-minimize) moves a window to a special workspace and remembers its original workspace in tags. Generic focus is not a complete restore operation.

### The interaction I recommend

Give the session header two independent controls:

| Control | Choices | Meaning |
| --- | --- | --- |
| Workspace layout | Tiling / Scrolling / Floating | Changes the remote workspace's window management |
| Pointer | Direct touch / Trackpad | Changes how touch on this viewer controls the pointer |

Physical mice should continue to act as mice in either touch mode. Never force the user to change window layout merely to use a mouse.

The header should identify the selected monitor and its local workspace, for example `Desk monitor · Workspace 2 · Floating`. Layout selection should show pending state, then the host-confirmed result. Remember touch preference per computer/device. Read layout from the host every time it changes, including changes made locally at the computer.

Floating mode needs draggable titlebars, practical resize handles, maximize/restore, minimize/restore and a usable list of minimized windows. Tiling needs swap and resize operations that describe what they actually do. Scrolling needs navigation through off-screen windows without treating the current monitor viewport as the entire arrangement. Keep a button-based alternative to each gesture.

Use explicit host actions such as setting a workspace layout and setting window bounds. Make repeated requests idempotent and target a stable monitor/workspace/window identity. Preserve existing authorization, control leases, request IDs and live target validation. Avoid implementing explicit selection by repeatedly sending an unacknowledged cycle shortcut.

The host snapshot needs monitor identity, workspace slot/display name, selected and visible workspace state, layout mode, window visibility/minimized state, original workspace for restoration, and reliable stacking information where supported. Advertise capabilities individually. Older hosts should retain generic mouse/keyboard operation and show that structured layout controls require an update.

## Prioritized findings

P1 means the next correctness/compatibility milestone; P2 means meaningful follow-up. S is hours, M roughly one or a few days, L multiple days. Estimates include targeted tests and are directional. Risk means risk of changing the implementation, not severity of the existing problem.

### P1: connection, input and identity

| ID | Finding and impact | Evidence | Change | Effort / risk / confidence |
| --- | --- | --- | --- | --- |
| R01 | Temporary relay failures can terminate automatic reconnect. The classifier sees “relay” before “timed out” or “unreachable”, then excludes that bucket from retries. | `shared/connectivity/src/commonMain/kotlin/com/lumina/connectivity/relay/RelayHttp.kt:98`; `shared/engine/src/commonMain/kotlin/com/lumina/engine/rust/RustBridgeErrorMapping.kt:80,119`; `shared/ui/src/commonMain/kotlin/com/lumina/ui/viewmodel/session/SessionLifecyclePolicy.kt` | Preserve typed retryability through the network boundary. Retry connectivity failures and suitable 5xx statuses; keep authentication/trust failures terminal. Test through the reconnect policy. | M / low / high |
| R02 | TCP reachability is used to select a UDP/QUIC endpoint. A stale LAN address answering TCP refusal can mask a working tailnet route; a working UDP host with dropped TCP can be rejected. | `shared/connectivity/src/commonMain/kotlin/com/lumina/connectivity/resolver/ProbingEndpointCandidateConnector.kt:66,78`; `EndpointCandidateSelection.kt:152,193` | Retain eligible candidates until an authenticated session opens. Treat TCP results as hints, or use native connection attempts. Do not call reachability `identityVerified`. This is not a TLS authentication bypass; later pin checks remain. The paired-preconnect path already preserves candidates and is outside this specific defect. | M–L / medium / high source confidence; network reproduction pending |
| R03 | A failed connection overwrites successful-session history and the next auto-connect target. Clicking a computer marks it online and stamps `lastConnected` before a session succeeds. | `shared/ui/src/commonMain/kotlin/com/lumina/ui/viewmodel/HomeViewModel.kt:715`; `viewmodel/home/HomeConnectCoordinator.kt:115`; `HomeViewModel.kt:242` | Separate last attempted, last reachable and last successful. Update successful history only after authenticated connection. | M / medium / high |
| R04 | A PIN can be created that the unlock UI cannot type. Setup accepts Unicode digits while unlock emits ASCII digits only. | `shared/ui/src/commonMain/kotlin/com/lumina/ui/security/SetPinDialog.kt:81,89`; `AppLockScreen.kt:203,219` | Apply one normalization/validation rule at creation and verification. Include migration/recovery for existing non-ASCII PINs; do not just change hashing and strand them. | M / medium / high |
| R05 | Browser viewer shortcuts steal remote input. `?` opens help, and Ctrl/Cmd+Shift+S and F11 are intercepted without the canvas-focus exception already used for Escape. | `app/web/src/app.js:1654,1671,1685,1702`; forwarding at `1051` | Give the focused remote canvas ownership of ordinary typing and remote shortcuts. Reserve a documented viewer escape chord. Test punctuation and both key-down/key-up ownership through dialogs. | M / medium / high; `?` reproduced |
| R06 | Browser text submission discards the draft even when transport send returns false. | `app/web/src/app.js:1232`; `app/web/src/session-control.js:50,62` | Keep the draft and show retry until accepted by the current session. Bind retry to the original computer; never silently deliver it to a different session. | S–M / low / high |

### P1: Omarchy 4.5 compatibility

| ID | Finding and impact | Evidence | Change | Effort / risk / confidence |
| --- | --- | --- | --- | --- |
| O01 | Empty-workspace discovery parses an obsolete bar-source shape. It requires literal integers in `var ids` and limits them to 1–10. Omarchy 4.5 uses expressions such as `base + 1`, so discovery returns no declared slots. Switching/moving to an empty, not-yet-live slot is then rejected. | `rust/lumina-host-agent/src/companion_workspaces.rs:6,10,47`; `companion_dispatch.rs:34,75`; upstream bar linked above | Replace source-code scraping with a versioned adapter for monitor blocks/slots and live workspace state. Support empty slots on all monitors. Add fixtures from released Omarchy versions. | M / medium / high |
| O02 | No first-class workspace layout selector can be built on the current model. Workspaces contain only ID/name/active/window count; actions have window floating, but no workspace layout operation. | `rust/lumina-core/src/companion/snapshot.rs:211`; `rust/lumina-core/src/companion/action.rs:10`; `rust/lumina-host-agent/src/companion_snapshot.rs:234` | Add layout state and an explicit set-layout capability with host-confirmed feedback. Preserve Omarchy persistence, dock and titlebar behavior. | L / medium / high |
| O03 | Workspace navigation combines IDs globally. Next/previous can jump between monitors rather than following the current monitor's slots. The model cannot distinguish focused workspace from a workspace visible on another monitor. | `shared/ui/src/commonMain/kotlin/com/lumina/ui/viewmodel/session/CompanionWorkspaceNavigation.kt:7`; `rust/lumina-host-agent/src/companion_dispatch.rs:336`; snapshot model above | Make navigation monitor-aware and use local slot labels. Keep cross-monitor moves explicit. Test unplug/replug and visiting workspaces. | L / medium / high |
| O04 | Floating windows do not get a spatial arrangement UI. The mini-map excludes them; lift targets have swap/workspace/resize/close but no free-position move. Window metadata has no minimized state or restoration origin. | `shared/ui/src/commonMain/kotlin/com/lumina/ui/components/session/WindowArrangeUi.kt:289`; `CompanionWindowLift.kt:71,167`; `rust/lumina-core/src/companion/snapshot.rs:219` | Render overlapping floating windows with correct stacking, and add bounded position/size plus minimize/restore operations. Raw mouse control remains available today; the gap is structured first-class support. | L / high / high |
| O05 | Touch window lifting and ordinary remote input compete. The lift recognizer activates at 80% of long-press timeout over a window; it does not filter pointer type. The inner recognizer also maps a long press to right-click. | `shared/ui/src/commonMain/kotlin/com/lumina/ui/components/session/CompanionLiveRemote.kt:302`; `CompanionWindowLift.kt:255`; `SessionVideoGestures.kt:200` | Move arranging behind an explicit mode, titlebar handle or unambiguous gesture. Ignore physical mouse events in the touch-lift recognizer. Add integration tests for stationary mouse holds, right-click, long-press and drag cancellation. Exact event timing still needs runtime reproduction; do not assume every long press follows the same path. | M / medium / medium for runtime symptom |
| O06 | The fixed theme-menu action still targets `style.theme`; Omarchy 4.5's route is `appearance.theme`. | `rust/lumina-host-agent/src/companion_dispatch.rs:378`; [4.5 menu definition](https://raw.githubusercontent.com/omacom/omarchy/v4.5.0/default/omarchy/omarchy-menu.jsonc) | Resolve the installed route/capability with a legacy fallback. Test the semantic shortcut separately from the dynamically mirrored menu. | S / low / high source compatibility confidence |

### P2: clear failures, usable secondary flows and accessibility

| ID | Finding and impact | Evidence | Change | Effort / risk / confidence |
| --- | --- | --- | --- | --- |
| U01 | Browser touch input is immediate mouse-down/move, with browser gestures disabled. There is no complete touch scroll/zoom/right-click/trackpad recognizer. | `app/web/src/app.js:1008`; `app/web/styles/main.css:561` | Separate touch intent from physical mouse input. Add explicit Direct/Trackpad modes and gesture tests. This is a release blocker if mobile browser usability is promised. | L / high / high |
| U02 | Browser screen-share failure is written into the host card and then hidden by teardown. | `app/web/src/app.js:1276,1284` | Keep an actionable failure visible on the returned page; distinguish permission denial, unavailable capture and registration failure. | S / low / high |
| U03 | Setup promises browser connection using a bare 9-digit ID/password, but validation rejects that route and requires a pairing link. | `app/web/install.html:22`; `app/web/extension/popup.html:20`; `app/web/src/connect-form.js:15` | Align all entry points around secure invitations. Do not weaken pairing to satisfy old instructions. | S / low / high |
| U04 | Browser downloads retain the complete file in memory with no per-file/aggregate byte budget, then construct a Blob. Large transfers can terminate the tab and session. | `app/web/src/session-files.js:95,129,182` | Stream to a writable destination where supported. Bound buffered fallback and concurrent transfers; offer cancellation and explicit size feedback. | M–L / medium / high |
| U05 | Incoming browser clipboard permission failures are swallowed. | `app/web/src/app.js:326` | Retain received content and offer an explicit Copy action when automatic writing fails. Show direction and permission state. | M / low / high |
| U06 | Browser key mapping omits numpad digits/Enter/operators and Insert; unmapped events silently fail forwarding. | `app/web/src/keyboard.js:3,54`; `app/web/src/app.js:1052` | Complete tested hardware-key coverage and separately validate text composition/IME. | M / medium / high for missing codes |
| U07 | Gliff setup is omitted from saved route state and its confirmation says Connect even in save-only mode. | `shared/ui/src/commonMain/kotlin/com/lumina/ui/components/home/AddComputerFlow.kt:54,111,196`; `GliffSetupSheet.kt:59` | Save the route and non-secret draft, and pass the intended Save/Connect outcome into the form. Follow existing VNC/RDP form behavior. | S–M / low / high |
| U08 | TURN credential is rendered as an ordinary text field. | `shared/ui/src/commonMain/kotlin/com/lumina/ui/components/settings/SettingsAdvancedPage.kt:88`; `ExpressiveSettingsComponents.kt:703` | Use the existing password-field behavior with deliberate reveal. | S / low / high |
| U09 | Sharing-start errors are constrained to exactly 20dp. Long errors and enlarged text cannot get useful vertical space. | `shared/ui/src/commonMain/kotlin/com/lumina/ui/platform/HostOnboardingSheet.kt:279` | Use a minimum height and expanding error block with a repair action. | S / low / high |
| U10 | Allowed computers can only add the last attempted/connected host. A different saved computer requires an attempted connection before it can be admitted. | `shared/ui/src/commonMain/kotlin/com/lumina/ui/components/settings/SettingsTrustedDevicesPage.kt:47,118` | Add a saved/pinned-computer picker. Explain outgoing allow-list separately from pairing and incoming viewer permissions. | M / medium / high |
| U11 | Chat starts at the oldest messages and has no follow-latest or unread-scroll policy. | `shared/ui/src/commonMain/kotlin/com/lumina/ui/components/session/SessionChatSheet.kt:83` | Follow the bottom only when already there; otherwise show New messages. Preserve history-reading position. | M / low / high |
| U12 | The desktop reduced-motion helper always returns false outside macOS. | `shared/ui/src/desktopMain/kotlin/com/lumina/ui/platform/ReducedMotion.desktop.kt:16` | Add Windows/Linux preference support and an app override. Route custom motion through the shared policy. | M / medium / high |

### P1/P2: evidence needed for speed and reliability claims

| ID | Finding | Evidence | Change | Effort / risk / confidence |
| --- | --- | --- | --- | --- |
| V01, P1 | Device/competitor quality evidence is accepted on `passed` plus a numeric score, without binding it to the tested binary/date/scenarios. Old evidence can certify a new build. | `scripts/quality-scorecard.mjs:101` | Require artifact hashes, build identity, scenario coverage and raw-result references. Define an explicit validity policy. Add Chrome Remote Desktop to the existing competitor targets. | M / low / high; reproduced |
| V02, P1 | The project has not closed its own responsiveness and eight-hour acceptance requirements. Recorded input tails are 157/129ms against a 125ms budget. A failed long run was followed by observer fixes and short smokes, not full-duration proof. | `docs/QUALITY_SCORECARD.md:87`; `docs/native-cpu-engine.md:782` | Rerun exact-artifact acceptance with independent observation and physical presentation measurements. The docs are candid; this is an unfinished gate, not a new measurement or proof of the root cause. | L / measurement low, fixes variable / high |
| V03, P2 | The WAN soak hold polls relay HTTP health; streaming, reconnect and TURN renewal remain manual reminders. | `scripts/wan-soak.sh:68,92` | Keep a health-smoke name and add sustained authenticated off-site media/input acceptance. An HTTP success does not prove a usable session. | L / low / high |

## Screen-by-screen changes

These are product recommendations unless tied to a finding above. They describe the target behavior, not a claim that each recommendation fixes a demonstrated bug.

| Screen or interaction | What I would change |
| --- | --- |
| Home | Keep the simple Computers list and Add computer action. Replace ambiguous presence with useful states such as Available nearby, Last reached yesterday, or Needs setup. Do not mark a computer online just because it was clicked. A successful recent computer should remain the quickest path. |
| Home on narrow widths | Put secondary actions in overflow before compressing the wordmark and computer list. Verify 320dp, split-screen and large fonts. |
| Empty state | One short host-setup path plus Scan invitation/Paste invitation. Avoid asking the user to choose a protocol before they have a computer to connect to. |
| Computer search | Search names, notes and addresses in one place; label nearby versus saved results without duplicate cards. Preserve the query when returning from a failed attempt. |
| Computer details / saved computers | Keep one authoritative computer identity with several routes. Make addresses and identity copyable. Show last successful connection separately from latest failure. Explain Forget computer separately from Revoke viewer. |
| Add computer | Lead with Scan, Paste invitation and Nearby. Keep VNC/RDP/Gliff under Other computers. Use the same accepted formats across native, web and extension. |
| Pairing review | Keep explicit identity verification. Make the comparison code easy to read and copy, with a clear match/mismatch path. Explain what adding grants and how to revoke it. |
| VNC / RDP / Gliff forms | Retain the shared validation/discard patterns already present in the protocol editors. Fix Gliff restoration and action wording. Preserve non-secret progress and explain why a password must be entered again. |
| Host setup | Show Install → Permissions → Ready, with repair actions and persistent errors. Distinguish local-network readiness from optional internet access. Recheck permissions on return from system settings. |
| Sharing / invitations | Put active viewers, granted scope and Stop sharing near the invitation. Make Copy invitation the primary post-setup action. ID, routing password and identity code must not look interchangeable. |
| Connecting | Show the computer name and meaningful stage. Expose route details only on demand. Keep Cancel and actionable failure text. Do not repeatedly send users back through pairing when the issue is networking. |
| Reconnecting | Preserve the last picture as explicitly stale, retain controls that still work, and provide Retry now/Disconnect. Recover automatically when the route is restored. Fix R01/R02 before polishing retry copy. |
| Phone session | Keep Keyboard, Pointer and Windows within one tap. The stored portrait session has a small landscape desktop between large blank regions. Offer obvious Fit desktop / Readable zoom / Focus window choices and a one-tap reset. Do not silently resize the host desktop. |
| Tablet / desktop session | Let video occupy the largest useful area. Make the sidebar collapsible and resizable. The stored tablet view repeats windows as both large maps and rows; collapse maps unless arranging. Keep pointer and keyboard ownership apparent. |
| Workspace strip | Show the selected monitor, local workspace slot and layout. Empty slots must remain usable. Make cross-monitor navigation explicit instead of mixing raw IDs from all screens. |
| Layout chooser | Tiling / Scrolling / Floating with current state, pending state and confirmed result. Offer it in the header and command search. Do not confuse this with touch-pointer mode. |
| Window picker | Default to a compact searchable list with app icon, title, workspace and minimized status. Make maps optional. Restore minimized windows instead of merely focusing their hidden workspace. |
| Arrange windows | Keep arranging separate from interacting with app content. Render layout-specific actions. Floating mode needs move/resize/snap and reliable stacking; scrolling mode needs off-screen navigation. |
| Pointer controls | Direct touch and Trackpad should be named, visible and remembered. Physical mouse should bypass touch gesture interpretation. Make right-click, middle-click, drag-lock and wheel behavior discoverable. |
| Keyboard | Separate Live typing from Compose text. Make held modifiers unmistakable and easy to release. Keep Esc/Tab/arrows nearby, but avoid several unlabeled icons that all resemble keyboards. Preserve draft and destination through recovery. |
| Omarchy menu | The mirrored menu is valuable. Lead with app launch/search and pinned actions, and retain the full hierarchy beneath. Adapt renamed host routes rather than maintaining independent assumptions. |
| Pinned actions / command palette | Use one action catalog, shared labels and capability rules. Keep unavailable actions explanatory. Preserve favorites across host changes when their semantic identity survives. |
| Notifications | Maintain opt-in notification content. Show provider-unavailable separately from no notifications. Test the new 4.5 notification behavior; offer supported actions without promising arbitrary notification interaction. |
| Display picker | Show physical arrangement or named thumbnails, confirmed selection and pending switch. Handle negative origins, fractional scale, rotation and hotplug. Keep selection coherent with the workspace/monitor header. |
| Quality / picture / sound | Default to Auto. Present requested and effective quality separately. Give a short explanation when quality falls. Codec and transport internals belong in diagnostics, not the ordinary session toolbar. |
| Clipboard | Make direction and permission clear. If automatic sync fails, provide Copy received content rather than silence. Do not report delivery just because data entered a local queue. |
| Remote files | Add selection/batch operations where useful, clear local destination and persistent completion history. Keep remote transfer completion distinct from export to user-visible storage. |
| Transfer tray | Show per-file progress, cancel, retry and destination. Preserve completed files beyond a transient toast. Bound resource use so a transfer cannot destroy a working desktop session. |
| Chat | Implement bottom-follow/unread policy and keep unsent drafts. Add sender/time context as collaboration expands. |
| Session handoff | Prefer a recipient picker, validate the advertised ID format and show recipient acknowledgement. `SessionTransferDialog.kt:30` currently accepts any nonblank string. |
| Recording / player | Keep recording advanced. Make storage use, duration, export and deletion understandable. Validate long recordings and low storage on real devices before promoting it. |
| Tunnels | Keep them under advanced tools. Describe the connected destination, state and Stop action rather than exposing opaque tunnel IDs as the main information. |
| Session menu / disconnect | Group by tasks, not transport subsystems. Avoid invisible destructive gestures. `HotCornerOverlay.kt:26` maps a corner to Disconnect, wired directly in `SessionScreen.kt:457`; I would make corners reveal controls instead. |
| Settings overview | Organize around This device, Remote control, Sharing, Privacy and Advanced. Clearly separate viewer preferences from host policy. Keep useful diagnostics accessible without requiring a developer identity. |
| Connections settings | Auto by default; show detected Tailscale/server readiness and a repair action. Save protocol/route overrides per computer when appropriate. |
| Sharing & privacy | Fix PIN consistency. Distinguish app lock, paired-host identity, allowed outgoing computers and incoming viewer grants in plain language. Hide unsupported host actions or explain why unavailable. |
| Allowed computers | Add a picker of saved/pinned computers. Make empty-list semantics explicit; removing the last restriction must not feel like “deny everyone.” |
| Appearance | Preserve the strong Omarchy identity and previews. Explain Local theme versus Follow computer. Prefer a less space-consuming UI font for long help/settings prose while retaining the themed monospace style as an option. This is visual judgment, not a correctness defect. |
| Advanced / updates | Mask credentials. Keep diagnostics export straightforward. Show actual installed version and update result; signed update/rollback behavior needs platform acceptance. |
| App lock | Fix the accepted-character mismatch, then test paste, localized input, biometrics, backgrounding and restoration together. |
| Android / iOS / desktop shells | Validate focus, keyboard, back navigation, permission return, rotation, PiP, multiwindow and sleep/wake independently. Shared Compose code is not evidence of equivalent platform behavior. Fix Windows/Linux reduced-motion handling. |
| Browser home / extension / install | One consistent invitation entry path. Separate native host setup, browser gateway requirements and view-only browser sharing. Avoid promising a bare code workflow rejected by the form. |
| Browser session | Fix remote shortcut ownership and touch input first. Then add the workspace/window/layout controls that make Lumina distinctive. The current browser control dispatch and toolbar are generic streaming controls. |
| Browser text / clipboard / sharing | Preserve failed drafts, expose permission failures and keep share errors visible. Rename batch text entry so it is not mistaken for live keyboard input. |
| Website / platform docs | Publish one maintained capability matrix that distinguishes implemented, downloadable and physically validated. Recapture product images for current Omarchy behavior. Do not describe generic browser streaming as equivalent to the full native companion experience. |

## Architecture and performance direction

There is no reason to rewrite the application wholesale. The existing separate control/video channels, request correlation, native resource ownership and shared screen implementation are valuable. Concentrate changes around the contracts that currently create user-visible ambiguity:

1. **One desktop state model.** Monitor, workspace, layout, window visibility and stacking should travel together. UI should render confirmed host state and pending commands explicitly. Extend it with backward-compatible optional fields and individually advertised actions.
2. **One input-ownership policy.** Physical mouse, direct touch, trackpad gestures, window arranging, remote keyboard and local dialogs must not independently claim the same event. Keep state machines testable with recorded event sequences. Release held input on cancellation, blur, disconnect and mode change.
3. **Typed connection outcomes.** Route selection should finish at authenticated session establishment. Errors must retain retryability and trust meaning without reparsing user-facing strings. Preserve eligible fallbacks while keeping identity mismatch terminal.
4. **An Omarchy compatibility adapter.** Stop coupling core behavior to QML source text and fixed menu routes. Maintain released-version fixtures for 4.0/4.5 and capability fallback for custom installations. New upstream changes should fail visibly and narrowly, not remove workspaces silently.

For speed, measure stage costs before changing transport or encoding. The reviewed Linux path captures CPU RGBA, converts RGBA to NV12 for VAAPI and uploads to hardware. Relevant code is `rust/lumina-capture/src/backend/wlr.rs`, `rust/lumina-encode/src/vaapi.rs` and `rust/lumina-encode/native/vaapi_bridge.c`. That is a plausible optimization opportunity, not evidence that conversion is the present bottleneck. Profile capture, rotation, conversion, upload, encode, queueing, decode and presentation independently before pursuing GPU-buffer capture. Keep a reliable CPU fallback.

## What beating Chrome Remote Desktop and RustDesk should mean

Win one complete workflow first: a person sets up an Omarchy computer, connects from a phone or laptop, uses its desktop without fighting input, and reconnects tomorrow from another network.

Chrome Remote Desktop's [official help](https://support.google.com/chrome/answer/1649523?hl=en) sets an ordinary-user expectation for access from computers and mobile devices. RustDesk is also advancing: its [Wayland preview announcement](https://www.rustdesk.com/blog/unattended-remote-access-wayland/) describes unattended and login-screen support on specific Debian/Ubuntu builds, with broader distribution support still planned. Do not treat competitor Wayland support as a static weakness or extrapolate that preview to Omarchy support.

Lumina's strongest advantage is structured control of an Omarchy desktop. Make that advantage usable in floating mode and in the browser, then prove that the ordinary remote desktop beneath it is dependable.

Use a matched scorecard instead of a subjective “9/10”:

| User outcome | Required evidence |
| --- | --- |
| Easy setup | Fresh users, time to first useful session, wrong turns and failed attempts, same-network and off-site |
| Correct input | Click/double/right/middle click, held drag, selection, high-resolution wheel, punctuation/numpad, modifiers, IME and focus-loss release |
| Fast response | Physical input-to-photon p50/p95/p99, frame pacing and readability; separately record native queue/decode counters |
| Recovery | Wi-Fi/mobile transitions, relay outages, lock/unlock, sleep/wake, monitor changes; time until useful input and fresh frames return |
| Stability | Eight-hour loaded sessions, CPU/GPU/RSS/thread growth, temperatures/battery, no stuck keys or frozen-but-connected picture |
| Useful tools | Audio, clipboard, files and multi-monitor workflows while input remains responsive |
| Trustworthy distribution | Exact running binary hashes, signed installs/updates, rollback, clear unattended/login-screen capability boundaries |

Test defaults for ease of use, then equivalent delivered visual quality for performance. Record product versions and routes. In-app latency numbers from different products are not interchangeable.

## Recommended execution order

1. Fix R01–R06 and the low-risk U02/U03/U07–U09 defects. Establish behavioral regressions for failure and input ownership.
2. Add Omarchy 4.5 compatibility fixtures and the monitor/workspace/layout model. Fix empty slots and navigation before adding the layout selector.
3. Build floating/minimized-window support, then resolve gesture ownership and simplify the session UI around it. Keep legacy-host behavior explicit.
4. Complete browser input and feedback; add companion controls after the shared protocol is stable.
5. Bind evidence to exact artifacts and complete physical-device, WAN and eight-hour acceptance. Only then publish competitive speed or reliability claims.

This is a prioritized review and design direction. Detailed executor plans can be scoped from these groups without rewriting the app or expanding the protocol catalog first.

## Considered and rejected

- An error-state spinner was suspected, but `SessionScreen` excludes ERROR from the connecting stage and mounts separate error UI.
- A permanently dead capture worker was suspected, but capture supervision recreates failed backends and handles panic exits.
- TCP probe behavior is not evidence of an authentication bypass; later TLS pin verification remains separate.
- Generic Wayland, login-screen and headless hosting limitations are already documented. They are product/validation scope, not newly discovered defects.
- Experimental virtual-display/app mode should not be exposed just to fill portrait space. Its current gate reflects unfinished validation; use viewer zoom/cropping improvements first.
- Passing browser unit tests or attractive stored screenshots does not establish end-to-end UI acceptance.
