package com.lumina.engine.encode

/** Decoder bootstrap data in the wire format, kept separately from pictures. */
internal class EncoderWireConfiguration(private val mimeType: String) {
    private var bytes = byteArrayOf()
    private val parameterSets = mutableMapOf<Int, ByteArray>()

    fun reset() {
        bytes = byteArrayOf()
        parameterSets.clear()
    }

    fun retain(configuration: ByteArray) {
        require(configuration.size <= MAX_CONFIGURATION_BYTES) { "Encoder configuration is too large" }
        when (mimeType) {
            "video/avc", "video/hevc" -> retainParameterSets(configuration)
            "video/av01" -> bytes = av1ConfigurationObus(configuration)
            // VP8/VP9 CodecPrivate describes the container, not a compressed frame.
            else -> Unit
        }
    }

    fun picture(payload: ByteArray, keyframe: Boolean): ByteArray {
        if (!keyframe) return payload
        when (mimeType) {
            "video/avc", "video/hevc" -> {
                retainParameterSets(payload)
                val required = if (mimeType == "video/avc") listOf(7, 8) else listOf(32, 33, 34)
                require(required.all { it in parameterSets }) { "Encoder keyframe has incomplete decoder parameter sets" }
            }
            "video/av01" -> retainInBandAv1Sequence(payload)
        }
        if (bytes.isEmpty()) return payload
        require(bytes.size <= MAX_PACKET_BYTES - payload.size) { "Encoder keyframe is too large" }
        return bytes + payload
    }

    private fun retainParameterSets(configuration: ByteArray) {
        val types = if (mimeType == "video/avc") listOf(7, 8) else listOf(32, 33, 34)
        val starts = mutableListOf<Pair<Int, Int>>()
        var index = 0
        while (index + 3 <= configuration.size) {
            val prefix = when {
                configuration[index] == 0.toByte() &&
                    configuration[index + 1] == 0.toByte() &&
                    configuration[index + 2] == 1.toByte() -> 3
                index + 4 <= configuration.size &&
                    configuration[index] == 0.toByte() &&
                    configuration[index + 1] == 0.toByte() &&
                    configuration[index + 2] == 0.toByte() &&
                    configuration[index + 3] == 1.toByte() -> 4
                else -> 0
            }
            if (prefix > 0) {
                require(starts.size < 1024) { "Encoder returned too many parameter NAL units" }
                starts += index to prefix
                index += prefix
            } else {
                index++
            }
        }
        require(starts.isNotEmpty() && starts.first().first == 0) { "Encoder parameter sets are not Annex B" }
        val replacements = mutableMapOf<Int, ByteArray>()
        starts.forEachIndexed { position, (offset, prefix) ->
            val end = starts.getOrNull(position + 1)?.first ?: configuration.size
            require(offset + prefix < end) { "Encoder returned an empty parameter NAL unit" }
            val header = configuration[offset + prefix].toInt() and 255
            val type = if (mimeType == "video/avc") header and 31 else header shr 1 and 63
            if (type in types) {
                require(end - offset - prefix <= MAX_CONFIGURATION_BYTES - 4) { "Encoder parameter set is too large" }
                replacements[type] = byteArrayOf(0, 0, 0, 1) + configuration.copyOfRange(offset + prefix, end)
            }
        }
        val updated = parameterSets + replacements
        val combinedSize = types.sumOf { updated[it]?.size ?: 0 }
        require(combinedSize <= MAX_CONFIGURATION_BYTES) { "Encoder configuration is too large" }
        parameterSets.putAll(replacements)
        bytes = ByteArray(combinedSize)
        var destination = 0
        for (type in types) {
            parameterSets[type]?.let { value ->
                value.copyInto(bytes, destination)
                destination += value.size
            }
        }
    }

    private fun av1ConfigurationObus(configuration: ByteArray): ByteArray {
        if (configuration.isEmpty()) return configuration
        val isContainerRecord = configuration[0].toInt() and 128 != 0
        val obus = if (isContainerRecord) {
            require(configuration.size >= 4 && configuration[0].toInt() and 255 == 129) {
                "Encoder returned an invalid AV1 configuration record"
            }
            val delay = configuration[3].toInt() and 255
            require(delay and 224 == 0 && (delay and 16 != 0 || delay and 15 == 0)) {
                "Encoder returned invalid AV1 configuration reserved bits"
            }
            configuration.copyOfRange(4, configuration.size)
        } else {
            configuration
        }
        forEachAv1Obu(obus, sizeRequired = true) { _, _, _ -> }
        return obus
    }

    private fun retainInBandAv1Sequence(payload: ByteArray) {
        var sequence: ByteArray? = null
        forEachAv1Obu(payload, sizeRequired = false) { type, start, end ->
            if (type == 1) {
                require(end - start <= MAX_CONFIGURATION_BYTES) { "Encoder AV1 sequence header is too large" }
                sequence = payload.copyOfRange(start, end)
            }
        }
        sequence?.let { updated ->
            // Preserve other codec configuration (for example HDR metadata)
            // when the encoder repeats or updates its sequence header in-band.
            val extras = mutableListOf<ByteArray>()
            forEachAv1Obu(bytes, sizeRequired = true) { type, start, end ->
                if (type != 1) extras += bytes.copyOfRange(start, end)
            }
            val size = updated.size + extras.sumOf { it.size }
            require(size <= MAX_CONFIGURATION_BYTES) { "Encoder configuration is too large" }
            bytes = ByteArray(size)
            updated.copyInto(bytes)
            var position = updated.size
            for (extra in extras) {
                extra.copyInto(bytes, position)
                position += extra.size
            }
        }
        var hasSequence = false
        forEachAv1Obu(bytes, sizeRequired = true) { type, _, _ -> if (type == 1) hasSequence = true }
        require(hasSequence) { "Encoder AV1 keyframe has no decoder sequence header" }
    }

    private fun forEachAv1Obu(obus: ByteArray, sizeRequired: Boolean, visit: (type: Int, start: Int, end: Int) -> Unit) {
        var position = 0
        var count = 0
        while (position < obus.size) {
            require(count++ < 1024) { "Encoder returned too many AV1 OBUs" }
            val start = position
            val header = obus[position++].toInt() and 255
            require(header and 129 == 0 && (!sizeRequired || header and 2 != 0)) {
                "Encoder returned an invalid AV1 OBU"
            }
            if (header and 4 != 0) {
                require(position < obus.size && obus[position].toInt() and 7 == 0) {
                    "Encoder returned an invalid AV1 OBU extension"
                }
                position++
            }
            if (header and 2 == 0) {
                visit(header shr 3 and 15, start, obus.size)
                return
            }
            var length = 0L
            var shift = 0
            var value: Int
            do {
                require(position < obus.size && shift < 56) { "Encoder returned a truncated AV1 OBU length" }
                value = obus[position++].toInt() and 255
                length = length or ((value and 127).toLong() shl shift)
                shift += 7
            } while (value and 128 != 0)
            require(length <= obus.size - position) { "Encoder returned a truncated AV1 configuration OBU" }
            position += length.toInt()
            visit(header shr 3 and 15, start, position)
        }
    }

    private companion object {
        const val MAX_PACKET_BYTES = 8 * 1024 * 1024
        const val MAX_CONFIGURATION_BYTES = 64 * 1024
    }
}
