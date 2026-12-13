package com.lumina.ui.platform

internal actual val canDetectTailscale: Boolean = false

actual val supportsHostNotificationSetting: Boolean = false

actual val supportsHostMode: Boolean = true

actual val showHostProminentOnHome: Boolean = false

actual val prefersHostInTray: Boolean = false

actual val supportsMdnsDiscovery: Boolean = true
actual val supportsGliff: Boolean = true

actual val prefersSettingsDialog: Boolean = false

actual val supportsPhoneViewportSetting: Boolean = false

actual val supportsHostAccessPolicies: Boolean = false

actual val interactionLogPlatformId: String = "ios"

internal actual val modalSheetStyle: ModalSheetStyle = ModalSheetStyle.Cupertino
