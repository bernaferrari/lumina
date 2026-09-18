package com.luminaflex.engine.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class DesktopCompanionAction(@SerialName("type") val type: String, val target: String? = null)

@Serializable
internal data class CompanionWireResponse(
    @SerialName("request_id") val requestId: String,
    val snapshot: DesktopCompanionSnapshot? = null,
    val error: String? = null,
)

@Serializable
data class DesktopCompanionSnapshot(
    val schema: Int,
    val supported: Boolean,
    val message: String? = null,
    val theme: DesktopCompanionTheme? = null,
    val workspaces: List<DesktopCompanionWorkspace> = emptyList(),
    val windows: List<DesktopCompanionWindow> = emptyList(),
    val shortcuts: List<DesktopCompanionShortcut> = emptyList(),
    val menu: List<DesktopCompanionMenuItem> = emptyList(),
    val operation: DesktopCompanionOperation? = null,
    val capabilities: List<String> = emptyList(),
    @SerialName("video_enabled") val videoEnabled: Boolean,
    @SerialName("focused_preview") val focusedPreview: DesktopCompanionPreview? = null,
    @SerialName("workspace_viewport") val workspaceViewport: DesktopCompanionViewport? = null,
)

@Serializable
data class DesktopCompanionViewport(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

@Serializable
data class DesktopCompanionPreview(
    val status: String,
    @SerialName("window_address") val windowAddress: String? = null,
    val asset: DesktopCompanionAsset? = null,
)

@Serializable
data class DesktopCompanionAsset(
    val kind: String,
    @SerialName("mime_type") val mimeType: String,
    @SerialName("data_base64") val dataBase64: String,
    val width: Int,
    val height: Int,
)

@Serializable
data class DesktopCompanionTheme(val name: String, val background: String, val foreground: String, val accent: String)

@Serializable
data class DesktopCompanionWorkspace(val id: Int, val name: String, val active: Boolean, val windows: Int)

@Serializable
data class DesktopCompanionWindow(
    val address: String,
    val title: String,
    val app: String,
    @SerialName("workspace_id") val workspaceId: Int,
    val focused: Boolean,
    val x: Int? = null,
    val y: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val floating: Boolean = false,
    val icon: DesktopCompanionAsset? = null,
)

@Serializable
data class DesktopCompanionShortcut(val id: String, val label: String, val shortcut: String)

/** Host-provided hierarchy; folders navigate locally and leaves carry semantic actions. */
@Serializable
data class DesktopCompanionMenuItem(
    val id: String,
    @SerialName("parent_id") val parentId: String? = null,
    val label: String,
    val description: String? = null,
    val action: DesktopCompanionAction? = null,
    val icon: DesktopCompanionAsset? = null,
)

@Serializable
data class DesktopCompanionOperation(val label: String, val status: String, val message: String? = null)
