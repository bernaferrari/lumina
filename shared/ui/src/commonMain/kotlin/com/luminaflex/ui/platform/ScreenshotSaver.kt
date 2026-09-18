package com.luminaflex.ui.platform

/**
 * Encodes a captured screenshot's RGBA pixel buffer to PNG and writes it to a
 * platform-appropriate location (Pictures directory / media store / app files).
 *
 * @param width frame width in pixels.
 * @param height frame height in pixels.
 * @param rgba tightly-or-strided RGBA pixel bytes (one row = [stride] bytes).
 * @param stride bytes per row of the [rgba] buffer (>= width * 4).
 * @return the absolute path of the saved file, or `null` on failure.
 */
expect fun saveScreenshotPng(width: Int, height: Int, rgba: ByteArray, stride: Int): String?

expect fun copyScreenshotPng(width: Int, height: Int, rgba: ByteArray, stride: Int): Boolean
