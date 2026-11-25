package com.lumina.engine.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class DesktopCompanionAction(
    @SerialName("type") val type: String,
    val target: String? = null,
    /** Stable client identity used to make a mutation retry-safe across a request timeout. */
    @SerialName("action_id") val actionId: String? = null,
    /**
     * Per-session subscription to host-notification CONTENT. Sent ONLY when
     * true (legacy-safe): the host then includes titles/summaries/bodies in
     * this session's snapshot responses; absent or false means the host
     * itself omits them while keeping the count and availability.
     */
    @SerialName("notification_content") val notificationContent: Boolean? = null,
    /**
     * Target-bound paste (optional): the focused-window ADDRESS the sender
     * keyed this submission by. When present with [expectedTargetGeneration],
     * the host refuses the paste unless that exact window is still focused,
     * answering with a typed stale-destination rejection that names the
     * current focus. Legacy actions without the field behave as today.
     */
    @SerialName("expected_target") val expectedTarget: String? = null,
    /** Host desktop generation the [expectedTarget] identity was captured from. */
    @SerialName("expected_target_generation") val expectedTargetGeneration: Long? = null,
    /** Optional host snapshot token; omitted for backward-compatible actions. */
    val generation: Long? = null,
    val revision: Long? = null,
    /** Content reuse hint, independent of the semantic target and control authority. */
    @SerialName("known_catalog_revision") val knownCatalogRevision: String? = null,
) {
    val kind: DesktopCompanionActionKind
        get() = DesktopCompanionActionKind.fromWire(type)

    /** A complete optimistic-concurrency token, when this action carries one. */
    val revisionToken: DesktopCompanionRevision?
        get() = DesktopCompanionRevision.fromWire(generation, revision)

    /** Attach a complete snapshot token without changing the wire shape. */
    fun scopedTo(snapshot: DesktopCompanionSnapshot): DesktopCompanionAction =
        snapshot.revisionToken?.let(::scopedTo) ?: copy(generation = null, revision = null)

    /** Attach a validated token while retaining the existing flat wire fields. */
    fun scopedTo(revision: DesktopCompanionRevision): DesktopCompanionAction = copy(
        generation = revision.generation,
        revision = revision.revision,
    )
}

/** Partial runtime replies must not replace desktop state or inherit desktop revision tokens. */
internal val DesktopCompanionAction.isStreamPerformanceRequest: Boolean
    get() = kind == DesktopCompanionActionKind.ENCODER_MODE ||
        kind == DesktopCompanionActionKind.PERFORMANCE_ACTIVITY ||
        (kind == DesktopCompanionActionKind.SNAPSHOT && target == "stream_performance")

/**
 * Complete host desktop state identity used for optimistic action scoping.
 *
 * The transport intentionally keeps its existing flat `generation` and
 * `revision` fields for compatibility. This model prevents callers from
 * constructing or forwarding only half of the token.
 */
data class DesktopCompanionRevision(val generation: Long, val revision: Long) {
    init {
        require(generation > 0L && revision > 0L) {
            "Desktop companion revisions must be positive"
        }
    }

    companion object {
        fun fromWire(generation: Long?, revision: Long?): DesktopCompanionRevision? =
            if (generation != null && revision != null && generation > 0L && revision > 0L) {
                DesktopCompanionRevision(generation, revision)
            } else {
                null
            }
    }
}

