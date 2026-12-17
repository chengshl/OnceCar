package io.github.shaonialife.cardeck.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class InstalledReleaseNotesTest {
    @Test
    fun parsesEmbeddedBase64ReleaseNotes() {
        val json =
            """{"schema":1,"title":"优化视频编码 VBR 与静态关键帧峰值","notes":"• 启用 VBR 编码\n• 放宽关键帧间隔至 2 秒","builtAt":"2026-12-17T06:10:00Z","sourceBranch":"E5","sourceCommit":"a6bfd4482bb177e896cfa6782d96fff0c6243b06"}"""
        val b64 = Base64.getEncoder().encodeToString(json.toByteArray(Charsets.UTF_8))

        val info = InstalledReleaseNotes.parseBase64(b64)
        assertTrue(info.hasEmbeddedNotes)
        assertEquals("优化视频编码 VBR 与静态关键帧峰值", info.title)
        assertEquals("• 启用 VBR 编码\n• 放宽关键帧间隔至 2 秒", info.notes)
        assertEquals("E5", info.sourceBranch)
        assertEquals("a6bfd448", InstalledReleaseNotes.shortCommit(info.sourceCommit))
        assertEquals(
            "2026-12-17 14:10:00（北京时间）",
            InstalledReleaseNotes.formatBeijingTime(info.builtAt, "20261217140416"),
        )
    }

    @Test
    fun fallsBackGracefullyWhenBlankOrCorrupted() {
        val commit = "48ce898b3b53eeda82b9280a8d113f6999904a24"
        val empty = InstalledReleaseNotes.parseBase64("", fallbackBranch = "E5", fallbackCommit = commit)
        assertFalse(empty.hasEmbeddedNotes)
        assertEquals(InstalledReleaseNotes.FALLBACK_NOTES, empty.notes)
        assertEquals("E5", empty.sourceBranch)
        assertEquals("48ce898b", InstalledReleaseNotes.shortCommit(empty.sourceCommit))

        val broken = InstalledReleaseNotes.parseBase64("!!!not-base64!!!", fallbackBranch = "unmarked", fallbackCommit = "unmarked")
        assertFalse(broken.hasEmbeddedNotes)
        assertEquals("", broken.sourceBranch)
        assertEquals("", InstalledReleaseNotes.shortCommit(broken.sourceCommit))
    }

    @Test
    fun formatsDialogMessageWithBeijingTimeFallbackFromVersionName() {
        val info =
            InstalledReleaseNotes.Info(
                title = "补齐当前版本更新内容",
                notes = "• 诊断页新增查看入口\n• 软件更新页直接展示更新说明",
                builtAt = "",
                sourceBranch = "E5",
                sourceCommit = "a6bfd4482bb177e896cfa6782d96fff0c6243b06",
                hasEmbeddedNotes = true,
            )
        val msg =
            InstalledReleaseNotes.formatDialogMessage(
                appLabel = "OnceCar-E5",
                versionName = "20261217170500",
                versionCode = 12403L,
                info = info,
            )
        assertTrue(msg.contains("版本：OnceCar-E5 · #12403（20261217170500）"))
        assertTrue(msg.contains("分支：E5"))
        assertTrue(msg.contains("构建：2026-12-17 17:05:00（北京时间） · a6bfd448"))
        assertTrue(msg.contains("• 诊断页新增查看入口"))
    }
}
