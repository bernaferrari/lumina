package com.luminaflex.ui.components

/** Host key codes aligned with `input_injection.rs` / web `keyboard.js`. */
data class RemoteSpecialKey(val label: String, val keyCode: Int)

val remoteNavigationKeys = listOf(
    RemoteSpecialKey("Esc", 27),
    RemoteSpecialKey("Tab", 9),
    RemoteSpecialKey("⌫", 8),
    RemoteSpecialKey("↵", 13),
    RemoteSpecialKey("Space", 32),
)

val remoteArrowKeys = listOf(
    RemoteSpecialKey("←", 37),
    RemoteSpecialKey("↑", 38),
    RemoteSpecialKey("→", 39),
    RemoteSpecialKey("↓", 40),
)

val remoteModifierKeys = listOf(
    RemoteSpecialKey("⇧", 16),
    RemoteSpecialKey("⌃", 17),
    RemoteSpecialKey("⌥", 18),
    RemoteSpecialKey("⌘", 91),
)

val remoteFunctionKeys = (1..12).map { index ->
    RemoteSpecialKey("F$index", 111 + index)
}