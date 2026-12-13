package com.lumina.ui.platform

internal actual val canDetectTailscale: Boolean = true

actual val supportsHostNotificationSetting: Boolean = false

actual val supportsHostMode: Boolean = true

actual val showHostProminentOnHome: Boolean = false

actual val prefersHostInTray: Boolean = true

actual val supportsMdnsDiscovery: Boolean = true
actual val supportsGliff: Boolean = false

actual val prefersSettingsDialog: Boolean = true

actual val supportsPhoneViewportSetting: Boolean = true

actual val supportsHostAccessPolicies: Boolean = true

actual val interactionLogPlatformId: String = "desktop"

/** Which phone the touch preview (and the review renders) imitates. */
internal var desktopSheetStylePreview: ModalSheetStyle = ModalSheetStyle.Material

internal actual val modalSheetStyle: ModalSheetStyle
    get() = desktopSheetStylePreview
