package com.lumina.engine.files

/** A reader for authentic, already received local data; never an arbitrary file path. */
interface ReceivedFileSource {
    val name: String
    val size: Long

    /** Sequential reads with independent offsets. At most 64 KiB; empty means EOF. */
    fun readChunk(maxBytes: Int): ByteArray

    /** Fails after source replacement, local receipt eviction or reader close. */
    fun validate()
    fun close()
}
