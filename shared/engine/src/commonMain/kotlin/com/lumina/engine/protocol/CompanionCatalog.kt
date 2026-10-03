package com.lumina.engine.protocol

internal fun DesktopCompanionAction.acknowledgeCatalogFrom(previous: DesktopCompanionSnapshot?): DesktopCompanionAction = copy(
    knownCatalogRevision = previous?.takeUnless { isStreamPerformanceRequest || it.catalogUnchanged }?.catalogRevision,
)

/** Restore only a catalog explicitly acknowledged by this same request. */
internal fun DesktopCompanionSnapshot.restoreCatalogFrom(previous: DesktopCompanionSnapshot?): DesktopCompanionSnapshot {
    if (!catalogUnchanged) return this
    if (catalogRevision.isNullOrEmpty() || previous?.catalogRevision != catalogRevision || previous.catalogUnchanged) {
        throw FailedProtocolOperation("Desktop details need to be refreshed. Try again.")
    }
    return copy(
        theme = previous.theme,
        menu = previous.menu,
        keybinds = previous.keybinds,
        shortcuts = previous.shortcuts,
        capabilities = previous.capabilities,
        catalogUnchanged = false,
    )
}
