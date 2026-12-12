package com.lumina.ui.theme

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Keeps the UI on its tokens. Each rule names the token to use instead, so a failure is a
 * one-line fix: corners come from [LuminaCorners], type from the theme's roles, icon sizes
 * from [LuminaIconSize], and every string resource is used and written for people.
 */
class DesignTokenGuardTest {
    private val sources: List<File> = listOf("commonMain", "androidMain", "iosMain", "desktopMain", "jvmShared")
        .map { File("src/$it/kotlin") }
        .filter { it.isDirectory }
        .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
        .filterNot { it.invariantSeparatorsPath.contains("/com/lumina/ui/theme/") }

    private fun violations(pattern: Regex): List<String> = sources.flatMap { file ->
        file.readLines().mapIndexedNotNull { index, line ->
            if (pattern.containsMatchIn(line)) "${file.path}:${index + 1}: ${line.trim()}" else null
        }
    }

    private fun assertNone(rule: String, found: List<String>) = assertTrue(found.isEmpty(), "$rule\n" + found.joinToString("\n"))

    @Test
    fun cornersComeFromLuminaCorners() = assertNone(
        "Use LuminaCorners.Control / Pane (or the sheet helpers) instead of a literal radius:",
        violations(Regex("""RoundedCornerShape\(\s*[0-9]+(\.[0-9]+)?\.dp\s*\)""")),
    )

    @Test
    fun textUsesTypeRoles() = assertNone(
        "Pick a MaterialTheme.typography role instead of overriding its fontSize:",
        violations(Regex("""typography\.\w+\.copy\([^)]*fontSize""")),
    )

    @Test
    fun noSystemMonospace() = assertNone(
        "The theme is already JetBrains Mono; FontFamily.Monospace falls back to the system font:",
        violations(Regex("""FontFamily\.Monospace""")),
    )

    @Test
    fun iconSizesComeFromTokens() = assertNone(
        "Size icons with LuminaIconSize (Small 16, Medium 20, Large 24, Hero 28):",
        violations(Regex("""\bIcon\(.*Modifier\.size\([0-9]+\.dp\)""")),
    )

    private val strings: Map<String, String> = File("src/commonMain/composeResources/values")
        .listFiles { f -> f.extension == "xml" }.orEmpty()
        .flatMap { Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL).findAll(it.readText()).toList() }
        .associate { it.groupValues[1] to it.groupValues[2] }

    @Test
    fun everyStringIsUsed() {
        val code = listOf("src", "../../app").map(::File).filter { it.isDirectory }
            .flatMap { root ->
                root.walkTopDown().filter { it.isFile && it.extension == "kt" && "/build/" !in it.invariantSeparatorsPath }.toList()
            }
            .joinToString("\n") { file -> file.readLines().filterNot { it.startsWith("import ") }.joinToString("\n") }
        val identifiers = Regex("""\b[a-z][a-z0-9_]+\b""").findAll(code).map { it.value }.toSet()
        assertNone("Unused string resources (delete them):", strings.keys.filterNot { it in identifiers }.sorted())
    }

    @Test
    fun copyIsWrittenForPeople() = assertNone(
        "User-facing copy uses engineering terms; say what the person can do instead:",
        strings.filterValues {
            Regex(
                """\b(teardown|dispatcher|ledger|advertised|input-owner|re-register|validated)\b""",
                RegexOption.IGNORE_CASE,
            ).containsMatchIn(it)
        }
            .map { (key, value) -> "$key: $value" },
    )
}
