package com.lumina.ui.platform

import java.io.File

/**
 * Desktop recordings root. Mirrors the path [SessionRecorder] writes to
 * (`~/.lumina/recordings`); the directory is created lazily by the recorder,
 * so this resolver only computes the path.
 */
actual fun resolveRecordingsDirectory(): String = File(System.getProperty("user.home"), ".lumina/recordings").absolutePath
