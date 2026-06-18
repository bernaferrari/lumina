package com.luminaflex.ui.platform

import java.security.MessageDigest

actual fun sha256Bytes(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)