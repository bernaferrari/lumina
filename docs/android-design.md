# Android design direction

Lumina uses a quiet, warm light surface and a Tokyo Night-inspired dark palette.
The Omarchy accent is the default for new configurations; wallpaper colors and
other accents remain selectable. Live companion surfaces take their colors from
the host, with text contrast corrected when necessary.

The shared type scale distinguishes 32sp page headlines, 22sp section titles,
16sp primary reading text, and 14sp supporting text. Surface corners follow
4/10/16/24/32dp roles. Primary touch controls retain at least 48dp hit targets.
Backgrounds are solid rather than stacked ambient gradients.

## Screen structure

- Welcome leads directly to adding a computer, with phone sharing secondary.
- Home puts saved computers before discovery and alternative connection methods.
- Pairing previews the host and certificate fingerprint before saving credentials.
- Desktop controls occupy a dedicated screen without streaming overlays.
- Workspace swiping uses a dedicated stage; the workspace rail scrolls and taps.
- Desktop and Menu navigation stays in a persistent bottom dock; each page
  retains its navigation state.
- Windows follow the active workspace, with focused windows first. All windows
  remains one tap away, and search spans the desktop. Shortcut cards include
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

Sunshine streaming remains a separate implementation milestone. The companion
never presents a loading screen as evidence of a working remote session.
