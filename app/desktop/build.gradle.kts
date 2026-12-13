import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import org.jetbrains.compose.reload.gradle.ComposeHotRun
import java.util.UUID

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
// Existing Compose properties take precedence over packaging environment
// variables. In particular, an explicit mac.sign=false stays unsigned.
val luminaMacSigningIdentity = providers.gradleProperty("compose.desktop.mac.signing.identity")
    .orElse(providers.environmentVariable("CODESIGN_IDENTITY"))
    .map { it.trim() }.filter { it.isNotEmpty() }
val luminaMacSigningKeychain = providers.gradleProperty("compose.desktop.mac.signing.keychain")
    .orElse(providers.environmentVariable("CODESIGN_KEYCHAIN"))
    .map { it.trim() }.filter { it.isNotEmpty() }
val luminaMacSigningEnabled = providers.gradleProperty("compose.desktop.mac.sign")
    .map { it.toBooleanStrict() }
    .orElse(luminaMacSigningIdentity.map { true })
    .orElse(false)

// A development launch must build the same native revision that Kotlin expects.
// Cargo's incremental check is cheap when current, and its revision environment
// also invalidates build.rs after commits on branches other than main.
val buildLuminaDevelopmentRuntime = tasks.register<Exec>("buildLuminaDevelopmentRuntime") {
    group = "build"
    description = "Refresh the desktop native runtime before launching the development app"
    workingDir(luminaProjectRoot.resolve("rust"))
    val revision = providers.environmentVariable("LUMINA_SOURCE_REVISION").orElse(
        providers.exec {
            commandLine("git", "-C", luminaProjectRoot.absolutePath, "rev-parse", "HEAD")
        }.standardOutput.asText.map { it.trim() },
    )
    environment("LUMINA_SOURCE_REVISION", revision.get())
    environment("LUMINA_BUILD_ID", providers.environmentVariable("LUMINA_BUILD_ID").orElse(luminaReleaseVersion).get())
    environment("LUMINA_ABI_ID", providers.environmentVariable("LUMINA_ABI_ID").orElse(providers.gradleProperty("lumina.nativeAbi")).get())
    val nativeFeatures = when {
        luminaOsName.contains("mac") -> "lumina-host-agent/macos-hw"
        luminaOsName.contains("win") -> "lumina-host-agent/windows-hw"
        else -> "lumina-host-agent/linux-software-h264"
    }
    commandLine(
        "cargo", "build", "--locked", "-j", providers.environmentVariable("LUMINA_BUILD_JOBS").orElse("2").get(),
        "-p", "lumina-ffi", "-p", "lumina-host-agent", "--features", nativeFeatures,
    )
    if (luminaNativeProfile == "release") args("--release")
}

val verifyLuminaBinaries = tasks.register("verifyLuminaBinaries") {
    group = "distribution"
    description = "Fail when the current platform's host or FFI library is missing"
    mustRunAfter(buildLuminaDevelopmentRuntime)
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
    mustRunAfter(buildLuminaDevelopmentRuntime)
    into(luminaStagingDir)
    from(luminaHostBinary)
    from(luminaNativeLibrary)
}

val signLuminaMacNativeResources = tasks.register<Exec>("signLuminaMacNativeResources") {
    group = "distribution"
    description = "Sign staged native resources only when macOS Developer ID signing is explicitly configured"
    dependsOn(stageLuminaBinaries)
    val macOS = luminaOsName.contains("mac")
    val enabled = luminaMacSigningEnabled
    val identity = luminaMacSigningIdentity
    val keychain = luminaMacSigningKeychain
    val script = luminaProjectRoot.resolve("scripts/macos-release.py")
    val stagedHost = luminaStagingDir.map { it.file("lumina-host-agent").asFile }
    val stagedLibrary = luminaStagingDir.map { it.file("liblumina_ffi.dylib").asFile }
    onlyIf { macOS && enabled.get() }
    inputs.file(script)
    inputs.property("signingEnabled", enabled)
    inputs.property("signingIdentity", identity.orElse(""))
    inputs.property("signingKeychain", keychain.orElse(""))
    doFirst {
        check(identity.isPresent) { "macOS signing requires an explicit Developer ID Application identity" }
        commandLine(
            "python3", script.absolutePath, "sign-native", "--identity", identity.get(),
            "--host", stagedHost.get().absolutePath, "--library", stagedLibrary.get().absolutePath,
        )
        keychain.orNull?.let { args("--keychain", it) }
    }
}

