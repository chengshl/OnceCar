package io.github.shaonialife.cardeck.launcher

import io.github.shaonialife.cardeck.gateway.CriticalEventTrail
import io.github.shaonialife.cardeck.buick.BuickViewport

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import io.github.shaonialife.cardeck.launcher.settings.AppOrientationCompat
import io.github.shaonialife.cardeck.launcher.settings.DisplayPrefs
import io.github.shaonialife.cardeck.media.NotificationAccess
import io.github.shaonialife.cardeck.buick.BuickVehiclePrefs
import io.github.shaonialife.cardeck.buick.BuickStandaloneFit
import io.github.shaonialife.cardeck.ui.WallpaperStore
import io.github.shaonialife.cardeck.render.CARD_MARGIN_PX
import io.github.shaonialife.cardeck.render.DASH_GAP_PX
import io.github.shaonialife.cardeck.render.DASH_HANDLE_TOUCH_PX
import io.github.shaonialife.cardeck.render.DualDisplayComposer
import io.github.shaonialife.cardeck.render.OverlayCard
import io.github.shaonialife.cardeck.shizuku.CarInputClient
import io.github.shaonialife.cardeck.shizuku.Shell
import io.github.shaonialife.cardeck.shizuku.ShizukuGate
import io.github.shaonialife.cardeck.util.Bg

/**
 * 虚拟屏启动器（双屏 + GL 合成架构）：
 *
 *   dock 屏（窄条，DockActivity 常驻）──┐
 *                                      ├─ DualDisplayComposer ─→ 编码器 Surface
 *   应用屏（GridActivity / 第三方应用）──┘
 *
 * - 应用启动到应用屏（shell am start --display 应用屏）；同一组件再次启动带回既有任务（续运行）。
 * - 回桌面 = 把 GridActivity 带回前台，后台应用任务不杀。
 * - 触摸由 TouchRouter 按主画面 x 坐标分流：x < dockWidth → dock 屏，否则 → 应用屏（平移）。
 */
object VirtualLauncher {
    private const val TAG = "VirtualLauncher"
    private val amapLaunchLock = Any()
    private val genericUcarLaunchLock = Any()
    @Volatile private var amapCarPage = true
    @Volatile private var amapAttempted = false

    /** AOSP @hide flag 1 << 8: destroy car-screen activities on virtual-display removal
     * instead of moving their tasks to the physical phone's Recent Apps.
     * Do not force-stop unrelated phone tasks. */
    private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8

    /**
     * dock 宽度（dp；应用屏可用宽度 = 总宽 - 本值换算的像素）。CarPlay 化后含时钟/电量。
     * 密度基准 420dpi（↔ 奥迪设计画布 1160×540），由 SessionController 按画布短边
     * 等比下发——高分辨率车机下 dock 条与文字/图标同步放大，占画布短边恒定 23.3%
     * （= 设计 126/540；2026-10-17 修复「高分辨率下 dock 显小」）。
     */
    const val DOCK_WIDTH_DP = 48

    /**
     * 竖屏锁定应用的 letterbox 宽高比（宽/高，会话建立时经 Shizuku 写入系统）。
     * 默认（约 1.78）下窗口只有 ~303px≈188dp@240dpi；1.05 放宽到约 514px。
     */
    private const val LETTERBOX_ASPECT_RATIO = 1.05f

    /** letterbox 窗口的目标逻辑宽度（dp）：≈ 手机屏宽，触发电商类应用的紧凑手机布局。 */
    private const val LETTERBOX_TARGET_DP = 410f

    /**
     * 横屏应用屏超采样倍率（固定像素占位缩小的唯一杠杆，见 attach 注释）。
     * 2.0 时像素开销 4x（用户实测明显变卡）；1.5 时 2.25x，顶部固定区占比
     * 12%（原始 18%）——画质/流畅的折中点（2026-10-11 用户反馈调参）。
     */
    private const val APP_SUPERSAMPLE = 1.5f

    /** 超采样后的应用屏高度上限（px；控制 GPU/内存开销）。 */
    private const val SUPERSAMPLE_MAX_HEIGHT = 1620

    // ---- 仪表盘分屏（拖拽把手）----
    // 比例 = tile 主轴长占「可用长度」（应用区主轴 − 两端边距 − 把手宽）的比例。

    /** 默认比例：0.5 恰使把手中心落在应用区正中（见 dashSplitGeom 注释）。 */
    const val DASH_SPLIT_DEFAULT_FRACTION = 0.5f

    /** 比例钳制域：任一卡最小占 20%，防拖成一条线（按钮/圆角全挤没）。 */
    const val DASH_SPLIT_MIN_FRACTION = 0.2f

    const val DASH_SPLIT_MAX_FRACTION = 0.8f

    private const val PREF_KEY_DASH_SPLIT = "dashSplitFraction"

    fun clampDashSplitFraction(fraction: Float): Float = fraction.coerceIn(DASH_SPLIT_MIN_FRACTION, DASH_SPLIT_MAX_FRACTION)

    /** 分屏几何（应用区坐标系：横屏原点=dock 右缘，竖屏原点=流顶缘）。 */
    data class DashSplitGeom(
        val fraction: Float,
        /** tile 主轴长（横=mapTileWidth、竖=mapTileHeight）。 */
        val tileLen: Int,
        /** tile 把手侧边缘（composer override 同语义）。 */
        val tileEdge: Float,
        /** 把手中心。 */
        val splitCenter: Float,
        /** 对侧卡（音乐卡）内容侧起始。 */
        val otherStart: Float,
    )

    /**
     * 分屏几何纯函数（单测钉死）：可用长度 = 主轴 − 边距×2 − 把手宽；
     * tileLen = 比例×可用；把手中心 = 边距 + tileLen + 半把手（0.5 时恰在
     * 应用区正中，与旧行为的中线分屏视觉一致）；音乐卡起始 = 边距 + tileLen + 把手宽。
     */
    fun dashSplitGeom(
        appMainLen: Int,
        fraction: Float,
    ): DashSplitGeom {
        val usable = (appMainLen - CARD_MARGIN_PX * 2 - DASH_GAP_PX.toInt()).coerceAtLeast(1)
        val clamped = clampDashSplitFraction(fraction)
        val tileLen = (clamped * usable).toInt()
        val edge = CARD_MARGIN_PX + tileLen
        return DashSplitGeom(
            fraction = clamped,
            tileLen = tileLen,
            tileEdge = edge.toFloat(),
            splitCenter = edge + DASH_GAP_PX / 2f,
            otherStart = edge + DASH_GAP_PX,
        )
    }

    /** 分屏主轴长度（应用区坐标系）：横=appAreaWidth、竖=appAreaHeight。 */
    private fun splitMainLen(): Int = if (dockAtBottom) appAreaHeight else appAreaWidth

    val runningApps = LinkedHashSet<ComponentName>()

    /** Per-session successful app/display, even if MagicOS dumpsys omits it. */
    private val launchedAppTargets = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Last successful map launch on the current trusted display session. */
    @Volatile
    private var activeMapTaskPackage: String? = null

    private val runningAppsListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** dock 注册回调：运行列表变化时刷新（dock 独占一屏，永远 resumed，onResume 不再触发）。 */
    fun addRunningAppsListener(listener: () -> Unit) {
        runningAppsListeners.add(listener)
    }

    fun removeRunningAppsListener(listener: () -> Unit) {
        runningAppsListeners.remove(listener)
    }

    private fun notifyRunningAppsChanged() {
        runningAppsListeners.forEach { runCatching { it() } }
    }

    /**
     * 桌面图标缓存（DockActivity 显示运行中图标用）。桌面扫描线程整表换新、dock 的
     * 主线程并发读——volatile 引用替换，读方拿到的旧表也完整自洽（此前 clear+逐条
     * 写入同一个 HashMap，跨屏读写无同步，并发下可能损坏）。
     */
    @Volatile
    private var iconCacheRef: Map<ComponentName, Drawable> = emptyMap()

    val iconCache: Map<ComponentName, Drawable>
        get() = iconCacheRef

    /** 桌面扫描完成后整表替换图标缓存。 */
    fun replaceIconCache(fresh: Map<ComponentName, Drawable>) {
        iconCacheRef = fresh
    }

    /** T9/T41: car-only launcher tasks must not remain on phone after display removal. */
    @Volatile
    var sessionAttached: Boolean = false
        private set

    @Volatile
    var dockDisplayId: Int = -1
        private set

    @Volatile
    var appDisplayId: Int = -1
        private set

    /** dock 在主合成画面中占据的像素宽度（TouchRouter 分流阈值；横屏=左侧竖条宽）。 */
    @Volatile
    var dockWidthPx: Int = 0
        private set

    /** T33 active compositor viewport, source coordinates stay unchanged for input routing. */
    @Volatile
    var safeViewport: BuickViewport? = null
        private set

    /** Only standalone 3rd-party apps and fullscreen map use this fitted GL rect. */
    @Volatile var standaloneFit: BuickViewport? = null
        private set
    @Volatile private var lastFullscreenMapPackage: String? = null

    private fun resetStandaloneFit() {
        standaloneFit = null
        composer?.standaloneFit = null
    }

    private fun selectStandaloneFit(packageName: String) {
        val ctx = appContextRef
        val safe = safeViewport
        val mode = if (ctx != null && safe != null && BuickVehiclePrefs.enabled(ctx)) {
            BuickVehiclePrefs.standaloneModeFor(ctx, BuickVehiclePrefs.selected(ctx)?.key, packageName)
        } else "full"
        val rect = if (mode == "safe") {
            BuickStandaloneFit.resolve(safe, dockWidthPx, streamWidthPx, streamHeightPx)
        } else null
        standaloneFit = rect
        composer?.standaloneFit = rect
        logSink?.invoke(
            "BUICK T38: 独立应用 mode=$mode fit=${rect ?: "full"} " +
                "背景就绪=${composer?.safeBackgroundBitmap != null} (不改变视频编码尺寸)"
        )
        if (rect != null && composer?.safeBackgroundBitmap == null && ctx != null) {
            val bound = composer
            val w = streamWidthPx
            val h = streamHeightPx
            Bg.run("buick-t38-backdrop-recover") {
                val bg = runCatching { WallpaperStore.aspectFillCanvas(ctx, w, h) }.getOrNull()
                if (bound != null && this.composer === bound) {
                    bound.safeBackgroundBitmap = bg
                    logSink?.invoke("BUICK T38: 背景补加载成功=${bg != null}")
                }
            }
        }
    }

    /** 竖屏车机（屏幕高>宽）：dock 改为底部横条。 */
    @Volatile
    var dockAtBottom: Boolean = false
        private set

    /** dock 横条高度（竖屏；TouchRouter 按 y 分流）。 */
    @Volatile
    var dockHeightPx: Int = 0
        private set

    /** 应用区高度（竖屏；y < appHeightPx 属于应用屏）。 */
    @Volatile
    var appHeightPx: Int = 0
        private set

    /**
     * 应用屏超采样倍率（超采样应用屏的渲染倍率；1=未创建超采样屏）。
     * 触摸坐标按当前**活动应用屏**的倍率换算（见 [activeAppScale]）。
     */
    @Volatile
    var hiScale: Float = 1f
        private set

    /** 超采样应用屏（横屏车机时存在；竖屏车机为 -1，全部走原生）。 */
    @Volatile
    var appHiDisplayId: Int = -1
        private set

    /** 主区桌面（GridActivity）所在屏：横屏=超采样屏（保持既有观感），竖屏=原生屏。 */
    @Volatile
    var gridDisplayId: Int = -1
        private set

    /** 视频流画布尺寸（桌面壁纸切片的 aspectFill 映射基准）。 */
    @Volatile
    var streamWidthPx: Int = 0
        private set

    @Volatile
    var streamHeightPx: Int = 0
        private set

    // ---- 地图屏（仪表盘分屏）：地图应用专属屏，分屏=tile 尺寸，全屏=应用区尺寸 ----

    /** 地图屏 displayId（横屏车机且受信屏模式创建；-1 = 无）。 */
    @Volatile
    var mapDisplayId: Int = -1
        private set

    /** 仪表盘↔桌面滑动进度（0=tile 原位，1=完全滑出）：滑动期间抑制 tile 事件注入。 */
    @Volatile
    var tileSlideFraction: Float = 0f
        private set

    /** 由 GridActivity 随 pager 滑动驱动 tile 视觉位移。 */
    fun setTileSlide(fraction: Float) {
        tileSlideFraction = fraction
        composer?.tileSlideFraction = fraction
    }

    /** 「显示」设置实时切换目标帧率（合成器未创建时静默——attach 时会从偏好读取）。 */
    fun setStreamFps(fps: Int) {
        composer?.targetFps = fps
    }

    /** 地图屏 tile 尺寸（分屏形态的实际显示尺寸；与 DualDisplayComposer 的 SPLIT 绘制矩形一致）。 */
    @Volatile
    var mapTileWidth: Int = 0
        private set

    @Volatile
    var mapTileHeight: Int = 0
        private set

    /** T36: top/bottom margins of the *dashboard map tile* in stream pixels. */
    @Volatile
    var mapTileTopPx: Int = CARD_MARGIN_PX
        private set

    @Volatile
    var mapTileBottomPx: Int = CARD_MARGIN_PX
        private set

    /**
     * 仪表盘分屏把手中心（流像素，顶部原点；横屏=x、竖屏=y）。<0 = 未 attach。
     * 拖动中由 [previewDashSplit] 连续预览，松手 [commitDashSplit] 落定并派生
     * [mapTileWidth]/[mapTileHeight]。几何推导全部经 [dashSplitGeom] 纯函数。
     */
    @Volatile
    var dashSplitPos: Float = -1f
        private set

    /** 当前生效的分屏比例（attach 从偏好恢复，commit 写回）。 */
    @Volatile
    private var dashSplitFraction = DASH_SPLIT_DEFAULT_FRACTION

    @Volatile
    var dashSplitFixed: Boolean = false
        private set

    /** 应用区尺寸（全屏形态的地图屏目标尺寸）。 */
    @Volatile
    var appAreaWidth: Int = 0
        private set

