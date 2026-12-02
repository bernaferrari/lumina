package com.lumina.ui.components.session

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

internal actual fun decodeRasterBitmap(bytes: ByteArray, maxWidth: Int, maxHeight: Int): ImageBitmap? =
    BitmapFactory.Options().run {
        inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
        if (outWidth !in 1..maxWidth || outHeight !in 1..maxHeight) return@run null
        inJustDecodeBounds = false
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)?.asImageBitmap()
    }
