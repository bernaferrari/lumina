package com.lumina.engine.encode

import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame

class EncoderPacketDrainTest {
    @Test fun emitsOnlyTheValidBufferInfoRangeWithoutChangingTheCodecBuffer() {
        val buffer = ByteBuffer.wrap(byteArrayOf(99, 88, 10, 20, 30, 66)).asReadOnlyBuffer()
        val output = OutputFixture(buffer, offset = 2, size = 3)
        val emitted = mutableListOf<ByteArray>()
        EncoderPacketDrain("video/x-vnd.on2.vp9").drain(output) { payload, timestamp, keyframe ->
            assertEquals(42L, timestamp)
            assertEquals(true, keyframe)
            emitted += payload
        }
        assertEquals(1, emitted.size)
        assertContentEquals(byteArrayOf(10, 20, 30), emitted.single())
        assertEquals(0, buffer.position(), "copy must not mutate the codec buffer")
        assertEquals(listOf(7), output.released)
    }

    @Test fun missingOutputBufferFailsAndReturnsItsDequeuedOwnership() {
        val output = OutputFixture(null, offset = 0, size = 3)
        var pictures = 0
        val failure = runCatching {
            EncoderPacketDrain("video/x-vnd.on2.vp9").drain(output) { _, _, _ -> pictures++ }
        }.exceptionOrNull()
        assertEquals(listOf(7), output.released, "a null codec buffer still has a dequeued index")
        assertEquals(0, pictures)
        assertIs<IllegalStateException>(failure)
    }

    @Test fun malformedOutputRangeStillReturnsTheDequeuedIndex() {
        val output = OutputFixture(ByteBuffer.wrap(byteArrayOf(1, 2)), offset = 1, size = 3)
        assertFailsWith<IllegalArgumentException> {
            EncoderPacketDrain("video/x-vnd.on2.vp9").drain(output) { _, _, _ -> error("invalid picture emitted") }
        }
        assertEquals(listOf(7), output.released)
    }

    @Test fun downstreamPacketFailureStillReturnsTheDequeuedIndex() {
        val output = OutputFixture(ByteBuffer.wrap(byteArrayOf(1)), offset = 0, size = 1)
        val downstream = IllegalStateException("packet consumer ended")
        val failure = assertFailsWith<IllegalStateException> {
            EncoderPacketDrain("video/x-vnd.on2.vp9").drain(output) { _, _, _ -> throw downstream }
        }
        assertSame(downstream, failure)
        assertEquals(listOf(7), output.released)
    }

    @Test fun emptyOutputIsReleasedWithoutInventingAPicture() {
        val output = OutputFixture(null, offset = 0, size = 0)
        var pictures = 0
        EncoderPacketDrain("video/x-vnd.on2.vp9").drain(output) { _, _, _ -> pictures++ }
        assertEquals(0, pictures)
        assertEquals(listOf(7), output.released)
    }

    @Test fun configurationIsSetupDataAndRecoveryKeyframesContainTheDecoderParameterSets() {
        val output = ScriptedOutput(
            Record(0, ByteBuffer.wrap(SPS + PPS), flags = 2, timestamp = -1),
            Record(1, ByteBuffer.wrap(IDR), flags = 1, timestamp = 100),
            Record(2, ByteBuffer.wrap(IDR), flags = 1, timestamp = 200),
        )
        val pictures = mutableListOf<Picture>()
        EncoderPacketDrain("video/avc").drain(output) { bytes, timestamp, keyframe ->
            pictures += Picture(bytes, timestamp, keyframe)
        }
        assertEquals(2, pictures.size, "codec configuration has no picture or meaningful timestamp")
        assertEquals(listOf(100L, 200L), pictures.map { it.timestamp })
        for (picture in pictures) {
            assertEquals(true, picture.keyframe)
            // vt_decode_bridge.m builds a decoder format from Annex B SPS/PPS
            // in the same access unit; the following IDR is a recovery picture.
            assertEquals(listOf(7, 8, 5), annexBNalTypes(picture.bytes))
        }
        assertEquals(listOf(0, 1, 2), output.released)
        System.getProperty("lumina.encoder.fixture-dir")?.let { destination ->
            pictures.forEachIndexed { index, picture ->
                Files.write(
                    Path.of(destination, "adapter-keyframe-$index.h264"),
                    picture.bytes,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                )
            }
        }
    }

