plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.koin.compiler)
}

kotlin {
    applyDefaultHierarchyTemplate()
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "com.lumina.connectivity"
        compileSdk {
            version = release(libs.versions.android.compileSdk.get().toInt()) {
                minorApiLevel = 1
            }
        }
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        withHostTest {}
    }

    jvm("desktop")
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.project(":shared:domain"))
            implementation(project.dependencies.project(":shared:engine"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.json)
            implementation(libs.ktor.client.websockets)
            implementation(libs.koin.core)
            implementation(libs.koin.annotations)
        }
        androidMain.dependencies {
            implementation(libs.ktor.client.okhttp)
        }
        getByName("desktopMain") {
            dependencies {
                implementation(libs.ktor.client.cio)
            }
        }
        getByName("desktopTest") {
            dependencies {
                // MockEngine drives the relay error-mapping tests; version kept inline
                // to avoid racing siblings on the shared version catalog.
                implementation("io.ktor:ktor-client-mock:${libs.versions.ktor.get()}")
            }
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
    }
}

koinCompiler {
    strictSafety = true
}
