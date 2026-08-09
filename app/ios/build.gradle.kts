plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.koin.compiler)
}

koinCompiler {
    strictSafety = true
}

kotlin {
    applyDefaultHierarchyTemplate()

    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            implementation(project(":shared:eventlog"))
            implementation(project(":shared:ui"))
            implementation(project(":shared:engine"))
            implementation(project(":shared:domain"))
            implementation(project(":shared:connectivity"))
            implementation(project(":shared:plugins"))
            implementation(libs.koin.core)
            implementation(libs.koin.annotations)
        }
    }
}
