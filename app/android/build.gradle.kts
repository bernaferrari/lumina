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
    compileSdk =
        libs.versions.android.compileSdk
            .get()
            .toInt()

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
        // Store screenshots (store-listing/capture-emulator.py): the real app with sample saved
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
