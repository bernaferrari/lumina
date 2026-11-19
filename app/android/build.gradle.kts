import java.security.CodeSigner
import java.util.jar.JarFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.koin.compiler)
}

koinCompiler {
    strictSafety = true
}

/**
 * Release signing comes from Gradle properties (`-Plumina.android.signing.storeFile=...`, or
 * ~/.gradle/gradle.properties) or the matching LUMINA_ANDROID_* environment variables. Nothing
 * secret lives in the repository. Without a keystore the release APK is left unsigned, unless
 * `lumina.android.signing.debugFallback=true` asks for debug signing to install an R8 build locally.
 */
fun releaseSigning(property: String, environment: String): String? =
    providers.gradleProperty("lumina.android.signing.$property").orNull?.takeIf { it.isNotBlank() }
        ?: providers.environmentVariable(environment).orNull?.takeIf { it.isNotBlank() }

val releaseKeystore = releaseSigning("storeFile", "LUMINA_ANDROID_KEYSTORE")
val releaseDebugFallback =
    providers.gradleProperty("lumina.android.signing.debugFallback").orNull.toBoolean()

android {
    namespace = "com.lumina.android"
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.lumina.app"
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        targetSdk =
            libs.versions.android.targetSdk
                .get()
                .toInt()
        versionCode =
            providers.gradleProperty("lumina.versionCode")
                .get()
                .toInt()
        versionName =
            providers.gradleProperty("lumina.version")
                .get()
                .removeSuffix("-SNAPSHOT")
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword =
                    requireNotNull(releaseSigning("storePassword", "LUMINA_ANDROID_KEYSTORE_PASSWORD")) {
                        "Set lumina.android.signing.storePassword or LUMINA_ANDROID_KEYSTORE_PASSWORD"
                    }
                keyAlias =
                    requireNotNull(releaseSigning("keyAlias", "LUMINA_ANDROID_KEY_ALIAS")) {
                        "Set lumina.android.signing.keyAlias or LUMINA_ANDROID_KEY_ALIAS"
                    }
                keyPassword =
                    requireNotNull(releaseSigning("keyPassword", "LUMINA_ANDROID_KEY_PASSWORD")) {
                        "Set lumina.android.signing.keyPassword or LUMINA_ANDROID_KEY_PASSWORD"
                    }
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig =
                when {
                    releaseKeystore != null -> signingConfigs.getByName("release")
                    releaseDebugFallback -> signingConfigs.getByName("debug")
                    else -> null
                }
        }
        // Store screenshots (store-listing/capture.tour.mjs): the real app with sample saved
        // computers seeded on first start (src/storeCapture). Its own application ID; never released.
        create("storeCapture") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".storecapture"
            versionNameSuffix = "-storecapture"
            matchingFallbacks += "debug"
        }
    }

    buildFeatures {
        compose = true
    }

    lint {
        // Errors fail the build; warnings are reported without a baseline so new ones stay visible.
        abortOnError = true
        checkReleaseBuilds = true
        warningsAsErrors = false
    }

    testOptions {
        unitTests.all { it.useJUnit() }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    kotlin {
        jvmToolchain(17)
    }
}

