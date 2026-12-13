package com.lumina.ui.platform

internal actual val canDetectTailscale: Boolean = true

actual val supportsHostNotificationSetting: Boolean = true

actual val supportsHostMode: Boolean = true

actual val showHostProminentOnHome: Boolean = true

actual val prefersHostInTray: Boolean = false

actual val supportsMdnsDiscovery: Boolean = true
actual val supportsGliff: Boolean = true

actual val prefersSettingsDialog: Boolean = false

actual val supportsPhoneViewportSetting: Boolean = false

actual val supportsHostAccessPolicies: Boolean = false

actual val interactionLogPlatformId: String = "android"

internal actual val modalSheetStyle: ModalSheetStyle = ModalSheetStyle.Material
