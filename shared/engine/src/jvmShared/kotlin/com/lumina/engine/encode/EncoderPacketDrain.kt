package com.lumina.engine.encode

import java.nio.ByteBuffer

/** The synchronous MediaCodec output boundary, also exercised without Android. */
internal interface EncoderOutputAccess {
    fun dequeue(info: EncoderOutputInfo): Int
    fun buffer(index: Int): ByteBuffer?
    fun codecSpecificData(): List<ByteBuffer>
    fun release(index: Int)
}

internal class EncoderOutputInfo {
    var offset: Int = 0
    var size: Int = 0
    var presentationTimeUs: Long = 0
    var flags: Int = 0
}

internal class EncoderPacketDrain(mimeType: String) {
    private val configuration = EncoderWireConfiguration(mimeType)
    private val partialBuffers = mutableListOf<ByteArray>()
    private var partialSize = 0
    private var partialTimestampUs = 0L
    private var partialKeyframe = false

    fun reset() {
        configuration.reset()
        resetPartialPicture()
    }

    fun drain(output: EncoderOutputAccess, emit: (ByteArray, Long, Boolean) -> Unit) {
        val info = EncoderOutputInfo()
        while (true) {
            val index = output.dequeue(info)
            when (index) {
                TRY_AGAIN_LATER -> return
                OUTPUT_FORMAT_CHANGED -> {
                    retainConfiguration(output.codecSpecificData())
                    continue
                }
                OUTPUT_BUFFERS_CHANGED -> continue
            }
            check(index >= 0) { "Encoder returned an unknown output status" }
            try {
                if (info.size == 0) continue
                val buffer = checkNotNull(output.buffer(index)) { "Encoder output buffer is unavailable" }
                val sizeLimit = if (info.flags and CODEC_CONFIG != 0) MAX_CONFIGURATION_BYTES else MAX_PACKET_BYTES
                require(
                    info.offset >= 0 &&
                        info.size >= 0 &&
                        info.size <= sizeLimit &&
                        info.size <= buffer.capacity() - info.offset,
                ) {
                    "Encoder returned an invalid output range"
                }
                val payload = ByteArray(info.size)
                buffer.duplicate().apply {
                    clear()
                    position(info.offset)
                    limit(info.offset + info.size)
                }.get(payload)
                if (info.flags and CODEC_CONFIG != 0) {
                    require(payload.size <= MAX_CONFIGURATION_BYTES) { "Encoder configuration is too large" }
                    configuration.retain(payload)
                    continue
                }
                val keyframe = info.flags and KEY_FRAME != 0
                require(info.presentationTimeUs >= 0) { "Encoder returned a negative picture timestamp" }
                emitPicture(payload, info.presentationTimeUs, keyframe, info.flags and PARTIAL_FRAME != 0, emit)
            } finally {
                output.release(index)
            }
        }
    }

    private fun emitPicture(
        payload: ByteArray,
        timestampUs: Long,
        keyframe: Boolean,
        partial: Boolean,
        emit: (ByteArray, Long, Boolean) -> Unit,
    ) {
        if (partialBuffers.isEmpty() && !partial) {
            emit(configuration.picture(payload, keyframe), timestampUs, keyframe)
            return
        }
        if (partialBuffers.isEmpty()) {
            partialTimestampUs = timestampUs
            partialKeyframe = keyframe
        }
        require(timestampUs == partialTimestampUs) { "Encoder changed timestamps inside a partial picture" }
        require(partialBuffers.size < 1024 && payload.size <= MAX_PACKET_BYTES - partialSize) {
            "Encoder partial picture is too large"
        }
        partialBuffers += payload
        partialSize += payload.size
        partialKeyframe = partialKeyframe || keyframe
        if (partial) return
        val picture = ByteArray(partialSize)
        var position = 0
        for (buffer in partialBuffers) {
            buffer.copyInto(picture, position)
            position += buffer.size
        }
        val completeKeyframe = partialKeyframe
        resetPartialPicture()
        emit(configuration.picture(picture, completeKeyframe), timestampUs, completeKeyframe)
    }

    private fun resetPartialPicture() {
        partialBuffers.clear()
        partialSize = 0
        partialTimestampUs = 0
        partialKeyframe = false
    }

    private fun retainConfiguration(buffers: List<ByteBuffer>) {
        if (buffers.isEmpty()) return
        require(buffers.size <= 3) { "Encoder returned too many configuration buffers" }
        var size = 0
        for (buffer in buffers) {
            require(buffer.remaining() <= MAX_CONFIGURATION_BYTES - size) { "Encoder configuration is too large" }
            size += buffer.remaining()
        }
        val bytes = ByteArray(size)
        var offset = 0
        for (buffer in buffers) {
            val count = buffer.remaining()
            buffer.duplicate().get(bytes, offset, count)
            offset += count
        }
        configuration.retain(bytes)
    }

    private companion object {
        // Matches the transport's VideoPacket payload limit.
        const val MAX_PACKET_BYTES = 8 * 1024 * 1024
        const val MAX_CONFIGURATION_BYTES = 64 * 1024
        const val KEY_FRAME = 1
        const val CODEC_CONFIG = 2
        const val PARTIAL_FRAME = 8
        const val TRY_AGAIN_LATER = -1
        const val OUTPUT_FORMAT_CHANGED = -2
        const val OUTPUT_BUFFERS_CHANGED = -3
    }
}
