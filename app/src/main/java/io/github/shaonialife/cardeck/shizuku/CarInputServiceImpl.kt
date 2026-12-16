package io.github.shaonialife.cardeck.shizuku

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.input.InputManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Shizuku UserService 实现：运行在常驻 shell 进程（uid 2000），
 * 负责虚拟屏创建/保活、多指触摸与旋钮按键注入。
 */
class CarInputServiceImpl(
    private val context: Context,
) : ICarInput.Stub() {
    /**
     * 僵尸自清（治本，2026-10-16）：Shizuku 按「组件+进程名+版本(APK lastUpdateTime)」复用
     * 常驻 UserService 进程。重装 APK 后旧版本进程既不受 force-stop 影响、Shizuku 也不回收；
     * 而它创建的虚拟屏只有它自己能释放。周期性比对 lastUpdateTime，过期自尽交系统回收进程。
     */
    private val startupLastUpdateTime: Long =
        runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        }.getOrDefault(-1L)

    private val shellContext: Context by lazy {
        try {
            context.createPackageContext("com.android.shell", 0)
        } catch (t: Throwable) {
            fileLog("createPackageContext(com.android.shell) 失败：$t，回退本 app context")
            context
        }
    }

    init {
        fileLog("service start: pkg=${context.packageName} lastUpdate=$startupLastUpdateTime pid=${android.os.Process.myPid()}")
        Thread({
            while (true) {
                try {
                    Thread.sleep(STALE_CHECK_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                val now =
                    runCatching {
                        @Suppress("DEPRECATION")
                        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
                    }.getOrDefault(-1L)
                if (startupLastUpdateTime > 0 && now > 0 && now != startupLastUpdateTime) {
                    runCatching { stopAudioCapture() }
                    fileLog(
                        "stale self-reap: lastUpdateTime $startupLastUpdateTime -> $now，" +
                            "exiting pid=${android.os.Process.myPid()}（其持有的虚拟屏随进程回收）",
                    )
                    android.os.Process.killProcess(android.os.Process.myPid())
                    return@Thread
                }
            }
        }, "carinput-stale-check").apply {
            isDaemon = true
            start()
        }
    }

    // ---- per-display 电源保活（锁屏/息屏时保持虚拟屏交互态，无遮罩层）----

    private val displayWakeLocks = HashMap<Int, PowerManager.WakeLock>()

    private object DisplayPowerApi {
        val newWakeLock3: Method? =
            runCatching {
                PowerManager::class.java.getMethod(
                    "newWakeLock",
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    Int::class.javaPrimitiveType,
                )
            }.getOrNull()
        val isInteractiveInt: Method? =
            runCatching {
                PowerManager::class.java.getMethod("isInteractive", Int::class.javaPrimitiveType)
            }.getOrNull()
        val wakeUp4: Method? =
            runCatching {
                PowerManager::class.java.getMethod(
                    "wakeUp",
                    Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java,
                    Int::class.javaPrimitiveType,
                )
            }.getOrNull()
        val available: Boolean get() = newWakeLock3 != null
    }

    /** SCREEN_BRIGHT_WAKE_LOCK（常量值 10，per-display 语义下使虚拟屏保持唤醒）。 */
    private val screenBrightLevel = 10

    private val powerManager: PowerManager? by lazy {
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    }

    private val displayManagerProxy: Any? by lazy {
        runCatching {
            val binder =
                Class
                    .forName("android.os.ServiceManager")
                    .getMethod("getService", String::class.java)
                    .invoke(null, "display") as IBinder
            Class
                .forName("android.hardware.display.IDisplayManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        }.onFailure { fileLog("IDisplayManager 代理创建失败：${it.message}") }.getOrNull()
    }

    private val requestDisplayPowerMethod: Method? by lazy {
        displayManagerProxy?.javaClass?.methods?.firstOrNull { it.name == "requestDisplayPower" }
    }

    init {
        if (DisplayPowerApi.available) {
            runCatching {
                val receiver =
                    object : BroadcastReceiver() {
                        override fun onReceive(
                            receiverContext: Context?,
                            intent: Intent?,
                        ) {
                            kickAllDisplaysAwake("SCREEN_OFF")
                            scheduleDelayedKicks()
                        }
                    }
                val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
                if (Build.VERSION.SDK_INT >= 33) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    context.registerReceiver(receiver, filter)
                }
                fileLog("per-display 保活就绪：SCREEN_OFF 补唤醒已注册")
            }.onFailure { fileLog("SCREEN_OFF 注册失败（锁仍生效）: $it") }
            runCatching { startDisplayStateWatchdog() }
                .onFailure { fileLog("看门狗启动失败（锁仍生效）: $it") }
        }
    }

    private fun startDisplayStateWatchdog() {
        if (!watchdogStarted.compareAndSet(false, true)) return
        Thread({
            val dm =
                runCatching {
                    shellContext.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
                }.getOrNull()
            if (dm == null) {
                watchdogStarted.set(false)
                return@Thread
            }
            while (true) {
                try {
                    Thread.sleep(WATCHDOG_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                val ids = synchronized(displayWakeLocks) { displayWakeLocks.keys.toList() }
                if (ids.isEmpty()) continue
                for (id in ids) {
                    val state = runCatching { dm.getDisplay(id)?.state }.getOrNull()
                    if (state == Display.STATE_OFF || state == Display.STATE_DOZE) {
                        fileLog("看门狗 #$id state=$state——补踢唤醒")
                        runCatching { kickDisplayAwake(id, "watchdog state=$state") }
                    }
                }
            }
        }, "carinput-display-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    private fun keepDisplayAwake(
        displayId: Int,
        reason: String,
    ): Boolean {
        if (displayId < 0) return false
        val pm = powerManager ?: return false
        val newWakeLock = DisplayPowerApi.newWakeLock3 ?: return false
        synchronized(displayWakeLocks) {
            if (displayWakeLocks.containsKey(displayId)) return true
            val lock =
                try {
                    newWakeLock.invoke(pm, screenBrightLevel, "OnceCar:vd", displayId) as? PowerManager.WakeLock
                } catch (t: Throwable) {
                    fileLog("vd #$displayId per-display wakeLock 获取失败（$reason）: $t")
                    null
                } ?: return false
            lock.setReferenceCounted(false)
            try {
                lock.acquire()
            } catch (t: Throwable) {
                fileLog("vd #$displayId per-display wakeLock acquire 失败（$reason）: $t")
                return false
            }
            displayWakeLocks[displayId] = lock
        }
        fileLog("vd #$displayId per-display 亮屏锁已持有（$reason）")
        wakeDisplayIfNotInteractive(displayId, reason)
        return true
    }

    private fun wakeDisplayIfNotInteractive(
        displayId: Int,
        reason: String,
    ) {
        val pm = powerManager ?: return
        val interactive =
            DisplayPowerApi.isInteractiveInt?.let { probe ->
                runCatching { probe.invoke(pm, displayId) as? Boolean }.getOrNull()
            }
        if (interactive == true) return
        kickDisplayAwake(displayId, reason)
    }

    private fun kickAllDisplaysAwake(reason: String) {
        val ids = synchronized(displayWakeLocks) { displayWakeLocks.keys.toList() }
        ids.forEach { id -> kickDisplayAwake(id, reason) }
    }

    private fun kickDisplayAwake(
        displayId: Int,
        reason: String,
    ) {
        val viaDisplayManager = requestDisplayPower(displayId, REQUEST_POWER_STATE_ON)
        if (viaDisplayManager != true) {
            val pm = powerManager ?: return
            val wakeUp = DisplayPowerApi.wakeUp4 ?: return
            runCatching {
                wakeUp.invoke(pm, SystemClock.uptimeMillis(), 2, "OnceCar:vd", displayId)
            }.onFailure {
                fileLog("vd #$displayId wakeUp 失败（$reason）: $it")
            }
        }
    }

    private fun requestDisplayPower(
        displayId: Int,
        state: Int,
    ): Boolean? {
        val proxy = displayManagerProxy ?: return null
        val method = requestDisplayPowerMethod ?: return null
        return try {
            method.invoke(proxy, displayId, state)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun scheduleDelayedKicks() {
        val handler = Handler(Looper.getMainLooper())
        listOf(1_000L, 3_000L, 8_000L).forEach { delayMs ->
            handler.postDelayed({
                val ids = synchronized(displayWakeLocks) { displayWakeLocks.keys.toList() }
                ids.forEach { id ->
                    runCatching { kickDisplayAwake(id, "SCREEN_OFF+$delayMs") }
                }
            }, delayMs)
        }
    }

    private fun releaseDisplayKeepAwake(displayId: Int) {
        synchronized(displayWakeLocks) {
            displayWakeLocks.remove(displayId)?.let { lock ->
                runCatching { if (lock.isHeld) lock.release() }
                fileLog("vd #$displayId per-display 亮屏锁已释放")
            }
        }
    }

    // ---- 输入注入（多指触控 + 旋钮方向键）----

    private class Injector(
        val receiver: Any,
        val method: Method,
    )

    private val injector: Injector? by lazy {
        val im =
            try {
                context.getSystemService(Context.INPUT_SERVICE) as? InputManager
            } catch (t: Throwable) {
                Log.d(TAG, "probe getSystemService(INPUT_SERVICE) 异常", t)
                null
            }
        if (im != null) {
            val m = findInjectMethod(im.javaClass.methods)
            if (m != null) return@lazy Injector(im, m)
        }
        try {
            val cls = Class.forName("android.hardware.input.InputManagerGlobal")
            val global = cls.getMethod("getInstance").invoke(null)
            val m = findInjectMethod(cls.methods)
            if (m != null) return@lazy Injector(global, m)
        } catch (t: Throwable) {
            Log.d(TAG, "probe InputManagerGlobal 异常", t)
        }
        null
    }

    private fun findInjectMethod(methods: Array<Method>): Method? =
        methods.firstOrNull {
            it.name == "injectInputEvent" &&
                it.parameterTypes.size >= 2 &&
                it.parameterTypes[0] == InputEvent::class.java &&
                it.parameterTypes[1] == Integer.TYPE
        }

    private val setDisplayIdMethod: Method? by lazy {
        (InputEvent::class.java.methods + MotionEvent::class.java.methods)
            .firstOrNull { it.name == "setDisplayId" && it.parameterTypes.size == 1 }
    }

    private var injectFailLogged = false

    private fun inject(
        event: InputEvent,
        displayId: Int,
        // AOSP InputManager: ASYNC=0, WAIT_FOR_RESULT=1, WAIT_FOR_FINISHED=2
        mode: Int = 2,
    ): Boolean {
        val inj = injector
        if (inj == null) {
            recycle(event)
            return false
        }
        return try {
            setDisplayIdMethod?.invoke(event, displayId)
            val m = inj.method
            val result: Boolean =
                when {
                    m.parameterTypes.size == 2 -> m.invoke(inj.receiver, event, mode) as Boolean
                    m.parameterTypes[2] == java.lang.Long.TYPE -> m.invoke(inj.receiver, event, mode, 0L) as Boolean
                    else -> m.invoke(inj.receiver, event, mode, displayId) as Boolean
                }
            if (!result && !injectFailLogged) {
                injectFailLogged = true
                Log.d(TAG, "injectInputEvent 返回 false method=$m")
            }
            result
        } catch (t: Throwable) {
            if (!injectFailLogged) {
                injectFailLogged = true
                Log.d(TAG, "inject 异常 method=${inj.method}", t)
            }
            false
        } finally {
            recycle(event)
        }
    }

    private fun recycle(event: InputEvent) {
        (event as? MotionEvent)?.recycle()
    }

    override fun keyEvent(
        displayId: Int,
        keyCode: Int,
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        if (!inject(down, displayId, 2)) return false
        val up = KeyEvent(now, now + 24, KeyEvent.ACTION_UP, keyCode, 0)
        return inject(up, displayId, 2)
    }

    @Suppress("DEPRECATION")
    private fun build(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float,
    ): MotionEvent? =
        try {
            val e =
                MotionEvent.obtain(
                    downTime,
                    eventTime,
                    action,
                    x,
                    y,
                    1f,
                    1f,
                    0,
                    1f,
                    1f,
                    0,
                    0,
                )
            e.setSource(InputDevice.SOURCE_TOUCHSCREEN)
            e
        } catch (t: Throwable) {
            Log.d(TAG, "build MotionEvent 异常", t)
            null
        }

    override fun tap(
        displayId: Int,
        x: Int,
        y: Int,
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val down = build(now, now, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat()) ?: return false
        if (!inject(down, displayId, 2)) return false
        val up = build(now, now + 50, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat()) ?: return false
        return inject(up, displayId, 2)
    }

    override fun swipe(
        displayId: Int,
        startX: Int,
        startY: Int,
        endX: Int,
        endY: Int,
        durationMs: Int,
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val duration = durationMs.coerceIn(50, 1500)
        val down = build(now, now, MotionEvent.ACTION_DOWN, startX.toFloat(), startY.toFloat()) ?: return false
        if (!inject(down, displayId, 2)) return false
        val steps = 8
        for (i in 1 until steps) {
            val t = duration * i / steps
            val ix = startX + (endX - startX) * i / steps
            val iy = startY + (endY - startY) * i / steps
            val move = build(now, now + t, MotionEvent.ACTION_MOVE, ix.toFloat(), iy.toFloat()) ?: return false
            if (!inject(move, displayId, 0)) return false
        }
        val up = build(now, now + duration, MotionEvent.ACTION_UP, endX.toFloat(), endY.toFloat()) ?: return false
        return inject(up, displayId, 2)
    }

    private class SlotDrag(
        val slot: Int,
        var downTime: Long,
        var displayId: Int,
        var x: Float,
        var y: Float,
    )

    private val slotDrags = HashMap<Int, SlotDrag>()
    private var resyncCount = 0
    private var streamDownTime = 0L

    @Synchronized
    override fun pointerDown(slot: Int, displayId: Int, x: Int, y: Int): Boolean {
        if (slotDrags.isNotEmpty() && slotDrags.values.any { it.displayId != displayId }) return false
        if (slotDrags.containsKey(slot)) return true
        val now = SystemClock.uptimeMillis()
        val first = slotDrags.isEmpty()
        if (first) streamDownTime = now
        slotDrags[slot] = SlotDrag(slot, now, displayId, x.toFloat(), y.toFloat())
        val event = buildMulti(now, if (first) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN, slot)
        val ok = event != null && inject(event, displayId, 2)
        if (!ok) {
            slotDrags.remove(slot)
            if (slotDrags.isEmpty()) streamDownTime = 0L
        }
        return ok
    }

    @Synchronized
    override fun pointerMove(slot: Int, displayId: Int, x: Int, y: Int): Boolean {
        val drag = slotDrags[slot] ?: return false
        if (drag.displayId != displayId) return false
        val now = SystemClock.uptimeMillis()
        drag.x = x.toFloat()
        drag.y = y.toFloat()
        val event = buildMulti(now, MotionEvent.ACTION_MOVE, slot) ?: return false
        if (inject(event, displayId, 0)) return true
        if (slotDrags.size != 1) return false
        streamDownTime = now
        drag.downTime = now
        val down = buildMulti(now, MotionEvent.ACTION_DOWN, slot) ?: return false
        if (!inject(down, displayId, 2)) return false
        val move = buildMulti(SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, slot) ?: return false
        val ok = inject(move, displayId, 0)
        if (ok) {
            resyncCount += 1
            fileLog("TOUCH: 注入流断——已自动重发 DOWN 重建（第 $resyncCount 次）")
        }
        return ok
    }

    @Synchronized
    override fun pointerUp(slot: Int, displayId: Int, x: Int, y: Int): Boolean {
        val drag = slotDrags[slot] ?: return false
        if (drag.displayId != displayId) return false
        drag.x = x.toFloat()
        drag.y = y.toFloat()
        val action = if (slotDrags.size > 1) MotionEvent.ACTION_POINTER_UP else MotionEvent.ACTION_UP
        val event = buildMulti(SystemClock.uptimeMillis(), action, slot)
        val ok = event != null && inject(event, displayId, 2)
        slotDrags.remove(slot)
        if (slotDrags.isEmpty()) streamDownTime = 0L
        return ok
    }

    @Suppress("DEPRECATION")
    private fun buildMulti(
        now: Long,
        action: Int,
        actionSlot: Int,
    ): MotionEvent? {
        val entries = slotDrags.entries.sortedBy { it.key }
        val n = entries.size
        if (n == 0) return null
        val props = Array(n) { MotionEvent.PointerProperties() }
        val coords = Array(n) { MotionEvent.PointerCoords() }
        var slotIndex = -1
        entries.forEachIndexed { i, (slot, drag) ->
            props[i].id = slot
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER
            coords[i].x = drag.x
            coords[i].y = drag.y
            coords[i].pressure = 1f
            coords[i].size = 1f
            coords[i].toolMajor = 40f
            coords[i].toolMinor = 40f
            coords[i].touchMajor = 40f
            coords[i].touchMinor = 40f
            if (slot == actionSlot) slotIndex = i
        }
        val downTime = streamDownTime.takeIf { it > 0L } ?: entries.minOf { it.value.downTime }
        val args =
            buildMultiMotionObtainArgs(
                downTime = downTime,
                eventTime = now,
                action = action,
                pointerCount = n,
                actionIndex = slotIndex,
            )
        return MotionEvent
            .obtain(
                args.downTime,
                args.eventTime,
                args.action,
                args.pointerCount,
                props,
                coords,
                args.metaState,
                args.buttonState,
                args.xPrecision,
                args.yPrecision,
                args.deviceId,
                args.edgeFlags,
                args.source,
                args.flags,
            ).apply { setSource(args.source) }
    }

    // ---- 受信虚拟屏 ----

    private val virtualDisplays = HashMap<Int, android.hardware.display.VirtualDisplay>()

    private val imePolicyLocal: Int by lazy {
        val value =
            try {
                Class
                    .forName("android.view.WindowManager")
                    .getField("DISPLAY_IME_POLICY_LOCAL")
                    .getInt(null)
            } catch (t: Throwable) {
                fileLog("DISPLAY_IME_POLICY_LOCAL 反射失败，回退 AOSP 值 0：$t")
                0
            }
        fileLog("DISPLAY_IME_POLICY_LOCAL=$value")
        value
    }

    private val windowManagerProxy: Any? by lazy {
        try {
            val binder =
                Class
                    .forName("android.os.ServiceManager")
                    .getMethod("getService", String::class.java)
                    .invoke(null, "window")
            Class
                .forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        } catch (t: Throwable) {
            fileLog("IWindowManager 反射失败（IME 策略将不生效）：$t")
            null
        }
    }

    private fun applyImePolicyLocal(displayId: Int) {
        val proxy = windowManagerProxy ?: return
        try {
            proxy.javaClass
                .getMethod("setDisplayImePolicy", Integer.TYPE, Integer.TYPE)
                .invoke(proxy, displayId, imePolicyLocal)
            val readBack =
                runCatching {
                    proxy.javaClass
                        .getMethod("getDisplayImePolicy", Integer.TYPE)
                        .invoke(proxy, displayId)
                }.getOrNull()
            fileLog("setDisplayImePolicy($displayId, LOCAL=$imePolicyLocal) ok, 读回=$readBack")
        } catch (t: Throwable) {
            fileLog("setDisplayImePolicy($displayId, LOCAL=$imePolicyLocal) 失败：$t")
        }
    }

    private fun fileLog(message: String) {
        try {
            java.io.FileWriter("/data/local/tmp/carinput_svc.log", true).use { w ->
                w
                    .append(
                        android.text.format.DateFormat
                            .format("HH:mm:ss.SSS", System.currentTimeMillis())
                            .toString(),
                    ).append(' ')
                    .append(message)
                    .append('\n')
            }
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("WrongConstant")
    override fun createDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        trusted: Boolean,
    ): Int {
        return try {
            fileLog("createDisplay $name ${width}x$height@$dpi start")
            val dm = shellContext.getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            val baseFlags =
                (if (trusted) FLAG_TRUSTED or android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC else 0) or
                    FLAG_SUPPORTS_TOUCH or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or
                    android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            // 三级降级（锁屏独立显示组 + ALWAYS_UNLOCKED → 独立组 → 基础 flags），兼容不同 ROM 权限授权
            val kind = if (trusted) "受信" else "非受信"
            val vd =
                createVirtualDisplayAttempt(
                    dm,
                    name,
                    width,
                    height,
                    dpi,
                    surface,
                    baseFlags or FLAG_OWN_DISPLAY_GROUP or FLAG_ALWAYS_UNLOCKED,
                    "$kind+独立组+ALWAYS_UNLOCKED",
                )
                    ?: createVirtualDisplayAttempt(
                        dm,
                        name,
                        width,
                        height,
                        dpi,
                        surface,
                        baseFlags or FLAG_OWN_DISPLAY_GROUP,
                        "$kind+独立组",
                    )
                    ?: createVirtualDisplayAttempt(dm, name, width, height, dpi, surface, baseFlags, kind)
            val id = vd?.display?.displayId ?: -1
            fileLog("createVirtualDisplay -> vd=$vd id=$id")
            if (vd == null || id < 0) {
                Log.w(TAG, "createDisplay $name -> null")
                return -1
            }
            synchronized(virtualDisplays) { virtualDisplays[id] = vd }
            if (trusted) applyImePolicyLocal(id)
            keepDisplayAwake(id, "create $name")
            Log.i(TAG, "createDisplay $name id=$id size=${width}x$height@$dpi")
            id
        } catch (t: Throwable) {
            fileLog("createDisplay $name failed: $t")
            Log.w(TAG, "createDisplay $name failed: $t")
            -1
        }
    }

    private fun createVirtualDisplayAttempt(
        dm: android.hardware.display.DisplayManager,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface,
        flags: Int,
        label: String,
    ): android.hardware.display.VirtualDisplay? =
        try {
            fileLog("createDisplay($name) $label flags=0x${flags.toString(16)}")
            dm.createVirtualDisplay(name, width, height, dpi, surface, flags, null, null)
        } catch (t: Throwable) {
            fileLog("createDisplay($name) $label 异常：$t")
            null
        }

    override fun resizeDisplay(
        displayId: Int,
        width: Int,
        height: Int,
        dpi: Int,
    ): Boolean {
        val vd = synchronized(virtualDisplays) { virtualDisplays[displayId] } ?: return false
        return try {
            vd.resize(width, height, dpi)
            Log.i(TAG, "resizeDisplay id=$displayId -> ${width}x$height@$dpi")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "resizeDisplay $displayId failed: $t")
            false
        }
    }

    override fun releaseDisplay(displayId: Int): Boolean {
        val vd = synchronized(virtualDisplays) { virtualDisplays.remove(displayId) }
        if (vd == null) {
            fileLog("releaseDisplay id=$displayId -> 非本进程持有（跨进程无法释放）")
            return false
        }
        releaseDisplayKeepAwake(displayId)
        return try {
            vd.release()
            Log.i(TAG, "releaseDisplay id=$displayId")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "releaseDisplay $displayId failed: $t")
            false
        }
    }

    override fun ping(): Boolean = injector != null

    override fun diag(): String =
        "injector=" + (injector?.let { "${it.receiver.javaClass.name} ${it.method}" } ?: "null") +
            " setDisplayId=${setDisplayIdMethod != null}" +
            " awakeDisplays=${synchronized(displayWakeLocks) { displayWakeLocks.keys.sorted() }}"

    override fun pid(): Int = android.os.Process.myPid()

    // ---- Shell 侧 REMOTE_SUBMIX 音频采集 + AIDL 管道自愈 ----

    private val audioLock = Any()
    private val audioGeneration = AtomicLong(0L)
    private var submixRecord: AudioRecord? = null
    private var submixWriteEnd: ParcelFileDescriptor? = null
    private var submixThread: Thread? = null

    @Volatile
    private var submixSampleRate: Int = 0

    @Volatile
    private var submixChunksWritten: Long = 0L

    @Volatile
    private var submixNonZeroChunks: Long = 0L

    @Volatile
    private var submixBytesWritten: Long = 0L

    @Volatile
    private var submixLastError: String = "none"

    @SuppressLint("MissingPermission", "WrongConstant")
    override fun startAudioCapture(
        sampleRate: Int,
        channelCount: Int,
        frameBytes: Int,
    ): ParcelFileDescriptor? {
        val safeRate = sampleRate.coerceIn(8_000, 96_000)
        val safeChannels = if (channelCount == 1) 1 else 2
        val safeFrameBytes = frameBytes.coerceIn(256, 32_768)
        synchronized(audioLock) {
            stopAudioCaptureLocked("restart")
            val generation = audioGeneration.incrementAndGet()
            submixSampleRate = safeRate
            submixChunksWritten = 0L
            submixNonZeroChunks = 0L
            submixBytesWritten = 0L
            submixLastError = "starting"

            val channelMask =
                if (safeChannels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            val minBuf = AudioRecord.getMinBufferSize(safeRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            val bufferSize = maxOf(if (minBuf > 0) minBuf * 2 else safeFrameBytes * 4, safeFrameBytes * 8)
            var recorder: AudioRecord? = null
            var readEnd: ParcelFileDescriptor? = null
            var writeEnd: ParcelFileDescriptor? = null
            try {
                val audioFormat =
                    AudioFormat
                        .Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(safeRate)
                        .setChannelMask(channelMask)
                        .build()
                recorder =
                    AudioRecord
                        .Builder()
                        .setContext(shellContext)
                        .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                        .setAudioFormat(audioFormat)
                        .setBufferSizeInBytes(bufferSize)
                        .build()
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    submixLastError = "AudioRecord state=${recorder.state}"
                    fileLog("AUDIO submix init failed: $submixLastError")
                    runCatching { recorder.release() }
                    return null
                }
                val pipe = ParcelFileDescriptor.createPipe()
                readEnd = pipe[0]
                writeEnd = pipe[1]
                recorder.startRecording()

                submixRecord = recorder
                submixWriteEnd = writeEnd
                submixLastError = "running"
                val activeRecorder = recorder
                val activeWriteEnd = writeEnd
                val worker =
                    Thread(
                        {
                            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                            val chunk = ByteArray(safeFrameBytes)
                            val out = FileOutputStream(activeWriteEnd.fileDescriptor)
                            var consecutiveErrors = 0
                            try {
                                while (audioGeneration.get() == generation) {
                                    val read = activeRecorder.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING)
                                    if (read < 0) {
                                        consecutiveErrors++
                                        if (consecutiveErrors >= 20) {
                                            submixLastError = "read error=$read"
                                            fileLog("AUDIO submix read aborted: $submixLastError")
                                            break
                                        }
                                        continue
                                    }
                                    if (read == 0) continue
                                    consecutiveErrors = 0
                                    out.write(chunk, 0, read)
                                    submixChunksWritten++
                                    submixBytesWritten += read
                                    if (chunkHasNonZero(chunk, read)) {
                                        submixNonZeroChunks++
                                    }
                                }
                            } catch (error: IOException) {
                                if (audioGeneration.get() == generation) {
                                    submixLastError = "pipe broken: ${error.message}"
                                    fileLog("AUDIO submix pipe broken (auto-reaping AudioRecord): ${error.message}")
                                }
                            } catch (error: Throwable) {
                                if (audioGeneration.get() == generation) {
                                    submixLastError = "pump error: ${error.javaClass.simpleName}: ${error.message}"
                                    fileLog("AUDIO submix pump failed: $submixLastError")
                                }
                            } finally {
                                synchronized(audioLock) {
                                    if (audioGeneration.get() == generation) {
                                        stopAudioCaptureLocked("pump-exit")
                                    }
                                }
                            }
                        },
                        "carinput-submix-pump-$generation",
                    ).apply {
                        isDaemon = true
                        start()
                    }
                submixThread = worker
                fileLog("AUDIO submix started gen=$generation ${safeRate}Hz ${safeChannels}ch frame=${safeFrameBytes}B buf=${bufferSize}B")
                return readEnd
            } catch (error: Throwable) {
                submixLastError = "${error.javaClass.simpleName}: ${error.message}"
                fileLog("AUDIO submix start exception: $submixLastError")
                runCatching { recorder?.stop() }
                runCatching { recorder?.release() }
                runCatching { readEnd?.close() }
                runCatching { writeEnd?.close() }
                submixRecord = null
                submixWriteEnd = null
                submixThread = null
                return null
            }
        }
    }

    override fun stopAudioCapture() {
        synchronized(audioLock) {
            stopAudioCaptureLocked("client-stop")
        }
    }

    override fun audioCaptureDiag(): String =
        "active=${submixRecord != null} sr=$submixSampleRate chunks=$submixChunksWritten " +
            "nonZero=$submixNonZeroChunks bytes=$submixBytesWritten err=$submixLastError"

    private fun stopAudioCaptureLocked(reason: String) {
        val hadActive = submixRecord != null || submixWriteEnd != null
        audioGeneration.incrementAndGet()
        val rec = submixRecord
        val writeFd = submixWriteEnd
        val worker = submixThread
        submixRecord = null
        submixWriteEnd = null
        submixThread = null
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
        runCatching { writeFd?.close() }
        runCatching { worker?.interrupt() }
        if (hadActive) {
            if (submixLastError == "running") submixLastError = "stopped($reason)"
            fileLog("AUDIO submix stopped reason=$reason chunks=$submixChunksWritten nonZero=$submixNonZeroChunks bytes=$submixBytesWritten")
        }
    }

    private fun chunkHasNonZero(
        data: ByteArray,
        length: Int,
    ): Boolean {
        for (i in 0 until length) {
            if (data[i] != 0.toByte()) return true
        }
        return false
    }

    companion object {
        private const val TAG = "CarInputSvc"
        private const val STALE_CHECK_INTERVAL_MS = 15_000L
        private const val WATCHDOG_INTERVAL_MS = 3_000L
        private const val REQUEST_POWER_STATE_ON = 2

        /** VIRTUAL_DISPLAY_FLAG_TRUSTED（@hide；AOSP 定义 = 1 << 10 = 0x400）。 */
        private const val FLAG_TRUSTED = 1 shl 10

        /** VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH（@hide；AOSP 定义 = 1 << 6 = 0x40）。 */
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6

        /** VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL（@hide；AOSP 定义 = 1 << 8）。 */
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8

        /** VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP（@hide；AOSP 定义 = 1 << 11 = 0x800）。 */
        private const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11

        /** VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED（@hide；AOSP 定义 = 1 << 12 = 0x1000）。 */
        private const val FLAG_ALWAYS_UNLOCKED = 1 shl 12

        private val watchdogStarted = AtomicBoolean(false)
    }
}

/**
 * 14 参 [MotionEvent.obtain] 的纯值参数包：显式按名固定 `xPrecision`/`yPrecision`/`edgeFlags`/`source`/`flags`，
 * 禁止把 `displayId` 错传到第 14 参 `flags`（Android 15 system_server 校验 MotionFlags 失败会触发 SIGABRT 软重启）。
 * `displayId` 必须仅在 [CarInputServiceImpl.inject] 中经 `setDisplayId` 设置。
 */
internal data class MultiMotionObtainArgs(
    val downTime: Long,
    val eventTime: Long,
    val action: Int,
    val pointerCount: Int,
    val metaState: Int,
    val buttonState: Int,
    val xPrecision: Float,
    val yPrecision: Float,
    val deviceId: Int,
    val edgeFlags: Int,
    val source: Int,
    val flags: Int,
)

internal fun buildMultiMotionObtainArgs(
    downTime: Long,
    eventTime: Long,
    action: Int,
    pointerCount: Int,
    actionIndex: Int,
): MultiMotionObtainArgs {
    val actionFinal =
        when (action) {
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_POINTER_UP,
            -> action or (actionIndex.coerceAtLeast(0) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            else -> action
        }
    return MultiMotionObtainArgs(
        downTime = downTime,
        eventTime = eventTime,
        action = actionFinal,
        pointerCount = pointerCount,
        metaState = 0,
        buttonState = 0,
        xPrecision = 1f,
        yPrecision = 1f,
        deviceId = 0,
        edgeFlags = 0,
        source = InputDevice.SOURCE_TOUCHSCREEN,
        flags = 0,
    )
}

