package com.luminaflex.engine.vnc

/** Image clipboard over SSH+SFTP for Windows VNC targets (legacy servers without Extended Clipboard). */
internal object VncWindowsClipboardImage {
    const val REMOTE_CLIP_PATH = "C:/Windows/Temp/lumina-flex-clip.png"
    const val MAX_BYTES = 10L * 1024L * 1024L

    val exportToRemoteScript: String =
        """
        powershell -NoProfile -Command "
        Add-Type -AssemblyName System.Windows.Forms,System.Drawing;
        `${'$'}img = [System.Windows.Forms.Clipboard]::GetImage();
        if (`${'$'}img) {
          `${'$'}img.Save('$REMOTE_CLIP_PATH', [System.Drawing.Imaging.ImageFormat]::Png);
          Write-Output `${'$'}img.Width
        } else { Write-Output 0 }
        "
        """.trimIndent().replace("\n", " ")

    fun sendScript(localPath: String): String =
        """
        powershell -NoProfile -Command "
        Add-Type -AssemblyName System.Windows.Forms,System.Drawing;
        `${'$'}img = [System.Drawing.Image]::FromFile('$localPath');
        [System.Windows.Forms.Clipboard]::SetImage(`${'$'}img)
        "
        """.trimIndent().replace("\n", " ")
}
