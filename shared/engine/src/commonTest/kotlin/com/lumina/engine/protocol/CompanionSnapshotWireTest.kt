package com.lumina.engine.protocol

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompanionSnapshotWireTest {
    @Test fun readsHostSnakeCasePreviewAndAddress() {
        val snapshot =
            Json.decodeFromString<DesktopCompanionSnapshot>(
                """{"schema":1,"supported":true,"video_enabled":false,"focused_preview":{"status":"ready","window_address":"0xabc","asset":{"kind":"visible_window_crop","mime_type":"image/png","data_base64":"AAAA","width":512,"height":288}}}""",
            )
        assertEquals("ready", snapshot.focusedPreview?.status)
        assertEquals("0xabc", snapshot.focusedPreview?.windowAddress)
        assertEquals(512, snapshot.focusedPreview?.asset?.width)
    }

    @Test fun assetContentAddressMetadataIsOptionalAndRoundTrips() {
        val snapshot = Json.decodeFromString<DesktopCompanionSnapshot>(
            """{"schema":1,"supported":true,"video_enabled":false,"focused_preview":{"status":"ready","asset":{"kind":"app_icon","mime_type":"image/png","data_base64":"AQID","width":1,"height":1,"hash":"0123456789abcdef","revision":"mtime:1"}}}""",
        )

        assertEquals("0123456789abcdef", snapshot.focusedPreview?.asset?.hash)
        assertEquals("mtime:1", snapshot.focusedPreview?.asset?.revision)
        val encoded = Json.encodeToString(DesktopCompanionSnapshot.serializer(), snapshot)
        assert(encoded.contains("\"hash\":\"0123456789abcdef\""))
        assert(encoded.contains("\"revision\":\"mtime:1\""))
    }

    @Test fun olderHostWithoutAssetsStillDecodes() {
        val snapshot = Json.decodeFromString<DesktopCompanionSnapshot>("""{"schema":1,"supported":true,"video_enabled":false}""")
        assertNull(snapshot.focusedPreview)
        assertEquals(0L, snapshot.generation)
        assertEquals(0L, snapshot.revision)
    }

    @Test fun actionOutcomeIsOptionalAndUsesTypedSnakeCaseWireValues() {
        val legacy = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"legacy","error":"old response"}""",
        )
        assertNull(legacy.outcome)

        val accepted = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"action-1","outcome":"accepted"}""",
        )
        assertEquals(DesktopCompanionActionOutcome.ACCEPTED, accepted.outcome)

        val encoded = Json.encodeToString(CompanionWireResponse.serializer(), accepted)
        assert(encoded.contains("\"outcome\":\"accepted\""))
    }

    @Test fun notificationsAvailabilitySurvivesTheWireInBothDirections() {
        // Absent stays true (legacy hosts), and an explicit false decodes as false —
        // provider-unavailable must not collapse to the legacy-omitted form.
        val legacy = Json.decodeFromString<DesktopCompanionSnapshot>(
            """{"schema":1,"supported":true,"video_enabled":false}""",
        )
        assertTrue(legacy.notificationsAvailable)

        val unavailable = Json.decodeFromString<DesktopCompanionSnapshot>(
            """{"schema":1,"supported":true,"video_enabled":false,"notifications_available":false}""",
        )
        assertFalse(unavailable.notificationsAvailable)

        val encoded = Json.encodeToString(DesktopCompanionSnapshot.serializer(), unavailable)
        assertTrue(encoded.contains("\"notifications_available\":false"), encoded)
    }

    @Test fun typedLimitErrorsDecodeAndCarryTheActualLimit() {
        val response = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"text-1","error":"text exceeds the 3500-byte companion limit",
               "outcome":"rejected","operation_id":"text-op-7",
               "limit_error":{"limit":"text","max_bytes":3500}}""",
        )
        assertEquals("text-op-7", response.operationId)
        assertEquals(DesktopCompanionWireLimit.TEXT, response.limitError?.limit)
        assertEquals(3500, response.limitError?.maxBytes)

        val envelope = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"oversized","limit_error":{"limit":"request","max_bytes":4096}}""",
        )
        assertEquals(DesktopCompanionWireLimit.REQUEST, envelope.limitError?.limit)
        assertEquals(4096, envelope.limitError?.maxBytes)
    }

    @Test fun limitRejectionsSurfaceAsTypedExceptionsInsteadOfGenericFailures() {
        val response = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"text-1","outcome":"rejected",
               "limit_error":{"limit":"text","max_bytes":3500}}""",
        )
        val error = assertFailsWith<DesktopCompanionLimitException> { response.requireSupportedSnapshot() }
        assertEquals(DesktopCompanionWireLimit.TEXT, error.limit)
        assertEquals(3500, error.maxBytes)
        assertTrue(error.message!!.contains("3500"), "The message must carry the limit value")

        // A legacy error response without the typed field keeps its old shape.
        val legacy = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"old","error":"companion rejected"}""",
        )
        assertFailsWith<FailedProtocolOperation> { legacy.requireSupportedSnapshot() }
    }

    @Test fun hostRejectionAndFailureNeverLookLikeSuccessfulActions() {
        val snapshot = DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false)
        assertFailsWith<DeniedProtocolOperation> {
            CompanionWireResponse(
                requestId = "rejected",
                snapshot = snapshot,
                outcome = DesktopCompanionActionOutcome.REJECTED,
            ).requireSupportedSnapshot()
        }
        assertFailsWith<FailedProtocolOperation> {
            CompanionWireResponse(
                requestId = "failed",
                snapshot = snapshot,
                outcome = DesktopCompanionActionOutcome.FAILED,
            ).requireSupportedSnapshot()
        }
        assertFailsWith<UnsupportedProtocolOperation> {
            CompanionWireResponse(
                requestId = "unsupported",
                snapshot = snapshot.copy(supported = false, message = "host does not support companion"),
                outcome = DesktopCompanionActionOutcome.APPLIED,
            ).requireSupportedSnapshot()
        }
    }

    @Test fun actionKindAndSnapshotTokenRemainTypedWithoutChangingOldWireDefaults() {
        val old = Json.decodeFromString<DesktopCompanionAction>("""{"type":"workspace","target":"2"}""")
        assertEquals(DesktopCompanionActionKind.WORKSPACE, old.kind)
        assertNull(old.generation)
        assertNull(old.revision)

        val scoped = old.scopedTo(
            DesktopCompanionSnapshot(
                schema = 1,
                supported = true,
                videoEnabled = false,
                generation = 7,
                revision = 12,
            ),
        )
        assertEquals(7L, scoped.generation)
        assertEquals(12L, scoped.revision)
        val encoded = Json.encodeToString(DesktopCompanionAction.serializer(), scoped)
        assert(encoded.contains("\"generation\":7"))
        assert(encoded.contains("\"revision\":12"))
    }

    @Test fun scopedActionDoesNotInventTokensForLegacySnapshots() {
        val action = DesktopCompanionAction("focus_window", "0xabc")
        val scoped = action.scopedTo(
            DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false),
        )

        assertNull(scoped.generation)
        assertNull(scoped.revision)
        assertEquals("0xabc", scoped.target)
    }

    @Test fun actionIdIsOptionalAndSurvivesScoping() {
        val action = DesktopCompanionAction("focus_window", "0xabc", actionId = "ui-action-9")
        val scoped = action.scopedTo(
            DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false, generation = 2, revision = 3),
        )
        assertEquals("ui-action-9", scoped.actionId)
        val encoded = Json.encodeToString(DesktopCompanionAction.serializer(), scoped)
        assert(encoded.contains("\"action_id\":\"ui-action-9\""))
    }

    @Test fun revisionTokenRequiresACompletePositiveWirePair() {
        val snapshot = Json.decodeFromString<DesktopCompanionSnapshot>(
            """{"schema":1,"supported":true,"video_enabled":false,"generation":7,"revision":12}""",
        )

        assertEquals(7L, snapshot.revisionToken?.generation)
        assertEquals(12L, snapshot.revisionToken?.revision)
        assertNull(DesktopCompanionRevision.fromWire(7L, null))
        assertNull(DesktopCompanionRevision.fromWire(0L, 12L))
        assertNull(DesktopCompanionRevision.fromWire(-1L, 12L))
    }

    @Test fun scopingPartialSnapshotDoesNotEmitAnInvalidToken() {
        val action = DesktopCompanionAction("focus_window", "0xabc", actionId = "ui-action-10")
        val scoped = action.scopedTo(
            DesktopCompanionSnapshot(schema = 1, supported = true, videoEnabled = false, generation = 7),
        )

        assertEquals("ui-action-10", scoped.actionId)
        assertNull(scoped.generation)
        assertNull(scoped.revision)
        assertNull(scoped.revisionToken)
    }

    @Test fun notificationContentSubscriptionIsSentOnlyWhenSubscribed() {
        // The opt-in rides the ACTION envelope (the FFI re-wraps actions
        // into requests), and only when true: legacy hosts and unsubscribed
        // sessions keep seeing the exact old wire shape.
        val json = Json { ignoreUnknownKeys = true }

        val subscribed = json.encodeToString(
            DesktopCompanionAction.serializer(),
            DesktopCompanionAction(type = "snapshot", notificationContent = true),
        )
        assertTrue(subscribed.contains("\"notification_content\":true"), subscribed)

        val unsubscribed = json.encodeToString(
            DesktopCompanionAction.serializer(),
            DesktopCompanionAction(type = "snapshot", notificationContent = null),
        )
        assertFalse(unsubscribed.contains("notification_content"), unsubscribed)

        val legacy = json.encodeToString(
            DesktopCompanionAction.serializer(),
            DesktopCompanionAction(type = "snapshot"),
        )
        assertFalse(legacy.contains("notification_content"), legacy)

        // Hosts gate on explicit true only: absent decodes as unsubscribed.
        val decoded = json.decodeFromString<DesktopCompanionAction>("""{"type":"snapshot"}""")
        assertNull(decoded.notificationContent)
    }

    @Test fun hostPermissionDenialsSurfaceAsNotPermittedByThisComputer() {
        // App-launch/theme/system (and every other scope) denial arrives as
        // the host's "... permission is disabled" error; the viewer must
        // see the consent reason, not host jargon.
        for (error in listOf(
            "companion app-launch permission is disabled",
            "companion theme permission is disabled",
            "companion system permission is disabled",
        )) {
            val response = Json.decodeFromString<CompanionWireResponse>(
                """{"request_id":"denied-1","error":"$error"}""",
            )
            val denial = assertFailsWith<DeniedProtocolOperation> { response.requireSupportedSnapshot() }
            assertEquals("Not permitted by this computer.", denial.message)
        }

        // Unrelated host errors keep their exact message.
        val other = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"other","error":"companion worker failed"}""",
        )
        val failure = assertFailsWith<FailedProtocolOperation> { other.requireSupportedSnapshot() }
        assertEquals("companion worker failed", failure.message)
    }
}
