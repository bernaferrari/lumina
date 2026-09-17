package com.luminaflex.ui.components.session

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap

internal actual fun decodeCompanionIconBytes(bytes: ByteArray, mimeType: String, maxDimension: Int): ImageBitmap? =
    BitmapFactory.Options().run {
        inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
        if (outWidth !in 1..maxDimension || outHeight !in 1..maxDimension) return@run null
        inJustDecodeBounds = false
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)?.asImageBitmap()
    }
