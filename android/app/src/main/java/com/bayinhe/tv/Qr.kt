package com.bayinhe.tv

/**
 * 精简 QR 编码器（字节模式、纠错等级 M、版本 1-10 自动选择）。
 * 零外部依赖，纯 Kotlin，可在 JVM 上单测。算法按 QR 规范实现：
 * 数据码字 -> 分块 -> Reed-Solomon 纠错 -> 交织 -> 功能图形 -> 掩模择优。
 */
object Qr {
    // 每版本：总码字数
    private val TOTAL_CODEWORDS = intArrayOf(26, 44, 70, 100, 134, 172, 196, 242, 292, 346)
    // 每版本 M 级：每块纠错码字数
    private val EC_PER_BLOCK = intArrayOf(10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
    // 每版本 M 级数据块分组：(块数, 每块数据码字数) 两组
    private val BLOCK_GROUPS = arrayOf(
        arrayOf(1 to 16), arrayOf(1 to 28), arrayOf(1 to 44),
        arrayOf(2 to 32), arrayOf(2 to 43), arrayOf(4 to 27),
        arrayOf(4 to 31), arrayOf(2 to 38, 2 to 39),
        arrayOf(3 to 36, 2 to 37), arrayOf(4 to 43, 1 to 44)
    )
    private val ALIGNMENT = arrayOf(
        intArrayOf(), intArrayOf(6, 18), intArrayOf(6, 22), intArrayOf(6, 26),
        intArrayOf(6, 30), intArrayOf(6, 34), intArrayOf(6, 22, 38),
        intArrayOf(6, 24, 42), intArrayOf(6, 26, 46), intArrayOf(6, 28, 50)
    )
    private val REMAINDER_BITS = intArrayOf(0, 7, 7, 7, 7, 7, 0, 0, 0, 0)

    private fun dataCapacity(version: Int): Int =
        BLOCK_GROUPS[version - 1].sumOf { it.first * it.second }

    /** 编码文本，返回模块矩阵 modules[y][x]，true=黑。内容过长抛异常。 */
    fun encode(text: String): Array<BooleanArray> {
        val bytes = text.toByteArray(Charsets.UTF_8)
        var version = 0
        for (v in 1..10) {
            val lenBits = if (v <= 9) 8 else 16
            if (4 + lenBits + bytes.size * 8 <= dataCapacity(v) * 8) { version = v; break }
        }
        require(version > 0) { "内容太长，无法生成二维码" }

        val data = buildDataCodewords(bytes, version)
        val all = addEccAndInterleave(data, version)
        return drawMatrix(all, version)
    }

    private fun buildDataCodewords(bytes: ByteArray, version: Int): ByteArray {
        val capBits = dataCapacity(version) * 8
        val bits = ArrayList<Boolean>()
        fun append(value: Int, len: Int) {
            for (i in len - 1 downTo 0) bits.add(((value ushr i) and 1) != 0)
        }
        append(0b0100, 4)                       // 字节模式
        append(bytes.size, if (version <= 9) 8 else 16)
        for (b in bytes) append(b.toInt() and 0xFF, 8)
        // 终止符 + 补齐到字节
        val term = minOf(4, capBits - bits.size)
        repeat(term) { bits.add(false) }
        while (bits.size % 8 != 0) bits.add(false)
        // 填充字节 0xEC / 0x11 交替
        var pad = 0xEC
        while (bits.size < capBits) { append(pad, 8); pad = pad xor 0xEC xor 0x11 }
        val out = ByteArray(bits.size / 8)
        for (i in bits.indices) if (bits[i]) out[i / 8] = (out[i / 8].toInt() or (1 shl (7 - i % 8))).toByte()
        return out
    }

    private fun addEccAndInterleave(data: ByteArray, version: Int): ByteArray {
        val ecLen = EC_PER_BLOCK[version - 1]
        val blocks = ArrayList<ByteArray>()
        val eccs = ArrayList<ByteArray>()
        var offset = 0
        for ((count, len) in BLOCK_GROUPS[version - 1]) {
            repeat(count) {
                val block = data.copyOfRange(offset, offset + len); offset += len
                blocks.add(block)
                eccs.add(reedSolomonRemainder(block, ecLen))
            }
        }
        val out = ByteArray(TOTAL_CODEWORDS[version - 1])
        var i = 0
        val maxLen = blocks.maxOf { it.size }
        for (j in 0 until maxLen) for (b in blocks) if (j < b.size) out[i++] = b[j]
        for (j in 0 until ecLen) for (e in eccs) out[i++] = e[j]
        return out
    }

    // ---- Reed-Solomon over GF(256)，本原多项式 0x11D ----
    private fun gfMultiply(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) {
            z = (z shl 1) xor ((z ushr 7) * 0x11D)
            if (((y ushr i) and 1) != 0) z = z xor x
        }
        return z
    }

