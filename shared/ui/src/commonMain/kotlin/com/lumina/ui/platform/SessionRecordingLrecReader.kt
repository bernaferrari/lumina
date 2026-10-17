package com.lumina.ui.platform

import kotlinx.coroutines.CancellationException
import okio.Buffer
import okio.BufferedSource
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

internal data class LrecTimedVideoFrame(val timestampUs: Long, val width: Int, val height: Int, val rgba: ByteArray)
internal data class LrecAudio(val pcm: ByteArray, val sampleRate: Int, val channels: Int)
internal data class LrecAudioFrame(val timestampUs: Long, val pcm: ByteArray, val sampleRate: Int, val channels: Int)
internal data class LrecFrameIndex(val offset: Long, val timestampUs: Long, val width: Int, val height: Int, val stride: Int, val size: Int)

/** Shared reader for recorder playback and all platform exporters. */
internal object SessionRecordingLrecReader {
    private const val MAX_FRAME_BYTES = 64L * 1024 * 1024
    private const val MAX_TRACK_BYTES = 512L * 1024 * 1024 + 5
    private const val MAX_INDEX_FRAMES = 100_000

    /** Header-only index: even a large capture retains no decoded frame payloads. */
    fun indexVideoFrames(recordingDir: String): List<LrecFrameIndex>? = try {
        FileSystem.SYSTEM.openReadOnly("$recordingDir/video.lrec".toPath()).use { file ->
            val length = file.size()
            require(length in 5..MAX_TRACK_BYTES)
            file.source().buffer().use { require(it.readUtf8(5) == "LREC1") }
            val frames = mutableListOf<LrecFrameIndex>()
            var offset = 5L
            var timestamp = 0L
            while (offset < length) {
                require(frames.size < MAX_INDEX_FRAMES && length - offset >= 24)
                val bytes = Buffer()
                while (bytes.size < 24) require(file.read(offset + bytes.size, bytes, 24 - bytes.size) > 0)
                val header = readVideoHeader(bytes, offset)
                require(header.timestampUs >= timestamp && header.size.toLong() <= length - offset - 24)
                frames += header
                timestamp = header.timestampUs
                offset += 24 + header.size.toLong()
            }
            frames.takeIf { it.isNotEmpty() }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /** Seek directly to one indexed frame; seeking never rereads preceding payloads. */
    fun readIndexedVideoFrame(recordingDir: String, frame: LrecFrameIndex): LrecTimedVideoFrame? = try {
        FileSystem.SYSTEM.openReadOnly("$recordingDir/video.lrec".toPath()).use { file ->
            require(frame.offset >= 5 && file.size() in 5..MAX_TRACK_BYTES)
            file.source(frame.offset).buffer().use { source ->
                require(readVideoHeader(source, frame.offset) == frame) { "Recording changed after indexing" }
                decodeFrame(frame, source.readByteArray(frame.size.toLong()))
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun readVideoHeader(source: BufferedSource, offset: Long): LrecFrameIndex {
        source.require(24)
        val frame = LrecFrameIndex(offset, source.readLong(), source.readInt(), source.readInt(), source.readInt(), source.readInt())
        require(frame.timestampUs >= 0 && frame.width > 0 && frame.height > 0 && frame.width.toLong() * 4 <= frame.stride)
        require(frame.size.toLong() == frame.stride.toLong() * frame.height && frame.size.toLong() in 1..MAX_FRAME_BYTES)
        return frame
    }

    private fun decodeFrame(frame: LrecFrameIndex, data: ByteArray): LrecTimedVideoFrame {
        val rowBytes = frame.width * 4
        val rgba = if (frame.stride == rowBytes) {
            data
        } else {
            ByteArray(rowBytes * frame.height).also { flattened ->
                for (row in 0 until frame.height) {
                    data.copyInto(flattened, row * rowBytes, row * frame.stride, row * frame.stride + rowBytes)
                }
            }
        }
        return LrecTimedVideoFrame(frame.timestampUs, frame.width, frame.height, rgba)
    }

    /** Streams bounded frames so desktop export never loads the whole track into memory. */
    fun forEachVideoFrame(recordingDir: String, consume: (LrecTimedVideoFrame) -> Unit): Boolean = try {
        val path = "$recordingDir/video.lrec".toPath()
        require(FileSystem.SYSTEM.metadata(path).size in 5..MAX_TRACK_BYTES)
        FileSystem.SYSTEM.source(path).buffer().use { source ->
            require(source.readUtf8(5) == "LREC1")
            while (!source.exhausted()) {
                val header = readVideoHeader(source, 0)
                consume(decodeFrame(header, source.readByteArray(header.size.toLong())))
            }
        }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    fun forEachAudioFrame(recordingDir: String, consume: (LrecAudioFrame) -> Unit): Boolean = try {
        val path = "$recordingDir/audio.lrec".toPath()
        require(FileSystem.SYSTEM.metadata(path).size in 5..MAX_TRACK_BYTES)
        FileSystem.SYSTEM.source(path).buffer().use { source ->
            require(source.readUtf8(5) == "LREC1")
            var sampleRate = 0
            var channels = 0
            while (!source.exhausted()) {
                source.require(20)
                val timestamp = source.readLong()
                val rate = source.readInt()
                val count = source.readInt()
                val size = source.readInt()
                require(timestamp >= 0 && rate in 1..384_000 && count in 1..8 && size.toLong() in 0..MAX_FRAME_BYTES)
                require(size % (count * 2) == 0)
                require(sampleRate == 0 || (sampleRate == rate && channels == count))
                sampleRate = rate
                channels = count
                consume(LrecAudioFrame(timestamp, source.readByteArray(size.toLong()), rate, count))
            }
        }
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }

    fun readAudio(recordingDir: String): LrecAudio? {
        val pcm = Buffer()
        var sampleRate = 0
        var channels = 0
        val valid = forEachAudioFrame(recordingDir) { frame ->
            sampleRate = frame.sampleRate
            channels = frame.channels
            pcm.write(frame.pcm)
        }
        return if (!valid || pcm.size == 0L) null else LrecAudio(pcm.readByteArray(), sampleRate, channels)
    }
}
