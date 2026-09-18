# Omarchy touch map

## Current mobile shell (September 18)

The live remote now places host-declared numbered workspaces in its top bar. Omarchy's installed `shell/plugins/bar/widgets/Workspaces.qml` supplies its literal `var ids` slots; live workspaces are merged with those empty slots. Invalid or unavailable metadata falls back to live workspaces. Switching and moving windows validate current host data, including declared empty slots.

The carousel centers the focused window. A swipe settles on one app and sends one focus request; host focus updates never echo a command. Geometry changes do not recenter the strip. Linux desktop metadata supplies app icons, with initials only when no asset is available.

Deck opens as a compact bottom sheet over the mounted video. Menu favorites reuse host icon assets; menu font glyphs use the host foreground and application artwork retains its colors. Screenshot, input mode, fit-to-screen, window actions, video toggling, and disconnect are in the session overflow.

The keyboard is an inline composer. On supported native Wayland apps, submitting text writes the Wayland clipboard and sends Shift+Insert, preserving embedded newlines as text. Empty-buffer Return and Backspace send explicit keys. The host advertises `paste_text` only when its navigation backend and `wl-copy` are available; other hosts use Sunshine UTF-8 input. Input is bounded to 16 KiB. Applications retain control over how pasted text is handled.

At fit zoom, Trackpad uses relative mouse input. When zoomed, its first movement synchronizes a local pointer to the visible viewport center, then absolute input and inertia keep the view following that pointer near its edges. Sunshine does not expose host cursor feedback, so another local mouse can temporarily diverge until the phone moves again. Hiding the dock exposes a themed keyboard button at bottom-left and a restore control at bottom-right.

The remaining sections document the earlier companion/overview controls and their initial acceptance results; they are not the current mobile navigation layout.


This map describes the phone controls that LuminaFlex can safely offer for an Omarchy/Hyprland host. It uses semantic host actions and current snapshot data; it does not invent a keyboard shortcut or pretend that a video stream is present.

| Desktop behavior | Phone gesture or control | Current status | Semantic action / boundary |
| --- | --- | --- | --- |
| Move focus between tiled windows | In **Windows** mode, swipe the remote pad up/down/left/right; tap **Overview** to open the workspace layout | Implemented | `focus_up`, `focus_down`, `focus_left`, `focus_right`; tap opens the geometry overview |
| Browse running windows | Swipe to snap to an app, or tap its tile | Implemented | Settling a swipe or tapping sends `focus_window` using the live client address |
| Cycle focused windows | Swipe the focused-app card on Desktop or use its left/right arrows | Implemented | `focus_window` within the current workspace |
| Change workspace | Swipe the workspace heading, tap a numbered workspace, or use previous/next buttons | Implemented | `workspace` with the live workspace id; boundary swipes are no-ops |
| Move an existing window to another workspace | Long-press a window tile, drag to a destination workspace, release; the explicit **Move** menu is the fallback | Implemented | `move_window_to_workspace`, with stale client/workspace validation |
| Undo a window move | Tap **Undo** in the shell bar | Implemented when the host advertises `conditional_window_move` | The host rechecks the expected current workspace before moving back; the control disappears when the snapshot no longer matches |
| Inspect the focused app | The focused app appears at the top of Remote; tap it to expand, pinch to zoom, or use the visible zoom buttons | Implemented when `focused_preview` is advertised | Still image refreshed on focus changes or by tapping Refresh; monitor-clamped visible region, max 512 px, includes occlusion; no background capture or hidden-window rendering |
| Navigate inside a focused native app | Switch to **In app** mode, swipe the pad or press the visible arrow, Select (Enter), Esc, Tab, or Backspace buttons | Implemented when the snapshot advertises `remote_navigation` | `remote_key`; the host requires a focused native Wayland app and supported Hyprland remote-navigation support |
| Toggle fullscreen or floating | Use Fullscreen or Float/Tile in Windows remote mode, or choose the target-safe overview buttons | Implemented | `fullscreen` / `floating` remain focused-window shortcuts; `fullscreen_window` / `floating_window` carry a live window address and the host revalidates it before dispatch |
| Open Omarchy menus | Tap the corresponding host menu item; folders are navigated locally in the phone menu | Implemented for verified metadata and fixed allowlisted actions | `menu_action`, `menu`, `theme_menu`, or `system_menu`; unavailable entries are omitted or disabled |
| Fill the screen by dropping a window into a center target | In **Arrange windows**, choose **Fullscreen drop**, then hold a tile and release in the labeled center zone | Implemented when `window_state` is advertised | The measured center zone emits `fullscreen_window` for the live window address; release outside cancels and the host revalidates the active-workspace target before dispatch |
| Resize a tile or window | Hold the focused tile corner handle, or choose Wider/Narrower/Taller/Shorter | Implemented when `resize_window` is advertised | `resize_window` carries a bounded window address, edge, and exact dimensions; the host rechecks current geometry/workspace before dispatch |
| Reorder tiles within a workspace | Hold a tile and release over another tile, or choose Before/After | Implemented when `reorder_window` is advertised | `reorder_window` names both live window addresses and an explicit drop side; the host rechecks both mapped windows on the active workspace before pairwise swap |
| Close a window | — | Planned | No close action is exposed yet; do not map a swipe to destructive close |
| Type arbitrary text | Open **Keyboard**, type, then Send | Implemented for Sunshine companion sessions | Uses host `paste_text` when advertised; otherwise emits bounded native Sunshine UTF-8 input. Input is capped at 16 KiB; physical layout/composition acceptance remains open |
| Live screen preview through Sunshine | — | Separate partial path | Android emulator HEVC and iOS simulator H.264 evidence exist; companion-only sessions still deliberately run without capture or encoding |