    @Volatile
    var appAreaHeight: Int = 0
        private set

    @Volatile
    var mapFullscreen: Boolean = false
        private set

    /** Only the Dashboard's windowed map can opt into true edge-to-edge output. */
    @Volatile
    var windowMapExpanded: Boolean = false
        private set

    /** A successful third-party launch owns the app display until Home/Desktop/Map. */
    @Volatile
    var standaloneAppVisible: Boolean = false
        private set

    @Volatile
    var windowAppExpanded: Boolean = false
        private set

    @Volatile
    private var windowToggleBounds: WindowButtonBounds? = null

    private var windowToggleRange: WindowButtonRange? = null
    private var windowTogglePosition = 0f to 1f

    fun windowToggleVisible(): Boolean = windowToggleBounds != null

    fun windowToggleHit(x: Float, y: Float): Boolean = windowToggleBounds?.contains(x, y) == true

    fun windowToggleDragSlop(): Float =
        ((windowToggleBounds?.let { it.right - it.left } ?: 48f) * .15f).coerceAtLeast(8f)

    @Synchronized
    fun moveWindowToggle(dx: Float, dy: Float) {
        val bounds = windowToggleBounds ?: return
        val range = windowToggleRange ?: return
        val position = range.position(bounds.left + dx, bounds.top + dy)
        val next = range.at(position.first, position.second)
        val gl = composer ?: return
        val card = gl.toggleOverlayCard ?: return
        windowTogglePosition = position
        windowToggleBounds = next
        gl.toggleOverlayCard = OverlayCard(card.bitmap, next.left, next.top, next.right, next.bottom)
    }

    @Synchronized
    fun saveWindowTogglePosition() {
        appContextRef?.getSharedPreferences("window_toggle", Context.MODE_PRIVATE)?.edit()
            ?.putFloat("x", windowTogglePosition.first)
            ?.putFloat("y", windowTogglePosition.second)
            ?.apply()
    }

    /** 地图屏当前逻辑尺寸（resize 幂等基线；0 = 未创建/已释放）。 */
    @Volatile
    private var mapDisplayW = 0

    @Volatile
    private var mapDisplayH = 0

    /** 原生应用屏逻辑尺寸（letterbox 黑边换算的屏尺寸事实源；创建后不变）。 */
    @Volatile
    private var appDisplayW = 0

    @Volatile
    private var appDisplayH = 0

    @Volatile private var nativeAutoDpi = 0
    @Volatile private var nativeAppliedDpi = 0
    @Volatile private var pinnedAppliedDpi = MAP_DISPLAY_DPI
    private val appDpiLock = Any()

    /** Only resize the session-owned native app display, never the physical display or map. */
    private fun applyNativeAppDpi(requested: Int): Boolean = synchronized(appDpiLock) {
        val id = appDisplayId
        val owner = composer ?: return@synchronized false
        if (!sessionAttached || id <= 0 || appDisplayW <= 0 || appDisplayH <= 0 || nativeAutoDpi <= 0) return@synchronized false
        val dpi = if (requested == DisplayPrefs.DPI_AUTO) nativeAutoDpi else requested
        if (dpi == nativeAppliedDpi) return@synchronized true
        val applied = runCatching {
            if (displaysViaService) CarInputClient.service?.resizeDisplay(id, appDisplayW, appDisplayH, dpi) == true
            else appDisplay?.let { it.resize(appDisplayW, appDisplayH, dpi); true } ?: false
        }.getOrDefault(false)
        if (!sessionAttached || composer !== owner || appDisplayId != id) return@synchronized false
        if (applied) nativeAppliedDpi = dpi
        logSink?.invoke("APP_DPI: display=$id requested=$requested dpi=$dpi applied=$applied")
        applied
    }

    /** 超采样应用屏逻辑尺寸（同上）。 */
    @Volatile
    private var appHiDisplayW = 0

    @Volatile
    private var appHiDisplayH = 0

    /** 地图屏密度（创建时固定 200dpi，resize 不变——逻辑尺寸随像素缩放）。 */
    private const val MAP_DISPLAY_DPI = 200

    /** 仪表盘（分屏）模式是否激活。 */
    @Volatile
    var dashboardMode: Boolean = false
        private set

    /** 仪表盘模式变化监听（GridActivity 切换布局）。 */
    private val dashboardListeners = java.util.concurrent.CopyOnWriteArrayList<(Boolean) -> Unit>()

    fun addDashboardListener(listener: (Boolean) -> Unit) {
        dashboardListeners.add(listener)
    }

    fun removeDashboardListener(listener: (Boolean) -> Unit) {
        dashboardListeners.remove(listener)
    }

    private fun notifyDashboard() {
        dashboardListeners.forEach { runCatching { it(dashboardMode) } }
    }

    /** 地图 tile 布局变化监听（隐藏/分屏/全屏）。 */
    private val mapLayoutListeners = java.util.concurrent.CopyOnWriteArrayList<(Boolean) -> Unit>()

    fun addMapLayoutListener(listener: (Boolean) -> Unit) {
        mapLayoutListeners.add(listener)
    }

    fun removeMapLayoutListener(listener: (Boolean) -> Unit) {
        mapLayoutListeners.remove(listener)
    }

    private fun notifyMapLayout() {
        mapLayoutListeners.forEach { runCatching { it(mapFullscreen) } }
    }

    /** 地图应用白名单（优先序：车机版高德 → 手机高德 → 百度 → 腾讯）。 */
    val MAP_PACKAGES_PRIORITY =
        listOf(
            "com.autonavi.amapauto",
            "com.autonavi.minimap",
            "com.baidu.BaiduMap",
            "com.tencent.map",
        )

    @Volatile
    private var sessionDefaultMap: ComponentName? = null

    fun isMapPackage(packageName: String): Boolean =
        packageName in MAP_PACKAGES_PRIORITY || packageName == sessionDefaultMap?.packageName

    /**
     * 已安装的默认地图（用户显式设置优先——DefaultMapPrefs；否则按优先序取
     * 第一个已安装者；null = 无任何地图应用）。
     *
     * ⚠️ 本函数**只是**对 [DefaultMapPrefs.resolve] 的转调，而后者不得反过来调用
     * 本函数（会无限递归 → StackOverflowError）。优先序扫描已在 resolve 内部就地
     * 实现，正确性由它负责；此处保留仅为对外 API 语义（VirtualLauncher 是调用方
     * 的主要入口）。2026-10-18 定谳。
     */
    fun defaultMapComponent(context: Context): ComponentName? =
        if (sessionAttached) sessionDefaultMap else DefaultMapPrefs.resolve(context)

    /**
     * 桌面所在屏相对视频流的渲染倍率（原生屏=1，超采样屏=hiScale）。
     * 桌面内绘制「全流画布壁纸切片」时的尺寸/偏移换算用。
     */
    fun gridScale(): Float = if (gridDisplayId >= 0 && gridDisplayId == appHiDisplayId) hiScale else 1f

    private var dockDisplay: VirtualDisplay? = null
    private var appDisplay: VirtualDisplay? = null
    private var appHiDisplay: VirtualDisplay? = null

    /** 回退形态的地图屏句柄（受信形态经 shell 创建，无本进程句柄）。 */
    private var mapDisplay: VirtualDisplay? = null
    private var composer: DualDisplayComposer? = null
    // Dedicated, session-owned dashboard screen. No task removal/reparent on the phone.
    @Volatile var pinnedDisplayId = -1
        private set
    @Volatile var pinnedComponent: ComponentName? = null
        private set
    @Volatile var pinnedCardActive = false
        private set
    @Volatile var pinnedFullscreen = false
        private set
    @Volatile private var pinnedW = 0
    @Volatile private var pinnedH = 0
    private var pinnedDisplay: VirtualDisplay? = null
    @Volatile private var pinnedAttempted = false
    private val pinnedLock = Any()
    private val pinnedListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    fun addPinnedCardListener(listener: () -> Unit) { pinnedListeners.add(listener) }
    fun removePinnedCardListener(listener: () -> Unit) { pinnedListeners.remove(listener) }
    private fun setPinnedActive(active: Boolean) {
        val changed = pinnedCardActive != active
        pinnedCardActive = active
        composer?.pinnedCardVisible = active
        if (changed) pinnedListeners.forEach { runCatching { it() } }
    }
    private fun pinnedCardRightInsetPx(): Int = safeViewport?.let {
        (streamWidthPx - it.left - it.width).coerceAtLeast(0)
    } ?: 0

    private fun currentPinnedRect(): PinnedRect? = pinnedCardRect(
        dockAtBottom, appAreaWidth, appAreaHeight, dockWidthPx,
        dashSplitPos, mapTileTopPx, mapTileBottomPx, pinnedCardRightInsetPx(),
    )
    private fun pinnedFullRect(): PinnedRect =
        PinnedRect(if (dockAtBottom) 0 else dockWidthPx, 0,
            if (dockAtBottom) appAreaWidth else dockWidthPx + appAreaWidth, appAreaHeight)

    fun pinnedTouchCoordinates(x: Int, y: Int, clamp: Boolean = false): Pair<Int, Int>? {
        if (!pinnedCardActive || pinnedDisplayId < 0) return null
        if (!pinnedFullscreen && (!dashboardMode || mapFullscreen || tileSlideFraction > 0.01f)) return null
        val rect = if (pinnedFullscreen) pinnedFullRect() else currentPinnedRect() ?: return null
        return rect.point(x, y, pinnedW, pinnedH, clamp)
    }

    private fun resizePinnedDisplay(fullscreen: Boolean) {
        val id = pinnedDisplayId
        val owner = composer ?: return
        if (id < 0 || !sessionAttached || fullscreen != pinnedFullscreen) return
        val rect = if (fullscreen) pinnedFullRect() else currentPinnedRect() ?: return
        if (rect.width <= 0 || rect.height <= 0 || (rect.width == pinnedW && rect.height == pinnedH)) return
        runCatching {
            val applied = if (displaysViaService) CarInputClient.service?.resizeDisplay(id, rect.width, rect.height, pinnedAppliedDpi) == true
                else pinnedDisplay?.let { it.resize(rect.width, rect.height, pinnedAppliedDpi); true } ?: false
            if (applied && sessionAttached && composer === owner && pinnedDisplayId == id) {
                pinnedW = rect.width
                pinnedH = rect.height
                owner.resizePinnedInput(pinnedW, pinnedH)
            }
        }
    }

    /** Verify the actual target display before covering the generic music card. */
    private fun ensurePinnedTask(userRequested: Boolean = false): Boolean = synchronized(pinnedLock) {
        val component = pinnedComponent ?: return@synchronized false
        val id = pinnedDisplayId
        val owner = composer ?: return@synchronized false
        fun current() = sessionAttached && id >= 0 && pinnedDisplayId == id && composer === owner
        if (!current()) return@synchronized false
        if (pinnedAttempted && !userRequested) return@synchronized pinnedCardActive
        pinnedAttempted = true
        AppOrientationCompat.awaitPending()
        if (!current()) return@synchronized false
        val flat = component.flattenToString()
        if (!flat.matches(Regex("[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+"))) return@synchronized false
        val snapshot = Shell.exec("dumpsys activity activities", timeoutMs = 4000).output
        val ucar = tryGenericUcarOnDisplay(component, id)
        if (!current()) return@synchronized false
        if (ucar == false) {
            setPinnedActive(false)
            return@synchronized false
        }
        val active = MapLaunchResolver.activePage(snapshot, id, component.packageName) != null
        if (ucar == null && !active) {
            val reuse = MapLaunchResolver.taskStates(snapshot, "", id, component.packageName).isNotEmpty()
            val flags = CarTaskLaunchFlags.shellFlags(newCarTask = !reuse)
            if (!current()) return@synchronized false
            val result = Shell.exec("am start -W -n '$flat' --display $id --windowingMode 1 -f $flags", timeoutMs = 8000)
            if (!MapLaunchResolver.commandAccepted(result.ok, result.output)) {
                if (current()) setPinnedActive(false)
                return@synchronized false
            }
        }
        val deadline = SystemClock.uptimeMillis() + 2500L
        while (current()) {
            val dump = Shell.exec("dumpsys activity activities", timeoutMs = 4000).output
            if (!current()) return@synchronized false
            if (MapLaunchResolver.activePage(dump, id, component.packageName) != null && owner.pinnedFrameReady()) {
                setPinnedActive(true)
                logSink?.invoke("PINNED: verified target display and frame")
                return@synchronized true
            }
            if (SystemClock.uptimeMillis() >= deadline) break
            Thread.sleep(150)
        }
        if (current()) {
            setPinnedActive(false)
            logSink?.invoke("PINNED: unavailable on target display; music fallback")
        }
        false
    }

    private fun leavePinnedFullscreen() {
        if (!pinnedFullscreen) return
        pinnedFullscreen = false
        composer?.setTileLayout(DualDisplayComposer.TileLayout.HIDDEN)
        val owner = composer
        Bg.run("pinned-resize-card") {
            if (owner != null && composer === owner && !pinnedFullscreen) resizePinnedDisplay(false)
        }
    }

    private fun openPinnedFullscreen(): Boolean {
        if (!ensurePinnedTask(userRequested = true)) return false
        if (mapFullscreen) setMapFullscreen(false)
        resetStandaloneFit()
        standaloneAppVisible = false
        windowAppExpanded = false
        windowMapExpanded = false
        composer?.appCoversCanvas = false
        composer?.mapCoversCanvas = false
        pinnedFullscreen = true
        dashboardMode = false
        resizePinnedDisplay(true)
        composer?.setTileLayout(DualDisplayComposer.TileLayout.PINNED_FULLSCREEN)
        notifyDashboard()
        refreshWindowToggle()
        return true
    }

