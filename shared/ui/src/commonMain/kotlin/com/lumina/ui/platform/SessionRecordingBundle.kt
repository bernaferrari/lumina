package com.lumina.ui.platform

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import kotlin.random.Random

/** Lossless portable iOS export; one frame/audio block in memory, with explicit timing and format. */
internal fun exportSessionRecordingBundle(recordingDir: String): String? {
    val frames = SessionRecordingLrecReader.indexVideoFrames(recordingDir) ?: return null
    val fs = FileSystem.SYSTEM
    val directory = recordingDir.toPath() / "export-${Random.nextLong().toULong().toString(16)}"
    var completed = false
    var created = false
    return try {
        fs.createDirectory(directory, mustCreate = true)
        created = true
        fs.sink(directory / "recording.json").buffer().use { manifest ->
            manifest.writeUtf8("{\"format\":\"lumina-rgba-pcm-v1\",\"frames\":[")
            frames.forEachIndexed { index, header ->
                val frame = checkNotNull(SessionRecordingLrecReader.readIndexedVideoFrame(recordingDir, header))
                val name = "${index.toString().padStart(6, '0')}.rgba"
                fs.write(directory / name) { write(frame.rgba) }
                if (index > 0) manifest.writeUtf8(",")
                manifest.writeUtf8(
                    buildJsonObject {
                        put("file", name)
                        put("timestamp_us", frame.timestampUs - frames.first().timestampUs)
                        put("width", frame.width)
                        put("height", frame.height)
                        put("stride", frame.width * 4)
                    }.toString(),
                )
            }
            manifest.writeUtf8("]")
            var sampleRate = 0
            var channels = 0
            if (fs.exists("$recordingDir/audio.lrec".toPath())) {
                fs.sink(directory / "audio.pcm").buffer().use { output ->
                    check(
                        SessionRecordingLrecReader.forEachAudioFrame(recordingDir) { frame ->
                            sampleRate = frame.sampleRate
                            channels = frame.channels
                            output.write(frame.pcm)
                        },
                    ) { "Recording audio could not be read" }
                }
            }
            if (sampleRate > 0) {
                manifest.writeUtf8(",\"audio\":")
                manifest.writeUtf8(
                    buildJsonObject {
                        put("file", "audio.pcm")
                        put("sample_rate", sampleRate)
                        put("channels", channels)
                        put("sample_format", "s16le")
                    }.toString(),
                )
            }
            manifest.writeUtf8("}")
        }
        completed = true
        directory.toString()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    } finally {
        if (created && !completed) runCatching { fs.deleteRecursively(directory) }
    }
}
