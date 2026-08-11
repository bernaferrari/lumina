plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sqldelight)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.koin.compiler)
}

kotlin {
    applyDefaultHierarchyTemplate()
    jvmToolchain(17)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "com.luminaflex.domain"
        compileSdk =
            libs.versions.android.compileSdk
                .get()
                .toInt()
        minSdk =
            libs.versions.android.minSdk
                .get()
                .toInt()
        withHostTest {}
    }

    jvm("desktop")

    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        val jvmShared = create("jvmShared") {
            dependsOn(commonMain.get())
        }
        val androidMain = getByName("androidMain") {
            dependsOn(jvmShared)
        }
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.koin.core)
            implementation(libs.koin.annotations)
            implementation(libs.orbit.core)
            implementation(libs.okio)
            implementation(libs.sqldelight.runtime)
            implementation(libs.sqldelight.coroutines)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
        androidMain.dependencies {
            implementation(libs.sqldelight.android)
        }
        getByName("desktopMain") {
            dependsOn(jvmShared)
            dependencies {
                implementation(libs.sqldelight.jvm)
            }
        }
        iosMain.dependencies {
            implementation(libs.sqldelight.native)
        }
    }
}

koinCompiler {
    strictSafety = true
}

sqldelight {
    databases {
        create("LuminaDatabase") {
            packageName.set("com.luminaflex.domain.db")
        }
    }
}
