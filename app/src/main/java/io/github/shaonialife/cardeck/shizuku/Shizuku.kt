package io.github.shaonialife.cardeck.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import io.github.shaonialife.cardeck.util.Bg
import moe.shizuku.server.IShizukuService
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

/**
 * Shizuku 网关 + shell 执行 + CarInput UserService 绑定。
 * 支持 Shizuku 官方（免 root）、Sui（root 版）及 Shizuku+ 等所有忠实实现（binder-first + 通用权限发现）。
 */
object ShizukuGate {
    enum class State { NOT_INSTALLED, NOT_RUNNING, UNAUTHORIZED, READY }

    /** Shizuku 授权请求码（授权结果回调按它过滤）。 */
    const val PERMISSION_REQUEST_CODE = 101

    /** 默认官方 Shizuku 包名（兜底用）。 */
    const val PACKAGE_NAME = "moe.shizuku.privileged.api"

    /** 生态标准权限：其定义方（packageName）即已安装的服务端实现。 */
    private const val MANAGER_PERMISSION = "moe.shizuku.manager.permission.MANAGER"

    data class Implementation(
        val pkg: String,
        val label: String,
    )

    internal val KNOWN_IMPLEMENTATIONS =
        listOf(
            "moe.shizuku.privileged.api", // Shizuku 官方（免 root）
            "moe.shizuku.privilegedapi", // Sui（root 版，Magisk 模块）
            "af.shizuku.plus.api", // Shizuku+（社区分支）
        )

    fun installed(context: Context): Implementation? {
        val pm = context.packageManager
        runCatching {
            val perm = pm.getPermissionInfo(MANAGER_PERMISSION, 0)
            val pkg = perm.packageName
            if (!pkg.isNullOrBlank() && pkg != context.packageName) {
                val label =
                    runCatching {
                        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                    }.getOrDefault("Shizuku")
                return Implementation(pkg, label)
            }
        }
        return KNOWN_IMPLEMENTATIONS.firstNotNullOfOrNull { pkg ->
            try {
                pm.getPackageInfo(pkg, 0)
                val label =
                    runCatching {
                        pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
                    }.getOrDefault("Shizuku")
                Implementation(pkg, label)
            } catch (_: PackageManager.NameNotFoundException) {
                null
            }
        }
    }

    fun state(context: Context): State {
        val alive =
            try {
                rikka.shizuku.Shizuku.pingBinder()
            } catch (_: Throwable) {
                false
            }
        if (alive) {
            return try {
                if (rikka.shizuku.Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                    State.READY
                } else {
                    State.UNAUTHORIZED
                }
            } catch (_: Throwable) {
                State.NOT_RUNNING
            }
        }
        return if (installed(context) != null) State.NOT_RUNNING else State.NOT_INSTALLED
    }

    fun requestPermission() {
        try {
            rikka.shizuku.Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        } catch (_: Throwable) {
        }
    }

    internal fun guidanceOf(state: State): ShizukuGuidance =
        when (state) {
            State.NOT_INSTALLED ->
                ShizukuGuidance(
                    title = "需要先安装 Shizuku",
                    message =
                        "连接车机依赖 Shizuku 提供的 shell 权限：创建虚拟屏、注入触摸、读取窗口状态都要经过它。\n\n" +
                            "以下任一实现均可：Shizuku（官方，免 root，无线调试启动）、Sui（官方 root 版，Magisk 模块）、" +
                            "Shizuku+（社区分支）。安装并启动服务后，回到这里点「重试检查」。",
                    primaryLabel = null,
                )

            State.NOT_RUNNING ->
                ShizukuGuidance(
                    title = "Shizuku 服务未运行",
                    message =
                        "已安装 Shizuku 系实现，但服务当前没有运行，此时连接会失败（车机没有画面、触摸也不可用）。\n\n" +
                            "请打开对应的 App 启动服务（官方 Shizuku 手机重启后需重新启动；Sui 通常开机自启），" +
                            "然后回来点「重试检查」。",
                    primaryLabel = "打开 Shizuku",
                )

            State.UNAUTHORIZED ->
                ShizukuGuidance(
                    title = "未授权本应用使用 Shizuku",
                    message =
                        "Shizuku 服务已在运行，但本应用还没有获得授权，此时连接会失败（车机没有画面、触摸也不可用）。\n\n" +
                            "点「请求授权」并在弹出的窗口中点「允许」；若之前拒绝过，请到对应 App →「授权应用」里手动允许本应用。",
                    primaryLabel = "请求授权",
                )

            State.READY -> ShizukuGuidance("Shizuku 就绪", "", null)
        }
}

internal data class ShizukuGuidance(
    val title: String,
    val message: String,
    val primaryLabel: String?,
)

