.PHONY: rust rust-release check-quick web-check rust-prune rust-prune-light desktop android relay moq-relay moq-smoke docs-check smoke test ship demo-relay latency-bakeoff reconnect-soak codec-readiness support-bundle quality-9 wan-soak package-desktop relay-health-smoke native-session-soak

rust:
	./scripts/build-rust.sh

rust-release:
	./scripts/build-rust.sh release

# Keep release artifacts, but remove regenerable desktop debug and copied mobile build trees.
rust-prune:
	./scripts/prune-rust-target.sh all

# Fast maintenance pass that keeps compiled dependencies and binaries.
rust-prune-light:
	./scripts/prune-rust-target.sh light

desktop:
	./gradlew :app:desktop:run

android:
	MOBILE_SCOPE=android ./scripts/build-rust-mobile.sh release
	./scripts/bindgen-kotlin.sh
	./gradlew :app:android:assembleDebug

# Local development relay stack (lumina-relay + coturn); see deploy/README.md.
relay:
	docker compose -f deploy/compose.yml up --build

moq-relay:
	./scripts/start-moq-relay.sh

moq-smoke:
	./scripts/moq-smoke.sh

docs-check:
	./scripts/check-docs.sh

# Needs a running relay (make relay); not part of make test.
smoke:
	./scripts/crd-smoke-automated.sh

.PHONY: desktop-test
desktop-test:
	./scripts/bindgen-kotlin.sh
	./gradlew -Plumina.nativeProfile=debug :host-agent:test \
	  :shared:domain:desktopTest \
	  :app:desktop:desktopTest \
	  :shared:connectivity:desktopTest \
	  :shared:engine:desktopTest \
	  :shared:network:desktopTest \
	  :shared:eventlog:desktopTest \
	  :shared:ui:desktopTest \
	  :shared:plugins:desktopTest \
	  --no-daemon

web-check:
	@if [ ! -x website/node_modules/.bin/tsc ]; then \
		echo "website TypeScript dependencies are missing; run: cd website && pnpm install --frozen-lockfile" >&2; \
		exit 1; \
	fi
	./website/node_modules/.bin/tsc -p app/web/tsconfig.json --noEmit
	node --test app/web/test/*.test.mjs

.PHONY: fuzz-lock-check handshake-interop
handshake-interop:
	cargo test --locked --workspace --manifest-path rust/Cargo.toml --test web_handshake_interop -- --ignored

fuzz-lock-check:
	cargo metadata --locked --manifest-path rust/fuzz/Cargo.toml --format-version 1 > /dev/null

# Fast developer gate: source-artifact and workflow checks, web unit tests, Rust,
# ktlint, and desktop tests. Unlike `test`, it does not require an Android NDK
# native JNI rebuild or current mobile JNI artifacts.
check-quick: web-check fuzz-lock-check
	bash scripts/check-source-artifacts.sh
	python3 scripts/test-workflows.py
	cargo fmt --all --manifest-path rust/Cargo.toml -- --check
	cargo clippy --workspace --manifest-path rust/Cargo.toml -- -D warnings
	LUMINA_TEST_SCRYPT_LOG_N=8 cargo test --locked --workspace --manifest-path rust/Cargo.toml
	./gradlew ktlintCheck --no-daemon
	$(MAKE) desktop-test

# Mirrors CI: hermetic script gate (includes check-docs.sh), web tests, Rust and Kotlin suites.
# check-android-jni.sh needs current JNI libraries from MOBILE_SCOPE=android ./scripts/build-rust-mobile.sh.
test: web-check fuzz-lock-check handshake-interop
	bash scripts/check-source-artifacts.sh
	python3 scripts/test-workflows.py
	./scripts/check-android-jni.sh
	cargo fmt --all --manifest-path rust/Cargo.toml -- --check
	cargo clippy --workspace --manifest-path rust/Cargo.toml -- -D warnings
	cargo deny --manifest-path rust/Cargo.toml check
	LUMINA_TEST_SCRYPT_LOG_N=8 cargo test --locked --workspace --manifest-path rust/Cargo.toml
	./gradlew ktlintCheck --no-daemon
	$(MAKE) desktop-test
	./gradlew :shared:domain:testAndroidHostTest \
	  :shared:connectivity:testAndroidHostTest \
	  :shared:engine:testAndroidHostTest \
	  :shared:network:testAndroidHostTest \
	  :shared:eventlog:testAndroidHostTest \
	  :shared:ui:testAndroidHostTest \
	  :shared:plugins:testAndroidHostTest \
	  --no-daemon

ship:
	./scripts/ship.sh

demo-relay:
	./scripts/demo-relay.sh

latency-bakeoff:
	./scripts/latency-bakeoff.sh

reconnect-soak:
	./scripts/reconnect-soak.sh

codec-readiness:
	./scripts/codec-readiness.sh

support-bundle:
	./scripts/support-bundle.sh

quality-9:
	./scripts/quality-9.sh

wan-soak:
	./scripts/wan-soak.sh

relay-health-smoke:
	./scripts/relay-health-smoke.sh

native-session-soak:
	./scripts/native-session-soak.sh

package-desktop:
	./scripts/package-desktop.sh
