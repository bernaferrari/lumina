import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.koin.compiler)
}

kotlin {
    jvm("desktop")

    sourceSets {
        val desktopMain by getting {
            dependencies {
                // Full module graph — required so Koin compiler can resolve cross-module DSL hints.
                implementation(project(":app:eventlog"))
                implementation(project(":shared:ui"))
                implementation(project(":shared:engine"))
                implementation(project(":shared:domain"))
                implementation(project(":shared:connectivity"))
                implementation(project(":shared:plugins"))
                implementation(compose.desktop.currentOs)
                implementation(libs.koin.core)
                implementation(libs.koin.annotations)
            }
        }
    }
}

koinCompiler {
    userLogs = true
    strictSafety = true
}

compose.desktop {
    application {
        mainClass = "com.luminaflex.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "LuminaFlex"
            packageVersion = "1.0.0"
            description = "LuminaFlex Remote Desktop"
            vendor = "LuminaFlex"
        }
    }
}