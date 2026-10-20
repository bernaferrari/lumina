package com.lumina.ui.testing

import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString

/**
 * A string resource as the UI shows it in the test's locale. UI tests find nodes by the
 * resource the screen uses rather than by English, so rewording copy never breaks them.
 */
fun l10n(resource: StringResource, vararg args: Any): String =
    runBlocking { if (args.isEmpty()) getString(resource) else getString(resource, *args) }

/** A plural resource as the UI shows it for [count]; see [l10n]. */
fun l10n(resource: PluralStringResource, count: Int, vararg args: Any): String = runBlocking { getPluralString(resource, count, *args) }
