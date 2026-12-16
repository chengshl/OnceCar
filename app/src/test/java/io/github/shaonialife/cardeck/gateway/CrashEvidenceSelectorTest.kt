package io.github.shaonialife.cardeck.gateway

import org.junit.Assert.*
import org.junit.Test

class CrashEvidenceSelectorTest {
    private val redact = LogRedactor()

    @Test fun showsPreviousAppAndSystemRebootEvidence() {
        val previous = "VIDEO: 帧 #2 25B 已发送\nBT-ADAPTER: 手机蓝牙开关状态 ON -> OFF\n"
        val boot = "E/AndroidRuntime: FATAL EXCEPTION system_server\n at android.server.WindowContextListenerImpl.update\n"
        val dropbox = mapOf("SYSTEM_RESTART" to "SYSTEM_RESTART\nProcess system_server died\n")
        val found = CrashEvidenceSelector.select(previous, boot, dropbox, true, redact)
        assertTrue(found.any { it.contains("蓝牙开关") })
        assertTrue(found.any { it.contains("WindowContextListenerImpl") })
        assertTrue(found.any { it.contains("DropBox:SYSTEM_RESTART") })
        assertFalse(found.any { it.contains("VIDEO: 帧") })
        assertTrue(found.size <= 64)
    }

    @Test fun shizukuAbsentDoesNotClaimCrashEvidence() {
        val found = CrashEvidenceSelector.select("LINK closed", null, emptyMap(), false, redact)
        assertTrue(found.any { it.contains("上轮App") })
        assertTrue(found.any { it.contains("Shizuku未运行") })
        assertFalse(found.any { it.contains("上次启动crash") })
    }

    @Test fun noSystemEvidenceExplainsUncertainty() {
        val found = CrashEvidenceSelector.select(null, "", emptyMap(), true, redact)
        assertTrue(found.any { it.contains("不能据此判定无崩溃") })
    }

    @Test fun keepsDatedDropBoxExceptionAndFirstFrames() {
        val raw = """
            Drop box contents: 115 entries
            2026-10-22 18:00:01 system_server_crash (text, 400 bytes)
            FATAL EXCEPTION: main
            java.lang.IllegalStateException: OLD_CRASH
            at old.SomeClass.method(Old.kt:1)
            2026-10-23 20:19:50 system_server_crash (text, 1200 bytes)
            Process: system_server, PID: 123
            java.lang.IllegalArgumentException: NEW_DISPLAY_CRASH
            at com.android.server.wm.WindowContainer.addChild(WindowContainer.java:805)
            at com.android.server.wm.RootWindowContainer.onDisplayAdded(RootWindowContainer.java:2898)
            Caused by: java.lang.IllegalStateException: duplicate display
            at android.hardware.display.DisplayManagerGlobal.dispatch(DisplayManagerGlobal.java:1)
        """.trimIndent()
        val found = CrashEvidenceSelector.select(null, "", mapOf("system_server_crash" to raw), true, redact)
        assertTrue(found.any { it.contains("2026-10-23 20:19:50") })
        assertTrue(found.any { it.contains("NEW_DISPLAY_CRASH") })
        assertTrue(found.any { it.contains("Caused by:") })
        assertTrue(found.any { it.contains("WindowContainer.addChild") })
        assertFalse(found.any { it.contains("OLD_CRASH") })
        assertEquals("system_server_crash@2026-10-23 20:19:50", CrashEvidenceSelector.datedCrashId(found))
        assertTrue(found.size <= 64)
    }

    @Test fun newerSystemAppCrashIsNotHiddenByOldSystemServerCrash() {
        val older = """
            2026-10-23 21:27:41 system_server_crash (text, 2250 bytes)
            java.lang.NullPointerException
            at com.android.server.wm.RootWindowContainer.onDisplayAdded(RootWindowContainer.java:2898)
        """.trimIndent()
        val newer = """
            2026-10-23 21:52:01 system_app_crash (text, 800 bytes)
            Process: system
            FATAL EXCEPTION: main
            java.lang.IllegalStateException: SettingsProvider failed
            at android.provider.SettingsState.init(SettingsState.java:380)
        """.trimIndent()
        val found = CrashEvidenceSelector.select(null, "", mapOf(
            "system_server_crash" to older, "system_app_crash" to newer
        ), true, redact)
        assertEquals("system_app_crash@2026-10-23 21:52:01", CrashEvidenceSelector.datedCrashId(found))
        assertTrue(found.any { it.contains("SettingsProvider failed") })
        assertTrue(found.any { it.contains("RootWindowContainer") })
        assertTrue(found.size <= 256)
    }

