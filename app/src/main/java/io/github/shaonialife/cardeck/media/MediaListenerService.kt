package io.github.shaonialife.cardeck.media

import android.app.Notification
import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import io.github.shaonialife.cardeck.launcher.VirtualLauncher

/**
 * 通知监听服务：
 * 1. 枚举系统活跃媒体会话，向仪表盘音乐卡片提供「正在播放」状态与定向播放控制；
 * 2. 监听主流地图应用常驻导航通知，向仪表盘地图小卡片提供实时路口转向与 ETA。
 */
class MediaListenerService : NotificationListenerService() {
    companion object {
        const val ART_PLACEHOLDER_RECHECK_WINDOW_MS = 10_000L
        const val ART_PLACEHOLDER_RECHECK_INTERVAL_MS = 2_000L

        fun componentName(context: android.content.Context): ComponentName = ComponentName(context, MediaListenerService::class.java)

        /**
         * 切歌后是否重读内存封面 Bitmap：
         * - 收到 onMetadataChanged 回调时立即重读，防止 QQ音乐先写默认音符占位图后补真图被旧缓存锁死；
         * - 切歌前 10 秒内每 2 秒兜底重检一次（防播放器静默替换 Bitmap 未再发回调），超过 10 秒零开销走缓存。
         */
        internal fun shouldRecheckCachedBitmap(
            forceArtRecheck: Boolean,
            elapsedSinceKeyChangeMs: Long,
            elapsedSinceLastCheckMs: Long,
        ): Boolean =
            forceArtRecheck ||
                (elapsedSinceKeyChangeMs in 0L until ART_PLACEHOLDER_RECHECK_WINDOW_MS &&
                    elapsedSinceLastCheckMs >= ART_PLACEHOLDER_RECHECK_INTERVAL_MS)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        NotificationAccess.markGranted()
        NotificationAccess.markConnected()
        MediaSessionsState.accessGranted = true
        try {
            manager.addOnActiveSessionsChangedListener(
                sessionListener,
                componentName(this),
            )
            MediaSessionsState.resyncHook = { mainHandler.post { refresh() } }
            MediaSessionsState.controlHook = { action -> dispatchToActiveController(action) }
            update(manager.getActiveSessions(componentName(this)))
            syncActiveNavNotification()
            mainHandler.post(periodicRefresh)
        } catch (_: SecurityException) {
            MediaSessionsState.accessGranted = false
        }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        MediaSessionsState.accessGranted = false
        NotificationAccess.markDisconnected()
        MediaSessionsState.resyncHook = null
        MediaSessionsState.controlHook = null
        activeController = null
        MediaSessionsState.publish(null)
        NavGuidanceState.publish(null)
        clearWatchedCallbacks()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(periodicRefresh)
        runCatching { manager.removeOnActiveSessionsChangedListener(sessionListener) }
        MediaSessionsState.resyncHook = null
        MediaSessionsState.controlHook = null
        activeController = null
        MediaSessionsState.publish(null)
        NavGuidanceState.publish(null)
        clearWatchedCallbacks()
        artExecutor.shutdownNow()
        navExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName !in NavGuidanceState.NAV_PACKAGES) return
        if (!isOngoingNavNotification(sbn)) return
        extractNavNotificationAsync(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName !in NavGuidanceState.NAV_PACKAGES) return
        if (NavGuidanceState.current?.pkg == sbn.packageName) {
            syncActiveNavNotification()
        }
    }

    private fun isOngoingNavNotification(sbn: StatusBarNotification): Boolean =
        sbn.isOngoing || (sbn.notification.flags and Notification.FLAG_ONGOING_EVENT) != 0

    private fun syncActiveNavNotification() {
        val active = runCatching { activeNotifications?.toList().orEmpty() }.getOrDefault(emptyList())
        val navSbn =
            active.firstOrNull {
                it.packageName in NavGuidanceState.NAV_PACKAGES && isOngoingNavNotification(it)
            }
        if (navSbn == null) {
            NavGuidanceState.publish(null)
        } else {
            extractNavNotificationAsync(navSbn)
        }
    }

    private fun extractNavNotificationAsync(sbn: StatusBarNotification) {
        val pkg = sbn.packageName
        val notification = sbn.notification
        val extras = notification.extras
        val standardTexts =
            listOfNotNull(
                extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
                extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
                extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString(),
                extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString(),
            )
        navExecutor.execute {
            val pkgCtx = runCatching { createPackageContext(pkg, 0) }.getOrNull()
            var parsed = NavNotificationParser.parse(standardTexts)
            var iconBitmap =
                runCatching {
                    val icon = notification.getLargeIcon() ?: return@runCatching null
                    drawableToBitmap(icon.loadDrawable(pkgCtx ?: this), 128)
                }.getOrNull()

            if (parsed == null || iconBitmap == null) {
                val remote = notification.bigContentView ?: notification.contentView
                if (remote != null && pkgCtx != null) {
                    runCatching {
                        val parent = FrameLayout(pkgCtx)
                        val inflated = remote.apply(pkgCtx, parent)
                        val collectedTexts = ArrayList<String>(standardTexts)
                        var bestImage: Bitmap? = iconBitmap
                        var bestArea = if (bestImage != null) bestImage.width * bestImage.height else 0
                        collectRemoteViews(inflated, collectedTexts) { bmp ->
                            val area = bmp.width * bmp.height
                            if (area > bestArea) {
                                bestArea = area
                                bestImage = bmp
                            }
                        }
                        if (parsed == null) {
                            parsed = NavNotificationParser.parse(collectedTexts)
                        }
                        if (iconBitmap == null) {
                            iconBitmap = bestImage
                        }
                    }
                }
            }

            val result = parsed
            if (result != null) {
                NavGuidanceState.publish(
                    NavGuidanceState.Guidance(
                        pkg = pkg,
                        icon = iconBitmap,
                        distance = result.distance,
                        instruction = result.instruction,
                        eta = result.eta,
                        updatedAtMs = android.os.SystemClock.elapsedRealtime(),
                    ),
                )
            }
        }
    }

    private fun collectRemoteViews(
        view: View,
        texts: MutableList<String>,
        onBitmap: (Bitmap) -> Unit,
    ) {
        if (view.visibility != View.VISIBLE) return
        when (view) {
            is TextView -> {
                val text = view.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) texts.add(text)
            }

            is ImageView -> {
                val drawable = view.drawable
                if (drawable != null) {
                    drawableToBitmap(drawable, 128)?.let(onBitmap)
                }
            }

            is ViewGroup -> {
                for (i in 0 until view.childCount) {
                    collectRemoteViews(view.getChildAt(i), texts, onBitmap)
                }
            }
        }
    }

    private fun drawableToBitmap(
        drawable: Drawable?,
        maxSide: Int,
    ): Bitmap? {
        if (drawable == null) return null
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            return scaleBitmap(drawable.bitmap, maxSide)
        }
        val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 64
        val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 64
        val scale = if (maxOf(w, h) > maxSide) maxSide.toFloat() / maxOf(w, h) else 1f
        val tw = (w * scale).toInt().coerceAtLeast(1)
        val th = (h * scale).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        drawable.setBounds(0, 0, tw, th)
        drawable.draw(canvas)
        return bmp
    }

    private val manager by lazy {
        getSystemService(android.content.Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    }

    private val sessionListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            update(controllers ?: emptyList())
        }

    /** 已注册播放回调的会话（按当前活跃会话清理，避免长连接泄漏）。 */
    private val watched = HashMap<android.media.session.MediaSession.Token, Pair<MediaController, MediaController.Callback>>()

    @Volatile
    private var activeController: MediaController? = null

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private var navReconcileTick = 0

    /** 兜底轮询：连接车机时 1 秒，无车机视频会话时 4 秒，降低后台 Binder 调用。 */
    private val periodicRefresh =
        object : Runnable {
            override fun run() {
                refresh()
                if (NavGuidanceState.current != null && ++navReconcileTick >= 3) {
                    navReconcileTick = 0
                    reconcileStaleNavNotification()
                }
                val interval = if (io.github.shaonialife.cardeck.SessionController.videoSender?.isRunning == true) 1_000L else 4_000L
                mainHandler.postDelayed(this, interval)
            }
        }

    /** 兜底清理僵尸导航态：若导航应用异常退出漏发 onNotificationRemoved，自动切回「回家 / 公司」。 */
    private fun reconcileStaleNavNotification() {
        val currentPkg = NavGuidanceState.current?.pkg ?: return
        val active = runCatching { activeNotifications?.toList().orEmpty() }.getOrDefault(emptyList())
        val stillAlive =
            active.any {
                it.packageName == currentPkg && isOngoingNavNotification(it)
            }
        if (!stillAlive) {
            syncActiveNavNotification()
        }
    }

    /** 上次封面提取键（会话+歌名+封面 uri）——getBitmap 每次反序列化，1s 轮询不能重复做。 */
    @Volatile
    private var lastArtKey: String? = null

    /** 封面位图缓存（键不变时复用同一实例，保证 NowPlaying 的 equals 判稳）。 */
    @Volatile
    private var cachedArt: Bitmap? = null

    /** 上次「键匹配但封面为空」的时刻：切歌瞬间 metadata 常不完整，空结果只保持 2 秒。 */
    @Volatile
    private var artEmptyAt = 0L

    /** 当前曲目封面键首次出现时刻与上次重检时刻（用于 10 秒窗口内拦截 QQ音乐默认音符占位图锁死缓存）。 */
    @Volatile
    private var artKeyChangedAt = 0L

    @Volatile
    private var lastArtRecheckAt = 0L

    /** 封面 uri 解码专用单线程（串行；主线程不能做 IO/解码）。 */
    private val artExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "media-art").apply { isDaemon = true }
        }

    /** 导航通知 RemoteViews 解析专用单线程。 */
    private val navExecutor =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "nav-parse").apply { isDaemon = true }
        }

    private fun clearWatchedCallbacks() {
        watched.values.forEach { (controller, cb) ->
            runCatching { controller.unregisterCallback(cb) }
        }
        watched.clear()
    }

    private fun dispatchToActiveController(action: MediaSessionsState.ControlAction): Boolean {
        val controls = activeController?.transportControls ?: return false
        return runCatching {
            when (action) {
                MediaSessionsState.ControlAction.PLAY -> controls.play()
                MediaSessionsState.ControlAction.PAUSE -> controls.pause()
                MediaSessionsState.ControlAction.NEXT -> controls.skipToNext()
                MediaSessionsState.ControlAction.PREVIOUS -> controls.skipToPrevious()
            }
            true
        }.getOrDefault(false)
    }

    private fun update(controllers: List<MediaController>) {
        val liveTokens = controllers.map { it.sessionToken }.toHashSet()
        val stale = watched.keys.filter { it !in liveTokens }
        stale.forEach { token ->
            watched.remove(token)?.let { (controller, cb) ->
                runCatching { controller.unregisterCallback(cb) }
            }
        }
        controllers.forEach { controller ->
            if (!watched.containsKey(controller.sessionToken)) {
                val cb =
                    object : MediaController.Callback() {
                        override fun onPlaybackStateChanged(state: PlaybackState?) {
                            refresh(forceArtRecheck = false)
                        }

                        override fun onMetadataChanged(metadata: MediaMetadata?) {
                            refresh(forceArtRecheck = true)
                        }
                    }
                controller.registerCallback(cb, mainHandler)
                watched[controller.sessionToken] = controller to cb
            }
        }
        refresh(forceArtRecheck = true)
    }

    /** 从活跃会话提取正在播放态：优先 PLAYING 的会话，否则保留第一个有元数据的。 */
    private fun refresh(forceArtRecheck: Boolean = false) {
        val controllers =
            try {
                manager.getActiveSessions(componentName(this))
            } catch (_: SecurityException) {
                emptyList()
            }
        val picked =
            controllers.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            } ?: controllers.firstOrNull { it.metadata != null }
        activeController = picked
        val now =
            picked?.let { controller ->
                val meta = controller.metadata
                val state = controller.playbackState
                val playing = state?.state == PlaybackState.STATE_PLAYING
                val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                MediaSessionsState.NowPlaying(
                    title = title,
                    artist =
                        meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                    playing = playing,
                    art = artFor(controller, meta, title, forceArtRecheck),
                    pkg = controller.packageName,
                    positionMs = state?.position ?: 0L,
                    playbackSpeed = if (playing) (state?.playbackSpeed ?: 1f) else 0f,
                    durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
                    anchoredAtMs = android.os.SystemClock.elapsedRealtime(),
                )
            }
        MediaSessionsState.publish(now)
    }

    /**
     * 封面提取（带缓存与占位图自愈）：
     * - 正常 1 秒进度轮询直接复用 cachedArt，零反序列化开销；
     * - 收到 onMetadataChanged 或切歌前 10 秒内每 2 秒重读一次内存 Bitmap 并通过 sameAs 比对像素，
     *   一旦 QQ音乐把默认音符占位图替换为真实专辑图即刻更新（像素未变则保持原引用不触发 UI/蓝牙重推）。
     */
    private fun artFor(
        controller: MediaController,
        meta: MediaMetadata?,
        title: String?,
        forceArtRecheck: Boolean,
    ): Bitmap? {
        val artUri =
            meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                ?: meta?.getString(MediaMetadata.METADATA_KEY_ART_URI)
        val key = "${controller.sessionToken}/$title/$artUri"
        val now = android.os.SystemClock.elapsedRealtime()
        val sameKey = key == lastArtKey
        if (sameKey) {
            val existing = cachedArt
            if (existing != null) {
                val shouldRecheck =
                    shouldRecheckCachedBitmap(
                        forceArtRecheck = forceArtRecheck,
                        elapsedSinceKeyChangeMs = now - artKeyChangedAt,
                        elapsedSinceLastCheckMs = now - lastArtRecheckAt,
                    )
                if (!shouldRecheck) return existing
            }
        } else {
            lastArtKey = key
            cachedArt = null
            artEmptyAt = 0L
            artKeyChangedAt = now
            lastArtRecheckAt = 0L
        }
        lastArtRecheckAt = now
        val direct =
            meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
        if (direct != null) {
            val scaled = scaleBitmap(direct, 512)
            val prev = cachedArt
            if (sameKey && prev != null && !prev.isRecycled && prev.sameAs(scaled)) {
                if (scaled !== direct) runCatching { scaled.recycle() }
                return prev
            }
            cachedArt = scaled
            return scaled
        }
        if (sameKey && cachedArt != null) {
            return cachedArt
        }
        if (artUri != null && (artEmptyAt == 0L || now - artEmptyAt >= 2_000L)) {
            artEmptyAt = now
            artExecutor.execute {
                val bmp =
                    runCatching {
                        if (artUri.startsWith("http://") || artUri.startsWith("https://")) {
                            val conn = java.net.URL(artUri).openConnection() as java.net.HttpURLConnection
                            conn.connectTimeout = 3_000
                            conn.readTimeout = 3_000
                            conn.instanceFollowRedirects = true
                            try {
                                conn.inputStream.use { android.graphics.BitmapFactory.decodeStream(it) }
                            } finally {
                                conn.disconnect()
                            }
                        } else {
                            contentResolver.openInputStream(android.net.Uri.parse(artUri))?.use {
                                android.graphics.BitmapFactory.decodeStream(it)
                            }
                        }
                    }.getOrNull()
                if (bmp != null && key == lastArtKey) {
                    cachedArt = scaleBitmap(bmp, 512)
                    mainHandler.post { refresh() }
                }
            }
        }
        return null
    }

    /** 位图等比缩到 ≤maxSide（控制卡片内存）。 */
    private fun scaleBitmap(
        src: Bitmap,
        maxSide: Int,
    ): Bitmap {
        val side = maxOf(src.width, src.height)
        if (side <= maxSide) return src
        val sample = generateSequence(1) { it * 2 }.first { side / it <= maxSide }
        return Bitmap.createScaledBitmap(src, (src.width / sample).coerceAtLeast(1), (src.height / sample).coerceAtLeast(1), true)
    }
}

