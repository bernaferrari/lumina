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
include(":shared:eventlog")
project(":shared:eventlog").projectDir = file("app/eventlog")

// ── App entry points ────────────────────────────────────────────────────────
include(":app:android")
include(":app:desktop")
include(":app:ios")
// app/web — static browser viewer (served by rust/lumina-relay)

// ── Headless host agent ─────────────────────────────────────────────────────
include(":host-agent")
