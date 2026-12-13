package com.lumina.ui.platform

internal expect val canDetectTailscale: Boolean

expect val supportsHostNotificationSetting: Boolean

/** Whether this device can share its screen to remote viewers. */
expect val supportsHostMode: Boolean

/** When false, host controls live in the tray / settings instead of the home header. */
expect val showHostProminentOnHome: Boolean

/** Desktop: primary host entry is the system tray / menu bar. */
expect val prefersHostInTray: Boolean

/** Whether LAN device discovery (mDNS/Bonjour) is implemented on this platform. */
expect val supportsMdnsDiscovery: Boolean

/** Gliff requires a platform H.264 decoder and native transport. */
expect val supportsGliff: Boolean

/** Settings as a centered dialog (desktop) vs bottom sheet (phone/tablet). */
expect val prefersSettingsDialog: Boolean

/** Phone-sized viewer window preset — meaningful on desktop only. */
expect val supportsPhoneViewportSetting: Boolean

/** Whether host admission ranges and host session policies are enforced on this platform. */
expect val supportsHostAccessPolicies: Boolean

/** Platform id written into interaction event logs. */
expect val interactionLogPlatformId: String

/** How a modal (Add computer, Rename, Ask to connect...) rises on a phone-sized window. */
enum class ModalSheetStyle {
    /** Material 3 bottom sheet: drag handle, extra-large top corners. */
    Material,

    /** iOS sheet: grabber, a larger corner radius, a centered title and a close button. */
    Cupertino,
}

/** This platform's sheet look; desktop only uses it to preview phones. */
internal expect val modalSheetStyle: ModalSheetStyle