/** 全局「正在播放」状态（本进程内共享；GridActivity 音乐卡监听渲染）。 */
object MediaSessionsState {
    enum class ControlAction {
        PLAY,
        PAUSE,
        NEXT,
        PREVIOUS,
    }

    data class NowPlaying(
        val title: String?,
        val artist: String?,
        val playing: Boolean,
        val art: Bitmap? = null,
        /** 媒体会话所属应用（点击封面拉回正在播放的应用）。 */
        val pkg: String? = null,
        /** 采样时刻的播放位置（ms）。 */
        val positionMs: Long = 0L,
        /** 播放速度（暂停时 0——不外推）。 */
        val playbackSpeed: Float = 1f,
        val durationMs: Long = 0L,
        /** 位置采样的 SystemClock.elapsedRealtime 锚点。 */
        val anchoredAtMs: Long = 0L,
    ) {
        /** 渲染时刻的推算播放位置（播放中按速度外推，钳制在时长内）。 */
        fun displayPositionAt(elapsedRealtimeMs: Long): Long {
            if (durationMs <= 0) return 0
            val base =
                if (playing && anchoredAtMs > 0) {
                    positionMs + ((elapsedRealtimeMs - anchoredAtMs) * playbackSpeed).toLong()
                } else {
                    positionMs
                }
            return base.coerceIn(0, durationMs)
        }
    }

