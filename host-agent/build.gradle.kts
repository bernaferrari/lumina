plugins {
    alias(libs.plugins.kotlin.jvm)
}

group = "com.luminaflex"
version = "0.1.0-SNAPSHOT"

// Thin Kotlin wrapper around the Rust lumina-host-agent binary
dependencies {
    implementation(project.dependencies.project(":shared:domain"))
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(kotlin("test"))
}

kotlin {
    jvmToolchain(17)
}
