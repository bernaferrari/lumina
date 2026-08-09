package com.luminaflex.engine.vnc

/** Bidirectional image clipboard for macOS VNC targets over SSH+SFTP. */
internal object VncSshClipboardImage {
    const val REMOTE_CLIP_PATH = "/tmp/.lumina-flex-clip.png"
    const val MAX_BYTES = 10L * 1024L * 1024L

    val exportToRemoteScript: String =
        """
        osascript -e 'try' \
          -e 'set p to POSIX file "$REMOTE_CLIP_PATH"' \
          -e 'set d to the clipboard as «class PNGf»' \
          -e 'set f to open for access p with write permission' \
          -e 'write d to f' \
          -e 'close access f' \
          -e 'return (length of d)' \
          -e 'on error' \
          -e 'return 0' \
          -e 'end try'
        """.trimIndent().replace("\n", " ")

    fun sendScript(localPath: String, ext: String): String {
        val clipboardClass = if (ext == "png") "PNGf" else "JPEG"
        return """osascript -e 'set the clipboard to (read (POSIX file "$localPath") as «class $clipboardClass»)'"""
    }
}