/** 以 shell 身份执行命令（等同 adb shell）。 */
object Shell {
    class Result(
        val exitCode: Int,
        val output: String,
    ) {
        val ok: Boolean get() = exitCode == 0
    }

    @Volatile
    var mainThreadViolations: Int = 0
        private set

    @Volatile
    var violationSink: ((String) -> Unit)? = null

    fun exec(
        cmd: String,
        timeoutMs: Long = 6000L,
    ): Result {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            mainThreadViolations++
            violationSink?.invoke(
                "SHELL: ⚠ 主线程调用 shell（第 $mainThreadViolations 次）cmd=${cmd.take(60)}" +
                    "（$timeoutMs ms 上限）——应改用 Bg.run / 后台线程",
            )
        }
        val binder =
            rikka.shizuku.Shizuku.getBinder()
                ?: return Result(-1, "Shizuku 未连接")
        return try {
            val service = IShizukuService.Stub.asInterface(binder)
            val process = service.newProcess(arrayOf("sh", "-c", cmd), null, null)

            Bg.run("shell-stderr") {
                try {
                    process.errorStream.use { pfd ->
                        FileInputStream(pfd.fileDescriptor).readBytes()
                    }
                } catch (_: Exception) {
                }
            }

            val output =
                try {
                    process.inputStream.use { pfd ->
                        FileInputStream(pfd.fileDescriptor).readBytes().decodeToString().trim()
                    }
                } catch (_: Exception) {
                    ""
                }

            if (!process.waitForTimeout(timeoutMs, TimeUnit.MILLISECONDS.toString())) {
                process.destroy()
            }
            val exit =
                try {
                    process.exitValue()
                } catch (_: Exception) {
                    -1
                }
            Result(exit, output)
        } catch (e: Exception) {
            Result(-1, "命令执行失败：${e.message ?: e.javaClass.simpleName}")
        }
    }
}

/** CarInput UserService 的绑定管理：绑定一次后所有触摸/按键注入直连常驻 shell 进程（毫秒级）。 */
object CarInputClient {
    @Volatile
    var service: ICarInput? = null
        private set

