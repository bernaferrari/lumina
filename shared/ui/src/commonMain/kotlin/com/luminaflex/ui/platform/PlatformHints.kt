package com.luminaflex.ui.platform

expect val supportsHostNotificationSetting: Boolean

/** Whether this device can share its screen to remote viewers. */
expect val supportsHostMode: Boolean

/** Whether LAN device discovery (mDNS/Bonjour) is implemented on this platform. */
expect val supportsMdnsDiscovery: Boolean

/** Settings as a centered dialog (desktop) vs bottom sheet (phone/tablet). */
expect val prefersSettingsDialog: Boolean

/** Phone-sized viewer window preset — meaningful on desktop only. */
expect val supportsPhoneViewportSetting: Boolean

/** Platform id written into interaction event logs. */
expect val interactionLogPlatformId: String