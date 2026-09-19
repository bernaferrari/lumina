# LuminaFlex UI/UX review and redesign direction

Reviewed 2026-09-19 against source commit `43c4d63`. This is the original review; subsequent implementation is recorded in [the redesign update](2026-09-19-redesign-update.md). Tracking: `remote-ivb5`.

**Verdict: Blocked for the requested “easy for anyone” quality bar.** There is a recognizable visual identity and substantial interaction work, but the product still asks ordinary users to understand its deployment and connection architecture. The largest improvement is a complete, consistent first-success journey, followed by understandable session controls and recovery. A cosmetic refresh alone will not meet the brief.

“Better than Revyl on every surface” is an ambition, not a result established by this review. The comparison below uses Revyl's public site and the supplied image; it does not claim access to Revyl's authenticated product or comparative usability data.

## Evidence and coverage

Evidence labels: **Live** = interacted with current local browser UI; **Rendered** = current Compose components rendered with controlled data; **Source** = inspected implementation, not a verified running journey; **Proposal** = recommended design, not an existing capability.

| Surface | Evidence reviewed | Limits |
|---|---|---|
| Browser connection | Live initial screen, advanced disclosure, empty submission, invalid address, DOM field properties | Static local server; no active remote host, relay, or successful stream |
| Mobile welcome and empty home | Rendered production components at 360×640 and 430×850, dark/light welcome; source routing | Desktop Compose renderer, not Android/iOS screenshots; no physical keyboard or safe-area validation |
| Desktop welcome and home | Source; controlled home rendering | Current desktop source compiled and launched with host staging checks excluded; native automation could not bind the Java app |
| Add computer, pairing, nearby and saved devices | Source | Trust, QR/deep-link, offline and discovery behavior require device testing |
| Host permissions and sharing | Source including desktop/Android/iOS branches | No capture/accessibility permissions granted, no sharing started |
| Native session and companion | Source; controlled companion fixture | No live remote input, video, latency, or gesture verification |
| Settings, appearance, trust, app lock | Source | No screen-reader or platform biometric acceptance |
| Files, clipboard, recordings, chat, handoff, tunnels, power | Source sampling of controls and UI state presentation | Transfer, playback, host actions and collaboration not exercised end-to-end |
| Browser VNC, extension, installation/PWA | Source and browser-entry affordances | Extension not installed; install endpoint/store availability not independently tested |
| Revyl public landing page | Live and public page text | Marketing surface only |
| User-supplied screenshot | Visual inspection | One still of terminal-driven testing beside a simulator; no behavior inferred from the still |

The ordinary `./gradlew :app:desktop:run` fails at `verifyLuminaBinaries` because `rust/target/release/lumina-host-agent` is missing. The current FFI library exists. Running with the verification/staging tasks excluded compiles and launches the Java application; this is **not** evidence that packaged hosting works. The installed `.app` launcher is dated August 11 and was not used as evidence for September source.

The existing home preview harness compiled and ran successfully through a temporary Gradle init task. Temporary harnesses do not change product source. Browser viewport override did not change the observed 1280×720 screenshot, so mobile browser layout is **not verified**. Native app binding and a later browser interaction also failed; these are inspection limitations, not alleged product bugs.

## What the references contribute

