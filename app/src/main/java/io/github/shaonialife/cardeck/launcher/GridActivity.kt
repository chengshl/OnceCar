package io.github.shaonialife.cardeck.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import io.github.shaonialife.cardeck.R
import io.github.shaonialife.cardeck.media.MediaSessionsState
import io.github.shaonialife.cardeck.media.NavGuidanceState
import io.github.shaonialife.cardeck.render.CARD_MARGIN_PX
import io.github.shaonialife.cardeck.render.DASH_GAP_PX
import io.github.shaonialife.cardeck.render.DASH_HANDLE_TOUCH_PX
import io.github.shaonialife.cardeck.ui.WallpaperStore
import io.github.shaonialife.cardeck.util.Bg

/**
 * CarPlay 主区桌面：纯黑背景 + 图标分页网格（横屏 4×3 CarPlay 规格；竖屏按格子
 * 高宽比自适应、最多 6 行，见 computeCellMetrics）+ 底部页点。
 * 布局声明在 res/layout（activity_grid / item_grid_page / item_app_cell），
 * 代码只做动态格子尺寸计算与数据绑定。无字母导航（对照 CarPlay 主屏）。
 *
 * 默认只显示地图类应用（DesktopApps 默认选择），第一格固定「车机设置」入口；
 * 用户可在设置页勾选要显示的应用，返回桌面（onResume）即时刷新。
 */
class GridActivity : AppCompatActivity() {
    /** 桌面格子：仪表盘页（第 0 页）/ 固定设置入口 / 普通应用。 */
    private sealed interface Cell {
        object Dashboard : Cell

        object Pinned : Cell

        data class App(
            val entry: VirtualLauncher.AppEntry,
        ) : Cell
    }

    @Volatile private var sessionFinishSignal: java.util.concurrent.CountDownLatch? = null

    private var pages: List<List<Cell>> = emptyList()
    private var pager: ViewPager2? = null
    private var dotsRow: LinearLayout? = null
    private var cellWidthPx = 0
    private var cellHeightPx = 0
    private var iconSizePx = 0
    private var lastPagerWidth = 0
    private var lastPagerHeight = 0

    /** 当前行数（横屏 3；竖屏按格子高宽比自适应，分页容量 = COLUMNS × rows）。 */
    private var rows = ROWS_MIN

    /** 应用清单缓存（每次 resume 重扫 packageManager 会拖慢回桌面——仅在首次载入时扫描）。 */
    private var appsCache: List<VirtualLauncher.AppEntry>? = null

    /** 壁纸背景层（对齐全流画布的切片；版本变化时后台换图）。 */
    private var wallpaperView: ImageView? = null
    private var wallpaperShownVersion = -1L

    /** 壁纸变更监听（WallpaperStore 主线程回调；解码在本类自行切后台线程）。 */
    private val wallpaperListener = { _: Long -> refreshWallpaperIfChanged() }

    /** 仪表盘模式面板（分屏时显示在应用区右半；左半由地图 tile 覆盖）。 */
    private var dashboardView: android.view.View? = null

    /** 缓存仪表盘子控件引用，避免 1s 进度刷新反复 findViewById。 */
    private class DashboardViews(panel: View) {
        val scrim: View = panel.findViewById(R.id.dashScrim)
        val wallpaper: ImageView = panel.findViewById(R.id.dashWallpaper)
        val mapShortcut: View = panel.findViewById(R.id.dashMapShortcut)
        val navIdle: View = panel.findViewById(R.id.dashNavIdle)
        val btnHome: View = panel.findViewById(R.id.dashBtnHome)
        val btnHomeText: TextView = panel.findViewById(R.id.dashBtnHomeText)
        val btnWork: View = panel.findViewById(R.id.dashBtnWork)
        val btnWorkText: TextView = panel.findViewById(R.id.dashBtnWorkText)
        val btnOpenMap: View = panel.findViewById(R.id.dashBtnOpenMap)
        val navActive: View = panel.findViewById(R.id.dashNavActive)
        val navIcon: ImageView = panel.findViewById(R.id.dashNavIcon)
        val navPrimary: TextView = panel.findViewById(R.id.dashNavPrimary)
        val navSecondary: TextView = panel.findViewById(R.id.dashNavSecondary)
        val mediaCard: View = panel.findViewById(R.id.dashMediaCard)
        val mediaSource: TextView = panel.findViewById(R.id.dashMediaSource)
        val mediaHero: LinearLayout = panel.findViewById(R.id.dashMediaHero)
        val coverFrame: View = panel.findViewById(R.id.dashCoverFrame)
        val coverPlaceholder: ImageView = panel.findViewById(R.id.dashCoverPlaceholder)
        val cover: ImageView = panel.findViewById(R.id.dashCover)
        val mediaMeta: LinearLayout = panel.findViewById(R.id.dashMediaMeta)
        val title: TextView = panel.findViewById(R.id.dashMediaTitle)
        val artist: TextView = panel.findViewById(R.id.dashMediaArtist)
        val progress: ProgressBar = panel.findViewById(R.id.dashMediaProgress)
        val timeRow: View = panel.findViewById(R.id.dashMediaTimeRow)
        val elapsed: TextView = panel.findViewById(R.id.dashMediaElapsed)
        val duration: TextView = panel.findViewById(R.id.dashMediaDuration)
        val controls: LinearLayout = panel.findViewById(R.id.dashMediaControls)
        val prev: ImageView = panel.findViewById(R.id.dashPrev)
        val playPause: ImageView = panel.findViewById(R.id.dashPlayPause)
        val next: ImageView = panel.findViewById(R.id.dashNext)
        var lastCoverCornerPx: Float = -1f
    }

    private var dashboardViews: DashboardViews? = null
    private var lastBoundArt: Bitmap? = null
    private var lastFullscreenArt: Bitmap? = null
    private val appLabelCache = HashMap<String, String>()

    /** In-app media presentation; it never opens a new virtual screen. */
    private var mediaFullscreen: View? = null

    /** 仪表盘模式变化（VirtualLauncher 通知）。 */
    private val dashboardListener = { dashboard: Boolean ->
        runOnUiThread {
            if (dashboard) mediaFullscreen?.visibility = View.GONE
            applyDashboardMode(dashboard)
            scheduleMediaTickIfNeeded()
        }
    }

    /** 媒体状态监听（MediaSessionsState 主线程回调）。 */
    private val mediaStateListener = {
        runOnUiThread { renderMediaCard() }
    }

    /** 导航通知状态监听（NavGuidanceState 回调）。 */
    private val navGuidanceListener = {
        runOnUiThread { renderNavCard() }
    }

    /** 全画布位图就绪（WallpaperStore 首次构建/重建后回调）。 */
    private val canvasReadyListener = { _: Long -> runOnUiThread { refreshDashWallpaper() } }

    /** 卡片视觉（暗幕透明度/模糊）——与 dock 一致（DockPrefs）。 */
    private val dockPrefsListener = {
        runOnUiThread {
            applyDashCardChrome()
            refreshDashWallpaper()
            applyFullscreenWallpaperBlur()
        }
    }

