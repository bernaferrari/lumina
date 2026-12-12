package com.lumina.ui.platform

import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionRecorderStorageTest {
    @Test
    fun compressedFramesUseEncodedBudgetAndPlayBackThroughBothReaders() {
        val width = 1920
        val height = 1080
        val jpeg = java.io.ByteArrayOutputStream().use { bytes ->
            javax.imageio.ImageIO.write(
                java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB),
                "jpeg",
                bytes,
            )
            bytes.toByteArray()
        }
        val storage = SessionRecorderStorage(Files.createTempDirectory("lumina-jpeg").toString(), encodeJpeg = { _, _, _ -> jpeg })
        val pixels = ByteArray(width * height * 4)
        storage.start("host")
        repeat(90) { index -> storage.recordVideoFrame(VideoFrame(width, height, index * 33_333L, pixels, width * 4)) }
        assertFalse(storage.reachedSizeLimit())
        val dir = assertNotNull(storage.stop())
        val frames = assertNotNull(SessionRecordingLrecReader.indexVideoFrames(dir))
        assertEquals(90, frames.size)
        val last = assertNotNull(SessionRecordingLrecReader.readIndexedVideoFrame(dir, frames.last()))
        assertEquals(89 * 33_333L, last.timestampUs)
        assertEquals(pixels.size, last.rgba.size)
        assertEquals(0xff.toByte(), last.rgba[3])

        storage.start("short")
        storage.recordVideoFrame(VideoFrame(width, height, 42, pixels, width * 4))
        var streamed = 0
        assertTrue(
            SessionRecordingLrecReader.forEachVideoFrame(assertNotNull(storage.stop())) {
                assertEquals(42L, it.timestampUs)
                streamed++
            },
        )
        assertEquals(1, streamed)
    }

    @Test
    fun recordingTimelineHoldsTheDisplayedFrameAcrossIdleTime() {
        val frames = listOf(100L, 1_000L, 1_000L, 9_000L).map { LrecFrameIndex(0, it, 1, 1, 4, 4) }
        assertEquals(0, com.lumina.ui.components.session.recordingFrameAt(frames, 100))
        assertEquals(2, com.lumina.ui.components.session.recordingFrameAt(frames, 4_550))
        assertEquals(3, com.lumina.ui.components.session.recordingFrameAt(frames, 9_000))
    }

    @Test
    fun reachingTheTrackLimitPreservesTheCompleteCapturedPrefix() {
        val directory = Files.createTempDirectory("lumina-recording-bounded").toString()
        val storage = SessionRecorderStorage(directory, maxTrackBytes = 60, maxFrameBytes = 32)
        storage.start("host")
        storage.recordAudioFrame(AudioFrame(byteArrayOf(1, 2, 3, 4), 48_000, 1, 1))
        repeat(2) { index ->
            storage.recordVideoFrame(VideoFrame(1, 1, index.toLong(), ByteArray(4) { index.toByte() }, 4))
        }
        assertFalse(storage.reachedSizeLimit())
        storage.recordVideoFrame(VideoFrame(1, 1, 2, ByteArray(4), 4))
        assertTrue(storage.reachedSizeLimit())
        storage.recordVideoFrame(VideoFrame(1, 1, 3, ByteArray(4), 4))
        val recording = assertNotNull(storage.stop())
        assertEquals(2, assertNotNull(SessionRecordingLrecReader.indexVideoFrames(recording)).size)
        assertEquals(61L, java.io.File(recording, "video.lrec").length())
        assertContentEquals(byteArrayOf(1, 2, 3, 4), assertNotNull(SessionRecordingLrecReader.readAudio(recording)).pcm)
        assertTrue(storage.reachedSizeLimit(), "stop retains the reason until the next capture")
        storage.start("host")
        assertFalse(storage.reachedSizeLimit())
        storage.stop()
    }

    @Test
    fun fillingTheExactBudgetStopsWithoutWaitingForAnotherFrame() {
        val storage = SessionRecorderStorage(Files.createTempDirectory("lumina-recording-exact").toString(), maxTrackBytes = 56)
        storage.start("host")
        repeat(2) { index -> storage.recordVideoFrame(VideoFrame(1, 1, index.toLong(), ByteArray(4), 4)) }
        assertTrue(storage.reachedSizeLimit())
        assertEquals(2, assertNotNull(SessionRecordingLrecReader.indexVideoFrames(assertNotNull(storage.stop()))).size)
    }

    @Test
    fun audioLimitPreservesBothTracksAndDoesNotPublishAnEmptyVideo() {
        val storage = SessionRecorderStorage(Files.createTempDirectory("lumina-recording-audio-limit").toString(), maxTrackBytes = 60)
        storage.start("host")
        storage.recordVideoFrame(VideoFrame(1, 1, 1, ByteArray(4), 4))
        repeat(3) { index -> storage.recordAudioFrame(AudioFrame(ByteArray(4), 48_000, 1, index.toLong())) }
        assertTrue(storage.reachedSizeLimit())
        val recording = assertNotNull(storage.stop())
        assertEquals(1, assertNotNull(SessionRecordingLrecReader.indexVideoFrames(recording)).size)
        assertEquals(8, assertNotNull(SessionRecordingLrecReader.readAudio(recording)).pcm.size)

        val tooSmall = SessionRecorderStorage(Files.createTempDirectory("lumina-recording-no-frame").toString(), maxTrackBytes = 16)
        tooSmall.start("host")
        tooSmall.recordVideoFrame(VideoFrame(1, 1, 1, ByteArray(4), 4))
        assertTrue(tooSmall.reachedSizeLimit())
        assertNull(tooSmall.stop())
    }

    @Test
    fun concurrentAudioAndVideoCallbacksCannotInterleaveTrackHeaders() {
        val storage = SessionRecorderStorage(Files.createTempDirectory("lumina-recording-concurrent").toString())
        storage.start("host")
        val start = java.util.concurrent.CountDownLatch(1)
        val failures = java.util.concurrent.ConcurrentLinkedQueue<Throwable>()
        val workers = List(4) { worker ->
            Thread {
                try {
                    start.await()
                    repeat(500) { index ->
                        val timestamp = (worker * 500 + index).toLong()
                        storage.recordVideoFrame(VideoFrame(1, 1, timestamp, ByteArray(4), 4))
                        storage.recordAudioFrame(AudioFrame(ByteArray(4), 48_000, 1, timestamp))
                    }
                } catch (error: Throwable) {
                    failures.add(error)
                }
            }.apply { start() }
        }
        start.countDown()
        workers.forEach {
            it.join(10_000)
            assertFalse(it.isAlive, "recording callback deadlocked")
        }
        assertTrue(failures.isEmpty(), failures.joinToString())
        val recording = assertNotNull(storage.stop())
        assertEquals(2000, assertNotNull(SessionRecordingLrecReader.indexVideoFrames(recording)).size)
        assertEquals(8000, assertNotNull(SessionRecordingLrecReader.readAudio(recording)).pcm.size)
    }

    @Test
    fun recordingTheSameHostTwicePreservesBothCaptures() {
        val directory = Files.createTempDirectory("lumina-recording-test").toString()
        val storage = SessionRecorderStorage(directory)
        storage.start("same-host")
        storage.recordVideoFrame(VideoFrame(1, 1, 1, byteArrayOf(1, 2, 3, 4), 4))
        val first = assertNotNull(storage.stop())
        val original = java.io.File(first, "video.lrec").readBytes()
        storage.start("same-host")
        storage.recordVideoFrame(VideoFrame(1, 1, 2, byteArrayOf(5, 6, 7, 8), 4))
        val second = assertNotNull(storage.stop())
        assertNotEquals(first, second)
        assertContentEquals(original, java.io.File(first, "video.lrec").readBytes())
        assertTrue(java.io.File(second, "video.lrec").isFile)
    }

    @Test
    fun recorderOutputIsReadableWithTimingAudioAndRowPadding() {
        val storage = SessionRecorderStorage(Files.createTempDirectory("lumina-recording-read").toString())
        storage.start("host")
        val padded = byteArrayOf(1, 2, 3, 4, 99, 99, 99, 99, 5, 6, 7, 8, 99, 99, 99, 99)
        storage.recordVideoFrame(VideoFrame(1, 2, 123, padded, 8))
        storage.recordAudioFrame(AudioFrame(byteArrayOf(1, 2, 3, 4), 48_000, 1, 123))
        val path = assertNotNull(storage.stop())
        val index = assertNotNull(SessionRecordingLrecReader.indexVideoFrames(path)).single()
        val frame = assertNotNull(SessionRecordingLrecReader.readIndexedVideoFrame(path, index))
        assertEquals(123L, frame.timestampUs)
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), frame.rgba)
        assertTrue(SessionRecordingLrecReader.forEachVideoFrame(path) { assertContentEquals(frame.rgba, it.rgba) })
        val audio = assertNotNull(SessionRecordingLrecReader.readAudio(path))
        assertEquals(48_000, audio.sampleRate)
        assertEquals(1, audio.channels)
        assertContentEquals(byteArrayOf(1, 2, 3, 4), audio.pcm)
    }

    @Test
    fun writerOutputExportsToMp4WithAvailableFfmpeg() {
        org.junit.Assume.assumeTrue(
            java.io.File("/opt/homebrew/bin/ffmpeg").canExecute() ||
                runCatching { ProcessBuilder("ffmpeg", "-version").redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0 }
                    .getOrDefault(false),
        )
        val path = Files.createTempDirectory("lumina-recording-export").toFile()
        val storage = SessionRecorderStorage(path.path)
        storage.start("host")
        repeat(2) { index ->
            storage.recordVideoFrame(VideoFrame(2, 2, index * 33_333L, ByteArray(16) { 127 }, 8))
        }
        val recording = assertNotNull(storage.stop())
        val exported = assertNotNull(SessionRecordingExporter.exportToMp4(recording))
        val bytes = java.io.File(exported).readBytes()
        assertTrue(bytes.size > 16)
        assertEquals("ftyp", bytes.copyOfRange(4, 8).decodeToString())
        assertTrue(java.io.File(recording).listFiles().orEmpty().none { it.name.startsWith(".export-") })
    }

    @Test
    fun shortAudioCannotTruncateTheExportedVideo() {
        org.junit.Assume.assumeTrue(java.io.File("/opt/homebrew/bin/ffmpeg").canExecute())
        val storage = SessionRecorderStorage(Files.createTempDirectory("lumina-recording-short-audio").toString())
        storage.start("host")
        repeat(90) { index -> storage.recordVideoFrame(VideoFrame(2, 2, index * 33_333L, ByteArray(16) { 127 }, 8)) }
        storage.recordAudioFrame(AudioFrame(ByteArray(1_920), 48_000, 1, 0))
        val exported = assertNotNull(SessionRecordingExporter.exportToMp4(assertNotNull(storage.stop())))
        val probe = ProcessBuilder(
            "/opt/homebrew/bin/ffprobe", "-v", "error", "-select_streams", "v:0", "-count_frames",
            "-show_entries", "stream=nb_read_frames", "-of", "default=nw=1:nk=1", exported,
        ).redirectErrorStream(true).start()
        assertTrue(probe.waitFor(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0, probe.exitValue())
        assertEquals("90", probe.inputStream.bufferedReader().readText().trim())
    }

    @Test
    fun writerNormalizesBgraPaddingAndLateFrameTimestamps() {
        val storage = SessionRecorderStorage(Files.createTempDirectory("lumina-recording-layout").toString())
        storage.start("host")
        val bgra = byteArrayOf(3, 2, 1, -1, 99, 99, 99, 99, 6, 5, 4, -1)
        storage.recordVideoFrame(VideoFrame(1, 2, 200, bgra, 8, PixelFormat.BGRA))
        storage.recordVideoFrame(VideoFrame(1, 1, 100, byteArrayOf(7, 8, 9, -1), 4))
        val directory = assertNotNull(storage.stop())
        val frames = assertNotNull(SessionRecordingLrecReader.indexVideoFrames(directory))
        assertEquals(listOf(200L, 200L), frames.map { it.timestampUs })
        assertContentEquals(
            byteArrayOf(1, 2, 3, -1, 4, 5, 6, -1),
            assertNotNull(SessionRecordingLrecReader.readIndexedVideoFrame(directory, frames[0])).rgba,
        )
    }

    @Test
    fun indexedPlaybackSeeksToFramesWithoutKeepingPixelPayloads() {
        val storage = SessionRecorderStorage(Files.createTempDirectory("lumina-indexed-recording").toString())
        storage.start("host")
        repeat(4) { index -> storage.recordVideoFrame(VideoFrame(1, 1, 500_000 + index * 10_000L, ByteArray(4) { index.toByte() }, 4)) }
        val directory = assertNotNull(storage.stop())
        val frames = assertNotNull(SessionRecordingLrecReader.indexVideoFrames(directory))
        assertEquals(4, frames.size)
        for (index in listOf(3, 0, 2, 1)) {
            val frame = assertNotNull(SessionRecordingLrecReader.readIndexedVideoFrame(directory, frames[index]))
            assertEquals(frames[index].timestampUs, frame.timestampUs)
            assertContentEquals(ByteArray(4) { index.toByte() }, frame.rgba)
        }
        java.io.File(directory, "video.lrec").writeBytes("invalid".toByteArray())
        assertNull(SessionRecordingLrecReader.readIndexedVideoFrame(directory, frames[0]))
    }

    @Test
    fun portableExportStreamsFramesAndAudioWithRelativeTimingManifest() {
        val storage = SessionRecorderStorage(Files.createTempDirectory("lumina-portable-recording").toString())
        storage.start("host")
        repeat(2) { index ->
            storage.recordVideoFrame(VideoFrame(1, 1, 1_000_000 + index * 10_000L, ByteArray(4) { index.toByte() }, 4))
            storage.recordAudioFrame(AudioFrame(byteArrayOf(1, 2, 3, 4), 48_000, 1, 1_000_000 + index * 10_000L))
        }
        val directory = assertNotNull(storage.stop())
        val exported = java.io.File(assertNotNull(exportSessionRecordingBundle(directory)))
        val manifest = kotlinx.serialization.json.Json.parseToJsonElement(java.io.File(exported, "recording.json").readText()).toString()
        assertTrue(manifest.contains("\"timestamp_us\":0"))
        assertTrue(manifest.contains("\"timestamp_us\":10000"))
        assertContentEquals(ByteArray(4) { 1 }, java.io.File(exported, "000001.rgba").readBytes())
        assertContentEquals(byteArrayOf(1, 2, 3, 4, 1, 2, 3, 4), java.io.File(exported, "audio.pcm").readBytes())
    }

    @Test
    fun malformedRecordingsAreRejectedWithoutThrowing() {
        val path = Files.createTempDirectory("lumina-recording-malformed").toFile()
        java.io.File(path, "video.lrec").writeBytes("LREC1".toByteArray() + byteArrayOf(0, 1))
        assertNull(SessionRecordingLrecReader.indexVideoFrames(path.path))
        assertNull(SessionRecordingExporter.exportToMp4(path.path))
    }

    @Test
    fun failedRecordingIsNeverPublishedAsComplete() {
        val directory = Files.createTempDirectory("lumina-recording-test").toString()
        val storage = SessionRecorderStorage(directory, maxTrackBytes = 64, maxFrameBytes = 32)

        storage.start("bounded")
        assertFailsWith<IllegalArgumentException> {
            storage.recordVideoFrame(
                VideoFrame(
                    width = 1,
                    height = 1,
                    timestampUs = 1,
                    data = ByteArray(33),
                    stride = 4,
                ),
            )
        }

        assertNull(storage.stop())
        assertTrue(java.io.File(directory).walkTopDown().none { it.name == "video.lrec" })
    }

    @Test
    fun completedRecordingPublishesBothTracks() {
        val directory = Files.createTempDirectory("lumina-recording-test").toString()
        val storage = SessionRecorderStorage(directory, maxTrackBytes = 256, maxFrameBytes = 64)

        storage.start("complete")
        storage.recordVideoFrame(VideoFrame(1, 1, 1, ByteArray(4), 4))
        val completed = assertNotNull(storage.stop())
        assertTrue(Files.exists(java.nio.file.Path.of(completed, "video.lrec")))
        assertTrue(Files.exists(java.nio.file.Path.of(completed, "audio.lrec")))
        assertFalse(Files.exists(java.nio.file.Path.of(completed, "video.lrec.part")))
        assertFalse(Files.exists(java.nio.file.Path.of(completed, "audio.lrec.part")))
    }
}
