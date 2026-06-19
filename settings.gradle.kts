rootProject.name = "lumina-flex"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

// ── Shared modules ──────────────────────────────────────────────────────────
include(":shared:domain")
include(":shared:engine")
include(":shared:network")
include(":shared:connectivity")
include(":shared:plugins")
include(":shared:ui")

// ── App entry points ────────────────────────────────────────────────────────
include(":app:android")
include(":app:desktop")
include(":app:ios")
include(":app:eventlog")
// app/web — static browser viewer (served by relay/relay-server.py)

// ── Headless host agent ─────────────────────────────────────────────────────
include(":host-agent")