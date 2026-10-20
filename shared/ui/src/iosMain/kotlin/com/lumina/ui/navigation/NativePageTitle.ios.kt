package com.lumina.ui.navigation

import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString

/**
 * [luminaPageTitle] in the app's language, for the system bar. Swift asks synchronously
 * while it builds the page; reading a bundled string does not touch the main thread.
 */
fun luminaPageTitleText(route: Any): String = runBlocking { getString(luminaPageTitle(route)) }
