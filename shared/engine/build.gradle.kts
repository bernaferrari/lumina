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
    commandLine("git", "-C", rootProject.projectDir.absolutePath, "rev-parse", "HEAD")
}.standardOutput.asText.map { it.trim().ifEmpty { "source-unknown" } }.orElse("source-unknown")
val generatedRuntimeIdentityDir = layout.buildDirectory.dir("generated/lumina-runtime-identity/commonMain")
val runtimeIdentitySourceRevision = providers.environmentVariable("LUMINA_SOURCE_REVISION")
    .orElse(checkoutSourceRevision)
val runtimeIdentityBuildId = providers.gradleProperty("lumina.version")
    .map { it.removeSuffix("-SNAPSHOT") }
    .orElse("source-build")
val runtimeIdentityAbiId = providers.environmentVariable("LUMINA_ABI_ID").orElse("uniffi-0.31")

fun String.asKotlinStringLiteral(): String =
    replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r")

val runtimeIdentitySourceRevisionLiteral = runtimeIdentitySourceRevision.map { it.asKotlinStringLiteral() }
val runtimeIdentityBuildIdLiteral = runtimeIdentityBuildId.map { it.asKotlinStringLiteral() }
val runtimeIdentityAbiIdLiteral = runtimeIdentityAbiId.map { it.asKotlinStringLiteral() }

val generateRuntimeIdentity = tasks.register<Sync>("generateRuntimeIdentity") {
    group = "build"
    description = "Generate app-side identity metadata paired with the native runtime build"
    from(layout.projectDirectory.file("runtime-identity/GeneratedRuntimeIdentity.kt.in")) {
        rename { "GeneratedRuntimeIdentity.kt" }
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

kotlin {
    applyDefaultHierarchyTemplate()
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "com.luminaflex.engine"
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

    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().configureEach {
        compilations.getByName("main") {
            cinterops {
                create("luminaFfi") {
                    defFile(project.file("src/nativeInterop/cinterop/lumina_ffi.def"))
                    val frameworkSubdir =
                        when (name) {
                            "ios_arm64" -> "Debug-iphoneos"
                            else -> "Debug-iphonesimulator"
                        }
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
        summary = "LuminaFlex Rust engine bindings"
        homepage = "https://github.com/bernaferrari/luminaflex"
        version = "0.1.0"
        ios.deploymentTarget = iosDeploymentTarget
        pod("LuminaFfi") {
            version = "0.1.0"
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
        }
        val jvmShared = create("jvmShared") {
            dependsOn(commonMain.get())
            dependencies {
                compileOnly(libs.jna)
                implementation(libs.okio)
            }
        }
        androidMain {
            dependsOn(jvmShared)
            dependencies {
                implementation("net.java.dev.jna:jna:${libs.versions.jna.get()}@aar")
                implementation(libs.androidx.core.ktx)
                implementation(libs.ktor.client.okhttp)
                implementation(libs.ktor.client.cio)
            }
        }
        getByName("desktopMain") {
            dependsOn(jvmShared)
            dependencies {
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
        kotlin.srcDir(generatedRuntimeIdentityDir)
    }
    named("jvmShared") {
        kotlin.srcDir("generated/uniffi/uniffi/lumina_ffi")
    }
}

tasks.matching { it.name.startsWith("compile") && it.name.contains("Kotlin") }.configureEach {
    dependsOn(generateRuntimeIdentity)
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

// CocoaPods otherwise misses newly added Swift files until a manual pod install.
tasks.named("podInstallSyntheticIos") {
    inputs.property("nativeSourceNames", provider {
        fileTree("lumina-ffi-ios/Sources") { include("*.swift", "*.h") }
            .files.map { it.name }.sorted().joinToString(";")
    })
}
// Public Swift selectors are part of Kotlin/Native's input, not just link output.
listOf("cinteropLuminaFfiIosSimulatorArm64", "cinteropLuminaFfiIosArm64").forEach { taskName ->
    tasks.named(taskName) {
        inputs.files(fileTree("lumina-ffi-ios/Sources") { include("*.swift", "*.h") })
    }
}
listOf("podBuildLuminaFfiIosSimulator", "podBuildLuminaFfiIos").forEach { taskName ->
    tasks.named(taskName) {
        inputs.files(fileTree("lumina-ffi-ios") {
            include("Sources/*.swift", "Sources/*.h", "Sources/*.modulemap", "LuminaRustFFI.xcframework/**/*.a")
        })
    }
}