    @Volatile
    var nowPlaying: NowPlaying? = null
        private set

    @Volatile
    var accessGranted: Boolean = false

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val progressListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /** 每次媒体快照采样（含播放进度推进）均回调，供 CarPlay 进度同步与 Seek 检测使用，不影响桌面 UI 重绘节流。 */
    fun addProgressListener(listener: () -> Unit) {
        progressListeners.add(listener)
    }

    fun removeProgressListener(listener: () -> Unit) {
        progressListeners.remove(listener)
    }

    fun publish(value: NowPlaying?) {
        val old = nowPlaying
        nowPlaying = value
        val trackChanged =
            old?.title != value?.title ||
                old?.artist != value?.artist ||
                old?.playing != value?.playing ||
                old?.pkg != value?.pkg
        val visualChanged =
            trackChanged ||
                old?.art !== value?.art ||
                old?.durationMs != value?.durationMs
        if (trackChanged) {
            VirtualLauncher.logSink?.invoke(
                "MEDIA: " + (
                    value?.let { "${it.title ?: "?"} - ${it.artist ?: "?"} playing=${it.playing}" }
                        ?: "无活跃会话"
                ),
            )
        }
        if (visualChanged) {
            listeners.forEach { runCatching { it() } }
        }
        progressListeners.forEach { runCatching { it() } }
    }

    /** 重同步钩子（服务连接时安装）：UI 乐观更新后调用以拉取真实状态。 */
    @Volatile
    var resyncHook: (() -> Unit)? = null

    /** 定向播放控制钩子（优先直控当前活跃 MediaController，避免误控其它应用）。 */
    @Volatile
    var controlHook: ((ControlAction) -> Boolean)? = null

    fun requestResync() {
        resyncHook?.invoke()
    }

    fun dispatchControl(action: ControlAction): Boolean = controlHook?.invoke(action) == true
}
