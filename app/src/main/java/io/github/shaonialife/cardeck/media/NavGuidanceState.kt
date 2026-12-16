package io.github.shaonialife.cardeck.media

import android.graphics.Bitmap
import io.github.shaonialife.cardeck.launcher.VirtualLauncher
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 导航通知解析后的实时路口状态，供仪表盘地图小卡片渲染。
 */
object NavGuidanceState {
    val NAV_PACKAGES: Set<String> =
        setOf(
            "com.autonavi.minimap",
            "com.autonavi.amapauto",
            "com.baidu.BaiduMap",
            "com.tencent.map",
        )

    data class Guidance(
        val pkg: String,
        val icon: Bitmap? = null,
        val distance: String,
        val instruction: String,
        val eta: String? = null,
        val updatedAtMs: Long = 0L,
    )

    @Volatile
    var current: Guidance? = null
        private set

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun publish(value: Guidance?) {
        val old = current
        val textChanged =
            old?.pkg != value?.pkg ||
                old?.distance != value?.distance ||
                old?.instruction != value?.instruction ||
                old?.eta != value?.eta
        val iconChanged = old?.icon !== value?.icon
        current = value
        if (textChanged) {
            VirtualLauncher.logSink?.invoke(
                "NAV-CARD: " +
                    (
                        value?.let {
                            listOfNotNull(
                                it.distance.takeIf(String::isNotBlank),
                                it.instruction.takeIf(String::isNotBlank),
                                it.eta?.takeIf(String::isNotBlank),
                            ).joinToString(" | ")
                        } ?: "未在导航"
                    ),
            )
        }
        if (!textChanged && !iconChanged) return
        listeners.forEach { runCatching { it() } }
    }
}

/**
 * 纯函数导航通知文案解析器（兼容高德/百度/腾讯常见通知格式）。
 */
object NavNotificationParser {
    data class ParsedGuidance(
        val distance: String,
        val instruction: String,
        val eta: String?,
    )

    private val distanceRegex =
        Regex("""(\d+(?:\.\d+)?\s*(?:公里|千米|米|km|m))""", RegexOption.IGNORE_CASE)

    private val etaRegex =
        Regex("""(剩余|预计|到达|分钟|小时|约\s*\d+)""")

    private val actionHintRegex =
        Regex("""(左转|右转|直行|掉头|环岛|靠左|靠右|进入|驶入|出口|高架|隧道|服务区|目的地|终点|前方|后|向|路|街|道|桥|口)""")

    private val genericNoise =
        setOf(
            "正在导航",
            "导航中",
            "高德地图",
            "高德导航",
            "百度地图",
            "腾讯地图",
            "点击返回导航",
            "返回导航",
            "继续导航",
            "导航已开始",
            "驾车导航",
            "驾车导航中",
            "实时导航",
        )

    fun parse(rawTexts: List<String>): ParsedGuidance? {
        val lines =
            rawTexts
                .flatMap { it.split('\n', '·', '|') }
                .map { it.trim().replace(Regex("\\s+"), " ") }
                .filter { it.isNotBlank() && it !in genericNoise }
                .distinct()
        if (lines.isEmpty()) return null

        var eta: String? = null
        val guidanceLines = ArrayList<String>()
        for (line in lines) {
            if (eta == null && etaRegex.containsMatchIn(line) && !line.contains("前方")) {
                eta = line
            } else {
                guidanceLines.add(line)
            }
        }

        if (guidanceLines.isEmpty()) return null

        var distance = ""
        val instructionParts = ArrayList<String>()
        for (line in guidanceLines) {
            val match = distanceRegex.find(line)
            if (distance.isEmpty() && match != null) {
                distance = match.groupValues[1].replace(" ", "")
                val remainder =
                    line
                        .removeRange(match.range)
                        .replace(Regex("""^(?:前方|约|距离|在)\s*"""), "")
                        .replace(Regex("""^[，,、\s]+"""), "")
                        .trim()
                if (remainder.isNotBlank() && remainder !in genericNoise) {
                    instructionParts.add(remainder)
                }
            } else {
                instructionParts.add(line)
            }
        }

        val instruction =
            instructionParts
                .joinToString(" ")
                .trim()
                .replace(Regex("\\s+"), " ")

        val hasAction = instruction.isNotBlank() && actionHintRegex.containsMatchIn(instruction)
        if (distance.isEmpty() && !hasAction) return null

        val finalInstruction =
            when {
                instruction.isNotBlank() -> instruction
                distance.isNotBlank() -> "沿当前道路行驶"
                else -> return null
            }

        return ParsedGuidance(
            distance = distance,
            instruction = finalInstruction,
            eta = eta,
        )
    }
}
