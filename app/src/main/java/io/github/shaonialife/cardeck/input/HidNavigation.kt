package io.github.shaonialife.cardeck.input

import android.view.KeyEvent

/**
 * 车机「导航类」HID（iDrive 旋钮 / 四向拨杆 / 确认返回键）→ Android 方向键。
 *
 * 与 ConsumerKeys（0x0C 媒体键）分工明确：Generic Desktop（0x01）的 Wheel/Dial/Hat/DPAD
 * 或 Button（0x09）导航按键解析为边沿/步进增量，注入到车机当前活动虚拟屏。
 */
object HidNavigation {
    private const val USAGE_PAGE_GENERIC_DESKTOP = 0x01
    private const val USAGE_PAGE_BUTTON = 0x09

    private const val USAGE_DIAL = 0x37
    private const val USAGE_WHEEL = 0x38
    private const val USAGE_HAT_SWITCH = 0x39
    private const val USAGE_DPAD_UP = 0x90
    private const val USAGE_DPAD_DOWN = 0x91
    private const val USAGE_DPAD_RIGHT = 0x92
    private const val USAGE_DPAD_LEFT = 0x93

    /** 单次报告最多走几步（旋钮快拧时避免一次注入几十个按键把 UI 卡死）。 */
    private const val MAX_STEPS = 5

    enum class FieldKind {
        WHEEL,
        HAT,
        DPAD_UP,
        DPAD_DOWN,
        DPAD_LEFT,
        DPAD_RIGHT,
        BUTTON_SELECT,
        BUTTON_BACK,
    }

    data class BitField(
        val kind: FieldKind,
        val bitOffset: Int,
        val bitSize: Int,
        val signed: Boolean,
    )

    data class NavMap(
        val fields: List<BitField>,
        val hasReportId: Boolean,
        val reportId: Int,
    )

    private val lastButtonMask = HashMap<String, Int>()
    private val lastHat = HashMap<String, Int>()