enum class DesktopCompanionActionKind(val wireName: String, val permission: DesktopCompanionPermission) {
    SNAPSHOT("snapshot", DesktopCompanionPermission.VIEW),
    ASSETS("assets", DesktopCompanionPermission.VIEW),
    FOCUSED_PREVIEW("focused_preview", DesktopCompanionPermission.VIEW),
    VIDEO("video", DesktopCompanionPermission.VIEW),
    ENCODER_MODE("encoder_mode", DesktopCompanionPermission.INPUT),
    PERFORMANCE_ACTIVITY("performance_activity", DesktopCompanionPermission.INPUT),
    WORKSPACE("workspace", DesktopCompanionPermission.INPUT),
    WORKSPACE_LAYOUT("workspace_layout", DesktopCompanionPermission.INPUT),
    MINIMIZE_WINDOW("minimize_window", DesktopCompanionPermission.INPUT),
    RESTORE_WINDOW("restore_window", DesktopCompanionPermission.INPUT),
    MOVE_FLOATING_WINDOW("move_floating_window", DesktopCompanionPermission.INPUT),
    FOCUS_WINDOW("focus_window", DesktopCompanionPermission.INPUT),
    MOVE_WINDOW_TO_WORKSPACE("move_window_to_workspace", DesktopCompanionPermission.INPUT),
    REORDER_WINDOW("reorder_window", DesktopCompanionPermission.INPUT),
    RESIZE_WINDOW("resize_window", DesktopCompanionPermission.INPUT),
    FULLSCREEN_WINDOW("fullscreen_window", DesktopCompanionPermission.INPUT),
    FLOATING_WINDOW("floating_window", DesktopCompanionPermission.INPUT),
    PASTE_TEXT("paste_text", DesktopCompanionPermission.INPUT_AND_CLIPBOARD),
    REMOTE_KEY("remote_key", DesktopCompanionPermission.INPUT),
    SHORTCUT("shortcut", DesktopCompanionPermission.INPUT),
    FOCUS_LEFT("focus_left", DesktopCompanionPermission.INPUT),
    FOCUS_RIGHT("focus_right", DesktopCompanionPermission.INPUT),
    FOCUS_UP("focus_up", DesktopCompanionPermission.INPUT),
    FOCUS_DOWN("focus_down", DesktopCompanionPermission.INPUT),
    WORKSPACE_NEXT("workspace_next", DesktopCompanionPermission.INPUT),
    WORKSPACE_PREVIOUS("workspace_previous", DesktopCompanionPermission.INPUT),
    FULLSCREEN("fullscreen", DesktopCompanionPermission.INPUT),
    FLOATING("floating", DesktopCompanionPermission.INPUT),
    MENU("menu", DesktopCompanionPermission.SYSTEM),
    THEME_MENU("theme_menu", DesktopCompanionPermission.THEME),
    SYSTEM_MENU("system_menu", DesktopCompanionPermission.SYSTEM),
    SCRATCHPAD("scratchpad", DesktopCompanionPermission.INPUT),
    THEME("theme", DesktopCompanionPermission.THEME),
    MENU_ACTION("menu_action", DesktopCompanionPermission.APP_LAUNCH),
    VIRTUAL_DISPLAY("virtual_display", DesktopCompanionPermission.INPUT),
    VIRTUAL_DISPLAY_OFF("virtual_display_off", DesktopCompanionPermission.INPUT),
    APP_MODE("app_mode", DesktopCompanionPermission.INPUT),
    UNKNOWN("", DesktopCompanionPermission.NONE),
    ;

    companion object {
        fun fromWire(value: String): DesktopCompanionActionKind = entries.firstOrNull { it.wireName == value } ?: UNKNOWN
    }
}

enum class DesktopCompanionPermission {
    NONE,
    VIEW,
    INPUT,
    CLIPBOARD,
    INPUT_AND_CLIPBOARD,
    FILES,
    APP_LAUNCH,
    THEME,
    SYSTEM,
    ADMIN,
}

@Serializable
enum class DesktopCompanionActionOutcome {
    @SerialName("accepted")
    ACCEPTED,

    @SerialName("running")
    RUNNING,

    @SerialName("applied")
    APPLIED,

    @SerialName("rejected")
    REJECTED,

    @SerialName("failed")
    FAILED,
}

/**
 * Wire contract: the text one companion text action (`paste_text`) may carry.
 * Mirrors the host constant and is kept safely under the 4096-byte request
 * envelope so the JSON wrapper always fits. Clients pre-validate against it;
 * the host enforces it with a [DesktopCompanionLimitError].
 */