    /** Read-only watch: if an app leaves the car screen, show music rather than kill its phone task. */
    private fun checkPinnedTask() {
        if (!pinnedCardActive || pinnedDisplayId < 0) return
        val id = pinnedDisplayId
        val owner = composer ?: return
        val pkg = pinnedComponent?.packageName ?: return
        val result = Shell.exec("dumpsys activity activities", timeoutMs = 4000)
        if (!result.ok || !MapLaunchResolver.hasDisplay(result.output, id)) return
        if (!sessionAttached || composer !== owner || pinnedDisplayId != id) return
        // A visible/resumed internal page is enough; unknown snapshots do not trigger a restart.
        val active = MapLaunchResolver.activePage(result.output, id, pkg) != null
        val states = MapLaunchResolver.taskStates(result.output, "", id, pkg)
        if (!active && states.none { it.visible == true }) {
            setPinnedActive(false)
            if (pinnedFullscreen) {
                leavePinnedFullscreen()
                showDashboard()
            }
        }
    }

    /** 当前活动应用屏 ID（TouchRouter 注入目标）。 */
    fun activeAppDisplayId(): Int = when {
        pinnedFullscreen && pinnedDisplayId >= 0 -> pinnedDisplayId
        composer?.isActiveAppHi() == true && appHiDisplayId >= 0 -> appHiDisplayId
        else -> appDisplayId
    }

    /** 当前活动应用屏的坐标倍率（超采样屏=hiScale，原生屏=1）。 */
    fun activeAppScale(): Float = if (!pinnedFullscreen && composer?.isActiveAppHi() == true && appHiDisplayId >= 0) hiScale else 1f

    /** 应用区在输出画面中的矩形（顶部原点）——叠加卡片定位用。 */
    fun appAreaRect(): RectF? {
        if (streamWidthPx <= 0 || streamHeightPx <= 0) return null
        return if (dockAtBottom) {
            RectF(0f, 0f, streamWidthPx.toFloat(), appHeightPx.toFloat())
        } else {
            RectF(dockWidthPx.toFloat(), 0f, streamWidthPx.toFloat(), streamHeightPx.toFloat())
        }
    }

    /** 画布 UI 密度**缩放**（dpi/160；与 dock 屏同一基准：420dpi @ 540 短边）。 */
    fun uiDensity(): Float = ((420f * minOf(streamWidthPx, streamHeightPx) / 540f).coerceIn(120f, 1680f)) / 160f

    /** 指定虚拟屏的逻辑像素尺寸（letterbox 探测缺 mMaxBounds 时的兜底事实源）。 */
    fun hintDisplaySize(displayId: Int): Pair<Int, Int>? =
        when (displayId) {
            appDisplayId -> if (appDisplayW > 0) appDisplayW to appDisplayH else null
            appHiDisplayId -> if (appHiDisplayW > 0) appHiDisplayW to appHiDisplayH else null
            mapDisplayId -> if (mapDisplayW > 0) mapDisplayW to mapDisplayH else null
            pinnedDisplayId -> if (pinnedW > 0) pinnedW to pinnedH else null
            else -> null
        }

    /** 挂/摘合成器上的叠加卡片。 */
    fun setOverlayCard(card: OverlayCard?) {
        composer?.overlayCard = card
    }

    /** The same screen-space button supports map tiles and standalone third-party apps. */
    @Synchronized
    private fun refreshWindowToggle() {
        val mapWindow = sessionAttached && mapDisplayId >= 0 &&
            (windowMapExpanded || (dashboardMode && !mapFullscreen))
        val appWindow = sessionAttached && standaloneAppVisible &&
            !dashboardMode && !mapFullscreen
        val range = when {
            mapWindow -> WindowFullscreenToggle.range(
                streamWidthPx, streamHeightPx, dockWidthPx, dockAtBottom,
                mapTileWidth, mapTileHeight, mapTileTopPx, mapTileBottomPx,
                windowMapExpanded,
            )
            appWindow -> {
                val fit = standaloneFit
                val left = fit?.left ?: if (dockAtBottom) 0 else dockWidthPx
                val top = fit?.top ?: 0
                val width = fit?.width ?: appAreaWidth
                val height = fit?.height ?: appAreaHeight
                WindowFullscreenToggle.appRange(
                    streamWidthPx, streamHeightPx, left, top, width, height,
                    windowAppExpanded,
                )
            }
            else -> null
        }
        windowToggleRange = range
        val bounds = range?.at(windowTogglePosition.first, windowTogglePosition.second)
        windowToggleBounds = bounds
        composer?.toggleOverlayCard = bounds?.let {
            WindowFullscreenToggle.paint(it, windowMapExpanded || windowAppExpanded)
        }
    }

    /** Called only after the gesture is consumed, never forwarded to the third-party app. */
    fun toggleWindowFullscreen() {
        if (standaloneAppVisible && !dashboardMode && !mapFullscreen) {
            windowAppExpanded = !windowAppExpanded
            composer?.appCoversCanvas = windowAppExpanded
            refreshWindowToggle()
            logSink?.invoke("LAUNCHER: 普通应用 ${if (windowAppExpanded) "整屏覆盖" else "恢复窗口"}")
        } else {
            toggleWindowMapFullscreen()
        }
    }

    /** Keep the existing map task and virtual displays; only change presentation geometry. */
    fun toggleWindowMapFullscreen() {
        if (!sessionAttached || mapDisplayId < 0 ||
            !(windowMapExpanded || (dashboardMode && !mapFullscreen))) return
        val expand = !windowMapExpanded
        windowMapExpanded = expand
        if (expand) {
            setMapFullscreen(true)
            // Edge-to-edge must not inherit a standalone app's safety-area inset.
            resetStandaloneFit()
            composer?.mapCoversCanvas = true
        } else {
            composer?.mapCoversCanvas = false
            setMapFullscreen(false)
        }
        refreshWindowToggle()
        logSink?.invoke("LAUNCHER: 窗口地图 ${if (expand) "整屏覆盖" else "恢复窗口"}")
    }

    /** 会话上下文（letterbox 重启后复探要用；未 attach 时为 null）。 */
    fun appContext(): Context? = appContextRef