    @Test fun formatChangeCsdIsRetainedAndDrainingContinuesToThePicture() {
        val paddedSps = ByteBuffer.wrap(byteArrayOf(99) + SPS + byteArrayOf(88)).apply {
            position(1)
            limit(1 + SPS.size)
        }.asReadOnlyBuffer()
        val output = ScriptedOutput(
            Record(-2, null, configuration = listOf(paddedSps, ByteBuffer.wrap(PPS))),
            Record(-3, null),
            Record(1, ByteBuffer.wrap(IDR), flags = 1),
        )
        val pictures = mutableListOf<ByteArray>()
        EncoderPacketDrain("video/avc").drain(output) { bytes, _, _ -> pictures += bytes }
        assertEquals(1, pictures.size, "format changes must not prematurely stop the output drain")
        assertEquals(listOf(7, 8, 5), annexBNalTypes(pictures.single()))
        assertEquals(1, paddedSps.position(), "format CSD remains owned by the codec")
        assertEquals(listOf(1), output.released, "format-change indices are not owned output buffers")
    }

    @Test fun separatelyReturnedParameterSetsRemainTogetherOnRecoveryPictures() {
        val output = ScriptedOutput(
            Record(0, ByteBuffer.wrap(SPS), flags = 2),
            Record(1, ByteBuffer.wrap(PPS), flags = 2),
            Record(2, ByteBuffer.wrap(IDR), flags = 1),
        )
        val pictures = mutableListOf<ByteArray>()
        EncoderPacketDrain("video/avc").drain(output) { bytes, _, _ -> pictures += bytes }
        assertEquals(
            listOf(7, 8, 5),
            annexBNalTypes(pictures.single()),
            "the actual decoder needs SPS and PPS in the same recovery access unit",
        )
        assertEquals(listOf(0, 1, 2), output.released)
    }

    @Test fun av1ContainerConfigurationBecomesRawSequenceObuForEachRecoveryPicture() {
        val output = ScriptedOutput(
            Record(-2, null, configuration = listOf(ByteBuffer.wrap(AV1_C))),
            Record(1, ByteBuffer.wrap(AV1_FRAME), flags = 1),
            Record(2, ByteBuffer.wrap(AV1_FRAME), flags = 1),
        )
        val pictures = mutableListOf<ByteArray>()
        EncoderPacketDrain("video/av01").drain(output) { bytes, _, _ -> pictures += bytes }
        assertEquals(2, pictures.size)
        for (picture in pictures) {
            assertContentEquals(
                AV1_SEQUENCE + AV1_FRAME,
                picture,
                "AV1CodecConfigurationRecord's four container bytes are not AV1 OBUs",
            )
            assertEquals(listOf(1, 6), av1ObuTypes(picture))
        }
        assertEquals(listOf(1, 2), output.released)
        System.getProperty("lumina.encoder.fixture-dir")?.let { destination ->
            pictures.forEachIndexed { index, picture ->
                Files.write(
                    Path.of(destination, "adapter-keyframe-$index.obu"),
                    picture,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                )
            }
        }
    }

    @Test fun inBandH264ParameterSetsBootstrapLaterRecoveryPictures() {
        val output = ScriptedOutput(
            Record(0, ByteBuffer.wrap(SPS + PPS + IDR), flags = 1),
            Record(1, ByteBuffer.wrap(IDR), flags = 1),
        )
        val pictures = mutableListOf<ByteArray>()
        EncoderPacketDrain("video/avc").drain(output) { bytes, _, _ -> pictures += bytes }
        assertEquals(
            listOf(7, 8, 5),
            annexBNalTypes(pictures.last()),
            "a later recovery picture also needs setup carried in the first picture",
        )
    }

    @Test fun incompleteH264SetupFailsWithoutEmittingAnUnusableRecoveryPicture() {
        val output = ScriptedOutput(
            Record(0, ByteBuffer.wrap(SPS), flags = 2),
            Record(1, ByteBuffer.wrap(IDR), flags = 1),
        )
        var pictures = 0
        assertFailsWith<IllegalArgumentException> {
            EncoderPacketDrain("video/avc").drain(output) { _, _, _ -> pictures++ }
        }
        assertEquals(0, pictures)
        assertEquals(listOf(0, 1), output.released)
    }

    @Test fun inBandAv1SequenceHeaderBootstrapsLaterRecoveryPictures() {
        val output = ScriptedOutput(
            Record(0, ByteBuffer.wrap(AV1_SEQUENCE + AV1_FRAME), flags = 1),
            Record(1, ByteBuffer.wrap(AV1_FRAME), flags = 1),
        )
        val pictures = mutableListOf<ByteArray>()
        EncoderPacketDrain("video/av01").drain(output) { bytes, _, _ -> pictures += bytes }
        assertEquals(listOf(1, 6), av1ObuTypes(pictures.last()))
    }

