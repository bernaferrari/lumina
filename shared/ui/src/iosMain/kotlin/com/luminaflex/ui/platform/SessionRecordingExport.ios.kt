package com.luminaflex.ui.platform

import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * Exports a portable frame bundle on iOS. The previous AVAssetWriter bridge used
 * unstable low-level CoreMedia signatures and did not compile with current Kotlin/Native.
 * Keeping the original RGBA and PCM data is lossless and leaves transcoding to the share target.
 */
actual fun exportSessionRecording(recordingDir: String): String? {
    val frames = SessionRecordingLrecReader.readVideoFrames(recordingDir) ?: return null
    if (frames.isEmpty()) return null
    val audio = SessionRecordingLrecReader.readAudio(recordingDir)
    val exportPath = "$recordingDir/export".toPath()

    return runCatching {
        FileSystem.SYSTEM.createDirectories(exportPath)
        frames.forEachIndexed { index, frame ->
            val fileName = "${index.toString().padStart(6, '0')}.rgba"
            FileSystem.SYSTEM.write(exportPath / fileName) { write(frame.rgba) }
        }
        audio?.pcm?.let { pcm ->
            FileSystem.SYSTEM.write(exportPath / "audio.pcm") { write(pcm) }
        }
        exportPath.toString()
    }.getOrNull()
}
