package com.lumina.ui.l10n

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Keeps user-visible copy in Compose string resources. Scans shared/ui's main sources for
 * English handed straight to the places users read it: `Text("…")`, `contentDescription = "…"`,
 * `label = "…"`, `title = "…"` and the other copy parameters below. Each hit must move to
 * `composeResources/values` (see `com.lumina.ui.text.UiText`), or, when it truly is not copy
 * (a brand name, a value shown verbatim), be added to [ALLOWED] with a reason.
 */
class HardCodedCopyGuardTest {
    @Test
    fun noHardCodedCopyInUiSources() {
        val roots = SOURCE_SETS.map { File(MODULE, "src/$it/kotlin") }.filter(File::isDirectory)
        assertTrue(roots.isNotEmpty(), "No shared/ui sources under ${MODULE.absolutePath}")
        val hits = roots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file -> scan(file, root.parentFile.parentFile) }
        }
        val unexpected = hits.filterNot { it.key in ALLOWED }
        if (unexpected.isNotEmpty()) {
            fail(
                "Hard-coded user-visible copy; move it to composeResources/values or allowlist it with a reason:\n" +
                    unexpected.joinToString("\n") { "  ${it.location}: ${it.snippet}" },
            )
        }
        val stale = ALLOWED - hits.map { it.key }.toSet()
        assertTrue(stale.isEmpty(), "Allowlist entries that no longer match anything (remove them): $stale")
    }

    @Test
    fun theGuardCatchesEachCopyShape() {
        val samples = listOf(
            """Text("Connect")""",
            """Text(text = "Saved computers", style = x)""",
            """Icon(icon, contentDescription = "Back")""",
            """OutlinedTextField(value, {}, label = "Display name")""",
            """Dialog(title = "Remove computer?")""",
            """Text("${'$'}count windows")""",
        )
        for (sample in samples) assertTrue(copyLiterals(sample).isNotEmpty(), "Missed: $sample")
        val fine = listOf(
            """Text(host.displayName)""",
            """Text("·")""",
            """Text("${'$'}{width}×${'$'}height")""",
            """animateFloatAsState(1f, label = "dock alpha")""",
            "Crossfade(\n    target,\n    label = \"Session panel entry\",",
            "AnimatedContent(\n    targetState = dock,\n" + "    transitionSpec = { fadeIn(tween(1)) },\n".repeat(14) +
                "    label = \"phone dock\",",
            """Text(stringResource(Res.string.connect))""",
            """// Text("Connect") in a comment""",
        )
        for (sample in fine) assertTrue(copyLiterals(sample).isEmpty(), "False alarm: $sample")
    }

    private data class Hit(val key: String, val location: String, val snippet: String)

    private fun scan(file: File, srcDir: File): List<Hit> {
        val relative = file.relativeTo(srcDir).invariantSeparatorsPath
        val lines = file.readLines()
        return lines.flatMapIndexed { index, line ->
            // An animation's `label = "…"` often sits well below the call that owns it, after a
            // long `transitionSpec`; look far enough back to find the enclosing call.
            val call = lines.subList(maxOf(0, index - 40), index + 1).joinToString("\n")
            copyLiterals(line, call).map { literal -> Hit("$relative: $literal", "$relative:${index + 1}", line.trim()) }
        }
    }

    private companion object {
        val MODULE = File(System.getProperty("user.dir"))
        val SOURCE_SETS = listOf("commonMain", "desktopMain", "androidMain", "iosMain")

        /** Parameters whose string is shown to the user as it is. */
        private val COPY_PARAMS = listOf(
            "contentDescription", "label", "title", "subtitle", "placeholder", "supportingText", "confirmLabel",
            "dismissLabel", "description", "onClickLabel", "actionLabel", "text", "message", "hint", "body", "headline",
        ).joinToString("|")
        private val COPY = Regex("""(?:\bText\(\s*|\b(?:$COPY_PARAMS)\s*=\s*)"((?:[^"\\]|\\.)*)"""")

        /** Calls whose `label` names an animation for tooling, never shown in the UI. */
        private val DEBUG_LABEL = Regex(
            """\b(?:animate\w*AsState|animate\w*|Crossfade|AnimatedContent|AnimatedVisibility|updateTransition|""" +
                """rememberInfiniteTransition|animateValue|animateColor|animateFloat|Animatable)\b""",
        )

        /** Two or more letters outside string templates: words, not separators or interpolated values. */
        private fun hasWords(literal: String): Boolean {
            val outsideTemplates = literal.replace(Regex("""\$\{[^}]*}|\$\w+"""), " ")
            return Regex("""\p{L}{2,}""").containsMatchIn(outsideTemplates)
        }

        /**
         * The name of the call whose argument list holds [literal] on the last line of [context]:
         * walk back from the literal to the first unmatched `(` and take the name before it.
         */
        private fun enclosingCall(context: String, line: String, literal: String): String {
            val before = context.removeSuffix(line) + line.substring(0, maxOf(0, line.indexOf(literal)))
            val code = before.lines().joinToString("\n") { it.substringBefore("//") }
            var depth = 0
            for (i in code.indices.reversed()) {
                when (code[i]) {
                    ')' -> depth++
                    '(' -> if (depth == 0) {
                        return Regex("""([A-Za-z_]\w*)\s*$""").find(code.substring(0, i))?.groupValues?.get(1).orEmpty()
                    } else {
                        depth--
                    }
                }
            }
            return ""
        }

        fun copyLiterals(line: String, context: String = line): List<String> {
            val code = line.substringBefore("//").trim()
            if (code.startsWith("*") || code.startsWith("/*")) return emptyList()
            return COPY.findAll(code).mapNotNull { match ->
                val literal = match.groupValues[1]
                when {
                    !hasWords(literal) -> null
                    match.value.startsWith("label") && DEBUG_LABEL.matches(enclosingCall(context, line, match.value)) -> null
                    // `label = "statusDot"` / `"workspace-number"`: an id for tooling, not a sentence.
                    match.value.startsWith("label") && literal.matches(Regex("[a-z][A-Za-z0-9-]*")) -> null
                    else -> literal
                }
            }.toList()
        }

        /**
         * Reviewed exceptions: `"<path under src>: <literal>"`. Keep this short; each needs a reason.
         */
        val ALLOWED: Set<String> = setOf()
    }
}
