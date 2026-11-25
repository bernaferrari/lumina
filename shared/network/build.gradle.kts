plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    applyDefaultHierarchyTemplate()
    jvmToolchain(17)

    android {
        namespace = "com.lumina.network"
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
        androidMain {
            dependsOn(jvmShared)
        }
        getByName("desktopMain") {
            dependsOn(jvmShared)
        }
        commonMain.dependencies {
            implementation(project.dependencies.project(":shared:domain"))
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
    }
}