## Interaction rules

- Running windows come from the host's live Hyprland `clients` snapshot. The menu separately exposes a bounded installed-app catalog on supported Omarchy hosts: entries use host-resolved opaque launch IDs, host-provided icons, and the narrow `app_launch` permission; arbitrary desktop `Exec` strings and client-supplied commands are never accepted.
- A swipe emits at most one semantic action when it crosses the threshold. A cancelled drag, a disabled/watch-only state, a stale snapshot, or a boundary swipe emits nothing.
- The workspace strip keeps each host-reported workspace as a horizontally scrollable, 48 dp minimum target. Selecting a non-current workspace sends the host-validated `workspace` action with the live numeric id; the current workspace is exposed as selected but does not dispatch a duplicate request.
- The phone keeps the semantic controls usable without video. The Sunshine client adds preview as a separate session path without changing the focus/workspace/menu action vocabulary; its platform limits are recorded in the capability/evidence manifest. Roomy landscape, tablet, and desktop surfaces use a split video/control layout with a fixed-width dock, while portrait and short-height surfaces keep the stacked layout so video and touch targets retain usable space.
- A running theme, app-launch, or shell operation only gates actions that could start another host operation (`menu`, `menu_action`, `theme`, `theme_menu`, and `system_menu`). Workspace, focus, window arrangement, pointer, and keyboard controls remain available while the host reports the operation as running; the host still rejects duplicate operations authoritatively.
- The deck advertises a fixed `scratchpad` semantic action when the host supports the companion: it toggles Hyprland's `magic` special workspace without accepting a workspace name or command from the phone. It remains separate from on-video pointer/trackpad gestures.
- Deck favorites and layout are saved per host. In **Edit**, users can choose Automatic, one, two, or three columns; narrow surfaces cap the selected count to the columns that fit, and unknown saved layout ids fall back to Automatic. Removing a saved host removes its deck layout preference too. This is source/UI evidence only; physical-device acceptance remains open.

## Action feedback and reconnection

The shell bar distinguishes queued/sending requests, host-accepted keys, and window/workspace changes verified in the returned snapshot. Key acceptance is not proof that the application reacted. Move Undo includes an expected-workspace precondition, checked immediately before dispatch; Hyprland does not provide a transactional compare-and-move guarantee.

Retry preserves companion-only mode. Certificate-paired endpoints take precedence over older discovery entries, so reimporting a host connects to the endpoint that was just saved. Direct sessions are accepted concurrently within the configured viewer limit so an old QUIC session waiting for idle expiry does not block the next phone connection.

## Live acceptance, 2026-09-17

The Android QA emulator authenticated to a real Hyprland 0.56.2 host over Tailscale and received the actual active app/workspace. A dedicated native Wayland terminal received `1b5b41` from an upward pad swipe and `0d` from Enter; a swipe released outside the pad added no bytes. The explicit preview displayed a real still image of that isolated terminal. No input was injected into the user's existing applications.

A force-stop, relaunch, pairing confirmation, and fresh live snapshot completed in 9.75 seconds total. Host logs showed the new session authenticated before the previous session expired. This is an end-to-end automation measurement, not input latency or a physical-phone usability measurement. Physical touch feel, continuous Sunshine streaming, and dense image previews beyond the PNG budget remain unverified or unfinished.

The Remote page keeps its viewport above bottom-anchored controls. Expanded preview retains a compact navigation pad underneath. Very short windows and enlarged system text use a scrollable fallback. Still images remain labeled; refresh is explicit except when the focused app changes, and capture does not become a continuous video stream.
