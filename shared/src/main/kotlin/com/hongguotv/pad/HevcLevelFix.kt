package com.hongguotv.pad

/**
 * HEVC 等级声明修正器（纯字节处理，不依赖 Android，可离线单测）。
 *
 * 只把 `level_idc > 153`（Level 5.1）的虚高声明降到 `123`（Level 4.1，支持 1080p60），
 * 不碰 `level_idc <= 153` 的正常片源。修改同时覆盖：
 *  1. 样本描述里的 `hvcC` 配置盒 byte[12]（general_level_idc）；
 *  2. `hvcC` 内嵌的参数集数组里每个 SPS NAL 的 `general_level_idc` 及子层等级字段。
 * 所有修改都是原位单字节替换，盒子长度、偏移、样本大小全部保持不变。
 */
internal object HevcLevelFix {
    const val MAX_SAFE_LEVEL_IDC = 153
    const val TARGET_LEVEL_IDC = 123

    fun clampHvccBox(hvcc: ByteArray, offset: Int, size: Int): Int {
        if (offset < 0 || size < 23 || offset + size > hvcc.size) return 0
        val end = offset + size
        var changed = 0
        val general = hvcc[offset + 12].toInt() and 0xFF
        if (general > MAX_SAFE_LEVEL_IDC) {
            hvcc[offset + 12] = TARGET_LEVEL_IDC.toByte()
            changed++
        }
        val numArrays = hvcc[offset + 22].toInt() and 0xFF
        var pos = offset + 23
        for (a in 0 until numArrays) {
            if (pos + 3 > end) break
            val nalUnitType = hvcc[pos].toInt() and 0x3F
            val numNalus = ((hvcc[pos + 1].toInt() and 0xFF) shl 8) or (hvcc[pos + 2].toInt() and 0xFF)
            pos += 3
            for (n in 0 until numNalus) {
                if (pos + 2 > end) return changed
                val len = ((hvcc[pos].toInt() and 0xFF) shl 8) or (hvcc[pos + 1].toInt() and 0xFF)
                pos += 2
                if (pos + len > end) return changed
                if (nalUnitType == 33 && len >= 15) {
                    if (clampSpsNal(hvcc, pos, pos + len)) changed++
                }
                pos += len
            }
        }
        return changed
    }

    /** 修正 `encv`/`hvc1` 样本描述盒内的 hvcC；sampleEntryStart 指向 box size 字段。 */
    fun clampSampleEntry(data: ByteArray, sampleEntryStart: Int, sampleEntryEnd: Int): Int {
        val limit = minOf(sampleEntryEnd, data.size)
        var pos = sampleEntryStart + 86
        var changed = 0
        while (pos + 8 <= limit) {
            val size = ((data[pos].toInt() and 0xFF) shl 24) or
                ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            if (size < 8 || pos + size > limit) break
            if (data[pos + 4] == 'h'.code.toByte() && data[pos + 5] == 'v'.code.toByte() &&
                data[pos + 6] == 'c'.code.toByte() && data[pos + 7] == 'C'.code.toByte()
            ) {
                changed += clampHvccBox(data, pos + 8, size - 8)
            }
            pos += size
        }
        return changed
    }

    private fun clampSpsNal(data: ByteArray, start: Int, end: Int): Boolean {
        if (end - start < 15) return false
        val rbsp = IntArray(end - start)
        val rawPos = IntArray(end - start)
        var rbspLen = 0
        var zeros = 0
        for (i in start until end) {
            val b = data[i].toInt() and 0xFF
            if (zeros >= 2 && b == 0x03) {
                zeros = 0
                continue
            }
            rbsp[rbspLen] = b
            rawPos[rbspLen] = i
            rbspLen++
            zeros = if (b == 0) zeros + 1 else 0
        }
        if (rbspLen < 15 || (rbsp[0] and 0x7E) != 0x42) return false

        val bits = BitReader(rbsp, rbspLen)
        return try {
            bits.resetBytes(2)
            bits.u(4)
            val maxSub = bits.u(3)
            bits.u(1)
            bits.u(2)
            bits.u(1)
            bits.u(5)
            bits.u(32)
            bits.u(48)
            val genLvlByte = bits.bytePos()
            val genLvl = bits.u(8)
            val subLevels = ArrayList<Int>()
            for (i in 0 until maxSub) {
                val profPresent = bits.u(1)
                val lvlPresent = bits.u(1)
                if (profPresent == 1) bits.skip(88)
                if (lvlPresent == 1) {
                    subLevels.add(bits.bytePos())
                    bits.u(8)
                }
            }
            if (maxSub > 0) {
                for (i in maxSub until 8) bits.u(2)
            }
            bits.ue()
            val chromaFormatIdc = bits.ue()
            if (chromaFormatIdc == 3) bits.u(1)
            bits.ue()
            bits.ue()
            if (genLvl <= MAX_SAFE_LEVEL_IDC) return false

            data[rawPos[genLvlByte]] = TARGET_LEVEL_IDC.toByte()
            for (subPos in subLevels) {
                val rawIdx = rawPos[subPos]
                val cur = data[rawIdx].toInt() and 0xFF
                if (cur > TARGET_LEVEL_IDC) data[rawIdx] = TARGET_LEVEL_IDC.toByte()
            }
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private class BitReader(private val buf: IntArray, private val len: Int, private var pos: Int = 0) {
        fun bytePos(): Int = pos / 8
        fun resetBytes(byteIndex: Int) { pos = byteIndex * 8 }
        fun skip(n: Int) { pos += n }
        fun u(n: Int): Int {
            var v = 0
            repeat(n) {
                if (pos >= len * 8) throw IllegalArgumentException("SPS bit overflow")
                val byte = buf[pos / 8]
                val bit = (byte shr (7 - (pos % 8))) and 1
                v = (v shl 1) or bit
                pos++
            }
            return v
        }
        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) {
                zeros++
                if (zeros > 31) throw IllegalArgumentException("ue overflow")
            }
            return if (zeros == 0) 0 else (1 shl zeros) - 1 + u(zeros)
        }
    }
}
