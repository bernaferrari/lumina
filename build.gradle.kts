plugins {
    alias(libs.plugins.version.catalog.update)
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.sqldelight) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.koin.compiler) apply false
    alias(libs.plugins.ktlint)
}

subprojects {
    apply(plugin = "org.jlleitschuh.gradle.ktlint")
    extensions.configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
        filter {
            exclude("**/generated/**")
            exclude("**/build/generated/**")
            exclude("build/generated/**")
            exclude("**/lumina_ffi.kt")
            exclude { treeElement ->
                val path = treeElement.file.invariantSeparatorsPath
                "/generated/" in path || "/build/" in path
            }
        }
    }
    tasks.withType<org.jlleitschuh.gradle.ktlint.tasks.BaseKtLintCheckTask>().configureEach {
        exclude("**/lumina_ffi.kt")
        exclude { treeElement ->
            val path = treeElement.file.invariantSeparatorsPath
            "/generated/" in path || "/build/" in path
        }
    }
}

tasks.named("ktlintCheck") {
    dependsOn(project.subprojects.map { "${it.path}:ktlintCheck" })
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}

versionCatalogUpdate {
    keep {
        keepUnusedVersions.set(true)
    }
    versionSelector(nl.littlerobots.vcu.plugin.resolver.VersionSelectors.STABLE)
}
