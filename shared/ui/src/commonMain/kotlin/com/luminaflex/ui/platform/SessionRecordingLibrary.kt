package com.luminaflex.ui.platform

import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * Absolute directory where finished session recordings (one subdirectory per
 * session, each holding `video.lrec` / `audio.lrec`) are stored. The path is
 * platform-specific and must match the location [SessionRecorder] writes to, so
 * the playback browser finds exactly the captures the recorder produced.
 */
expect fun resolveRecordingsDirectory(): String

/**
 * A discoverable session recording on disk.
 *
 * @param dir Absolute path to the recording directory.
 * @param name Human-readable label (the session directory name).
 */
data class SessionRecording(
    val dir: String,
    val name: String,
)

/**
 * Lists session recordings under [resolveRecordingsDirectory], most-recent first.
 * A directory counts as a recording only when it contains a `video.lrec`; empty
 * or partial directories (e.g. an in-progress capture) are skipped. Returns an
 * empty list when the recordings directory does not exist yet.
 */
fun listSessionRecordings(): List<SessionRecording> {
    val base = resolveRecordingsDirectory().toPath()
    val fs = FileSystem.SYSTEM
    if (!fs.exists(base)) return emptyList()
    return fs.list(base)
        .filter { fs.metadata(it).isDirectory }
        .mapNotNull { dir ->
            val video = dir / "video.lrec"
            if (!fs.exists(video)) return@mapNotNull null
            SessionRecording(dir = dir.toString(), name = dir.name)
        }
        .sortedByDescending { name -> name.name }
}
