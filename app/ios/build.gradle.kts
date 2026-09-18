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

    listOf(
        iosArm64(),
        iosSimulatorArm64(),
    ).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "LuminaFlex"
            isStatic = true
            binaryOption("bundleId", "com.luminaflex.ios")
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project.dependencies.project(":shared:eventlog"))
            implementation(project.dependencies.project(":shared:ui"))
            implementation(project.dependencies.project(":shared:engine"))
            implementation(project.dependencies.project(":shared:domain"))
            implementation(project.dependencies.project(":shared:connectivity"))
            implementation(project.dependencies.project(":shared:plugins"))
            implementation(libs.koin.core)
            implementation(libs.koin.annotations)
        }
    }
}
