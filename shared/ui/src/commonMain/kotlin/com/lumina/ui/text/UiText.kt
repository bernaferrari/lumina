package com.lumina.ui.text

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

/**
 * User-visible text as data. View models and policies emit these instead of
 * English strings; the UI resolves them against the current locale. Arguments
 * may themselves be [UiText] (resolved first), so a sentence never has to be
 * assembled by concatenating translated fragments.
 */
@Immutable
sealed interface UiText {
    /** Lumina's own copy: a string resource and its positional arguments. */
    data class Resource(val id: StringResource, val args: List<Any> = emptyList()) : UiText

    /** A quantity string chosen by [count]; [args] fill its placeholders. */
    data class Plural(val id: PluralStringResource, val count: Int, val args: List<Any> = emptyList()) : UiText

    /**
     * Text that is not Lumina's copy and must not be translated: a computer's
     * name, a file name, a path, or a message the remote computer itself sent.
     */
    data class Verbatim(val text: String) : UiText
}

/** Shorthand for [UiText.Resource]. */
fun uiText(id: StringResource, vararg args: Any): UiText = UiText.Resource(id, args.toList())

/** Shorthand for [UiText.Plural]. */
fun uiPlural(id: PluralStringResource, count: Int, vararg args: Any): UiText = UiText.Plural(id, count, args.toList())

/** Shorthand for [UiText.Verbatim]. */
fun verbatim(text: String): UiText = UiText.Verbatim(text)

/** Resolves this text in composition. */
@Composable
fun UiText.asString(): String = when (this) {
    is UiText.Resource -> stringResource(id, *args.map { it.resolvedArg() }.toTypedArray())
    is UiText.Plural -> pluralStringResource(id, count, *args.map { it.resolvedArg() }.toTypedArray())
    is UiText.Verbatim -> text
}

/** Resolves this text outside composition (side effects, notifications, accessibility announcements). */
suspend fun UiText.resolve(): String = when (this) {
    is UiText.Resource -> getString(id, *args.map { it.resolvedArgAsync() }.toTypedArray())
    is UiText.Plural -> getPluralString(id, count, *args.map { it.resolvedArgAsync() }.toTypedArray())
    is UiText.Verbatim -> text
}

@Composable
private fun Any.resolvedArg(): Any = if (this is UiText) asString() else this

private suspend fun Any.resolvedArgAsync(): Any = if (this is UiText) resolve() else this

private val PositionalArgument = Regex("""%(\d+)\$[ds]""")

/**
 * Fills the positional `%1$s` / `%1$d` placeholders of an already resolved
 * resource string — the same substitution Compose resources perform. For copy
 * resolved once in composition and formatted later (in click handlers,
 * semantics blocks or other non-composable lambdas).
 */
fun String.fill(vararg args: Any?): String = PositionalArgument.replace(this) { match ->
    args[match.groupValues[1].toInt() - 1].toString()
}
