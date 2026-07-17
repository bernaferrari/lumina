.PHONY: rust rust-release desktop android relay test demo-m2 demo-m3 demo-m4 init-repo ship demo-relay

rust:
	./scripts/build-rust.sh

rust-release:
	./scripts/build-rust.sh release

desktop:
	./gradlew :app:desktop:run

android:
	./gradlew :app:android:assembleDebug

relay:
	docker compose up --build

moq-relay:
	chmod +x scripts/start-moq-relay.sh && ./scripts/start-moq-relay.sh

moq-smoke:
	chmod +x scripts/moq-smoke.sh && ./scripts/moq-smoke.sh



smoke:
	chmod +x scripts/crd-smoke-automated.sh && ./scripts/crd-smoke-automated.sh
test:
	cd rust && cargo test --workspace
	./gradlew :shared:domain:desktopTest \
	  :shared:connectivity:desktopTest \
	  :shared:engine:desktopTest \
	  :shared:ui:desktopTest \
	  :shared:plugins:desktopTest \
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