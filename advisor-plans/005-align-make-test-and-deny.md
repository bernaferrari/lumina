# Plan 005: Align `make test` and cargo-deny with CI claims

> **Executor instructions**: Follow step by step. Verify each step. Update
> `advisor-plans/README.md` when done.
>
> **Drift check**: `git diff --stat cdfb791..HEAD -- Makefile .github/workflows/ci.yml CONTRIBUTING.md scripts/ship.sh`

## Status

- **Priority**: P1
- **Effort**: S
- **Risk**: LOW
- **Depends on**: none
- **Category**: dx
- **Planned at**: commit `cdfb791`, 2026-07-16

## Why this matters

Two honesty gaps waste contributor time and hide failures:

1. **`make test`** runs only a subset of Kotlin modules (`domain`, `engine`, `app:desktop` build) while CI’s kotlin job runs `desktopTest` on `domain`, `connectivity`, `engine`, `ui`, `plugins`.
2. **`CONTRIBUTING.md`** says PRs must pass **cargo-deny**, but `.github/workflows/ci.yml` supply-chain job sets `continue-on-error: true`, so deny never blocks merge.

## Current state

`Makefile`:

```makefile
test:
	cd rust && cargo test --workspace
	./gradlew :shared:domain:build :shared:engine:build :app:desktop:build --no-daemon
```

`.github/workflows/ci.yml` kotlin job (approx):

```yaml
./gradlew :shared:domain:desktopTest \
  :shared:connectivity:desktopTest \
  :shared:engine:desktopTest \
  :shared:ui:desktopTest \
  :shared:plugins:desktopTest \
  --no-daemon
```

supply-chain job:

```yaml
- name: cargo-deny (advisories, bans, licenses)
  continue-on-error: true
  uses: EmbarkStudios/cargo-deny-action@v2
```

`CONTRIBUTING.md` PR section claims cargo-deny is a CI gate.

## Commands you will need

| Purpose | Command | Expected |
|---------|---------|----------|
| Local make test (after fix) | `make test` | exit 0 (may be long) |
| Deny check | `cargo deny --manifest-path rust/Cargo.toml check advisories bans licenses` | exit 0 **or** known ignored advisories only |
| YAML validity | rely on CI / visual review | — |

If full `make test` is too heavy in the executor environment, run the Gradle desktopTest line alone and `cargo test --workspace --manifest-path rust/Cargo.toml`.

## Scope

**In scope**:

- `Makefile`
- `.github/workflows/ci.yml` (supply-chain job only, unless fmt check added — see steps)
- `CONTRIBUTING.md` (only the test/CI claims you change — keep accurate)
- Optional: `scripts/ship.sh` if it duplicates the weak Kotlin gate
- `advisor-plans/README.md`

**Out of scope**:

- Adding ktlint/detekt plugins (explicitly deferred)
- Enabling rustfmt `--check` **unless** `cargo fmt --check --manifest-path rust/Cargo.toml` is already clean; if it is not clean, do **not** mass-format the repo in this plan — either skip fmt gate or STOP and report drift volume
- iOS CI job
- Fixing every cargo-deny finding by ignoring advisories without reason

## Git workflow

- Branch: `advisor/005-align-gates`
- Commit example: `Align make test with CI desktopTest; make cargo-deny blocking`

## Steps

### Step 1: Align Makefile `test` target

Change `test` to:

```makefile
test:
	cd rust && cargo test --workspace
	./gradlew :shared:domain:desktopTest \
	  :shared:connectivity:desktopTest \
	  :shared:engine:desktopTest \
	  :shared:ui:desktopTest \
	  :shared:plugins:desktopTest \
	  --no-daemon
```

Keep `app:desktop:build` **only if** you have a reason; CI kotlin job does not require it for the test gate. Prefer matching CI’s desktopTest list exactly.

**Verify**: `make -n test` prints the new commands.

### Step 2: Make cargo-deny blocking

In `.github/workflows/ci.yml` supply-chain job:

- Remove `continue-on-error: true` from the cargo-deny step.

Then run deny locally:

```bash
cargo deny --manifest-path rust/Cargo.toml check advisories bans licenses
```

- If exit 0 → done.
- If failures: fix **real** issues or add a **justified** `ignore` entry in `deny.toml` with reason (match existing ignore comment style). Do not blanket-ignore.

**Verify**: local deny exits 0; YAML no longer has continue-on-error on that step.

### Step 3: CONTRIBUTING accuracy

Ensure CONTRIBUTING’s test commands match Makefile/CI. If deny is now blocking, the existing “CI must pass: … cargo-deny” claim becomes true — leave it. If you cannot make deny blocking due to STOP, soften CONTRIBUTING to say deny is advisory.

### Step 4: Optional rustfmt check

Run `cargo fmt --manifest-path rust/Cargo.toml -- --check`.  

- If clean, add a CI step `cargo fmt --manifest-path rust/Cargo.toml -- --check` to the rust job.
- If dirty, **do not** reformat hundreds of files here — skip and note in README maintenance.

### Step 5: Mark DONE.

## Test plan

- No new unit tests; gates are the tests.
- Smoke: `make -n test` + one real `cargo deny` run.

## Done criteria

- [ ] `Makefile` `test` runs the same desktopTest modules as CI kotlin job
- [ ] cargo-deny CI step is blocking (`continue-on-error` removed) **and** local deny exits 0
- [ ] CONTRIBUTING does not claim gates that CI does not enforce
- [ ] No unrelated workflow churn
- [ ] README status DONE

## STOP conditions

- Making deny blocking requires ignoring a high-severity reachable vuln without a real fix — STOP and report the advisory id (do not hide it).
- desktopTest list in CI already changed — match whatever CI currently runs, not the excerpt blindly.
- Full gradle tests cannot run in the environment (missing JDK) — still land Makefile/CI text changes and report that runtime verification was partial.

## Maintenance notes

- When adding a shared module with desktopTest, update **both** CI and Makefile.
- cargo-deny ignores must cite RUSTSEC ids and reasons like existing entries in `deny.toml`.
