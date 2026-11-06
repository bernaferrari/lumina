package com.lumina.ui.platform

actual val supportsHostNotificationSetting: Boolean = false

actual val supportsHostMode: Boolean = true

actual val showHostProminentOnHome: Boolean = false

actual val prefersHostInTray: Boolean = false

actual val supportsMdnsDiscovery: Boolean = true
actual val supportsGliff: Boolean = false

actual val prefersSettingsDialog: Boolean = false

actual val supportsPhoneViewportSetting: Boolean = false

actual val supportsHostAccessPolicies: Boolean = false

actual val interactionLogPlatformId: String = "ios"

internal actual val modalSheetStyle: ModalSheetStyle = ModalSheetStyle.Cupertino
