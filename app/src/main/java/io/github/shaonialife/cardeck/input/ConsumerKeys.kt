package io.github.shaonialife.cardeck.input

import android.view.KeyEvent

/**
 * 车机 Consumer Control HID 报告 → Android 媒体键。
 *
 * 车机/方向盘媒体键在 CarPlay 里走 HID 通路（不是 AirPlay 事件命令），设备通常是
 * `eso_playback`（奥迪 `/info` hidDevices[0]，uuid=0）。
 *
 * **报文字节是 Usage 数组的下标，不是 Usage ID**（2026-10-17 实测定谳）：
 * 奥迪描述符 `LogicalMin 0 / LogicalMax 8 + ReportSize 8 + ReportCount 1 +
 * Input(Data,Array,Abs)`，Usage 列表按序声明 9 项（0x0000、0xB0、0xB1、0xB3、0xB4、
 * 0xB5、0xB6、0xB9、0xBC）——Array 语义下 1 字节报告给出的是「第几项」。
 * 实测：按下「下一首」收到 0x05、按下「上一首」收到 0x06，分别对应 usages[5]=0xB5、
 * usages[6]=0xB6；若把字节直接当 Usage ID 会得到 0x05/0x06 → 无对应键（原先的 bug）。
 *
 * 因此这里**解析设备自带的 HID 描述符**得到 Usage 数组顺序（不写死某一台车机），
 * 再按下标取值；描述符不可用时回退「字节即 Usage ID」的直读语义。
 */
object ConsumerKeys {
    /** Consumer 页面（Generic Desktop 之外最常用的多媒体页）。 */
    private const val USAGE_PAGE_CONSUMER = 0x0C

    /**
     * 一台 HID 设备的 Consumer 键映射。
     *
     * @param usages 按下标排列的 Usage ID（解析自描述符，保持声明顺序）
     * @param isArray true=报文值是 usages 下标（标准 Array 语义）；false=值即 Usage ID
     */
    class KeyMap(
        val usages: List<Int>,
        val isArray: Boolean,
    ) {
        /** 报告值 → Usage ID；0 或越界返回 null（0 = 无按键/释放）。 */
        fun usageFor(reportValue: Int): Int? {
            if (reportValue == 0) return null
            return if (isArray) {
                usages.getOrNull(reportValue)?.takeIf { it != 0 }
            } else {
                reportValue
            }
        }

        /** Test: descriptor-declared variable reports are bitmaps, not usage IDs. */
        fun usagesFor(report: ByteArray): List<Int> {
            if (report.isEmpty()) return emptyList()
            if (isArray) return listOfNotNull(usageFor(report[0].toInt() and 0xff))
            return usages.filterIndexed { index, usage ->
                usage != 0 && index / 8 < report.size &&
                    ((report[index / 8].toInt() ushr (index % 8)) and 1) == 1
            }
        }
    }

    /**
     * 解析 HID 描述符里的 Consumer Usage 数组。
     * 只取第一个「UsagePage=Consumer」的 Application Collection 内的 Usage 项；
     * 描述符不含 Consumer 页时返回 null（该设备不是媒体键）。
     *
     * 支持短条目编码（bSize: 0→0字节 / 1→1 / 2→2 / 3→4）。
     */
    fun parseDescriptor(descriptor: ByteArray): KeyMap? {
        var index = 0
        var page = 0
        var inConsumerApp = false
        var sawConsumerPage = false
        val usages = ArrayList<Int>()
        var isArray = true

        while (index < descriptor.size) {
            val prefix = descriptor[index].toInt() and 0xFF
            val size = prefix and 0x03
            val type = (prefix shr 2) and 0x03
            val tag = (prefix shr 4) and 0x0F
            val dataBytes =
                when (size) {
                    0 -> 0
                    1 -> 1
                    2 -> 2
                    else -> 4
                }
            if (index + 1 + dataBytes > descriptor.size) break
            var value = 0
            for (offset in 0 until dataBytes) {
                value = value or ((descriptor[index + 1 + offset].toInt() and 0xFF) shl (8 * offset))
            }
            index += 1 + dataBytes

            when {
                // 全局项：Usage Page
                type == 1 && tag == 0x0 -> {
                    page = value
                    if (value == USAGE_PAGE_CONSUMER) sawConsumerPage = true
                }
                // 全局项：Logical Maximum（Array 报告里用于界定下标范围）
                type == 1 && tag == 0x2 -> Unit
                // 局部项：Usage（1 或 2 字节）——收进当前 Consumer Application 的数组
                type == 2 && tag == 0x0 -> {
                    if (inConsumerApp && sawConsumerPage) usages += value
                }
                // 主项：Collection / EndCollection
                type == 0 && tag == 0xA -> {
                    // 仅当当前页是 Consumer 且处于顶层 Application 时开启收集
                    if (!inConsumerApp && page == USAGE_PAGE_CONSUMER) inConsumerApp = true
                }
                type == 0 && tag == 0xC -> {
                    if (inConsumerApp) return KeyMap(usages, isArray)
                }
                // 主项：Input——bit1=0 表示 Array（值是下标），=1 表示 Variable（值是位图）
                type == 0 && tag == 0x8 -> {
                    if (inConsumerApp && (value and 0x01) == 0) isArray = (value and 0x02) == 0
                }
            }
        }
        if (sawConsumerPage && usages.isNotEmpty()) return KeyMap(usages, isArray)
        return null
    }

    /** Usage ID → Android 媒体键；无对应键返回 0（如 Repeat）。 */
    fun keyCodeFor(usage: Int): Int =
        when (usage) {
            0xB0 -> KeyEvent.KEYCODE_MEDIA_PLAY
            0xB1 -> KeyEvent.KEYCODE_MEDIA_PAUSE
            0xB3 -> KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            0xB4 -> KeyEvent.KEYCODE_MEDIA_REWIND
            0xB5 -> KeyEvent.KEYCODE_MEDIA_NEXT
            0xB6 -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            0xB9 -> KeyEvent.KEYCODE_MEDIA_STOP
            else -> 0
        }

    /** 可读名称（日志用）。 */
    fun nameOf(usage: Int): String =
        when (usage) {
            0xB0 -> "播放"
            0xB1 -> "暂停"
            0xB3 -> "快进"
            0xB4 -> "快退"
            0xB5 -> "下一首"
            0xB6 -> "上一首"
            0xB9 -> "停止"
            0xBC -> "循环"
            else -> "未知(0x%02x)".format(usage)
        }
}
