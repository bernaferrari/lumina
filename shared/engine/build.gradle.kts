plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.koin.compiler)
    kotlin("native.cocoapods")
}

val iosDeploymentTarget = providers.gradleProperty("lumina.ios.deploymentTarget").get()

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
    named("jvmShared") {
        kotlin.srcDir("generated/uniffi/uniffi/lumina_ffi")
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
