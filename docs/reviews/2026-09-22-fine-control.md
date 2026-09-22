# Fine Control integration and visual correction

The September 22 HTML is the visual reference for this work. Its embedded desktop images and 114 claimed browser checks describe a local prototype, not a working native connection. No prototype script or instruction was adopted as authority over the user's request.

The first native review window was rightly rejected by the user: it retained the old blue palette, large bordered rows, loose spacing, mixed typography, and an empty canvas. This was a failed visual translation. The implementation was revised against the actual HTML at matching desktop dimensions before proceeding.

## Comparison and decisions

| Area | Best part of the reference | Native integration |
| --- | --- | --- |
| Visual hierarchy | Quiet Miasma surfaces, sans titles, monospace metadata | New session typography, readable host colors, Miasma fallback, compact header, thin screen frame and centered toolbar |
| Window discovery | Titles first, app subtitles, workspace groups, local search | One virtualized picker serves phone overlay and 260dp sidebar; stable order, separate overflow, retained search and scroll |
| Window navigation | Explicit previous/next within a workspace | Exact snapshot-scoped addresses replace directional compositor commands; no wrap, no commit before swipe release, generation changes cancel |
| Keyboard | Visible arrows and combinable modifiers | Balanced atomic input batches, one-shot modifiers by default, optional sticky selection; clears on target/tools/focus changes |
| Text entry | Explicit text submission distinct from Enter | Platform text field/IME and bounded per-window drafts; Enter sends only Enter; empty text does nothing |
| Session layout | Persistent screen, compact chrome, reachable full-screen escape | Stable renderer slot across sidebar/full-screen changes; local tools block input; video-off has an explicit explanation and recovery action |
| Existing native strengths | Prototype cannot demonstrate them | Preserve Sunshine transport/decoders, pairing, capability gates, semantic host actions, revisions, favorites and advanced arrange tools |

Host-advertised colors remain authoritative when readable. The supplied raster is used only for an explicitly labelled review frame through a test-source fixture. It is not committed or used as a production fallback for missing video. Production still uses the native streaming surface.

The implementation deliberately does not invent display/privacy metadata, route guarantees, or remote thumbnails the current backend does not supply. Automatic held-key repeat is not introduced in this pass. Keyboard layout/IME correctness still needs live host evidence.

## Native review

Run `./gradlew :shared:ui:fineControlReview` to open the resizable Compose Desktop fixture. It sends no network input and simulates host acknowledgements. An optional `LUMINA_REVIEW_FRAME=/absolute/path/image.png` supplies a labelled static reference frame; without it the fixture explicitly reports that no live host is present. This is a development entry point, not a product mode.

Native `ImageComposeScene` tests cover search without host input, separate overflow, acknowledged focus, exact neighbor selection, generation cancellation during swipes, modifier combinations and reset, Unicode draft/Enter separation, 48dp arrow targets at 1.5 font scale, retained search across desktop-to-phone layout, and full-screen changes without disposing the renderer. Existing action-deck, gesture, coordinator, and engine tests remain part of the suite.

Rendered comparisons are generated under `shared/ui/build/outputs/fine-control/`. The desktop comparison is 1280×720. Phone, landscape and large-text keyboard renders are included. macOS automation lists the Java review window but rejects attaching to its name or bundle ID; interactive automation through that bridge remains unavailable. Native rendering and semantic/pointer interactions are the repeatable evidence for this pass.

The local release Rust dylib initially failed macOS loading with a misaligned LINKEDIT string pool. Rebuilding with `CARGO_PROFILE_RELEASE_STRIP=none cargo build --release -p lumina-ffi` restored native playback capability tests; this is recorded separately from UI quality.

## Acceptance boundaries

This integration is not a claim that every product surface is finished, that users have approved the revised visuals, or that a live remote session has been validated. The user's visual rejection takes precedence over the initial implementation. Remaining real-host/IME acceptance and translation coverage are tracked in Beads rather than hidden behind prototype test counts.

Validation: 217 UI desktop tests and 134 engine desktop tests pass; Android shared UI compilation passes. UI formatting and `git diff --check` pass. The preview can be resized directly; this task does not claim Compose Hot Reload is configured.

Follow-up records: `remote-n9wx` (live host/IME acceptance), `remote-srp1` (remaining localization and held-key repeat acceptance), and `remote-gqxk` (macOS release stripping). Beads has no configured Dolt origin, so issue synchronization cannot be completed until that existing repository setup is supplied; Git origin is independent.
