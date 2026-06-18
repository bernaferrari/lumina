package com.luminaflex.ui.platform

import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.VideoFrame
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
actual class SessionRecorder actual constructor() {
    private var videoOut: DataOutputStream? = null
    private var audioOut: DataOutputStream? = null
    private var sessionDir: File? = null

    actual fun start(sessionId: String) {
        stop()
        val base = File(System.getProperty("user.home"), ".luminaflex/recordings")
        val dir = File(base, sessionId)
        dir.mkdirs()
        sessionDir = dir
        videoOut = DataOutputStream(BufferedOutputStream(FileOutputStream(File(dir, "video.lrec"))))
        audioOut = DataOutputStream(BufferedOutputStream(FileOutputStream(File(dir, "audio.lrec"))))
        videoOut?.writeUTF("LREC1")
        audioOut?.writeUTF("LREC1")
    }

    actual fun recordVideoFrame(frame: VideoFrame) {
        val out = videoOut ?: return
        out.writeLong(frame.timestampUs)
        out.writeInt(frame.width)
        out.writeInt(frame.height)
        out.writeInt(frame.stride)
        out.writeInt(frame.data.size)
        out.write(frame.data)
    }

    actual fun recordAudioFrame(frame: AudioFrame) {
        val out = audioOut ?: return
        out.writeLong(frame.timestampUs)
        out.writeInt(frame.sampleRate)
        out.writeInt(frame.channels)
        out.writeInt(frame.samples.size)
        out.write(frame.samples)
    }

    actual fun stop(): String? {
        videoOut?.flush()
        audioOut?.flush()
        videoOut?.close()
        audioOut?.close()
        videoOut = null
        audioOut = null
        val path = sessionDir?.absolutePath
        sessionDir = null
        return path
    }
}