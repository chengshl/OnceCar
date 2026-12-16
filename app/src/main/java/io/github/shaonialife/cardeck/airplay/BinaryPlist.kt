package io.github.shaonialife.cardeck.airplay

import java.io.ByteArrayOutputStream

/**
 * Apple 二进制 plist（bplist00）最小解析器：覆盖 /info 能力清单用到的类型
 * （null/bool/int/real/data/ASCII/UTF-16 字符串/UID/数组/字典）。
 * 返回值映射：Map<String,Any?> / List<Any?> / String / Long / Double / Boolean / ByteArray / null。
 */
object BinaryPlist {
    // ---- 编码：Map<String,Any?>/List/String/Long/Int/Boolean/Double/ByteArray ----

    fun encode(value: Any?): ByteArray {
        val objects = ArrayList<ByteArray>()
        val totalObjects = countObjects(value)
        val rootRef = encodeObject(value, objects, totalObjects)
        var offset = 8
        val offsets = IntArray(objects.size)
        objects.forEachIndexed { index, bytes ->
            offsets[index] = offset
            offset += bytes.size
        }
        val offsetIntSize = intBytes(offset)
        val refSize = intBytes(totalObjects)
        val tableSize = objects.size * offsetIntSize
        val tableOffset = offset

        val out = ByteArrayOutputStream(offset + tableSize + 32)
        out.write("bplist00".toByteArray(Charsets.US_ASCII))
        objects.forEach(out::write)
        offsets.forEach { writeUint(out, it.toLong(), offsetIntSize) }
        // trailer: unused(6) offsetIntSize(1) refSize(1) numObjects(8) topObject(8) offsetTableOffset(8)
        out.write(ByteArray(6))
        out.write(offsetIntSize)
        out.write(refSize)
        writeUint(out, objects.size.toLong(), 8)
        writeUint(out, rootRef.toLong(), 8)
        writeUint(out, tableOffset.toLong(), 8)
        // 根对象必须位于字节 8：本编码器先递归编码子对象、最后才追加根容器，
        // 默认根在末尾。CarPlay 210.81 一类的老车机**不查 trailer 的 topObject，
        // 直接读偏移 8**（catplay 上游 9ad3a7e「fix recent encoder regression with
        // CarPlay 210.81 that hardcodes expected offset of the root object」）。
        // Apple 的编码器本来也是根在前，这里按同一布局重排以匹配真实 iPhone。
        return makeRootFirst(out.toByteArray())
    }

    /**
     * 把根对象整体移到偏移 8，并修正偏移表（catplay `make_root_first` 同算法）。
     * 输入必须是本类刚生成的合法 bplist（根是最后一个对象），异常布局原样返回。
     */
    private fun makeRootFirst(data: ByteArray): ByteArray {
        if (data.size < 41 || !data.copyOfRange(0, 8).contentEquals("bplist00".toByteArray(Charsets.US_ASCII))) {
            return data
        }
        val trailer = data.size - 32
        val width = data[trailer + 6].toInt() and 0xFF
        if (width != 1 && width != 2 && width != 4 && width != 8) return data
        val count = readUint(data, trailer + 8, 8).toInt()
        val root = readUint(data, trailer + 16, 8).toInt()
        val table = readUint(data, trailer + 24, 8).toInt()
        if (root >= count ||
            table < 9 ||
            table.toLong() + count.toLong() * width > trailer
        ) {
            return data
        }

        fun entry(index: Int): Int = table + index * width
        val rootStart = readUint(data, entry(root), width).toInt()
        if (rootStart !in 8 until table) return data
        if (rootStart == 8) return data
        // 根之后（到偏移表之前）属于根对象的字节块；其余对象都排在它前面。
        var rootEnd = table
        for (index in 0 until count) {
            val offset = readUint(data, entry(index), width).toInt()
            if (offset !in 8 until table) return data
            if (offset > rootStart) rootEnd = minOf(rootEnd, offset)
        }
        val rootLen = rootEnd - rootStart
        if (rootLen <= 0) return data
        val out = data.copyOf()
        // data[8..rootEnd) 右旋 rootLen：等价于把根块搬到最前、其余对象顺延。
        val tailLen = rootEnd - 8 - rootLen
        System.arraycopy(data, rootStart, out, 8, rootLen)
        System.arraycopy(data, 8, out, 8 + rootLen, tailLen)
        for (index in 0 until count) {
            val at = entry(index)
            val offset = readUint(data, at, width).toInt()
            val adjusted =
                when {
                    index == root -> 8
                    offset < rootStart -> offset + rootLen
                    else -> offset
                }
            writeUint(out, adjusted.toLong(), width, at)
        }
        return out
    }

