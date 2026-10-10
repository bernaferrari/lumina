plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.koin.compiler)
}

kotlin {
    applyDefaultHierarchyTemplate()
    jvmToolchain(17)

    compilerOptions {
        freeCompilerArgs.add("-opt-in=androidx.compose.material3.ExperimentalMaterial3ExpressiveApi")
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "com.lumina.ui"
        compileSdk =
            libs.versions.android.compileSdk
                .get()
                .toInt()
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        withHostTest {}
        androidResources {
            enable = true
        }
    }

    jvm("desktop")
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        getByName("desktopMain") {
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.ktor.client.cio)
                implementation(libs.jna)
            }
        }

        commonMain.dependencies {
            implementation(project.dependencies.project(":shared:eventlog"))
            implementation(project.dependencies.project(":shared:domain"))
            implementation(project.dependencies.project(":shared:engine"))
            implementation(project.dependencies.project(":shared:connectivity"))
            implementation(project.dependencies.project(":shared:network"))
            implementation(project.dependencies.project(":shared:plugins"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.animation)
            implementation(libs.compose.material3)
            implementation(libs.material.kolor)
            implementation(libs.compose.material.icons.extended)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.koin.core)
            implementation(libs.koin.annotations)
            implementation(libs.koin.compose)
            implementation(libs.orbit.core)
            implementation(libs.okio)
            implementation(libs.filekit.core)
            implementation(libs.filekit.dialogs.compose)
            implementation(libs.jetbrains.navigation3.ui)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
        getByName("desktopTest").dependencies {
            // Coordinator credential tests run against the real CredentialVault over an
            // in-memory SQLite database (same pattern as CredentialVaultTest).
            implementation(project.dependencies.project(":shared:connectivity"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.sqldelight.jvm)
            // SessionViewModel characterization tests drive the real Orbit
            // container on a TestScope with virtual-time reconnect backoff.
            implementation(libs.kotlinx.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.androidx.biometric)
            implementation(libs.play.services.code.scanner)
            implementation(libs.androidx.lifecycle.runtime.compose)
            implementation(libs.androidx.lifecycle.viewmodel)
            implementation(libs.ktor.client.okhttp)
        }
        getByName("iosMain") {
            dependencies {
                implementation(libs.ktor.client.darwin)
            }
        }
    }
}

compose.resources {
    publicResClass = true
    packageOfResClass = "com.lumina.ui.res"
}

koinCompiler {
    strictSafety = true
}

// Configure the worker before its first FFI call; lazy JVM class initialization
// cannot recover if an earlier test tried to load an unavailable library.
val desktopTestNativeProfile = providers.gradleProperty("lumina.nativeProfile")
    .orElse(providers.environmentVariable("LUMINA_NATIVE_PROFILE"))
    .orElse("release")
tasks.named<Test>("desktopTest") {
    val profile = desktopTestNativeProfile.get()
    require(profile in listOf("debug", "release")) { "Invalid native build profile" }
    environment("LUMINA_NATIVE_PROFILE", profile)
    systemProperty("jna.library.path", rootProject.file("rust/target/$profile").absolutePath)
}

// Lightweight interactive dogfooding of the production shared UI, without an emulator or live host.
val desktopReviewCompilation = kotlin.targets.getByName("desktop").compilations.getByName("test")
tasks.register<JavaExec>("fineControlReview") {
    group = "verification"
    description = "Open the native Fine Control review fixture (simulated host acknowledgements)"
    dependsOn(desktopReviewCompilation.compileTaskProvider)
    classpath = desktopReviewCompilation.output.allOutputs + desktopReviewCompilation.runtimeDependencyFiles!!
    mainClass.set("com.lumina.ui.components.session.FineControlPreviewKt")
}