    /**
     * 挂载：建 GL 合成器 → 就绪回调里建两块虚拟屏 → 拉起 Dock/Grid。
     * [encoderSurface] 为编码器输入 Surface；返回是否全部成功。
     */
    @SuppressLint("WrongConstant")
    fun attach(
        context: Context,
        encoderSurface: Surface,
        totalWidth: Int,
        totalHeight: Int,
        densityDpi: Int,
        log: (String) -> Unit,
        viewport: BuickViewport? = null,
    ): Boolean {
        CriticalEventTrail.mark(context, "LAUNCHER_ATTACH_ENTER")
        detach()
        CriticalEventTrail.mark(context, "LAUNCHER_DETACH_RETURNED")
        val togglePrefs = context.getSharedPreferences("window_toggle", Context.MODE_PRIVATE)
        windowTogglePosition = togglePrefs.getFloat("x", 0f).coerceIn(0f, 1f) to
            togglePrefs.getFloat("y", 1f).coerceIn(0f, 1f)
        amapCarPage = DefaultMapPrefs.amapCarPage(context)
        sessionDefaultMap = DefaultMapPrefs.resolve(context)
        pinnedComponent = runCatching { DashCardPrefs.resolve(context) }.getOrNull()
        pinnedAttempted = false
        amapAttempted = false
        // T34: keep the full video canvas. Only Buick landscape home controls
        // move inside the reported safe rectangle; never squash H.264 pixels.
        safeViewport = viewport?.takeIf { totalWidth > totalHeight }
        resetStandaloneFit()
        lastFullscreenMapPackage = null
        // 新会话：「本次会话不再提示」等用户级决定作废
        LetterboxHintController.resetSession()
        val density = densityDpi / 160f
        // dock 栏宽度缩放（「显示」面板 50%–100%，下次连接起效）：厚度像素与 dock 屏
        // 密度**同乘**比例——内容 dp 布局不变、渲染进更少像素，整条 dock（图标/时钟/
        // 文字）等比变窄；只缩厚度不缩密度会让内容溢出或留白。下限 80px 同乘缩放防
        // 极端画布下压没。密度下限 120 防 ROM 拒绝异常密度。
        val dockScale = DockPrefs.widthPercent(context) / 100f
        val thicknessPx =
            (DOCK_WIDTH_DP * density * dockScale)
                .toInt()
                .coerceAtLeast((80 * dockScale).toInt().coerceAtLeast(1))
        val dockDensityDpi = (densityDpi * dockScale).toInt().coerceAtLeast(120)
        // 车机方向决定 dock 位置：横屏 → 左侧竖条；竖屏 → 底部横条（2026-10-11 用户要求）
        dockAtBottom = totalHeight > totalWidth
        streamWidthPx = totalWidth
        streamHeightPx = totalHeight
        val appWidth: Int
        if (dockAtBottom) {
            dockWidthPx = totalWidth
            dockHeightPx = thicknessPx
            appHeightPx = (totalHeight - thicknessPx).coerceAtLeast(200)
            appWidth = totalWidth
        } else {
            // The left unsafe wallpaper band is part of the dock virtual display.
            // DockActivity moves only its controls to the right of this band.
            val safeLeft = safeViewport?.left ?: 0
            dockWidthPx = (thicknessPx + safeLeft).coerceAtMost(totalWidth - 400)
            dockHeightPx = totalHeight
            appHeightPx = totalHeight
            appWidth = totalWidth - dockWidthPx
        }
        appAreaWidth = appWidth
        appAreaHeight = appHeightPx
        // Keep the map tile below the real receiver's upper curved-screen safe
        // edge. T34 only moved GridActivity; the map is a separate GL layer.
        val tileMargins = io.github.shaonialife.cardeck.buick.BuickMapTileMargins.resolve(
            safeViewport, totalHeight, CARD_MARGIN_PX,
        )
        mapTileTopPx = if (dockAtBottom) CARD_MARGIN_PX else tileMargins.first
        mapTileBottomPx = if (dockAtBottom) CARD_MARGIN_PX else tileMargins.second
        // 竖屏应用屏密度：窗口逻辑宽度目标 ≈ 手机竖屏宽度（LETTERBOX_TARGET_DP）。
        // 错用 dock 的 densityDpi（随画布分辨率等比、非手机密度）会把窗口压到 ~206dp——文字观感大一倍
        // （2026-10-14 竖屏实测：应用与桌面字号明显偏大的根因）。
        val appPortraitDensity =
            (appWidth / LETTERBOX_TARGET_DP * 160f).toInt().coerceIn(160, 640)
        // 地图屏：按应用区全尺寸创建，分屏/全屏间动态 resize（见 resizeMapDisplay）。
        // tile 尺寸 = SPLIT 绘制矩形，边距统一用契约值 CARD_MARGIN_PX（勿再裸写数字）。
        // 分屏比例由用户拖动把手调整（持久化偏好）；几何推导集中在 [dashSplitGeom]
        // 纯函数（单测钉死四方一致性）。tile 主轴长（横=宽、竖=高）=比例×可用长度。
        dashSplitFixed = DefaultMapPrefs.fixedSplit(context)
        dashSplitFraction = if (dashSplitFixed) {
            clampDashSplitFraction(DefaultMapPrefs.fixedSplitPercent(context) / 100f)
        } else {
            context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                .getFloat(PREF_KEY_DASH_SPLIT, DASH_SPLIT_DEFAULT_FRACTION)
                .let(::clampDashSplitFraction)
        }
        if (dockAtBottom) {
            val geom = dashSplitGeom(appHeightPx, dashSplitFraction)
            mapTileWidth = appWidth - CARD_MARGIN_PX * 2
            mapTileHeight = geom.tileLen
            dashSplitPos = geom.splitCenter
        } else {
            val geom = dashSplitGeom(appWidth, dashSplitFraction)
            mapTileWidth = geom.tileLen
            mapTileHeight = (appHeightPx - mapTileTopPx - mapTileBottomPx).coerceAtLeast(160)
            // 横屏应用区从 dock 右缘起（竖屏 x 原点即流原点，无偏移）
            dashSplitPos = geom.splitCenter + dockWidthPx
        }
        // 横屏应用屏的密度选择（2026-10-11 实测标定）：
        // 竖屏锁定应用（如头条）在横屏屏上被系统 letterbox 成窄条窗口，窗口逻辑宽度
        // = 屏高px/letterbox宽高比，再由屏幕密度换算 dp。密度偏高 → 窗口只有 ~343dp，
        // 应用呈现「大字大搜索框」的窄屏布局；密度 ~200 → 窗口 ~411dp ≈ 手机宽度，
        // 应用呈现紧凑手机布局（截图验证）。目标：letterbox 窗口 ≈ LETTERBOX_TARGET_DP。
        val landscapeApp = appWidth > appHeightPx && !dockAtBottom
        // 超采样：部分应用（头条实测）按「手机状态栏物理像素」预留顶部区域
        // （28dp@560dpi=98px 原始像素，与显示密度无关），在 540px 高的流里占 18%、
        // 手机上仅 3.5%——无法去除（应用内部绘制），只能靠「渲染更多像素再缩回」
        // 把固定像素的占比压小。×2：98px→49px（9%）；超采样高度上限 1620px。
        val appScaleFactor =
            if (landscapeApp) {
                minOf(APP_SUPERSAMPLE, SUPERSAMPLE_MAX_HEIGHT.toFloat() / appHeightPx)
            } else {
                1f
            }
        val appHiWidth = (appWidth * appScaleFactor).toInt()
        val appHiHeight = (appHeightPx * appScaleFactor).toInt()
        this.hiScale = appScaleFactor
        val appHiDensity =
            if (landscapeApp) {
                val letterboxWindowPx = appHiHeight / LETTERBOX_ASPECT_RATIO
                (letterboxWindowPx / LETTERBOX_TARGET_DP * 160f).toInt().coerceIn(180, 640)
            } else {
                appPortraitDensity
            }
        // 原生应用屏密度：与超采样屏保持**相同逻辑尺寸**（应用布局不受所在屏影响，
        // 超采样只是渲染分辨率差异）。横屏：原生 1034×540 @~200dpi = 827×432dp，
        // 与超采样屏（1551×810 @301dpi）的 824×431dp 等值；竖屏车机：直接用流密度。
        val appNativeDensity =
            if (landscapeApp) {
                val hiLogicalHeightDp = appHiHeight * 160f / appHiDensity
                (appHeightPx * 160f / hiLogicalHeightDp).toInt().coerceIn(160, 640)
            } else {
                appPortraitDensity
            }

        nativeAutoDpi = appNativeDensity
        nativeAppliedDpi = appNativeDensity
        val pinned = pinnedComponent
        val pinnedOverride = if (pinned != null && !isMapPackage(pinned.packageName)) {
            DisplayPrefs.preferredDpi(context, pinned.packageName, MapLaunchResolver.carCandidates(context, pinned).isNotEmpty())
        } else DisplayPrefs.DPI_AUTO
        pinnedAppliedDpi = if (pinnedOverride == DisplayPrefs.DPI_AUTO) MAP_DISPLAY_DPI else pinnedOverride

        // 等待 Shizuku UserService 绑定（受信虚拟屏需要 shell 权限创建）
        val svc =
            if (ShizukuGate.state(context) == ShizukuGate.State.READY) {
                CarInputClient.awaitReady(context, timeoutMs = 2_500L)
            } else {
                CarInputClient.service
            }
        val useTrusted = svc != null
        log("LAUNCHER: 虚拟屏模式=${if (useTrusted) "受信屏(shell)" else "应用屏(回退)"}")

        val pinnedGeom = currentPinnedRect().takeIf { pinnedComponent != null }
        val composer = DualDisplayComposer(encoderSurface, totalWidth, totalHeight, dockAtBottom)
        // Wallpaper and decoded video always render at 1:1 native stream size.
        composer.mapTileTopPx = mapTileTopPx
        composer.mapTileBottomPx = mapTileBottomPx
        composer.pinnedCardRightInsetPx = pinnedCardRightInsetPx()
        composer.targetFps =
            DisplayPrefs
                .fps(context)
        this.composer = composer
        val displaysCreated = arrayOf(false)
        composer.onSurfacesReady = { dockSurface, appSurface, appHiSurface, mapSurface ->
            CriticalEventTrail.mark(context, "DISPLAY_SURFACES_READY")
            // 优先：Shizuku shell 创建受信虚拟屏（VIRTUAL_DISPLAY_FLAG_TRUSTED）——
            // 允许第三方应用的新任务落在该屏；解决「应用内跳转的任务被重定向到手机主屏」。
            var viaService = false
            if (useTrusted) {
                runCatching {
                    // 残留清理：进程重启/上轮会话遗留的同名虚拟屏不释放会一直占位
                    // （新宽度/新 surface 不生效——2026-10-11 dock 改宽后视觉无变化的根因）
                    val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                    dm.displays
                        .filter { CarPlayDisplayScope.owns(it.name, context.packageName) }
                        .forEach { stale ->
                            runCatching { svc!!.releaseDisplay(stale.displayId) }
                                .onSuccess { log("LAUNCHER: 已释放残留虚拟屏 ${stale.name}#${stale.displayId}") }
                        }
                    Thread.sleep(150) // 等系统完成注销
                    // dock 屏不声明受信：只承载自有 DockActivity，杜绝第三方任务逃逸上来
                    CriticalEventTrail.mark(context, "CREATE_DOCK_BEGIN")
                    val dockId =
                        svc!!.createDisplay(
                            CarPlayDisplayScope.name("CarPlayDock", context.packageName),
                            dockWidthPx,
                            dockHeightPx,
                            dockDensityDpi,
                            dockSurface,
                            false,
                        )
                    CriticalEventTrail.mark(context, if (dockId >= 0) "CREATE_DOCK_OK" else "CREATE_DOCK_FAILED")
                    CriticalEventTrail.mark(context, "CREATE_APP_BEGIN")
                    val appId =
                        svc!!.createDisplay(
                            CarPlayDisplayScope.name("CarPlayApp", context.packageName),
                            appWidth,
                            appHeightPx,
                            appNativeDensity,
                            appSurface,
                            true,
                        )
                    CriticalEventTrail.mark(context, if (appId >= 0) "CREATE_APP_OK" else "CREATE_APP_FAILED")
                    // 超采样屏（竖屏车机无、应用侧回退时也无）
                    val appHiId =
                        if (appHiSurface != null) {
                            svc!!.createDisplay(
                                CarPlayDisplayScope.name("CarPlayAppHi", context.packageName),
                                appHiWidth,
                                appHiHeight,
                                appHiDensity,
                                appHiSurface,
                                true,
                            )
                        } else {
                            -1
                        }
                    // 地图屏（横竖屏都创建；按应用区全尺寸创建，分屏/全屏间动态 resize）
                    val mapId =
                        if (mapSurface != null) {
                            svc!!.createDisplay(
                                CarPlayDisplayScope.name("CarPlayMap", context.packageName),
                                appWidth,
                                appHeightPx,
                                200,
                                mapSurface,
                                true,
                            )
                        } else {
                            -1
                        }
                    if (dockId >= 0 && appId >= 0) {
                        dockDisplayId = dockId
                        appDisplayId = appId
                        appDisplayW = appWidth
                        appDisplayH = appHeightPx
                        if (appHiId >= 0) {
                            appHiDisplayId = appHiId
                            appHiDisplayW = appHiWidth
                            appHiDisplayH = appHiHeight
                        } else if (appHiSurface != null) {
                            log("LAUNCHER: 超采样屏创建失败——本次会话全部走原生屏")
                        }
                        if (mapId >= 0) {
                            mapDisplayId = mapId
                            // 创建尺寸=应用区全尺寸（resizeMapDisplay 的幂等基线）
                            mapDisplayW = appWidth
                            mapDisplayH = appHeightPx
                        } else if (mapSurface != null) {
                            log("LAUNCHER: 地图屏创建失败——仪表盘无地图 tile")
                        }
                        viaService = true
                        CriticalEventTrail.mark(context, "TRUSTED_DISPLAYS_READY")
                    } else {
                        // 逐屏留痕：EMUI 等 ROM 对 shell 侧 createVirtualDisplay 是**静默
                        // 返回 null**（不抛异常）——整体回退时不打这条，日志里只剩
                        // 「回退」两个字，无法判断是哪块屏被拒（华为 Mate30Pro/EMUI12
                        // 2026-10-20 实测定位）
                        if (dockId < 0) {
                            log("LAUNCHER: 受信屏 CarPlayDock 创建失败（createVirtualDisplay 返回 null——ROM 限制 shell 侧虚拟屏？）")
                        }
                        if (appId < 0) {
                            log("LAUNCHER: 受信屏 CarPlayApp 创建失败（同上）")
                        }
                        // 半成功：释放已建的
                        if (dockId >= 0) runCatching { svc!!.releaseDisplay(dockId) }
                        if (appId >= 0) runCatching { svc!!.releaseDisplay(appId) }
                        if (appHiId >= 0) runCatching { svc!!.releaseDisplay(appHiId) }
                        if (mapId >= 0) runCatching { svc!!.releaseDisplay(mapId) }
                    }
                }.onFailure { log("LAUNCHER: 受信屏创建异常 ${it.message}") }
            }
            if (viaService) {
                displaysViaService = true
                log(
                    "LAUNCHER: 三屏创建(受信) dock=$dockDisplayId(${dockWidthPx}px) " +
                        "app=$appDisplayId(${appWidth}x$appHeightPx @${appNativeDensity}dpi) " +
                        "appHi=$appHiDisplayId(${appHiWidth}x$appHiHeight @${appHiDensity}dpi scale=x$appScaleFactor)",
                )
                // 会话建立：为「强制应用横屏」名单内的应用逐个写入兼容覆盖
                // （会话结束/断开时由 SessionController 统一复原，见 retireSession/onEnded）。
                // 异步：6 个应用 × 2 次 am compat ≈1.6s，此前同步跑在虚拟屏 attach 里，
                // 直接推迟首帧（2026-10-18 实测）。
                AppOrientationCompat.applyAllAsync(context, log)
                // 音乐卡数据源前置：会话建立是「Shizuku 一定可用」的可靠时机，
                // 补一次通知使用权（幂等；已授权直接返回）。
                // 覆盖「App 启动时 Shizuku 未就绪、之后才就绪」的整条路径。
                Bg.run("notification-access-session") {
                    NotificationAccess.ensureGranted(context.applicationContext, log)
                }
                // 覆盖写入是异步的（probe 内部会 awaitPending 等它排空）；
                // 应用若已在运行且此前被当成竖窗恢复，这里就能发现并给出提示。
                LetterboxHintController.scheduleProbe(context, "会话建立")
            } else {
                // 回退：应用侧 PUBLIC 屏（应用内跳转任务会逃逸到手机主屏，尽量可用的降级形态）
                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                dockDisplay =
                    dm.createVirtualDisplay(
                        CarPlayDisplayScope.name("CarPlayDock", context.packageName),
                        dockWidthPx,
                        dockHeightPx,
                        dockDensityDpi,
                        dockSurface,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                            FLAG_DESTROY_CONTENT_ON_REMOVAL,
                        null,
                        null,
                    )
                appDisplay =
                    dm.createVirtualDisplay(
                        CarPlayDisplayScope.name("CarPlayApp", context.packageName),
                        appWidth,
                        appHeightPx,
                        appNativeDensity,
                        appSurface,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                            FLAG_DESTROY_CONTENT_ON_REMOVAL,
                        null,
                        null,
                    )
                if (appHiSurface != null) {
                    appHiDisplay =
                        dm.createVirtualDisplay(
                            CarPlayDisplayScope.name("CarPlayAppHi", context.packageName),
                            appHiWidth,
                            appHiHeight,
                            appHiDensity,
                            appHiSurface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                            FLAG_DESTROY_CONTENT_ON_REMOVAL,
                            null,
                            null,
                        )
                    appHiDisplayId = appHiDisplay?.display?.displayId ?: -1
                    appHiDisplayW = appHiWidth
                    appHiDisplayH = appHiHeight
                }
                // 地图屏同样建（应用侧 PUBLIC）：地图启动走 shell `am start --display`，
                // 不需要受信；resize 用应用侧公开 API（见 resizeMapDisplay）。
                // 回退形态曾完全不建地图屏——受信创建在 EMUI12 上静默失败后，仪表盘
                // 就永远没有地图 tile（2026-10-20 华为 Mate30Pro 实测）。
                if (mapSurface != null) {
                    mapDisplay =
                        dm.createVirtualDisplay(
                            CarPlayDisplayScope.name("CarPlayMap", context.packageName),
                            appWidth,
                            appHeightPx,
                            MAP_DISPLAY_DPI,
                            mapSurface,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                            FLAG_DESTROY_CONTENT_ON_REMOVAL,
                            null,
                            null,
                        )
                    val fallbackMapId = mapDisplay?.display?.displayId ?: -1
                    if (fallbackMapId >= 0) {
                        mapDisplayId = fallbackMapId
                        mapDisplayW = appWidth
                        mapDisplayH = appHeightPx
                    } else {
                        log("LAUNCHER: 地图屏（回退）创建失败——仪表盘无地图 tile")
                    }
                }
                dockDisplayId = dockDisplay?.display?.displayId ?: -1
                appDisplayId = appDisplay?.display?.displayId ?: -1
                appDisplayW = appWidth
                appDisplayH = appHeightPx
                log(
                    "LAUNCHER: 三屏创建(回退) dock=$dockDisplayId(${dockWidthPx}px) " +
                        "app=$appDisplayId(${appWidth}x$appHeightPx @${appNativeDensity}dpi) " +
                        "appHi=$appHiDisplayId(${appHiWidth}x$appHiHeight @${appHiDensity}dpi scale=x$appScaleFactor) " +
                        "map=$mapDisplayId(${mapDisplayW}x$mapDisplayH)——受信屏不可用，已回退应用侧 PUBLIC 屏",
                )
            }
            // Fourth input is optional and must not fail primary display setup.
            if (pinnedGeom != null) runCatching {
                val surface = composer.pinnedSurface() ?: return@runCatching
                val name = CarPlayDisplayScope.name("CarPlayPinned", context.packageName)
                val id = if (displaysViaService) {
                    svc?.createDisplay(name, pinnedGeom.width, pinnedGeom.height, pinnedAppliedDpi, surface, true) ?: -1
                } else {
                    val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                    pinnedDisplay = dm.createVirtualDisplay(name, pinnedGeom.width, pinnedGeom.height, pinnedAppliedDpi,
                        surface, DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or FLAG_DESTROY_CONTENT_ON_REMOVAL, null, null)
                    pinnedDisplay?.display?.displayId ?: -1
                }
                if (id >= 0) {
                    pinnedDisplayId = id
                    pinnedW = pinnedGeom.width
                    pinnedH = pinnedGeom.height
                }
            }.onFailure { log("PINNED: optional display creation failed; music fallback") }
            displaysCreated[0] = dockDisplayId >= 0 && appDisplayId >= 0
        }
        return try {
            // T38: T37's background task could complete late or fail silently.
            // Prepare the actual wallpaper before the GL consumer starts.
            // Cache makes the normal path cheap; this runs only at session attach.
            if (safeViewport != null) {
                val backdrop = runCatching {
                    WallpaperStore.aspectFillCanvas(context, totalWidth, totalHeight)
                }.onFailure {
                    log("BUICK T38: 安全区壁纸预加载异常：${it.javaClass.simpleName}")
                }.getOrNull()
                composer.safeBackgroundBitmap = backdrop
                log(
                    "BUICK T38: 安全区壁纸就绪=" + (backdrop != null) +
                        " bitmap=" + (backdrop?.let { "${it.width}x${it.height}" } ?: "none") +
                        " 视频尺寸=${totalWidth}x${totalHeight}",
                )
            }
            composer.start(
                dockWidthPx,
                dockHeightPx,
                appWidth,
                appHeightPx,
                if (landscapeApp) appHiWidth else 0,
                if (landscapeApp) appHiHeight else 0,
                appWidth,
                appHeightPx,
                pinnedGeom?.width ?: 0,
                pinnedGeom?.height ?: 0,
            )
            // 分屏把手位置推给合成器（覆盖默认中线公式；拖动时 previewDashSplit 持续更新）
            composer.setTileEdgeOverride(dashSplitPos - DASH_GAP_PX / 2f)
            if (!displaysCreated[0]) {
                log("LAUNCHER: 虚拟屏创建失败")
                detach()
                return false
            }
            // 应用屏方向策略：**忽略应用请求的方向**，虚拟屏保持创建时的形态。
            // 竖屏应用（头条等）在横屏车机上会请求 portrait，系统若照办会把整个
            // 虚拟屏旋转（dumpsys 里 rotation 0→3、逻辑尺寸 2251×1152→1152×2251），
            // 而合成器按整幅映射、触摸按未旋转坐标换算 —— 表现为「分辨率变了 +
            // 点击漂移、点不到目标」，退回桌面也仍是旋转态（2026-10-18 实测）。
            // 缩在 letterbox 里（见下方 aspectRatio）才是车机该有的形态。
            applyIgnoreOrientationRequest(appDisplayId, appHiDisplayId, mapDisplayId, pinnedDisplayId)
            // 放宽竖屏应用的 letterbox 窗口（默认窄条 → 手机宽度）；断开时还原（detach）
            Shell.exec("cmd window set-letterbox-style --aspectRatio $LETTERBOX_ASPECT_RATIO")
            log(
                "LAUNCHER: letterbox 宽高比=$LETTERBOX_ASPECT_RATIO " +
                    "appDensity=${appNativeDensity}dpi appHiDensity=${appHiDensity}dpi",
            )
            // Arm before launching the two car-only activities. A delayed am start
            // must reject itself when detach has invalidated this session.
            sessionAttached = true
            appContextRef = context.applicationContext
            // 连上默认进入仪表盘首页（地图分屏 + 音乐卡），避免首帧停在应用图标网格
            dashboardMode = true
            // 自启组件必须写成「applicationId/绝对类名」：`am -n` 只认带斜杠的规范，
            // 且相对类名按 applicationId 展开——.rd 调试包（applicationId 后缀）下
            // `pkg/.launcher.DockActivity` 会指向不存在的类、纯类名直接被拒
            // （Bad component name），两种写法都让 dock/grid 启动失败、车机黑屏
            // 0fps（2026-10-21 .rd 包实测）。绝对类名取自 Class 引用，随重构自动跟随。
            val selfPkg = context.packageName
            val dockOk = startOn(dockDisplayId, "$selfPkg/${DockActivity::class.java.name}")
            gridDisplayId = if (appHiDisplayId >= 0) appHiDisplayId else appDisplayId
            val gridOk = startOn(gridDisplayId, "$selfPkg/${GridActivity::class.java.name}")
            log("LAUNCHER: dock=$dockOk grid=$gridOk gridDisplay=$gridDisplayId")
            // 桌面在超采样屏时默认活动屏 = 超采样屏（启动即显示桌面）
            if (appHiDisplayId >= 0) composer.requestActiveApp(true)
            if (gridOk) {
                syncDashboard(true)
                notifyDashboard()
                log("LAUNCHER: 连上默认进入仪表盘首页（地图 tile + 音乐卡）")
            }
            startShizukuHealer()
            dockOk && gridOk
        } catch (error: IllegalStateException) {
            log("LAUNCHER: GL 合成器启动失败 - ${error.message}")
            detach()
            false
        }
    }

