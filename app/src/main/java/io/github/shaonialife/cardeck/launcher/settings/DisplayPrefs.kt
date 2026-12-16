package io.github.shaonialife.cardeck.launcher.settings

import android.content.Context

/**
 * 「显示」面板偏好：视频流/虚拟屏的分辨率缩放与目标帧率。
 *
 * - 分辨率缩放（30%–160%）：按车机通告分辨率的百分比生成流画布与虚拟屏，
 *   密度同步缩放（逻辑布局不变，只改像素量）。**仅下次连接生效**——
 *   编码器与全部虚拟屏按会话建立时的尺寸创建，运行中改无意义。
 * - 帧率（30/60）：合成器出帧节奏上限，运行中可实时切换。
 *
 * 「实际生效值」由 SessionController 在会话建立时记录（activeScalePercent /
 * activeTargetFps），英雄卡显示运行时值而非偏好值。
 */
object DisplayPrefs {
    const val SCALE_MIN = 30
    const val SCALE_MAX = 160
    const val SCALE_STEP = 5
    const val SCALE_DEFAULT = 100

    const val FPS_DEFAULT = 30
    const val DPI_AUTO = 0
    const val DPI_MIN = 120
    const val DPI_MAX = 320
    const val DPI_STEP = 10

    val dpiChoices: List<Int> = listOf(DPI_AUTO) + (DPI_MIN..DPI_MAX step DPI_STEP).toList()

    fun normalizeDpi(value: Int): Int = if (value in dpiChoices) value else DPI_AUTO

    /** Explicit per-package value, then UCAR (if selected), then global. Zero inherits. */
    internal fun resolveDpi(perApp: Int, ucar: Int, global: Int, carMode: Boolean): Int =
        listOf(perApp, if (carMode) ucar else DPI_AUTO, global)
            .map(::normalizeDpi)
            .firstOrNull { it != DPI_AUTO } ?: DPI_AUTO

    private fun dpiPrefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun appDpi(context: Context, pkg: String): Int = normalizeDpi(dpiPrefs(context).getInt("display_dpi_app_$pkg", DPI_AUTO))

    fun globalDpi(context: Context): Int = normalizeDpi(dpiPrefs(context).getInt("display_dpi_global", DPI_AUTO))

    fun ucarDpi(context: Context): Int = normalizeDpi(dpiPrefs(context).getInt("display_dpi_ucar", DPI_AUTO))

    fun setAppDpi(context: Context, pkg: String, dpi: Int) {
        dpiPrefs(context).edit().putInt("display_dpi_app_$pkg", normalizeDpi(dpi)).apply()
    }

    fun setGlobalDpi(context: Context, dpi: Int) {
        dpiPrefs(context).edit().putInt("display_dpi_global", normalizeDpi(dpi)).apply()
    }

    fun setUcarDpi(context: Context, dpi: Int) {
        dpiPrefs(context).edit().putInt("display_dpi_ucar", normalizeDpi(dpi)).apply()
    }

    fun preferredDpi(context: Context, pkg: String, carMode: Boolean): Int =
        resolveDpi(appDpi(context, pkg), ucarDpi(context), globalDpi(context), carMode)

    fun resetDpi(context: Context) {
        val prefs = dpiPrefs(context)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith("display_dpi_") }.forEach { editor.remove(it) }
        editor.apply()
    }

    private const val PREFS_NAME = "settings"
    private const val KEY_SCALE = "display_scale_percent"
    private const val KEY_FPS = "display_fps"

    /** 流分辨率缩放百分比（30–160，步进 5；默认 100）。 */
    fun scalePercent(context: Context): Int =
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_SCALE, SCALE_DEFAULT)
            .coerceIn(SCALE_MIN, SCALE_MAX)

    fun setScalePercent(
        context: Context,
        percent: Int,
    ) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SCALE, percent.coerceIn(SCALE_MIN, SCALE_MAX))
            .apply()
    }

    /** 目标帧率（30/60；驱动合成器出帧节奏，运行中切换实时生效）。 */
    fun fps(context: Context): Int =
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_FPS, FPS_DEFAULT)

    fun setFps(
        context: Context,
        fps: Int,
    ) {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_FPS, if (fps >= 60) 60 else 30)
            .apply()
    }
}
