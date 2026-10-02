import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.reload.gradle.ComposeHotRun

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.koin.compiler)
}

kotlin {
    jvmToolchain(17)
    jvm("desktop")

    sourceSets {
        getByName("desktopMain") {
            dependencies {
                // Full module graph — required so Koin compiler can resolve cross-module DSL hints.
                implementation(project.dependencies.project(":shared:eventlog"))
                implementation(project.dependencies.project(":shared:ui"))
                implementation(project.dependencies.project(":shared:engine"))
                implementation(project.dependencies.project(":shared:domain"))
                implementation(project.dependencies.project(":shared:connectivity"))
                implementation(project.dependencies.project(":shared:plugins"))
                implementation(project.dependencies.project(":host-agent"))
                implementation(compose.desktop.currentOs)
                implementation(libs.koin.core)
                implementation(libs.koin.annotations)
                implementation(libs.kotlinx.coroutines.swing)
                implementation(libs.kotlinx.serialization.json)
            }
        }
        getByName("desktopTest") {
            dependencies {
                implementation(kotlin("test"))
            }
        }
    }
}

koinCompiler {
    userLogs = true
    strictSafety = true
}

val luminaResourcesRoot = layout.buildDirectory.dir("compose/resources")
val luminaProjectRoot = rootProject.projectDir
val luminaNativeProfile = providers.gradleProperty("lumina.nativeProfile").orElse("release").get()
require(luminaNativeProfile in listOf("debug", "release")) { "lumina.nativeProfile must be debug or release" }
val luminaReleaseDir = luminaProjectRoot.resolve("rust/target/$luminaNativeProfile")
val luminaStagingDir = layout.buildDirectory.dir("compose/resources/common")
val luminaOsName = System.getProperty("os.name").lowercase()
val luminaHostSuffix = if (luminaOsName.contains("win")) ".exe" else ""
val luminaNativeLibraryName =
    when {
        luminaOsName.contains("mac") -> "liblumina_ffi.dylib"
        luminaOsName.contains("win") -> "lumina_ffi.dll"
        else -> "liblumina_ffi.so"
    }
val luminaHostBinary = luminaReleaseDir.resolve("lumina-host-agent$luminaHostSuffix")
val luminaNativeLibrary = luminaReleaseDir.resolve(luminaNativeLibraryName)
val luminaReleaseVersion = providers.gradleProperty("lumina.version").get().removeSuffix("-SNAPSHOT")
// jpackage rejects zero-major macOS bundle versions. Offset every major, not
// just pre-1 releases, so future 1.x releases still sort after packaged 0.x.
val luminaMacBundleVersion = luminaReleaseVersion.split('.').let { parts ->
    "${parts.first().toInt() + 1}.${parts.drop(1).joinToString(".")}"
}

val verifyLuminaBinaries = tasks.register("verifyLuminaBinaries") {
    group = "distribution"
    description = "Fail when the current platform's release host or FFI library is missing"
    // Capture plain values so the task action never retains the Gradle script.
    val binaries = listOf(luminaHostBinary, luminaNativeLibrary)
    doLast {
        val missing = binaries.filterNot { it.isFile }
        check(missing.isEmpty()) {
            "Desktop native binaries are missing:\n" +
                missing.joinToString("\n") { "  ${it.absolutePath}" } +
                "\nBuild them from the repository root with SKIP_MOBILE=1 ./scripts/build-rust.sh release, " +
                "then rerun this task."
        }
    }
}

val stageLuminaBinaries = tasks.register<Sync>("stageLuminaBinaries") {
    group = "distribution"
    description = "Stage lumina-host-agent + liblumina_ffi into Compose app resources"
    dependsOn(verifyLuminaBinaries)
    into(luminaStagingDir)
    from(luminaHostBinary)
    from(luminaNativeLibrary)
}

compose.desktop {
    application {
        mainClass = "com.lumina.desktop.MainKt"

        nativeDistributions {
            // Full runtime classpath, verified by :app:desktop:suggestModules.
            // JDBC is required at startup; native/reflection libraries also use
            // instrumentation, management, authentication, and Unsafe APIs.
            modules("java.instrument", "java.management", "java.sql", "jdk.security.auth", "jdk.unsupported")
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "Lumina"
            // Runtime identity keeps this canonical version on every platform.
            packageVersion = luminaReleaseVersion
            description = "Lumina Remote Desktop"
            vendor = "Lumina"
            // jpackage copies this tree into the app resources dir
            // (System property compose.application.resources.dir at runtime).
            appResourcesRootDir.set(luminaResourcesRoot)
            macOS {
                bundleID = "com.lumina.desktop"
                packageVersion = luminaMacBundleVersion
                infoPlist {
                    extraKeysRawXml = """
                        <key>CFBundleURLTypes</key><array><dict>
                        <key>CFBundleURLName</key><string>com.lumina.invitation</string>
                        <key>CFBundleURLSchemes</key><array><string>lumina</string></array>
                        </dict></array>
                    """.trimIndent()
                }
            }
        }
    }
}

// Ensure binaries are staged before any package* task.
tasks.matching { it.name.startsWith("package") }.configureEach {
    dependsOn(stageLuminaBinaries)
}
tasks.matching { it.name == "prepareAppResources" }.configureEach {
    dependsOn(stageLuminaBinaries)
    inputs.dir(luminaStagingDir).withPropertyName("luminaNativeResources")
}
// Compose's image task can otherwise remain UP-TO-DATE after stageLuminaBinaries
// replaces a native binary, leaving an old host/FFI pair inside the .app.
tasks.matching { it.name == "createDistributableImpl" }.configureEach {
    dependsOn(stageLuminaBinaries)
    inputs.dir(luminaStagingDir).withPropertyName("luminaNativeResources")
}

// Compose Multiplatform bundles Hot Reload. Run the real app with its native backend.
val verifyLuminaDevBinaries = tasks.register("verifyLuminaDevBinaries") {
    group = "build"
    val binaries = listOf(
        luminaProjectRoot.resolve("rust/target/debug/lumina-host-agent$luminaHostSuffix"),
        luminaProjectRoot.resolve("rust/target/debug/$luminaNativeLibraryName"),
    )
    doLast {
        check(binaries.all { it.isFile }) {
            "Build the development runtime with SKIP_MOBILE=1 ./scripts/build-rust.sh debug before hot reload."
        }
    }
}
tasks.withType<ComposeHotRun>().configureEach {
    dependsOn(verifyLuminaDevBinaries)
    environment("LUMINA_NATIVE_PROFILE", "debug")
    workingDir(luminaProjectRoot)
    mainClass.set("com.lumina.desktop.MainKt")
}