dependencies {
    implementation(project.dependencies.project(":shared:eventlog"))
    implementation(project.dependencies.project(":shared:ui"))
    implementation(project.dependencies.project(":shared:engine"))
    implementation(project.dependencies.project(":shared:domain"))
    implementation(project.dependencies.project(":shared:connectivity"))
    implementation(project.dependencies.project(":shared:plugins"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.koin.android)
    implementation(libs.koin.annotations)
    implementation(libs.koin.compose)

    "storeCaptureImplementation"(libs.kotlinx.coroutines.core)

    testImplementation(libs.kotlin.test.junit)
}

/**
 * The app refuses to connect when its native runtime (liblumina_ffi.so) was built from another
 * source revision than the Kotlin code ("The native runtime is from a different source
 * revision"). Catch that here, at build time, instead of on the first connection: every bundled
 * ABI must carry the identity stamp this checkout expects. Rebuild the libraries with
 * `MOBILE_SCOPE=android ./scripts/build-rust-mobile.sh release`, or pass
 * `-Plumina.android.allowStaleNative=true` for UI-only work (the build then only warns).
 */
abstract class VerifyAndroidNativeIdentity : DefaultTask() {
    @get:Input abstract val sourceRevision: Property<String>

    @get:Input abstract val buildId: Property<String>

    @get:Input abstract val abiId: Property<String>

    @get:Input abstract val allowStale: Property<Boolean>

    @get:Internal abstract val jniRoot: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val libraries: FileCollection get() = jniRoot.asFileTree.matching { include("*/liblumina_ffi.so") }

    @TaskAction
    fun verify() {
        val expected = "${sourceRevision.get()}|${buildId.get()}|${abiId.get()}"
        val stamp = Regex("lumina-native-identity/v1\\|([^|\\u0000]+)\\|([^|\\u0000]+)\\|([^|\\u0000]+)\\u0000")
        val problems = listOf("arm64-v8a", "x86_64").mapNotNull { abi ->
            val library = jniRoot.file("$abi/liblumina_ffi.so").get().asFile
            if (!library.isFile) return@mapNotNull "$abi: liblumina_ffi.so is missing"
            val found = stamp.findAll(String(library.readBytes(), Charsets.ISO_8859_1))
                .map { it.groupValues.drop(1).joinToString("|") }.toSet()
            when {
                found == setOf(expected) -> null
                found.isEmpty() -> "$abi: liblumina_ffi.so has no runtime identity stamp"
                else -> "$abi: liblumina_ffi.so was built from ${found.joinToString()}"
            }
        }
        if (problems.isEmpty()) return
        val message = buildString {
            appendLine("The bundled Android native runtime does not match this checkout ($expected).")
            problems.forEach { appendLine("  - $it") }
            appendLine("The app would refuse to connect. Rebuild it with:")
            appendLine("  MOBILE_SCOPE=android ./scripts/build-rust-mobile.sh release")
            append("or pass -Plumina.android.allowStaleNative=true for UI-only work.")
        }
        if (allowStale.get()) logger.warn("w: $message") else throw GradleException(message)
    }
}

val verifyNativeIdentity = tasks.register<VerifyAndroidNativeIdentity>("verifyNativeIdentity") {
    group = "verification"
    description = "Checks that the bundled liblumina_ffi.so was built from this source revision"
    val gitRevision = providers.exec {
        commandLine(
            if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) "python" else "python3",
            rootProject.file("scripts/native-source-identity.py").absolutePath,
            rootProject.projectDir.absolutePath,
        )
    }.standardOutput.asText.map { it.trim() }
    sourceRevision.set(providers.environmentVariable("LUMINA_SOURCE_REVISION").orElse(gitRevision))
    buildId.set(
        providers.environmentVariable("LUMINA_BUILD_ID")
            .orElse(providers.gradleProperty("lumina.version"))
            .map { it.removeSuffix("-SNAPSHOT") },
    )
    abiId.set(providers.environmentVariable("LUMINA_ABI_ID").orElse(providers.gradleProperty("lumina.nativeAbi")))
    allowStale.set(providers.gradleProperty("lumina.android.allowStaleNative").map { it.toBoolean() }.orElse(false))
    jniRoot.set(rootProject.layout.projectDirectory.dir("shared/engine/src/androidMain/jniLibs"))
}

tasks.named("preBuild") { dependsOn(verifyNativeIdentity) }

/** Loads every payload entry so JarFile validates the signed bundle bytes. */
abstract class VerifyPlayBundle : DefaultTask() {
    @get:InputDirectory
    abstract val bundleDirectory: DirectoryProperty

    @get:Input
    abstract val configuredReleaseSigning: Property<Boolean>

    @TaskAction
    fun verify() {
        check(configuredReleaseSigning.get()) { "Configure the Play upload key through the release signing settings." }
        val bundle = bundleDirectory.get().asFile.listFiles { file -> file.extension == "aab" }
            ?.singleOrNull() ?: throw GradleException("Expected one Android release bundle.")
        JarFile(bundle, true).use { signed ->
            val required = setOf(
                "BundleConfig.pb",
                "base/manifest/AndroidManifest.xml",
                "base/lib/arm64-v8a/liblumina_ffi.so",
                "base/lib/x86_64/liblumina_ffi.so",
            )
            val buffer = ByteArray(64 * 1024)
            val payload = signed.entries().asSequence().filter { !it.isDirectory && !it.name.startsWith("META-INF/") }
            val seen = mutableSetOf<String>()
            var signer: CodeSigner? = null
            for (entry in payload) {
                if (!seen.add(entry.name)) throw GradleException("Duplicate AAB entry: ${entry.name}")
                signed.getInputStream(entry).use { input ->
                    while (input.read(buffer) != -1) {
                        // Reading to EOF triggers verification for this entry.
                    }
                }
                val entrySigner = entry.codeSigners?.singleOrNull()
                    ?: throw GradleException("Release bundle entry is unsigned: ${entry.name}")
                if (signer != null && signer != entrySigner) {
                    throw GradleException("The release bundle has more than one signing identity.")
                }
                signer = entrySigner
            }
            val missing = required - seen
            if (missing.isNotEmpty()) throw GradleException("Release bundle is missing: ${missing.joinToString()}")
        }
        logger.lifecycle("Verified the Play release bundle signature and native ABIs: ${bundle.name}")
    }
}

tasks.register<VerifyPlayBundle>("verifyPlayBundle") {
    group = "verification"
    description = "Build a release AAB and verify the payload signatures and native libraries"
    configuredReleaseSigning.set(releaseKeystore != null)
    bundleDirectory.set(layout.buildDirectory.dir("outputs/bundle/release"))
    dependsOn("bundleRelease")
}
