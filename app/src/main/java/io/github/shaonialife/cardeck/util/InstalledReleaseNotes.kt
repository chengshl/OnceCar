package io.github.shaonialife.cardeck.util

import android.content.Context
import io.github.shaonialife.cardeck.R
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 当前已安装 APK 内嵌的版本更新说明解析与格式化工具。
 *
 * 构建期由 CI 将提交文案（`版本标题：` + `## 更新说明`）以 Base64 UTF-8 JSON 写入
 * `R.string.cardeck_installed_release_notes_b64`，应用离线即可查看当前版本的更新内容，
 * 无需联网，且不依赖私有更新组件（公开版同样可用）。
 */
object InstalledReleaseNotes {
    private const val MAX_TITLE_CHARS = 120
    private const val MAX_NOTES_CHARS = 2_000
    internal const val FALLBACK_NOTES = "当前安装包未内嵌详细更新说明（旧版或本地构建）。"
    private val COMMIT_REGEX = Regex("[0-9a-f]{40}")
    private val VERSION_TS_REGEX = Regex("[0-9]{14}")

    data class Info(
        val title: String,
        val notes: String,
        val builtAt: String,
        val sourceBranch: String,
        val sourceCommit: String,
        val hasEmbeddedNotes: Boolean,
    )

    fun load(context: Context): Info {
        val rawB64 = runCatching { context.getString(R.string.cardeck_installed_release_notes_b64) }.getOrDefault("")
        val origin = ""
        val commit = ""
        return parseBase64(rawB64, fallbackBranch = origin, fallbackCommit = commit)
    }

    internal fun parseBase64(
        rawB64: String,
        fallbackBranch: String = "",
        fallbackCommit: String = "",
    ): Info {
        val cleanFallbackBranch = cleanOrigin(fallbackBranch)
        val cleanFallbackCommit = cleanCommit(fallbackCommit)
        val trimmed = rawB64.trim()
        if (trimmed.isEmpty()) {
            return Info(
                title = "",
                notes = FALLBACK_NOTES,
                builtAt = "",
                sourceBranch = cleanFallbackBranch,
                sourceCommit = cleanFallbackCommit,
                hasEmbeddedNotes = false,
            )
        }
        return runCatching {
            val bytes = Base64.getDecoder().decode(trimmed)
            val obj = JSONObject(String(bytes, Charsets.UTF_8))
            val title = obj.optString("title").trim().take(MAX_TITLE_CHARS)
            val notes = obj.optString("notes").trim().take(MAX_NOTES_CHARS)
            val builtAt = obj.optString("builtAt").trim()
            val branch = cleanOrigin(obj.optString("sourceBranch")).ifBlank { cleanFallbackBranch }
            val commit = cleanCommit(obj.optString("sourceCommit")).ifBlank { cleanFallbackCommit }
            val hasNotes = title.isNotBlank() || notes.isNotBlank()
            Info(
                title = title,
                notes = notes.ifBlank { FALLBACK_NOTES },
                builtAt = builtAt,
                sourceBranch = branch,
                sourceCommit = commit,
                hasEmbeddedNotes = hasNotes,
            )
        }.getOrElse {
            Info(
                title = "",
                notes = FALLBACK_NOTES,
                builtAt = "",
                sourceBranch = cleanFallbackBranch,
                sourceCommit = cleanFallbackCommit,
                hasEmbeddedNotes = false,
            )
        }
    }

    /** 将 UTC ISO 构建时间（或 14 位时间戳版本名）格式化为北京时间展示。 */
    internal fun formatBeijingTime(
        builtAtIso: String,
        versionName: String,
    ): String {
        val beijing = TimeZone.getTimeZone("Asia/Shanghai")
        val iso = builtAtIso.trim()
        if (iso.isNotEmpty()) {
            val parsed =
                runCatching {
                    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                        isLenient = false
                    }.parse(iso)
                }.getOrNull()
            if (parsed != null) return formatDate(parsed, beijing) + "（北京时间）"
        }
        val ver = versionName.trim()
        if (VERSION_TS_REGEX.matches(ver)) {
            val parsed =
                runCatching {
                    SimpleDateFormat("yyyyMMddHHmmss", Locale.US).apply {
                        timeZone = beijing
                        isLenient = false
                    }.parse(ver)
                }.getOrNull()
            if (parsed != null) return formatDate(parsed, beijing) + "（北京时间）"
        }
        return ""
    }

    internal fun shortCommit(commit: String): String =
        cleanCommit(commit).take(8)

    fun formatDialogMessage(
        appLabel: String,
        versionName: String,
        versionCode: Long,
        info: Info,
    ): String {
        val sb = StringBuilder()
        val versionPart =
            buildString {
                if (appLabel.isNotBlank()) {
                    append(appLabel)
                    append(" · ")
                }
                append("#")
                append(versionCode)
                if (versionName.isNotBlank() && versionName != versionCode.toString()) {
                    append("（")
                    append(versionName)
                    append("）")
                }
            }
        sb.append("版本：").append(versionPart)
        if (info.sourceBranch.isNotBlank()) {
            sb.append("\n分支：").append(info.sourceBranch)
        }
        val timeText = formatBeijingTime(info.builtAt, versionName)
        val shaText = shortCommit(info.sourceCommit)
        if (timeText.isNotEmpty() || shaText.isNotEmpty()) {
            sb.append("\n构建：")
            sb.append(listOf(timeText, shaText).filter { it.isNotEmpty() }.joinToString(" · "))
        }
        sb.append("\n\n更新内容：\n").append(info.notes)
        return sb.toString()
    }

    private fun cleanOrigin(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.isEmpty() || trimmed == "unmarked") "" else trimmed
    }

    private fun cleanCommit(raw: String): String {
        val trimmed = raw.trim().lowercase(Locale.US)
        return if (COMMIT_REGEX.matches(trimmed)) trimmed else ""
    }

    private fun formatDate(
        date: Date,
        zone: TimeZone,
    ): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = zone }.format(date)
}
