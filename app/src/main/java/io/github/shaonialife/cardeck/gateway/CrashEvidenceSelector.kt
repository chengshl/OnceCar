package io.github.shaonialife.cardeck.gateway

/**
 * Manual, bounded crash-evidence summary. A retained DropBox crash is not a new crash;
 * preserve original event time and exception context for local export.
 */
internal object CrashEvidenceSelector {
    private const val SESSION_BREAK = "=== CarDeck 前次进程分隔 ==="
    private const val MAX_LINES = 256 // Bounded local diagnostic summary line budget.
    private val tags = listOf(
        "system_server_crash", "system_app_crash", "system_app_anr",
        "system_server_watchdog", "SYSTEM_RESTART", "SYSTEM_LAST_KMSG",
        "SYSTEM_TOMBSTONE", "system_app_native_crash",
    )
    private val clue = Regex(
        "FATAL|Exception|ANR|Watchdog|system_server|rescue.?party|reboot|restart|" +
            "tombstone|signal [0-9]+|WindowContextListenerImpl|DisplayManager|" +
            "Bluetooth|BT-ADAPTER|SHIZUKU|SESSION|LINK closed|crash|崩溃|重启|蓝牙",
        RegexOption.IGNORE_CASE,
    )
    private val systemNativePriority = Regex(
        "Abort message:|Fatal signal [0-9]+|signal [0-9]+ \\(SIG|SIGABRT|SIGSEGV|SIGBUS|SIGILL|SIGFPE|" +
            "Cmdline:\\s*system_server|>>>\\s*system_server\\s*<<<|pid\\s+[0-9]+\\s+\\(system_server\\)|" +
            "Process:\\s*system_server|system_server died|Watchdog",
        RegexOption.IGNORE_CASE,
    )
    private val keyFault = Regex(
        "FATAL|Exception|Caused by:|Process:|Subject:|Reason:|ANR in|signal [0-9]+|Fatal signal [0-9]+|" +
            "SIGABRT|SIGSEGV|Cmdline:|>>>\\s*\\S+\\s*<<<|Cause:|" +
            "WindowContainer|RootWindowContainer|DisplayManager|Abort message|backtrace:|system_server died",
        RegexOption.IGNORE_CASE,
    )
    private val stackFrame = Regex(
        """(?:^(?:at\s+|#\d\d\s+|native:\s+|Caused by:)|#\d{2}\s+pc\s+[0-9a-f]+)""",
        RegexOption.IGNORE_CASE,
    )
    private val tombstoneBoilerplate = Regex(
        """^(?:isPrevious:|Build:|Build fingerprint:|Hardware:|Revision:|Bootloader:|Radio:|Kernel:|Dropped-Count:|ABI:|Timestamp:|uid:|\*{3,})""",
        RegexOption.IGNORE_CASE,
    )
    private val noise = Regex("""^(?:VIDEO: 帧|RAW (?:tx|rx):|IAPLINK: tx\(|IAPLINK: rx\()""")
    private val noEntries = Regex(
        "No entries|No matching|permission denied|Can't find|not found|error:|unknown option",
        RegexOption.IGNORE_CASE,
    )
    private val metadata = Regex(
        """^(?:={3,}|Drop box contents:|Max entries:|Low priority rate limit|Low priority tags:|Searching for:)""",
        RegexOption.IGNORE_CASE,
    )
    private val fullEventDate = Regex("""\b\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?\b""")

    fun joinPriorSessions(sessions: List<String>): String = sessions.joinToString("\n$SESSION_BREAK\n")

    /** Stable identity for one dated event, rather than a stack common to many events. */
    fun datedCrashId(preview: List<String>): String? =
        preview.firstNotNullOfOrNull { line ->
            val match = Regex("""^\[DropBox:(system_server_crash|system_app_crash|system_app_anr|system_app_native_crash|SYSTEM_TOMBSTONE)\]""").find(line)
            if (match != null && fullEventDate.containsMatchIn(line)) {
                val timestamp = fullEventDate.find(line)?.value ?: return@firstNotNullOfOrNull null
                match.groupValues[1] + "@" + timestamp
            } else null
        }