    @Test fun currentBootCrashBufferIsVisibleEvenWithoutDropBox() {
        val live = "10-23 21:52:01.234 E AndroidRuntime: FATAL EXCEPTION: main\n" +
            "10-23 21:52:01.235 E AndroidRuntime: Process: system\n" +
            "10-23 21:52:01.236 E AndroidRuntime: java.lang.IllegalStateException: boot error"
        val found = CrashEvidenceSelector.select(null, "", emptyMap(), true, redact, live)
        assertTrue(found.any { it.contains("[本次启动crash]") && it.contains("FATAL EXCEPTION") })
        assertTrue(found.any { it.contains("21:52:01.235") && it.contains("Process: system") })
    }

    @Test fun keeps50PersistentStagesEvenIfShizukuIsAbsent() {
        val trail = (1..50).map { "[事件轨迹] 2026-10-23 22:08:19 stage=STEP_" + it }
        val found = CrashEvidenceSelector.select("SESSION_BEGIN", null, emptyMap(), false,
            redact, criticalTrail = trail)
        assertEquals(50, found.count { it.startsWith("[阶段事件]") })
        assertTrue(found.any { it.contains("STEP_1") })
        assertTrue(found.any { it.contains("STEP_50") })
        assertTrue(found.any { it.contains("Shizuku未运行") })
    }

    @Test fun includesNewestNativeTombstoneIfAccessible() {
        val native = """
            2026-10-23 22:08:26 SYSTEM_TOMBSTONE (text, 310 bytes)
            Process: init
            signal 6 (SIGABRT)
            Abort message: native service terminated
        """.trimIndent()
        val found = CrashEvidenceSelector.select(null, null,
            mapOf("SYSTEM_TOMBSTONE" to native), true, redact)
        assertEquals("SYSTEM_TOMBSTONE@2026-10-23 22:08:26", CrashEvidenceSelector.datedCrashId(found))
        assertTrue(found.any { it.contains("SIGABRT") })
    }

    @Test fun undatedDropBoxNotMislabelledAsNewDatedCrash() {
        val found = CrashEvidenceSelector.select(null, "", mapOf(
            "system_server_crash" to "at com.android.server.wm.RootWindowContainer.onDisplayAdded(Foo.java:1)"
        ), true, redact)
        assertNull(CrashEvidenceSelector.datedCrashId(found))
        assertTrue(found.any { it.contains("未识别到事件时间") })
    }