    @Test fun partialFrameBuffersAreJoinedBeforeTheDecoderReceivesAPicture() {
        val drain = EncoderPacketDrain("video/avc")
        val first = ScriptedOutput(
            Record(0, ByteBuffer.wrap(SPS + PPS), flags = 2),
            Record(1, ByteBuffer.wrap(IDR.copyOfRange(0, 10)), flags = 1 or 8),
        )
        val last = ScriptedOutput(Record(2, ByteBuffer.wrap(IDR.copyOfRange(10, IDR.size))))
        val pictures = mutableListOf<ByteArray>()
        drain.drain(first) { bytes, _, _ -> pictures += bytes }
        assertEquals(0, pictures.size, "BUFFER_FLAG_PARTIAL_FRAME is not a complete decoder access unit")
        drain.drain(last) { bytes, _, keyframe ->
            assertEquals(true, keyframe)
            pictures += bytes
        }
        assertContentEquals(SPS + PPS + IDR, pictures.single())
        assertEquals(listOf(0, 1), first.released)
        assertEquals(listOf(2), last.released)
    }

    @Test fun hevcRecoveryPicturesContainAllThreeIndependentlyReturnedParameterSets() {
        val output = ScriptedOutput(
            Record(0, ByteBuffer.wrap(HEVC_VPS), flags = 2),
            Record(1, ByteBuffer.wrap(HEVC_SPS), flags = 2),
            Record(2, ByteBuffer.wrap(HEVC_PPS), flags = 2),
            Record(3, ByteBuffer.wrap(HEVC_IDR), flags = 1),
        )
        val pictures = mutableListOf<ByteArray>()
        EncoderPacketDrain("video/hevc").drain(output) { bytes, _, _ -> pictures += bytes }
        assertContentEquals(HEVC_VPS + HEVC_SPS + HEVC_PPS + HEVC_IDR, pictures.single())
        assertEquals(listOf(0, 1, 2, 3), output.released)
        exportPicture("adapter-keyframe.hevc", pictures.single())
    }

    @Test fun vp9CodecPrivateNeverBecomesPartOfTheRawCompressedPicture() {
        val output = ScriptedOutput(
            Record(-2, null, configuration = listOf(ByteBuffer.wrap(hex("010100020108030100")))),
            Record(0, ByteBuffer.wrap(hex("010100020108030100")), flags = 2),
            Record(1, ByteBuffer.wrap(VP9_FRAME), flags = 1),
        )
        val pictures = mutableListOf<ByteArray>()
        EncoderPacketDrain("video/x-vnd.on2.vp9").drain(output) { bytes, _, _ -> pictures += bytes }
        assertContentEquals(VP9_FRAME, pictures.single())
        assertEquals(listOf(0, 1), output.released)
        exportPicture("adapter-keyframe.vp9", pictures.single())
    }

    @Test fun malformedOrOversizedConfigurationCannotEscapeTheCodecOwnershipBoundary() {
        for ((mime, data) in listOf(
            "video/av01" to hex("81000c000a80"),
            "video/av01" to hex("81000ce00a00"),
            "video/avc" to byteArrayOf(0, 0, 0, 1),
            "video/avc" to ByteArray(64 * 1024 + 1),
        )) {
            val output = ScriptedOutput(Record(0, ByteBuffer.wrap(data), flags = 2))
            assertFailsWith<IllegalArgumentException> {
                EncoderPacketDrain(mime).drain(output) { _, _, _ -> error("configuration emitted as picture") }
            }
            assertEquals(listOf(0), output.released)
        }
    }

    @Test fun resetClearsDecoderConfigurationAndAnyIncompletePicture() {
        val drain = EncoderPacketDrain("video/avc")
        drain.drain(
            ScriptedOutput(
                Record(0, ByteBuffer.wrap(SPS + PPS), flags = 2),
                Record(1, ByteBuffer.wrap(IDR.copyOfRange(0, 10)), flags = 1 or 8),
            ),
        ) { _, _, _ -> error("partial output is not a picture") }
        drain.reset()
        val output = ScriptedOutput(Record(2, ByteBuffer.wrap(IDR), flags = 1))
        assertFailsWith<IllegalArgumentException> {
            drain.drain(output) { _, _, _ -> error("configuration retained after reset") }
        }
        assertEquals(listOf(2), output.released)
    }