    private fun writeUint(
        target: ByteArray,
        value: Long,
        size: Int,
        offset: Int,
    ) {
        for (index in 0 until size) {
            target[offset + index] = (value ushr (8 * (size - 1 - index))).toByte()
        }
    }

    /** 预遍历：引用宽度必须按最终对象总数（含容器自身）确定。 */
    private fun countObjects(value: Any?): Int =
        when (value) {
            is List<*> -> 1 + value.sumOf { countObjects(it) }
            is Map<*, *> -> 1 + value.keys.sumOf { countObjects(it) } + value.values.sumOf { countObjects(it) }
            else -> 1
        }

    private fun encodeObject(
        value: Any?,
        objects: ArrayList<ByteArray>,
        total: Int,
    ): Int {
        val bytes =
            when (value) {
                null -> byteArrayOf(0x00)
                is Boolean -> byteArrayOf(if (value) 0x09 else 0x08)
                is Int -> encodeInt(value.toLong())
                is Long -> encodeInt(value)
                is Double -> byteArrayOf(0x23) + value.toRawBits().toBytes(8)
                is ByteArray -> withLength(0x40, value)
                is String -> encodeString(value)
                is List<*> -> {
                    val refs = value.map { encodeObject(it, objects, total) }
                    withLength(0xA0, refsToBytes(refs, total), refs.size)
                }

                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    val map = value as Map<String, Any?>
                    val keyRefs = map.keys.map { encodeObject(it, objects, total) }
                    val valueRefs = map.values.map { encodeObject(it, objects, total) }
                    withLength(0xD0, refsToBytes(keyRefs + valueRefs, total), map.size)
                }

                else -> throw IllegalArgumentException("不支持的 plist 类型 ${value.javaClass.simpleName}")
            }
        objects += bytes
        return objects.size - 1
    }

    private fun encodeString(value: String): ByteArray {
        val ascii = value.toByteArray(Charsets.US_ASCII)
        return if (value.all { it.code < 0x80 } && ascii.decodeToString() == value) {
            withLength(0x50, ascii)
        } else {
            withLength(0x60, value.toByteArray(Charsets.UTF_16BE), value.length)
        }
    }

    /**
     * 整数按 **有符号** 范围选宽度（bplist 规范：整数是有符号的，读取端按符号扩展）。
     *
     * 曾按无符号阈值选宽度：35449（0x8A79）被写成 2 字节，Apple 侧按 int16 读成
     * -30087。整型端口（timingPort/eventPort/dataPort）一旦落到 32768..65535 就会
     * 变成负值——接收端可能直接拒绝或绑定到错误端口。单测 `SessionSetupBodyTest`
     * 即由此发现。
     */
    private fun encodeInt(value: Long): ByteArray {
        val size =
            when {
                value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE -> 1
                value >= Short.MIN_VALUE && value <= Short.MAX_VALUE -> 2
                value >= Int.MIN_VALUE && value <= Int.MAX_VALUE -> 4
                else -> 8
            }
        return byteArrayOf((0x10 or (log2(size))).toByte()) + value.toBytes(size)
    }

    private fun withLength(
        marker: Int,
        payload: ByteArray,
        count: Int = payload.size,
    ): ByteArray {
        if (count < 15) return byteArrayOf((marker or count).toByte()) + payload
        val lengthBytes = encodeInt(count.toLong())
        return byteArrayOf((marker or 0x0F).toByte()) + lengthBytes + payload
    }

    private fun refsToBytes(
        refs: List<Int>,
        objectCount: Int,
    ): ByteArray {
        val width = intBytes(objectCount)
        val out = ByteArray(refs.size * width)
        refs.forEachIndexed { index, ref ->
            val value = ref.toLong()
            for (byte in 0 until width) {
                out[index * width + byte] = (value ushr (8 * (width - 1 - byte))).toByte()
            }
        }
        return out
    }

    private fun Long.toBytes(size: Int): ByteArray = writeBytes(this, size)

    private fun writeBytes(
        value: Long,
        size: Int,
    ): ByteArray =
        ByteArray(size) { index ->
            (value ushr (8 * (size - 1 - index))).toByte()
        }

    private fun writeUint(
        out: ByteArrayOutputStream,
        value: Long,
        size: Int,
    ) {
        out.write(writeBytes(value, size))
    }

    private fun intBytes(value: Int): Int =
        when {
            value < 0x100 -> 1
            value < 0x10000 -> 2
            value < 0x100000000 -> 4
            else -> 8
        }

    private fun log2(size: Int): Int =
        when (size) {
            1 -> 0
            2 -> 1
            4 -> 2
            else -> 3
        }

    // ---- 解析 ----

    fun parse(bytes: ByteArray): Any? {
        require(bytes.size >= 40) { "plist 太短（${bytes.size} 字节）" }
        require(
            bytes[0] == 0x62.toByte() &&
                bytes[1] == 0x70.toByte() &&
                bytes[2] == 0x6C.toByte() &&
                bytes[3] == 0x69.toByte() &&
                bytes[4] == 0x73.toByte() &&
                bytes[5] == 0x74.toByte() &&
                bytes[6] == 0x30.toByte() &&
                bytes[7] == 0x30.toByte(),
        ) { "不是 bplist00" }

        // 尾部 32 字节 trailer：unused(6) offsetIntSize(1) objectRefSize(1) numObjects(8) topObject(8) offsetTableOffset(8)
        val offsetIntSize = u8(bytes[bytes.size - 26])
        val objectRefSize = u8(bytes[bytes.size - 25])
        val num = readUint(bytes, bytes.size - 24, 8)
        val top = readUint(bytes, bytes.size - 16, 8)
        val table = readUint(bytes, bytes.size - 8, 8)
        require(offsetIntSize in 1..8 && objectRefSize in 1..8) { "plist trailer width" }
        require(num in 1..MAX_OBJECTS.toLong() && top in 0 until num) { "plist object count/root" }
        require(table in 9L..(bytes.size - 32).toLong() &&
            num * offsetIntSize <= bytes.size - 32L - table) { "plist offset table bounds" }
        val offsets = IntArray(num.toInt()) { index ->
            val pos = readUint(bytes, table.toInt() + index * offsetIntSize, offsetIntSize)
            require(pos in 8L until table) { "plist object offset" }
            pos.toInt()
        }
        val objectBytes = bytes.copyOfRange(0, table.toInt())
        return parseObject(objectBytes, offsets[top.toInt()], objectRefSize, offsets, ParseBudget(), 0)
    }

    private const val MAX_OBJECTS = 1 shl 20
    private class ParseBudget {
        private var remaining = MAX_OBJECTS.toLong()
        fun consume(n: Long) {
            require(n >= 0 && n <= remaining) { "plist expansion budget exceeded" }
            remaining -= n
        }
    }

    private fun parseObject(
        bytes: ByteArray,
        offset: Int,
        refSize: Int,
        offsets: IntArray,
        budget: ParseBudget,
        depth: Int,
    ): Any? {
        require(depth <= 64 && offset in 8 until bytes.size) { "plist depth/offset" }
        budget.consume(1)
        fun ref(at: Int): Int {
            val id = readUint(bytes, at, refSize)
            require(id in 0L until offsets.size.toLong()) { "plist reference out of bounds" }
            return offsets[id.toInt()]
        }
        fun bounds(start: Int, length: Long) {
            require(start >= 0 && length >= 0 && length <= bytes.size.toLong() - start) { "plist payload bounds" }
        }
        val marker = u8(bytes[offset])
        val type = marker ushr 4
        val info = marker and 0xF
        return when (type) {
            0x0 ->
                when (info) {
                    0x8 -> false
                    0x9 -> true
                    else -> null
                }

            0x1 -> readSigned(bytes, offset + 1, 1 shl info) // preserve E5 signed integer semantics

            0x2 ->
                when (info) {
                    0x2 -> Float.fromBits(readUint(bytes, offset + 1, 4).toInt()).toDouble()
                    0x3 -> Double.fromBits(readUint(bytes, offset + 1, 8))
                    else -> null
                }

            0x3 -> {
                require(info == 3) { "plist date width" }
                Double.fromBits(readUint(bytes, offset + 1, 8))
            }

            0x4 -> { // data
                val (count, start) = elementCount(bytes, offset, info)
                bounds(start, count.toLong())
                budget.consume(count.toLong())
                bytes.copyOfRange(start, start + count)
            }

            0x5 -> { // ASCII 字符串
                val (count, start) = elementCount(bytes, offset, info)
                bounds(start, count.toLong())
                budget.consume(count.toLong())
                String(bytes, start, count, Charsets.US_ASCII)
            }

            0x6 -> { // UTF-16BE 字符串
                val (count, start) = elementCount(bytes, offset, info)
                bounds(start, count * 2L)
                budget.consume(count.toLong())
                String(bytes, start, count * 2, Charsets.UTF_16BE)
            }

            0x7 -> {
                val (count, start) = elementCount(bytes, offset, info)
                bounds(start, count.toLong())
                budget.consume(count.toLong())
                String(bytes, start, count, Charsets.UTF_8)
            }

            0x8 -> readUint(bytes, offset + 1, info + 1) // UID width is independent of reference width

            0xA, 0xC -> { // array / set
                val (count, start) = elementCount(bytes, offset, info)
                bounds(start, count.toLong() * refSize)
                budget.consume(count.toLong())
                List(count) { index ->
                    parseObject(bytes, ref(start + index * refSize), refSize, offsets, budget, depth + 1)
                }
            }

            0xD -> { // dict
                val (count, start) = elementCount(bytes, offset, info)
                bounds(start, count.toLong() * 2 * refSize)
                budget.consume(count * 2L)
                val map = LinkedHashMap<String, Any?>(count)
                for (index in 0 until count) {
                    val key = parseObject(bytes, ref(start + index * refSize), refSize, offsets, budget, depth + 1)
                    map[key?.toString() ?: "#$index"] = parseObject(bytes, ref(start + (count + index) * refSize), refSize, offsets, budget, depth + 1)
                }
                map
            }

            else -> null
        }
    }

    /** 集合/字符串/数据长度：info<0xF 时长度就是 info；否则长度存在随后的 int 对象里。 */
    private fun elementCount(
        bytes: ByteArray,
        offset: Int,
        info: Int,
    ): Pair<Int, Int> {
        if (info != 0xF) return info to offset + 1
        require(offset + 1 < bytes.size) { "plist length missing" }
        val intMarker = u8(bytes[offset + 1])
        require(intMarker ushr 4 == 0x1) { "期望长度 int 对象，得到 0x${intMarker.toString(16)}" }
        val intSize = 1 shl (intMarker and 0xF)
        // Extended bplist lengths are unsigned (e.g. 0xB6 means 182, not -74).
        val count = readUint(bytes, offset + 2, intSize)
        require(count in 0L..MAX_OBJECTS.toLong()) { "plist length bound" }
        return count.toInt() to offset + 2 + intSize
    }

    private fun readSigned(
        bytes: ByteArray,
        offset: Int,
        size: Int,
    ): Long {
        require(size in 1..8 && offset >= 0 && size <= bytes.size - offset) { "plist integer bounds" }
        var value = if (bytes[offset].toInt() and 0x80 != 0) -1L else 0L
        repeat(size) { value = (value shl 8) or u8(bytes[offset + it]).toLong() }
        return value
    }

    private fun readUint(
        bytes: ByteArray,
        offset: Int,
        size: Int,
    ): Long {
        require(size in 1..8 && offset >= 0 && size <= bytes.size - offset) { "plist read bounds" }
        var value = 0L
        repeat(size) { value = (value shl 8) or u8(bytes[offset + it]).toLong() }
        return value
    }

    private fun u8(byte: Byte): Int = byte.toInt() and 0xFF
}
