package com.lumina.engine.protocol

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompanionSnapshotWireTest {
    @Test fun asynchronousOperationCarriesItsAcceptedActionIdAndLegacyHostsStillDecode() {
        val snapshot = Json.decodeFromString<DesktopCompanionSnapshot>(
            """{"schema":1,"supported":true,"video_enabled":true,"operation":{"label":"Launch app","status":"failed","message":"operation exited with status 7","action_id":"ui-1"}}""",
        )
        assertEquals("ui-1", snapshot.operation?.actionId)
        assertEquals("operation exited with status 7", snapshot.operation?.message)
        val encoded = Json.encodeToString(DesktopCompanionSnapshot.serializer(), snapshot)
        assertTrue(encoded.contains("\"action_id\":\"ui-1\""))
        val legacy = Json.decodeFromString<DesktopCompanionSnapshot>(
            """{"schema":1,"supported":true,"video_enabled":true,"operation":{"label":"Theme","status":"running"}}""",
        )
        assertNull(legacy.operation?.actionId)
    }

    @Test fun runtimeResponsesAreDistinctFromFullDesktopState() {
        assertTrue(DesktopCompanionAction("snapshot", "stream_performance").isStreamPerformanceRequest)
        assertTrue(DesktopCompanionAction("encoder_mode", "gpu").isStreamPerformanceRequest)
        assertTrue(DesktopCompanionAction("performance_activity", "stop").isStreamPerformanceRequest)
        assertFalse(DesktopCompanionAction("snapshot").isStreamPerformanceRequest)
        assertFalse(DesktopCompanionAction("workspace", "2").isStreamPerformanceRequest)
    }

    @Test fun nativePerformanceCountersDecodeWithoutClaimingNetworkDelivery() {
        val snapshot = Json.decodeFromString<DesktopCompanionSnapshot>(
            """{"schema":1,"supported":true,"video_enabled":true,"stream_performance":{"modes":["cpu","gpu"],"mode":"gpu","generation":9,"width":1920,"height":1080,"fps":60,"bitrate_kbps":12000,"elapsed_us":10000000,"encoded_frames":600,"encoded_bytes":15000000,"encode_time_us":2400000}}""",
        )
        assertEquals(15_000_000L, snapshot.streamPerformance?.encodedBytes)
        assertEquals(2_400_000L, snapshot.streamPerformance?.encodeTimeUs)
        assertEquals(10_000_000L, snapshot.streamPerformance?.elapsedUs)
        assertEquals(DesktopCompanionPermission.INPUT, DesktopCompanionAction("encoder_mode", "gpu").kind.permission)
        val older = Json.decodeFromString<DesktopCompanionSnapshot>("""{"schema":1,"supported":true,"video_enabled":true}""")
        assertNull(older.streamPerformance)
        assertEquals(DesktopCompanionPermission.INPUT, DesktopCompanionAction("performance_activity", "start").kind.permission)
    }

    @Test fun videoIntentRequiresAppliedAcknowledgmentWithoutSnapshot() {
        CompanionWireResponse("video", outcome = DesktopCompanionActionOutcome.APPLIED).requireAppliedVideoIntent()
        for (outcome in listOf(null, DesktopCompanionActionOutcome.ACCEPTED, DesktopCompanionActionOutcome.FAILED)) {
            assertFailsWith<FailedProtocolOperation> {
                CompanionWireResponse("video", outcome = outcome).requireAppliedVideoIntent()
            }
        }
        assertFailsWith<DeniedProtocolOperation> {
            CompanionWireResponse("video", outcome = DesktopCompanionActionOutcome.REJECTED).requireAppliedVideoIntent()
        }
        assertFailsWith<FailedProtocolOperation> {
            CompanionWireResponse("video", error = "failed", outcome = DesktopCompanionActionOutcome.APPLIED).requireAppliedVideoIntent()
        }
    }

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
        assertTrue(encoded.contains("\"hash\":\"0123456789abcdef\""))
        assertTrue(encoded.contains("\"revision\":\"mtime:1\""))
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
        assertTrue(encoded.contains("\"outcome\":\"accepted\""))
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

    @Test fun staleDestinationRefusalsDecodeTypedAndSurfaceAsTheirOwnException() {
        val response = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"paste-1","error":"stale paste destination: the bound window is not focused",
               "outcome":"rejected","operation_id":"text-op-3",
               "stale_destination":{"current_target":"0xdef","current_generation":12}}""",
        )
        assertEquals("text-op-3", response.operationId)
        assertEquals("0xdef", response.staleDestination?.currentTarget)
        assertEquals(12L, response.staleDestination?.currentGeneration)

        val error = assertFailsWith<DesktopCompanionStaleDestinationException> {
            response.requireSupportedSnapshot()
        }
        assertEquals("0xdef", error.currentTarget)
        assertEquals(12L, error.currentGeneration)

        // A refusal with no confirmable focus still decodes and surfaces typed.
        val unconfirmed = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"paste-2","error":"stale paste destination","outcome":"rejected",
               "stale_destination":{"current_generation":5}}""",
        )
        assertNull(unconfirmed.staleDestination?.currentTarget)
        val unconfirmedError = assertFailsWith<DesktopCompanionStaleDestinationException> {
            unconfirmed.requireSupportedSnapshot()
        }
        assertNull(unconfirmedError.currentTarget)
        assertEquals(5L, unconfirmedError.currentGeneration)

        // Legacy responses without the field keep their old shape and behavior.
        val legacy = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"old","error":"companion rejected"}""",
        )
        assertNull(legacy.staleDestination)
        assertFailsWith<FailedProtocolOperation> { legacy.requireSupportedSnapshot() }
    }

    @Test fun expectedPasteTargetIsOptionalOnTheActionWireAndRoundTrips() {
        val legacy = Json.decodeFromString<DesktopCompanionAction>("""{"type":"paste_text","target":"hi"}""")
        assertNull(legacy.expectedTarget)
        assertNull(legacy.expectedTargetGeneration)
        val legacyEncoded = Json.encodeToString(DesktopCompanionAction.serializer(), legacy)
        assertFalse(legacyEncoded.contains("expected_target"), legacyEncoded)

        val bound = DesktopCompanionAction("paste_text", "hi", expectedTarget = "0xabc", expectedTargetGeneration = 7L)
        val encoded = Json.encodeToString(DesktopCompanionAction.serializer(), bound)
        assertTrue(encoded.contains("\"expected_target\":\"0xabc\""), encoded)
        assertTrue(encoded.contains("\"expected_target_generation\":7"), encoded)
        val decoded = Json.decodeFromString<DesktopCompanionAction>(encoded)
        assertEquals("0xabc", decoded.expectedTarget)
        assertEquals(7L, decoded.expectedTargetGeneration)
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
        assertTrue(encoded.contains("\"generation\":7"))
        assertTrue(encoded.contains("\"revision\":12"))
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
        assertTrue(encoded.contains("\"action_id\":\"ui-action-9\""))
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
            "companion app-launch permission is disabled on this computer",
            "companion theme permission is disabled on this computer",
            "companion system permission is disabled on this computer",
        )) {
            val response = Json.decodeFromString<CompanionWireResponse>(
                """{"request_id":"denied-1","error":"$error"}""",
            )
            val denial = assertFailsWith<DeniedProtocolOperation> { response.requireSupportedSnapshot() }
            assertEquals(
                if (error.startsWith("companion app-launch")) {
                    "Opening apps is disabled on this computer. Enable app launching in its sharing setup."
                } else {
                    "This computer does not allow this. Enable it in the host's sharing setup."
                },
                denial.message,
            )
        }

        // A device-scope miss reads as a pairing/grant issue, not a host
        // configuration one - the recovery instructions differ.
        for (error in listOf(
            "companion app-launch permission is not granted to this device",
            "companion theme permission is not granted to this device",
        )) {
            val response = Json.decodeFromString<CompanionWireResponse>(
                """{"request_id":"denied-2","error":"$error"}""",
            )
            val denial = assertFailsWith<DeniedProtocolOperation> { response.requireSupportedSnapshot() }
            assertEquals(
                if (error.startsWith("companion app-launch")) {
                    "This device is not allowed to open apps. Extend its app access on the computer."
                } else {
                    "This device was not granted this. Re-pair or extend its grants on the computer."
                },
                denial.message,
            )
        }

        // Unrelated host errors keep their exact message.
        val other = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"other","error":"companion worker failed"}""",
        )
        val failure = assertFailsWith<FailedProtocolOperation> { other.requireSupportedSnapshot() }
        assertEquals("companion worker failed", failure.message)
    }

    @Test fun leaseOwnershipRequiresAppliedAcknowledgmentAndExplainsBusyControl() {
        val applied = Json.decodeFromString<CompanionWireResponse>("""{"request_id":"control","outcome":"applied"}""")
        applied.requireAppliedSessionChange("control request")
        for (outcome in listOf("accepted", "running")) {
            val pending = Json.decodeFromString<CompanionWireResponse>("""{"request_id":"control","outcome":"$outcome"}""")
            assertFailsWith<FailedProtocolOperation> { pending.requireAppliedSessionChange("control request") }
        }
        val busy = Json.decodeFromString<CompanionWireResponse>(
            """{"request_id":"control","outcome":"rejected","error":"companion control lease is held by another viewer"}""",
        )
        val denied = assertFailsWith<DeniedProtocolOperation> { busy.requireAppliedSessionChange("control request") }
        assertEquals("Another viewer is controlling this computer. Wait for them to disconnect, then try again.", denied.message)
    }
}
