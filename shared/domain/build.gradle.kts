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
        namespace = "com.lumina.domain"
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
        // Ship the repo's config/default.yaml (the same defaults desktop reads) as an
        // iOS bundle resource; LuminaBundledConfig.ios.kt loads it from NSBundle.mainBundle.
        // The directory holds only default.yaml, so nothing else leaks into the bundle.
        iosMain {
            resources.srcDir("$rootDir/config")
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
            packageName.set("com.lumina.domain.db")
            // Migration workflow: verified .db schema baselines are committed under
            // src/commonMain/sqldelight/com/lumina/domain/db/schemas (generate with
            // :shared:domain:generateCommonMainLuminaDatabaseSchema) and .sqm files go into
            // .../db/migrations. verifyMigrations fails the check task when the migrations do
            // not reproduce the current schema, so the next schema change must ship its .sqm.
            schemaOutputDirectory.set(file("src/commonMain/sqldelight/com/lumina/domain/db/schemas"))
            verifyMigrations.set(true)
        }
    }
}
