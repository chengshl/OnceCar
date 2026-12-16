package io.github.shaonialife.cardeck.input

import android.content.Context
import io.github.shaonialife.cardeck.input.TouchReports.Contact
import io.github.shaonialife.cardeck.launcher.CardGesture
import io.github.shaonialife.cardeck.launcher.DefaultMapPrefs
import io.github.shaonialife.cardeck.launcher.LetterboxHintController
import io.github.shaonialife.cardeck.launcher.VirtualLauncher
import io.github.shaonialife.cardeck.launcher.resolveCardGesture
import io.github.shaonialife.cardeck.render.CARD_MARGIN_PX
import io.github.shaonialife.cardeck.shizuku.CarInputClient
import io.github.shaonialife.cardeck.util.Bg
import java.util.concurrent.Executors

/**
 * 触摸路由：把车机 hidSendReport 触点注入到车机侧虚拟屏（隐形屏模式）。
 *
 * 特性：
 * - 单线程串行队列 + MOVE 合并（onContactAsync），防止事件读取线程阻塞与拖拽滞后；
 * - per-slot 多指分派（主指走单指手势与分屏把手检测，副指直注同屏支持双指缩放）；
 * - 完整保留 E5 安全区适配、HID 坐标归一化、窗口全屏按钮与固定右侧卡片坐标映射。
 */
object TouchRouter {
    /** 诊断日志出口（由 MainActivity 接到文件日志）。 */
    @Volatile
    var logSink: ((String) -> Unit)? = null

    private var diagAt = 0L

