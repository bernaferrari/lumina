package com.luminaflex.ui.platform

import com.luminaflex.engine.protocol.VideoFrame
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionRecorderStorageTest {
    @Test
    fun failedRecordingIsNeverPublishedAsComplete() {
        val directory = Files.createTempDirectory("lumina-recording-test").toString()
        val storage = SessionRecorderStorage(directory, maxTrackBytes = 64, maxFrameBytes = 32)

        storage.start("bounded")
        storage.recordVideoFrame(
            VideoFrame(
                width = 1,
                height = 1,
                timestampUs = 1,
                data = ByteArray(33),
                stride = 4,
            ),
        )

        assertNull(storage.stop())
        assertFalse(Files.exists(java.nio.file.Path.of(directory, "bounded", "video.lrec")))
    }

    @Test
    fun completedRecordingPublishesBothTracks() {
        val directory = Files.createTempDirectory("lumina-recording-test").toString()
        val storage = SessionRecorderStorage(directory, maxTrackBytes = 256, maxFrameBytes = 64)

        storage.start("complete")
        storage.recordVideoFrame(VideoFrame(1, 1, 1, ByteArray(4), 4))
        assertNotNull(storage.stop())
        assertTrue(Files.exists(java.nio.file.Path.of(directory, "complete", "video.lrec")))
        assertTrue(Files.exists(java.nio.file.Path.of(directory, "complete", "audio.lrec")))
        assertFalse(Files.exists(java.nio.file.Path.of(directory, "complete", "video.lrec.part")))
        assertFalse(Files.exists(java.nio.file.Path.of(directory, "complete", "audio.lrec.part")))
    }
}
