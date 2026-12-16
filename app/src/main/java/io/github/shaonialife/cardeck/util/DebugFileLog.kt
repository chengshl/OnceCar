package io.github.shaonialife.cardeck.util

import android.content.Context
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 全局调试文件日志（files/main_debug.log）。
 *
 * 荣耀机型 logcat 被 HKS 加密，本文件是 adb 侧唯一调试通道（run-as 读取）。
 * MainActivity 与 CarPlayService（投影生命周期诊断）共用同一把锁，避免同文件并发写交叉。
 */
object DebugFileLog {
    private val lock = Any()
    private val timestamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun subscribe(listener: (String) -> Unit): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    /**
     * 「本次进程启动」标记行。日志文件跨进程保留（最多 2MB），用户反馈问题时
     * 历史轮次的日志会把真正有用的部分淹没——导出默认只取最后一条标记之后的内容。
     * 标记本身写进文件而不是只记内存偏移：文件可能被 2MB 截断，偏移会失效。
     */
    const val SESSION_MARKER = "===== OnceCar 进程启动（本次日志起点）====="
    internal const val LEGACY_SESSION_MARKER = "===== CarDeck 进程启动（本次日志起点）====="

    private fun markers(text: String): List<Pair<Int, Int>> =
        listOf(SESSION_MARKER, LEGACY_SESSION_MARKER).flatMap { marker ->
            Regex(Regex.escape(marker)).findAll(text).map { it.range.first to (it.range.last + 1) }.toList()
        }.sortedBy { it.first }

    /**
     * 写入本次启动标记。由 [io.github.shaonialife.cardeck.SenderApp.onCreate] 调用一次；
     * 重复调用会产生多条标记，导出仍取最后一条，行为安全。
     */
    fun markSessionStart(context: Context) {
        append(context, SESSION_MARKER)
    }

    /**
     * 读取日志正文。[currentSessionOnly] = true 时只返回最后一条 [SESSION_MARKER]
     * 之后的内容（无标记时返回全文——首次安装/旧版本文件都属这种情形）。
     */
    fun read(
        context: Context,
        currentSessionOnly: Boolean,
    ): String? =
        runCatching {
            val text = File(context.filesDir, "main_debug.log").readText(Charsets.UTF_8)
            if (currentSessionOnly) currentSessionSlice(text) else text
        }.getOrNull()

    /**
     * 取最后一条启动标记之后的内容（纯函数，单测覆盖边界）。
     * 无标记 → 全文：旧版本写入的文件里没有标记，此时全量比空更好。
     */
    internal fun currentSessionSlice(text: String): String {
        val last = markers(text).lastOrNull()
        return if (last == null) text else text.substring(last.second)
    }

    /**
     * Previous process session (not the current one). Useful for evidence
     * after an OS restart: onCreate has already appended a NEW start marker,
     * but main_debug.log itself survives process/phone restarts.
     * Empty result means evidence is unavailable, never imply there was no crash.
     */
    internal fun previousSessionSlice(text: String): String {
        val found = markers(text)
        val latest = found.lastOrNull() ?: return ""
        val older = found.getOrNull(found.lastIndex - 1)
        return text.substring(older?.second ?: 0, latest.first)
    }

    fun readPreviousSession(context: Context): String? =
        runCatching {
            previousSessionSlice(File(context.filesDir, "main_debug.log").readText(Charsets.UTF_8))
        }.getOrNull()

    /** Three most recent *completed* process sessions, oldest first. */
    internal fun priorSessionSlices(text: String, limit: Int = 3): List<String> {
        if (limit <= 0) return emptyList()
        val found = markers(text)
        return found.zipWithNext { previous, next ->
            text.substring(previous.second, next.first)
        }.filter { it.isNotBlank() }.takeLast(limit)
    }

    fun readPriorSessions(context: Context): List<String> =
        runCatching {
            priorSessionSlices(File(context.filesDir, "main_debug.log").readText(Charsets.UTF_8))
        }.getOrDefault(emptyList())

    fun append(
        context: Context,
        message: String,
    ) {
        try {
            synchronized(lock) {
                val file = File(context.filesDir, "main_debug.log")
                // 超限直接删会连「本次启动」标记一起丢（导出就退化为全量历史）。
                // 删后立即重写一条标记，保证截断后的新文件仍能按会话切分。
                if (file.length() > 2_000_000) {
                    file.delete()
                    FileWriter(
                        file,
                        true,
                    ).use {
                        it
                            .append('[')
                            .append(timestamp.format(Date()))
                            .append("] ")
                            .append(SESSION_MARKER)
                            .append('\n')
                    }
                }
                FileWriter(file, true).use { writer ->
                    writer
                        .append('[')
                        .append(timestamp.format(Date()))
                        .append("] ")
                        .append(message)
                        .append('\n')
                }
            }
        } catch (_: Throwable) {
        }
        // Never do network IO while holding the log file lock.
        listeners.forEach { listener -> runCatching { listener(message) } }
    }
}