    private fun applyFullscreenWallpaperBlur() {
        val backdrop = mediaFullscreen?.findViewById<ImageView>(R.id.playerWallpaper) ?: return
        val strength = DockPrefs.blur(this)
        if (strength == 0) {
            backdrop.setRenderEffect(null)
        } else {
            val radius = (10f + strength * 0.28f) * resources.displayMetrics.density
            backdrop.setRenderEffect(
                android.graphics.RenderEffect.createBlurEffect(
                    radius, radius, android.graphics.Shader.TileMode.CLAMP,
                ),
            )
        }
    }

    /** 地图布局变化（全屏/分屏切换改变音乐卡壁纸切片区域）。
     *  具名字段（勿内联匿名 lambda）：onDestroy 才能对称移除，否则桌面重建累积泄漏。 */
    private val mapLayoutListener: (Boolean) -> Unit =
        { _ -> runOnUiThread { refreshDashWallpaper() } }

    private val pinnedCardListener: () -> Unit = { runOnUiThread { renderMediaCard() } }

    /**
     * 应用卡片视觉：暗幕 alpha 与壁纸模糊半径（RenderEffect，半径随网格屏
     * 密度放大 1.5 倍以与 dock 视觉一致）。
     */
    private fun applyDashCardChrome() {
        val views = dashboardViews ?: return
        val alpha = (DockPrefs.scrimOpacity(this) * 255 / 100).coerceIn(0, 255)
        views.scrim.background =
            android.graphics.drawable.ColorDrawable(
                android.graphics.Color.argb(alpha, 0, 0, 0),
            )
        // Only mutate each card's own drawable instance: changes from settings
        // must never leak to the other cards or shared resource constant state.
        val cardAlpha = (DockPrefs.cardOpacity(this) * 255 / 100).coerceIn(115, 255)
        views.mapShortcut.background?.mutate()?.alpha = cardAlpha
        views.mediaCard.background?.mutate()?.alpha = cardAlpha
        val percent = DockPrefs.blur(this)
        if (percent <= 0) {
            views.wallpaper.setRenderEffect(null)
        } else {
            val radius = percent / 100f * 40f * resources.displayMetrics.density
            views.wallpaper.setRenderEffect(
                android.graphics.RenderEffect.createBlurEffect(
                    radius,
                    radius,
                    android.graphics.Shader.TileMode.CLAMP,
                ),
            )
        }
    }

