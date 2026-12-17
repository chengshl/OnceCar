package io.github.shaonialife.cardeck.ui.phone

import io.github.shaonialife.cardeck.shizuku.ShizukuGate

/** 手机侧首页三态与跨 Tab 共享 UI 模型（纯数据/纯推导函数，便于单元测试）。 */
enum class HeroState { IDLE, CONNECTING, CONNECTED }

enum class BadgeTone { OK, ACTIVE, WARN }

data class TopStatusBadge(
    val label: String,
    val tone: BadgeTone,
)

data class BottomStatusBarModel(
    val text: String,
    val tone: BadgeTone,
    val clickable: Boolean,
)

data class EnvSnapshot(
    val shizukuState: ShizukuGate.State,
    val btPermissionGranted: Boolean,
    val btEnabled: Boolean,
    val bondedCount: Int,
    val targetName: String?,
    val targetMissing: Boolean,
    val wifiLocationReady: Boolean,
    val notificationAccessGranted: Boolean,
    val hotspotSsid: String,
) {
    val shizukuReady: Boolean
        get() = shizukuState == ShizukuGate.State.READY

    val bluetoothReady: Boolean
        get() = btPermissionGranted && btEnabled && bondedCount > 0 && !targetMissing

    val coreReadyCount: Int
        get() {
            var count = 0
            if (shizukuReady) count++
            if (bluetoothReady) count++
            if (wifiLocationReady) count++
            return count
        }

    val coreTotalCount: Int
        get() = 3

    val allCoreReady: Boolean
        get() = coreReadyCount == coreTotalCount

    val targetChipLabel: String
        get() = when {
            !targetName.isNullOrBlank() -> targetName
            else -> "自动选择"
        }
}

object PhoneUiFormatter {
    fun topBadge(
        heroState: HeroState,
        env: EnvSnapshot,
    ): TopStatusBadge =
        when {
            heroState == HeroState.CONNECTED -> TopStatusBadge("投屏中", BadgeTone.ACTIVE)
            !env.allCoreReady -> TopStatusBadge("待处理", BadgeTone.WARN)
            else -> TopStatusBadge("就绪", BadgeTone.OK)
        }

    fun bottomBar(
        heroState: HeroState,
        env: EnvSnapshot,
        phaseHint: String?,
    ): BottomStatusBarModel =
        when (heroState) {
            HeroState.CONNECTED ->
                BottomStatusBarModel(
                    text = "锁屏保活运行中 · 连接详情",
                    tone = BadgeTone.ACTIVE,
                    clickable = true,
                )

            HeroState.CONNECTING ->
                BottomStatusBarModel(
                    text = phaseHint?.takeIf { it.isNotBlank() } ?: "蓝牙 iAP2 握手中 · 准备建立无线通道",
                    tone = BadgeTone.ACTIVE,
                    clickable = true,
                )

            HeroState.IDLE -> when {
                !env.shizukuReady ->
                    BottomStatusBarModel(
                        text = when (env.shizukuState) {
                            ShizukuGate.State.NOT_RUNNING -> "Shizuku 未运行 · 点击启动"
                            ShizukuGate.State.UNAUTHORIZED -> "Shizuku 未授权 · 点击授权"
                            ShizukuGate.State.NOT_INSTALLED -> "未安装 Shizuku · 查看说明"
                            ShizukuGate.State.READY -> "环境已就绪 · Shizuku · 蓝牙"
                        },
                        tone = BadgeTone.WARN,
                        clickable = true,
                    )

                !env.btPermissionGranted ->
                    BottomStatusBarModel(
                        text = "蓝牙权限未授予 · 点击授权",
                        tone = BadgeTone.WARN,
                        clickable = true,
                    )

                !env.btEnabled ->
                    BottomStatusBarModel(
                        text = "蓝牙未开启 · 点击前往开启",
                        tone = BadgeTone.WARN,
                        clickable = true,
                    )

                env.targetMissing ->
                    BottomStatusBarModel(
                        text = "目标车机已失效 · 点击重新选择",
                        tone = BadgeTone.WARN,
                        clickable = true,
                    )

                env.bondedCount <= 0 ->
                    BottomStatusBarModel(
                        text = "尚未配对车机 · 点击配对设备",
                        tone = BadgeTone.WARN,
                        clickable = true,
                    )

                !env.wifiLocationReady ->
                    BottomStatusBarModel(
                        text = "WLAN 位置服务未就绪 · 点击处理",
                        tone = BadgeTone.WARN,
                        clickable = true,
                    )

                else ->
                    BottomStatusBarModel(
                        text = "环境已就绪 · Shizuku · 蓝牙",
                        tone = BadgeTone.OK,
                        clickable = true,
                    )
            }
        }

    fun buickSafeAreaBadge(
        enabled: Boolean,
        mode: String?,
        hasProfile: Boolean,
    ): String =
        when {
            !enabled -> "未启用"
            !hasProfile -> "待识别"
            mode == "auto" -> "自动适配"
            mode == "relaxed" -> "舒适边距"
            mode == "custom" -> "手动边距"
            mode == "off" -> "此车关闭"
            else -> "已启用"
        }

    fun formatDuration(elapsedMs: Long): String {
        val safeMs = elapsedMs.coerceAtLeast(0L)
        val mm = safeMs / 60_000
        val ss = (safeMs % 60_000) / 1_000
        return String.format(java.util.Locale.US, "%02d:%02d", mm, ss)
    }
}

/** MainActivity 暴露给 3 个 Tab Fragment 的宿主回调接口。 */
interface PhoneUiHost {
    fun currentHeroState(): HeroState
    fun currentEnv(): EnvSnapshot
    fun currentPhaseHint(): String?
    fun currentConnectedElapsedMs(): Long
    fun currentScalePercent(): Int
    fun currentActualFps(): Long
    fun currentTargetFps(): Int
    fun isScreenPausedByCar(): Boolean = false
    fun currentHotspotSsid(): String
    fun setHotspotSsid(ssid: String)
    fun currentPendingResidualCount(): Int
    fun isStartupCheckRunning(): Boolean
    fun currentShellStateText(): String
    fun currentAppVersionSummary(): String

    fun onPrimaryCtaClicked()
    fun onResidualCleanupClicked()
    fun onPickTargetClicked()
    fun onTopStatusBadgeClicked()
    fun onConnectBottomBarClicked()
    fun onOpenHotspotPresetDialog()
    fun onOpenWifiSettingsClicked()
    fun onPickWallpaperClicked()
    fun onResetWallpaperClicked()
    fun onOpenEnvCheckDialog()
    fun onOpenShellStateDialog()
    fun onDisclaimerClicked()
    fun onToggleLogEnabled(enabled: Boolean)
    fun onClearLogClicked()
    fun onCopyLogClicked()
    fun onExportLogClicked(all: Boolean)
    fun showSnack(message: String, durationMs: Long = 2_400L)
}
