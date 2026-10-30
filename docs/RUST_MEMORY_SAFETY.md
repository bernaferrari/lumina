# Rust state and memory checks

Run the focused safety suite without connecting to a computer:

```sh
rustup toolchain install nightly --profile minimal --component miri
./scripts/test-rust-memory.sh
```

The application still builds with the repository's stable Rust toolchain. Miri
is part of nightly Rust, so the suite uses that channel. CI installs the same
channel. Set `LUMINA_MIRI_TOOLCHAIN` to a dated nightly to reproduce one result.
Native codec build dependencies are required for the pixel conversion target;
`--core-only` runs without those dependencies. `--pixels-only` runs just conversion.

The suite executes production code for checked pixel layouts and raw frame
copying, session lease retirement, encoder requests and committed reports,
coherent stream configuration, and packet parsing. It runs eight schedules with
provenance, aliasing, data race, leak and isolation checks enabled.

Miri executes the conversion row kernels serially. Native tests execute the
same kernels through Rayon. This isolates the pixel code from Rayon's persistent
worker pool and deferred epoch reclamation, without suppressing Miri checks.
The default Miri alias model flagged a Crossbeam container-pointer conversion
in Rayon; Tree Borrows accepted that path but reported deferred allocations at
shutdown. Neither result establishes that the native scheduler is sound.

GPU APIs, C/Swift codecs, real networking and native callbacks require platform
and live tests. A successful Miri run covers only the executed inputs and schedules;
it does not prove all session races or native driver behavior correct.

State ownership rules:

- A stream request is stored and read as one complete settings value. Initial
  settings and updates use the same minimum dimensions, bitrate and FPS.
- Native viewer connection phases are mutually exclusive. Completing a connect
  guard releases it without reacquiring a held registry lock. Failed guards
  release only the gate belonging to their session and disconnect epoch.
- Session and transport identity is instance-specific, even if a numeric
  generation is reused. Retirement invalidates the shared worker lease.
- Encoder initialization cannot contain running measurements. Only a committed
  backend changes the reported mode/generation. Superseded requests cannot clear
  a newer request, and failed switches retain the previous backend measurements.
- Invalid frame geometry, truncated planes and short native destinations are
  rejected before mutation. Pixel conversion and packing preserve reusable output
  on invalid input. A raw-copy caller must supply live, writable, non-overlapping
  destination memory; no runtime check can prove a foreign pointer's allocation.
