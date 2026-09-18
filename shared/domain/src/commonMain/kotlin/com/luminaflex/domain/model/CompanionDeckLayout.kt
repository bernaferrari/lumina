package com.luminaflex.domain.model

/**
 * The small, deliberately finite set of layouts supported by the companion
 * deck. The persisted value is the stable [id], not the enum name, so labels
 * can change without invalidating saved host preferences.
 */
enum class CompanionDeckLayout(
    val id: String,
    val label: String,
    val requestedColumns: Int?,
) {
    AUTO("auto", "Automatic", null),
    ONE_COLUMN("one_column", "1 column", 1),
    TWO_COLUMNS("two_columns", "2 columns", 2),
    THREE_COLUMNS("three_columns", "3 columns", 3),
    ;

    companion object {
        val choices: List<CompanionDeckLayout> = entries.toList()

        /** Unknown, malformed, or future values fail closed to the safe default. */
        fun fromId(id: String?): CompanionDeckLayout =
            entries.firstOrNull { it.id == id?.trim() } ?: AUTO
    }
}

fun ViewerSettings.companionDeckLayout(hostId: String): CompanionDeckLayout =
    if (hostId.isBlank()) CompanionDeckLayout.AUTO else CompanionDeckLayout.fromId(companionDeckLayouts[hostId])

fun ViewerSettings.setCompanionDeckLayout(hostId: String, layout: CompanionDeckLayout): ViewerSettings {
    if (hostId.isBlank()) return this
    return copy(companionDeckLayouts = companionDeckLayouts + (hostId to layout.id))
}
