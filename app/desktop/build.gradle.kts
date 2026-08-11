import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.nio.file.Files
import java.nio.file.StandardCopyOption

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.koin.compiler)
}

kotlin {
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
                implementation(compose.desktop.currentOs)
                implementation(libs.koin.core)
                implementation(libs.koin.annotations)
                implementation(libs.kotlinx.coroutines.swing)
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

val stageLuminaBinaries = tasks.register("stageLuminaBinaries") {
    group = "distribution"
    description = "Stage lumina-host-agent + liblumina_ffi into Compose app resources"
    val outDir = luminaResourcesRoot.map { it.dir("common") }
    outputs.dir(outDir)
    doLast {
        val root = rootProject.projectDir
        val releaseDir = root.resolve("rust/target/release")
        val dest = outDir.get().asFile
        val binDir = dest.resolve("bin")
        binDir.mkdirs()

        val os = System.getProperty("os.name").lowercase()
        val arch = System.getProperty("os.arch").lowercase()
        val platform =
            when {
                os.contains("mac") -> "macos-$arch"
                os.contains("win") -> "windows-$arch"
                else -> "linux-$arch"
            }
        val hostSuffix = if (os.contains("win")) ".exe" else ""
        val hostSrc = releaseDir.resolve("lumina-host-agent$hostSuffix")
        if (!hostSrc.isFile) {
            throw GradleException(
                "Missing $hostSrc — run ./scripts/build-rust.sh release or cargo build --release -p lumina-host-agent first",
            )
        }
        val hostNamed = binDir.resolve("lumina-host-agent-$platform$hostSuffix")
        val hostPlain = binDir.resolve("lumina-host-agent$hostSuffix")
        Files.copy(hostSrc.toPath(), hostNamed.toPath(), StandardCopyOption.REPLACE_EXISTING)
        Files.copy(hostSrc.toPath(), hostPlain.toPath(), StandardCopyOption.REPLACE_EXISTING)
        hostNamed.setExecutable(true)
        hostPlain.setExecutable(true)

        val libCandidates =
            listOf(
                "liblumina_ffi.dylib",
                "liblumina_ffi.so",
                "lumina_ffi.dll",
            )
        var copiedLib = false
        for (name in libCandidates) {
            val src = releaseDir.resolve(name)
            if (src.isFile) {
                Files.copy(src.toPath(), dest.resolve(name).toPath(), StandardCopyOption.REPLACE_EXISTING)
                Files.copy(src.toPath(), binDir.resolve(name).toPath(), StandardCopyOption.REPLACE_EXISTING)
                copiedLib = true
            }
        }
        if (!copiedLib) {
            logger.warn("No liblumina_ffi.* in $releaseDir — packaged app may fail to load UniFFI")
        }
        logger.lifecycle("Staged host + ffi into ${dest.absolutePath}")
    }
}

compose.desktop {
    application {
        mainClass = "com.luminaflex.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "LuminaFlex"
            packageVersion = "1.0.0"
            description = "LuminaFlex Remote Desktop"
            vendor = "LuminaFlex"
            // jpackage copies this tree into the app resources dir
            // (System property compose.application.resources.dir at runtime).
            appResourcesRootDir.set(luminaResourcesRoot)
            macOS {
                bundleID = "com.luminaflex.desktop"
            }
        }
    }
}

// Ensure binaries are staged before any package* task.
tasks.matching { it.name.startsWith("package") }.configureEach {
    dependsOn(stageLuminaBinaries)
}