    /** 保持虚拟屏与桌面/应用任务存活，仅热切换（或暂停解绑）合成器输出编码 Surface。 */
    fun swapOutputSurface(encoderSurface: Surface?): Boolean =
        composer?.swapOutputSurface(encoderSurface) ?: false

    /** 受信屏标记：true 时虚拟屏由 shell UserService 持有，须经服务释放。 */
    @Volatile
    private var displaysViaService = false

    fun detach() {
        launchedAppTargets.clear()
        activeMapTaskPackage = null
        resetStandaloneFit()
        lastFullscreenMapPackage = null
        safeViewport = null
        mapTileTopPx = CARD_MARGIN_PX
        mapTileBottomPx = CARD_MARGIN_PX
        // E5 T41: Activity tasks still alive while displays are released can be
        // reparented by Android onto physical display 0. Finish tasks first.
        sessionAttached = false
        sessionDefaultMap = null
        pinnedFullscreen = false
        setPinnedActive(false)
        watchdogActive = false
        val settingsFinished = SettingsActivity.finishForSessionEnd()
        val gridFinished = GridActivity.finishForSessionEnd()
        val dockFinished = DockActivity.finishForSessionEnd()
        if (settingsFinished != null || gridFinished != null || dockFinished != null) {
            logSink?.invoke(
                "LAUNCHER T9: finish car-only activities BEFORE release: " +
                    "settings=${settingsFinished != null} grid=${gridFinished != null} dock=${dockFinished != null}",
            )
        }
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            // onDestroy runs on main: never block that same thread. Bounded wait
            // here prevents release/reparent while the task is being finished.
            val doneSettings = settingsFinished?.await(500, java.util.concurrent.TimeUnit.MILLISECONDS) ?: true
            val doneGrid = gridFinished?.await(800, java.util.concurrent.TimeUnit.MILLISECONDS) ?: true
            val doneDock = dockFinished?.await(800, java.util.concurrent.TimeUnit.MILLISECONDS) ?: true
            if (!doneSettings || !doneGrid || !doneDock) {
                logSink?.invoke("LAUNCHER T9: wait for car-only tasks timed out; proceeding to release")
            }
        }
        // 还原方向策略（false = 跟随应用请求，系统默认）。
        //
        // **必须异步且不读回**：detach 由 disconnect() 在 UI 线程触发，而这里的每一次
        // `Shell.exec` 都是 Shizuku newProcess + 进程等待（单条 100ms 量级、异常时可达
        // 数秒超时）。三块屏 × (set+get) = 6 次往返足以触发 ANR（2026-10-18 实测：
        // 手动断开后连续弹出「应用无响应」）。改为一次性投递到后台，不再读回——
        // 这里是**清理**路径，失败也只是残留一个方向策略，不影响会话正确性；
        // 建立路径（applyIgnoreOrientationRequest）才需要读回校验。
        //
        // 执行时机：投递后立即释放虚拟屏，但后台任务与释放是并发的——为保证命令
        // 命中的是**尚存活的 displayId**，这里先同步取好 id 字符串并在投递时即排队；
        // 若已被释放（id 失效）命令只会报错，不影响后续会话（下轮创建时会重新设置）。
        val orientationIds = intArrayOf(appDisplayId, appHiDisplayId, mapDisplayId, pinnedDisplayId).filter { it >= 0 }
        if (orientationIds.isNotEmpty()) {
            Bg.run("orientation-cleanup") {
                orientationIds.forEach { runCatching { setIgnoreOrientationRequest(it, false, verify = false) } }
            }
        }
        // T65: verify the *outcome* of display release, not only that a call
        // was attempted. Log car-display classes and booleans; never package
        // names, user task content or raw dumpsys output.
        val releaseContext = appContextRef
        val releasedDisplayIds = intArrayOf(dockDisplayId, appDisplayId, appHiDisplayId, mapDisplayId, pinnedDisplayId)
            .filter { it >= 0 }
        if (displaysViaService) {
            val svc = CarInputClient.service
            if (svc != null) {
                fun releaseOwned(label: String, id: Int) {
                    if (id < 0) return
                    runCatching { svc.releaseDisplay(id) }
                        .onSuccess { result ->
                            logSink?.invoke("LIFECYCLE T65: release $label result=$result")
                        }
                        .onFailure { error ->
                            logSink?.invoke("LIFECYCLE T65: release $label error=${error.javaClass.simpleName}")
                        }
                }
                releaseOwned("dock", dockDisplayId)
                releaseOwned("app", appDisplayId)
                releaseOwned("appHi", appHiDisplayId)
                releaseOwned("map", mapDisplayId)
                releaseOwned("pinned", pinnedDisplayId)
            } else {
                logSink?.invoke("LIFECYCLE T65: service unavailable; ownedScreenCount=${releasedDisplayIds.size}")
            }
            displaysViaService = false
        }
        appContextRef = null
        watchdogActive = false
        // 还原 letterbox 宽高比为系统默认（不把会话调参留在系统里；迁出主线程避免断开 ANR）
        Bg.run("letterbox-reset") {
            runCatching {
                Shell
                    .exec("cmd window reset-letterbox-style aspectRatio")
            }
        }
        runCatching { composer?.stop() }
        composer = null
        runCatching { dockDisplay?.release() }
        dockDisplay = null
        runCatching { appDisplay?.release() }
        appDisplay = null
        runCatching { appHiDisplay?.release() }
        appHiDisplay = null
        runCatching { mapDisplay?.release() }
        mapDisplay = null
        runCatching { pinnedDisplay?.release() }
        pinnedDisplay = null
        pinnedDisplayId = -1
        pinnedComponent = null
        pinnedW = 0
        pinnedH = 0
        pinnedAttempted = false
        if (releasedDisplayIds.isNotEmpty() && releaseContext != null) {
            // Asynchronous read-only check. No shell command on the UI thread
            // and no process/task removal; it proves display IDs vanished,
            // but does NOT claim that Android Recents entries were deleted.
            Bg.run("display-release-verify") {
                Thread.sleep(450)
                val manager = releaseContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                val remaining = manager?.displays?.count { it.displayId in releasedDisplayIds }
                logSink?.invoke(
                    "LIFECYCLE T65: display-release-verify targetCount=${releasedDisplayIds.size} " +
                        "remaining=${remaining ?: -1} (recentsNotChecked)",
                )
            }
        }
        dockDisplayId = -1
        appDisplayId = -1
        appHiDisplayId = -1
        gridDisplayId = -1
        mapDisplayId = -1
        mapTileWidth = 0
        mapTileHeight = 0
        dashSplitPos = -1f
        dashSplitFixed = false
        mapDisplayW = 0
        mapDisplayH = 0
        appDisplayW = 0
        appDisplayH = 0
        appHiDisplayW = 0
        appHiDisplayH = 0
        appAreaWidth = 0
        appAreaHeight = 0
        mapFullscreen = false
        windowMapExpanded = false
        standaloneAppVisible = false
        windowAppExpanded = false
        windowToggleBounds = null
        windowToggleRange = null
        // 提示卡片属于会话状态：拆屏时一并清掉（合成器已停，卡片纹理随 GL 上下文销毁）
        LetterboxHintController.clear()
        if (dashboardMode) {
            dashboardMode = false
            notifyDashboard()
        }
        dockWidthPx = 0
        dockHeightPx = 0
        appHeightPx = 0
        dockAtBottom = false
        hiScale = 1f
        streamWidthPx = 0
        streamHeightPx = 0
    }

    private fun startOn(
        displayId: Int,
        component: String,
    ): Boolean {
        if (displayId < 0) return false
        val result =
            Shell.exec(
                "am start -n $component --display $displayId --windowingMode 1",
                timeoutMs = 8000,
            )
        return result.ok && result.output.contains("Starting:", ignoreCase = true)
    }

    /** Exit third-party fullscreen when Android itself returns to the car desktop. */
    fun onGridResumed() {
        if (!standaloneAppVisible && !windowAppExpanded) return
        standaloneAppVisible = false
        windowAppExpanded = false
        composer?.appCoversCanvas = false
        refreshWindowToggle()
    }

    /** 回桌面：保持 Buick B233 会话保护，避免在 UI 主线程同步执行 Shell。 */
    fun goGrid() {
        if (!sessionAttached) return
        standaloneAppVisible = false
        windowAppExpanded = false
        composer?.appCoversCanvas = false
        resetStandaloneFit()
        refreshWindowToggle()
        val grid = if (gridDisplayId >= 0) gridDisplayId else appDisplayId
        val pkg = appContextRef?.packageName ?: return
        Bg.run("go-grid") {
            // T9/T41: asynchronous shell must not resurrect car-only tasks after detach.
            if (!sessionAttached) return@run
            if (grid == appDisplayId) applyNativeAppDpi(DisplayPrefs.DPI_AUTO)
            if (!startOn(grid, "$pkg/${GridActivity::class.java.name}")) Log.w(TAG, "回桌面失败")
        }
        composer?.requestActiveApp(appHiDisplayId >= 0 && grid == appHiDisplayId)
        LetterboxHintController.clear()
    }

    // ---- 仪表盘（分屏）与 home 键模式循环 ----
    //
    // home 键语义（用户定义）：应用 → 仪表盘；桌面 → 仪表盘；仪表盘 → 桌面。
    // 仪表盘 = 应用区左半为地图 tile（地图屏 resize 至 tile 尺寸）、右半为
    // GridActivity 的音乐卡；地图任务常驻地图屏，全屏 ⇄ 分屏只 resize 不迁移，
    // 导航等应用状态不丢。

    /**
     * dock 的 ⌂ 键：模式循环（仪表盘 ⇄ 桌面；应用/全屏地图 → 仪表盘）。
     * 注意必须先复位 mapFullscreen——路由闸门依赖它，漏复位会把桌面触摸
     * 继续送进已隐藏的地图屏（实测：桌面无法点击而日志注入成功的根因）。
     */
    fun onHomePressed() {
        if (!sessionAttached) return
        when {
            pinnedFullscreen -> {
                leavePinnedFullscreen()
                showDashboard()
            }
            mapFullscreen -> {
                setMapFullscreen(false)
                showDashboard()
            }

            dashboardMode -> showDesktop()
            else -> showDashboard()
        }
    }

    /** 进入仪表盘：地图屏缩回 tile、默认地图占屏（缺则启动）、桌面切分屏布局。 */
    fun showDashboard() {
        if (!sessionAttached) return
        leavePinnedFullscreen()
        syncDashboard(true)
        goGrid()
        composer?.requestActiveApp(appHiDisplayId >= 0 && gridDisplayId == appHiDisplayId)
        logSink?.invoke("LAUNCHER: 仪表盘模式（地图 tile + 音乐卡）")
    }

    /**
     * 仪表盘模式唯一对账口：置 dashboardMode → 通知（dock 图标/GridActivity pager）
     * → 进入时补地图任务并切 SPLIT，退出时隐藏 tile。
     * pager 滑动过程只做 tile 位移预览（showMapTile），状态一律在落定（IDLE）时经此对账。
     */
    fun syncDashboard(dashboard: Boolean) {
        if (!sessionAttached || pinnedFullscreen) return
        val changed = dashboardMode != dashboard
        dashboardMode = dashboard
        if (changed) notifyDashboard()
        if (!dashboard) {
            windowMapExpanded = false
            composer?.mapCoversCanvas = false
        }
        if (dashboard) {
            standaloneAppVisible = false
            windowAppExpanded = false
            composer?.appCoversCanvas = false
            Bg.run("dashboard-enter") {
                if (!dashboardMode) return@run
                ensureMapTask()
                if (mapFullscreen && !windowMapExpanded) setMapFullscreen(false)
                // A pending dashboard task must not shrink a newly maximized map.
                if (dashboardMode && !windowMapExpanded) {
                    resizeMapDisplay(fullscreen = false)
                    composer?.setTileLayout(DualDisplayComposer.TileLayout.SPLIT)
                    ensurePinnedTask()
                }
            }
        } else {
            composer?.setTileLayout(DualDisplayComposer.TileLayout.HIDDEN)
        }
        refreshWindowToggle()
    }

    /** 滑动预览：仅切 tile 可见（不动 dashboardMode/监听），落定后由 syncDashboard 对账。 */
    fun showMapTile() {
        if (!windowMapExpanded && !pinnedFullscreen) composer?.setTileLayout(DualDisplayComposer.TileLayout.SPLIT)
    }

    /** 回普通桌面：隐藏地图层并退出仪表盘，桌面恢复全宽图标网格（地图任务保留）。 */
    fun showDesktop() {
        if (!sessionAttached) return
        leavePinnedFullscreen()
        syncDashboard(false)
        goGrid()
        logSink?.invoke("LAUNCHER: 桌面模式（图标网格）")
    }

    /**
     * 地图屏全屏 ⇄ 分屏：动态 resize 地图屏到目标尺寸（全屏=应用区、分屏=tile 显示尺寸），
     * 屏上地图应用由系统派发配置变更并 relayout（任务不迁移，导航等状态天然连续）。
     * 合成器同步切换布局：resize 后地图屏内容即目标区域内容，整幅映射、不再裁剪采样。
     */
    fun setMapFullscreen(fullscreen: Boolean) {
        if (fullscreen) leavePinnedFullscreen()
        if (!fullscreen) {
            windowMapExpanded = false
            composer?.mapCoversCanvas = false
        }
        if (mapDisplayId < 0 || mapFullscreen == fullscreen) {
            refreshWindowToggle()
            return
        }
        mapFullscreen = fullscreen
        if (fullscreen) {
            val pkg = lastFullscreenMapPackage ?: appContextRef?.let {
                defaultMapComponent(it)?.packageName
            }
            if (pkg != null) selectStandaloneFit(pkg) else resetStandaloneFit()
        } else {
            resetStandaloneFit()
        }
        resizeMapDisplay(fullscreen)
        composer?.setTileLayout(
            if (fullscreen) {
                DualDisplayComposer.TileLayout.FULLSCREEN
            } else {
                DualDisplayComposer.TileLayout.SPLIT
            },
        )
        notifyMapLayout()
        logSink?.invoke("LAUNCHER: 地图屏 ${if (fullscreen) "全屏" else "分屏"}")
        // 地图屏 resize 后 letterbox 内外框变了：全屏时重探，分屏 tile 太小不提示
        if (fullscreen) {
            appContextRef?.let {
                // resize 已生效，目标就是地图屏（不必等合成器切布局）
                LetterboxHintController.scheduleProbe(it, "地图全屏", displayIdHint = mapDisplayId)
            }
        } else {
            LetterboxHintController.clear()
        }
        refreshWindowToggle()
    }

    /**
     * 拖动中预览分屏位置：**只改合成器绘制矩形**（地图纹理整幅拉伸渲染，不动
     * buffer、不动虚拟屏）——拖动流畅、不触发地图应用配置变更。松手才
     * [commitDashSplit] 真实 resize。
     *
     * @param streamPos 把手中心（流像素，顶部原点；横屏 x / 竖屏 y），内部钳制
     */
    fun previewDashSplit(streamPos: Float) {
        if (dashSplitFixed) return
        val clamped = clampDashSplitStream(streamPos) ?: return
        composer?.setTileEdgeOverride(clamped - DASH_GAP_PX / 2f)
    }

    /**
     * 松手落定：钳制 → 更新把手位置与 tile 派生尺寸 → 真实 resize 地图屏（含
     * 消费端 buffer 同步）→ 持久化比例 → 通知（音乐卡壁纸切片重切）。
     *
     * @return 钳制后的把手中心（流像素）——UI 据此校正 margin，防显示与状态漂移
     */
    fun commitDashSplit(streamPos: Float): Float {
        if (dashSplitFixed) return dashSplitPos
        val clamped = clampDashSplitStream(streamPos) ?: return dashSplitPos
        val geom =
            dashSplitGeom(
                splitMainLen(),
                (clamped - splitMainOffset() - CARD_MARGIN_PX - DASH_GAP_PX / 2f) / splitUsableLen(),
            )
        dashSplitPos = clamped
        dashSplitFraction = geom.fraction
        if (dockAtBottom) mapTileHeight = geom.tileLen else mapTileWidth = geom.tileLen
        composer?.setTileEdgeOverride(clamped - DASH_GAP_PX / 2f)
        if (!mapFullscreen) resizeMapDisplay(false)
        val owner = composer
        Bg.run("pinned-split-resize") {
            if (owner != null && composer === owner && !pinnedFullscreen) resizePinnedDisplay(false)
        }
        notifyMapLayout()
        appContextRef
            ?.getSharedPreferences("settings", Context.MODE_PRIVATE)
            ?.edit()
            ?.putFloat(PREF_KEY_DASH_SPLIT, dashSplitFraction)
            ?.apply()
        logSink?.invoke(
            "LAUNCHER: 仪表盘分屏落定 ${if (dockAtBottom) "地图高" else "地图宽"}=" +
                "${if (dockAtBottom) mapTileHeight else mapTileWidth}px（比例 " +
                String.format("%.2f", dashSplitFraction) + "）",
        )
        return clamped
    }

    /** 当前把手中心换算到应用屏像素（GridActivity 布局用；未 attach 返回 -1）。 */
    fun dashSplitScreenPos(): Float = if (dashSplitPos < 0) -1f else dashSplitPos * gridScale()

    /** 把手中心·应用屏像素（应用区坐标系，已扣 dock 偏移；把手 DOWN 起点，<0=未 attach）。 */
    fun dashHandleCenterScreen(): Float = if (dashSplitPos < 0) -1f else (dashSplitPos - splitMainOffset()) * gridScale()

    /** 音乐卡内容侧起始·应用屏像素（横=左缘、竖=顶缘；<0=未 attach）。 */
    fun dashMusicStartScreen(): Int =
        if (dashSplitPos < 0) {
            -1
        } else {
            ((dashSplitPos - splitMainOffset() + DASH_GAP_PX / 2f) * gridScale()).toInt()
        }

    /** [previewDashSplit] 的应用屏像素入参版（把手拖动直调，内部换回流像素）。 */
    fun previewDashSplitScreen(centerScreen: Float) {
        previewDashSplit(splitMainOffset() + centerScreen / gridScale().coerceAtLeast(1e-6f))
    }

    /** [commitDashSplit] 的应用屏像素入参版；返回钳制后的把手中心（应用屏像素）。 */
    fun commitDashSplitScreen(centerScreen: Float): Float =
        (
            commitDashSplit(splitMainOffset() + centerScreen / gridScale().coerceAtLeast(1e-6f)) -
                splitMainOffset()
        ) * gridScale()

    /**
     * 触点是否落在分屏把手条内（流像素坐标）——TouchRouter 粘性路由判定用：
     * 按下命中即整条触摸流固定路由应用屏（拖动中把手落后手指、坐标越界也不改投，
     * 否则跨屏重注会掐断拖拽并误触地图，2026-10-21 方案评审定谳）。
     */
    fun dashHandleHit(
        x: Float,
        y: Float,
    ): Boolean {
        if (dashSplitFixed || dashSplitPos < 0 || !dashboardMode || mapFullscreen) return false
        val half = DASH_HANDLE_TOUCH_PX / 2f
        return if (dockAtBottom) {
            y in dashSplitPos - half..dashSplitPos + half
        } else {
            x in dashSplitPos - half..dashSplitPos + half
        }
    }

    /** 流坐标把手中心 → 应用区坐标系偏移（横屏减 dock 宽；竖屏 y 原点即流原点）。 */
    private fun splitMainOffset(): Float = if (dockAtBottom) 0f else dockWidthPx.toFloat()

    /** 主轴可用长度 = 应用区主轴 − 两端边距 − 中缝宽（与 dashSplitGeom 同式）。 */
    private fun splitUsableLen(): Int = (if (dockAtBottom) appAreaHeight else appAreaWidth) - CARD_MARGIN_PX * 2 - DASH_GAP_PX.toInt()

    /**
     * 钳制流坐标把手中心；未 attach 返回 null。
     * 边界必须按**比例钳制域**（20%~80%）换算——按 [边距, 边距+可用] 钳等于允许
     * 比例 [0,1]，卡片能被拉成一条线（2026-10-22 用户实测「拉到 0」根因）。
     */
    private fun clampDashSplitStream(streamPos: Float): Float? {
        val usable = splitUsableLen()
        if (usable <= 0) return null
        val base = splitMainOffset() + CARD_MARGIN_PX + DASH_GAP_PX / 2f
        val min = base + DASH_SPLIT_MIN_FRACTION * usable
        val max = base + DASH_SPLIT_MAX_FRACTION * usable
        return streamPos.coerceIn(min, max)
    }

    /**
     * resize 地图屏到目标布局尺寸（幂等：尺寸未变不调——每次 resize 都会触发屏上
     * 应用的配置变更/重布局，能免则免）。Shizuku 未绑定或调用失败时保持现尺寸，
     * 合成器整幅映射依旧成立（只是地图 UI 密度与可视区域暂不匹配）。
     */
    private fun resizeMapDisplay(fullscreen: Boolean) {
        val id = mapDisplayId
        if (id < 0) return
        val w = if (fullscreen) appAreaWidth else mapTileWidth
        val h = if (fullscreen) appAreaHeight else mapTileHeight
        if (w <= 0 || h <= 0 || (w == mapDisplayW && h == mapDisplayH)) return
        runCatching {
            val applied =
                if (displaysViaService) {
                    // 受信形态：shell 侧 resize
                    val svc = CarInputClient.service ?: return@runCatching
                    svc.resizeDisplay(id, w, h, MAP_DISPLAY_DPI)
                } else {
                    // 回退形态：屏由本应用创建，直接用应用侧公开 API——shell 对
                    // 他人创建的 display 没有 resize 权限（token 属主校验）
                    val display = mapDisplay ?: return@runCatching
                    display.resize(w, h, MAP_DISPLAY_DPI)
                    true
                }
            if (applied) {
                mapDisplayW = w
                mapDisplayH = h
                // 消费端 buffer 尺寸必须同步——否则新尺寸内容画进旧 buffer 左上区域
                // （tile 内容偏左、宽度只剩比例值、右侧全黑）
                composer?.resizeMapInput(w, h)
                logSink?.invoke(
                    "LAUNCHER: 地图屏 resize → ${w}x$h@${MAP_DISPLAY_DPI}dpi（${if (fullscreen) "全屏" else "分屏"}）",
                )
            }
        }
    }

    /**
     * 地图应用启动到地图屏（全屏形态）：resize 地图屏 → 启动 → 合成器全屏布局。
     * 地图应用之间的切换（高德 ↔ 百度）也在同一块屏上进行，旧任务被清（互斥）。
     */
    private fun launchMapOnMapDisplay(component: ComponentName): Boolean {
        standaloneAppVisible = false
        windowAppExpanded = false
        composer?.appCoversCanvas = false
        windowMapExpanded = false
        composer?.mapCoversCanvas = false
        dashboardMode = false
        notifyDashboard()
        lastFullscreenMapPackage = component.packageName
        setMapFullscreen(true)
        selectStandaloneFit(component.packageName)
        val ok =
            if (component.packageName == MapLaunchResolver.AMAP && amapCarPage) {
                startAmapCarPage(userRequested = true)
            } else {
                tryGenericUcarOnDisplay(component, mapDisplayId) ?: run {
                val target =
                    if (component.packageName == "com.autonavi.amapauto") {
                        "com.autonavi.amapauto/.MainMapActivity"
                    } else {
                        component.flattenToShortString()
                    }
                // Keep E5's existing car-only task and Recents isolation for ordinary apps.
                val known = activeMapTaskPackage == component.packageName
                val launchFlags = CarTaskLaunchFlags.shellFlags(newCarTask = !known)
                val result = Shell.exec("am start -n $target --display $mapDisplayId -f $launchFlags", timeoutMs = 8000)
                val started = result.ok && result.output.contains("Starting:", ignoreCase = true)
                logSink?.invoke("LAUNCH(${component.packageName}): → 地图屏全屏 ok=$started out=${result.output.take(80)}")
                started
                }
            }
        if (ok) {
            activeMapTaskPackage = component.packageName
            synchronized(runningApps) { runningApps.add(component) }
            notifyRunningAppsChanged()
            appContextRef?.let {
                LetterboxHintController.scheduleProbe(it, "地图启动", displayIdHint = mapDisplayId)
            }
        }
        return ok
    }

    /**
     * UCAR uses the vendor-declared entry and its own task strategy.
     * Verify the actual target display, activity and drawn window before reporting success.
     * Never remove/force-stop phone tasks or fall back to the ordinary map silently.
     */
    private fun startAmapCarPage(userRequested: Boolean): Boolean = synchronized(amapLaunchLock) {
        val ctx = appContextRef ?: return@synchronized false
        val displayId = mapDisplayId
        val attachedComposer = composer ?: return@synchronized false
        fun current(): Boolean =
            sessionAttached && displayId >= 0 && mapDisplayId == displayId &&
                composer === attachedComposer && (userRequested || dashboardMode)
        if (!current()) return@synchronized false

        fun snapshot(): Pair<String, List<MapLaunchResolver.TaskState>>? {
            if (!current()) return null
            val activity = Shell.exec("dumpsys activity activities", timeoutMs = 4000)
            if (!activity.ok || !MapLaunchResolver.hasDisplay(activity.output, displayId)) return null
            val windows = Shell.exec("dumpsys window windows", timeoutMs = 4000)
            if (!current()) return null
            return activity.output to MapLaunchResolver.taskStates(
                activity.output,
                if (windows.ok) windows.output else "",
                displayId,
            )
        }
        fun ready(states: List<MapLaunchResolver.TaskState>): Boolean =
            states.any {
                it.packageName == MapLaunchResolver.AMAP &&
                    it.page == "com.autonavi.map.activity.UcarMapActivity" && it.ready
            }
        fun awaitReady(): Boolean {
            val deadline = SystemClock.uptimeMillis() + 8000
            do {
                if (!current()) return false
                if (snapshot()?.second?.let(::ready) == true && current()) return true
                SystemClock.sleep(250)
            } while (SystemClock.uptimeMillis() < deadline)
            return false
        }

        val (dump, states) = snapshot() ?: return@synchronized false
        if (ready(states)) return@synchronized true
        val existing = states.filter { it.packageName == MapLaunchResolver.AMAP }
        val carTask = existing.firstOrNull { MapLaunchResolver.isCarPage(it.page) }
        if (carTask != null) {
            if (carTask.obscuredBy(states, userRequested) && current()) {
                Shell.exec("am task focus ${carTask.taskId} 2>&1", timeoutMs = 3000)
            }
            return@synchronized awaitReady()
        }
        // Unknown/ordinary map tasks cannot be safely replaced while navigating.
        if (existing.isNotEmpty() ||
            MapLaunchResolver.taskStates(dump, "", 0, MapLaunchResolver.AMAP).any { MapLaunchResolver.isCarPage(it.page) }
        ) {
            logSink?.invoke("LAUNCHER: UCAR_EXISTING_TASK_CONFLICT; 保留现有高德任务，请结束旧车载任务后重连")
            return@synchronized false
        }
        // A background dashboard transition must not repeatedly relaunch the vendor entry.
        if (amapAttempted && !userRequested) return@synchronized false
        val normal = defaultMapComponent(ctx)?.takeIf { it.packageName == MapLaunchResolver.AMAP }
            ?: ctx.packageManager.getLaunchIntentForPackage(MapLaunchResolver.AMAP)?.component
            ?: return@synchronized false
        val target = MapLaunchResolver.carCandidates(ctx, normal).singleOrNull()
        if (target == null) {
            logSink?.invoke("LAUNCHER: UCAR_ENTRY_UNAVAILABLE; 请检查高德版本或在默认地图设置关闭车载页面后重连")
            return@synchronized false
        }
        if (!current()) return@synchronized false
        amapAttempted = true
        val launched = Shell.exec(MapLaunchResolver.command(target, displayId, car = true, reuse = false), timeoutMs = 8000)
        val accepted = MapLaunchResolver.commandAccepted(launched.ok, launched.output)
        val verified = accepted && awaitReady()
        logSink?.invoke("LAUNCHER: UCAR accepted=$accepted verified=$verified display=$displayId")
        if (!verified) {
            logSink?.invoke("LAUNCHER: UCAR_NOT_READY; 请检查手机高德授权/登录，或关闭车载页面后重连")
        }
        verified
    }

    /** null = no eligible entry / explicit rejection; false = uncertain or detached; true = target foreground verified. */
    private fun tryGenericUcarOnDisplay(component: ComponentName, displayId: Int): Boolean? =
        synchronized(genericUcarLaunchLock) {
            val ctx = appContextRef ?: return@synchronized null
            val pkg = component.packageName
            // AMap keeps its existing task safety and explicit opt-out.
            if (pkg == MapLaunchResolver.AMAP) return@synchronized null
            val owner = composer ?: return@synchronized false
            fun current(): Boolean =
                sessionAttached && composer === owner && displayId >= 0 &&
                    displayId in listOf(appDisplayId, appHiDisplayId, mapDisplayId, pinnedDisplayId)
            if (!current()) return@synchronized false
            val candidates = MapLaunchResolver.carCandidates(ctx, component)
            if (candidates.isEmpty()) return@synchronized null
            val pages = candidates.map { it.className }.toSet()
            val before = Shell.exec("dumpsys activity activities", timeoutMs = 4000)
            if (!current()) return@synchronized false
            if (!before.ok || !MapLaunchResolver.hasDisplay(before.output, displayId)) {
                logSink?.invoke("UCAR: pkg=$pkg display=$displayId snapshot unavailable")
                return@synchronized false
            }
            if (MapLaunchResolver.carEntryReady(before.output, displayId, pkg, pages)) {
                if (displayId == appDisplayId) applyNativeAppDpi(DisplayPrefs.preferredDpi(ctx, pkg, true))
                if (!current()) return@synchronized false
                logSink?.invoke("UCAR: pkg=$pkg display=$displayId reused verified entry")
                return@synchronized true
            }
            for (other in listOf(0, appDisplayId, appHiDisplayId, mapDisplayId, pinnedDisplayId).distinct()) {
                if (other < 0 || other == displayId) continue
                if (MapLaunchResolver.taskStates(before.output, "", other, pkg).any { it.page in pages }) {
                    logSink?.invoke("UCAR: pkg=$pkg existing entry on display=$other; preserve existing task")
                    return@synchronized false
                }
            }
            if (displayId == appDisplayId && !applyNativeAppDpi(DisplayPrefs.preferredDpi(ctx, pkg, true))) {
                logSink?.invoke("UCAR: pkg=$pkg density resize failed; preserve existing display")
            }
            for (candidate in candidates) {
                if (!current()) return@synchronized false
                val result = Shell.exec(MapLaunchResolver.command(candidate, displayId, car = true, reuse = false), timeoutMs = 8000)
                if (!current()) return@synchronized false
                val accepted = MapLaunchResolver.commandAccepted(result.ok, result.output)
                logSink?.invoke("UCAR: pkg=$pkg entry=${candidate.className} display=$displayId accepted=$accepted out=${result.output.take(160)}")
                if (!accepted) {
                    if (Regex("(?im)^\\s*(?:Error:|Exception|SecurityException|Permission Denial|Unknown command)").containsMatchIn(result.output)) continue
                    logSink?.invoke("UCAR: pkg=$pkg launch outcome unknown; no replay")
                    return@synchronized false
                }
                val deadline = SystemClock.uptimeMillis() + 2500L
                do {
                    if (!current()) return@synchronized false
                    val snapshot = Shell.exec("dumpsys activity activities", timeoutMs = 4000)
                    if (!current()) return@synchronized false
                    if (snapshot.ok && MapLaunchResolver.carEntryReady(snapshot.output, displayId, pkg, pages)) {
                        logSink?.invoke("UCAR: pkg=$pkg display=$displayId foreground verified")
                        return@synchronized true
                    }
                    SystemClock.sleep(150)
                } while (SystemClock.uptimeMillis() < deadline)
                logSink?.invoke("UCAR: pkg=$pkg display=$displayId accepted but foreground unverified; no replay")
                return@synchronized false
            }
            logSink?.invoke("UCAR: pkg=$pkg all entries rejected; ordinary fallback")
            null
        }

    /** 指定屏上指定包的任务 ID 列表（清屏用）。 */
    private fun taskIdsOnDisplayPkg(
        pkg: String,
        displayId: Int,
    ): List<String> = tasksOf(taskIdsByDisplayPkg(), pkg, displayId)

    /**
     * 一次 `dumpsys activity activities` 解析出「displayId → 包 → 任务 ID 列表」。
     * 此前三个查询函数各自 dump 一遍（launchApp 一次启动最多跑 3 遍、每遍 4s 超时
     * 的 shell 命令）——统一从这里取快照复用。
     */
    private fun taskIdsByDisplayPkg(): Map<Int, Map<String, List<String>>> {
        val dump = Shell.exec("dumpsys activity activities", timeoutMs = 4000).output
        var current = -1
        val out = HashMap<Int, HashMap<String, MutableList<String>>>()
        for (line in dump.lineSequence()) {
            displayRegex.find(line)?.let { current = it.groupValues[1].toInt() }
            val task = taskRegex.find(line) ?: continue
            out
                .getOrPut(current) { HashMap() }
                .getOrPut(task.groupValues[2]) { ArrayList() }
                .add(task.groupValues[1])
        }
        return out
    }

    private fun tasksOf(
        snapshot: Map<Int, Map<String, List<String>>>,
        pkg: String,
        displayId: Int,
    ): List<String> = snapshot[displayId]?.get(pkg).orEmpty()

    /**
     * 确保默认地图在地图屏：am start 对既有任务=带回前台（状态保留，导航不断），
     * 无任务=新启动。后台线程调用。
     */
    private fun ensureMapTask() {
        if (mapDisplayId < 0) {
            // 诊断（2026-10-18「重装后地图卡不渲染」）：此前静默 return，无法区分
            // 「没创建地图屏」与「地图屏已创建但没启动 app」
            logSink?.invoke("LAUNCHER: 地图屏未创建（mapDisplayId=-1）——跳过默认地图启动")
            return
        }
        val ctx =
            appContextRef ?: run {
                logSink?.invoke("LAUNCHER: appContext 未就绪——跳过默认地图启动")
                return
            }
        val component =
            defaultMapComponent(ctx) ?: run {
                logSink?.invoke("LAUNCHER: 未找到任何地图应用（白名单内）——地图 tile 空")
                return
            }
        if (component.packageName == MapLaunchResolver.AMAP && amapCarPage) {
            if (startAmapCarPage(userRequested = false)) activeMapTaskPackage = component.packageName
            return
        }
        val target =
            if (component.packageName == "com.autonavi.amapauto") {
                "com.autonavi.amapauto/.MainMapActivity"
            } else {
                component.flattenToShortString()
            }
        // Dashboard changes map geometry, not the currently running map app.
        // Repeated shell launches make otherwise simple page transitions stall.
        if (activeMapTaskPackage == component.packageName) return
        val ucar = tryGenericUcarOnDisplay(component, mapDisplayId)
        if (ucar != null) {
            if (ucar) activeMapTaskPackage = component.packageName
            return
        }
        // The first Dashboard map is a car-only task. Force a separate task
        // even if the same map is already running on the physical phone;
        // exclude this newly-created car task from Android Recents.
        // Once created we cache the map and never add this flag on reuse.
        val flags = CarTaskLaunchFlags.shellFlags(newCarTask = true)
        val result = Shell.exec("am start -n $target --display $mapDisplayId -f $flags", timeoutMs = 8000)
        if (result.ok && result.output.contains("Starting:", ignoreCase = true)) {
            activeMapTaskPackage = component.packageName
        }
        logSink?.invoke(
            "LAUNCHER: 默认地图 ${component.packageName} → 地图屏（display=$mapDisplayId）ok=" +
                (result.ok && result.output.contains("Starting:", ignoreCase = true)) +
                (if (!result.ok) " err=${result.output.take(120)}" else ""),
        )
    }

    /**
     * 仪表盘「回家 / 公司」快捷导航：通过默认地图 URI 直接投到车机地图屏。
     * 必须在后台线程调用（内部执行 Shell.exec）。
     */
    fun usesNativeAmapNavigation(context: Context): Boolean =
        NavShortcutPrefs.usesNativeAmapNavigation(defaultMapComponent(context)?.packageName, amapCarPage)

    fun launchNavigationShortcut(
        context: Context,
        isHome: Boolean,
    ): Boolean {
        val component = defaultMapComponent(context) ?: return false
        if (NavShortcutPrefs.usesNativeAmapNavigation(component.packageName, amapCarPage)) {
            // Generic AMap URI opens the phone activity. Use the UCAR page itself instead.
            logSink?.invoke("NAV-SHORTCUT: UCAR_NATIVE_PAGE; no generic URI")
            return launchApp(component)
        }
        val dest = if (isHome) NavShortcutPrefs.home(context) else NavShortcutPrefs.work(context)
        val fallback = if (isHome) "家" else "公司"
        val uri = NavShortcutPrefs.buildNavigationUri(component.packageName, dest, fallback)
        if (mapDisplayId < 0) {
            logSink?.invoke("NAV-SHORTCUT: 地图屏未就绪，回退启动默认地图 ${component.packageName}")
            return launchApp(component)
        }
        ensureMapTask()
        val cmd = MapLaunchResolver.navigationCommand(component.packageName, uri, mapDisplayId)
        val res = Shell.exec(cmd, timeoutMs = 8000)
        val ok = MapLaunchResolver.commandAccepted(res.ok, res.output)
        logSink?.invoke(
            "NAV-SHORTCUT: target=$fallback pkg=${component.packageName} display=$mapDisplayId ok=$ok" +
                if (!ok) " out=${res.output.take(120)}" else "",
        )
        return ok
    }

    /**
     * 启动/切换应用。
     * 目标屏按每应用超采样偏好路由（SupersamplePrefs）：
     *  - 超采样开启（或自动判定为竖屏应用）→ 超采样屏（1551×810 缩回，固定像素顶带占比小）
     *  - 超采样关闭（横屏/地图类）→ 原生屏（1:1 渲染，更清晰、GPU 开销 1/2.25）
     *
     * 本 ROM（MagicOS）实测行为：`am start --display X` 对已有任务只做"带到前台"，
     * 不落到 X 屏；`am task move` 静默无效；`am task remove` 不存在，清任务用
     * `am stack remove <taskId>`（本版本 RootTask id == taskId）。可靠做法：
     *  1) 目标屏已有该包任务 → 普通启动带回前台（复用，保留任务栈）
     *  2) 目标屏没有 → 先清掉该包在**另一个应用屏**上的任务（偏好切换后避免双实例），
     *     再以 NEW_TASK|MULTIPLE_TASK|EXCLUDE_FROM_RECENTS 在目标车机屏新建实例
     *
     * 已知局限（2026-10-10 实测）：应用在手机侧也有实例时，进程基准密度停留在
     * 手机屏（560dpi），车机屏渲染文字偏大（≈2.2 倍）。唯一根治是强制重启该进程，
     * 但会杀掉用户手机侧正在用的实例（不可接受）——故维持现状不处理。
     */
    fun launchApp(component: ComponentName): Boolean {
        if (appDisplayId < 0) return false
        // 会话建立时的「强制横屏」覆盖是异步写的，而 am compat 会立即杀掉目标应用：
        // 必须等队列排空再启动，否则应用刚起来就被覆盖写入杀掉（表现为闪退/落回手机屏）。
        // 执行器单线程 FIFO，正常情况下覆盖早已写完，这里立即返回。
        AppOrientationCompat.awaitPending()
        if (pinnedDisplayId >= 0 && component.packageName == pinnedComponent?.packageName &&
            openPinnedFullscreen()
        ) {
            synchronized(runningApps) { runningApps.add(component) }
            notifyRunningAppsChanged()
            return true
        }
        // 地图应用 → 地图屏全屏（任务常驻地图屏；从桌面 grid 点击同样去地图屏，
        // 与仪表盘共用同一任务，导航状态不丢）
        if (isMapPackage(component.packageName) && mapDisplayId >= 0) {
            return launchMapOnMapDisplay(component)
        }
        if (component.packageName == MapLaunchResolver.AMAP && amapCarPage) {
            logSink?.invoke("LAUNCHER: UCAR_MAP_DISPLAY_UNAVAILABLE")
            return false
        }
        val ucar = tryGenericUcarOnDisplay(component, appDisplayId)
        if (ucar == false) return false
        val ctx = appContextRef
        val ordinaryDpi = if (ctx != null && !isMapPackage(component.packageName)) {
            DisplayPrefs.preferredDpi(ctx, component.packageName, false)
        } else DisplayPrefs.DPI_AUTO
        val wantHi =
            ucar != true && ordinaryDpi == DisplayPrefs.DPI_AUTO && ctx != null &&
                appHiDisplayId >= 0 &&
                SupersamplePrefs.shouldSupersample(ctx, component)
        val targetDisplay = if (wantHi) appHiDisplayId else appDisplayId
        // Custom DPI uses the native screen; keep grid/hi and map density unchanged.
        if (ucar != true && !wantHi && !applyNativeAppDpi(ordinaryDpi)) {
            logSink?.invoke("APP_DPI: pkg=${component.packageName} could not apply requested density")
        }
        // 任务查询共用一次 dumpsys 快照（此前 onTarget + 清理两块屏最多连跑 3 遍 4s 超时命令）
        val tasks = taskIdsByDisplayPkg()
        val onTarget = tasksOf(tasks, component.packageName, targetDisplay).isNotEmpty()
        val rememberedTarget = launchedAppTargets[component.packageName] == targetDisplay
        if (ucar != true && !onTarget && !rememberedTarget) {
            // 偏好切换后清理另一块应用屏上的旧任务（不同屏双实例会各自维护状态，易混淆）
            val otherDisplay = if (targetDisplay == appHiDisplayId) appDisplayId else appHiDisplayId
            if (otherDisplay >= 0) {
                tasksOf(tasks, component.packageName, otherDisplay).forEach { taskId ->
                    Shell.exec("am stack remove $taskId", timeoutMs = 4000)
                    Log.i(TAG, "清理旧屏任务 pkg=${component.packageName} task=$taskId display=$otherDisplay")
                }
            }
        }
        val target =
            if (component.packageName == "com.autonavi.amapauto") {
                "com.autonavi.amapauto/.MainMapActivity --windowingMode 1"
            } else {
                component.flattenToShortString()
            }
        val result =
            if (ucar == true) {
                null
            } else if (onTarget || rememberedTarget) {
                // Previously successful target: prefer bringing task forward, no MULTIPLE_TASK.
                val flags = CarTaskLaunchFlags.shellFlags(newCarTask = false)
                Shell.exec("am start -n $target --display $targetDisplay -f $flags", timeoutMs = 8000)
            } else {
                // New car-only task: do not expose a duplicate tile in phone Recents.
                // This only affects the task created by CarDeck on a car display.
                val flags = CarTaskLaunchFlags.shellFlags(newCarTask = true)
                Shell.exec("am start -n $target --display $targetDisplay -f $flags", timeoutMs = 8000)
            }
        var ok = ucar == true || (result?.let { it.ok && it.output.contains("Starting:", ignoreCase = true) } == true)
        if (!ok && (onTarget || rememberedTarget)) {
            // A failed reuse can require a new car-only task. This fallback
            // must also exclude *only the new task* from phone Recents.
            val flags = CarTaskLaunchFlags.shellFlags(newCarTask = true)
            val retry = Shell.exec("am start -n $target --display $targetDisplay -f $flags", timeoutMs = 8000)
            ok = retry.ok && retry.output.contains("Starting:", ignoreCase = true)
        }
        logSink?.invoke(
            "LAUNCH(${component.packageName}): hi=$wantHi disp=$targetDisplay onTarget=$onTarget " +
                "remembered=$rememberedTarget ok=$ok " +
                "ucar=$ucar out=${result?.output.orEmpty().take(80)}",
        )
        if (ok) {
            standaloneAppVisible = true
            windowAppExpanded = false
            composer?.appCoversCanvas = false
            launchedAppTargets[component.packageName] = targetDisplay
            synchronized(runningApps) { runningApps.add(component) }
            notifyRunningAppsChanged()
            // 仪表盘/全屏地图中打开普通应用：退出仪表盘并隐藏地图层，
            // 否则 SPLIT 带区继续画在应用上面（实测地图 tile 盖住打开的应用）
            if (dashboardMode || mapFullscreen || pinnedFullscreen) {
                leavePinnedFullscreen()
                dashboardMode = false
                mapFullscreen = false
                windowMapExpanded = false
                composer?.mapCoversCanvas = false
                notifyDashboard()
                composer?.setTileLayout(DualDisplayComposer.TileLayout.HIDDEN)
                refreshWindowToggle()
                logSink?.invoke("LAUNCHER: 退出仪表盘（普通应用已打开）")
            }
            // 合成器切到目标屏（超采样屏等其出帧再切；原生屏即时切换）
            composer?.requestActiveApp(targetDisplay == appHiDisplayId)
            selectStandaloneFit(component.packageName)
            refreshWindowToggle()
            // 应用已在运行、被系统按旧配置带回前台的情况：启动后探测一次是否仍
            // letterbox（提示卡只对「应用横屏」名单内的应用生效，其它应用不计）
            val ctx = appContextRef
            if (ctx != null) {
                LetterboxHintController.scheduleProbe(ctx, "应用启动", displayIdHint = targetDisplay)
            }
        } else {
            Log.w(TAG, "启动失败：${result?.output.orEmpty().take(120)}")
        }
        return ok
    }

    // ICU 汉字→拼音转写（Android 内置，无需第三方拼音库）。
    // "Han-Latin" 输出带声调，追加 Latin-ASCII 去音调（gāo → gao）。
    // Transliterator 非线程安全，统一加锁访问。
    private val hanLatinLock = Any()
    private val hanLatin by lazy {
        android.icu.text.Transliterator
            .getInstance("Han-Latin; Latin-ASCII")
    }

    private fun toLatin(text: String): String =
        synchronized(hanLatinLock) {
            runCatching { hanLatin.transliterate(text) }.getOrDefault(text)
        }

    /** 排序键：全名转拼音小写、仅保留字母数字（数字 < 字母，即 # 组自然在前）。 */
    private fun pinyinKey(label: String): String = toLatin(label).lowercase().filter { it.isLetterOrDigit() }

    /** 拼音排序键（设置页等外部列表按字母分组排序用）。 */
    fun sortKeyOf(label: String): String = pinyinKey(label)

    @Volatile
    private var appsCache: List<AppEntry>? = null

    /** 应用清单缓存（桌面与车机设置共享；安装/卸载广播时失效）。 */
    fun cachedApps(context: Context): List<AppEntry> = appsCache ?: scanLaunchableApps(context).also { appsCache = it }

    /**
     * 仅读取共享缓存，**绝不扫描**：设置页等必须在主线程取列表的界面用这个，
     * 缓存未命中时自行异步扫描（cachedApps 的同步兜底会把整页应用扫描压上 UI 线程）。
     */
    fun peekCachedApps(): List<AppEntry>? = appsCache

    /** 把外部线程扫描的结果纳入共享缓存（桌面扫描后设置页即可秒开）。 */
    fun adoptAppsCache(apps: List<AppEntry>) {
        if (appsCache == null) appsCache = apps
    }

    fun invalidateAppsCache() {
        appsCache = null
    }

    fun launchableApps(context: Context): List<AppEntry> = scanLaunchableApps(context)

    private fun scanLaunchableApps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val intent =
            android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            }
        // 拼音键每应用只算一次（此前在比较器里逐对重复转写，150 应用 ≈ 上千次 ICU 调用）
        return pm
            .queryIntentActivities(intent, 0)
            .asSequence()
            .map { it.activityInfo }
            .filter { it.packageName != context.packageName }
            .map { info ->
                val label = info.loadLabel(pm).toString()
                AppEntry(
                    component = ComponentName(info.packageName, info.name),
                    label = label,
                    icon = info.loadIcon(pm),
                ) to pinyinKey(label)
            }.take(200)
            .toList()
            .sortedBy { it.second }
            .map { it.first }
    }

    /** 字母导航条分组键：数字→"#"，ASCII 字母→大写字母，汉字→拼音首字母。 */
    fun indexLetterOf(label: String): String {
        val first = label.firstOrNull() ?: return "#"
        return when {
            first.isDigit() -> "#"
            first.isLetter() && first.code < 128 -> first.uppercaseChar().toString()
            else -> {
                val latin = toLatin(first.toString()).lowercase()
                latin.firstOrNull { it in 'a'..'z' }?.uppercaseChar()?.toString() ?: "#"
            }
        }
    }

    // ---- Shizuku 自愈 ----

    @Volatile
    private var watchdogActive = false
    private var watchdogThread: Thread? = null

    val taskRegex = Regex("""Task\{[0-9a-f]+ #(\d+) type=standard A=\d+:(\S+)""")
    private val displayRegex = Regex("""(?:Display: mDisplayId=|Display #)(\d+)""")

    /** 诊断日志出口（由 MainActivity 接到文件日志）。 */
    @Volatile
    var logSink: ((String) -> Unit)? = null

    /** 应用上下文（Shizuku 自愈需要）。 */
    @Volatile
    private var appContextRef: android.content.Context? = null

    /**
     * Shizuku 触摸注入自愈：服务断开时尝试解冻并重绑（每 4s 一次；健康时
     * service 非空直接跳过、零开销）。解决「必须强行停止 App 重开」问题。
     *
     * 注：原「任务看护」（应用逃逸到主屏后自动拉回）已于 2026-10-10 实机验证后移除：
     * 受信虚拟屏下应用内跳转天然留在车机屏、手机侧打开自然跟随到手机、从车机 dock
     * 重开又回到车机侧——不再需要任何拉回干预。
     */
    private fun startShizukuHealer() {
        if (watchdogActive) return
        watchdogActive = true
        watchdogThread =
            Thread({
                while (watchdogActive && appDisplayId >= 0) {
                    try {
                        val ctx = appContextRef
                        if (ctx != null && CarInputClient.service == null) {
                            runCatching {
                                Shell.exec("am unfreeze moe.shizuku.privileged.api", timeoutMs = 2500)
                            }
                            CarInputClient
                                .ensure(ctx)
                        }
                        checkPinnedTask()
                    } catch (_: Exception) {
                    }
                    try {
                        Thread.sleep(4000)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }, "shizuku-healer").apply {
                isDaemon = true
                start()
            }
    }

    /**
     * 让应用屏**忽略应用请求的方向**（保持虚拟屏创建时的横/竖形态）。
     *
     * 命令只接受 true/1/false/0 —— 传 `reset` 会报
     * `Error: expecting true, 1, false, 0, but we get reset` 且**只写 stderr**，
     * 而 `Shell.exec` 不读 stderr，于是静默无效（本方法的前身就是这么写的：
     * 方向策略从未生效，头条把 AppHi 屏整块旋转成竖屏）。因此这里写完必须读回校验。
     */
    private fun applyIgnoreOrientationRequest(vararg ids: Int) {
        val targets = ids.filter { it >= 0 }
        if (targets.isEmpty()) return
        val failed = targets.filter { id -> !setIgnoreOrientationRequest(id, true) }
        if (failed.isEmpty()) {
            logSink?.invoke("LAUNCHER: 应用屏已忽略方向请求 ${targets.joinToString("/")}（防竖屏应用旋转虚拟屏）")
        } else {
            logSink?.invoke(
                "LAUNCHER: ⚠ 应用屏忽略方向请求失败 $failed（读回非 true）" +
                    "——竖屏应用可能旋转虚拟屏，导致画面比例异常与触摸漂移",
            )
        }
    }

    /**
     * 设置单个屏的忽略方向策略。
     *
     * @param verify true 时读回校验（**仅用于会话建立路径**——那条路径本就在后台线程，
     *   且策略不生效会导致整屏旋转、必须确认）。清理路径传 false，避免触发一连串
     *   shell 往返（那是 ANR 根因，2026-10-18）。
     * @return verify=false 时恒为 true（只表示命令已投递）
     */
    private fun setIgnoreOrientationRequest(
        displayId: Int,
        enabled: Boolean,
        verify: Boolean = true,
    ): Boolean {
        if (displayId < 0) return true
        val value = if (enabled) "true" else "false"
        Shell.exec("cmd window set-ignore-orientation-request -d $displayId $value", timeoutMs = 3_000)
        if (!verify) return true
        val readBack =
            Shell
                .exec("cmd window get-ignore-orientation-request -d $displayId", timeoutMs = 3_000)
                .output
        return readBack.contains(value)
    }

    data class AppEntry(
        val component: ComponentName,
        val label: String,
        val icon: Drawable,
    )
}
