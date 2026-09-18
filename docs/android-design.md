# Android design direction

The visual reference is Omarchy's desktop shell and launcher, including the
user-supplied Omarchy 4 / Quickshell menu screenshot: a thin rectangular frame,
contiguous command rows, small icons, restrained selection fills, and monospaced
labels. This replaces the previous rounded Material dashboard direction.

Reading text uses proportional system type; JetBrains Mono remains for technical
labels and is bundled under its upstream SIL Open Font License. The default
dark colors follow Tokyo Night; live companion surfaces use the host's theme,
with text contrast corrected when needed. Alternative accents and light mode
remain available. Panes have 0–4dp corners and touch targets remain at least 48dp.
Android adapts the shell's visual language rather than running Quickshell itself.
Reference: https://quickshell.org/ and https://omarchy.org/manual/themes/.

## Remote interaction

The primary Remote page follows a touch-remote interaction model: four-way swipes,
a center action, and reachable key controls. Windows mode uses Hyprland focus;
In app uses allowlisted arrow/Enter/Escape/Tab/Backspace input when advertised by
the host. Capability loss pauses In-app mode; it never silently switches modes.
One completed swipe sends one action, cancellation sends none, and arrows provide
the same actions without gestures. Text entry and continuous pointer control are
not part of this keyboard-navigation adapter. Desktop and Menu remain available.

Reference: https://support.apple.com/en-ca/guide/tv/atvb701cadc1/tvos.

## Screen structure

- Welcome leads directly to adding a computer, with phone sharing secondary.
- Home puts saved computers before discovery and alternative connection methods.
- Pairing previews the host and certificate fingerprint before saving credentials.
- Desktop controls center on one workspace and its focused app. Arrange mode
  reveals movement controls; the full window/shortcut catalog opens from Find.
  Secondary connection actions live in an overflow menu. Pinned actions stay
  available without repeating the entire command catalog on the primary view.
- This is an interpretation of content-first hierarchy and progressive disclosure,
  informed by https://developer.apple.com/design/human-interface-guidelines/disclosure-controls;
  it is not a claim about how Apple or OpenAI would design this particular app.
- Workspace swiping uses a dedicated stage; the workspace rail scrolls and taps.
- Window overview renders real compositor bounds as a labelled layout map, not
  captured pixels. Tap a window in the map to focus it; hold to pick it up and
  drag it onto an existing workspace destination. Drop outside cancels. Swipe the
  current-window card to focus another window; arrows
  provide the same operation. Order is stable by window address within a workspace.
- Hosts advertising `move_window_to_workspace` enable a long-press drag handle and
  workspace drop targets, plus an accessible Move menu. A drop outside the target
  rail cancels. Moves preserve the current workspace and revalidate host state.
- Geometry/move support requires matching host and native Android libraries.
  Older hosts retain window focus controls without advertising unsupported moves.
- Running windows are distinct from the installed-app launcher catalog. Live app
  thumbnails and in-app interaction remain separate work; Sunshine streaming is a
  separate session path with partial emulator evidence.
- Desktop and Menu navigation stays in a persistent bottom dock; each page
  retains its navigation state.
- Windows follow the active workspace, with focused windows first. All windows
  remains one tap away, and search spans the desktop. Shortcut rows include
  verified keyboard hints.
- Polling skips overlapping refreshes; user actions wait their turn, and old
  session responses cannot replace the current session’s state.
- Menu navigation stays local until a supported action is selected.
- Starred shortcuts and menu actions appear as per-computer favorites. Saved
  references resolve against current host metadata; unavailable actions stay
  visible with execution disabled and can still be removed.
- Video sessions show pointer, keyboard, paste, and More on the phone toolbar;
  additional tools are in a scrollable sheet.
- Settings opens with a directory of focused pages, rather than a long mixture
  of streaming, appearance, network, and security controls.
- The computer library offers search and a per-computer options menu.
- Connection editors progressively reveal additional network options.
- Dialogs and PIN entry can scroll when the viewport or keyboard reduces space.

## Verification

Build Android with `./gradlew :app:android:assembleDebug`. Both packaged JNI ABIs
must match the Kotlin bindings. Desktop Compose harnesses render the production
home and companion components for compact-layout inspection, but do not replace
an Android run.

Acceptance includes opening a pairing link into a running app, explicit approval,
real host state, workspace/window controls, reconnection, long labels, compact
landscape/keyboard layouts, and light/dark appearance. Track unfinished acceptance
and feature work in beads under `remote-tfo`, not in this document.

Sunshine streaming remains a separately gated implementation milestone. The
companion never presents a loading screen as evidence of a working remote session;
platform and runtime evidence lives in the capability/evidence manifest.