    @Test fun preservesSystemServerSigabrtAndAbortMessageWhenLaterThirdPartyAppCrashes() {
        val systemCrash = listOf(
            "2026-12-11 18:33:16.936  1858  2967 F libc    : Fatal signal 6 (SIGABRT), code -1 (SI_QUEUE) in tid 2967 (binder:1858_3), pid 1858 (system_server)",
            "2026-12-11 18:33:18.550 17508 17508 F DEBUG   : signal 6 (SIGABRT), code -1 (SI_QUEUE), fault addr --------",
            "2026-12-11 18:33:18.550 17508 17508 F DEBUG   : Abort message: 'The conversion of flags 0x00000055 failed, please check if some flags have not been added to MotionFlags.'",
            "2026-12-11 18:33:18.550 17508 17508 F DEBUG   : backtrace:",
        ) + (0..9).map { idx ->
            "2026-12-11 18:33:18.551 17508 17508 F DEBUG   :       #${"%02d".format(idx)} pc 000000000005c91$idx /system/lib64/libinput.so (frame$idx)"
        }
        val laterThirdPartyCrash = listOf(
            "2026-12-11 18:33:39.584 22818 22882 E AndroidRuntime: FATAL EXCEPTION: DefaultDispatcher-worker-4",
            "2026-12-11 18:33:39.584 22818 22882 E AndroidRuntime: Process: io.nekohasekai.sfa, PID: 22818",
        ) + (1..40).map { i ->
            "2026-12-11 18:33:39.584 22818 22882 E AndroidRuntime: \tat io.nekohasekai.sfa.Frame$i.run(Source.kt:$i)"
        }
        val live = (systemCrash + laterThirdPartyCrash).joinToString("\n")
        val found = CrashEvidenceSelector.select(null, "", emptyMap(), true, redact, live)
        val currentLines = found.filter { it.startsWith("[本次启动crash]") }
        assertTrue(currentLines.size <= 32)
        assertTrue(currentLines.any { it.contains("pid 1858 (system_server)") && it.contains("SIGABRT") })
        assertTrue(currentLines.any { it.contains("The conversion of flags 0x00000055 failed") })
        assertTrue(currentLines.any { it.contains("#00 pc") })
        assertTrue(currentLines.any { it.contains("#05 pc") })
    }

    @Test fun tombstonePrioritizesAbortMessageAndBacktraceOverBoilerplateHeaders() {
        val tombstone = (listOf(
            "2026-12-11 18:33:24 SYSTEM_TOMBSTONE (compressed text, 12294 bytes)",
            "isPrevious: true",
            "Build: Sony/XQ-DQ72/XQ-DQ72:15/67.2.A.3.178:user/release-keys",
            "Hardware: kalama",
            "Revision: 0",
            "Bootloader: unknown",
            "Radio: kailua.gen",
            "Kernel: Linux version 5.15.189",
            "Dropped-Count: 0",
            "*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***",
            "Build fingerprint: 'Sony/XQ-DQ72/XQ-DQ72:15/67.2.A.3.178:user/release-keys'",
            "Revision: '0'",
            "ABI: 'arm64'",
            "Timestamp: 2026-12-11 18:33:16",
            "Cmdline: system_server",
            "pid: 1858, tid: 2967, name: binder:1858_3 >>> system_server <<<",
            "signal 6 (SIGABRT), code -1 (SI_QUEUE), fault addr --------",
            "Abort message: 'The conversion of flags 0x00000055 failed, please check if some flags have not been added to MotionFlags.'",
            "backtrace:",
        ) + (0..14).map { idx ->
            "    #${"%02d".format(idx)} pc 000000000005c91$idx  /system/lib64/libinput.so (android::InputFn$idx+16)"
        }).joinToString("\n")
        val found = CrashEvidenceSelector.select(null, null, mapOf("SYSTEM_TOMBSTONE" to tombstone), true, redact)
        val tombLines = found.filter { it.startsWith("[DropBox:SYSTEM_TOMBSTONE]") }
        assertEquals("SYSTEM_TOMBSTONE@2026-12-11 18:33:24", CrashEvidenceSelector.datedCrashId(found))
        assertTrue(tombLines.size <= 24)
        assertTrue(tombLines.any { it.contains("Cmdline: system_server") })
        assertTrue(tombLines.any { it.contains("signal 6 (SIGABRT)") })
        assertTrue(tombLines.any { it.contains("The conversion of flags 0x00000055 failed") })
        assertTrue(tombLines.any { it.contains("#00 pc") })
        assertTrue(tombLines.any { it.contains("#09 pc") })
    }

    @Test fun preserveOriginalAndBoundPreview() {
        val previous = (1..100).joinToString("\n") { "SESSION: secret foo password=123 $it" }
        val drop = mapOf("system_server_crash" to (1..100).joinToString("\n") {
            "FATAL Exception url=http://private.example/$it"
        })
        val result = CrashEvidenceSelector.select(previous, "FATAL ".repeat(100), drop, true, redact)
        assertTrue(result.size <= 64)
        assertTrue(result.any { it.contains("private.example") })
        assertTrue(result.any { it.contains("password=123") })
        assertTrue(result.any { it.length > 256 })
    }
}
