package com.luminaflex.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class CompanionFavoriteSource { SHORTCUT, MENU }

/** A reference to host metadata, never a saved executable command. */
@Serializable
data class CompanionFavorite(
    val source: CompanionFavoriteSource,
    val id: String,
    val label: String,
) {
    val key: String get() = "${source.name}:$id"
}

fun ViewerSettings.toggleCompanionFavorite(hostId: String, favorite: CompanionFavorite): ViewerSettings {
    if (hostId.isBlank() || favorite.id.isBlank()) return this
    val current = companionFavorites[hostId].orEmpty()
    val next = if (current.any { it.key == favorite.key }) current.filterNot { it.key == favorite.key }
    else current + favorite.copy(label = favorite.label.take(120))
    return copy(companionFavorites = if (next.isEmpty()) companionFavorites - hostId else companionFavorites + (hostId to next))
}
