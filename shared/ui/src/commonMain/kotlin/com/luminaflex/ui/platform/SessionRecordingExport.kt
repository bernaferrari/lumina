package com.luminaflex.ui.platform

/** Best-effort MP4 export after a `.lrec` capture stops (desktop/ffmpeg, Android, iOS). */
expect fun exportSessionRecording(recordingDir: String): String?
