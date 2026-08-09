package com.luminaflex.ui.qr

/**
 * Pure-Kotlin QR Code encoder (ISO/IEC 18004), no dependencies.
 *
 * Byte-mode encoding for versions 1-10 with all four error-correction levels.
 * The output is a square module matrix ([QrMatrix]) rendered by `LuminaQrCode`
 * to a Compose Canvas. This mirrors the JavaScript encoder in `app/web/src/qr.js`
 * verbatim — same tables, same Reed-Solomon, same masking — so both renderers
 * produce scannable QRs that agree on every share link and invitation URL.
 *
 * Versions are capped at 10 deliberately: that range is fully spec-validated
 * (every (version, level) block total matches the ISO codeword table) and holds
 * up to ~210 bytes at level M, far beyond any invitation or share URL we emit.
 */

/** Error-correction levels, indexed 0-3 in the block-configuration table. */
enum class QrEcLevel(val bits: Int) {
    L(0b01),
    M(0b00),
    Q(0b11),
    H(0b10),
}

/** A rendered QR: [size] modules per side, [matrix] holds 1 = dark, 0 = light. */
data class QrMatrix(val size: Int, val matrix: IntArray) {
    fun dark(r: Int, c: Int): Boolean = matrix[r * size + c] == 1
}

/** All encoder internals live in this holder so GF tables init exactly once. */
private object QrCodec {
    /**
     * Per-version RS block configuration, flat-indexed `(version-1)*4 + ecIndex`.
     * `intArrayOf(ecPerBlock, g1Blocks, g1Data, g2Blocks, g2Data)`.
     */
    private val EC_BLOCKS: Array<IntArray> =
        arrayOf(
            intArrayOf(7, 1, 19, 0, 0),
            intArrayOf(10, 1, 16, 0, 0),
            intArrayOf(13, 1, 13, 0, 0),
            intArrayOf(17, 1, 9, 0, 0),
            intArrayOf(10, 1, 34, 0, 0),
            intArrayOf(16, 1, 28, 0, 0),
            intArrayOf(22, 1, 22, 0, 0),
            intArrayOf(28, 1, 16, 0, 0),
            intArrayOf(15, 1, 55, 0, 0),
            intArrayOf(26, 1, 44, 0, 0),
            intArrayOf(18, 2, 17, 0, 0),
            intArrayOf(22, 2, 13, 0, 0),
            intArrayOf(20, 1, 80, 0, 0),
            intArrayOf(18, 2, 32, 0, 0),
            intArrayOf(26, 2, 24, 0, 0),
            intArrayOf(16, 4, 9, 0, 0),
            intArrayOf(26, 1, 108, 0, 0),
            intArrayOf(24, 2, 43, 0, 0),
            intArrayOf(18, 2, 15, 2, 16),
            intArrayOf(22, 2, 11, 2, 12),
            intArrayOf(18, 2, 68, 0, 0),
            intArrayOf(16, 4, 27, 0, 0),
            intArrayOf(24, 4, 19, 0, 0),
            intArrayOf(28, 4, 15, 0, 0),
            intArrayOf(20, 2, 78, 0, 0),
            intArrayOf(18, 4, 31, 0, 0),
            intArrayOf(18, 2, 14, 4, 15),
            intArrayOf(26, 4, 13, 1, 14),
            intArrayOf(24, 2, 97, 0, 0),
            intArrayOf(22, 2, 38, 2, 39),
            intArrayOf(22, 4, 18, 2, 19),
            intArrayOf(26, 4, 14, 2, 15),
            intArrayOf(30, 2, 116, 0, 0),
            intArrayOf(22, 3, 36, 2, 37),
            intArrayOf(20, 4, 16, 4, 17),
            intArrayOf(24, 4, 12, 4, 13),
            intArrayOf(18, 2, 68, 2, 69),
            intArrayOf(26, 4, 43, 1, 44),
            intArrayOf(24, 6, 19, 2, 20),
            intArrayOf(28, 6, 15, 2, 16),
        )

    /** Alignment-pattern center coordinates per version (v1 has none). */
    private val ALIGNMENT: Array<IntArray> =
        arrayOf(
            intArrayOf(),
            intArrayOf(6, 18),
            intArrayOf(6, 22),
            intArrayOf(6, 26),
            intArrayOf(6, 30),
            intArrayOf(6, 34),
            intArrayOf(6, 22, 38),
            intArrayOf(6, 24, 42),
            intArrayOf(6, 26, 46),
            intArrayOf(6, 28, 50),
        )

