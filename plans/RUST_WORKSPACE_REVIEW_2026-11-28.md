# Rust workspace review, November 28

Base: `1b6f24cd64ac` plus the uncommitted working tree. This is a Rust source review, not sign-off on a signed release candidate.

## What the sweep covered

All 17 members of `rust/Cargo.toml`, including both optional browser gateways and experimental MoQ. The inventory contained 481 `.rs` files. A syntax-tree pass parsed every file, including platform-gated files, and screened explicit panic sites outside common test-only items. Of those files, 97 were standalone tests, examples, benches or fixtures by path or configuration. The other 384 include build scripts and files with inline tests. A file is not the same as a module: Rust files can declare several inline modules.

The table names the paths or contracts selected for closer inspection. The file counts describe the inventory, not a claim that every line received the same manual scrutiny. The sweep does not count vendored libraries, generated bindings, or the separate fuzz project as workspace members.

| Workspace member | Rust files | Closer inspection |
| --- | ---: | --- |
| `lumina-core` | 60 | Frame dimensions and stride, file publication, session negotiation and control payloads |
| `lumina-capture` | 34 | Packed and planar layouts, dirty tiles, Apple pixel formats, audio conversion |
| `lumina-encode` | 19 | YUV conversion, Opus format contract and buffered frame timestamps |
| `lumina-decode` | 9 | VideoToolbox dimension changes and backend ownership during reset |
| `lumina-transport` | 50 | QUIC control writer ownership, keyframe recovery, datagram deadlines, file actor lifetime |
| `lumina-moq` | 7 | Subscriber channels, IP literal handling, TLS root installation and publisher startup |
| `lumina-crypto` | 9 | Record nonces, sequence exhaustion, fixed-size key derivation and video record authentication |
| `lumina-discovery` | 2 | Bonjour address selection, multi-interface records and certificate hints |
| `lumina-vnc` | 23 | Viewport coverage, framebuffer rectangle bounds and Tight compact lengths |
| `lumina-gliff` | 5 | SSH bridge peer selection, nonblocking writes, EOF and drain timeout |
| `lumina-ffi` | 73 | MoQ setup and cancellation, display-list delivery, media authentication and presentation leases |
| `lumina-host-agent` | 120 | Audio device format, capture fanout, direct and MoQ sessions, loopback publication policy |
| `lumina-web-gateway` | 3 | WebSocket writes, authentication, paired host address family and control forwarding |
| `lumina-vnc-gateway` | 2 | Connect request policy, RFB banner admission and forwarding |
| `lumina-rdp` | 15 | Local share lifetime and RDPDR create, overwrite, allocation and logical EOF |
| `lumina-sunshine` | 15 | RTSP response handling, RTP/FEC bounds and input dispatch |
| `lumina-relay` | 35 | Password verification, OIDC client construction, discovery response limits and test-only state |

## Findings that changed behavior

- **MoQ viewer.** The credentialed subscriber sent packets straight to the decoder-side channel, leaving the authentication stage without an input producer. The real channel constructor now feeds the verification stage. Its regression sends both a plaintext sentinel and a sealed keyframe through the production channel and checks which one reaches the consumer. The host CLI's anonymous loopback publication is a separate mode; this fix does not make it encrypted.
- **MoQ connection setup.** The viewer used a new connection guard and runtime, opened a video stream on the control-only connection, and waited for the first control message to be a display list. It now authenticates the first control stream within the original connection deadline. The control pump receives the display catalog; the connect path no longer discards another message or invents a display. IPv6 literal URLs and socket binds use the destination address family.
- **MoQ publication and trust.** Loopback-only host admission had not also constrained the destination of the plaintext publication. The CLI now validates the relay before starting. The Docker development port publishes QUIC/UDP on loopback rather than TCP on all interfaces. MoQ TLS takes the configured DER certificate in memory instead of writing and reopening a predictable temporary filename.
- **Native presentation.** Opening an existing view for a new session used to retire only the new session's previous binding. The registry now also retires the previous owner of that view. The regression exercises both displaced leases, a stale close, and a third session that should stay untouched.
- **RDP redirected files.** Overwrite-if-missing now creates the file; overwrite-only cannot create its missing parent. File creation uses exclusive creation where requested. A request for additional allocation cannot extend logical EOF. Unsupported reservation returns `NOT_SUPPORTED`; an explicit end-of-file request can still grow the file.
- **Audio.** CPAL uses the device's channel count and the source rate when dividing the input into 20 ms chunks. A regression processes ten six-channel 44.1 kHz chunks and checks for 9,600 stereo output frames. Opus rejects format metadata it cannot honor. A packet assembled from two callbacks keeps the timestamp of the first buffered sample.
- **Browser gateway.** The write deadline covers both waiting for the shared WebSocket sink and flushing the message. A stalled write can no longer keep other streams waiting on that lock indefinitely.
- **QUIC control.** Consuming a stream for exclusive send/receive halves after sharing its writer used to panic. The operation returns a typed transport error instead. Repeated requests for a shared writer remain valid.

