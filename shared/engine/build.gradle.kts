import org.gradle.api.tasks.Sync

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.koin.compiler)
    kotlin("native.cocoapods")
}

val iosDeploymentTarget = providers.gradleProperty("lumina.ios.deploymentTarget").get()

val checkoutSourceRevision = providers.exec {
    commandLine(
            if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "python" else "python3",
            rootProject.file("scripts/native-source-identity.py").absolutePath,
            rootProject.projectDir.absolutePath,
        )
}.standardOutput.asText.map { it.trim().ifEmpty { "source-unknown" } }.orElse("source-unknown")
val generatedRuntimeIdentityDir = layout.buildDirectory.dir("generated/lumina-runtime-identity/commonMain")
val runtimeIdentitySourceRevision = providers.environmentVariable("LUMINA_SOURCE_REVISION")
    .orElse(checkoutSourceRevision)
val runtimeIdentityBuildId = providers.environmentVariable("LUMINA_BUILD_ID").orElse(providers.gradleProperty("lumina.version"))
    .map { it.removeSuffix("-SNAPSHOT") }
    .orElse("source-build")
val runtimeIdentityAbiId = providers.environmentVariable("LUMINA_ABI_ID").orElse(providers.gradleProperty("lumina.nativeAbi"))

fun String.asKotlinStringLiteral(): String = replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")

val runtimeIdentitySourceRevisionLiteral = runtimeIdentitySourceRevision.map { it.asKotlinStringLiteral() }
val runtimeIdentityBuildIdLiteral = runtimeIdentityBuildId.map { it.asKotlinStringLiteral() }
val runtimeIdentityAbiIdLiteral = runtimeIdentityAbiId.map { it.asKotlinStringLiteral() }

val generateRuntimeIdentity = tasks.register<Sync>("generateRuntimeIdentity") {
    group = "build"
    description = "Generate app-side identity metadata paired with the native runtime build"
    from(layout.projectDirectory.file("runtime-identity/GeneratedRuntimeIdentity.kt.in")) {
        rename("GeneratedRuntimeIdentity.kt.in", "GeneratedRuntimeIdentity.kt")
        expand(
            mapOf(
                "sourceRevision" to runtimeIdentitySourceRevisionLiteral.get(),
                "buildId" to runtimeIdentityBuildIdLiteral.get(),
                "abiId" to runtimeIdentityAbiIdLiteral.get(),
            ),
        )
    }
    into(generatedRuntimeIdentityDir)
    inputs.property("sourceRevision", runtimeIdentitySourceRevisionLiteral)
    inputs.property("buildId", runtimeIdentityBuildIdLiteral)
    inputs.property("abiId", runtimeIdentityAbiIdLiteral)
}

/**
 * UniFFI Kotlin bindings generated from [target]'s own native library. A
 * checkout that still has only the old shared `generated/uniffi/uniffi` output
 * keeps building (with a warning) until the build scripts are re-run.
 */
fun uniffiBindingsFor(target: String): File {
    val perTarget = file("generated/uniffi/$target/uniffi/lumina_ffi")
    val legacy = file("generated/uniffi/uniffi/lumina_ffi")
    if (perTarget.isDirectory || !legacy.isDirectory) return perTarget
    logger.warn(
        "w: using legacy shared UniFFI bindings for $target; regenerate per-target bindings " +
            "(scripts/bindgen-kotlin.sh or scripts/build-rust-mobile.sh) to avoid checksum mismatches",
    )
    return legacy
}

