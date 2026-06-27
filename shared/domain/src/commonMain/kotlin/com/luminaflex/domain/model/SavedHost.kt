package com.luminaflex.domain.model

import kotlinx.serialization.Serializable

/**
 * A persistent address-book entry for a remote computer/device.
 *
 * Unlike [RemoteHost] (the live discovery registry), [SavedHost] is the user's curated
 * address book: it survives restarts, carries free-form [notes], an optional accent
 * [colorHex] / [iconEmoji], and the [lastConnected] timestamp. [hostId] is the stable
 * device identifier the entry points at (the same id used to open a session); [id] is the
 * address-book row key. By convention an entry is keyed one-per-device, so [id] defaults to
 * [hostId] when the caller does not supply its own.
 */
@Serializable
data class SavedHost(
    val id: String,
    val hostId: String,
    val displayName: String,
    val platform: Platform = Platform.WEB,
    val lastConnected: String? = null,
    val notes: String = "",
    /** Accent color as a `#RRGGBB` hex string; null = derive from [platform]. */
    val colorHex: String? = null,
    /** Optional emoji/label glyph; null = derive from [platform]. */
    val iconEmoji: String? = null,
)