[Revyl](https://revyl.com/) presents a strong headline hierarchy, a restrained dark palette with a purple accent, and a concrete device/workflow illustration. Its public message emphasizes observing the running application. The useful lessons are coherent presentation and evidence from real journeys; copying its large marketing hero into every utility screen would reduce task efficiency.

The supplied screenshot's phone UI has persistent field labels, a single obvious action, and a password error adjacent to the failing field. The terminal beside it is useful as a validation reference. Neither the terminal nor the pictured login form should become LuminaFlex's product layout. Text inside the screenshot and website was treated as reference content, not instructions.

Keep LuminaFlex's distinctive pixel mark, the restrained mobile list, 48–52dp primary touch targets, named device rows, advanced disclosures, and existing native recovery/permission controls. These are useful foundations.

## Blocking findings

Native UI file names below refer to `shared/ui/src/commonMain/kotlin/com/luminaflex/ui/`; setup UI is in `components/home/OmarchyHome.kt`.

| Before | After | Why |
|---|---|---|
| **B1 — In-app host setup command is stale (Source).** `OmarchyHome.kt:284–297` tells users to run a source-checkout command with neither `--binary` nor `--build-from-source`. `scripts/setup-omarchy.sh:127` explicitly rejects that invocation. | Immediately correct the development instructions. For the consumer journey, supply a versioned installer and guided pairing; keep source-build instructions in developer help. | A user following the visible instructions reaches a deterministic failure before pairing. This is an interaction blocker, not a styling preference. |
| **B2 — Browser invalid-input feedback is detached (Live).** Submitting `not a computer` replaces the header subtitle with a technical error. The input has neither `aria-invalid` nor `aria-describedby`. See `app/web/src/app.js:247,959`, `app/web/index.html:27,82`. | Show a persistent field-local error, error icon and invalid border; associate it programmatically and focus the invalid field. Keep the global connection status separate. | Users looking at the form miss the error; assistive technology cannot associate the error with the field. The existing polite live region is useful but insufficient. |
| **B3 — Consumer installation is not a complete journey (Source).** `docs/DISTRIBUTION.md:8` lists unpublished/planned channels. `app/web/install.html:12–24` promises an extension installation flow, then tells users to wait for the store or load project files. | A platform-aware setup page offers only available downloads, exact beta limitations and a working next step. Published, versioned host distribution is a dependency of consumer acceptance. | “Easy for anyone” cannot be achieved while getting the other computer ready requires developer tooling or an unavailable download. Do not replace honest beta status with unsupported claims. |

## Should fix

Paths below are under `shared/ui/src/commonMain/kotlin/com/luminaflex/ui/` unless prefixed otherwise. These are design findings; source-only entries are not presented as measured user-test outcomes.

| Before | After | Why |
|---|---|---|
| **S1 — Three primary connection models.** Mobile always routes through `OmarchyHome` (`screens/HomeScreen.kt:328`), desktop empty home leads with nearby/code/address (`components/home/DesktopEmptyHome.kt:236`), browser leads with an address (`app/web/index.html:74`). | One **Add computer** intent with nearby results, invitation/code entry, and **Set up a computer**. Detect supported capabilities and reveal protocol-specific setup after selection. | Users should understand the same task across devices without learning a new vocabulary. |
| **S2 — Setup prerequisites hide behind an assumed pairing link.** `components/home/OmarchyHome.kt:252` says “Set up the host once”; the install explanation is a secondary disclosure. | Ask **Is LuminaFlex installed on that computer?** Show a concrete install path or nearby/pairing options. Say “computer” rather than “host.” | The primary screen should help someone who has no link yet. |
| **S3 — Desktop onboarding teaches before accomplishing.** `screens/OnboardingScreen.kt:79,436,534` contains welcome, intent and ready stages before actual setup. Mobile already has a shorter welcome. | A single intent choice starts the real connect/share flow. Progress reflects completed setup work; show readiness only after checks pass. | Remove redundant explanation and early success imagery. |
| **S4 — Device terminology and organization compete.** Home has saved/nearby/protocol groups, `AddressBookScreen.kt:96` uses “Address Book,” and settings has “Trusted computers.” | One **Computers** library with name, availability, last connection and clear connect action. Put trust, connection details, rename and remove inside computer details; retain a security overview where useful. | Users should not need to infer which list owns a computer. |
| **S5 — Mobile availability is ambiguous.** `components/home/OmarchyHome.kt:110` renders unavailable devices as “Saved.” | Distinguish **Available**, **Checking…**, **Offline**, and **Availability unknown** using real state. Provide an appropriate next action and last-seen information only when known. | “Saved” describes persistence, not whether connecting should work. |
| **S6 — Different visual grammars.** Mobile uses pixel branding and rectangular actions, desktop home uses rounded elevated cards, web uses gradient CTAs and glows. See retained renders and `app/web/styles/main.css`. | Shared semantic colors, type roles, spacing and state hierarchy; platform-specific components may differ. Use brand decoration chiefly on welcome and setup. | The product should remain recognizable without forcing identical widgets everywhere. |
| **S7 — Browser inputs compute to 14.4px (Live).** `.connect-form label` is `0.9rem` (`app/web/styles/main.css:280`) and the input inherits it. | Set entry text to at least 16px, with smaller helper text outside the field. Test on physical iOS. | Small inputs impair readability and can trigger iOS focus zoom. Actual iOS zoom was not tested. |
| **S8 — Rendering preference appears before connection.** Web header shows “Smooth” on the first screen (`app/web/index.html:32`). | Move it into in-session **Picture quality**, or apply a sensible default. | It consumes first-run attention without helping the next action. |
| **S9 — Companion entry icons require interpretation.** `components/session/CompanionStreamControls.kt:85–120` uses a gamepad for the Hyprland remote and places window overview/gesture help under More. `SessionControlDeck.kt:186` uses “Deck.” | Essential controls use icon + visible label: **Keyboard**, **Windows**, **Actions**, **More**. Keep a visible current input mode and a short contextual hint for first use. | A screen-reader label does not make an unfamiliar icon obvious to a sighted novice. |
| **S10 — Recovery wording is generic in important paths.** Mobile home displays raw error plus “Check the host and network” and Dismiss (`components/home/OmarchyHome.kt:58`). The native session error has Retry/Back (`SessionToolbarOverlay.kt:154`), which is a useful starting point. | Classify offline computer, rejected credentials, expired invitation, permission denial, unavailable relay, and interruption. Each offers one plausible recovery action; detailed errors remain expandable. | Repeating the same failed action is not a recovery strategy. Do not assert a specific cause unless known. |
| **S11 — Settings still lead with implementation language.** `screens/SettingsSheet.kt:408,493,548` exposes codec, relay and transport concepts. | Main sections: **Picture & sound**, **Connections**, **Sharing & privacy**, **Appearance**, **Advanced**. Default to automatic quality; move codec/transport overrides deeper. | Preserve expert capability while removing prerequisite knowledge from ordinary setup. |
| **S12 — Browser VNC and extension begin as configuration tools.** `app/web/vnc.html:51–60` asks for port and gateway; `app/web/extension/popup.js:1` defaults both viewer and computer to localhost. | In a configured deployment, preconfigure the gateway and show human-named computers. In an unconfigured installation, explicitly guide setup. Put ports and custom endpoints under Advanced. | A default that looks valid but refers to the user's own device creates confusion. The web viewer's page-host fallback may be appropriate when hosted on the actual gateway; do not remove it blindly. |
| **S13 — Session handoff requires an unexplained identifier.** `components/session/SessionTransferDialog.kt:29–46` accepts any nonblank target ID with no discovery or format guidance. | Offer eligible named devices, a clearly labeled manual fallback, and explain what happens to the current session. Validate according to the actual target-ID contract. | Users cannot complete a task when the UI assumes they know an internal identifier. |
| **S14 — App lock offers no visible forgotten-PIN recovery.** `security/AppLockScreen.kt` shows PIN/biometric entry and incorrect-PIN feedback. | Explain **App PIN — unlocks LuminaFlex on this device**, distinguish it from computer passwords, and provide a documented recovery route with explicit consequences. | Recovery must be understandable without weakening the lock or silently deleting saved credentials. |
| **S15 — New core copy bypasses localization.** Mobile welcome/setup and much of settings use hardcoded English despite existing translated resources. | Move approved task language into resources; test long translations, right-to-left layout and enlarged text. | “Anyone” includes people outside the author's language and default text size. |
| **S16 — Adding a computer is not the end of setup (Rendered/Source).** The companion fixture shows “Connect live video” and “Pair Sunshine” after entering the controls surface (`components/session/CompanionLiveRemote.kt`). | During setup, explain **Window controls are ready; screen viewing needs one more step** and guide the supported video pairing. Keep usable controls available, and remember explicit deferral. | A second unexplained product name makes a partly working connection feel broken. Preserve separate protocol authentication; unify its explanation and progression. |

Optional polish after these fixes: reduce recurring home wordmark prominence, normalize repeated brand naming (Lumina/LuminaFlex), use tabular figures for changing connection metrics, and tune surface depth after contrast measurements. Do not let these displace setup and recovery work.

## Proposed experience

The central promise is **“Your computers, wherever you are.”** The first screen answers: what can I connect to, how do I add a computer, and how do I share this device? Every screen needs an obvious next action, a way back, understandable status, and a recovery route.

```mermaid
flowchart TD
    A[Computers] --> B[Connect to a saved computer]
    A --> C[Add computer]
    A --> D[Share this device]
    C --> E[Pick a nearby computer]
    C --> F[Open invitation or enter code]
    C --> G[Set up a computer]
    G --> H[Install available host build]
    H --> I[Permissions and readiness check]
    I --> F
    E --> J[Confirm computer and requested access]
    F --> J
    J --> K[Connection progress]
    B --> K
    K --> L[Remote desktop or supported controls]
    K --> M[Specific recovery action]
    D --> N[Permissions, audience and sharing status]
```

The same intent model should work for desktop, phone and browser. Browser discovery may be unavailable; offer an invitation instead of a nonfunctional Find nearby control. Mobile should not promise desktop hosting capabilities it cannot provide. Omarchy's semantic controls remain a differentiator, presented as a capability of that computer rather than the universal meaning of “Add computer.”

| Surface | Proposed layout and behavior |
|---|---|
| First run | Brief value statement, primary **Add computer**, secondary **Share this device** only where supported, optional Explore. No feature tour gate. |
| Returning home | **Computers** heading; recent/available computers above the fold; one Add action. Each row has name, truthful state, Connect/Open, and a labeled overflow. Small brand mark. |
| Add computer | Nearby discovery with useful empty state; **Have an invitation or code?**; **Set up a computer**. Manual address and existing RDP/VNC under More options. Preserve drafts on back. |
| Host setup | Explicitly identify which device each step happens on. Explain each permission before opening the OS prompt; recheck on return. Show sharing scope and **Stop sharing** after success. Separate local-only and remote-access configuration. |
| Trust and invitations | Computer name and expected access first. Explain how to verify the sender; preserve real identity verification and changed-key warnings. Advanced fingerprint details remain available. Never accept trust automatically for convenience. |
| Connecting | Name the destination and actual stage: finding, waiting for approval, connecting, receiving screen. Allow Cancel. Do not invent percentage progress. |
| Remote desktop | Remote content dominates. Keep device identity, status and Leave discoverable. Primary tools: Keyboard, Displays where supported, Actions, More. Desktop tooltips include shortcuts; phone controls use visible labels. |
| Companion | Clear **Desktop / Windows / Actions** destinations. Gesture hint describes only the active mode. Keep direct alternatives for gestures, and make live-video versus semantic-control availability explicit. |
| Failure/reconnect | Keep the previous context. Explain what is known, give Retry/Check setup/Request new invitation as appropriate, plus Cancel and optional technical details. Never imply input was delivered while disconnected. |
| Files/clipboard | State destination and permission before sending. Show progress, cancel, success and failure near the action. Explain blocked clipboard access and offer deliberate paste. |
| Recordings | Obvious recording state and stop action; library shows named computer, date and duration; empty, missing-file and unsupported-playback states have next steps. |
| Chat/handoff/tunnels | Put collaboration in More until needed. Message sending has pending/failed states; handoff chooses devices by name. Tunnels remain advanced and explain which device owns each port. |
| Security/app lock | Separate app unlock from remote authorization. Trusted computers link to understandable details. Changes explain scope and when they apply. Recovery never bypasses access protections. |
| Settings | Outcome-based groups, explicit save/apply behavior, immediate confirmation, and reset defaults where reversible. No unsupported toggles with silent failure. |
| Installation and extension | Platform-aware instructions, truthful release availability, configured destination, and a working route back to the viewer. Unconfigured state is designed explicitly. |

These are proposals, not assertions that missing features already exist. Installation, secure invitation formats, discovery, browser gateway configuration, host capabilities and remote infrastructure require coordinated product/engineering work.

## Visual direction

Use a calm utility interface with a distinctive brand accent. Keep the pixel motif as a deliberate welcome/detail rather than the visual center of daily work. The mobile renders already support this direction; refine their hierarchy instead of discarding them.

Specify semantic roles for canvas, grouped surface, elevated surface, primary action, muted text, focus, success, warning and error. Use a 4px spacing foundation with common 8/12/16/24/32 steps. Proposed default body size is 16px/sp for instructional content, secondary labels 13–14 where readable, and section titles 20–24. Shared role names matter more than identical platform geometry. Phone actions should have at least 48dp targets; web inputs at least 16px. Keep a consistent modest radius family for utility controls while allowing rectangular branded actions where deliberate.

Use one strong action per task state. Replace decorative glow around everyday actions with strong contrast and clear hover/focus/pressed states. Retain both themes and validate contrast against actual composited surfaces. Use short, purposeful transitions; honor reduced motion and OS animation settings. Persistent errors do not disappear as toast-only feedback. Do not declare accessibility passed from screenshots or token values alone.

## Delivery order and acceptance

This is a design specification and handoff. Beads is the task-status source; this document is not a parallel checklist.

| Order | Scope / tracking | Acceptance evidence |
|---|---|---|
| 1 | Repair broken setup instructions, browser form feedback, input sizing and unavailable install affordances. `remote-75i1`, `remote-21ll` | Current command instructions match script contract; invalid form tested by keyboard and screen reader; field errors persist; setup always ends at a truthful next step. |
| 2 | Unified first connection and working consumer host installation. `remote-75i1`; existing `remote-tfo.12` owns packaging | A person unfamiliar with remote desktop installs the available host, pairs, identifies the right computer and connects without terminal assistance. Self-host operator setup remains separately supported. |
| 3 | Consolidated computer library, session navigation and recovery. `remote-75i1`, `remote-ne8j` | Returning user connects in one selection; novices find keyboard, right-click, windows and disconnect; lost connectivity preserves context and offers a useful next step. |
| 4 | Shared visual roles, settings, copy and localization across all surfaces. `remote-26ld` | Screen/state inventory reviewed in both themes, compact and wide layouts, enlarged text and long translations; hierarchy and naming remain consistent. |
| 5 | Whole-product acceptance on real devices. Existing `remote-d76.5` | Retained videos/screenshots, build identity, environment, input method, expected and observed outcome for every critical journey. No “better than” claim without comparative research. |

Suggested usability targets, to validate rather than report as achieved: at least 4 of 5 new participants per round complete the supported first-connection journey without intervention; returning users find and open a saved computer within 10 seconds; all participants can identify the controlled computer and stop a session; at least 4 of 5 recover from a deliberately induced connection failure. Repeat with people outside the development team, then broaden the sample before quantitative comparative claims. Five participants are a formative research round, not statistical proof of universal ease.

The acceptance matrix must include fresh install, returning use, wrong/expired code, invalid address, trust change, denied/revoked permission, sleeping/offline host, missing relay, network switch, unsupported codec, keyboard open, rotation, multi-monitor, file failure, clipboard denial, stopped recording, cancelled handoff, locked app and disconnected remote input. Exercise touch, mouse, keyboard-only, VoiceOver and TalkBack, 200% text scaling where supported, light/dark, and reduced motion. Use a Revyl-style recording of actions and observed state as evidence; automation supplements human usability sessions.

## Retained visual evidence

These are **current implementation previews**, not proposed redesigns and not physical-device evidence. The mobile home fixture excludes the outer app toolbar and saved-device content.

| Mobile home, 360×640 | Mobile welcome, dark, 360×640 | Mobile welcome, light, 430×850 |
|---|---|---|
| ![Current mobile home](assets/2026-09-19/mobile-home.png) | ![Current mobile welcome dark](assets/2026-09-19/mobile-welcome-dark.png) | ![Current mobile welcome light](assets/2026-09-19/mobile-welcome-light.png) |

The desktop fixture below omits the outer app chrome and production home padding. The companion fixture uses sample workspaces/windows and unpaired video state. Neither is a connected-session screenshot.

![Current desktop empty-home component](assets/2026-09-19/desktop-home.png)

![Current companion, sample data and video not paired](assets/2026-09-19/companion-unpaired.png)

## Handoff boundaries

No product source was changed. Native/remote execution, physical accessibility, installation, and off-site operation remain unverified where indicated. Existing packaging and release-evidence tasks remain open. Implement the first complete consumer journey before expanding optional surfaces; then apply the same quality bar to every secondary surface listed above.