    // Galois field GF(256), primitive polynomial 0x11D.
    private val GF_EXP = IntArray(512)
    private val GF_LOG = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            GF_EXP[i] = x
            GF_LOG[x] = i
            x = x shl 1
            if (x and 0x100 != 0) x = x xor 0x11d
        }
        for (i in 255 until 512) GF_EXP[i] = GF_EXP[i - 255]
    }

    private fun gfMul(a: Int, b: Int): Int {
        if (a == 0 || b == 0) return 0
        return GF_EXP[GF_LOG[a] + GF_LOG[b]]
    }

    /** Generator polynomial (low→high degree) for [degree] EC codewords. */
    private fun rsGenerator(degree: Int): IntArray {
        var poly = intArrayOf(1)
        repeat(degree) { i ->
            val next = IntArray(poly.size + 1)
            for (j in poly.indices) {
                next[j] = next[j] xor gfMul(poly[j], GF_EXP[i])
                next[j + 1] = next[j + 1] xor poly[j]
            }
            poly = next
        }
        return poly
    }

    /** Reed-Solomon: [ecLen] error-correction codewords for [data]. */
    private fun rsRemainder(data: IntArray, ecLen: Int): IntArray {
        val gen = rsGenerator(ecLen)
        val buf = IntArray(data.size + ecLen) { if (it < data.size) data[it] else 0 }
        for (i in data.indices) {
            val factor = buf[i]
            if (factor == 0) continue
            for (j in gen.indices) buf[i + j] = buf[i + j] xor gfMul(gen[j], factor)
        }
        return buf.copyOfRange(data.size, buf.size)
    }

    private val PAD_BYTES = intArrayOf(0xec, 0x11)

    /** Smallest version (1-10) that fits [dataLen] byte-mode bytes at [ecIndex], else 0. */
    private fun chooseVersion(dataLen: Int, ecIndex: Int): Int {
        for (v in 1..10) {
            val cfg = EC_BLOCKS[(v - 1) * 4 + ecIndex]
            val dataCodewords = cfg[1] * cfg[2] + cfg[3] * cfg[4]
            val ccBits = if (v < 10) 8 else 16
            val needed = 4 + ccBits + dataLen * 8
            if (needed <= dataCodewords * 8) return v
        }
        return 0
    }

    /** Encode UTF-8 bytes into the interleaved data+EC codeword stream. */
    private fun buildCodewords(textBytes: ByteArray, version: Int, ecIndex: Int): IntArray {
        val cfg = EC_BLOCKS[(version - 1) * 4 + ecIndex]
        val dataCodewords = cfg[1] * cfg[2] + cfg[3] * cfg[4]
        val ecPerBlock = cfg[0]
        val g1Blocks = cfg[1]
        val g1Data = cfg[2]
        val g2Blocks = cfg[3]
        val g2Data = cfg[4]

        val bits = ArrayList<Int>(dataCodewords * 8)
        val put = { value: Int, length: Int ->
            for (i in length - 1 downTo 0) bits.add((value shr i) and 1)
        }
        put(0b0100, 4) // byte mode
        put(textBytes.size, if (version < 10) 8 else 16)
        for (b in textBytes) put(b.toInt() and 0xff, 8)

        val capacity = dataCodewords * 8
        var term = 0
        while (term < 4 && bits.size < capacity) {
            bits.add(0)
            term++
        }
        while (bits.size % 8 != 0) bits.add(0)

        val bytes = ArrayList<Int>(dataCodewords)
        for (i in bits.indices step 8) {
            var b = 0
            for (j in 0 until 8) b = (b shl 1) or (if (i + j < bits.size) bits[i + j] else 0)
            bytes.add(b)
        }
        var pad = 0
        while (bytes.size < dataCodewords) {
            bytes.add(PAD_BYTES[pad % 2])
            pad++
        }

        val dataBlocks = ArrayList<IntArray>()
        val ecBlocks = ArrayList<IntArray>()
        var offset = 0

        fun build(count: Int, size: Int) {
            repeat(count) {
                val block = IntArray(size) { bytes[offset + it] }
                offset += size
                dataBlocks.add(block)
                ecBlocks.add(rsRemainder(block, ecPerBlock))
            }
        }
        build(g1Blocks, g1Data)
        build(g2Blocks, g2Data)

        val maxData = maxOf(g1Data, g2Data)
        val out = ArrayList<Int>(dataCodewords + (g1Blocks + g2Blocks) * ecPerBlock)
        for (i in 0 until maxData) {
            for (b in dataBlocks.indices) if (i < dataBlocks[b].size) out.add(dataBlocks[b][i])
        }
        for (i in 0 until ecPerBlock) {
            for (b in ecBlocks.indices) if (i < ecBlocks[b].size) out.add(ecBlocks[b][i])
        }
        return out.toIntArray()
    }

    private fun placeFinder(matrix: IntArray, reserved: IntArray, size: Int, r0: Int, c0: Int) {
        for (dr in -1..7) {
            for (dc in -1..7) {
                val r = r0 + dr
                val c = c0 + dc
                if (r < 0 || r >= size || c < 0 || c >= size) continue
                reserved[r * size + c] = 1
                val border = dr == 0 || dr == 6 || dc == 0 || dc == 6
                val core = dr in 2..4 && dc in 2..4
                matrix[r * size + c] = if (border || core) 1 else 0
            }
        }
    }

    private fun placeAlignment(matrix: IntArray, reserved: IntArray, size: Int, centers: IntArray) {
        for (r in centers) {
            for (c in centers) {
                if ((r == 6 && c == 6) || (r == 6 && c == size - 7) || (c == 6 && r == size - 7)) continue
                for (dr in -2..2) {
                    for (dc in -2..2) {
                        val rr = r + dr
                        val cc = c + dc
                        reserved[rr * size + cc] = 1
                        matrix[rr * size + cc] = if (maxOf(kotlin.math.abs(dr), kotlin.math.abs(dc)) != 1) 1 else 0
                    }
                }
            }
        }
    }

    private fun reserveFunctionModules(matrix: IntArray, reserved: IntArray, size: Int, version: Int) {
        for (i in 8..size - 9) {
            val v = if (i % 2 == 0) 1 else 0
            matrix[6 * size + i] = v
            matrix[i * size + 6] = v
        }
        for (i in 0 until size) {
            reserved[6 * size + i] = 1
            reserved[i * size + 6] = 1
        }
        reserved[(size - 8) * size + 8] = 1
        for (i in 0..8) {
            reserved[8 * size + i] = 1
            reserved[i * size + 8] = 1
        }
        for (i in 0 until 8) reserved[8 * size + (size - 1 - i)] = 1
        for (i in 0 until 7) reserved[(size - 1 - i) * size + 8] = 1
        if (version < 7) return
        for (i in 0 until 6) {
            for (j in 0 until 3) {
                reserved[i * size + (size - 11 + j)] = 1
                reserved[(size - 11 + j) * size + i] = 1
            }
        }
    }

    private fun placeData(matrix: IntArray, reserved: IntArray, size: Int, codewords: IntArray) {
        val bits = ArrayList<Int>(codewords.size * 8)
        for (b in codewords) for (i in 7 downTo 0) bits.add((b shr i) and 1)
        var bitIdx = 0
        var upward = true
        var col = size - 1
        while (col > 0) {
            if (col == 6) col--
            for (i in 0 until size) {
                val r = if (upward) size - 1 - i else i
                for (c in 0 until 2) {
                    val cc = col - c
                    if (reserved[r * size + cc] == 1) continue
                    val bit = if (bitIdx < bits.size) bits[bitIdx++] else 0
                    matrix[r * size + cc] = bit
                }
            }
            upward = !upward
            col -= 2
        }
    }

    private val MASKS: List<(Int, Int) -> Boolean> =
        listOf(
            { r, c -> (r + c) % 2 == 0 },
            { r, _ -> r % 2 == 0 },
            { _, c -> c % 3 == 0 },
            { r, c -> (r + c) % 3 == 0 },
            { r, c -> (r / 2 + c / 3) % 2 == 0 },
            { r, c -> (r * c % 2) + (r * c % 3) == 0 },
            { r, c -> ((r * c % 2) + (r * c % 3)) % 2 == 0 },
            { r, c -> ((r + c) % 2) + (r * c % 3) % 2 == 0 },
        )

    private fun applyMask(matrix: IntArray, reserved: IntArray, size: Int, maskIdx: Int): IntArray {
        val fn = MASKS[maskIdx]
        val out = matrix.copyOf()
        for (r in 0 until size) {
            for (c in 0 until size) {
                if (reserved[r * size + c] == 1) continue
                if (fn(r, c)) out[r * size + c] = out[r * size + c] xor 1
            }
        }
        return out
    }

    private fun formatBits(ecBits: Int, maskIdx: Int): Int {
        val data = (ecBits shl 3) or maskIdx
        var rem = data shl 10
        for (i in 14 downTo 10) if ((rem shr i) and 1 == 1) rem = rem xor (0x537 shl (i - 10))
        return ((data shl 10) or (rem and 0x3ff)) xor 0x5412
    }

    private fun versionBits(version: Int): Int {
        var rem = version shl 12
        for (i in 17 downTo 12) if ((rem shr i) and 1 == 1) rem = rem xor (0x1f25 shl (i - 12))
        return (version shl 12) or (rem and 0xfff)
    }

    private fun placeFormat(matrix: IntArray, size: Int, bits: Int) {
        val bit = { i: Int -> (bits shr i) and 1 }
        for (i in 0..5) matrix[i * size + 8] = bit(i)
        matrix[7 * size + 8] = bit(6)
        matrix[8 * size + 8] = bit(7)
        matrix[8 * size + 7] = bit(8)
        for (i in 9..14) matrix[8 * size + (14 - i)] = bit(i)
        for (i in 0..7) matrix[8 * size + (size - 1 - i)] = bit(i)
        for (i in 8..14) matrix[(size - 15 + i) * size + 8] = bit(i)
        matrix[(size - 8) * size + 8] = 1
    }

    private fun placeVersion(matrix: IntArray, size: Int, version: Int) {
        if (version < 7) return
        val bits = versionBits(version)
        for (i in 0 until 18) {
            val bit = (bits shr i) and 1
            matrix[(size - 11 + i % 3) * size + i / 3] = bit
            matrix[i / 3 * size + (size - 11 + i % 3)] = bit
        }
    }

    private fun totalPenalty(matrix: IntArray, size: Int): Int {
        var total = 0
        for (pass in 0..1) {
            for (a in 0 until size) {
                var runColour = -1
                var runLen = 0
                for (b in 0 until size) {
                    val m = matrix[if (pass == 0) a * size + b else b * size + a]
                    if (m == runColour) {
                        if (++runLen >= 5) total += if (runLen == 5) 3 else 1
                    } else {
                        runColour = m
                        runLen = 1
                    }
                }
            }
        }
        for (r in 0 until size - 1) {
            for (c in 0 until size - 1) {
                val m = matrix[r * size + c]
                if (m == matrix[r * size + c + 1] && m == matrix[(r + 1) * size + c] && m == matrix[(r + 1) * size + c + 1]) total += 3
            }
        }
        val pattern = intArrayOf(1, 0, 1, 1, 1, 0, 1)
        var n3 = 0
        val scan = { len: Int, get: (Int) -> Int ->
            var found = 0
            for (i in 0..len - 7) {
                var match = true
                for (k in 0 until 7) {
                    if (get(i + k) != pattern[k]) {
                        match = false
                        break
                    }
                }
                if (!match) continue
                found++
                var lightBefore = true
                for (k in i - 4 until i) {
                    if (k < 0 || get(k) != 0) {
                        lightBefore = false
                        break
                    }
                }
                var lightAfter = true
                for (k in i + 7 until i + 11) {
                    if (k >= len || get(k) != 0) {
                        lightAfter = false
                        break
                    }
                }
                if (lightBefore || lightAfter) found++
            }
            found
        }
        for (r in 0 until size) n3 += scan(size) { matrix[r * size + it] }
        for (c in 0 until size) n3 += scan(size) { matrix[it * size + c] }
        total += n3 * 40
        var dark = 0
        for (i in matrix.indices) dark += matrix[i]
        val percent = dark * 100.0 / (size * size)
        total += (kotlin.math.abs(percent - 50).toInt() / 5) * 10
        return total
    }

    /** Encode [text] (UTF-8) into a QR matrix, or null if too large. */
    fun encode(text: String, level: QrEcLevel): QrMatrix? {
        val textBytes = text.encodeToByteArray()
        val ecIndex = level.ordinal
        val version = chooseVersion(textBytes.size, ecIndex)
        if (version == 0) return null

        val size = 4 * version + 17
        val matrix = IntArray(size * size)
        val reserved = IntArray(size * size)

        placeFinder(matrix, reserved, size, 0, 0)
        placeFinder(matrix, reserved, size, 0, size - 7)
        placeFinder(matrix, reserved, size, size - 7, 0)
        placeAlignment(matrix, reserved, size, ALIGNMENT[version - 1])
        reserveFunctionModules(matrix, reserved, size, version)
        placeData(matrix, reserved, size, buildCodewords(textBytes, version, ecIndex))

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        var bestMatrix = matrix
        for (m in 0 until 8) {
            val masked = applyMask(matrix, reserved, size, m)
            val p = totalPenalty(masked, size)
            if (p < bestPenalty) {
                bestPenalty = p
                bestMask = m
                bestMatrix = masked
            }
        }

        placeFormat(bestMatrix, size, formatBits(level.bits, bestMask))
        placeVersion(bestMatrix, size, version)
        return QrMatrix(size, bestMatrix)
    }
}

/**
 * Encode [text] (UTF-8) into a QR module matrix.
 * @return the matrix, or `null` if [text] is too large for versions 1-10 at [level].
 */
fun encodeQr(text: String, level: QrEcLevel = QrEcLevel.M): QrMatrix? = QrCodec.encode(text, level)
