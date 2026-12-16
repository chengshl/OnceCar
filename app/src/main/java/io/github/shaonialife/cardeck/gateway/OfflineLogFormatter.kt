package io.github.shaonialife.cardeck.gateway

/** Local export preserves the original log lines, including protocol dumps. */
internal object OfflineLogFormatter {
    fun appLines(raw: String, redactor: LogRedactor): List<String> =
        raw.lineSequence().filter { it.isNotBlank() }.map(redactor::line).toList()

    fun format(title: String, version: String, device: String, lines: List<String>, time: String): String =
        buildString {
            appendLine("OnceCar 本地诊断日志（原始内容）")
            appendLine("类型: $title")
            appendLine("导出时间: $time")
            appendLine("应用版本: $version")
            appendLine("设备: $device")
            appendLine("行数: ${lines.size}")
            appendLine("说明: 本文件仅在用户主动保存后写入手机，不会自动上传。")
            appendLine("==================================================")
            lines.forEach { appendLine(it) }
        }
}
