package com.lumina.ui.platform

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

internal var clipboardContext: Context? = null

fun initClipboardContext(context: Context) {
    clipboardContext = context.applicationContext
}

/** Rotates one-shot clipboard cache files: superseded siblings sharing [prefix] are deleted once [current] exists. */
internal fun deleteSupersededClipboardCacheFiles(current: File, prefix: String) {
    current.parentFile
        ?.listFiles { file -> file.isFile && file.name.startsWith(prefix) && file != current }
        ?.forEach { file -> file.delete() }
}

actual fun readClipboardText(): String? {
    val context = clipboardContext ?: return null
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    val clip = manager?.primaryClip ?: return null
    if (clip.itemCount == 0) return null
    return clip.getItemAt(0).coerceToText(context)?.toString()
}

actual fun writeClipboardText(text: String, sensitive: Boolean) {
    val context = clipboardContext ?: return
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText("lumina", text)
    if (sensitive) {
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    manager.setPrimaryClip(clip)
}

actual fun writeClipboardContent(content: ClipboardContent) {
    when (content) {
        is ClipboardContent.Text -> writeClipboardText(content.value)
        is ClipboardContent.Image -> {
            val context = clipboardContext ?: return
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val cacheFile = File(context.cacheDir, "lumina_clip_${System.currentTimeMillis()}_${content.fileName}")
            cacheFile.writeBytes(content.bytes)
            deleteSupersededClipboardCacheFiles(cacheFile, "lumina_clip_")
            val uri =
                FileProvider.getUriForFile(
                    context,
                    "com.lumina.app.FileKitFileProvider",
                    cacheFile,
                )
            val clip = ClipData.newUri(context.contentResolver, "lumina", uri)
            manager.setPrimaryClip(clip)
            context.grantUriPermission(
                context.packageName,
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
    }
}

internal actual val systemConfirmsCopies: Boolean = android.os.Build.VERSION.SDK_INT >= 33
