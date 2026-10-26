package com.lumina.ui.viewmodel

import com.lumina.domain.model.ViewportPreset
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.DeniedProtocolOperation
import com.lumina.engine.protocol.RustStreamChannels
import com.lumina.engine.protocol.UnsupportedProtocolOperation
import com.lumina.ui.platform.ClipboardContent
import com.lumina.ui.text.describe
import com.lumina.ui.viewmodel.session.SessionFeatureTestEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionObserverClipboardTest {
    private class Engine(val productionChannels: RustStreamChannels? = null) : SessionFeatureTestEngine() {
        val incoming = MutableSharedFlow<ClipboardPayload>()
        val initialDelivered = CompletableDeferred<Unit>()
        val processed = Channel<ClipboardPayload>(Channel.UNLIMITED)
        val audio = MutableSharedFlow<AudioFrame>()
        val sent = CopyOnWriteArrayList<ClipboardPayload>()
        val attempts = CopyOnWriteArrayList<ClipboardPayload>()
        val attempted = Channel<ClipboardPayload>(Channel.UNLIMITED)
        val outcomes = ConcurrentLinkedQueue<Result<Unit>>()
        val delivered = Channel<ClipboardPayload>(Channel.UNLIMITED)
        val clipboardSubscriptionCount get() = productionChannels?.clipboard?.subscriptionCount ?: incoming.subscriptionCount
        override fun observeClipboard() = flow {
            initialDelivered.complete(Unit)
            (productionChannels?.clipboard ?: incoming).collect {
                emit(it)
                processed.send(it)
            }
        }
        override fun observeRemoteAudio() = audio
        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> {
            attempts += data
            attempted.send(data)
            val result = outcomes.poll() ?: Result.success(Unit)
            if (result.isSuccess) {
                sent += data
                delivered.send(data)
            }
            return result
        }
    }

    private class Fixture(
        scope: CoroutineScope,
        val engine: Engine = Engine(),
        onAudio: suspend (AudioFrame, SessionFramePublication.Lease) -> Unit = { _, _ -> },
    ) {
        val local = MutableSharedFlow<ClipboardContent>()
        val processedLocal = Channel<ClipboardContent>(Channel.UNLIMITED)
        val permitted = AtomicBoolean(true)
        val writes = CopyOnWriteArrayList<String>()
        val images = CopyOnWriteArrayList<ClipboardContent>()
        val written = Channel<String>(Channel.UNLIMITED)
        val observer = SessionEngineObserver(
            scope, onFrameCaptured = { _, _ -> }, onMetrics = {}, onHostIdle = {}, onFrame = { _, _, _, _ -> },
            onDisplays = { _, _, _ -> }, onClipboardPreview = { text, _ -> written.send(text.describe()) }, onFileTransfer = { _, _ -> },
            onRemoteAudio = onAudio, onCollabCursor = {}, onClipboardSyncActive = {}, onChat = {}, onConnectionEvent = { _, _ -> },
            clipboardChanges = {
                flow {
                    local.collect {
                        emit(it)
                        processedLocal.send(it)
                    }
                }
            }, writeText = writes::add, writeContent = images::add,
            clipboardPermitted = permitted::get,
        )
        suspend fun start() {
            observer.observe(engine) { ViewportPreset.Full }
            withTimeout(5_000) {
                engine.initialDelivered.await()
                local.subscriptionCount.first { it > 0 }
                engine.clipboardSubscriptionCount.first { it > 0 }
            }
        }
    }

    @Test fun actualObserverPreservesLocalWhitespaceAndDeduplicatesOnlyExactRepeats() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        try {
            fixture.start()
            for (text in listOf("x", " x ", "x\n", "\t \n")) {
                fixture.local.emit(ClipboardContent.Text(text))
                assertEquals(text, withTimeout(5_000) { fixture.engine.delivered.receive().text })
                fixture.local.emit(ClipboardContent.Text(text))
            }
            fixture.local.emit(ClipboardContent.Text("final"))
            assertEquals("final", withTimeout(5_000) { fixture.engine.delivered.receive().text })
            assertEquals(listOf("x", " x ", "x\n", "\t \n", "final"), fixture.engine.sent.map { it.text })
            assertTrue(fixture.writes.isEmpty(), "Without a received event the local clipboard must stay unchanged")
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun firstRealNativeClipboardCopyImmediatelyAfterConnectingIsDelivered() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val channels = RustStreamChannels()
        // No replay: a previous pre-observer callback cannot justify dropping
        // the first genuine copy once the subscriber has attached.
        channels.emitClipboardText("pre-observer notification")
        val fixture = Fixture(scope, Engine(channels))
        try {
            fixture.start()
            channels.emitClipboardText("  first real copy\n")
            assertEquals("  first real copy\n", withTimeout(5_000) { fixture.written.receive() })
            assertEquals(listOf("  first real copy\n"), fixture.writes.toList())
            assertTrue(fixture.engine.sent.isEmpty(), "The received copy is not echoed back")
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun actualObserverPreservesRemoteWhitespaceAndDoesNotEchoItBack() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        try {
            fixture.start()
            for (text in listOf(" x ", "x", "x\n", "\t \n")) {
                fixture.engine.incoming.emit(ClipboardPayload(text = text))
                assertEquals(text, withTimeout(5_000) { fixture.written.receive() })
                fixture.engine.incoming.emit(ClipboardPayload(text = text))
                fixture.local.emit(ClipboardContent.Text(text))
            }
            fixture.engine.incoming.emit(ClipboardPayload(text = "final"))
            assertEquals("final", withTimeout(5_000) { fixture.written.receive() })
            assertEquals(listOf(" x ", "x", "x\n", "\t \n", "final"), fixture.writes.toList())
            assertTrue(fixture.engine.sent.isEmpty(), "An exact remote clipboard echo must stay local")
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun aLocalTextCopyImmediatelyAfterRemoteClipboardUpdateIsNotLost() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        try {
            fixture.start()
            fixture.engine.incoming.emit(ClipboardPayload(text = "host text"))
            assertEquals("host text", withTimeout(5_000) { fixture.written.receive() })
            fixture.local.emit(ClipboardContent.Text("host text"))
            fixture.local.emit(ClipboardContent.Text("new local text"))
            assertEquals("new local text", withTimeout(5_000) { fixture.engine.delivered.receive().text })
            assertEquals(listOf("new local text"), fixture.engine.sent.map { it.text })
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun transientSendFailureRetriesTheSameCopyWithoutASecondClipboardChange() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        try {
            fixture.start()
            fixture.engine.outcomes.add(Result.failure(IllegalStateException("network interrupted")))
            fixture.local.emit(ClipboardContent.Text("  keep this exact copy\n"))
            assertEquals("  keep this exact copy\n", withTimeout(5_000) { fixture.engine.delivered.receive().text })
            assertEquals(listOf("  keep this exact copy\n", "  keep this exact copy\n"), fixture.engine.attempts.map { it.text })
            assertEquals(1, fixture.engine.sent.size)
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun failedSendDoesNotPoisonEchoMarkersAndRemoteUpdateRetiresItsRetry() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        try {
            fixture.start()
            fixture.engine.outcomes.add(Result.failure(IllegalStateException("network interrupted")))
            fixture.local.emit(ClipboardContent.Text("not admitted"))
            withTimeout(5_000) { fixture.engine.attempted.receive() }
            fixture.engine.incoming.emit(ClipboardPayload(text = "not admitted"))
            assertEquals("not admitted", withTimeout(5_000) { fixture.written.receive() })
            fixture.local.emit(ClipboardContent.Text("replacement"))
            assertEquals("replacement", withTimeout(5_000) { fixture.engine.delivered.receive().text })
            assertEquals(listOf("replacement"), fixture.engine.sent.map { it.text })
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun unsupportedOrDeniedClipboardSendDoesNotRetryOrPoisonTheNextCopy() = runBlocking {
        for (error in listOf(UnsupportedProtocolOperation("not supported"), DeniedProtocolOperation("not allowed"))) {
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val fixture = Fixture(scope)
            try {
                fixture.start()
                fixture.engine.outcomes.add(Result.failure(error))
                fixture.local.emit(ClipboardContent.Text("denied"))
                withTimeout(5_000) { fixture.processedLocal.receive() }
                fixture.local.emit(ClipboardContent.Text("allowed new copy"))
                assertEquals("allowed new copy", withTimeout(5_000) { fixture.engine.delivered.receive().text })
                assertEquals(listOf("denied", "allowed new copy"), fixture.engine.attempts.map { it.text })
            } finally {
                fixture.observer.stopObserving()
                scope.cancel()
            }
        }
    }

    @Test fun permissionRevocationBlocksClipboardTrafficInBothDirections() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        try {
            fixture.start()
            fixture.permitted.set(false)
            fixture.local.emit(ClipboardContent.Text("private local"))
            fixture.engine.incoming.emit(ClipboardPayload(text = "private remote"))
            withTimeout(5_000) {
                fixture.processedLocal.receive()
                fixture.engine.processed.receive()
            }
            assertTrue(fixture.engine.sent.isEmpty())
            assertTrue(fixture.writes.isEmpty())
            fixture.permitted.set(true)
            fixture.local.emit(ClipboardContent.Text("allowed"))
            assertEquals("allowed", withTimeout(5_000) { fixture.engine.delivered.receive().text })
            assertEquals(listOf("allowed"), fixture.engine.sent.map { it.text })
            assertTrue(fixture.writes.isEmpty())
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun inFlightAudioCarriesARetiredLeaseAfterObservationStops() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val admitted = AtomicBoolean(false)
        val fixture = Fixture(scope) { _, lease ->
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            admitted.set(lease.isCurrent)
            finished.countDown()
        }
        try {
            fixture.start()
            withTimeout(5_000) { fixture.engine.audio.subscriptionCount.first { it > 0 } }
            fixture.engine.audio.emit(AudioFrame(ByteArray(4), 48_000, 2, 1))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            fixture.observer.stopObserving()
            release.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertFalse(admitted.get(), "The recorder must check this lease inside its lifecycle mutex")
        } finally {
            release.countDown()
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun distinctImageImmediatelyAfterRemoteTextIsDelivered() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        try {
            fixture.start()
            fixture.engine.incoming.emit(ClipboardPayload(text = "host text"))
            withTimeout(5_000) { fixture.written.receive() }
            fixture.local.emit(ClipboardContent.Image(byteArrayOf(1, 2), "copy.png", "image/png"))
            withTimeout(5_000) { fixture.processedLocal.receive() }
            assertEquals(1, fixture.engine.sent.size)
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun remoteTextCanBeCopiedAgainAfterSendingAnImage() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        try {
            fixture.start()
            fixture.engine.incoming.emit(ClipboardPayload(text = "host text"))
            withTimeout(5_000) { fixture.written.receive() }
            fixture.local.emit(ClipboardContent.Image(byteArrayOf(1, 2), "copy.png", "image/png"))
            withTimeout(5_000) { fixture.processedLocal.receive() }
            fixture.local.emit(ClipboardContent.Text("host text"))
            withTimeout(5_000) { fixture.processedLocal.receive() }
            assertEquals(2, fixture.engine.sent.size)
            assertEquals("host text", fixture.engine.sent.last().text)
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun imageHashCollisionsDoNotSuppressDistinctLocalCopies() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        try {
            fixture.start()
            for (bytes in listOf(byteArrayOf(0, 31), byteArrayOf(1, 0))) {
                fixture.local.emit(ClipboardContent.Image(bytes, "copy.png", "image/png"))
                withTimeout(5_000) { fixture.processedLocal.receive() }
            }
            assertEquals(2, fixture.engine.sent.size)
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun remoteImageCanBeCopiedAgainAfterSendingText() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        val bytes = byteArrayOf(1, 2)
        try {
            fixture.start()
            fixture.engine.incoming.emit(ClipboardPayload(imageBytes = bytes, imageMimeType = "image/png"))
            withTimeout(5_000) { fixture.engine.processed.receive() }
            fixture.local.emit(ClipboardContent.Text("local text"))
            withTimeout(5_000) { fixture.processedLocal.receive() }
            fixture.local.emit(ClipboardContent.Image(bytes, "copy.png", "image/png"))
            withTimeout(5_000) { fixture.processedLocal.receive() }
            assertEquals(2, fixture.engine.sent.size)
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun aHostEchoOfALocalImageDoesNotRewriteTheLocalClipboard() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val fixture = Fixture(scope)
        val bytes = byteArrayOf(1, 2)
        try {
            fixture.start()
            fixture.local.emit(ClipboardContent.Image(bytes, "copy.png", "image/png"))
            withTimeout(5_000) { fixture.processedLocal.receive() }
            fixture.engine.incoming.emit(ClipboardPayload(imageBytes = bytes, imageMimeType = "image/png"))
            withTimeout(5_000) { fixture.engine.processed.receive() }
            assertTrue(fixture.images.isEmpty(), "An image echo must not rewrite the clipboard or show a received-copy notification")
        } finally {
            fixture.observer.stopObserving()
            scope.cancel()
        }
    }
}
