package com.luminaflex.ui.platform

import okio.FileSystem
import okio.Path.Companion.toPath

actual fun exportSessionRecording(recordingDir: String): String? {
    val frames = SessionRecordingLrecReader.readVideoFrames(recordingDir) ?: return null
    val exportDir = "$recordingDir/export"
    val exportPath = exportDir.toPath()
    FileSystem.SYSTEM.createDirectories(exportPath)
    frames.forEachIndexed { index, frame ->
        val framePath = exportPath / "%06d.rgba".format(index)
        FileSystem.SYSTEM.write(framePath) { write(frame.rgba) }
    }
    SessionRecordingLrecReader.readAudioPcm(recordingDir)?.let { pcm ->
        FileSystem.SYSTEM.write(exportPath / "audio.pcm") { write(pcm) }
    }
    return exportDir
}