const val COMPANION_MAX_TEXT_BYTES: Int = 3500

/** Which bounded companion wire limit a request exceeded. */
@Serializable
enum class DesktopCompanionWireLimit {
    /** The serialized request envelope (JSON bytes). */
    @SerialName("request")
    REQUEST,

    /** The text payload of a text action. */
    @SerialName("text")
    TEXT,
}

/** Typed limit rejection: which limit was hit and its actual value. */
@Serializable
data class DesktopCompanionLimitError(val limit: DesktopCompanionWireLimit, @SerialName("max_bytes") val maxBytes: Int)

/** Raised when the host rejected a companion request for exceeding a wire limit. */
class DesktopCompanionLimitException(val limit: DesktopCompanionWireLimit, val maxBytes: Int, message: String) : Exception(message)

/**
 * Typed refusal for a target-bound paste whose destination no longer matches:
 * the host names the window that IS focused (null when none could be
 * confirmed) and its current desktop generation, so the UI can offer an
 * explicit re-target instead of silently delivering into the wrong window.
 */
@Serializable
data class DesktopCompanionStaleDestination(
    @SerialName("current_target") val currentTarget: String? = null,
    @SerialName("current_generation") val currentGeneration: Long = 0L,
)

/**
 * Raised when the host rejected a paste because the window it was bound to is
 * no longer the focused destination. Carries the host-named current target so
 * callers can surface an actionable, explicit re-target path.
 */
class DesktopCompanionStaleDestinationException(val currentTarget: String?, val currentGeneration: Long, message: String) :
    IllegalStateException(message),
    ProtocolOperationFailure {
    override val kind: ProtocolOperationFailureKind = ProtocolOperationFailureKind.DENIED
}

@Serializable
internal data class CompanionWireResponse(
    @SerialName("request_id") val requestId: String,
    val snapshot: DesktopCompanionSnapshot? = null,
    val error: String? = null,
    val outcome: DesktopCompanionActionOutcome? = null,
    /** Echo of the request's action id, when the host correlates acknowledgments. */
    @SerialName("operation_id") val operationId: String? = null,
    @SerialName("limit_error") val limitError: DesktopCompanionLimitError? = null,
    /** Typed stale-destination refusal of a target-bound paste. */
    @SerialName("stale_destination") val staleDestination: DesktopCompanionStaleDestination? = null,
    @SerialName("asset_batch") val assetBatch: DesktopCompanionAssetBatch? = null,
)

@Serializable
internal data class DesktopCompanionAssetBatch(val assets: List<DesktopCompanionAsset>, val deferred: List<String> = emptyList())

internal fun CompanionWireResponse.requireAssetBatch(): DesktopCompanionAssetBatch {
    requireSuccessfulResponse()
    if (snapshot != null) throw FailedProtocolOperation("Icon loading returned unrelated desktop state")
    return assetBatch ?: throw FailedProtocolOperation("The computer returned no icon batch")
}

/**
 * A companion action's correlated result: the new snapshot plus the host's
 * echo of the request's operation id, so an acknowledgment can be matched to
 * the exact submission that caused it.
 */
data class DesktopCompanionActionResult(val snapshot: DesktopCompanionSnapshot, val operationId: String? = null)

/** Reject host responses that would otherwise look like a successful snapshot. */
internal fun CompanionWireResponse.requireSupportedSnapshot(): DesktopCompanionSnapshot {
    requireSuccessfulResponse()
    val snapshot = snapshot ?: throw FailedProtocolOperation("Desktop companion returned no snapshot")
    if (!snapshot.supported) {
        throw UnsupportedProtocolOperation(
            snapshot.message ?: "Desktop companion is unsupported by the host",
        )
    }
    return snapshot
}

/** Media intent is verified locally on the host; it carries no desktop snapshot. */
internal fun CompanionWireResponse.requireAppliedVideoIntent() = requireAppliedSessionChange("video change")

