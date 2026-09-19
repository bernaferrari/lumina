# UI/UX redesign implementation

2026-09-19. Follows the [UI/UX review](2026-09-19-ui-ux-review.md). This is an implementation milestone, not a claim that the product has met the complete release or comparative usability bar.

## What changed

The first-run tour is now one screen with a direct **Add computer** action. Phone and desktop use the same capability-aware setup choices: nearby discovery, pairing link, host setup, and additional connection methods. The desktop empty state has one primary action and reports discovery progress and errors. Setup explains the engineering-beta distribution constraint and supplies a corrected Omarchy command with an explicit host binary. Pairing retains the identity check before trust is granted.

Returning mobile home prioritizes computers over branding. Availability distinguishes known online, known offline, and unchecked state. Computer management has a recognizable name, and desktop has one Add action instead of multiple ambiguous plus icons.

Session entry controls now have visible labels. Sunshine setup explains why window controls can work before screen viewing is paired. App-lock help distinguishes the local app PIN from the computer password and explains recovery limitations. Session transfer explains the receiving ID and the transfer request. Picture and connection settings keep codec and transport overrides behind an advanced disclosure.

Browser connection errors appear at the relevant field, preserve input, move focus, and use accessible error associations. Codes accept spaces or hyphens. Inputs use 16px text; surfaces and primary actions have a more restrained treatment. Setup accurately describes gateway and installation prerequisites. The extension requires an explicitly configured viewer URL, validates it, preserves existing query parameters, and handles storage/opening failures in both entry points. VNC gateway options are secondary, errors are recoverable, and failure to load the remote viewer library no longer disables the entire form.

## Visual evidence

These are production Compose components rendered with controlled data, not physical-device captures. Full-app navigation, permissions and live streaming require separate acceptance.

| Welcome · dark | Welcome · light |
|---|---|
| ![Welcome in dark theme](assets/2026-09-19/after-welcome-dark.png) | ![Welcome in light theme](assets/2026-09-19/after-welcome-light.png) |

![Desktop empty state](assets/2026-09-19/after-desktop-empty.png)

![Companion controls and screen setup](assets/2026-09-19/after-companion.png)

## Validation

- All browser test files pass, including new address/code/gateway validation, error-association preservation, and extension URL tests.
- Live browser checks cover empty input, grouped connection code, missing password, and missing VNC gateway. Focus and inline recovery were observed. No real remote session was started.
- 208 desktop UI tests pass. A new layout test checks the welcome action at 360×640, 390×844 with 150% text, and 844×390 with 150% text, including bounds, touch area, and callback execution. Existing session tests exercise the renamed actions and pairing flow.
- Shared UI lint, Android compilation, desktop compilation, documentation checks and whitespace checks pass. Existing formatting inconsistencies were normalized for the lint gate.
- The Android generated-source dependency and an iOS out-of-scope error helper were fixed while running platform checks. iOS still fails native linking because the packaged native library lacks symbols required by the current Swift bindings; tracked in `remote-fika`. An iOS build is not certified.

## Remaining release criteria

The work remains tracked in Beads, with these acceptance limits explicitly open:

- `remote-75i1` / `remote-tfo.12`: published matching host installers and a terminal-free novice setup path; further saved/trusted-device consolidation.
- `remote-ne8j`: typed recovery across failure classes, eligible named devices for handoff, and live session acceptance.
- `remote-26ld`: full locale coverage and review of every remaining settings/session surface. New core copy uses resource keys but currently falls back to English in other locales.
- `remote-21ll` / `remote-d76.5`: physical touch, screen-reader, narrow-browser, permission, extension-runtime and real host/relay acceptance. Browser DOM accessibility checks are not a screen-reader certification.
- `remote-fika`: regenerate matching mobile native artifacts before shipping iOS/runtime parity claims.

The comparison with Revyl remains based on public reference material. Demonstrating equal or better usability requires first-time users completing representative tasks on supported deployments, not screenshots alone.