    private fun diag(message: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - diagAt < 1000L) return
        diagAt = now
        logSink?.invoke("TOUCH: $message")
    }

    @Volatile
    private var pressed = false

    /** 主指（首指）slot：双指缩放时副指直通聚合注入，主指保留全部单指手势逻辑。 */
    private var pressedSlot = -1

    /** per-slot 会话表（slot → displayId）：每个槽位各自独立的拖拽会话。 */
    private val pressedSlots = HashMap<Int, Int>()
    private val lastRawContact = HashMap<Int, Contact>()

    @Volatile
    private var pressedDisplay = -1
    private var failStreak = 0

    /** 叠加卡片手势状态（卡片命中后独占触摸，不再注入应用）。 */
    @Volatile
    private var overlayPressed = false

    /** The maximize/restore control owns its full gesture; no underlying app tap leaks. */
    private var windowToggleSlot = -1
    private var windowToggleDragged = false
    private var windowToggleX = 0
    private var windowToggleY = 0
    private val windowToggleSuppressedSlots = HashSet<Int>()

    /** 分屏把手粘性路由状态（命中把手条后整条触摸流固定路由应用屏）。 */
    @Volatile
    private var splitHandlePressed = false

    // 车机触摸坐标（通告视图坐标系，如 1160×540）→ 流坐标（缩放后 1450×674）的换算系数。
    @Volatile
    private var coordScaleX = 1f

    @Volatile
    private var coordScaleY = 1f

    @Volatile
    private var normalizedCanvasW = 0

    @Volatile
    private var normalizedCanvasH = 0

    /** 会话建立时设置：视图（车机通告 display）尺寸 → 流（编码/虚拟屏）尺寸。 */
    fun setCoordinateScale(
        viewW: Int,
        viewH: Int,
        streamW: Int,
        streamH: Int,
        hidMaxX: Int? = null,
        hidMaxY: Int? = null,
    ) {
        val normalize =
            hidMaxX != null && hidMaxY != null &&
                hidMaxX > 0 && hidMaxY > 0 && streamW > 0 && streamH > 0
        coordScaleX =
            if (normalize) {
                streamW.toFloat() / hidMaxX!!
            } else if (viewW > 0) {
                streamW.toFloat() / viewW
            } else {
                1f
            }
        coordScaleY =
            if (normalize) {
                streamH.toFloat() / hidMaxY!!
            } else if (viewH > 0) {
                streamH.toFloat() / viewH
            } else {
                1f
            }
        normalizedCanvasW = if (normalize) streamW else 0
        normalizedCanvasH = if (normalize) streamH else 0
    }

    private val touchExecutor =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "touch-inject").apply { isDaemon = true }
        }

    private val queueLock = Any()
    private val queue = ArrayDeque<Contact>()
    private var draining = false

    /**
     * 异步投递触点（串行保序 + 同 slot MOVE 合并；调用方线程立即返回）。
     */
    fun onContactAsync(
        context: Context,
        contact: Contact,
    ) {
        val ctx = context.applicationContext
        synchronized(queueLock) {
            enqueueContact(queue, contact)
            if (!draining) {
                draining = true
                touchExecutor.execute { drain(ctx) }
            }
        }
    }

    private fun drain(ctx: Context) {
        while (true) {
            val c =
                synchronized(queueLock) {
                    queue.removeFirstOrNull() ?: run {
                        draining = false
                        null
                    }
                } ?: return
            try {
                onContact(ctx, c)
            } catch (t: Throwable) {
                logSink?.invoke("TOUCH: onContact 异常 ${t.message}")
            }
        }
    }

    fun onContact(
        context: Context,
        rawContact: Contact,
    ) {
        // Receivers may clear coordinates on UP; release at the last real position.
        val contact = if (!rawContact.down && rawContact.xPixels == 0 && rawContact.yPixels == 0) {
            lastRawContact[rawContact.slot]?.copy(down = false) ?: return
        } else rawContact
        if (contact.down) lastRawContact[contact.slot] = contact else lastRawContact.remove(contact.slot)
        val scaledX = (contact.xPixels * coordScaleX).toInt().coerceAtLeast(0)
        val scaledY = (contact.yPixels * coordScaleY).toInt().coerceAtLeast(0)
        val px = if (normalizedCanvasW > 0) scaledX.coerceAtMost(normalizedCanvasW - 1) else scaledX
        val py = if (normalizedCanvasH > 0) scaledY.coerceAtMost(normalizedCanvasH - 1) else scaledY

        // Keep the entire button gesture (including extra fingers) away from the app.
        val toggleLauncher = VirtualLauncher
        if (contact.slot in windowToggleSuppressedSlots) {
            if (!contact.down) windowToggleSuppressedSlots.remove(contact.slot)
            return
        }
        if (windowToggleSlot >= 0) {
            if (contact.slot != windowToggleSlot) {
                if (contact.down) windowToggleSuppressedSlots.add(contact.slot)
                return
            }
            val dx = px - windowToggleX
            val dy = py - windowToggleY
            if (toggleLauncher.windowToggleVisible()) {
                val slop = toggleLauncher.windowToggleDragSlop()
                if (!windowToggleDragged && dx.toFloat() * dx + dy.toFloat() * dy >= slop * slop) {
                    windowToggleDragged = true
                }
                if (windowToggleDragged) {
                    toggleLauncher.moveWindowToggle(dx.toFloat(), dy.toFloat())
                    windowToggleX = px
                    windowToggleY = py
                }
            }
            if (!contact.down) {
                windowToggleSlot = -1
                if (windowToggleDragged) {
                    toggleLauncher.saveWindowTogglePosition()
                } else if (toggleLauncher.windowToggleHit(px.toFloat(), py.toFloat())) {
                    tapHandler.post { toggleLauncher.toggleWindowFullscreen() }
                }
                windowToggleDragged = false
            }
            return
        }

        val isPrimaryOrFirst = pressedSlots.isEmpty() || contact.slot == pressedSlot

        if (isPrimaryOrFirst) {
            // 叠加卡片（「强制横屏未生效」提示）优先消费触摸
            run {
                val visible = LetterboxHintController.isVisible()
                val hit = visible && LetterboxHintController.contains(px.toFloat(), py.toFloat())
                when (resolveCardGesture(visible, overlayPressed, contact.down, hit, appGestureActive = pressed)) {
                    CardGesture.NOT_HANDLED -> overlayPressed = false
                    CardGesture.CONSUME -> {
                        overlayPressed = contact.down
                        return
                    }
                    CardGesture.TAP -> {
                        overlayPressed = false
                        LetterboxHintController.onTap()
                        return
                    }
                }
            }
        }

        val launcher = VirtualLauncher
        val dockW = launcher.dockWidthPx

        if (contact.down && pressedSlots.isEmpty() && !pressed && !overlayPressed &&
            launcher.windowToggleHit(px.toFloat(), py.toFloat())
        ) {
            cancelMapTileTap()
            windowToggleSlot = contact.slot
            windowToggleDragged = false
            windowToggleX = px
            windowToggleY = py
            return
        }


        if (dockW <= 0 || launcher.appDisplayId < 0 || launcher.dockDisplayId < 0) return
        var svc = CarInputClient.service
        if (svc == null) {
            Bg.run("touch-rebind") { CarInputClient.ensure(context) }
            svc = CarInputClient.service
        }
        if (svc == null) {
            failStreak++
            if (failStreak == 1 || failStreak % 200 == 0) {
                diag(
                    "注入服务不可用（连续 $failStreak 次，后台重绑中；" +
                        "若持续失效请打开 Shizuku App 或在系统设置中允许其后台运行）",
                )
            }
            return
        }
        failStreak = 0

        var inDock: Boolean
        var targetDisplay = -1
        var localX = 0
        var localY = 0
        var routedToMap = false

        val handlePin =
            isPrimaryOrFirst &&
                (
                    splitHandlePressed ||
                        (contact.down && !pressed && launcher.dashHandleHit(px.toFloat(), py.toFloat()))
                )
        val pinnedPoint =
            if (handlePin) {
                null
            } else {
                launcher.pinnedTouchCoordinates(
                    px,
                    py,
                    clamp = pressedSlots[contact.slot] == launcher.pinnedDisplayId,
                )
            }
        if (launcher.windowAppExpanded && launcher.standaloneAppVisible) {
            inDock = false
            targetDisplay = launcher.activeAppDisplayId()
            val scale = launcher.activeAppScale().coerceAtLeast(1f)
            val (appW, appH) =
                launcher.hintDisplaySize(targetDisplay)
                    ?: ((launcher.appAreaWidth * scale).toInt() to (launcher.appAreaHeight * scale).toInt())
            localX =
                (px.toLong() * appW / launcher.streamWidthPx.coerceAtLeast(1))
                    .toInt()
                    .coerceIn(0, (appW - 1).coerceAtLeast(0))
            localY =
                (py.toLong() * appH / launcher.streamHeightPx.coerceAtLeast(1))
                    .toInt()
                    .coerceIn(0, (appH - 1).coerceAtLeast(0))
        } else if (launcher.windowMapExpanded && launcher.mapFullscreen && launcher.mapDisplayId >= 0) {
            inDock = false
            targetDisplay = launcher.mapDisplayId
            val (mapW, mapH) =
                launcher.hintDisplaySize(targetDisplay)
                    ?: (launcher.appAreaWidth to launcher.appAreaHeight)
            localX =
                (px.toLong() * mapW / launcher.streamWidthPx.coerceAtLeast(1))
                    .toInt()
                    .coerceIn(0, (mapW - 1).coerceAtLeast(0))
            localY =
                (py.toLong() * mapH / launcher.streamHeightPx.coerceAtLeast(1))
                    .toInt()
                    .coerceIn(0, (mapH - 1).coerceAtLeast(0))
            routedToMap = true
        } else if (handlePin) {
            splitHandlePressed = contact.down
            inDock = false
            targetDisplay =
                if (launcher.gridDisplayId >= 0) launcher.gridDisplayId else launcher.activeAppDisplayId()
            if (launcher.dockAtBottom) {
                localX = px
                localY = py
            } else {
                val scale = launcher.gridScale().coerceAtLeast(1f)
                localX = ((px - dockW) * scale).toInt()
                localY = (py * scale).toInt()
            }
        } else if (pinnedPoint != null) {
            inDock = false
            targetDisplay = launcher.pinnedDisplayId
            localX = pinnedPoint.first
            localY = pinnedPoint.second
        } else if (launcher.dockAtBottom) {
            val appH = launcher.appHeightPx
            inDock = py >= appH
            if (!inDock &&
                launcher.mapDisplayId >= 0 &&
                (launcher.mapFullscreen || launcher.dashboardMode) &&
                launcher.tileSlideFraction <= 0.01f &&
                px < launcher.appAreaWidth &&
                (
                    launcher.mapFullscreen ||
                        (py >= CARD_MARGIN_PX && py < CARD_MARGIN_PX + launcher.mapTileHeight)
                )
            ) {
                inDock = false
                targetDisplay = launcher.mapDisplayId
                localX = px
                localY = if (launcher.mapFullscreen) py else py - CARD_MARGIN_PX
                routedToMap = true
            }
            if (!routedToMap) {
                targetDisplay = if (inDock) launcher.dockDisplayId else launcher.appDisplayId
                localX = px
                localY = if (inDock) py - appH else py
            }
        } else {
            inDock = px < dockW
            if (!inDock &&
                launcher.mapDisplayId >= 0 &&
                (launcher.mapFullscreen || launcher.dashboardMode) &&
                launcher.tileSlideFraction <= 0.01f
            ) {
                val tileX = px - dockW
                val tileVisibleW = if (launcher.mapFullscreen) Int.MAX_VALUE else launcher.mapTileWidth
                val xStart = if (launcher.mapFullscreen) 0 else CARD_MARGIN_PX
                val yStart = if (launcher.mapFullscreen) 0 else launcher.mapTileTopPx
                val insideY =
                    launcher.mapFullscreen ||
                        (py >= yStart && py < yStart + launcher.mapTileHeight)
                if (tileX >= xStart && tileX < xStart + tileVisibleW && insideY) {
                    inDock = false
                    targetDisplay = launcher.mapDisplayId
                    localX = tileX - xStart
                    localY = py - yStart
                    routedToMap = true
                }
            }
            if (!routedToMap) {
                targetDisplay = if (inDock) launcher.dockDisplayId else launcher.activeAppDisplayId()
                val scale = if (inDock) 1f else launcher.activeAppScale().coerceAtLeast(1f)
                localX = if (inDock) px else ((px - dockW) * scale).toInt()
                localY = (py * scale).toInt()
            }
        }
        if (targetDisplay < 0) {
            diag("目标屏无效 dock=${launcher.dockDisplayId} app=${launcher.appDisplayId}")
            return
        }

        val fitted = launcher.standaloneFit
        val fittingMap =
            launcher.mapFullscreen && !launcher.windowMapExpanded &&
                targetDisplay == launcher.mapDisplayId
        val fittingApp =
            targetDisplay != launcher.pinnedDisplayId && targetDisplay == launcher.activeAppDisplayId() &&
                !launcher.dashboardMode && !launcher.windowAppExpanded
        if (fitted != null && !inDock && (fittingMap || fittingApp)) {
            if (!fitted.contains(px, py) && !pressedSlots.containsKey(contact.slot)) {
                return
            }
            val mapped =
                fitted.unmap(
                    px.coerceIn(fitted.left, fitted.left + fitted.width - 1),
                    py.coerceIn(fitted.top, fitted.top + fitted.height - 1),
                    launcher.appAreaWidth,
                    launcher.appAreaHeight,
                )
            val targetScale = if (fittingMap) 1f else launcher.activeAppScale().coerceAtLeast(1f)
            localX = (mapped.first * targetScale).toInt()
            localY = (mapped.second * targetScale).toInt()
        }

        try {
            val known = pressedSlots.containsKey(contact.slot)
            if (!known) {
                if (!contact.down) return
                if (pressedSlots.isNotEmpty()) {
                    // 副指按下：双指缩放两指必须同屏
                    val anchorDisplay = pressedSlots.values.first()
                    if (targetDisplay != anchorDisplay) return
                    cancelMapTileTap()
                    tapDragSlot = pressedSlot
                    val ok = svc.pointerDown(contact.slot, targetDisplay, localX, localY)
                    if (ok) pressedSlots[contact.slot] = targetDisplay
                    logSink?.invoke("TOUCH: secondary pointer slot=${contact.slot} display=$targetDisplay accepted=$ok")
                    return
                }
            } else if (contact.slot != pressedSlot) {
                // 副指 MOVE / UP 直注本指流
                val prev = pressedSlots[contact.slot] ?: return
                if (!contact.down) {
                    svc.pointerUp(contact.slot, prev, localX, localY)
                    pressedSlots.remove(contact.slot)
                    return
                }
                if (targetDisplay != prev) return
                svc.pointerMove(contact.slot, targetDisplay, localX, localY)
                return
            }

            // 首指（主指）状态机
            val ok: Boolean =
                when {
                    contact.down && !pressed -> {
                        val accepted = svc.pointerDown(contact.slot, targetDisplay, localX, localY)
                        if (accepted) {
                            pressed = true
                            pressedSlot = contact.slot
                            pressedSlots[contact.slot] = targetDisplay
                            pressedDisplay = targetDisplay
                        }
                        accepted
                    }

                    contact.down && pressedDisplay != targetDisplay -> {
                        runCatching { svc.pointerUp(contact.slot, pressedDisplay, 0, 0) }
                        pressed = false
                        pressedSlot = -1
                        pressedSlots.remove(contact.slot)
                        pressedDisplay = -1
                        val accepted = svc.pointerDown(contact.slot, targetDisplay, localX, localY)
                        if (accepted) {
                            pressed = true
                            pressedSlot = contact.slot
                            pressedSlots[contact.slot] = targetDisplay
                            pressedDisplay = targetDisplay
                        }
                        accepted
                    }

                    contact.down -> svc.pointerMove(contact.slot, targetDisplay, localX, localY)

                    else -> {
                        val old = pressedSlots.remove(contact.slot) ?: pressedDisplay
                        pressed = false
                        pressedSlot = -1
                        pressedDisplay = -1
                        if (old >= 0) svc.pointerUp(contact.slot, old, localX, localY) else true
                    }
                }
            if (!ok) {
                diag(
                    "注入被拒 disp=$targetDisplay ($localX,$localY) " +
                        "down=${contact.down} pressed=$pressed pressedDisplay=$pressedDisplay",
                )
            } else if (contact.down) {
                diag("注入OK disp=$targetDisplay ($localX,$localY)")
            }
        } catch (e: Exception) {
            diag("注入异常：${e.message}")
        }

        if (contact.slot == pressedSlot || (!contact.down && pressedSlots.isEmpty())) {
            val tileHit =
                !inDock &&
                    targetDisplay == launcher.mapDisplayId &&
                    launcher.dashboardMode &&
                    !launcher.mapFullscreen
            updateMapTileTap(
                context.applicationContext,
                launcher,
                contact,
                tileHit,
                if (launcher.dockAtBottom) px - CARD_MARGIN_PX else px - dockW,
                py,
            )
        }
    }

    fun reset() {
        synchronized(queueLock) {
            queue.clear()
        }
        pressed = false
        pressedSlot = -1
        pressedDisplay = -1
        pressedSlots.clear()
        lastRawContact.clear()
        overlayPressed = false
        windowToggleSlot = -1
        windowToggleDragged = false
        windowToggleSuppressedSlots.clear()
        splitHandlePressed = false
        cancelMapTileTap()
        tapDragSlot = -1
        coordScaleX = 1f
        coordScaleY = 1f
        normalizedCanvasW = 0
        normalizedCanvasH = 0
        failStreak = 0
    }

    // ---- 仪表盘地图 tile「快速点按 → 全屏地图」检测 ----
    private const val TAP_MAX_MS = 400L
    private const val TAP_MAX_MOVE_PX = 30
    private const val TAP_CONFIRM_MS = 300L
    private val tapHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var tapArmSlot = -1
    private var tapDragSlot = -1
    private var tapDownAt = 0L
    private var tapX = 0
    private var tapY = 0
    private var tapConfirm: Runnable? = null

    private fun updateMapTileTap(
        context: Context,
        launcher: VirtualLauncher,
        contact: Contact,
        inTile: Boolean,
        tileX: Int,
        streamY: Int,
    ) {
        val now = android.os.SystemClock.uptimeMillis()
        if (!launcher.dashboardMode || launcher.mapFullscreen) {
            cancelMapTileTap()
            return
        }
        if (contact.down) {
            if (inTile && tapConfirm != null) {
                cancelMapTileTap()
                return
            }
            if (tapArmSlot < 0 && inTile && tapDragSlot < 0) {
                tapArmSlot = contact.slot
                tapDownAt = now
                tapX = tileX
                tapY = streamY
            } else if (tapArmSlot >= 0 &&
                (
                    !inTile ||
                        contact.slot != tapArmSlot ||
                        kotlin.math.abs(tileX - tapX) + kotlin.math.abs(streamY - tapY) > TAP_MAX_MOVE_PX
                )
            ) {
                tapDragSlot = tapArmSlot
                cancelMapTileTap()
            }
        } else {
            if (tapDragSlot >= 0) {
                if (contact.slot == tapDragSlot) tapDragSlot = -1
                return
            }
            if (tapArmSlot >= 0 && contact.slot == tapArmSlot) {
                val ok =
                    inTile &&
                        now - tapDownAt <= TAP_MAX_MS &&
                        kotlin.math.abs(tileX - tapX) + kotlin.math.abs(streamY - tapY) <= TAP_MAX_MOVE_PX
                cancelMapTileTap()
                if (ok) {
                    tapConfirm =
                        Runnable {
                            tapConfirm = null
                            if (launcher.dashboardMode && !launcher.mapFullscreen &&
                                DefaultMapPrefs.tapMapCardFullscreen(context)
                            ) {
                                logSink?.invoke("LAUNCHER: 地图卡片点按 → 全屏地图")
                                launcher.setMapFullscreen(true)
                            }
                        }
                    tapHandler.postDelayed(tapConfirm!!, TAP_CONFIRM_MS)
                }
            }
        }
    }

    private fun cancelMapTileTap() {
        tapArmSlot = -1
        tapConfirm?.let { tapHandler.removeCallbacks(it) }
        tapConfirm = null
    }
}

/**
 * 纯函数入队与 MOVE 合并：保留每个 slot 的首条 DOWN，中间连续 MOVE 合并为最新坐标，保留 UP。
 */
internal fun enqueueContact(
    queue: ArrayDeque<Contact>,
    contact: Contact,
) {
    if (contact.down) {
        // Never cross a release or another finger transition.
        val last = queue.lastOrNull()
        val previous = queue.getOrNull(queue.size - 2)
        if (last?.slot == contact.slot && last.down &&
            previous?.slot == contact.slot && previous.down
        ) {
            queue[queue.lastIndex] = contact
            return
        }
    }
    queue.addLast(contact)
}