    private fun exportPicture(name: String, bytes: ByteArray) {
        System.getProperty("lumina.encoder.fixture-dir")?.let { destination ->
            Files.write(Path.of(destination, name), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
        }
    }

    private data class Picture(val bytes: ByteArray, val timestamp: Long, val keyframe: Boolean)

    private data class Record(
        val index: Int,
        val bytes: ByteBuffer?,
        val flags: Int = 0,
        val timestamp: Long = 42,
        val configuration: List<ByteBuffer> = emptyList(),
    )

    private class ScriptedOutput(vararg records: Record) : EncoderOutputAccess {
        private val records = ArrayDeque(records.toList())
        private var current: Record? = null
        val released = mutableListOf<Int>()

        override fun dequeue(info: EncoderOutputInfo): Int {
            val record = records.removeFirstOrNull() ?: return -1
            current = record
            info.offset = record.bytes?.position() ?: 0
            info.size = record.bytes?.remaining() ?: 0
            info.presentationTimeUs = record.timestamp
            info.flags = record.flags
            return record.index
        }

        override fun buffer(index: Int) = current!!.bytes
        override fun codecSpecificData() = current!!.configuration
        override fun release(index: Int) {
            released += index
        }
    }

    private fun annexBNalTypes(bytes: ByteArray): List<Int> {
        val types = mutableListOf<Int>()
        var offset = 0
        while (offset + 4 <= bytes.size) {
            if (bytes[offset] == 0.toByte() &&
                bytes[offset + 1] == 0.toByte() &&
                bytes[offset + 2] == 0.toByte() &&
                bytes[offset + 3] == 1.toByte()
            ) {
                check(offset + 4 < bytes.size)
                types += bytes[offset + 4].toInt() and 31
                offset += 4
            } else {
                offset++
            }
        }
        return types
    }

    private fun av1ObuTypes(bytes: ByteArray): List<Int> {
        val types = mutableListOf<Int>()
        var position = 0
        while (position < bytes.size) {
            val header = bytes[position++].toInt() and 255
            check(header and 129 == 0 && header and 2 != 0) { "invalid low-overhead OBU header" }
            types += header shr 3 and 15
            if (header and 4 != 0) position++
            var length = 0
            var shift = 0
            do {
                val value = bytes[position++].toInt() and 255
                check(shift < 28)
                length = length or ((value and 127) shl shift)
                shift += 7
            } while (value and 128 != 0)
            check(length <= bytes.size - position)
            position += length
        }
        return types
    }

    private companion object {
        // Actual software-generated 16x16 red frame, independently decoded to
        // 256 checked RGBA pixels. This fixture requires no ffmpeg installation.
        val SPS = hex("000000016742c00addec0440000003004000000300a3c489e0")
        val PPS = hex("0000000168ce0fc8")
        val IDR = hex("000000016588843a118a000218f1c00040f63800087960")

        // Actual SVT-AV1 64x64 red picture and the av1C record written by an
        // MP4 muxer; each raw sequence+frame independently decodes correctly.
        val AV1_SEQUENCE = hex("0a0b02000005157ffc4af90040")
        val AV1_FRAME = hex("32151000ac02051420810000032503a2287f1e0f242a74")
        val AV1_C = hex("81000c00") + AV1_SEQUENCE
        val HEVC_VPS = hex("0000000140010c01ffff0408000003009fa800000300001eba0240")
        val HEVC_SPS = hex("000000014201010408000003009fa800000300001ea020810596e92930bc05a02000000300200000030021")
        val HEVC_PPS = hex("000000014401c0718112")
        val HEVC_IDR = hex("000000012801ade0c7a7ff86abffbae29775b23ef2fe")
        val VP9_FRAME =
            hex(
                "824983420003f003f60638241c184a00002040006b43ffffa78d001b77b1fa845562c66cc9feba09978bba117d6c96a02e7dc3fffbc6613b1c1cb94137c1ea06cc9feba09978bba117d6c96a02e7db77ff4aebffffffe61abffffffff51d839ea900",
            )

        fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }

    private class OutputFixture(private val bytes: ByteBuffer?, private val offset: Int, private val size: Int) : EncoderOutputAccess {
        private var available = true
        val released = mutableListOf<Int>()

        override fun dequeue(info: EncoderOutputInfo): Int {
            if (!available) return -1
            available = false
            info.offset = offset
            info.size = size
            info.presentationTimeUs = 42
            info.flags = 1
            return 7
        }

        override fun buffer(index: Int) = bytes
        override fun codecSpecificData() = emptyList<ByteBuffer>()
        override fun release(index: Int) {
            released += index
        }
    }
}
