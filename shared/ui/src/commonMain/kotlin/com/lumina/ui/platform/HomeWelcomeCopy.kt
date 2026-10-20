package com.lumina.ui.platform

import org.jetbrains.compose.resources.StringResource

/** What this device calls sharing itself: "Share this computer" on desktops, "Share this device" on Android. */
expect fun shareThisDeviceLabel(): StringResource

/**
 * Whether Home offers to share this device. iOS can only capture Lumina's own screen
 * (no Broadcast Upload Extension yet) and can't be controlled, so it offers nothing.
 */
expect val hostSharingAvailable: Boolean

/** Phones on Android reach Add with the thumb: a floating button at the bottom, not one up by the heading. */
expect val floatingAddOnCompact: Boolean