compose.desktop {
    application {
        mainClass = "com.lumina.desktop.MainKt"
        // CTrayIcon caches this flag when AWT loads, before main() in some launchers.
        // Set it in the packaged JVM as well as the application bootstrap.
        jvmArgs += listOf("-Dapple.awt.enableTemplateImages=true")

        nativeDistributions {
            // Full runtime classpath, verified by :app:desktop:suggestRuntimeModules.
            // JDBC is required at startup; native/reflection libraries also use
            // instrumentation, management, authentication, and Unsafe APIs.
            modules("java.instrument", "java.management", "java.sql", "jdk.security.auth", "jdk.unsupported")
            // Linux and Windows need protocol resource overrides that Compose's
            // public DSL cannot pass to jpackage. Their tasks below package this
            // same app image through the supported jpackage CLI instead.
            targetFormats(TargetFormat.Dmg)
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
                signing {
                    sign.set(luminaMacSigningEnabled)
                    identity.set(luminaMacSigningIdentity)
                    keychain.set(luminaMacSigningKeychain)
                }
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSLocalNetworkUsageDescription</key>
                        <string>Lumina finds nearby computers and connects to the ones you choose.</string>
                        <key>NSBonjourServices</key><array>
                        <string>_lumina._tcp</string>
                        <string>_rfb._tcp</string>
                        <string>_nvstream._tcp</string>
                        </array>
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

// Keep jpackage's final prepared app available for exact DMG inspection when
// explicitly requested. Unsigned installers add a marker and re-sign their copy.
val luminaMacPackageTempDir = providers.gradleProperty("lumina.macPackageTempDir")
    .orElse(providers.environmentVariable("LUMINA_MAC_PACKAGE_TEMP_DIR"))
tasks.withType<AbstractJPackageTask>().matching { it.name == "packageDmg" }.configureEach {
    if (luminaMacPackageTempDir.isPresent) {
        freeArgs.addAll(luminaMacPackageTempDir.map { listOf("--temp", it) })
    }
}

val luminaPackagingJavaHome = compose.desktop.application.javaHome
val luminaInvitationPackager = luminaProjectRoot.resolve("scripts/package-desktop-invitations.py")
val luminaInvitationResources = layout.projectDirectory.dir("distribution")
val luminaDesktopAppImage = layout.buildDirectory.dir("compose/binaries/main/app/Lumina")

// Insert and seal Sparkle after jpackage prepares the app, before any DMG is built.
val prepareLuminaMacUpdater = tasks.register<Exec>("prepareLuminaMacUpdater") {
    dependsOn("createDistributableImpl")
    val supported = luminaOsName.contains("mac")
    onlyIf { supported }
    val script = luminaProjectRoot.resolve("scripts/prepare-macos-updater.py")
    inputs.file(script)
    inputs.file(luminaProjectRoot.resolve("app/desktop/native/LuminaUpdater.m"))
    inputs.file(luminaProjectRoot.resolve("distribution/updates/update-public.pem"))
    commandLine(
        "python3",
        script.absolutePath,
        "--app",
        layout.buildDirectory.file("compose/binaries/main/app/Lumina.app").get().asFile.absolutePath,
    )
    if (luminaMacSigningEnabled.get()) args("--identity", luminaMacSigningIdentity.get())
    luminaMacSigningKeychain.orNull?.let { args("--keychain", it) }
}
tasks.matching { it.name == "createDistributable" }.configureEach {
    finalizedBy(prepareLuminaMacUpdater)
}
tasks.matching { it.name == "packageDmg" }.configureEach {
    dependsOn(prepareLuminaMacUpdater)
}

fun registerInvitationPackage(taskName: String, platform: String, extension: String) = tasks.register<Exec>(taskName) {
    group = "distribution"
    description = "Package the Lumina app image with $platform invitation URL registration"
    dependsOn("createDistributable")
    val supported = if (platform == "windows") luminaOsName.contains("win") else luminaOsName.contains("linux")
    val destination = layout.buildDirectory.dir("compose/binaries/main/$extension")
    onlyIf { supported }
    inputs.file(luminaInvitationPackager)
    inputs.dir(luminaInvitationResources)
    inputs.dir(luminaDesktopAppImage)
    inputs.file(File(luminaPackagingJavaHome, "jmods/jdk.jpackage.jmod"))
    inputs.property("packageVersion", luminaReleaseVersion)
    outputs.dir(destination)
    commandLine(
        "python3", luminaInvitationPackager.absolutePath,
        "--platform", platform,
        "--app-image", luminaDesktopAppImage.get().asFile.absolutePath,
        "--output-dir", destination.get().asFile.absolutePath,
        "--version", luminaReleaseVersion,
        "--java-home", luminaPackagingJavaHome,
    )
}

val packageLuminaDeb = registerInvitationPackage("packageLuminaDeb", "linux", "deb")
val packageLuminaMsi = registerInvitationPackage("packageLuminaMsi", "windows", "msi")
// Conventional Compose task names also use the invitation-aware installer path.
tasks.register("packageDeb") {
    group = "distribution"
    dependsOn(packageLuminaDeb)
}
tasks.register("packageMsi") {
    group = "distribution"
    dependsOn(packageLuminaMsi)
}
tasks.matching { it.name == "packageDistributionForCurrentOS" }.configureEach {
    if (luminaOsName.contains("linux")) dependsOn(packageLuminaDeb)
    if (luminaOsName.contains("win")) dependsOn(packageLuminaMsi)
}

// Ensure binaries are staged before any package* task.
tasks.matching { it.name.startsWith("package") }.configureEach {
    dependsOn(stageLuminaBinaries)
}
tasks.matching { it.name == "prepareAppResources" }.configureEach {
    // Native resources must be signed before copying and sealing the app.
    dependsOn(signLuminaMacNativeResources)
    inputs.dir(luminaStagingDir).withPropertyName("luminaNativeResources")
}
// Compose's image task can otherwise remain UP-TO-DATE after stageLuminaBinaries
// replaces a native binary, leaving an old host/FFI pair inside the .app.
tasks.matching { it.name == "createDistributableImpl" }.configureEach {
    dependsOn(signLuminaMacNativeResources)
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
    jvmArgs("-Dapple.awt.enableTemplateImages=true")
}

// A second build may replace project JARs while the dev app is still running.
// Keep this launch's classes and Compose resources immutable until it exits.
tasks.withType<JavaExec>().matching { it.name == "run" }.configureEach {
    dependsOn(buildLuminaDevelopmentRuntime)
    val snapshotRoot = layout.buildDirectory.dir("run-classpath")
    val projectDirectory = luminaProjectRoot
    val snapshotClasspath = objects.fileCollection()
    doFirst {
        val runTask = this as JavaExec
        val snapshot = snapshotRoot.get().asFile.resolve(UUID.randomUUID().toString())
        snapshot.mkdirs()
        val entries = runTask.classpath.files.mapIndexed { index, entry ->
            if (entry.toPath().startsWith(projectDirectory.toPath())) {
                val destination = snapshot.resolve("$index-${entry.name}")
                if (entry.isDirectory) entry.copyRecursively(destination, overwrite = true) else entry.copyTo(destination)
                destination
            } else {
                entry
            }
        }
        snapshotClasspath.setFrom(entries)
        runTask.classpath = snapshotClasspath
        // Native binaries must be immutable too: a later launch stages a fresh
        // library while this process can still have the previous one mapped.
        val resourcesKey = "compose.application.resources.dir"
        val resourcesPrefix = "-D$resourcesKey="
        val resourcesPath = runTask.systemProperties[resourcesKey]?.toString()
            ?: runTask.jvmArgs?.firstOrNull { it.startsWith(resourcesPrefix) }?.removePrefix(resourcesPrefix)
        resourcesPath?.let { path ->
            val resources = File(path)
            val resourceSnapshot = snapshot.resolve("app-resources")
            resources.copyRecursively(resourceSnapshot, overwrite = true)
            resources.walkTopDown().filter { it.isFile && it.canExecute() }.forEach { executable ->
                resourceSnapshot.resolve(executable.relativeTo(resources)).setExecutable(true, false)
            }
            runTask.jvmArgs = runTask.jvmArgs.orEmpty().filterNot { it.startsWith(resourcesPrefix) }
            runTask.systemProperty(resourcesKey, resourceSnapshot.absolutePath)
        }
    }
}