internal fun CompanionWireResponse.requireAppliedSessionChange(change: String) {
    requireSuccessfulResponse()
    if (outcome != DesktopCompanionActionOutcome.APPLIED) {
        throw FailedProtocolOperation("The computer did not confirm the $change")
    }
}

private fun CompanionWireResponse.requireSuccessfulResponse() {
    limitError?.let { limit ->
        throw DesktopCompanionLimitException(
            limit = limit.limit,
            maxBytes = limit.maxBytes,
            message = when (limit.limit) {
                DesktopCompanionWireLimit.REQUEST ->
                    "The request is too large for the computer (limit ${limit.maxBytes} bytes)."
                DesktopCompanionWireLimit.TEXT ->
                    "Text is too long for the computer (limit ${limit.maxBytes} bytes)."
            },
        )
    }
    staleDestination?.let { stale ->
        // Checked before the free-form error so the typed current target and
        // generation survive to the caller's receipt UI.
        throw DesktopCompanionStaleDestinationException(
            currentTarget = stale.currentTarget,
            currentGeneration = stale.currentGeneration,
            message = "The destination changed - this paste was bound to a window that is no longer focused.",
        )
    }
    error?.let {
        // Host permission denials (app-launch, theme, system, ...) share the
        // "... permission is disabled" wire shape. Surface the viewer-facing
        // reason instead of the host's internal jargon, so a denied
        // companion action reads as a consent boundary, not a failure.
        throw if (it == "companion app-launch permission is disabled on this computer") {
            DeniedProtocolOperation("Opening apps is disabled on this computer. Enable app launching in its sharing setup.")
        } else if (it == "companion app-launch permission is not granted to this device") {
            DeniedProtocolOperation("This device is not allowed to open apps. Extend its app access on the computer.")
        } else if (hostDisabledOnComputer(it)) {
            DeniedProtocolOperation("This computer does not allow this. Enable it in the host's sharing setup.")
        } else if (notGrantedToThisDevice(it)) {
            DeniedProtocolOperation("This device was not granted this. Re-pair or extend its grants on the computer.")
        } else if (it == "companion control lease is held by another viewer") {
            DeniedProtocolOperation("Another viewer is controlling this computer. Wait for them to disconnect, then try again.")
        } else {
            FailedProtocolOperation(it)
        }
    }
    when (outcome) {
        DesktopCompanionActionOutcome.REJECTED ->
            throw DeniedProtocolOperation("Desktop companion action was rejected")
        DesktopCompanionActionOutcome.FAILED ->
            throw FailedProtocolOperation("Desktop companion action failed")
        else -> Unit
    }
}

/** Whether a host companion error string is a permission denial ("... permission is disabled"). */
internal fun hostDisabledOnComputer(error: String): Boolean =
    error.endsWith("permission is disabled on this computer") || error == "companion actions are disabled"

internal fun notGrantedToThisDevice(error: String): Boolean = error.endsWith("permission is not granted to this device")