## What the panic scan means

The scan looked for explicit panic/assert macros and `unwrap`, `expect` and `unwrap_unchecked` method calls. It was a triage tool. It did not expand macros or prove that indexing, arithmetic, native code, or dependencies cannot panic.

- Runtime/channel unwraps in the FFI engine tests, the synthetic trust key, the relay password-gate tests and the encoder-mode parser test are fixture code. They do not establish a product failure.
- The VideoToolbox reset branch checks the backend under an exclusive borrow. Sunshine text input returns before the non-text match. The VNC compact-length decoder returns no later than its third byte. These `unreachable!` sites are distinct from the public QUIC split operation, which a caller could reach with two valid method calls.
- Fixed-length HKDF output, checked byte-slice conversions, immutable literal addresses, and map presence checks performed with exclusive ownership are not evidence of failures on real inputs.
- Build-script failures for missing SDKs, libraries or build metadata are build failures, not crashes in a running viewer. Operating-system initialization is a different case. Relay startup now returns an OIDC client initialization error instead of panicking or silently disabling authentication. The host MoQ bridge uses the host's existing runtime; the publisher reports failures to create its own thread or runtime.
- Folder request handling temporarily takes ownership of transaction state across an `await`. Production already used the serial file actor. The lower-level handler is now private, so external callers cannot drop its future halfway through and reuse the session.

## Verification and limits

The macOS workspace run included all member crates: **1,826 passed, 0 failed, 4 ignored**. The ignored browser/native handshake was then selected explicitly and passed. The other ignored entries were an isolated-process fixture, multicast discovery, and a YUV throughput probe. The ScreenCaptureKit and SCK-audio feature suite passed **76 tests**. Formatting, workspace Clippy on all targets with warnings denied, `cargo deny`, docs checks, and whitespace checks passed at that checkpoint.

The full workspace count is for that run, not a count of tests on every subsequent edit. On the final Rust source the QUIC outbound tests passed 17/17, FFI MoQ tests 7/7, loopback relay CLI regression 1/1, and relay library plus hardening tests 96/96. Workspace Clippy compiled all targets. The host also compiled with `macos-hw,vpn`. The QUIC test passed in the workspace run without changing its 120 ms keyframe deadline; that does not disprove the earlier failure under concurrent native compilation.

The final debug Android, iOS and macOS libraries were rebuilt in a separate directory with the same native source identity as the working tree: `1b6f24cd64ac421f453b186c6d0d59e73481d686-dirty-675e94300c9f887628131dd85f86f647`. After installation, both Android ABIs passed the 16 KB ELF alignment and 538-export checks. The iOS device and simulator slices passed the source/header/library consistency check, and the desktop dylib contained the expected identity. Regenerated Kotlin and Swift bindings matched byte for byte. These checks did not build a new APK or sign an iOS app.

Do not assign a 9/10 release rating to hardware paths on the strength of these results. In particular, test real Windows multichannel loopback capture, two native sessions rebinding a view, and redirected-file create/overwrite with an actual RDP peer. Exercise a local MoQ relay with a certificate trusted for its configured target before advertising even development-mode interoperability. Linux VA-API and Windows Media Foundation are not exercised by macOS workspace tests. For a release, use the exact signed package and the install, pairing, video/input, reconnect and interrupted-update checks in [the release checklist](../docs/RELEASE_CHECKLIST.md).