    /**
     * 解析 HID 描述符中的 Generic Desktop 旋钮 / 八向帽 / 方向键与按钮字段。
     * 非导航设备（如纯 Digitizer 触摸屏或纯 Consumer 媒体键）返回 null。
     */
    fun parseDescriptor(descriptor: ByteArray): NavMap? {
        var index = 0
        var page = 0
        var reportSize = 0
        var reportCount = 0
        var logicalMin = 0
        var logicalMax = 0
        var usageMin = -1
        var usageMax = -1
        val localUsages = ArrayList<Int>()
        var bitOffset = 0
        var currentReportId = 0
        var hasReportId = false
        var navReportId = 0
        val fields = ArrayList<BitField>()

        while (index < descriptor.size) {
            val prefix = descriptor[index].toInt() and 0xFF
            if (prefix == 0xFE) break
            val size =
                when (prefix and 0x03) {
                    0 -> 0
                    1 -> 1
                    2 -> 2
                    else -> 4
                }
            if (index + 1 + size > descriptor.size) break
            var value = 0
            for (offset in 0 until size) {
                value = value or ((descriptor[index + 1 + offset].toInt() and 0xFF) shl (8 * offset))
            }
            val signedValue =
                when (size) {
                    1 -> value.toByte().toInt()
                    2 -> value.toShort().toInt()
                    else -> value
                }
            index += 1 + size
            val type = (prefix shr 2) and 0x03
            val tag = (prefix shr 4) and 0x0F

            when {
                // Global items
                type == 1 && tag == 0x0 -> page = value
                type == 1 && tag == 0x1 -> logicalMin = signedValue
                type == 1 && tag == 0x2 -> logicalMax = signedValue
                type == 1 && tag == 0x7 -> reportSize = value
                type == 1 && tag == 0x8 -> {
                    hasReportId = true
                    currentReportId = value
                    bitOffset = 0
                }
                type == 1 && tag == 0x9 -> reportCount = value
                // Local items
                type == 2 && tag == 0x0 -> localUsages.add(value)
                type == 2 && tag == 0x1 -> usageMin = value
                type == 2 && tag == 0x2 -> usageMax = value
                // Main Input item
                type == 0 && tag == 0x8 -> {
                    val isConstant = (value and 0x01) != 0
                    val expandedUsages =
                        when {
                            localUsages.isNotEmpty() -> localUsages
                            usageMin >= 0 && usageMax >= usageMin -> (usageMin..usageMax).toList()
                            else -> emptyList()
                        }
                    if (!isConstant && reportSize > 0 && reportCount > 0) {
                        for (i in 0 until reportCount) {
                            val usage = expandedUsages.getOrNull(i) ?: expandedUsages.lastOrNull() ?: -1
                            val kind = classifyUsage(page, usage)
                            if (kind != null) {
                                if (fields.isEmpty()) navReportId = currentReportId
                                if (currentReportId == navReportId) {
                                    fields.add(
                                        BitField(
                                            kind = kind,
                                            bitOffset = bitOffset + i * reportSize,
                                            bitSize = reportSize,
                                            signed = logicalMin < 0,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                    bitOffset += reportSize * reportCount
                    localUsages.clear()
                    usageMin = -1
                    usageMax = -1
                }
                // Main Output / Feature / Collection reset local usages
                type == 0 -> {
                    localUsages.clear()
                    usageMin = -1
                    usageMax = -1
                }
            }
        }
        val hasNavSpecific =
            fields.any {
                it.kind == FieldKind.WHEEL ||
                    it.kind == FieldKind.HAT ||
                    it.kind == FieldKind.DPAD_UP ||
                    it.kind == FieldKind.DPAD_DOWN ||
                    it.kind == FieldKind.DPAD_LEFT ||
                    it.kind == FieldKind.DPAD_RIGHT
            }
        if (!hasNavSpecific) return null
        return NavMap(fields = fields, hasReportId = hasReportId, reportId = navReportId)
    }

    private fun classifyUsage(
        page: Int,
        usage: Int,
    ): FieldKind? =
        when (page) {
            USAGE_PAGE_GENERIC_DESKTOP ->
                when (usage) {
                    USAGE_WHEEL, USAGE_DIAL -> FieldKind.WHEEL
                    USAGE_HAT_SWITCH -> FieldKind.HAT
                    USAGE_DPAD_UP -> FieldKind.DPAD_UP
                    USAGE_DPAD_DOWN -> FieldKind.DPAD_DOWN
                    USAGE_DPAD_LEFT -> FieldKind.DPAD_LEFT
                    USAGE_DPAD_RIGHT -> FieldKind.DPAD_RIGHT
                    else -> null
                }

            USAGE_PAGE_BUTTON ->
                when (usage) {
                    1 -> FieldKind.BUTTON_SELECT
                    2 -> FieldKind.BUTTON_BACK
                    else -> null
                }

            else -> null
        }

    /**
     * 解析一帧导航 HID 报告并返回需要注入的 Android 按键序列。
     */
    fun parseReport(
        uuid: String,
        navMap: NavMap,
        report: ByteArray,
    ): List<Int> {
        val payloadOffset =
            if (navMap.hasReportId) {
                if (report.isEmpty() || (report[0].toInt() and 0xFF) != navMap.reportId) return emptyList()
                1
            } else {
                0
            }
        var mask = 0
        var delta: Int? = null
        var hat: Int? = null
        for (field in navMap.fields) {
            val v = readBits(report, payloadOffset, field.bitOffset, field.bitSize, field.signed) ?: continue
            when (field.kind) {
                FieldKind.WHEEL -> if (v != 0) delta = (delta ?: 0) + v
                FieldKind.HAT -> hat = v
                FieldKind.BUTTON_SELECT -> if (v != 0) mask = mask or 0x01
                FieldKind.DPAD_UP -> if (v != 0) mask = mask or 0x02
                FieldKind.DPAD_DOWN -> if (v != 0) mask = mask or 0x04
                FieldKind.DPAD_LEFT -> if (v != 0) mask = mask or 0x08
                FieldKind.DPAD_RIGHT -> if (v != 0) mask = mask or 0x10
                FieldKind.BUTTON_BACK -> if (v != 0) mask = mask or 0x20
            }
        }
        return handleRaw(uuid, mask, delta, hat)
    }

    private fun readBits(
        bytes: ByteArray,
        byteOffset: Int,
        bitOffset: Int,
        bitSize: Int,
        signed: Boolean,
    ): Int? {
        if (bitSize <= 0 || bitSize > 32) return null
        val totalBits = (bytes.size - byteOffset) * 8
        if (totalBits < bitOffset + bitSize) return null
        var acc = 0
        for (b in 0 until bitSize) {
            val pos = bitOffset + b
            val byteIdx = byteOffset + (pos ushr 3)
            val bitIdx = pos and 0x07
            val bit = (bytes[byteIdx].toInt() ushr bitIdx) and 0x01
            acc = acc or (bit shl b)
        }
        if (signed && bitSize < 32) {
            val signBit = 1 shl (bitSize - 1)
            if ((acc and signBit) != 0) {
                acc = acc or (-1 shl bitSize)
            }
        }
        return acc
    }

    /**
     * 处理导航边沿与旋钮步进增量，返回需要注入的 Android 按键序列。
     */
    fun handleRaw(
        uuid: String,
        mask: Int,
        delta: Int?,
        hat: Int?,
    ): List<Int> {
        val keys = ArrayList<Int>(3)
        if (hat != null) {
            if (hat != lastHat[uuid]) {
                lastHat[uuid] = hat
                keys.addAll(hatKeys(hat))
            }
        }
        val pressed = mask and (lastButtonMask[uuid] ?: 0).inv()
        lastButtonMask[uuid] = mask
        if (pressed != 0) {
            if ((pressed and 0x01) != 0) keys += KeyEvent.KEYCODE_DPAD_CENTER
            if ((pressed and 0x02) != 0) keys += KeyEvent.KEYCODE_DPAD_UP
            if ((pressed and 0x04) != 0) keys += KeyEvent.KEYCODE_DPAD_DOWN
            if ((pressed and 0x08) != 0) keys += KeyEvent.KEYCODE_DPAD_LEFT
            if ((pressed and 0x10) != 0) keys += KeyEvent.KEYCODE_DPAD_RIGHT
            if ((pressed and 0x20) != 0) keys += KeyEvent.KEYCODE_BACK
        }
        if (delta != null && delta != 0) {
            val key = if (delta > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
            repeat(kotlin.math.abs(delta).coerceAtMost(MAX_STEPS)) { keys += key }
        }
        return keys
    }

    private fun hatKeys(hat: Int): List<Int> =
        when (hat) {
            0 -> listOf(KeyEvent.KEYCODE_DPAD_UP)
            1 -> listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT)
            2 -> listOf(KeyEvent.KEYCODE_DPAD_RIGHT)
            3 -> listOf(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)
            4 -> listOf(KeyEvent.KEYCODE_DPAD_DOWN)
            5 -> listOf(KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)
            6 -> listOf(KeyEvent.KEYCODE_DPAD_LEFT)
            7 -> listOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT)
            else -> emptyList()
        }

    fun reset() {
        lastButtonMask.clear()
        lastHat.clear()
    }

    fun nameOf(keyCode: Int): String =
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> "上"
            KeyEvent.KEYCODE_DPAD_DOWN -> "下"
            KeyEvent.KEYCODE_DPAD_LEFT -> "左"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "右"
            KeyEvent.KEYCODE_DPAD_CENTER -> "确认"
            KeyEvent.KEYCODE_BACK -> "返回"
            else -> "$keyCode"
        }
}
