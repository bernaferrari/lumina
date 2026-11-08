package com.lumina.engine.protocol

import com.lumina.domain.model.Capability
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.runtime.GeneratedRuntimeIdentity
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.engine.rust.RustEngineBridge
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.test.Test
import kotlin.test.assertTrue

/** Explicit opt-in. Reads video/metadata only; never requests a control lease. */
class NativeSoakAcceptanceTest {
    @Test
    fun movingVideoAndMetadataStayLiveWithBoundedResources() = runBlocking {
        val duration = System.getenv("LUMINA_ACCEPTANCE_SOAK_SECONDS")?.toLong()
        assumeTrue("Requires a bounded moving fixture and verified host runtime", duration != null)
        val linux = System.getProperty("os.name").contains("Linux")
        require(linux || System.getProperty("os.name").contains("Mac")) { "Resource sampler requires Linux or macOS" }
        val seconds = requireNotNull(duration).also { require(it in 30..86400) }
        val address = requireNotNull(System.getenv("LUMINA_ACCEPTANCE_HOST"))
        val identity = Path.of(requireNotNull(System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")))
        val output = Path.of(requireNotNull(System.getenv("LUMINA_ACCEPTANCE_SOAK_LOG")))
        val frameGapLimitMs = System.getenv("LUMINA_ACCEPTANCE_FRAME_GAP_LIMIT_MS")?.toLong()?.also {
            require(it in 17..1000)
        } ?: 1000L
        val callbackThreadRateLimit = System.getenv("LUMINA_ACCEPTANCE_CALLBACK_THREAD_RATE_LIMIT")?.toDouble()?.also {
            require(it.isFinite() && it > 0)
        }
        Files.createDirectories(output.toAbsolutePath().parent)
        NativeLibraryLoader.ensureLoaded()
        val engine = LuminaProtocolEngine(RustEngineBridge())
        val caps = Capability(videoCodec = VideoCodec.H264, maxFps = 60, maxResolution = Resolution.HD_1080P)
        val frames = AtomicLong()
        val lastFrame = AtomicLong()
        val maxGap = AtomicLong()
        val startedObserving = System.nanoTime()
        val largestGap = AtomicReference(FrameGap(0, 0, 0))
        val metrics = AtomicReference(StreamMetrics())
        val metricsObserver = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            engine.observeMetrics().collect { metrics.set(it) }
        }
        // Process sampling must never block this collector: SharedFlow coalesces
        // notices while its subscriber is parked, fabricating a picture gap.
        val observer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            var previousSourceTimestamp = 0L
            engine.observeVideoFrames().collect { frame ->
                assertTrue(frame.width == 1920 && frame.height == 1080, "Soak requires the agreed 1080p profile")
                val now = System.nanoTime()
                val previous = lastFrame.getAndSet(now)
                if (previous != 0L) {
                    val gap = now - previous
                    maxGap.accumulateAndGet(gap, ::max)
                    if (gap > largestGap.get().arrivalGapNs) {
                        largestGap.set(FrameGap(gap, frame.timestampUs - previousSourceTimestamp, (now - startedObserving) / 1_000_000))
                    }
                }
                previousSourceTimestamp = frame.timestampUs
                frames.incrementAndGet()
            }
        }
        Files.newBufferedWriter(output).use { log ->
            try {
                val initial = launch(start = CoroutineStart.UNDISPATCHED) {
                    withTimeout(15_000) { engine.observeVideoFrames().first() }
                }
                engine.connect(
                    NegotiatedSession(
                        sessionId = "view-soak-${UUID.randomUUID()}",
                        role = SessionRole.VIEWER,
                        hostCapabilities = caps,
                        clientCapabilities = caps,
                        agreed = caps,
                        hostAddress = address,
                        certPath = identity.resolve("cert.der").toString(),
                        e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
                    ),
                ).getOrThrow()
                initial.join()
                val started = System.nanoTime()
                val initialStartedThreads = ManagementFactory.getThreadMXBean().totalStartedThreadCount
                val warmup = minOf(300, seconds / 3)
                var baselineRss = 0L
                var baselineThreads = 0
                var previousFrames = frames.get()
                var previousSample = started
                while ((System.nanoTime() - started) / 1_000_000_000 < seconds) {
                    delay(minOf(15_000, seconds * 1000 - (System.nanoTime() - started) / 1_000_000).coerceAtLeast(1))
                    assertTrue(engine.isConnected, "Native connection ended")
                    withTimeout(5000) { engine.fetchDesktopCompanion().getOrThrow() }
                    val now = System.nanoTime()
                    val elapsed = (now - started) / 1_000_000_000
                    val count = frames.get()
                    val fps = (count - previousFrames) * 1_000_000_000.0 / (now - previousSample)
                    val (rss, threads) = withContext(Dispatchers.IO) {
                        val pid = ProcessHandle.current().pid().toString()
                        val sampledRss = ps("-p", pid, "-o", "rss=").trim().toLong() * 1024
                        val sampledThreads = if (linux) {
                            ps("-p", pid, "-o", "nlwp=").trim().toInt()
                        } else {
                            ps("-M", "-p", pid, "-o", "pid=").lineSequence().count { it.isNotBlank() }
                        }
                        sampledRss to sampledThreads
                    }
                    if (elapsed <= warmup || baselineRss == 0L) {
                        baselineRss = max(baselineRss, rss)
                        baselineThreads = max(baselineThreads, threads)
                    }
                    val startedThreads = ManagementFactory.getThreadMXBean().totalStartedThreadCount - initialStartedThreads
                    val stream = metrics.get()
                    val sample = Sample(
                        elapsed, count, fps, rss, threads, maxGap.get() / 1_000_000, startedThreads,
                        largestGap.get(), stream.deliveredFps, stream.decodedFps, stream.frameAgeMs, stream.queueDepth,
                    )
                    log.appendLine(Json.encodeToString(sample))
                    log.flush()
                    println("native_soak ${Json.encodeToString(sample)}")
                    assertTrue(fps >= 48, "Moving 60fps fixture produced only $fps observed frame notices/s")
                    if (callbackThreadRateLimit != null && elapsed >= 15) {
                        assertTrue(
                            startedThreads.toDouble() / elapsed <= callbackThreadRateLimit,
                            "Native callbacks started $startedThreads JVM threads in ${elapsed}s",
                        )
                    }
                    val gapLimitNs = frameGapLimitMs * 1_000_000
                    assertTrue(
                        (now - lastFrame.get()) < gapLimitNs && maxGap.get() < gapLimitNs,
                        "Video exceeded the ${frameGapLimitMs}ms frame gap budget",
                    )
                    if (elapsed > warmup) {
                        assertTrue(rss <= baselineRss + 128 * 1024 * 1024, "Viewer RSS grew beyond the warmed 128MiB budget")
                        assertTrue(threads <= baselineThreads + 8, "Viewer threads grew beyond the warmed budget")
                    }
                    previousFrames = count
                    previousSample = now
                }
                println(
                    "native_soak passed seconds=$seconds revision=${GeneratedRuntimeIdentity.provider.expectedIdentity()?.sourceRevision} control_acquired=false",
                )
            } finally {
                withContext(NonCancellable) {
                    observer.cancelAndJoin()
                    metricsObserver.cancelAndJoin()
                    engine.disconnect().getOrThrow()
                }
            }
        }
    }

    private fun ps(vararg arguments: String): String {
        val process = ProcessBuilder(listOf("ps") + arguments).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { "Could not read viewer process resources" }
        return output
    }

    @Serializable
    private data class Sample(
        val elapsedSeconds: Long,
        val observedFrames: Long,
        val observedFps: Double,
        val rssBytes: Long,
        val threads: Int,
        val maxFrameGapMs: Long,
        val startedThreads: Long,
        val largestFrameGap: FrameGap,
        val deliveredFps: Double,
        val decodedFps: Double,
        val frameAgeMs: Double,
        val queueDepth: Int,
    )

    @Serializable
    private data class FrameGap(val arrivalGapNs: Long, val sourceTimestampDeltaUs: Long, val elapsedMs: Long)
}