    /**
     * 音乐卡壁纸：全画布切片中「音乐卡区域」的裁剪（与全屏壁纸同映射，
     * 区域 = 地图卡右侧至卡片右边距）。裁剪位图在后台线程完成，避免主线程像素拷贝。
     */
    private fun refreshDashWallpaper() {
        val views = dashboardViews ?: return
        val wallpaper = views.wallpaper
        if (wallpaper.layoutParams == null) return
        val scale = VirtualLauncher.gridScale()
        val canvasWidth = (VirtualLauncher.streamWidthPx * scale).toInt()
        val canvasHeight = (VirtualLauncher.streamHeightPx * scale).toInt()
        if (canvasWidth <= 0 || canvasHeight <= 0) return
        Bg.run("wallpaper-dash") {
            val bitmap =
                runCatching {
                    WallpaperStore.aspectFillCanvas(
                        this@GridActivity,
                        canvasWidth,
                        canvasHeight,
                    )
                }.getOrNull() ?: return@run
            val margin = (CARD_MARGIN_PX * scale).toInt()
            val musicStart = VirtualLauncher.dashMusicStartScreen()
            val cropX: Int
            val cropY: Int
            if (VirtualLauncher.dockAtBottom) {
                cropX = margin
                cropY =
                    (if (musicStart >= 0) musicStart else margin * 2 + (VirtualLauncher.mapTileHeight * scale).toInt())
                        .coerceAtMost(bitmap.height - 2)
            } else {
                cropX =
                    (
                        if (musicStart >= 0) {
                            musicStart + (VirtualLauncher.dockWidthPx * scale).toInt()
                        } else {
                            (VirtualLauncher.dockWidthPx + VirtualLauncher.appAreaWidth / 2 + CARD_MARGIN_PX / 2) * scale
                        }.toInt()
                    ).coerceAtMost(bitmap.width - 2)
                cropY = margin.coerceAtMost(bitmap.height - 2)
            }
            val cropW = (bitmap.width - cropX - margin).coerceAtLeast(2)
            val cropH = (bitmap.height - cropY - margin).coerceAtLeast(2)
            val cropped = runCatching { Bitmap.createBitmap(bitmap, cropX, cropY, cropW, cropH) }.getOrNull() ?: return@run
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                wallpaper.setImageBitmap(cropped)
                applyDashCardChrome()
            }
        }
    }

    /** 音乐卡进度自刷新（仅在播放中且卡片可见时运行；只刷进度条与时间，不重绘元数据）。 */
    private val mediaTick =
        object : Runnable {
            override fun run() {
                renderMediaProgress()
                renderFullscreenMediaProgress()
                scheduleMediaTickIfNeeded()
            }
        }

    private val tickHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun scheduleMediaTickIfNeeded() {
        tickHandler.removeCallbacks(mediaTick)
        val now = MediaSessionsState.nowPlaying ?: return
        val visible =
            (!VirtualLauncher.pinnedCardActive && VirtualLauncher.dashboardMode) ||
                mediaFullscreen?.visibility == View.VISIBLE
        if (now.playing && now.durationMs > 0 && visible) {
            tickHandler.postDelayed(mediaTick, 1_000)
        }
    }

    private fun appLabelOf(pkg: String?): String {
        if (pkg.isNullOrBlank()) return "媒体"
        return appLabelCache.getOrPut(pkg) {
            runCatching {
                packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault("媒体")
        }
    }

    private fun applyResponsiveMediaLayout(views: DashboardViews) {
        val widthPx = views.mediaCard.width
        val heightPx = views.mediaCard.height
        if (widthPx <= 0 || heightPx <= 0) return
        val dp = resources.displayMetrics.density
        val metrics = DashMediaLayoutMetrics.compute(widthPx / dp, heightPx / dp)

        val padH = (metrics.paddingHorizontalDp * dp).toInt()
        val padV = (metrics.paddingVerticalDp * dp).toInt()
        if (views.mediaCard.paddingStart != padH || views.mediaCard.paddingTop != padV) {
            views.mediaCard.setPaddingRelative(padH, padV, padH, padV)
        }

        views.mediaSource.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, metrics.sourceSp)
        views.mediaSource.gravity =
            if (metrics.stacked) android.view.Gravity.CENTER else android.view.Gravity.START

        val targetOrientation =
            if (metrics.stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        if (views.mediaHero.orientation != targetOrientation) {
            views.mediaHero.orientation = targetOrientation
        }
        views.mediaHero.gravity =
            if (metrics.stacked) android.view.Gravity.CENTER else android.view.Gravity.CENTER_VERTICAL

        val frame = views.coverFrame
        if (!metrics.showCover) {
            if (frame.visibility != View.GONE) frame.visibility = View.GONE
        } else {
            if (frame.visibility != View.VISIBLE) frame.visibility = View.VISIBLE
            val coverPx = (metrics.coverSizeDp * dp).toInt()
            val gapPx = (metrics.metaGapDp * dp).toInt()
            (frame.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                val targetEnd = if (metrics.stacked) 0 else gapPx
                if (lp.width != coverPx || lp.height != coverPx || lp.marginEnd != targetEnd) {
                    lp.width = coverPx
                    lp.height = coverPx
                    lp.marginEnd = targetEnd
                    frame.layoutParams = lp
                }
            }
            val placeholderPad = (metrics.coverPlaceholderPaddingDp * dp).toInt()
            if (views.coverPlaceholder.paddingLeft != placeholderPad) {
                views.coverPlaceholder.setPadding(placeholderPad, placeholderPad, placeholderPad, placeholderPad)
            }
            val cornerPx = metrics.coverCornerDp * dp
            if (kotlin.math.abs(views.lastCoverCornerPx - cornerPx) > 0.5f || !frame.clipToOutline) {
                views.lastCoverCornerPx = cornerPx
                frame.clipToOutline = true
                frame.outlineProvider =
                    object : android.view.ViewOutlineProvider() {
                        override fun getOutline(
                            view: View,
                            outline: android.graphics.Outline,
                        ) {
                            outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                        }
                    }
            }
        }

        (views.mediaMeta.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            val targetW = if (metrics.stacked) ViewGroup.LayoutParams.MATCH_PARENT else 0
            val targetWeight = if (metrics.stacked) 0f else 1f
            val targetTop = if (metrics.stacked && metrics.showCover) (metrics.metaGapDp * dp).toInt() else 0
            if (lp.width != targetW || lp.weight != targetWeight || lp.topMargin != targetTop) {
                lp.width = targetW
                lp.weight = targetWeight
                lp.topMargin = targetTop
                views.mediaMeta.layoutParams = lp
            }
        }
        val textGravity = if (metrics.stacked) android.view.Gravity.CENTER else android.view.Gravity.START
        views.mediaMeta.gravity =
            if (metrics.stacked) android.view.Gravity.CENTER_HORIZONTAL else android.view.Gravity.START
        views.title.gravity = textGravity
        views.artist.gravity = textGravity
        views.title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, metrics.titleSp)
        views.artist.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, metrics.artistSp)

        val playPx = (metrics.playButtonDp * dp).toInt()
        val playPad = (metrics.playPaddingDp * dp).toInt()
        val sidePx = (metrics.sideButtonDp * dp).toInt()
        val sidePad = (metrics.sidePaddingDp * dp).toInt()
        val btnGapPx = (metrics.buttonGapDp * dp).toInt()

        (views.controls.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.height != playPx) {
                lp.height = playPx
                views.controls.layoutParams = lp
            }
        }
        (views.playPause.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            if (lp.width != playPx || lp.height != playPx || lp.marginStart != btnGapPx || lp.marginEnd != btnGapPx) {
                lp.width = playPx
                lp.height = playPx
                lp.marginStart = btnGapPx
                lp.marginEnd = btnGapPx
                views.playPause.layoutParams = lp
            }
        }
        if (views.playPause.paddingLeft != playPad) {
            views.playPause.setPadding(playPad, playPad, playPad, playPad)
        }
        listOf(views.prev, views.next).forEach { btn ->
            (btn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.width != sidePx || lp.height != sidePx) {
                    lp.width = sidePx
                    lp.height = sidePx
                    btn.layoutParams = lp
                }
            }
            if (btn.paddingLeft != sidePad) {
                btn.setPadding(sidePad, sidePad, sidePad, sidePad)
            }
        }
    }

    /** 地图小卡片渲染：暂时隐藏右侧上方地图模块（SHOW_DASH_MAP_SHORTCUT=false）。 */
    private fun renderNavCard() {
        val views = dashboardViews ?: return
        if (!SHOW_DASH_MAP_SHORTCUT) {
            if (views.mapShortcut.visibility != View.GONE) {
                views.mapShortcut.visibility = View.GONE
            }
            return
        }
        if (views.mapShortcut.visibility != View.VISIBLE) {
            views.mapShortcut.visibility = View.VISIBLE
        }
        val guidance = NavGuidanceState.current
        if (guidance == null) {
            views.navIdle.visibility = View.VISIBLE
            views.navActive.visibility = View.GONE
            val nativeAmap = VirtualLauncher.usesNativeAmapNavigation(this)
            views.btnHomeText.text = if (nativeAmap) "打开高德车载地图" else "回家"
            views.btnHome.contentDescription = if (nativeAmap) "打开高德车载地图，在地图内选择常用地址" else "导航回家"
            views.btnWorkText.text = "公司"
            views.btnWork.visibility = if (nativeAmap) View.GONE else View.VISIBLE
            views.btnOpenMap.visibility = if (nativeAmap) View.GONE else View.VISIBLE
            return
        }
        views.navIdle.visibility = View.GONE
        views.navActive.visibility = View.VISIBLE
        if (guidance.icon != null) {
            views.navIcon.imageTintList = null
            views.navIcon.setImageBitmap(guidance.icon)
        } else {
            views.navIcon.setImageResource(R.drawable.ic_menu_map)
            views.navIcon.imageTintList = android.content.res.ColorStateList.valueOf(0xFF5AC8FA.toInt())
        }
        views.navPrimary.text =
            listOf(guidance.distance, guidance.instruction)
                .filter(String::isNotBlank)
                .joinToString(" ")
        val secondary = guidance.eta?.takeIf(String::isNotBlank)
        views.navSecondary.text = secondary ?: "轻触放大地图"
    }

    /** 仅刷新仪表盘音乐卡进度条与左右时间文本。 */
    private fun renderMediaProgress() {
        val views = dashboardViews ?: return
        if (VirtualLauncher.pinnedCardActive) return
        val now = MediaSessionsState.nowPlaying
        if (now != null && now.durationMs > 0) {
            val pos = now.displayPositionAt(android.os.SystemClock.elapsedRealtime())
            views.timeRow.visibility = View.VISIBLE
            views.elapsed.text = formatTime(pos)
            views.duration.text = formatTime(now.durationMs)
            views.progress.visibility = View.VISIBLE
            views.progress.progress = (pos * 1000 / now.durationMs).toInt().coerceIn(0, 1000)
        } else {
            views.timeRow.visibility = View.GONE
            views.progress.visibility = View.GONE
        }
    }

    private fun renderFullscreenMediaProgress() {
        val overlay = mediaFullscreen ?: return
        if (overlay.visibility != View.VISIBLE) return
        val now = MediaSessionsState.nowPlaying
        val duration = now?.durationMs ?: 0L
        val position =
            if (duration > 0) {
                now!!.displayPositionAt(android.os.SystemClock.elapsedRealtime()).coerceIn(0L, duration)
            } else {
                0L
            }
        overlay.findViewById<ProgressBar>(R.id.playerProgress)?.let { progress ->
            progress.visibility = if (duration > 0L) View.VISIBLE else View.INVISIBLE
            progress.progress = if (duration > 0L) (position * 1000 / duration).toInt() else 0
        }
        overlay.findViewById<TextView>(R.id.playerElapsed)?.text =
            if (duration > 0L) formatTime(position) else ""
        overlay.findViewById<TextView>(R.id.playerRemaining)?.text =
            if (duration > 0L) "-${formatTime(duration - position)}" else ""
    }

    /** mm:ss（超 1 小时 h:mm:ss）。 */
    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1_000
        val h = totalSec / 3_600
        val m = totalSec % 3_600 / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", m, s)
        }
    }

    /**
     * 音乐卡渲染：来源应用/封面/标题/歌手/进度/播放暂停按钮。
     */
    private fun renderMediaCard() {
        renderFullscreenMedia()
        val panel = dashboardView ?: return
        val views = dashboardViews ?: return
        panel.visibility = if (VirtualLauncher.pinnedCardActive) View.GONE else View.VISIBLE
        if (VirtualLauncher.pinnedCardActive) {
            tickHandler.removeCallbacks(mediaTick)
            return
        }
        val now = MediaSessionsState.nowPlaying
        val title = now?.title?.takeIf { it.isNotBlank() }
        val artist = now?.artist?.takeIf { it.isNotBlank() }
        val missingDueToPermission =
            now != null && title == null && !MediaSessionsState.accessGranted
        views.mediaSource.text = appLabelOf(now?.pkg)
        views.title.text =
            title ?: if (missingDueToPermission) "无法读取播放信息" else "未在播放"
        views.artist.text =
            artist
                ?: when {
                    missingDueToPermission -> "未授予「通知使用权」——请在系统设置中开启"
                    now?.playing == true -> "正在播放"
                    else -> ""
                }
        views.playPause.setImageResource(
            if (now?.playing == true) R.drawable.ic_media_pause else R.drawable.ic_media_play,
        )
        val art = now?.art
        if (art != null) {
            if (lastBoundArt !== art) {
                views.cover.setImageBitmap(art)
                lastBoundArt = art
            }
            views.cover.visibility = View.VISIBLE
            views.cover.setOnClickListener { openNowPlayingOrFallback() }
        } else {
            lastBoundArt = null
            views.cover.visibility = View.INVISIBLE
            views.cover.setOnClickListener(null)
        }
        applyResponsiveMediaLayout(views)
        renderMediaProgress()
        scheduleMediaTickIfNeeded()
    }

    /** T67: keep Dashboard controls, but prefer the real playback app.
     * Do not create an extra CarDeck fullscreen presentation when a media
     * source already exposes a launchable application. The old page is
     * retained as a local fallback for inaccessible players. */
    private fun openNowPlayingOrFallback() {
        val pkg = MediaSessionsState.nowPlaying?.pkg
        val component = pkg?.let {
            packageManager.getLaunchIntentForPackage(it)?.component
        }
        if (component != null) {
            mediaFullscreen?.visibility = View.GONE
            Bg.run("open-playing-app") { VirtualLauncher.launchApp(component) }
        } else {
            openFullscreenMedia()
        }
    }

    /** T59: toggle fullscreen media without touching the audio stream or
     * virtual-display topology. The map tile is hidden via existing dashboard
     * mode; Home / Back restores it. */
    private fun openFullscreenMedia() {
        val overlay = mediaFullscreen ?: return
        VirtualLauncher.syncDashboard(false)
        overlay.visibility = View.VISIBLE
        applyFullscreenWallpaperBlur()
        // Measure using actual panel dimensions: artwork stays square at all E5
        // render scales, rather than stretching into a wide coloured rectangle.
        overlay.post { fitFullscreenAlbumArt() }
        renderFullscreenMedia()
        scheduleMediaTickIfNeeded()
    }

    private fun fitFullscreenAlbumArt() {
        val overlay = mediaFullscreen ?: return
        val slot = overlay.findViewById<View>(R.id.playerArtSlot) ?: return
        val frame = overlay.findViewById<View>(R.id.playerArtFrame) ?: return
        if (slot.width <= 0 || slot.height <= 0) return
        val edge = (8 * resources.displayMetrics.density).toInt()
        val size = minOf(slot.width, slot.height).minus(edge * 2).coerceAtLeast(40)
        (frame.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
            if (lp.width != size || lp.height != size) {
                lp.width = size
                lp.height = size
                frame.layoutParams = lp
            }
        }
        frame.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) {
                outline.setRoundRect(
                    0, 0, view.width, view.height,
                    16f * resources.displayMetrics.density,
                )
            }
        }
        frame.clipToOutline = true
    }

    private fun closeFullscreenMedia() {
        mediaFullscreen?.visibility = View.GONE
        scheduleMediaTickIfNeeded()
        if (VirtualLauncher.sessionAttached) VirtualLauncher.showDashboard()
    }

    private fun launchPlayingApp() {
        val pkg = MediaSessionsState.nowPlaying?.pkg ?: return
        val component = packageManager.getLaunchIntentForPackage(pkg)?.component ?: return
        mediaFullscreen?.visibility = View.GONE
        Bg.run("launch-media-app") { VirtualLauncher.launchApp(component) }
    }

    private fun renderFullscreenMedia() {
        val overlay = mediaFullscreen ?: return
        if (overlay.visibility != View.VISIBLE) return
        val now = MediaSessionsState.nowPlaying
        val title = now?.title?.takeIf { it.isNotBlank() }
        val noPermission = now != null && title == null && !MediaSessionsState.accessGranted
        overlay.findViewById<TextView>(R.id.playerTitle)?.text =
            title ?: if (noPermission) "无法读取播放信息" else "未在播放"
        overlay.findViewById<TextView>(R.id.playerArtist)?.text =
            now?.artist?.takeIf { it.isNotBlank() }
                ?: if (noPermission) "请在手机设置中开启通知使用权" else ""
        overlay.findViewById<ImageView>(R.id.playerPlay)?.setImageResource(
            if (now?.playing == true) R.drawable.ic_media_pause else R.drawable.ic_media_play,
        )
        overlay.findViewById<ImageView>(R.id.playerCover)?.let { image ->
            val art = now?.art
            if (art != null) {
                if (lastFullscreenArt !== art) {
                    image.setImageBitmap(art)
                    lastFullscreenArt = art
                }
                image.visibility = View.VISIBLE
            } else {
                lastFullscreenArt = null
                image.visibility = View.INVISIBLE
            }
        }
        renderFullscreenMediaProgress()
        overlay.findViewById<View>(R.id.playerOpenApp)?.visibility =
            if (now?.pkg != null && packageManager.getLaunchIntentForPackage(now.pkg) != null) {
                View.VISIBLE
            } else View.GONE
    }

    private fun setupFullscreenMedia() {
        val overlay = findViewById<View>(R.id.mediaFullscreen) ?: return
        mediaFullscreen = overlay
        applyFullscreenWallpaperBlur()
        val rect = VirtualLauncher.safeViewport
        if (rect != null) {
            val scale = VirtualLauncher.gridScale()
            val right = ((VirtualLauncher.streamWidthPx - rect.left - rect.width) * scale)
                .toInt().coerceAtLeast(0)
            val top = (rect.top * scale).toInt().coerceAtLeast(0)
            val bottom = ((VirtualLauncher.streamHeightPx - rect.top - rect.height) * scale)
                .toInt().coerceAtLeast(0)
            (overlay.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
                lp.rightMargin = right
                lp.topMargin = top
                lp.bottomMargin = bottom
                overlay.layoutParams = lp
            }
        }
        overlay.findViewById<View>(R.id.playerBack)?.setOnClickListener {
            closeFullscreenMedia()
        }
        overlay.findViewById<View>(R.id.playerOpenApp)?.setOnClickListener {
            launchPlayingApp()
        }
        overlay.findViewById<View>(R.id.playerPrev)?.setOnClickListener {
            dispatchMediaAction(MediaSessionsState.ControlAction.PREVIOUS, android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            overlay.postDelayed({ MediaSessionsState.requestResync() }, 300)
        }
        overlay.findViewById<View>(R.id.playerNext)?.setOnClickListener {
            dispatchMediaAction(MediaSessionsState.ControlAction.NEXT, android.view.KeyEvent.KEYCODE_MEDIA_NEXT)
            overlay.postDelayed({ MediaSessionsState.requestResync() }, 300)
        }
        overlay.findViewById<View>(R.id.playerPlay)?.setOnClickListener {
            val playing = MediaSessionsState.nowPlaying?.playing == true
            dispatchMediaAction(
                if (playing) MediaSessionsState.ControlAction.PAUSE else MediaSessionsState.ControlAction.PLAY,
                if (playing) android.view.KeyEvent.KEYCODE_MEDIA_PAUSE else android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
            )
            overlay.postDelayed({ MediaSessionsState.requestResync() }, 400)
        }
    }

    /** 仪表盘模式 → pager 位置同步（0=仪表盘，1+=桌面；已在目标位则不动）。 */
    private fun applyDashboardMode(dashboard: Boolean) {
        val pager = findViewById<ViewPager2>(R.id.gridPager)
        val target = if (dashboard) 0 else if (pager.currentItem == 0) 1 else pager.currentItem
        if (pager.currentItem != target) {
            // Animate between pages after layout. Initial startup and ongoing
            // gestures keep the immediate path to avoid nested scroll races.
            val animate = pager.width > 0 && pager.height > 0 &&
                pager.scrollState == ViewPager2.SCROLL_STATE_IDLE
            pager.setCurrentItem(target, animate)
        }
    }

    /** 优先定向控制当前卡片展示的媒体会话，无可用 controller 时回退系统媒体键。 */
    private fun dispatchMediaAction(
        action: MediaSessionsState.ControlAction,
        fallbackKeyCode: Int,
    ) {
        if (!MediaSessionsState.dispatchControl(action)) {
            dispatchMediaKey(fallbackKeyCode)
        }
    }

    /** 音乐控制：系统媒体键（AudioManager 全局路由给活跃媒体会话，无需权限）。 */
    private fun dispatchMediaKey(keyCode: Int) {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        audioManager.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, keyCode))
        audioManager.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, keyCode))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeSessionActivity = java.lang.ref.WeakReference(this)
        if (!VirtualLauncher.sessionAttached) {
            finish()
            return
        }
        setContentView(R.layout.activity_grid)
        setupFullscreenMedia()

        // T34: wallpaper remains full-canvas. Only the interactive ViewPager
        // and its page indicators stay clear of the receiver's curved edges.
        val rect = VirtualLauncher.safeViewport
        if (rect != null) {
            val scale = VirtualLauncher.gridScale()
            val right = ((VirtualLauncher.streamWidthPx - rect.left - rect.width) * scale).toInt().coerceAtLeast(0)
            val top = (rect.top * scale).toInt().coerceAtLeast(0)
            val bottom = ((VirtualLauncher.streamHeightPx - rect.top - rect.height) * scale).toInt().coerceAtLeast(0)
            findViewById<View>(R.id.gridPager).apply {
                val params = layoutParams as android.widget.FrameLayout.LayoutParams
                params.rightMargin = right
                params.topMargin = top
                params.bottomMargin = bottom
                layoutParams = params
            }
            findViewById<View>(R.id.dotsRow).apply {
                val params = layoutParams as android.widget.FrameLayout.LayoutParams
                params.rightMargin = right
                params.bottomMargin = bottom
                layoutParams = params
            }
        }

        // 格子尺寸/行数按屏幕动态计算（布局关系在 XML，尺寸测量在代码）
        computeCellMetrics()
        // 虚拟屏重建竞态：dm 短暂为 0 时 cell/icon 尺寸会算出 0，首帧绑定即崩
        // （Bitmap.createBitmap 0 宽高）。夹最小值保底，并在 pager 首帧布局后重算+重绑。
        if (iconSizePx <= 0) {
            iconSizePx = 48
            findViewById<ViewPager2>(R.id.gridPager).post {
                computeCellMetrics()
                iconSizePx = iconSizePx.coerceAtLeast(48)
                if (cellWidthPx > 0) reload()
            }
        }

        // 壁纸背景（index 0 = 最底）：窗口必须不透明——透明窗口压在应用窗口前面时
        // 会把应用内容透出来（点 home 后桌面图标叠在头条上的根因）。
        // 切片映射：把「整个视频流画布」的 aspectFill 壁纸按 dock 位置偏移，
        // 本窗口正好露出应用区的切片，与 dock 处的切片逐像素连续（同一渲染路径）。
        val scale = VirtualLauncher.gridScale()
        val canvasWidth = (VirtualLauncher.streamWidthPx * scale).toInt()
        val canvasHeight = (VirtualLauncher.streamHeightPx * scale).toInt()
        if (canvasWidth > 0 && canvasHeight > 0) {
            val root = findViewById<android.view.ViewGroup>(android.R.id.content)
            wallpaperView =
                ImageView(this).apply {
                    scaleType = ImageView.ScaleType.FIT_XY
                    layoutParams =
                        android.widget.FrameLayout
                            .LayoutParams(
                                canvasWidth,
                                canvasHeight,
                            ).apply {
                                if (VirtualLauncher.dockAtBottom) {
                                    // 竖屏车机：dock 在底部，桌面切片 = 画布顶部
                                    leftMargin = 0
                                    topMargin = 0
                                } else {
                                    // 横屏车机：dock 在左侧，桌面切片 = 画布右部
                                    leftMargin = -(VirtualLauncher.dockWidthPx * scale).toInt()
                                    topMargin = 0
                                }
                            }
                }
            root.addView(wallpaperView, 0)
            // 注册变更通知 + 立即对账一次（兜底注册前发生的更换——事件不补发）
            WallpaperStore
                .addListener(wallpaperListener)
            refreshWallpaperIfChanged()

            // 仪表盘面板已改为 ViewPager2 首页（PageAdapter 绑定时创建），
            // 此处仅注册全局监听：卡片视觉/媒体状态/壁纸切片/仪表盘模式。
            DockPrefs.addListener(dockPrefsListener)
            MediaSessionsState
                .addListener(mediaStateListener)
            NavGuidanceState
                .addListener(navGuidanceListener)
            WallpaperStore
                .addCanvasReadyListener(canvasReadyListener)
            VirtualLauncher.addDashboardListener(dashboardListener)
            VirtualLauncher.addMapLayoutListener(mapLayoutListener)
            VirtualLauncher.addPinnedCardListener(pinnedCardListener)
            applyDashboardMode(VirtualLauncher.dashboardMode)
        }

        pager =
            findViewById<ViewPager2>(R.id.gridPager).apply {
                offscreenPageLimit = 2
                adapter = PageAdapter()
            }
        dotsRow = findViewById(R.id.dotsRow)
        pager?.post { reconcileGridMetrics() }
        pager?.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, oright, ob ->
            if (r - l != oright - ol || b - t != ob - ot) {
                pager?.post { reconcileGridMetrics() }
            }
        }
        pager?.registerOnPageChangeCallback(
            object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    updateDots(position)
                    if (position > 0) {
                        // T62 already observes real bounds. Rebinding each page
                        // switch creates unnecessary invalidation and flicker.
                        pager?.post { reconcileGridMetrics() }
                    }
                    // 用户滑动切换仪表盘/桌面：回写 launcher（含地图任务与 tile 布局）
                    if (position == 0 && !VirtualLauncher.dashboardMode) VirtualLauncher.showDashboard()
                    if (position != 0 && VirtualLauncher.dashboardMode) VirtualLauncher.showDesktop()
                }

                override fun onPageScrolled(
                    position: Int,
                    positionOffset: Float,
                    offsetPixels: Int,
                ) {
                    // 滑动过程中 tile 跟随手指平移（合成器采样位置随进度左移/右移）；
                    // 回滑进仪表盘时提前显示 tile（纯视觉，状态在落定 IDLE 时统一对账）
                    if (position == 0) {
                        VirtualLauncher.setTileSlide(positionOffset)
                        if (positionOffset < 1f) VirtualLauncher.showMapTile()
                    }
                }

                override fun onPageScrollStateChanged(state: Int) {
                    if (state == androidx.viewpager2.widget.ViewPager2.SCROLL_STATE_IDLE) {
                        VirtualLauncher.setTileSlide(0f)
                        // 落定对账：仪表盘模式与所在页一致（含异常中断的对账恢复）
                        VirtualLauncher.syncDashboard(pager?.currentItem == 0)
                    }
                }
            },
        )
    }

    /** 壁纸版本变化时后台重解码并换图（手机侧换壁纸后 ≤2s 桌面更新）。 */
    private fun refreshWallpaperIfChanged() {
        val view = wallpaperView ?: return
        val current = WallpaperStore.version
        if (current == wallpaperShownVersion) return
        wallpaperShownVersion = current
        val params = view.layoutParams as? android.widget.FrameLayout.LayoutParams
        Bg.run("wallpaper-grid") {
            val bitmap =
                runCatching {
                    WallpaperStore.aspectFillCanvas(
                        this@GridActivity,
                        params?.width ?: 0,
                        params?.height ?: 0,
                    )
                }.getOrNull()
            if (bitmap != null) {
                // 诊断：bitmap 三点采样（中线上 25%/50%/75% 宽）——区分「bitmap 内容缺失」
                // 与「视图/合成问题」（本机 logcat 受抑制，走 logSink 落文件日志）
                val samples =
                    listOf(0.25f, 0.5f, 0.75f).joinToString(",") {
                        "%06x".format(bitmap.getPixel((bitmap.width * it).toInt(), bitmap.height / 2))
                    }
                VirtualLauncher.logSink?.invoke(
                    "WALLPAPER-GRID: bitmap=${bitmap.width}x${bitmap.height} " +
                        "view=${params?.width}x${params?.height} left=${params?.leftMargin} " +
                        "samples=[$samples]",
                )
                runOnUiThread {
                    view.setImageBitmap(bitmap)
                    mediaFullscreen?.findViewById<ImageView>(R.id.playerWallpaper)
                        ?.setImageBitmap(bitmap)
                }
            } else {
                VirtualLauncher.logSink?.invoke("WALLPAPER-GRID: 解码失败")
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!VirtualLauncher.sessionAttached ||
            display?.displayId == android.view.Display.DEFAULT_DISPLAY
        ) {
            VirtualLauncher.logSink?.invoke("LAUNCHER T9: stale GridActivity on physical phone; finishing")
            finish()
            return
        }
        // Android Back can reveal this launcher without going through goGrid().
        // Never leave a full-screen app texture/button over the desktop.
        VirtualLauncher.onGridResumed()
        // 也覆盖从设置页返回：勾选变化即时反映
        computeCellMetrics()
        reload()
        pager?.post { reconcileGridMetrics() }
        refreshWallpaperIfChanged()
    }

    /**
     * 计算格子尺寸与行数：
     * 横屏（CarPlay 规格）：固定 4 列 × 3 行，行为与此前一致。
     * 竖屏：固定 3 行会把格子拉成 ~1:2.5 的瘦高条（图标只占三成、满屏空框，
     * 2026-10-17 用户开「显示布局边界」截图暴露）；按「格子高 ≈ 宽 × 1.25」
     * 自适应加行（上限 6，对齐 iPhone 竖屏主屏 4×6 的观感），图标尺寸同步
     * 跟随格子宽，避免格子过大/图标过小的比例失衡。
     */
    private fun computeCellMetrics() {
        val dm = resources.displayMetrics
        val density = dm.density
        val chromeHorizontalPx = (2 * 10 * density).toInt() // item_grid_page 左右 padding
        val chromeVerticalPx = ((8 + 26 + 16) * density).toInt() // 上/下 padding + 页点区
        val rect = VirtualLauncher.safeViewport
        val scale = VirtualLauncher.gridScale()
        val safeRight = rect?.let {
            ((VirtualLauncher.streamWidthPx - it.left - it.width) * scale).toInt().coerceAtLeast(0)
        } ?: 0
        val safeTop = rect?.let { (it.top * scale).toInt().coerceAtLeast(0) } ?: 0
        val safeBottom = rect?.let {
            ((VirtualLauncher.streamHeightPx - it.top - it.height) * scale).toInt().coerceAtLeast(0)
        } ?: 0
        // Pager bounds already exclude the physical receiver's unsafe margins.
        val view = pager ?: findViewById<ViewPager2>(R.id.gridPager)
        val usableW = (view.width.takeIf { it > 0 } ?: (dm.widthPixels - safeRight)) - chromeHorizontalPx
        val usableH = (view.height.takeIf { it > 0 } ?: (dm.heightPixels - safeTop - safeBottom)) - chromeVerticalPx
        if (usableW <= 0 || usableH <= 0) {
            cellWidthPx = 0
            cellHeightPx = 0
            iconSizePx = 0
            return
        }
        cellWidthPx = usableW / COLUMNS
        // 横竖屏统一：先按 3 行试算，格子过高（竖屏）时加行收敛到目标比例
        var rowCount = ROWS_MIN
        if (cellWidthPx > 0) {
            rowCount = (usableH / (cellWidthPx * CELL_HEIGHT_RATIO)).toInt().coerceIn(ROWS_MIN, ROWS_MAX)
        }
        rows = rowCount
        cellHeightPx = usableH / rowCount
        iconSizePx =
            (cellHeightPx * 0.56f)
                .toInt()
                .coerceAtMost((cellWidthPx * 0.66f).toInt())
                .coerceAtMost((58f * density).toInt())
                .coerceAtLeast(1)
    }

    /** Rebind once actual safe view dimensions have settled. */
    private fun reconcileGridMetrics() {
        val view = pager ?: return
        if (view.width <= 0 || view.height <= 0) return
        if (lastPagerWidth == view.width && lastPagerHeight == view.height) return
        lastPagerWidth = view.width
        lastPagerHeight = view.height
        computeCellMetrics()
        if (cellWidthPx > 0 && cellHeightPx > 0 && pages.isNotEmpty()) reload()
    }

    /** 重新读取应用清单与桌面选择（首帧与每次回到桌面时调用）。 */
    private fun reload() {
        val apps =
            appsCache ?: run {
                val scanned = VirtualLauncher.launchableApps(this)
                // iconCache 供 dock 运行中图标使用：整表换新——dock 在另一块屏的主线程
                // 并发读，clear+逐条写入共享 HashMap 无同步会损坏（坏味道审查 P1）
                VirtualLauncher.replaceIconCache(
                    scanned.associate { it.component to it.icon },
                )
                appsCache = scanned
                // 纳入进程级共享缓存：桌面扫过之后，车机设置首次打开即秒开
                VirtualLauncher.adoptAppsCache(scanned)
                scanned
            }

        val selected = DesktopApps.selected(this, apps)
        val cells =
            buildList {
                add(Cell.Pinned) // 桌面第一格：车机设置（固定，不可取消）
                apps.filter { it.component.flattenToString() in selected }.forEach { add(Cell.App(it)) }
            }
        // 第 0 页 = 仪表盘，其后为桌面网格页：左右滑动即互相切换
        pages = listOf(listOf<Cell>(Cell.Dashboard)) + cells.chunked(COLUMNS * rows)

        val current = pager?.currentItem ?: 0
        pager?.adapter?.notifyDataSetChanged()
        rebuildDots()
        // 位置与仪表盘模式对账（home 键循环/应用启动会改 dashboardMode）：
        // 仅纠偏方向，不把停在桌面第 N 页的用户拽回第 1 页
        if (VirtualLauncher.dashboardMode && current != 0) pager?.setCurrentItem(0, false)
        if (!VirtualLauncher.dashboardMode && current == 0) pager?.setCurrentItem(1, false)
        if ((pager?.currentItem ?: 0) >= pages.size) pager?.setCurrentItem(pages.size - 1, false)
        updateDots(pager?.currentItem ?: 0)
    }

    private inner class PageAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount(): Int = pages.size

        override fun getItemViewType(position: Int): Int = if (pages.getOrNull(position)?.firstOrNull() is Cell.Dashboard) 0 else 1

        override fun onCreateViewHolder(
            parent: ViewGroup,
            viewType: Int,
        ): RecyclerView.ViewHolder =
            if (viewType == 0) {
                // 仪表盘页 = 无边距容器：音乐卡面板 + 分屏拖拽把手（把手落在加宽的
                // 中缝内、不被合成器叠画的地图 tile 遮挡，触摸走应用屏正常派发）
                val container = android.widget.FrameLayout(parent.context)
                container.layoutParams =
                    ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                val panel = layoutInflater.inflate(R.layout.view_dashboard, container, false)
                container.addView(panel)
                container.addView(DashSplitHandle(parent.context))
                DashboardHolder(container, panel)
            } else {
                val grid = layoutInflater.inflate(R.layout.item_grid_page, parent, false) as GridLayout
                grid.columnCount = COLUMNS
                // 行数由 computeCellMetrics 按横竖屏决定（横屏 3、竖屏最多 6）
                grid.rowCount = rows
                PageHolder(grid)
            }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
        ) {
            when (holder) {
                is DashboardHolder -> holder.bind()
                is PageHolder -> holder.bind(position)
            }
        }
    }

    /** 仪表盘页 Holder：无边距容器（音乐卡面板 + 分屏把手）随页面创建。 */
    private inner class DashboardHolder(
        container: View,
        val panel: View,
    ) : RecyclerView.ViewHolder(container) {
        private var handle: DashSplitHandle? = null

        fun bind() {
            dashboardView = panel
            val views = DashboardViews(panel)
            dashboardViews = views
            lastBoundArt = null
            panel.visibility = if (VirtualLauncher.pinnedCardActive) View.GONE else View.VISIBLE
            val scale = VirtualLauncher.gridScale()
            val cardMargin = (CARD_MARGIN_PX * scale).toInt()
            panel.layoutParams =
                android.widget.FrameLayout
                    .LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ).apply {
                        if (VirtualLauncher.dockAtBottom) {
                            leftMargin = cardMargin
                            rightMargin = cardMargin
                            topMargin = cardMargin
                            bottomMargin = cardMargin
                        } else {
                            topMargin = cardMargin
                            rightMargin = cardMargin
                            bottomMargin = cardMargin
                        }
                    }
            panel.outlineProvider =
                object : android.view.ViewOutlineProvider() {
                    override fun getOutline(
                        view: View,
                        outline: android.graphics.Outline,
                    ) {
                        outline.setRoundRect(0, 0, view.width, view.height, cardMargin * 1.4f)
                    }
                }
            panel.clipToOutline = true
            views.mediaCard.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, oright, ob ->
                if (r - l != oright - ol || b - t != ob - ot) {
                    applyResponsiveMediaLayout(views)
                }
            }
            views.mediaCard.post { applyResponsiveMediaLayout(views) }
            views.mediaCard.setOnClickListener {
                openNowPlayingOrFallback()
            }
            views.btnHome.setOnClickListener {
                Bg.run("nav-home") { VirtualLauncher.launchNavigationShortcut(this@GridActivity, isHome = true) }
            }
            views.btnWork.setOnClickListener {
                Bg.run("nav-work") { VirtualLauncher.launchNavigationShortcut(this@GridActivity, isHome = false) }
            }
            views.btnOpenMap.setOnClickListener {
                val component = VirtualLauncher.defaultMapComponent(this@GridActivity)
                    ?: return@setOnClickListener
                Bg.run("dashboard-map") { VirtualLauncher.launchApp(component) }
            }
            views.navActive.setOnClickListener {
                Bg.run("nav-fullscreen") { VirtualLauncher.setMapFullscreen(true) }
            }
            views.prev.setOnClickListener {
                dispatchMediaAction(MediaSessionsState.ControlAction.PREVIOUS, android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                panel.postDelayed({ MediaSessionsState.requestResync() }, 300)
            }
            views.next.setOnClickListener {
                dispatchMediaAction(MediaSessionsState.ControlAction.NEXT, android.view.KeyEvent.KEYCODE_MEDIA_NEXT)
                panel.postDelayed({ MediaSessionsState.requestResync() }, 300)
            }
            views.playPause.setOnClickListener {
                val state = MediaSessionsState.nowPlaying
                val playing = state?.playing == true
                dispatchMediaAction(
                    if (playing) MediaSessionsState.ControlAction.PAUSE else MediaSessionsState.ControlAction.PLAY,
                    if (playing) android.view.KeyEvent.KEYCODE_MEDIA_PAUSE else android.view.KeyEvent.KEYCODE_MEDIA_PLAY,
                )
                MediaSessionsState.publish(
                    state
                        ?.copy(playing = !playing)
                        ?: MediaSessionsState.NowPlaying(null, null, !playing),
                )
                panel.postDelayed({ MediaSessionsState.requestResync() }, 400)
            }
            bindSplitHandle(scale)
            applyDashCardChrome()
            renderNavCard()
            renderMediaCard()
            refreshDashWallpaper()
        }

        /** 配置分屏把手（方向/尺寸/拖拽回调）并按当前分屏摆放面板与把手。 */
        private fun bindSplitHandle(scale: Float) {
            val child = (itemView as? android.widget.FrameLayout)?.getChildAt(1) as? DashSplitHandle
            handle = child ?: return
            child.visibility = if (VirtualLauncher.dashSplitFixed) View.GONE else View.VISIBLE
            val portrait = VirtualLauncher.dockAtBottom
            // 触达条比视觉中缝宽（DASH_HANDLE_TOUCH_PX > DASH_GAP_PX）：两侧各溢出
            // 一段压在卡片上扩大触控目标——地图侧溢出段被 tile 盖住不可见但可触摸
            val thickness = (DASH_HANDLE_TOUCH_PX * scale).toInt()
            child.layoutParams =
                android.widget.FrameLayout
                    .LayoutParams(
                        if (portrait) ViewGroup.LayoutParams.MATCH_PARENT else thickness,
                        if (portrait) thickness else ViewGroup.LayoutParams.MATCH_PARENT,
                    )
            child.configure(portrait) { centerScreen, final ->
                if (final) {
                    // commit 内部钳制并真实 resize 地图屏；notifyMapLayout 会触发
                    // 壁纸切片重切。commit 返回钳后值，据此校正 margin 防漂移。
                    layoutSplit(VirtualLauncher.commitDashSplitScreen(centerScreen), scale)
                } else {
                    layoutSplit(centerScreen, scale)
                    VirtualLauncher.previewDashSplitScreen(centerScreen)
                }
            }
            layoutSplit(VirtualLauncher.dashHandleCenterScreen(), scale)
        }

        /** 把手中心（应用屏像素）→ 音乐卡与把手的 margin。未 attach（<0）时兜底中线。 */
        private fun layoutSplit(
            centerScreen: Float,
            scale: Float,
        ) {
            val portrait = VirtualLauncher.dockAtBottom
            val center =
                if (centerScreen >= 0) {
                    centerScreen
                } else {
                    // 兜底：应用区中线（与旧版固定分屏一致）
                    ((if (portrait) VirtualLauncher.appAreaHeight else VirtualLauncher.appAreaWidth) / 2f) * scale
                }
            // 音乐卡让位按视觉缝；把手按触达宽居中（比缝宽、压在两侧卡片上）
            val halfGap = DASH_GAP_PX / 2f * scale
            val halfTouch = DASH_HANDLE_TOUCH_PX / 2f * scale
            (panel.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
                if (portrait) {
                    lp.topMargin = (center + halfGap).toInt()
                } else {
                    lp.leftMargin = (center + halfGap).toInt()
                }
            }
            handle?.let { h ->
                (h.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
                    if (portrait) {
                        lp.topMargin = (center - halfTouch).toInt()
                    } else {
                        lp.leftMargin = (center - halfTouch).toInt()
                    }
                }
                h.requestLayout()
            }
            panel.requestLayout()
        }
    }

    private inner class PageHolder(
        private val grid: GridLayout,
    ) : RecyclerView.ViewHolder(grid) {
        fun bind(page: Int) {
            grid.removeAllViews()
            pages[page].forEachIndexed { index, cell ->
                val view = layoutInflater.inflate(R.layout.item_app_cell, grid, false)
                val icon =
                    view.findViewById<ImageView>(R.id.cellIcon).apply {
                        layoutParams = LinearLayout.LayoutParams(iconSizePx, iconSizePx)
                    }
                val label = view.findViewById<TextView>(R.id.cellLabel)
                when (cell) {
                    is Cell.Dashboard -> Unit // 仪表盘独立成页，不进网格
                    is Cell.Pinned -> {
                        icon.setImageResource(R.drawable.ic_app_settings)
                        label.text = getString(R.string.car_settings)
                        view.setOnClickListener { openSettings() }
                    }

                    is Cell.App -> {
                        icon.setImageBitmap(AppIcons.rounded(cell.entry.icon, iconSizePx))
                        label.text = cell.entry.label
                        view.setOnClickListener {
                            // 不用系统 Toast：虚拟屏上显示位置不可控（SettingsToastHost 的由来）；
                            // 应用拉起本身就是反馈
                            Bg.run("launch-app") { VirtualLauncher.launchApp(cell.entry.component) }
                        }
                    }
                }
                grid.addView(
                    view,
                    GridLayout.LayoutParams().apply {
                        rowSpec = GridLayout.spec(index / COLUMNS)
                        columnSpec = GridLayout.spec(index % COLUMNS)
                        width = cellWidthPx
                        height = cellHeightPx
                    },
                )
            }
        }
    }

    private fun openSettings() {
        // 滑动转场由 SettingsActivity 主题的 windowAnimationStyle 提供
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun rebuildDots() {
        val row = dotsRow ?: return
        row.removeAllViews()
        if (pages.size < 2) return // 单页不显示页点（对照原型）
        val density = resources.displayMetrics.density
        repeat(pages.size) {
            row.addView(
                android.view.View(this).apply {
                    background =
                        android.graphics.drawable.GradientDrawable().apply {
                            shape = android.graphics.drawable.GradientDrawable.OVAL
                            setColor(0x66FFFFFF)
                        }
                },
                LinearLayout.LayoutParams((6 * density).toInt(), (6 * density).toInt()).apply {
                    marginStart = (3 * density).toInt()
                    marginEnd = (3 * density).toInt()
                },
            )
        }
        updateDots(0)
    }

    private fun updateDots(selected: Int) {
        val row = dotsRow ?: return
        for (i in 0 until row.childCount) {
            (row.getChildAt(i).background as? android.graphics.drawable.GradientDrawable)
                ?.setColor(if (i == selected) 0xFFFFFFFF.toInt() else 0x66FFFFFF.toInt())
        }
    }

    override fun onDestroy() {
        if (activeSessionActivity?.get() === this) activeSessionActivity = null
        sessionFinishSignal?.countDown()
        sessionFinishSignal = null
        tickHandler.removeCallbacks(mediaTick)
        dashboardViews = null
        dashboardView = null
        lastBoundArt = null
        lastFullscreenArt = null
        WallpaperStore
            .removeListener(wallpaperListener)
        VirtualLauncher.removeDashboardListener(dashboardListener)
        VirtualLauncher.removeMapLayoutListener(mapLayoutListener)
        VirtualLauncher.removePinnedCardListener(pinnedCardListener)
        MediaSessionsState
            .removeListener(mediaStateListener)
        NavGuidanceState
            .removeListener(navGuidanceListener)
        DockPrefs.removeListener(dockPrefsListener)
        WallpaperStore
            .removeCanvasReadyListener(canvasReadyListener)
        super.onDestroy()
    }

    override fun onBackPressed() {
        if (mediaFullscreen?.visibility == View.VISIBLE) closeFullscreenMedia()
        // Otherwise the CarPlay desktop remains persistent.
    }

    companion object {
        @Volatile private var activeSessionActivity: java.lang.ref.WeakReference<GridActivity>? = null

        internal fun finishForSessionEnd(): java.util.concurrent.CountDownLatch? {
            val activity = activeSessionActivity?.get() ?: return null
            val signal = java.util.concurrent.CountDownLatch(1)
            activity.sessionFinishSignal = signal
            activity.runOnUiThread {
                if (activity.isDestroyed) signal.countDown()
                else if (!activity.isFinishing) activity.finish()
            }
            return signal
        }

        /** 暂时隐藏仪表盘右侧上方地图快捷模块，让音乐卡片占满整块区域。 */
        private const val SHOW_DASH_MAP_SHORTCUT = false

        private const val COLUMNS = 4 // CarPlay 规格：强制 4 列

        /** 横屏 CarPlay 规格行数（竖屏自适应时用作下限）。 */
        const val ROWS_MIN = 3

        /** 竖屏自适应行数上限（对齐 iPhone 竖屏主屏 4×6 的观感）。 */
        const val ROWS_MAX = 6

        /** 格子目标高宽比（高/宽）：竖屏加行的收敛目标。 */
        const val CELL_HEIGHT_RATIO = 1.25f
    }
}