    private fun reedSolomonDivisor(degree: Int): ByteArray {
        val result = ByteArray(degree)
        result[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in result.indices) {
                result[j] = (gfMultiply(result[j].toInt() and 0xFF, root) xor
                    (if (j + 1 < result.size) result[j + 1].toInt() and 0xFF else 0)).toByte()
            }
            root = gfMultiply(root, 0x02)
        }
        return result
    }

    private fun reedSolomonRemainder(data: ByteArray, degree: Int): ByteArray {
        val divisor = reedSolomonDivisor(degree)
        val result = ByteArray(degree)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor (result[0].toInt() and 0xFF)
            System.arraycopy(result, 1, result, 0, result.size - 1)
            result[result.size - 1] = 0
            for (j in result.indices)
                result[j] = (result[j].toInt() xor gfMultiply(divisor[j].toInt() and 0xFF, factor)).toByte()
        }
        return result
    }

    // ---- 矩阵绘制 ----
    private fun drawMatrix(codewords: ByteArray, version: Int): Array<BooleanArray> {
        val size = version * 4 + 17
        val modules = Array(size) { BooleanArray(size) }
        val isFunction = Array(size) { BooleanArray(size) }
        fun setFn(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until size && y in 0 until size) { modules[y][x] = dark; isFunction[y][x] = true }
        }
        // 时序图形
        for (i in 0 until size) { setFn(6, i, i % 2 == 0); setFn(i, 6, i % 2 == 0) }
        // 定位图形
        fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val dist = maxOf(Math.abs(dx), Math.abs(dy))
                setFn(cx + dx, cy + dy, dist != 2 && dist != 4)
            }
        }
        finder(3, 3); finder(size - 4, 3); finder(3, size - 4)
        // 校正图形
        val centers = ALIGNMENT[version - 1]
        for ((iy, cy) in centers.withIndex()) for ((ix, cx) in centers.withIndex()) {
            val corner = (ix == 0 && iy == 0) || (ix == 0 && iy == centers.size - 1) ||
                (ix == centers.size - 1 && iy == 0)
            if (corner) continue
            for (dy in -2..2) for (dx in -2..2)
                setFn(cx + dx, cy + dy, maxOf(Math.abs(dx), Math.abs(dy)) != 1)
        }
        // 预留格式信息 + 版本信息
        drawFormatBits(modules, isFunction, 0)
        if (version >= 7) {
            var rem = version
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val bits = (version shl 12) or rem
            for (i in 0 until 18) {
                val dark = ((bits ushr i) and 1) != 0
                setFn(size - 11 + i % 3, i / 3, dark)
                setFn(i / 3, size - 11 + i % 3, dark)
            }
        }
        // 放置数据位（之字形）
        val totalBits = codewords.size * 8 + REMAINDER_BITS[version - 1]
        var bitIdx = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                for (j in 0..1) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    if (!isFunction[y][x]) {
                        var dark = false
                        if (bitIdx < codewords.size * 8)
                            dark = ((codewords[bitIdx / 8].toInt() ushr (7 - bitIdx % 8)) and 1) != 0
                        modules[y][x] = dark
                        bitIdx++
                    }
                }
            }
            right -= 2
        }
        check(bitIdx == totalBits) { "QR 数据位数量不符: $bitIdx != $totalBits" }

        // 掩模择优（罚分最小）
        var best: Array<BooleanArray>? = null
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            val trial = Array(size) { modules[it].copyOf() }
            applyMask(trial, isFunction, mask)
            drawFormatBits(trial, isFunction, mask)
            val p = penaltyScore(trial)
            if (p < bestPenalty) { bestPenalty = p; best = trial }
        }
        return best!!
    }

    private fun drawFormatBits(m: Array<BooleanArray>, isFunction: Array<BooleanArray>, mask: Int) {
        val size = m.size
        val data = mask // 纠错等级 M 的格式位为 00
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = ((data shl 10) or rem) xor 0x5412
        fun bit(i: Int) = ((bits ushr i) and 1) != 0
        fun setFn(x: Int, y: Int, dark: Boolean) { m[y][x] = dark; isFunction[y][x] = true }
        for (i in 0..5) setFn(8, i, bit(i))
        setFn(8, 7, bit(6)); setFn(8, 8, bit(7)); setFn(7, 8, bit(8))
        for (i in 9..14) setFn(14 - i, 8, bit(i))
        for (i in 0..7) setFn(size - 1 - i, 8, bit(i))
        for (i in 8..14) setFn(8, size - 15 + i, bit(i))
        setFn(8, size - 8, true) // 暗模块
    }

    private fun applyMask(m: Array<BooleanArray>, isFunction: Array<BooleanArray>, mask: Int) {
        for (y in m.indices) for (x in m.indices) {
            if (isFunction[y][x]) continue
            val invert = when (mask) {
                0 -> (x + y) % 2 == 0
                1 -> y % 2 == 0
                2 -> x % 3 == 0
                3 -> (x + y) % 3 == 0
                4 -> (x / 3 + y / 2) % 2 == 0
                5 -> (x * y) % 2 + (x * y) % 3 == 0
                6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
            }
            if (invert) m[y][x] = !m[y][x]
        }
    }

    private fun penaltyScore(m: Array<BooleanArray>): Int {
        val size = m.size
        var result = 0
        // 规则1：行/列连续同色 >=5
        for (y in 0 until size) {
            var runColor = false; var runLen = 0
            for (x in 0 until size) {
                if (m[y][x] == runColor) runLen++
                else {
                    if (runLen >= 5) result += 3 + (runLen - 5)
                    runColor = m[y][x]; runLen = 1
                }
            }
            if (runLen >= 5) result += 3 + (runLen - 5)
        }
        for (x in 0 until size) {
            var runColor = false; var runLen = 0
            for (y in 0 until size) {
                if (m[y][x] == runColor) runLen++
                else {
                    if (runLen >= 5) result += 3 + (runLen - 5)
                    runColor = m[y][x]; runLen = 1
                }
            }
            if (runLen >= 5) result += 3 + (runLen - 5)
        }
        // 规则2：2x2 同色块
        for (y in 0 until size - 1) for (x in 0 until size - 1)
            if (m[y][x] == m[y][x + 1] && m[y][x] == m[y + 1][x] && m[y][x] == m[y + 1][x + 1])
                result += 3
        // 规则3：定位图形式样 1011101 且前后 4 格全白（界外按白计）
        val pattern = booleanArrayOf(true, false, true, true, true, false, true)
        fun lightAt(x: Int, y: Int) = x !in 0 until size || y !in 0 until size || !m[y][x]
        for (y in 0 until size) for (x in 0 until size - 6) {
            var ok = true
            for (k in 0..6) if (m[y][x + k] != pattern[k]) { ok = false; break }
            if (ok && ((1..4).all { lightAt(x - it, y) } || (1..4).all { lightAt(x + 6 + it, y) }))
                result += 40
        }
        for (x in 0 until size) for (y in 0 until size - 6) {
            var ok = true
            for (k in 0..6) if (m[y + k][x] != pattern[k]) { ok = false; break }
            if (ok && ((1..4).all { lightAt(x, y - it) } || (1..4).all { lightAt(x, y + 6 + it) }))
                result += 40
        }
        // 规则4：黑白比例偏离 50%
        val dark = m.sumOf { row -> row.count { it } }
        val total = size * size
        val k = (Math.abs(dark * 20 - total * 10) + total - 1) / total - 1
        result += maxOf(k, 0) * 10
        return result
    }
}
