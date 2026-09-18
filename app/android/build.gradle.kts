plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.koin.compiler)
}

koinCompiler {
    strictSafety = true
}

android {
    namespace = "com.luminaflex.android"
    compileSdk =
        libs.versions.android.compileSdk
            .get()
            .toInt()

    defaultConfig {
        applicationId = "com.luminaflex.app"
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        targetSdk = 35
        versionCode =
            providers.gradleProperty("lumina.versionCode")
                .get()
                .toInt()
        versionName =
            providers.gradleProperty("lumina.version")
                .get()
                .removeSuffix("-SNAPSHOT")
    }

    buildFeatures {
        compose = true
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
}