    fun awaitReady(
        context: Context,
        timeoutMs: Long = 3_000L,
    ): ICarInput? {
        service?.let { return it }
        ensure(context)
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            service?.let { return it }
            try {
                Thread.sleep(50)
            } catch (_: InterruptedException) {
                return service
            }
            ensure(context)
        }
        return service
    }

    @Volatile
    private var binding = false

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var userServiceArgs: rikka.shizuku.Shizuku.UserServiceArgs? = null

    @Volatile
    var logSink: ((String) -> Unit)? = null

    private var diagAt = 0L

    private fun diag(
        message: String,
        force: Boolean = false,
    ) {
        Log.i(TAG, message)
        val now = SystemClock.uptimeMillis()
        if (!force && now - diagAt < 1_000L) return
        diagAt = now
        logSink?.invoke("SHIZUKU: $message")
    }

    private var binderListenerAdded = false

    fun reapStaleUserServices(): Int {
        val bound = service ?: return 0
        val keepPid =
            try {
                bound.pid()
            } catch (t: Throwable) {
                diag("reap 跳过：pid() 不可用（${t.javaClass.simpleName}）")
                return 0
            }
        val procName = (appContext?.packageName ?: return 0) + ":car_input"
        val ps = Shell.exec("ps -A -o PID,ARGS", 5_000L)
        if (!ps.ok) {
            diag("reap 跳过：ps 失败（${ps.output.take(40)}）")
            return 0
        }
        val stale =
            ps.output
                .lineSequence()
                .mapNotNull { line ->
                    val parts = line.trim().split(Regex("\\s+"), limit = 2)
                    val pid = parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
                    if (parts.getOrNull(1) == procName && pid != keepPid) pid else null
                }.toList()
        if (stale.isEmpty()) return 0
        val killed = stale.count { pid -> Shell.exec("kill -9 $pid", 3_000L).ok }
        diag("已回收 $killed/${stale.size} 个旧版本 UserService 进程（其残留虚拟屏随之释放）", force = true)
        return killed
    }

    fun keyEvent(
        displayId: Int,
        keyCode: Int,
    ): Boolean =
        try {
            service?.keyEvent(displayId, keyCode) ?: false
        } catch (t: Throwable) {
            diag("keyEvent($displayId,$keyCode) 失败：${t.javaClass.simpleName} ${t.message}")
            false
        }

    fun startAudioCapture(
        context: Context,
        sampleRate: Int,
        channelCount: Int,
        frameBytes: Int,
    ): android.os.ParcelFileDescriptor? {
        val bound = service ?: awaitReady(context, timeoutMs = 1_500L) ?: return null
        return try {
            bound.startAudioCapture(sampleRate, channelCount, frameBytes)
        } catch (t: Throwable) {
            diag("startAudioCapture 失败：${t.javaClass.simpleName} ${t.message}", force = true)
            null
        }
    }

    fun stopAudioCapture() {
        try {
            service?.stopAudioCapture()
        } catch (t: Throwable) {
            diag("stopAudioCapture 异常：${t.javaClass.simpleName} ${t.message}")
        }
    }

    fun audioCaptureDiag(): String =
        try {
            service?.audioCaptureDiag() ?: "service=null"
        } catch (t: Throwable) {
            "diag-err:${t.javaClass.simpleName}"
        }

    private val conn =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName?,
                binder: IBinder?,
            ) {
                // 回调在主线程投递：绝不在主线程同步调 ping()，避免跨进程 binder 死锁
                val bound = ICarInput.Stub.asInterface(binder)
                service = bound
                binding = false
                bindingSince = 0L
                Bg.run("shizuku-ping") {
                    val ok =
                        try {
                            bound?.ping() == true
                        } catch (_: Throwable) {
                            false
                        }
                    diag("connected ping=$ok", force = true)
                    if (!ok) {
                        if (service === bound) {
                            service = null
                            binding = false
                        }
                    } else {
                        reapStaleUserServices()
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                diag("service disconnected", force = true)
                service = null
                binding = false
                bindingSince = 0L
            }
        }

    @Volatile
    private var lastBindAttemptAt = 0L

    @Volatile
    private var bindingSince = 0L

    fun ensure(context: Context) {
        val app = context.applicationContext
        appContext = app
        addBinderListeners()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Bg.run("shizuku-bind") { ensureInternal(app) }
            return
        }
        ensureInternal(app)
    }

    private fun addBinderListeners() {
        if (binderListenerAdded) return
        binderListenerAdded = true
        try {
            rikka.shizuku.Shizuku.addBinderReceivedListener {
                diag("Shizuku binder 已就绪——重新绑定 UserService", force = true)
                binding = false
                bindingSince = 0L
                lastBindAttemptAt = 0L
                appContext?.let { Bg.run("shizuku-bind") { ensureInternal(it) } }
            }
            rikka.shizuku.Shizuku.addBinderDeadListener {
                diag("Shizuku binder 断开（服务端退出/重启）——触摸注入暂不可用", force = true)
                service = null
                binding = false
                bindingSince = 0L
            }
        } catch (_: Throwable) {
        }
    }

    private fun ensureInternal(app: Context) {
        if (service != null) return
        val now = SystemClock.uptimeMillis()
        if (now - lastBindAttemptAt < BIND_THROTTLE_MS) return
        if (binding) {
            val waited = if (bindingSince == 0L) 0L else now - bindingSince
            if (!shouldRebind(binding = true, waitedMs = waited, stuckTimeoutMs = BIND_STUCK_TIMEOUT_MS)) {
                return
            }
            binding = false
            diag("绑定等待 ${waited}ms 仍未回调——重新发起（不杀服务进程）", force = true)
        }
        lastBindAttemptAt = now
        val gate = ShizukuGate.state(app)
        if (gate != ShizukuGate.State.READY) {
            diag("绑定暂停：state=$gate")
            return
        }
        binding = true
        bindingSince = now
        try {
            val args =
                userServiceArgs ?: rikka.shizuku.Shizuku
                    .UserServiceArgs(
                        ComponentName(app.packageName, CarInputServiceImpl::class.java.name),
                    ).processNameSuffix("car_input")
                    .debuggable(true)
                    .version(serviceVersion())
                    .also { userServiceArgs = it }
            rikka.shizuku.Shizuku.bindUserService(args, conn)
            diag("bindUserService requested（等待回调，超时 ${BIND_STUCK_TIMEOUT_MS}ms）")
        } catch (e: Throwable) {
            binding = false
            bindingSince = 0L
            diag("bindUserService failed: ${e.message}")
        }
    }

    private fun serviceVersion(): Int =
        try {
            val pm = appContext?.packageManager ?: return 15

            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(appContext!!.packageName, 0)
            (info.lastUpdateTime / 1000L).toInt()
        } catch (_: Throwable) {
            15
        }

    private const val TAG = "CarInputClient"
    private const val BIND_THROTTLE_MS = 1_500L
    private const val BIND_STUCK_TIMEOUT_MS = 8_000L
}

internal fun shouldRebind(
    binding: Boolean,
    waitedMs: Long,
    stuckTimeoutMs: Long,
): Boolean = !binding || waitedMs >= stuckTimeoutMs