kotlin {
    applyDefaultHierarchyTemplate()
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "com.lumina.engine"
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
        androidResources {
            enable = true
        }
    }

    jvm("desktop")

    iosArm64()
    iosSimulatorArm64()

    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
        val frameworkSubdir = if (konanTarget == org.jetbrains.kotlin.konan.target.KonanTarget.IOS_ARM64) {
            "Debug-iphoneos"
        } else {
            "Debug-iphonesimulator"
        }
        compilations.getByName("main") {
            cinterops {
                create("luminaFfi") {
                    defFile(project.file("src/nativeInterop/cinterop/lumina_ffi.def"))
                    val frameworkSearch =
                        project.layout.buildDirectory
                            .dir("cocoapods/synthetic/ios/build/$frameworkSubdir")
                    val frameworkRoot = frameworkSearch.get().asFile.absolutePath
                    compilerOpts("-F$frameworkRoot")
                    compilerOpts("-I$frameworkRoot/LuminaFfi/LuminaFfi.framework/Headers")
                    compilerOpts("-I${project.file("src/nativeInterop/cinterop").absolutePath}")
                }
            }
        }
    }

    cocoapods {
        name = "LuminaEngine"
        summary = "Lumina Rust engine bindings"
        homepage = "https://github.com/bernaferrari/lumina"
        version = providers.gradleProperty("lumina.version").get().removeSuffix("-SNAPSHOT")
        ios.deploymentTarget = iosDeploymentTarget
        pod("LuminaFfi") {
            version = providers.gradleProperty("lumina.version").get().removeSuffix("-SNAPSHOT")
            source = path(project.file("lumina-ffi-ios"))
            linkOnly = true
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.project(":shared:domain"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.koin.core)
            implementation(libs.koin.annotations)
            implementation(libs.ktor.client.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        // src/jvmShared is compiled into each JVM target together with that
        // target's own UniFFI bindings (see below), never as a shared source
        // set: Android and desktop libraries are built with different Cargo
        // features, so their generated bindings and checksums may differ.
        androidMain {
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies {
                implementation(libs.okio)
                implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
                implementation(libs.androidx.core.ktx)
                implementation(libs.ktor.client.okhttp)
                implementation(libs.ktor.client.cio)
            }
        }
        getByName("desktopMain") {
            kotlin.srcDir("src/jvmShared/kotlin")
            dependencies {
                implementation(libs.okio)
                implementation(libs.jna)
                implementation(libs.ktor.client.cio)
            }
        }
        iosMain {
            dependencies {
                implementation(libs.ktor.client.darwin)
            }
        }
    }
}

kotlin.sourceSets {
    named("commonMain") {
        kotlin.srcDir(generateRuntimeIdentity)
    }
    named("desktopTest") {
        resources.srcDir(rootProject.file("docs/protocol/fixtures"))
        resources.srcDir(rootProject.file("shared/test-vectors"))
    }
    // Each JVM target compiles the bindings generated from its own native
    // library (scripts/build-rust.sh -> desktop, scripts/build-rust-mobile.sh
    // -> android). Sharing one directory let the last build win and caused
    // UniFFI checksum mismatches at startup when the surfaces diverged.
    named("desktopMain") {
        kotlin.srcDir(uniffiBindingsFor("desktop"))
    }
    named("androidMain") {
        kotlin.srcDir(uniffiBindingsFor("android"))
    }
}

tasks.named("cinteropLuminaFfiIosSimulatorArm64") {
    dependsOn("podBuildLuminaFfiIosSimulator")
}
tasks.named("cinteropLuminaFfiIosArm64") {
    dependsOn("podBuildLuminaFfiIos")
}

koinCompiler {
    strictSafety = true
}

val desktopTestNativeProfile = providers.gradleProperty("lumina.nativeProfile")
    .orElse(providers.environmentVariable("LUMINA_NATIVE_PROFILE"))
    .orElse("release")
tasks.named<Test>("desktopTest") {
    val profile = desktopTestNativeProfile.get()
    require(profile in listOf("debug", "release")) { "Invalid native build profile" }
    environment("LUMINA_NATIVE_PROFILE", profile)
    systemProperty("jna.library.path", rootProject.file("rust/target/$profile").absolutePath)
}

// CocoaPods otherwise misses newly added Swift files until a manual pod install.
tasks.named("podInstallSyntheticIos") {
    inputs.file("lumina-ffi-ios/LuminaFfi.podspec")
    inputs.property(
        "nativeSourceNames",
        provider {
            fileTree("lumina-ffi-ios/Sources") { include("*.swift", "*.h") }
                .files.map { it.name }.sorted().joinToString(";")
        },
    )
}
// Public Swift selectors are part of Kotlin/Native's input, not just link output.
listOf("cinteropLuminaFfiIosSimulatorArm64", "cinteropLuminaFfiIosArm64").forEach { taskName ->
    tasks.named(taskName) {
        inputs.files(fileTree("lumina-ffi-ios/Sources") { include("*.swift", "*.h") })
    }
}
listOf("podBuildLuminaFfiIosSimulator", "podBuildLuminaFfiIos").forEach { taskName ->
    tasks.named(taskName) {
        inputs.file("lumina-ffi-ios/LuminaFfi.podspec")
        inputs.files(
            fileTree("lumina-ffi-ios") {
                include("Sources/*.swift", "Sources/*.h", "Sources/*.modulemap", "LuminaRustFFI.xcframework/**/*.a")
            },
        )
    }
}

abstract class WriteNativeAcceptanceClasspath : DefaultTask() {
    @get:Classpath
    abstract val runtimeClasspath: ConfigurableFileCollection

    @get:OutputFile
    abstract val destination: RegularFileProperty

    @TaskAction
    fun writeClasspath() {
        destination.get().asFile.apply {
            parentFile.mkdirs()
            writeText(runtimeClasspath.asPath)
        }
    }
}

tasks.register<WriteNativeAcceptanceClasspath>("writeNativeAcceptanceClasspath") {
    group = "verification"
    description = "Export the JUnit runtime for long native acceptance runs outside Gradle"
    dependsOn("desktopTestClasses")
    val target = kotlin.targets.getByName("desktop")
    runtimeClasspath.from(target.compilations.getByName("main").output.allOutputs)
    runtimeClasspath.from(target.compilations.getByName("test").output.allOutputs)
    runtimeClasspath.from(target.compilations.getByName("test").runtimeDependencyFiles)
    destination.set(layout.buildDirectory.file("native-acceptance-classpath.txt"))
}
