.PHONY: rust rust-release rust-prune rust-prune-light desktop android relay moq-relay moq-smoke docs-check test demo-m2 demo-m3 demo-m4 init-repo ship demo-relay smoke latency-bakeoff reconnect-soak codec-readiness support-bundle quality-9 wan-soak package-desktop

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

relay:
	docker compose up --build

moq-relay:
	chmod +x scripts/start-moq-relay.sh && ./scripts/start-moq-relay.sh

moq-smoke:
	chmod +x scripts/moq-smoke.sh && ./scripts/moq-smoke.sh

docs-check:
	./scripts/check-docs.sh



smoke:
	chmod +x scripts/crd-smoke-automated.sh && ./scripts/crd-smoke-automated.sh
test:
	bash scripts/check-source-artifacts.sh
	./scripts/check-docs.sh
	for test_file in app/web/test/*.test.mjs; do node "$$test_file" || exit $$?; done
	./scripts/check-android-jni.sh
	cargo fmt --all --manifest-path rust/Cargo.toml -- --check
	cargo clippy --workspace --manifest-path rust/Cargo.toml -- -D warnings
	cargo deny --manifest-path rust/Cargo.toml check
	cargo test --workspace --manifest-path rust/Cargo.toml
	./gradlew ktlintCheck --no-daemon
	./gradlew :host-agent:test \
	  :shared:domain:desktopTest \
	  :app:desktop:desktopTest \
	  :shared:connectivity:desktopTest \
	  :shared:engine:desktopTest \
	  :shared:network:desktopTest \
	  :shared:eventlog:desktopTest \
	  :shared:ui:desktopTest \
	  :shared:plugins:desktopTest \
	  :shared:domain:testAndroidHostTest \
	  :shared:connectivity:testAndroidHostTest \
	  :shared:engine:testAndroidHostTest \
	  :shared:network:testAndroidHostTest \
	  :shared:eventlog:testAndroidHostTest \
	  :shared:ui:testAndroidHostTest \
	  :shared:plugins:testAndroidHostTest \
	  --no-daemon

demo-m2:
	./scripts/demo-m2.sh

demo-m3:
	chmod +x scripts/demo-m3.sh
	./scripts/demo-m3.sh

init-repo:
	chmod +x scripts/init-repo.sh && ./scripts/init-repo.sh

ship:
	chmod +x scripts/ship.sh && ./scripts/ship.sh

demo-m4:
	chmod +x scripts/demo-m4.sh
	./scripts/demo-m4.sh

demo-relay:
	chmod +x scripts/demo-relay.sh
	./scripts/demo-relay.sh

latency-bakeoff:
	chmod +x scripts/latency-bakeoff.sh && ./scripts/latency-bakeoff.sh

reconnect-soak:
	chmod +x scripts/reconnect-soak.sh && ./scripts/reconnect-soak.sh

codec-readiness:
	chmod +x scripts/codec-readiness.sh && ./scripts/codec-readiness.sh

support-bundle:
	chmod +x scripts/support-bundle.sh && ./scripts/support-bundle.sh

quality-9:
	chmod +x scripts/quality-9.sh scripts/support-bundle.sh scripts/codec-readiness.sh scripts/reconnect-soak.sh
	./scripts/quality-9.sh

wan-soak:
	chmod +x scripts/wan-soak.sh && ./scripts/wan-soak.sh

package-desktop:
	chmod +x scripts/package-desktop.sh && ./scripts/package-desktop.sh