@Serializable
data class DesktopCompanionSnapshot(
    val schema: Int,
    val supported: Boolean,
    val message: String? = null,
    val theme: DesktopCompanionTheme? = null,
    val workspaces: List<DesktopCompanionWorkspace> = emptyList(),
    val windows: List<DesktopCompanionWindow> = emptyList(),
    val shortcuts: List<DesktopCompanionShortcut> = emptyList(),
    /** Every key binding on the host, to show and to press as a chord. Absent on older hosts. */
    val keybinds: List<DesktopCompanionKeybind> = emptyList(),
    /** The host screen Lumina made to match this device, while it exists. */
    @SerialName("virtual_display") val virtualDisplay: DesktopCompanionVirtualDisplay? = null,
    /** True while the host's lock screen is up. */
    val locked: Boolean = false,
    /** The host's current desktop notifications, newest first. */
    val notifications: List<DesktopCompanionNotification> = emptyList(),
    /**
     * False when the host could not read its notification daemon (makoctl missing,
     * timed out, oversized, or an unrecognized listing shape). Older hosts omit the
     * field and are treated as available — possibly with an empty list.
     */
    @SerialName("notifications_available") val notificationsAvailable: Boolean = true,
    val menu: List<DesktopCompanionMenuItem> = emptyList(),
    val operation: DesktopCompanionOperation? = null,
    val capabilities: List<String> = emptyList(),
    @SerialName("video_enabled") val videoEnabled: Boolean,
    @SerialName("cursor_presentation") val cursorPresentation: String? = null,
    @SerialName("focused_preview") val focusedPreview: DesktopCompanionPreview? = null,
    @SerialName("workspace_viewport") val workspaceViewport: DesktopCompanionViewport? = null,
    /** Zero is the backward-compatible value supplied by older hosts. */
    val generation: Long = 0L,
    /** Zero means the host did not supply a state revision. */
    val revision: Long = 0L,
    @SerialName("stream_performance") val streamPerformance: DesktopCompanionStreamPerformance? = null,
    /** Static catalog content identity; desktop control tokens remain independent. */
    @SerialName("catalog_revision") val catalogRevision: String? = null,
    @SerialName("catalog_unchanged") val catalogUnchanged: Boolean = false,
    @SerialName("menu_loading") val menuLoading: Boolean = false,
) {
    /** A complete host token; legacy or malformed partial tokens are treated as absent. */
    val revisionToken: DesktopCompanionRevision?
        get() = DesktopCompanionRevision.fromWire(generation, revision)
}

@Serializable
data class DesktopCompanionStreamPerformance(
    val modes: List<String> = emptyList(),
    val mode: String,
    val generation: Long,
    val width: Int,
    val height: Int,
    val fps: Int,
    @SerialName("bitrate_kbps") val bitrateKbps: Int,
    @SerialName("elapsed_us") val elapsedUs: Long,
    @SerialName("encoded_frames") val encodedFrames: Long,
    @SerialName("encoded_bytes") val encodedBytes: Long,
    @SerialName("encode_time_us") val encodeTimeUs: Long,
    val error: String? = null,
)

@Serializable
data class DesktopCompanionViewport(val x: Int, val y: Int, val width: Int, val height: Int)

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
    @SerialName("data_base64") val dataBase64: String = "",
    val width: Int,
    val height: Int,
    /** Optional content address used to reuse decoded assets across snapshots. */
    val hash: String? = null,
    /** Optional host-local source revision used to invalidate a named asset. */
    val revision: String? = null,
)

@Serializable
data class DesktopCompanionTheme(val name: String, val background: String, val foreground: String, val accent: String)

@Serializable
data class DesktopCompanionWorkspace(
    val id: Int,
    val name: String,
    val active: Boolean,
    val windows: Int,
    val monitor: String? = null,
    val layout: String? = null,
    val visible: Boolean = false,
)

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
    val minimized: Boolean = false,
    @SerialName("restore_workspace") val restoreWorkspace: Int? = null,
    val icon: DesktopCompanionAsset? = null,
)

@Serializable
data class DesktopCompanionShortcut(val id: String, val label: String, val shortcut: String)

/** A headless host screen sized to a client. */
@Serializable
data class DesktopCompanionVirtualDisplay(
    val name: String,
    val width: Int,
    val height: Int,
    @SerialName("scale_percent") val scalePercent: Int = 100,
)

/** A desktop notification shown on the host. */
@Serializable
data class DesktopCompanionNotification(val id: Long, val app: String = "", val summary: String = "", val body: String = "")

/** A host key binding: modifiers (SUPER, CTRL, ALT, SHIFT), Hyprland's key name, and what it does. */
@Serializable
data class DesktopCompanionKeybind(val modifiers: List<String> = emptyList(), val key: String, val description: String)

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
data class DesktopCompanionOperation(
    val label: String,
    val status: String,
    val message: String? = null,
    @SerialName("action_id") val actionId: String? = null,
)
