package com.luminaflex.ui.platform

expect val supportsMenuBarIconSetting: Boolean

/** Settings label for the optional menu bar / tray icon toggle. */
expect fun menuBarIconSettingTitle(): String

expect fun menuBarIconSettingDescription(): String

expect fun hideDockWhenBackgroundedDescription(): String

expect val supportsHideDockWhenBackgrounded: Boolean
