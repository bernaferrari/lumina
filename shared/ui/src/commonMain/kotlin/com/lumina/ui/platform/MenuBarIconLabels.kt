package com.lumina.ui.platform

import org.jetbrains.compose.resources.StringResource

expect val supportsMenuBarIconSetting: Boolean

/** Settings label for the optional menu bar / tray icon toggle. Shown only where [supportsMenuBarIconSetting]. */
expect fun menuBarIconSettingTitle(): StringResource

expect fun menuBarIconSettingDescription(): StringResource

/** Shown only where [supportsHideDockWhenBackgrounded]. */
expect fun hideDockWhenBackgroundedDescription(): StringResource

expect val supportsHideDockWhenBackgrounded: Boolean