    private fun latestEntry(raw: String, tag: String): Pair<List<String>, Boolean> {
        val lines = raw.lineSequence().map { it.trim() }
            .filter { it.isNotBlank() && !noEntries.containsMatchIn(it) }.toList()
        // "dumpsys dropbox --print" emits a date and tag for each entry.
        // Count metadata must never be treated as an event timestamp.
        val header = Regex(
            """^\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}:\d{2}(?:\.\d+)?\s+""" +
                Regex.escape(tag) + """\s+\(""",
            RegexOption.IGNORE_CASE,
        )
        val newest = lines.indexOfLast { header.containsMatchIn(it) }
        return if (newest >= 0) lines.drop(newest) to true
        else lines.filterNot { metadata.containsMatchIn(it) }.takeLast(128) to false
    }

    private fun selectCrashBufferLines(
        raw: String?,
        limit: Int,
        includeAndroidRuntime: Boolean,
    ): List<String> {
        val lines = raw.orEmpty().lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() && !noEntries.containsMatchIn(it) }
            .toList()
        val interesting = lines.filter {
            keyFault.containsMatchIn(it) || stackFrame.containsMatchIn(it) ||
                (includeAndroidRuntime && it.contains("AndroidRuntime", ignoreCase = true))
        }
        if (interesting.size <= limit) return interesting

