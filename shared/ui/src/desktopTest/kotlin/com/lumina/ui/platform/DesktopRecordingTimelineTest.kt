package com.lumina.ui.platform

import com.lumina.engine.protocol.VideoFrame
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopRecordingTimelineTest {
    @Test
    fun irregularFrameGapsRetainTheirPresentationTimestamps() {
        withExport(listOf(5_000_000, 5_100_000, 15_000_000)) { frames, duration ->
            assertEquals(listOf(0L, 100_000L, 10_000_000L), frames)
            assertTrue(duration >= BigDecimal("10.03"), "The last frame needs a visible hold: $duration")
        }
    }

    @Test
    fun microsecondIntervalsAreNotRoundedToTheImageDemuxersDefaultRate() {
        withExport(listOf(200_000, 200_001, 200_019, 200_777)) { frames, _ ->
            assertEquals(listOf(0L, 1L, 19L, 777L), frames)
        }
    }

    @Test
    fun aSingleFrameExportsWithAVisibleDurationWithoutDuplicatingIt() {
        withExport(listOf(9_000_000)) { frames, duration ->
            assertEquals(listOf(0L), frames)
            assertTrue(duration >= BigDecimal("0.03"), "A single frame must not be a one-microsecond video: $duration")
        }
    }

    private fun withExport(timestamps: List<Long>, verify: (List<Long>, BigDecimal) -> Unit) {
        val ffmpeg = findBinary("ffmpeg")
        val ffprobe = findBinary("ffprobe")
        assumeTrue("ffmpeg and ffprobe are needed for the actual exporter regression", ffmpeg != null && ffprobe != null)
        val directory = Files.createTempDirectory("lumina-recording-timeline").toFile()
        try {
            val storage = SessionRecorderStorage(directory.path)
            storage.start("timeline-test")
            timestamps.forEach { timestamp ->
                storage.recordVideoFrame(VideoFrame(2, 2, timestamp, ByteArray(16) { 127 }, 8))
            }
            val recording = assertNotNull(storage.stop())
            val exported = assertNotNull(SessionRecordingExporter.exportToMp4(recording))
            val process = ProcessBuilder(
                ffprobe, "-v", "error", "-select_streams", "v:0", "-show_frames",
                "-show_entries", "frame=pts_time:format=duration", "-of", "json", exported,
            ).redirectErrorStream(true).start()
            val output = try {
                assertTrue(process.waitFor(10, TimeUnit.SECONDS), "ffprobe timed out")
                val text = process.inputStream.bufferedReader().readText()
                assertEquals(0, process.exitValue(), text)
                Json.parseToJsonElement(text).jsonObject
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
            val frameTimes = output.getValue("frames").jsonArray.map { frame ->
                BigDecimal(frame.jsonObject.getValue("pts_time").jsonPrimitive.content).movePointRight(6).longValueExact()
            }
            val duration = BigDecimal(output.getValue("format").jsonObject.getValue("duration").jsonPrimitive.content)
            verify(frameTimes, duration)
            assertFalse(File(recording).listFiles().orEmpty().any { it.name.startsWith(".export-") })
        } finally {
            directory.deleteRecursively()
        }
    }

    private fun findBinary(name: String): String? {
        val candidates = listOf(name, "/opt/homebrew/bin/$name", "/usr/local/bin/$name")
        return candidates.firstOrNull { candidate ->
            runCatching {
                val process = ProcessBuilder(candidate, "-version").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                try {
                    process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0
                } finally {
                    if (process.isAlive) process.destroyForcibly()
                }
            }.getOrDefault(false)
        }
    }
}
