package jp.szeto.museboard.web

/**
 * Minimal QR Code encoder (ISO/IEC 18004), written for the web
 * setup page: the device shows a QR of its own setup URL so the
 * user can open the page from a phone without typing the address.
 * Byte mode, error-correction level M, versions 1..6 (up to 106
 * payload bytes — a LAN URL is far shorter). No external library:
 * the matrix is computed here and only rendered to a bitmap by
 * the UI layer, so this file is pure Kotlin and unit-tested.
 *
 * The Reed–Solomon and penalty computations follow the standard
 * reference algorithms for the QR specification.
 */
object QrCode {

    /** EC level M parameters per version (index 0 = version 1). */
    private val TOTAL_CODEWORDS = intArrayOf(26, 44, 70, 100, 134, 172)
    private val EC_PER_BLOCK = intArrayOf(10, 16, 26, 18, 24, 16)
    private val NUM_BLOCKS = intArrayOf(1, 1, 1, 2, 2, 4)
    private val ALIGNMENT_CENTERS = arrayOf(
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34),
    )
    private val REMAINDER_BITS = intArrayOf(0, 7, 7, 7, 7, 7)

    private fun dataCodewords(version: Int): Int =
        TOTAL_CODEWORDS[version - 1] - EC_PER_BLOCK[version - 1] * NUM_BLOCKS[version - 1]

    /** Payload byte capacity of [version] in byte mode (8-bit
     *  length field for versions 1..9). */
    fun byteCapacity(version: Int): Int = (dataCodewords(version) * 8 - 4 - 8) / 8

    /**
     * Encodes [text] (as UTF-8) into a module matrix without the
     * quiet zone: result[y][x] is true for a dark module. Throws
     * IllegalArgumentException when the text fits no supported
     * version.
     */
    fun encodeText(text: String): Array<BooleanArray> {
        val bytes = text.toByteArray(Charsets.UTF_8)
        var version = 1
        while (version <= 6 && bytes.size > byteCapacity(version)) version++
        require(version <= 6) { "text too long for QR versions 1..6" }

        val dataCw = buildDataCodewords(bytes, version)
        val blocks = addErrorCorrectionAndInterleave(dataCw, version)
        val size = version * 4 + 17

        // Draw function patterns with a placeholder mask, then try
        // every mask and keep the lowest-penalty result.
        var best: Array<BooleanArray>? = null
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            val modules = Array(size) { BooleanArray(size) }
            val isFunction = Array(size) { BooleanArray(size) }
            drawFunctionPatterns(modules, isFunction, version)
            drawFormatBits(modules, isFunction, version, mask)
            drawCodewords(modules, isFunction, blocks)
            applyMask(modules, isFunction, mask)
            // Format bits depend on the mask: redraw them over the
            // masked matrix (they are function modules, unmasked).
            drawFormatBits(modules, isFunction, version, mask)
            val penalty = penaltyScore(modules)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                best = modules
            }
        }
        return best!!
    }

    // ---- Data encoding ----

    private class BitBuffer {
        val bits = ArrayList<Int>()
        fun append(value: Int, length: Int) {
            for (i in length - 1 downTo 0) bits.add((value ushr i) and 1)
        }
        fun toBytes(): ByteArray {
            val out = ByteArray(bits.size / 8)
            for (i in bits.indices) {
                if (bits[i] != 0) out[i ushr 3] = (out[i ushr 3].toInt() or (0x80 ushr (i and 7))).toByte()
            }
            return out
        }
    }

    private fun buildDataCodewords(bytes: ByteArray, version: Int): ByteArray {
        val capacityBits = dataCodewords(version) * 8
        val buf = BitBuffer()
        buf.append(0b0100, 4) // byte mode
        buf.append(bytes.size, 8) // length field (versions 1..9)
        for (b in bytes) buf.append(b.toInt() and 0xFF, 8)
        // Terminator and byte alignment.
        buf.append(0, minOf(4, capacityBits - buf.bits.size))
        while (buf.bits.size % 8 != 0) buf.append(0, 1)
        // Pad bytes.
        val pads = intArrayOf(0xEC, 0x11)
        var p = 0
        while (buf.bits.size < capacityBits) {
            buf.append(pads[p % 2], 8)
            p++
        }
        return buf.toBytes()
    }

    private fun addErrorCorrectionAndInterleave(data: ByteArray, version: Int): ByteArray {
        val ecLen = EC_PER_BLOCK[version - 1]
        val numBlocks = NUM_BLOCKS[version - 1]
        val blockSize = data.size / numBlocks
        val divisor = reedSolomonComputeDivisor(ecLen)
        val blocksData = Array(numBlocks) { i ->
            data.copyOfRange(i * blockSize, (i + 1) * blockSize)
        }
        val blocksEc = blocksData.map { reedSolomonComputeRemainder(it, divisor) }
        val out = ArrayList<Byte>()
        for (i in 0 until blockSize) for (b in blocksData) out.add(b[i])
        for (i in 0 until ecLen) for (b in blocksEc) out.add(b[i])
        return out.toByteArray()
    }

    // ---- Reed–Solomon over GF(256) ----

    private fun reedSolomonMultiply(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            if (((y ushr i) and 1) != 0) z = z xor x
        }
        return z
    }

    private fun reedSolomonComputeDivisor(degree: Int): ByteArray {
        val result = ByteArray(degree)
        result[result.size - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in result.indices) {
                result[j] = reedSolomonMultiply(result[j].toInt() and 0xFF, root).toByte()
                if (j + 1 < result.size) {
                    result[j] = (result[j].toInt() xor result[j + 1].toInt()).toByte()
                }
            }
            root = reedSolomonMultiply(root, 0x02)
        }
        return result
    }

    private fun reedSolomonComputeRemainder(data: ByteArray, divisor: ByteArray): ByteArray {
        val result = ByteArray(divisor.size)
        for (b in data) {
            val factor = (b.toInt() xor result[0].toInt()) and 0xFF
            System.arraycopy(result, 1, result, 0, result.size - 1)
            result[result.size - 1] = 0
            for (i in result.indices) {
                result[i] = (result[i].toInt() xor
                    reedSolomonMultiply(divisor[i].toInt() and 0xFF, factor)).toByte()
            }
        }
        return result
    }

    // ---- Matrix drawing ----

    private fun setFunction(
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        x: Int,
        y: Int,
        dark: Boolean,
    ) {
        if (x in modules.indices && y in modules.indices) {
            modules[y][x] = dark
            isFunction[y][x] = true
        }
    }

    private fun drawFunctionPatterns(
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        version: Int,
    ) {
        val size = modules.size
        // Timing patterns.
        for (i in 0 until size) {
            setFunction(modules, isFunction, 6, i, i % 2 == 0)
            setFunction(modules, isFunction, i, 6, i % 2 == 0)
        }
        // Finder patterns with separators.
        drawFinder(modules, isFunction, 3, 3)
        drawFinder(modules, isFunction, size - 4, 3)
        drawFinder(modules, isFunction, 3, size - 4)
        // Alignment patterns.
        val centers = ALIGNMENT_CENTERS[version - 1]
        for (cy in centers) {
            for (cx in centers) {
                // Skip the three corners overlapped by finders.
                if ((cx == 6 && cy == 6) || (cx == 6 && cy == size - 7) ||
                    (cx == size - 7 && cy == 6)
                ) {
                    continue
                }
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        setFunction(
                            modules, isFunction, cx + dx, cy + dy,
                            maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1,
                        )
                    }
                }
            }
        }
        // Dark module.
        setFunction(modules, isFunction, 8, size - 8, true)
    }

    private fun drawFinder(
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        cx: Int,
        cy: Int,
    ) {
        for (dy in -4..4) {
            for (dx in -4..4) {
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFunction(modules, isFunction, cx + dx, cy + dy, dist != 2 && dist != 4)
            }
        }
    }

    /** The function-module map of [version] (finder, timing,
     *  alignment, format areas), for tests that read a matrix
     *  back. */
    internal fun functionModules(version: Int): Array<BooleanArray> {
        val size = version * 4 + 17
        val modules = Array(size) { BooleanArray(size) }
        val isFunction = Array(size) { BooleanArray(size) }
        drawFunctionPatterns(modules, isFunction, version)
        drawFormatBits(modules, isFunction, version, 0)
        return isFunction
    }

    /** Format information for EC level M (format bits 00) and the
     *  given mask, including the BCH error correction and the XOR
     *  mask. */
    internal fun formatBits(mask: Int): Int {
        val data = (0b00 shl 3) or mask
        var rem = data
        repeat(10) {
            rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        }
        return ((data shl 10) or rem) xor 0x5412
    }

    private fun drawFormatBits(
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        version: Int,
        mask: Int,
    ) {
        val size = modules.size
        val bits = formatBits(mask)
        fun bit(i: Int): Boolean = ((bits ushr i) and 1) != 0
        for (i in 0..5) setFunction(modules, isFunction, 8, i, bit(i))
        setFunction(modules, isFunction, 8, 7, bit(6))
        setFunction(modules, isFunction, 8, 8, bit(7))
        setFunction(modules, isFunction, 7, 8, bit(8))
        for (i in 9 until 15) setFunction(modules, isFunction, 14 - i, 8, bit(i))
        for (i in 0..7) setFunction(modules, isFunction, size - 1 - i, 8, bit(i))
        for (i in 8 until 15) setFunction(modules, isFunction, 8, size - 15 + i, bit(i))
        setFunction(modules, isFunction, 8, size - 8, true)
    }

    private fun drawCodewords(
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        data: ByteArray,
    ) {
        val size = modules.size
        var i = 0 // bit index
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!isFunction[y][x] && i < data.size * 8) {
                        modules[y][x] = ((data[i ushr 3].toInt() ushr (7 - (i and 7))) and 1) != 0
                        i++
                    }
                }
            }
            right -= 2
        }
    }

    private fun applyMask(
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>,
        mask: Int,
    ) {
        val size = modules.size
        for (y in 0 until size) {
            for (x in 0 until size) {
                if (isFunction[y][x]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    7 -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                    else -> error("mask out of range")
                }
                if (invert) modules[y][x] = !modules[y][x]
            }
        }
    }

    // ---- Penalty scoring (mask evaluation) ----

    private fun penaltyScore(modules: Array<BooleanArray>): Int {
        val size = modules.size
        var penalty = 0
        // Rule 1: runs of 5+ same-color modules in rows and columns.
        for (y in 0 until size) {
            penalty += runPenalty(modules[y])
        }
        for (x in 0 until size) {
            penalty += runPenalty(BooleanArray(size) { y -> modules[y][x] })
        }
        // Rule 2: 2x2 blocks of the same color.
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y][x]
                if (modules[y][x + 1] == c && modules[y + 1][x] == c &&
                    modules[y + 1][x + 1] == c
                ) {
                    penalty += 3
                }
            }
        }
        // Rule 3: finder-like patterns with a 4-module light guard.
        for (y in 0 until size) {
            penalty += finderLikePenalty(modules[y])
        }
        for (x in 0 until size) {
            penalty += finderLikePenalty(BooleanArray(size) { y -> modules[y][x] })
        }
        // Rule 4: deviation of the dark ratio from 50%.
        var dark = 0
        for (row in modules) for (cell in row) if (cell) dark++
        val total = size * size
        val k = (kotlin.math.abs(dark * 20 - total * 10) + total - 1) / total - 1
        penalty += k * 10
        return penalty
    }

    private fun runPenalty(line: BooleanArray): Int {
        var penalty = 0
        var runColor = line[0]
        var runLen = 1
        for (i in 1 until line.size) {
            if (line[i] == runColor) {
                runLen++
            } else {
                if (runLen >= 5) penalty += 3 + (runLen - 5)
                runColor = line[i]
                runLen = 1
            }
        }
        if (runLen >= 5) penalty += 3 + (runLen - 5)
        return penalty
    }

    private fun finderLikePenalty(line: BooleanArray): Int {
        // Windows of 10111010000 or 00001011101 (dark = true).
        var penalty = 0
        val patterns = arrayOf(
            booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false),
            booleanArrayOf(false, false, false, false, true, false, true, true, true, false, true),
        )
        for (start in 0..line.size - 11) {
            for (pattern in patterns) {
                var match = true
                for (i in 0..10) {
                    if (line[start + i] != pattern[i]) {
                        match = false
                        break
                    }
                }
                if (match) {
                    penalty += 40
                    break
                }
            }
        }
        return penalty
    }
}