        val chosen = linkedSetOf<Int>()
        // Prioritize system_server / native SIGABRT / Abort message and top backtrace frames
        // so later third-party BootReceiver crashes cannot evict the system reboot cause.
        val priorityCap = (limit - 8).coerceAtLeast(limit / 2)
        for (i in interesting.indices) {
            if (chosen.size >= priorityCap) break
            val line = interesting[i]
            if (systemNativePriority.containsMatchIn(line)) {
                chosen.add(i)
                if (line.contains("Abort message", ignoreCase = true) ||
                    line.contains("signal ", ignoreCase = true)
                ) {
                    var framesAdded = 0
                    var j = i + 1
                    while (j < interesting.size && chosen.size < priorityCap && framesAdded < 8) {
                        val next = interesting[j]
                        if (next.contains("backtrace:", ignoreCase = true) || stackFrame.containsMatchIn(next)) {
                            chosen.add(j)
                            if (stackFrame.containsMatchIn(next)) framesAdded++
                            j++
                        } else if (systemNativePriority.containsMatchIn(next)) {
                            chosen.add(j)
                            j++
                        } else {
                            break
                        }
                    }
                }
            }
        }
        for (i in interesting.lastIndex downTo 0) {
            if (chosen.size >= limit) break
            chosen.add(i)
        }
        return chosen.sorted().map { interesting[it] }
    }

    fun select(
        previousApp: String?,
        previousBootCrash: String?,
        dropboxByTag: Map<String, String>,
        shizukuAvailable: Boolean,
        redactor: LogRedactor,
        currentBootCrash: String? = null,
        criticalTrail: List<String> = emptyList(),
    ): List<String> {
        val output = ArrayList<String>(MAX_LINES)
        fun add(source: String, line: String) {
            if (output.size >= MAX_LINES) return
            val original = redactor.line("[$source] " + line)
            if (original.isNotBlank()) output.add(original)
        }

        // Also keep last actions without keywords; they may show what immediately preceded a restart.
        val sessions = previousApp.orEmpty().split(SESSION_BREAK).takeLast(3)
        for ((index, session) in sessions.withIndex()) {
            val clean = session.lineSequence().map { it.trim() }
                .filter { it.isNotBlank() && !noise.containsMatchIn(it) }.toList()
            val chosen = (clean.filter { clue.containsMatchIn(it) }.takeLast(4) +
                clean.takeLast(4)).distinct().takeLast(8)
            chosen.forEach { add("上轮App" + (index + 1), it) }
        }

        // T52: all 50 persisted breadcrumb stages in exact recording order,
        // including cross-process/possible-reboot boundaries. Never depend on Shizuku.
        criticalTrail.takeLast(50).forEach { add("阶段事件", it) }
        if (!shizukuAvailable) {
            add("取证状态", "Shizuku未运行或未授权：仅本地阶段事件与前次App；启动后可补查系统证据")
            return output
        }

        // Current crash buffer is separate from last-boot -L. These logs can
        // reveal system_server SIGABRT / system_app_crash even if later apps crash on boot.
        val currentInteresting = selectCrashBufferLines(currentBootCrash, limit = 32, includeAndroidRuntime = true)
        currentInteresting.forEach { add("本次启动crash", it) }

        // Previous-boot logcat -L, never current-boot -b crash.
        val bootInteresting = selectCrashBufferLines(previousBootCrash, limit = 20, includeAndroidRuntime = false)
        bootInteresting.forEach { add("上次启动crash", it) }

        var datedEvents = 0
        var unknownDates = 0
        val quotas = mapOf(
            "system_server_crash" to 50,
            "system_app_crash" to 34,
            "system_app_anr" to 12,
            "system_server_watchdog" to 12,
            "SYSTEM_RESTART" to 10,
            "SYSTEM_LAST_KMSG" to 10,
            "SYSTEM_TOMBSTONE" to 24,
            "system_app_native_crash" to 24,
        )
        // Newest dated event first: the previous 21:27 WindowContext stack must
        // not mask a 21:52 persistent system-process crash.
        val events = tags.mapNotNull { tag ->
            val (entry, hasDate) = latestEntry(dropboxByTag[tag].orEmpty(), tag)
            if (entry.isEmpty()) null else Triple(tag, entry, hasDate)
        }.sortedByDescending { (_, entry, hasDate) ->
            if (hasDate) fullEventDate.find(entry.firstOrNull().orEmpty())?.value.orEmpty() else ""
        }
        for ((tag, entry, hasDate) in events) {
            if (hasDate) datedEvents++ else unknownDates++
            val limit = quotas.getValue(tag)
            val chosen = linkedSetOf<Int>()
            fun addUpTo(indices: Sequence<Int>, maxToAdd: Int) {
                var added = 0
                for (idx in indices) {
                    if (chosen.size >= limit || added >= maxToAdd) break
                    if (chosen.add(idx)) added++
                }
            }
            if (hasDate && limit > 0) chosen.add(0)
            val isJavaSystemCrash = tag == "system_server_crash" || tag == "system_app_crash"
            // Cap by priority BEFORE sorting by original line order so leading Build/Kernel
            // boilerplate can never evict Abort message, Cmdline or top native backtrace frames.
            addUpTo(
                entry.indices.asSequence().filter { systemNativePriority.containsMatchIn(entry[it]) },
                if (isJavaSystemCrash) 20 else 12,
            )
            addUpTo(
                entry.indices.asSequence().filter { keyFault.containsMatchIn(entry[it]) },
                if (isJavaSystemCrash) 35 else 10,
            )
            addUpTo(
                entry.indices.asSequence().filter { stackFrame.containsMatchIn(entry[it]) },
                if (isJavaSystemCrash) 55 else 14,
            )
            addUpTo(
                entry.indices.asSequence().filter {
                    !metadata.containsMatchIn(entry[it]) && !tombstoneBoilerplate.containsMatchIn(entry[it])
                },
                if (isJavaSystemCrash) 15 else 12,
            )
            addUpTo(
                entry.indices.asSequence().filter { !metadata.containsMatchIn(entry[it]) },
                if (isJavaSystemCrash) 15 else 12,
            )
            chosen.sorted().forEach { add("DropBox:$tag", entry[it]) }
        }
        if (unknownDates > 0) {
            add("取证状态", "有 " + unknownDates + " 类DropBox内容未识别到事件时间；可能是截断的旧记录，不能视为新崩溃")
        }
        if (datedEvents == 0 && bootInteresting.isEmpty() && currentInteresting.isEmpty()) {
            add("取证状态", "系统未返回带时间的可识别崩溃事件；可能未保留或已轮转，不能据此判定无崩溃")
        }
        return output
    }
}
