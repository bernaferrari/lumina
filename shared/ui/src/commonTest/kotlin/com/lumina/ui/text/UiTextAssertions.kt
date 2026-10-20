package com.lumina.ui.text

import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * A stable, locale-free description of a [UiText] for assertions: the resource
 * key and its arguments, or the verbatim text. Tests compare what a view model
 * MEANS (which message, with which values), never the English wording, so
 * rewording a string resource cannot break them.
 */
fun UiText?.describe(): String = when (this) {
    null -> "null"
    is UiText.Resource -> "${id.key}(${args.joinToString { it.describeArg() }})"
    is UiText.Plural -> "${id.key}[$count](${args.joinToString { it.describeArg() }})"
    is UiText.Verbatim -> text
}

private fun Any?.describeArg(): String = if (this is UiText) describe() else toString()

/** Asserts that [actual] is the string resource [expected] with [args] (compared by their text form). */
fun assertText(expected: StringResource, actual: UiText?, vararg args: Any?, message: String? = null) {
    if (actual !is UiText.Resource) fail("${message?.let { "$it: " }.orEmpty()}expected ${expected.key} but was ${actual.describe()}")
    assertEquals(UiText.Resource(expected, args.map { it ?: "null" }).describe(), actual.describe(), message)
}

/** Asserts that [actual] is the quantity string [expected] for [count] with [args]. */
fun assertPlural(expected: PluralStringResource, count: Int, actual: UiText?, vararg args: Any?) {
    assertEquals(UiText.Plural(expected, count, args.map { it ?: "null" }).describe(), actual.describe())
}

/** True when [this] is the string resource [expected], whatever its arguments. */
fun UiText?.isText(expected: StringResource): Boolean = this is UiText.Resource && id == expected

/** True when [this] is [expected] or carries it as one of its arguments (a wrapped reason). */
fun UiText?.mentions(expected: StringResource): Boolean = when (this) {
    is UiText.Resource -> id == expected || args.any { (it as? UiText).mentions(expected) }
    is UiText.Plural -> args.any { (it as? UiText).mentions(expected) }
    else -> false
}
