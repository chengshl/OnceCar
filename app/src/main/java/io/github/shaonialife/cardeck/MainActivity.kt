package io.github.shaonialife.cardeck

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import io.github.shaonialife.cardeck.bt.BtProfiles
import io.github.shaonialife.cardeck.bt.TargetDevicePrefs
import io.github.shaonialife.cardeck.input.TouchRouter
import io.github.shaonialife.cardeck.launcher.CarPlayDisplayScope
import io.github.shaonialife.cardeck.launcher.VirtualLauncher
import io.github.shaonialife.cardeck.launcher.settings.AppOrientationCompat
import io.github.shaonialife.cardeck.legal.DisclaimerDialog
import io.github.shaonialife.cardeck.legal.DisclaimerPrefs
import io.github.shaonialife.cardeck.legal.needsDisclaimerAtLaunch
import io.github.shaonialife.cardeck.media.NotificationAccess
import io.github.shaonialife.cardeck.service.CarPlayService
import io.github.shaonialife.cardeck.session.PeerOnceCarDetector
import io.github.shaonialife.cardeck.shizuku.CarInputClient
import io.github.shaonialife.cardeck.shizuku.Shell
import io.github.shaonialife.cardeck.shizuku.ShizukuGate
import io.github.shaonialife.cardeck.ui.DarkMessageDialog
import io.github.shaonialife.cardeck.ui.ExportResultDialog
import io.github.shaonialife.cardeck.ui.PanelWindow
import io.github.shaonialife.cardeck.ui.WallpaperStore
import io.github.shaonialife.cardeck.ui.phone.CarConfigFragment
import io.github.shaonialife.cardeck.ui.phone.ConnectFragment
import io.github.shaonialife.cardeck.ui.phone.DiagnosticsFragment
import io.github.shaonialife.cardeck.ui.phone.EnvSnapshot
import io.github.shaonialife.cardeck.ui.phone.HeroState
import io.github.shaonialife.cardeck.ui.phone.PhoneUiFormatter
import io.github.shaonialife.cardeck.ui.phone.PhoneUiHost
import io.github.shaonialife.cardeck.util.Bg
import io.github.shaonialife.cardeck.util.LogExporter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * OnceCar 手机侧主宿主（纯黑 OLED 3-Tab 架构：连接 / 车机 / 诊断）。
 *
 * 会话管线与日志缓冲由进程级 [SessionController] 持有；
 * 本 Activity 保持 configChanges 不重建，通过 show/hide 切换 3 个常驻 Fragment，
 * 横屏时底栏自动转为左侧 68dp Navigation Rail。
 * 遮罩层（ScreenDimmer）已彻底移除，保留 E5 私有在线更新通道与音频选项。
 */
class MainActivity :
    AppCompatActivity(),
    PhoneUiHost {
    private companion object {
        const val KEY_DISCLAIMER_DEADLINE = "disclaimer_deadline"
        const val KEY_ACTIVE_TAB = "active_tab"
        const val TAB_CONNECT = 0
        const val TAB_CAR = 1
        const val TAB_DIAG = 2
        const val TAG_CONNECT = "tab_connect"
        const val TAG_CAR = "tab_car"
        const val TAG_DIAG = "tab_diag"
    }

    private lateinit var rootNavLayout: LinearLayout
    private lateinit var navDivider: View
    private lateinit var navBar: LinearLayout
    private lateinit var snackbar: TextView

    private lateinit var navIcons: List<ImageView>
    private lateinit var navLabels: List<TextView>
    private lateinit var navDots: List<View>

    private lateinit var connectFragment: ConnectFragment
    private lateinit var carConfigFragment: CarConfigFragment
    private lateinit var diagnosticsFragment: DiagnosticsFragment

    private var activeTab = TAB_CONNECT

    // ---- 运行态对账（1s 轮询 SessionController）----
    private var heroState: HeroState = HeroState.IDLE
    private var connectedAt = 0L
    private var lastSentFrames = 0L
    private var currentFps = 0L
    private var hotspotSsid: String = ""
    private var shellStateCache: String = "（点击「刷新」读取）"
    private var startupCheckRunning = false
    private var pendingResidualDisplays: List<Pair<Int, String>>? = null

    private var disclaimerDeadlineAt = 0L
    private var activeDisclaimer: AlertDialog? = null
    private var wifiJoinDialog: AlertDialog? = null
    private var hotspotPresetDialog: AlertDialog? = null
    private var shellStateDialog: AlertDialog? = null

    private var shizukuPermissionListener: rikka.shizuku.Shizuku.OnRequestPermissionResultListener? = null
    private var pendingShizukuThenConnect = false

    private val pendingStartAfterBtPermission = AtomicBoolean(false)
    private val pendingStartAfterLocationPermission = AtomicBoolean(false)
    private val pendingStartAfterProjection = AtomicBoolean(false)
    private val peerConflictCheckInFlight = AtomicBoolean(false)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var snackRunnable: Runnable? = null

    private val heroTick: Runnable =
        object : Runnable {
            override fun run() {
                if (isFinishing || isDestroyed) return
                tickState()
                mainHandler.postDelayed(this, 1_000L)
            }
        }

    private val uiHintSinkRef: (String) -> Unit = { message ->
        runOnUiThread { if (!isFinishing && !isDestroyed) showSnack(message, 6_000L) }
    }

    private val logListener: (String) -> Unit = { line ->
        runOnUiThread {
            if (!isFinishing && !isDestroyed && ::diagnosticsFragment.isInitialized) {
                diagnosticsFragment.appendConsole(line)
            }
        }
    }

    private val ssidSink: (String) -> Unit = { ssid ->
        runOnUiThread {
            hotspotSsid = ssid
            hotspotPresetDialog?.findViewById<EditText>(R.id.dialogSsidInput)?.setText(ssid)
            renderActiveTabs()
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            log("BLUETOOTH_CONNECT 授权: $granted")
            renderActiveTabs()
            if (granted && pendingStartAfterBtPermission.compareAndSet(true, false)) {
                beginConnectFlow()
            }
        }

    private val locationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            log("ACCESS_FINE_LOCATION 授权: $granted")
            renderActiveTabs()
            if (granted && pendingStartAfterLocationPermission.compareAndSet(true, false)) {
                beginConnectFlow()
            }
        }

    private val wallpaperPicker =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri == null) {
                log("WALLPAPER: 未选择图片")
                return@registerForActivityResult
            }
            val ok = WallpaperStore.setFromUri(this, uri)
            log(
                "WALLPAPER: ${if (ok) "壁纸已更新（会话进行中约 1 秒内上车；下次连接自动生效）" else "保存失败"}",
            )
            showSnack(if (ok) "壁纸已更新" else "保存失败")
            if (::carConfigFragment.isInitialized) carConfigFragment.render()
        }

    private val audioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            log("MODE: RECORD_AUDIO 授权: $granted（音频通道需要）")
        }

    private val projectionLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val data = result.data
            if (result.resultCode != RESULT_OK || data == null) {
                log("MODE: 投屏权限被拒绝（车机侧声音不可用）")
                return@registerForActivityResult
            }
            CarPlayService.pendingProjectionResult = result.resultCode to data
            CarPlayService.start(this)
            log("MODE: ✓ 投屏权限已授予（重启手机后需重新授权）")
            Bg.run("audio-late-start") {
                val deadline = SystemClock.uptimeMillis() + 5_000L
                while (SystemClock.uptimeMillis() < deadline) {
                    if (CarPlayService.mediaProjection != null) break
                    Thread.sleep(200)
                }
                if (CarPlayService.mediaProjection == null) {
                    log("MODE: 投影 5 秒未就绪（服务异常？），音频通道本次未启动")
                    return@run
                }
                SessionController.maybeStartAudioNow(applicationContext)
                if (pendingStartAfterProjection.compareAndSet(true, false)) {
                    startConnectionNow()
                }
            }
        }

    // ---- 目标车机弹窗状态 ----
    private var targetPicker: AlertDialog? = null
    private var targetPickerReceiver: BroadcastReceiver? = null
    private val scannedTargets = LinkedHashMap<String, TargetPickerEntry>()
    private var pendingBondAddress: String? = null
    private var pendingTargetScan = false

    private data class TargetPickerEntry(
        val address: String,
        val name: String,
        val rssi: Int,
        val bonded: Boolean,
    )

    private val targetScanPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            log("BT-SCAN: BLUETOOTH_SCAN 授权: $granted")
            if (granted && pendingTargetScan) {
                pendingTargetScan = false
                targetPicker?.let { startTargetScan(it) }
            } else if (!granted) {
                pendingTargetScan = false
                targetPicker?.let {
                    updatePickerStatus("未授予「附近的设备」权限——无法扫描；可到系统设置授权后重开本弹窗", warn = true)
                    pickerToast("未授予「附近的设备」权限——无法扫描附近设备")
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)


        disclaimerDeadlineAt = savedInstanceState?.getLong(KEY_DISCLAIMER_DEADLINE, 0L) ?: 0L
        activeTab = savedInstanceState?.getInt(KEY_ACTIVE_TAB, TAB_CONNECT) ?: TAB_CONNECT

        rootNavLayout = findViewById(R.id.rootNavLayout)
        navDivider = findViewById(R.id.navDivider)
        navBar = findViewById(R.id.navBar)
        snackbar = findViewById(R.id.snackbar)

        navIcons =
            listOf(
                findViewById(R.id.navIconConnect),
                findViewById(R.id.navIconCar),
                findViewById(R.id.navIconDiag),
            )
        navLabels =
            listOf(
                findViewById(R.id.navLabelConnect),
                findViewById(R.id.navLabelCar),
                findViewById(R.id.navLabelDiag),
            )
        navDots =
            listOf(
                findViewById(R.id.navDotConnect),
                findViewById(R.id.navDotCar),
                findViewById(R.id.navDotDiag),
            )

        findViewById<View>(R.id.navTabConnect).setOnClickListener { switchTab(TAB_CONNECT) }
        findViewById<View>(R.id.navTabCar).setOnClickListener { switchTab(TAB_CAR) }
        findViewById<View>(R.id.navTabDiag).setOnClickListener { switchTab(TAB_DIAG) }

        initFragments()
        applyNavLayout(
            resources.configuration.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE,
        )

        // 旧版暗幕升级自愈：若残留 screen_off_timeout_backup，后台自动恢复一次并清掉键
        restoreLegacyScreenTimeoutIfNeeded()

        val preferences = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (preferences.contains("mode")) preferences.edit().remove("mode").apply()
        SessionController.logEnabled = preferences.getBoolean("logEnabled", true)

        shizukuPermissionListener =
            rikka.shizuku.Shizuku
                .OnRequestPermissionResultListener { requestCode, grantResult ->
                    if (requestCode != ShizukuGate.PERMISSION_REQUEST_CODE) return@OnRequestPermissionResultListener
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val granted = grantResult == PackageManager.PERMISSION_GRANTED
                        log("SHIZUKU: 授权结果 granted=$granted")
                        renderActiveTabs()
                        if (granted) ensureNotificationAccessAsync()
                        if (granted && pendingShizukuThenConnect) {
                            pendingShizukuThenConnect = false
                            beginConnectFlow()
                        } else if (!granted) {
                            showSnack("未获得 Shizuku 授权——连接仍不可用")
                        }
                    }
                }.also {
                    runCatching { rikka.shizuku.Shizuku.addRequestPermissionResultListener(it) }
                }

        SessionController.ensure(this)
        SessionController.logListener = logListener
        SessionController.uiHintSink = uiHintSinkRef
        SessionController.dialogSink = { spec, onChoice ->
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    onChoice(null)
                    return@runOnUiThread
                }
                var answered = false
                val dialog =
                    DarkMessageDialog.show(
                        activity = this,
                        title = spec.title,
                        message = spec.message,
                        actions =
                            listOf(
                                DarkMessageDialog.Action(spec.negative) {
                                    answered = true
                                    if (spec.openWifiSettingsOnNegative) {
                                        runCatching {
                                            startActivity(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS))
                                        }
                                    }
                                    onChoice(false)
                                },
                                DarkMessageDialog.Action(
                                    spec.positive,
                                    DarkMessageDialog.Emphasis.PRIMARY,
                                ) {
                                    answered = true
                                    onChoice(true)
                                },
                            ),
                        onCancel = { if (!answered) onChoice(null) },
                    )
                wifiJoinDialog = dialog
            }
        }
        SessionController.ssidSink = ssidSink

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }

        ensureNotificationAccessAsync()
        TouchRouter.logSink = { line -> log(line) }
        VirtualLauncher.logSink = { line -> log(line) }
        CarInputClient.logSink = { line -> log(line) }

        refreshShellState(startupCheck = true)
        log("${getString(R.string.app_name)} 已就绪（pkg=$packageName，纯黑无遮罩新版界面）")

        if (savedInstanceState == null &&
            needsDisclaimerAtLaunch(
                DisclaimerPrefs.acceptedVersion(this),
                DisclaimerPrefs.CURRENT_VERSION,
            )
        ) {
            showDisclaimer(requireAcceptance = true)
        }
    }

    private fun initFragments() {
        val fm = supportFragmentManager
        connectFragment = (fm.findFragmentByTag(TAG_CONNECT) as? ConnectFragment) ?: ConnectFragment()
        carConfigFragment = (fm.findFragmentByTag(TAG_CAR) as? CarConfigFragment) ?: CarConfigFragment()
        diagnosticsFragment = (fm.findFragmentByTag(TAG_DIAG) as? DiagnosticsFragment) ?: DiagnosticsFragment()

        val tx = fm.beginTransaction()
        if (!connectFragment.isAdded) tx.add(R.id.tabContainer, connectFragment, TAG_CONNECT)
        if (!carConfigFragment.isAdded) tx.add(R.id.tabContainer, carConfigFragment, TAG_CAR)
        if (!diagnosticsFragment.isAdded) tx.add(R.id.tabContainer, diagnosticsFragment, TAG_DIAG)
        tx.commitNow()
        switchTab(activeTab)
    }

    private fun switchTab(index: Int) {
        activeTab = index.coerceIn(TAB_CONNECT, TAB_DIAG)
        val fragments = listOf(connectFragment, carConfigFragment, diagnosticsFragment)
        val tx = supportFragmentManager.beginTransaction()
        fragments.forEachIndexed { i, fragment ->
            if (i == activeTab) tx.show(fragment) else tx.hide(fragment)
        }
        tx.commitAllowingStateLoss()

        val activeColor = getColor(R.color.m3_primary)
        val mutedColor = getColor(R.color.m3_on_var)
        navIcons.forEachIndexed { i, icon ->
            val selected = i == activeTab
            icon.imageTintList = ColorStateList.valueOf(if (selected) activeColor else mutedColor)
            navLabels[i].setTextColor(if (selected) activeColor else mutedColor)
            navLabels[i].setTypeface(
                navLabels[i].typeface,
                if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL,
            )
            navDots[i].visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
        renderActiveTabs()
    }

    private fun applyNavLayout(landscape: Boolean) {
        val density = resources.displayMetrics.density
        val tabContainer = findViewById<View>(R.id.tabContainer)
        val tabs =
            listOf(
                findViewById<LinearLayout>(R.id.navTabConnect),
                findViewById<LinearLayout>(R.id.navTabCar),
                findViewById<LinearLayout>(R.id.navTabDiag),
            )
        if (landscape) {
            rootNavLayout.orientation = LinearLayout.HORIZONTAL
            rootNavLayout.removeAllViews()
            rootNavLayout.addView(navBar)
            rootNavLayout.addView(navDivider)
            rootNavLayout.addView(tabContainer)

            navBar.orientation = LinearLayout.VERTICAL
            navBar.layoutParams = LinearLayout.LayoutParams((68 * density).toInt(), ViewGroup.LayoutParams.MATCH_PARENT)
            navBar.setPadding(0, (10 * density).toInt(), 0, (10 * density).toInt())
            navDivider.layoutParams = LinearLayout.LayoutParams((1 * density).toInt().coerceAtLeast(1), ViewGroup.LayoutParams.MATCH_PARENT)
            tabContainer.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            tabs.forEach { tab ->
                tab.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            (snackbar.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin = (18 * density).toInt()
        } else {
            rootNavLayout.orientation = LinearLayout.VERTICAL
            rootNavLayout.removeAllViews()
            rootNavLayout.addView(tabContainer)
            rootNavLayout.addView(navDivider)
            rootNavLayout.addView(navBar)

            navBar.orientation = LinearLayout.HORIZONTAL
            navBar.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (58 * density).toInt())
            navBar.setPadding((8 * density).toInt(), 0, (8 * density).toInt(), 0)
            navDivider.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (1 * density).toInt().coerceAtLeast(1))
            tabContainer.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            tabs.forEach { tab ->
                tab.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            }
            (snackbar.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin = (72 * density).toInt()
        }
        if (::connectFragment.isInitialized) {
            connectFragment.applyOrientationLayout(landscape)
        }
    }

    private fun restoreLegacyScreenTimeoutIfNeeded() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (prefs.contains("screen_off_timeout_backup") && VirtualLauncher.appDisplayId < 0) {
            val backup = prefs.getInt("screen_off_timeout_backup", 60_000)
            prefs.edit().remove("screen_off_timeout_backup").apply()
            Bg.run("legacy-screen-timeout-restore") {
                if (ShizukuGate.state(this) == ShizukuGate.State.READY) {
                    Shell.exec("settings put system screen_off_timeout $backup")
                }
            }
        }
    }

    private fun tickState() {
        val next =
            when {
                SessionController.isConnectedSession() -> HeroState.CONNECTED
                SessionController.isSessionRunning() || SessionController.sessionStarting.get() -> HeroState.CONNECTING
                else -> HeroState.IDLE
            }
        if (next != heroState) {
            if (next == HeroState.CONNECTED) {
                connectedAt = SystemClock.elapsedRealtime()
                lastSentFrames = SessionController.videoSender?.framesSentTotal ?: 0L
                currentFps = 0L
            }
            heroState = next
        }
        if (heroState == HeroState.CONNECTED) {
            val sent = SessionController.videoSender?.framesSentTotal ?: 0L
            if (sent < lastSentFrames) lastSentFrames = sent
            currentFps = (sent - lastSentFrames).coerceAtLeast(0L)
            lastSentFrames = sent
        }
        renderActiveTabs()
    }

    private fun renderActiveTabs() {
        if (::connectFragment.isInitialized) connectFragment.render()
        if (::carConfigFragment.isInitialized && activeTab == TAB_CAR) carConfigFragment.render()
        if (::diagnosticsFragment.isInitialized && activeTab == TAB_DIAG) diagnosticsFragment.renderStatus()
    }

    // ==================== PhoneUiHost 实现 ====================

    override fun currentHeroState(): HeroState = heroState

    override fun currentEnv(): EnvSnapshot {
        val shizukuState = ShizukuGate.state(this)
        val btGranted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        val btManager = getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager
        val adapter = btManager?.adapter
        val btEnabled =
            try {
                adapter?.isEnabled == true
            } catch (_: SecurityException) {
                true
            }
        val bonded = if (btGranted) bondedDevices() else emptyList()
        val target = TargetDevicePrefs.get(this)
        val targetMissing =
            target != null && btGranted && bonded.none { TargetDevicePrefs.matches(target, it.address) }
        val wifiLocationReady = isWifiLocationReady()
        return EnvSnapshot(
            shizukuState = shizukuState,
            btPermissionGranted = btGranted,
            btEnabled = btEnabled,
            bondedCount = bonded.size,
            targetName = target?.name,
            targetMissing = targetMissing,
            wifiLocationReady = wifiLocationReady,
            notificationAccessGranted = NotificationAccess.granted,
            hotspotSsid = hotspotSsid,
        )
    }

    override fun currentPhaseHint(): String? = SessionController.phaseHint

    override fun currentConnectedElapsedMs(): Long =
        if (heroState == HeroState.CONNECTED) SystemClock.elapsedRealtime() - connectedAt else 0L

    override fun currentScalePercent(): Int = SessionController.activeScalePercent

    override fun currentActualFps(): Long = currentFps

    override fun currentTargetFps(): Int = SessionController.activeTargetFps

    override fun isScreenPausedByCar(): Boolean = SessionController.isScreenPausedByCar()

    override fun currentHotspotSsid(): String = hotspotSsid

    override fun setHotspotSsid(ssid: String) {
        hotspotSsid = ssid.trim()
        renderActiveTabs()
    }

    override fun currentPendingResidualCount(): Int = pendingResidualDisplays?.size ?: 0

    override fun isStartupCheckRunning(): Boolean = startupCheckRunning

    override fun currentShellStateText(): String = shellStateCache

    @Suppress("DEPRECATION")
    override fun currentAppVersionSummary(): String {
        val ver =
            runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
                .getOrNull()
                ?.takeIf { it.isNotBlank() } ?: "?"
        return "v$ver"
    }

    override fun onPrimaryCtaClicked() {
        when (heroState) {
            HeroState.CONNECTED -> promptDisconnect()
            HeroState.IDLE -> beginConnectFlow()
            HeroState.CONNECTING -> promptCancelConnecting()
        }
    }

    private fun beginConnectFlow() {
        ensureShizukuReady {
            ensureBluetoothReady {
                checkPeerConflictBeforeConnect { showAudioChoiceDialog() }
            }
        }
    }

    /** 连接前经 Shizuku 后台检测是否有同机其他 OnceCar 安装包正在活跃运行，防止双开互抢车机与音频权限。 */
    private fun checkPeerConflictBeforeConnect(onProceed: () -> Unit) {
        if (ShizukuGate.state(this) != ShizukuGate.State.READY) {
            onProceed()
            return
        }
        if (!peerConflictCheckInFlight.compareAndSet(false, true)) return
        Bg.run("peer-conflict-check") {
            val conflicts =
                try {
                    val divider = "===ONCECAR_PEER_DISPLAYS==="
                    val res =
                        Shell.exec(
                            "dumpsys activity services CarPlayService; echo \"$divider\"; dumpsys display",
                            2_500L,
                        )
                    if (!res.ok || res.output.isBlank()) {
                        emptyList()
                    } else {
                        val parts = res.output.split(divider, limit = 2)
                        val servicesDump = parts.getOrElse(0) { "" }
                        val displaysDump = parts.getOrElse(1) { "" }
                        PeerOnceCarDetector.detectConflicts(servicesDump, displaysDump, packageName)
                    }
                } catch (_: Exception) {
                    emptyList()
                } finally {
                    peerConflictCheckInFlight.set(false)
                }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (conflicts.isEmpty()) {
                    onProceed()
                } else {
                    promptPeerOnceCarConflict(conflicts, onProceed)
                }
            }
        }
    }

    private fun promptPeerOnceCarConflict(
        conflicts: List<PeerOnceCarDetector.PeerConflict>,
        onProceed: () -> Unit,
    ) {
        val summary =
            conflicts.joinToString("\n") { peer ->
                val reasons =
                    buildList {
                        if (peer.activeService) add("保活服务运行中")
                        if (peer.displays.isNotEmpty()) add("持有 ${peer.displays.size} 块虚拟屏")
                    }.joinToString(" / ")
                "· ${peer.displayName}（${peer.packageName}）：$reasons"
            }
        log("CONFLICT: 连接前检测到本机其他 OnceCar 正在运行 -> ${summary.replace('\n', ';')}")
        DarkMessageDialog.show(
            activity = this,
            title = "检测到本机其他 OnceCar 正在运行",
            message =
                "发现以下同机版本仍在后台活动：\n$summary\n\n" +
                    "同时运行两个 OnceCar 会互相争抢车机蓝牙、热点、虚拟屏与系统投屏音频权限，" +
                    "导致反复断连、无声或「车机 iAP2 无响应」。建议先停止对方再继续。",
            actions =
                listOf(
                    DarkMessageDialog.Action("停止对方并继续", DarkMessageDialog.Emphasis.PRIMARY) {
                        stopPeerPackagesAndProceed(conflicts, onProceed)
                    },
                    DarkMessageDialog.Action("忽略并强制继续") { onProceed() },
                    DarkMessageDialog.Action("取消") {},
                ),
        )
    }

    private fun stopPeerPackagesAndProceed(
        conflicts: List<PeerOnceCarDetector.PeerConflict>,
        onProceed: () -> Unit,
    ) {
        showSnack("正在停止后台冲突版本…")
        Bg.run("stop-peer-oncecar") {
            val stopResults =
                conflicts.map { peer ->
                    peer to Shell.exec("am force-stop ${peer.packageName}", 4_000L)
                }
            try {
                Thread.sleep(200L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            val psOutput = sh("ps -A -o PID,NAME")
            for ((peer, stopRes) in stopResults) {
                val pids = PeerOnceCarDetector.parseCarInputPids(psOutput, peer.packageName)
                for (pid in pids) {
                    Shell.exec("kill $pid", 2_000L)
                }
                log(
                    "CONFLICT: 已请求停止 ${peer.packageName}（force-stop ok=${stopRes.ok}，清理残留 car_input=${pids.size} 个）",
                )
            }
            try {
                Thread.sleep(400L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    onProceed()
                }
            }
        }
    }

    override fun onResidualCleanupClicked() {
        pendingResidualDisplays?.let { promptResidualDisplays(it) }
    }

    override fun onPickTargetClicked() {
        showTargetPicker()
    }

    override fun onTopStatusBadgeClicked() {
        if (heroState == HeroState.CONNECTED) {
            showConnectionDetailsDialog()
        } else {
            onOpenEnvCheckDialog()
        }
    }

    override fun onConnectBottomBarClicked() {
        val env = currentEnv()
        when (heroState) {
            HeroState.CONNECTED -> showConnectionDetailsDialog()
            HeroState.CONNECTING -> showConnectionDetailsDialog()
            HeroState.IDLE -> when {
                !env.shizukuReady -> promptShizukuNotReady(env.shizukuState)
                !env.btPermissionGranted -> {
                    permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                }
                !env.btEnabled -> ensureBluetoothReady {}
                env.targetMissing || env.bondedCount <= 0 -> showTargetPicker()
                !env.wifiLocationReady -> ensureWifiLocationReady {}
                else -> onOpenEnvCheckDialog()
            }
        }
    }

    override fun onOpenHotspotPresetDialog() {
        hotspotPresetDialog?.dismiss()
        val view = layoutInflater.inflate(R.layout.dialog_hotspot_preset, null)
        val env = currentEnv()
        val targetSummary = view.findViewById<TextView>(R.id.dialogTargetSummary)
        val ssidEdit = view.findViewById<EditText>(R.id.dialogSsidInput)
        targetSummary.text =
            env.targetName?.let { "已指定：$it" } ?: "自动选择（已配对 ${env.bondedCount} 台）"
        ssidEdit.setText(hotspotSsid)

        val dialog = AlertDialog.Builder(this).setView(view).create()
        hotspotPresetDialog = dialog

        view.findViewById<View>(R.id.rowDialogTarget).setOnClickListener {
            hotspotSsid = ssidEdit.text.toString().trim()
            dialog.dismiss()
            showTargetPicker()
        }
        view.findViewById<View>(R.id.btnDialogCloseHotspot).setOnClickListener {
            hotspotSsid = ssidEdit.text.toString().trim()
            dialog.dismiss()
            renderActiveTabs()
        }
        view.findViewById<View>(R.id.btnDialogGotoWifi).setOnClickListener {
            hotspotSsid = ssidEdit.text.toString().trim()
            dialog.dismiss()
            onOpenWifiSettingsClicked()
        }
        dialog.setOnDismissListener {
            hotspotSsid = ssidEdit.text.toString().trim()
            hotspotPresetDialog = null
            renderActiveTabs()
        }
        dialog.setOnShowListener { PanelWindow.apply(dialog, this) }
        dialog.show()
    }

    override fun onOpenWifiSettingsClicked() {
        val ssid = hotspotSsid.trim()
        val psk = SessionController.lastWifiPsk
        if (psk != null) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("carplay-wifi", psk))
            showSnack("热点密码已复制（${psk.length} 位）——粘贴到密码框即可")
            log("WiFi: 热点密码已复制到剪贴板，选择 \"$ssid\" 粘贴密码；若提示\"无法访问互联网\"请选择保持连接")
        } else {
            showSnack("暂无热点密码——蓝牙连上后自动获取")
            log("WiFi: 尚未拿到热点密码（需蓝牙会话 0x5703）——打开 WLAN 设置手动选择 \"$ssid\"")
        }
        runCatching {
            startActivity(Intent(android.provider.Settings.ACTION_WIFI_SETTINGS))
        }.onFailure {
            log("WiFi: 无法打开WLAN设置，请手动前往 设置 > WLAN")
        }
    }

    override fun onPickWallpaperClicked() {
        wallpaperPicker.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
        )
    }

    override fun onResetWallpaperClicked() {
        val ok = WallpaperStore.resetToDefault(this)
        log("WALLPAPER: ${if (ok) "已恢复内置默认（CarPlay 官方深色壁纸）" else "恢复失败"}")
        showSnack(if (ok) "已恢复默认壁纸" else "恢复失败")
    }

    override fun onOpenEnvCheckDialog() {
        val env = currentEnv()
        val shizukuLine =
            if (env.shizukuReady) {
                "✓ Shizuku：已就绪（虚拟屏与触摸可用）"
            } else {
                "✗ Shizuku：${ShizukuGate.guidanceOf(env.shizukuState).title}"
            }
        val btLine =
            when {
                !env.btPermissionGranted -> "✗ 蓝牙权限：未授予"
                !env.btEnabled -> "✗ 蓝牙开关：未开启"
                env.targetMissing -> "✗ 目标车机：原目标「${env.targetName}」不在配对列表"
                env.bondedCount <= 0 -> "✗ 蓝牙配对：暂无已配对车机"
                else -> "✓ 蓝牙配对：已配对 ${env.bondedCount} 台（${env.targetChipLabel}）"
            }
        val locLine =
            if (env.wifiLocationReady) {
                "✓ 热点入网环境：就绪"
            } else {
                "✗ 热点入网环境：Android 12 需位置权限与定位服务"
            }
        val mediaLine =
            if (env.notificationAccessGranted) {
                "✓ 通知使用权：已授权（音乐卡歌名可用）"
            } else {
                "• 通知使用权：未确认（Shizuku 就绪时自动补授）"
            }
        val ssidLine =
            if (env.hotspotSsid.isNotBlank()) "• 最近车机热点：${env.hotspotSsid}" else "• 车机热点：蓝牙握手后自动下发"

        val actions = mutableListOf<DarkMessageDialog.Action>()
        if (!env.shizukuReady) {
            actions +=
                DarkMessageDialog.Action("处理 Shizuku", DarkMessageDialog.Emphasis.PRIMARY) {
                    promptShizukuNotReady(env.shizukuState)
                }
        } else if (!env.bluetoothReady) {
            actions +=
                DarkMessageDialog.Action("处理蓝牙", DarkMessageDialog.Emphasis.PRIMARY) {
                    if (!env.btPermissionGranted) {
                        permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                    } else if (!env.btEnabled) {
                        ensureBluetoothReady {}
                    } else {
                        showTargetPicker()
                    }
                }
        } else if (!env.wifiLocationReady) {
            actions +=
                DarkMessageDialog.Action("开启定位", DarkMessageDialog.Emphasis.PRIMARY) {
                    ensureWifiLocationReady {}
                }
        } else {
            actions +=
                DarkMessageDialog.Action("选择目标车机") {
                    showTargetPicker()
                }
        }
        actions += DarkMessageDialog.Action("关闭") {}

        DarkMessageDialog.show(
            activity = this,
            title = "权限与环境自检（${env.coreReadyCount}/${env.coreTotalCount}）",
            message =
                listOf(shizukuLine, btLine, locLine, mediaLine, ssidLine)
                    .joinToString("\n\n"),
            actions = actions,
        )
    }

    override fun onOpenShellStateDialog() {
        shellStateDialog?.dismiss()
        shellStateDialog =
            DarkMessageDialog.show(
                activity = this,
                title = "Shell 全局状态",
                message = shellStateCache,
                actions =
                    listOf(
                        DarkMessageDialog.Action("刷新", DarkMessageDialog.Emphasis.PRIMARY, dismissOnClick = false) {
                            refreshShellState(startupCheck = false)
                        },
                        DarkMessageDialog.Action("复位默认", DarkMessageDialog.Emphasis.DANGER, dismissOnClick = false) {
                            resetShellState()
                        },
                        DarkMessageDialog.Action("关闭") {},
                    ),
            )
        refreshShellState(startupCheck = false)
    }

    override fun onDisclaimerClicked() {
        showDisclaimer(requireAcceptance = false)
    }

    override fun onToggleLogEnabled(enabled: Boolean) {
        SessionController.logEnabled = enabled
        getSharedPreferences("settings", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("logEnabled", enabled)
            .apply()
    }

    override fun onClearLogClicked() {
        SessionController.clearLog()
        showSnack("日志已清空")
    }

    override fun onCopyLogClicked() {
        val text = SessionController.logText()
        if (text.isEmpty()) {
            showSnack("日志为空")
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("OnceCar 日志", text))
        showSnack("已复制 ${text.length} 字符日志")
    }

    override fun onExportLogClicked(all: Boolean) {
        exportLogFile(if (all) LogExporter.Scope.ALL else LogExporter.Scope.CURRENT_SESSION)
    }

    override fun showSnack(
        message: String,
        durationMs: Long,
    ) {
        snackbar.text = message
        snackbar.visibility = View.VISIBLE
        snackbar.translationY = snackbar.height + 60f
        snackbar
            .animate()
            .translationY(0f)
            .setDuration(240L)
            .start()
        snackRunnable?.let { mainHandler.removeCallbacks(it) }
        snackRunnable =
            Runnable {
                snackbar
                    .animate()
                    .translationY(snackbar.height + 60f)
                    .setDuration(240L)
                    .withEndAction { snackbar.visibility = View.GONE }
                    .start()
            }.also { mainHandler.postDelayed(it, durationMs) }
    }

    private fun showConnectionDetailsDialog() {
        val env = currentEnv()
        val ssid = hotspotSsid.ifBlank { "尚未下发（蓝牙握手后自动获取）" }
        val audioRunning =
            SessionController.audioEnabledForSession && SessionController.audioSender?.isRunning == true
        val lines = mutableListOf<String>()
        lines += "状态：${when (heroState) {
            HeroState.CONNECTED -> "已连接（${PhoneUiFormatter.formatDuration(currentConnectedElapsedMs())}）"
            HeroState.CONNECTING -> "正在连接"
            HeroState.IDLE -> "未连接"
        }}"
        lines += "目标车机：${env.targetChipLabel}"
        lines += "车机热点：$ssid"
        if (heroState == HeroState.CONNECTED) {
            lines +=
                if (SessionController.isScreenPausedByCar()) {
                    "视频流：车机当前处于原车/360 界面（会话与音频保持在线）"
                } else {
                    "视频流：缩放 ${SessionController.activeScalePercent}% · $currentFps/${SessionController.activeTargetFps} fps"
                }
            lines += "车机侧声音：${if (audioRunning) "开启" else "关闭（仅视频）"}"
            lines += "保活方式：前台服务 + CPU/WiFi 唤醒锁（无屏幕遮罩）"
        } else if (heroState == HeroState.CONNECTING) {
            lines += "当前阶段：${SessionController.phaseHint ?: "蓝牙 iAP2 握手与热点绑定中"}"
        }
        DarkMessageDialog.show(
            activity = this,
            title = "连接详情",
            message = lines.joinToString("\n\n"),
            actions =
                listOf(
                    DarkMessageDialog.Action("手动连 WLAN") { onOpenWifiSettingsClicked() },
                    DarkMessageDialog.Action("关闭", DarkMessageDialog.Emphasis.PRIMARY) {},
                ),
        )
    }

    // ==================== 连接前置与会话流（保留 E5 音频可选弹窗） ====================

    private fun showAudioChoiceDialog() {
        DarkMessageDialog.show(
            activity = this,
            title = "是否在车机侧播放声音？",
            message =
                "开启后：将通过系统投屏权限捕获手机媒体/导航声音，经 B233 AAC-LC 通路投到车机播放" +
                    "（不开启则车上无声音）。\n\n" +
                    "重要：接下来弹出系统「共享屏幕」窗口时，请务必选择「整个屏幕」" +
                    "（不要选「单个应用」，否则捕获不到 QQ音乐/高德导航声音）。",
            actions =
                listOf(
                    DarkMessageDialog.Action(
                        "仅视频（更流畅）",
                        DarkMessageDialog.Emphasis.PRIMARY,
                    ) { beginWithAudio(enabled = false) },
                    DarkMessageDialog.Action("开启声音") { beginWithAudio(enabled = true) },
                    DarkMessageDialog.Action("取消") {},
                ),
        )
    }

    private fun beginWithAudio(enabled: Boolean) {
        SessionController.audioEnabledForSession = enabled
        if (!enabled) {
            log("MODE: 本次连接仅推视频（未开启车机侧声音）")
            startConnectionNow()
            return
        }
        if (CarPlayService.mediaProjection != null) {
            log("MODE: 已选择开启声音（投屏权限已就绪，使用 PlaybackCapture）")
            startConnectionNow()
            return
        }
        log("MODE: 开启声音需要系统投屏权限（请选择「整个屏幕」）——授权后自动开始连接")
        pendingStartAfterProjection.set(true)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    private fun startConnectionNow() {
        runOnUiThread {
            val gate = ShizukuGate.state(this)
            if (gate != ShizukuGate.State.READY) {
                log("SHIZUKU: 未就绪（$gate）——已阻止本次连接")
                promptShizukuNotReady(gate)
                return@runOnUiThread
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, "android.permission.POST_NOTIFICATIONS") !=
                PackageManager.PERMISSION_GRANTED
            ) {
                permissionLauncher.launch("android.permission.POST_NOTIFICATIONS")
            }
            SessionController.startConnection(this)
        }
    }

    private fun promptCancelConnecting() {
        DarkMessageDialog.show(
            activity = this,
            title = "取消连接？",
            message = "将停止当前连接尝试：蓝牙与 WiFi 链路都会断开，需重新点「启动连接」。",
            actions =
                listOf(
                    DarkMessageDialog.Action("继续连接") {},
                    DarkMessageDialog.Action("取消连接", DarkMessageDialog.Emphasis.DANGER) {
                        wifiJoinDialog?.cancel()
                        wifiJoinDialog = null
                        SessionController.cancelConnecting(this)
                    },
                ),
        )
    }

    private fun promptDisconnect() {
        DarkMessageDialog.show(
            activity = this,
            title = "断开连接？",
            message = "将停止车机推流并关闭保活服务，车机画面会立即中断。",
            actions =
                listOf(
                    DarkMessageDialog.Action("取消") {},
                    DarkMessageDialog.Action("断开", DarkMessageDialog.Emphasis.DANGER) {
                        SessionController.disconnect(this)
                    },
                ),
        )
    }

    private fun ensureBluetoothReady(onReady: () -> Unit) {
        val granted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) {
            pendingStartAfterBtPermission.set(true)
            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            return
        }
        ensureWifiLocationReady {
            val on =
                try {
                    (getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager)
                        .adapter
                        ?.isEnabled == true
                } catch (_: SecurityException) {
                    true
                }
            if (!on) {
                DarkMessageDialog.show(
                    activity = this,
                    title = "蓝牙未开启",
                    message = "与车机的无线配对通信依赖蓝牙。请先开启手机蓝牙，并确认已与车机配对。",
                    actions =
                        listOf(
                            DarkMessageDialog.Action("取消") {},
                            DarkMessageDialog.Action("去开启蓝牙", DarkMessageDialog.Emphasis.PRIMARY) {
                                runCatching {
                                    startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS))
                                }.onFailure { log("BT: 无法打开蓝牙设置，请手动开启") }
                            },
                        ),
                )
                log("BT: 蓝牙未开启——本次连接未发起")
                return@ensureWifiLocationReady
            }
            onReady()
        }
    }

    private fun isWifiLocationReady(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return true
        val granted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        return try {
            LocationManagerCompat.isLocationEnabled(
                getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager,
            )
        } catch (_: Exception) {
            true
        }
    }

    private fun ensureWifiLocationReady(onReady: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            onReady()
            return
        }
        val granted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) {
            pendingStartAfterLocationPermission.set(true)
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            return
        }
        val locationOn =
            try {
                LocationManagerCompat.isLocationEnabled(
                    getSystemService(Context.LOCATION_SERVICE) as android.location.LocationManager,
                )
            } catch (_: Exception) {
                true
            }
        if (!locationOn) {
            DarkMessageDialog.show(
                activity = this,
                title = "需要开启位置服务",
                message =
                    "Android 12 加入车机热点（应用专属 WiFi）要求位置服务开启——系统用它判定" +
                        "可连接的 WiFi，不会记录你的位置。\n\n请打开位置服务后重试；也可以到" +
                        "WLAN 设置手动连接热点。",
                actions =
                    listOf(
                        DarkMessageDialog.Action("取消") {},
                        DarkMessageDialog.Action("去开启", DarkMessageDialog.Emphasis.PRIMARY) {
                            runCatching {
                                startActivity(Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                            }.onFailure { log("WIFI: 无法打开位置服务设置，请手动开启") }
                        },
                    ),
            )
            log("WIFI: 位置服务未开启——Android 12 下应用专属网络不可用，本次连接未发起")
            return
        }
        onReady()
    }

    private fun ensureNotificationAccessAsync() {
        Bg.run("notification-access") {
            if (ShizukuGate.state(this) != ShizukuGate.State.READY) {
                log("MEDIA: Shizuku 未就绪——暂无法自动授予通知使用权（就绪后会补）")
                return@run
            }
            NotificationAccess.ensureGranted(this, ::log)
        }
    }

    private fun ensureShizukuReady(onReady: () -> Unit) {
        val state = ShizukuGate.state(this)
        if (state == ShizukuGate.State.READY) {
            ensureNotificationAccessAsync()
            onReady()
            return
        }
        log("SHIZUKU: 未就绪（$state）——已阻止本次连接")
        promptShizukuNotReady(state)
    }

    private fun promptShizukuNotReady(state: ShizukuGate.State) {
        val guidance = ShizukuGate.guidanceOf(state)
        val actions = mutableListOf<DarkMessageDialog.Action>()
        actions += DarkMessageDialog.Action("取消") {}
        actions +=
            DarkMessageDialog.Action("重试检查") {
                ensureShizukuReady { showAudioChoiceDialog() }
            }
        when (state) {
            ShizukuGate.State.NOT_RUNNING ->
                actions +=
                    DarkMessageDialog.Action("打开 Shizuku", DarkMessageDialog.Emphasis.PRIMARY) {
                        val targetPkg = ShizukuGate.installed(this)?.pkg ?: ShizukuGate.PACKAGE_NAME
                        val intent = packageManager.getLaunchIntentForPackage(targetPkg)
                        if (intent == null) {
                            showSnack("无法打开 Shizuku App——请手动打开")
                        } else {
                            runCatching { startActivity(intent) }
                                .onFailure { showSnack("无法打开 Shizuku App——请手动打开") }
                        }
                    }

            ShizukuGate.State.UNAUTHORIZED ->
                actions +=
                    DarkMessageDialog.Action("请求授权", DarkMessageDialog.Emphasis.PRIMARY) {
                        pendingShizukuThenConnect = true
                        ShizukuGate.requestPermission()
                        showSnack("请在 Shizuku 的授权窗口点「允许」——允许后会自动继续")
                    }

            ShizukuGate.State.NOT_INSTALLED, ShizukuGate.State.READY -> Unit
        }
        DarkMessageDialog.show(
            activity = this,
            title = guidance.title,
            message = guidance.message,
            actions = actions,
        )
    }

    // ==================== 目标车机选择弹窗 ====================

    private fun showTargetPicker() {
        val adapter =
            try {
                (getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager)
                    .adapter
            } catch (_: Exception) {
                null
            }
        if (adapter == null || !adapter.isEnabled) {
            showSnack("蓝牙未开启——请先开启蓝牙")
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_target_picker, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        targetPicker = dialog
        scannedTargets.clear()
        pendingBondAddress = null
        view.findViewById<TextView>(R.id.btnCancelPicker).setOnClickListener { dialog.dismiss() }
        view.findViewById<TextView>(R.id.btnRescan).setOnClickListener { startTargetScan(dialog) }
        renderBondedGroup(view)
        dialog.setOnDismissListener {
            stopTargetScan()
            targetPicker = null
            pendingBondAddress = null
            renderActiveTabs()
        }
        dialog.setOnShowListener {
            dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
            val width = (resources.displayMetrics.widthPixels * PanelWindow.WIDTH_FRACTION).toInt()
            dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
        startTargetScan(dialog)
    }

    private fun renderBondedGroup(view: View) {
        val list = view.findViewById<LinearLayout>(R.id.bondedList)
        val empty = view.findViewById<TextView>(R.id.bondedEmpty)
        list.removeAllViews()
        val current = TargetDevicePrefs.get(this)
        view.findViewById<LinearLayout>(R.id.autoRowContainer).apply {
            removeAllViews()
            addView(
                inflateTargetRow(
                    name = "自动（不指定目标）",
                    address = "逐个尝试 · 接受任一设备连入",
                    action = if (current == null) "当前" else "选择",
                    highlighted = current == null,
                    iconTint = R.color.m3_outline,
                ) {
                    TargetDevicePrefs.set(this@MainActivity, null)
                    log("TARGET: 已取消目标指定——出站逐个尝试已配对设备，入站接受任一设备")
                    targetPicker?.dismiss()
                    showSnack("已切换为自动（不指定目标）")
                },
            )
        }
        val bonded = bondedDevices()
        empty.visibility = if (bonded.isEmpty()) View.VISIBLE else View.GONE
        bonded.forEach { device ->
            val address = device.address
            val name = deviceDisplayName(device)
            val isCurrent = current != null && TargetDevicePrefs.matches(current, address)
            list.addView(
                inflateTargetRow(
                    name = name,
                    address = address,
                    action = if (isCurrent) "当前" else "选择",
                    highlighted = isCurrent,
                    iconTint = R.color.m3_primary,
                ) {
                    setTarget(device, name, closePicker = true)
                },
            )
        }
    }

    private fun inflateTargetRow(
        name: String,
        address: String,
        action: String,
        highlighted: Boolean,
        iconTint: Int,
        onClick: () -> Unit,
    ): View {
        val row = layoutInflater.inflate(R.layout.item_target_device, null)
        row.background =
            ContextCompat.getDrawable(
                this@MainActivity,
                if (highlighted) R.drawable.bg_bt_device_row_current else R.drawable.bg_bt_device_row,
            )
        row.findViewById<TextView>(R.id.devName).apply {
            text = name
            setTextColor(getColor(if (highlighted) R.color.m3_primary else R.color.m3_on_surface))
        }
        row.findViewById<TextView>(R.id.devAddr).text = address
        row.findViewById<TextView>(R.id.devAction).apply {
            if (highlighted) {
                text = "✓ $action"
                setTextColor(getColor(R.color.m3_surface))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_pill_current)
            } else {
                text = action
                setTextColor(getColor(R.color.m3_primary))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_tbtn)
            }
            setPadding(paddingLeft, paddingTop, paddingRight, paddingBottom)
        }
        row.findViewById<ImageView>(R.id.devIcon).setColorFilter(getColor(iconTint))
        row.setOnClickListener { onClick() }
        return row
    }

    private fun startTargetScan(dialog: AlertDialog) {
        val adapter =
            try {
                (getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager)
                    .adapter
            } catch (_: Exception) {
                null
            } ?: return
        val granted =
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED
        if (!granted) {
            pendingTargetScan = true
            updatePickerStatus("需要「附近的设备」权限才能扫描…", warn = true)
            targetScanPermissionLauncher.launch(Manifest.permission.BLUETOOTH_SCAN)
            return
        }
        val scannedList = dialog.findViewById<LinearLayout>(R.id.scannedList) ?: return
        val bondedAddresses = bondedDevices().map { it.address }.toSet()
        scannedTargets.clear()
        scannedList.removeAllViews()
        updatePickerStatus("正在扫描附近的蓝牙设备…")
        stopTargetScan()
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    when (intent.action) {
                        BluetoothDevice.ACTION_FOUND -> {
                            @Suppress("DEPRECATION")
                            val device =
                                intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                                    ?: return
                            val rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, 0).toInt()
                            onTargetFound(dialog, device, rssi, bondedAddresses)
                        }

                        BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                            @Suppress("DEPRECATION")
                            val device =
                                intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                                    ?: return
                            val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                            onBondStateChanged(dialog, device, state)
                        }
                    }
                }
            }
        targetPickerReceiver = receiver
        val filter =
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        val started =
            try {
                adapter.startDiscovery()
            } catch (_: SecurityException) {
                false
            }
        if (!started) {
            updatePickerStatus("扫描启动失败——请确认蓝牙已开启后点「重新扫描」", warn = true)
        } else {
            log("BT-SCAN: 开始扫描附近蓝牙设备")
        }
    }

    private fun onTargetFound(
        dialog: AlertDialog,
        device: BluetoothDevice,
        rssi: Int,
        bondedAddresses: Set<String>,
    ) {
        val address =
            try {
                device.address
            } catch (_: SecurityException) {
                return
            }
        if (address in bondedAddresses || scannedTargets.containsKey(address)) return
        val name = deviceDisplayName(device)
        scannedTargets[address] = TargetPickerEntry(address, name, rssi, bonded = false)
        val list = dialog.findViewById<LinearLayout>(R.id.scannedList) ?: return
        dialog.findViewById<TextView>(R.id.scanStatus)?.apply {
            text = "继续扫描中…已发现 ${scannedTargets.size} 台未配对设备"
            setTextColor(getColor(R.color.m3_mono_dim))
            visibility = View.VISIBLE
        }
        list.addView(
            inflateTargetRow(
                name = name,
                address = "$address · ${rssi}dBm",
                action = "配对",
                highlighted = false,
                iconTint = R.color.m3_amber,
            ) {
                beginBond(device)
            },
        )
    }

    @SuppressLint("MissingPermission")
    private fun beginBond(device: BluetoothDevice) {
        val address =
            try {
                device.address
            } catch (_: SecurityException) {
                return
            }
        stopDiscoveryOnly()
        pendingBondAddress = address
        val name = deviceDisplayName(device)
        val ok =
            try {
                device.createBond()
            } catch (error: SecurityException) {
                log("BT-PAIR: 配对「$name」失败 - 缺少权限：${error.message}")
                false
            }
        if (ok) {
            log("BT-PAIR: 已发起与「$name」($address) 的配对——请在系统弹窗确认")
            pickerNotice("正在配对「$name」：请在系统弹窗确认")
        } else {
            pendingBondAddress = null
            log("BT-PAIR: 配对「$name」($address) 发起失败（设备可能已配对或蓝牙忙）")
            pickerNotice("无法发起配对——请在系统蓝牙设置中手动配对")
        }
    }

    private fun pickerNotice(message: String) {
        pickerToast(message)
        updatePickerStatus(message, warn = true)
    }

    private fun pickerToast(message: String) {
        android.widget.Toast
            .makeText(this, message, android.widget.Toast.LENGTH_SHORT)
            .show()
    }

    private fun updatePickerStatus(
        message: String,
        warn: Boolean = false,
    ) {
        val dialog = targetPicker ?: return
        val status = dialog.findViewById<TextView>(R.id.scanStatus) ?: return
        status.text = message
        status.setTextColor(getColor(if (warn) R.color.m3_amber else R.color.m3_mono_dim))
        status.visibility = View.VISIBLE
        status.post {
            val scroll = dialog.findViewById<android.widget.ScrollView>(R.id.pickerScroll) ?: return@post
            val content = scroll.getChildAt(0) ?: return@post
            val top = offsetWithin(status, content)
            val bottom = top + status.height
            val visibleTop = scroll.scrollY
            val visibleBottom = visibleTop + scroll.height
            if (top < visibleTop || bottom > visibleBottom) {
                val y = top - (12 * resources.displayMetrics.density).toInt()
                scroll.smoothScrollTo(0, y.coerceAtLeast(0))
            }
        }
    }

    private fun offsetWithin(
        view: View,
        ancestor: View,
    ): Int {
        var current: View? = view
        var y = 0
        while (current != null && current !== ancestor) {
            y += current.top
            current = current.parent as? View
        }
        return y
    }

    private fun onBondStateChanged(
        dialog: AlertDialog,
        device: BluetoothDevice,
        state: Int,
    ) {
        val address =
            try {
                device.address
            } catch (_: SecurityException) {
                return
            }
        if (address != pendingBondAddress) return
        when (state) {
            BluetoothDevice.BOND_BONDED -> {
                pendingBondAddress = null
                val name = deviceDisplayName(device)
                log("BT-PAIR: ✓ 已与「$name」($address) 完成配对——自动设为目标")
                dialog.dismiss()
                setTarget(device, name)
                val app = applicationContext
                Bg.run("bt-pair-only") {
                    repeat(2) { attempt ->
                        val dropped = BtProfiles.disconnect(app, device)
                        if (dropped.isNotEmpty()) {
                            log(
                                "BT-PAIR: 已断开配对后自动建立的 ${dropped.joinToString("/")} 连接" +
                                    "（保持仅配对，避免车机拒绝 CarPlay）",
                            )
                        }
                        if (attempt == 0) {
                            try {
                                Thread.sleep(1_500)
                            } catch (_: InterruptedException) {
                                return@run
                            }
                        }
                    }
                }
            }

            BluetoothDevice.BOND_NONE -> {
                pendingBondAddress = null
                log("BT-PAIR: 与 $address 配对未完成（用户取消或失败）")
                pickerNotice("配对未完成——可再点「配对」重试，或到系统蓝牙设置手动配对")
            }
        }
    }

    private fun setTarget(
        device: BluetoothDevice,
        name: String,
        closePicker: Boolean = false,
    ) {
        if (closePicker) targetPicker?.dismiss()
        val previous = TargetDevicePrefs.get(this)
        TargetDevicePrefs.set(this, TargetDevicePrefs.Target(device.address, name))
        log(
            "TARGET: 目标车机已设为「$name」(${device.address})" +
                "——出站只连该设备、入站拒绝其它设备" +
                if (previous != null && previous.address != device.address) {
                    "（原目标「${previous.name}」）"
                } else {
                    ""
                },
        )
        showSnack("目标已设为「$name」——只向该设备发请求")
        renderActiveTabs()
    }

    private fun stopTargetScan() {
        stopDiscoveryOnly()
        targetPickerReceiver?.let {
            runCatching { unregisterReceiver(it) }
            targetPickerReceiver = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopDiscoveryOnly() {
        try {
            (getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager)
                .adapter
                ?.cancelDiscovery()
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun bondedDevices(): List<BluetoothDevice> =
        try {
            (getSystemService(Context.BLUETOOTH_SERVICE) as android.bluetooth.BluetoothManager)
                .adapter
                ?.bondedDevices
                ?.toList()
                .orEmpty()
        } catch (_: SecurityException) {
            emptyList()
        }

    @SuppressLint("MissingPermission")
    private fun deviceDisplayName(device: BluetoothDevice): String =
        try {
            device.name?.takeIf { it.isNotBlank() } ?: device.address
        } catch (_: SecurityException) {
            try {
                device.address
            } catch (_: SecurityException) {
                "未知设备"
            }
        }

    // ==================== 日志导出、Shell 状态与残留屏 ====================

    private fun log(message: String) {
        SessionController.appendLog(message)
    }

    private fun sh(cmd: String): String = Shell.exec(cmd, 4_000L).output

    private fun exportLogFile(scope: LogExporter.Scope = LogExporter.Scope.CURRENT_SESSION) {
        showSnack(if (scope == LogExporter.Scope.ALL) "正在导出全部日志…" else "正在导出本次启动的日志…")
        val fallback = SessionController.logText()
        Bg.run("export-log") {
            val result = LogExporter.export(applicationContext, fallback, scope)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (result == null) {
                    showSnack("导出失败——请检查存储空间后重试", 4_000L)
                    return@runOnUiThread
                }
                log("日志已导出（${scope.label}）: ${result.displayPath}（${result.bytes} 字节）")
                ExportResultDialog.show(this, result.fileName, result.bytes) {
                    shareExportedFile(result.uri)
                }
            }
        }
    }

    private fun formatBytes(bytes: Long): String =
        when {
            bytes < 1024 -> "$bytes 字节"
            bytes < 1024 * 1024 -> "${bytes / 1024} KB"
            else -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
        }

    private fun openExportFolder(displayPath: String) {
        val folder = displayPath.substringBeforeLast('/')
        val relative = folder.removePrefix("/storage/emulated/0/")
        val dirUri =
            Uri.parse(
                "content://com.android.externalstorage.documents/document/" +
                    "primary%3A" + Uri.encode(relative).replace("/", "%2F"),
            )
        val explicit =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(dirUri, "vnd.android.document/directory")
                component =
                    android.content.ComponentName(
                        "com.android.documentsui",
                        "com.android.documentsui.files.FilesActivity",
                    )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        val implicit =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(dirUri, "vnd.android.document/directory")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        val storageRoot =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    Uri.parse("content://com.android.externalstorage.documents/root/primary"),
                    "vnd.android.document/directory",
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        for (intent in listOf(explicit, implicit, storageRoot)) {
            if (runCatching { startActivity(intent) }.isSuccess) {
                if (intent !== explicit) showSnack("请按路径打开：$folder", 5_000L)
                return
            }
        }
        showSnack("请到文件管理器下载目录查看", 5_000L)
    }

    private fun openExportedFile(
        uri: Uri,
        displayPath: String,
    ) {
        val view =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "text/plain")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        if (runCatching { startActivity(view) }.isSuccess) return
        val storageRoot =
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(
                    Uri.parse("content://com.android.externalstorage.documents/root/primary"),
                    "vnd.android.document/root",
                )
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        if (runCatching { startActivity(storageRoot) }.isSuccess) {
            showSnack("请按路径打开：$displayPath", 5_000L)
            return
        }
        showSnack("没有可打开文件的应用——请到文件管理器中按上述路径查找", 5_000L)
    }

    private fun shareExportedFile(uri: Uri) {
        val send =
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        runCatching { startActivity(Intent.createChooser(send, "分享日志文件")) }
            .onFailure { showSnack("没有可分享的应用") }
    }

    private fun parseCarPlayDisplays(dump: String): List<Pair<Int, String>> =
        CarPlayDisplayScope.parseOwned(dump, packageName)

    private fun updateShellStateDisplay(text: String) {
        shellStateCache = text
        shellStateDialog?.findViewById<TextView>(R.id.msgBody)?.text = text
    }

    private fun refreshShellState(startupCheck: Boolean = false) {
        if (startupCheck) {
            startupCheckRunning = true
            renderActiveTabs()
        }
        updateShellStateDisplay("读取中…")
        Bg.run("shell-state") {
            if (ShizukuGate.state(this) != ShizukuGate.State.READY) {
                runOnUiThread {
                    startupCheckRunning = false
                    updateShellStateDisplay("Shizuku 未就绪——shell 状态读取需要 Shizuku")
                    renderActiveTabs()
                }
                return@run
            }

            val letterbox =
                Regex("Aspect ratio:\\s*([0-9.]+)")
                    .find(sh("cmd window get-letterbox-style"))
                    ?.groupValues
                    ?.get(1) ?: "?"
            val forceResizable = sh("settings get global force_resizable_activities").ifBlank { "null" }
            val overlay = sh("settings get global overlay_display_devices").ifBlank { "null" }
            val wmSize = sh("wm size").replace("\n", " / ").ifBlank { "?" }
            val wmDensity = sh("wm density").replace("\n", " / ").ifBlank { "?" }
            val displayDump = sh("dumpsys display")
            val carDisplays = parseCarPlayDisplays(displayDump)
            val foreignDisplays = PeerOnceCarDetector.parseForeignDisplays(displayDump, packageName)
            val displays = carDisplays.joinToString(", ") { "${it.second}(${it.first})" }
            val foreignText =
                foreignDisplays.joinToString(", ") {
                    "${it.kind}@${PeerOnceCarDetector.branchLabel(it.packageName)}(${it.displayId})"
                }
            val text =
                buildString {
                    appendLine("letterbox 宽高比: $letterbox  （1.05=会话调优；0.0=默认）")
                    appendLine("force_resizable: $forceResizable")
                    appendLine("overlay_display_devices: $overlay")
                    appendLine("wm size: $wmSize")
                    appendLine("wm density: $wmDensity")
                    appendLine("本包虚拟屏: " + displays.trim().replace("\n", ", ").ifEmpty { "无" })
                    appendLine("其他包虚拟屏: " + foreignText.ifEmpty { "无" })
                }.trim()
            runOnUiThread { updateShellStateDisplay(text) }

            if (startupCheck) {
                var residual = carDisplays.filter { it.first !in currentSessionDisplayIds() }
                if (residual.isNotEmpty()) {
                    log(
                        "SHELL: 启动检测到本包 ${residual.size} 个残留虚拟屏: " +
                            residual.joinToString(", ") { "${it.second}(${it.first})" },
                    )
                    runCatching {
                        val reset = AppOrientationCompat.resetAll(applicationContext)
                        if (reset > 0) log("ORIENTATION: 残留会话的横屏覆盖已复原 $reset 个")
                    }
                    val released = releaseDisplays(residual.map { it.first })
                    log("SHELL: 启动残留自动清理（释放 $released/${residual.size}）")
                    if (released > 0) {
                        residual =
                            parseCarPlayDisplays(sh("dumpsys display"))
                                .filter { it.first !in currentSessionDisplayIds() }
                    }
                }
                runOnUiThread {
                    startupCheckRunning = false
                    if (residual.isNotEmpty()) {
                        pendingResidualDisplays = residual
                        renderActiveTabs()
                        promptResidualDisplays(residual)
                    } else {
                        pendingResidualDisplays = null
                        renderActiveTabs()
                    }
                }
            }
            CarInputClient.ensure(this)
        }
    }

    private fun currentSessionDisplayIds(): Set<Int> =
        buildSet {
            val launcher = VirtualLauncher
            listOf(
                launcher.dockDisplayId,
                launcher.appDisplayId,
                launcher.mapDisplayId,
                launcher.gridDisplayId,
            ).forEach { if (it >= 0) add(it) }
        }

    private fun promptResidualDisplays(residual: List<Pair<Int, String>>) {
        if (isFinishing || isDestroyed) return
        val names = residual.joinToString("\n") { "· ${it.second}（displayId=${it.first}）" }
        DarkMessageDialog.show(
            activity = this,
            title = "检测到本应用残留虚拟屏",
            message =
                "发现 ${residual.size} 个上次会话遗留的 CarPlay 虚拟屏：\n$names\n\n" +
                    "残留屏会持续占用显示资源，并可能影响下次连接。是否立即清理？",
            actions =
                listOf(
                    DarkMessageDialog.Action("暂不") {},
                    DarkMessageDialog.Action("清理", DarkMessageDialog.Emphasis.PRIMARY) {
                        pendingResidualDisplays = null
                        renderActiveTabs()
                        Bg.run("residual-cleanup") {
                            val released = releaseDisplays(residual.map { it.first })
                            log("SHELL: 残留虚拟屏清理完成（释放 $released/${residual.size}）")
                            runOnUiThread {
                                showSnack("已释放 $released/${residual.size} 个残留屏")
                                refreshShellState()
                            }
                        }
                    },
                ),
            onCancel = { renderActiveTabs() },
        )
    }

    private fun releaseDisplays(ids: List<Int>): Int {
        if (ids.isEmpty()) return 0
        var svc = CarInputClient.service
        if (svc == null) {
            CarInputClient.ensure(this)
            val deadline = SystemClock.uptimeMillis() + 3_000L
            while (svc == null && SystemClock.uptimeMillis() < deadline) {
                Thread.sleep(150)
                svc = CarInputClient.service
            }
        }
        val bound = svc ?: return 0
        ids.forEach { runCatching { bound.releaseDisplay(it) } }
        CarInputClient.reapStaleUserServices()
        val deadline = SystemClock.uptimeMillis() + 2_000L
        while (true) {
            val alive = parseCarPlayDisplays(sh("dumpsys display")).map { it.first }.toSet()
            val gone = ids.count { it !in alive }
            if (gone >= ids.size || SystemClock.uptimeMillis() >= deadline) return gone
            Thread.sleep(200)
        }
    }

    private fun resetShellState() {
        updateShellStateDisplay("复位中…")
        Bg.run("shell-reset") {
            if (ShizukuGate.state(this) != ShizukuGate.State.READY) {
                runOnUiThread { updateShellStateDisplay("Shizuku 未就绪——shell 复位需要 Shizuku") }
                return@run
            }
            fun runCmd(cmd: String) = Shell.exec(cmd, 5_000L)
            val steps =
                listOf(
                    "letterbox 宽高比" to "cmd window reset-letterbox-style aspectRatio",
                    "overlay 叠加屏" to "settings delete global overlay_display_devices",
                    "force_resizable" to "settings delete global force_resizable_activities",
                    "wm size" to "wm size reset",
                    "wm density" to "wm density reset",
                )
            val results =
                steps.map { (name, cmd) ->
                    val r = runCmd(cmd)
                    if (r.ok) "✓ $name" else "✗ $name（${r.output.take(40)}）"
                }
            val ids =
                parseCarPlayDisplays(runCmd("dumpsys display").output)
                    .map { it.first }
                    .filter { it !in currentSessionDisplayIds() }
                    .toList()
            val released = releaseDisplays(ids)
            val summary = results.joinToString("；") + "；残留屏释放 $released/${ids.size}"
            log("SHELL-RESET: $summary")
            runOnUiThread {
                updateShellStateDisplay(
                    "复位结果：\n" + results.joinToString("\n") +
                        "\n残留虚拟屏: 释放 $released/${ids.size}（保留当前会话屏）\n" +
                        "提示：letterbox 调优会在下次连接时自动重新应用",
                )
                refreshShellState()
            }
        }
    }

    private fun showDisclaimer(requireAcceptance: Boolean) {
        if (activeDisclaimer?.isShowing == true) return
        if (requireAcceptance && disclaimerDeadlineAt == 0L) {
            disclaimerDeadlineAt = SystemClock.elapsedRealtime() + DisclaimerDialog.COUNTDOWN_MS
        }
        activeDisclaimer =
            DisclaimerDialog.show(
                activity = this,
                requireAcceptance = requireAcceptance,
                deadlineAt = disclaimerDeadlineAt,
                onDecline = {
                    runCatching { SessionController.disconnect(this) }
                    finishAndRemoveTask()
                },
                onDismiss = { activeDisclaimer = null },
            )
    }

    override fun onResume() {
        super.onResume()
        mainHandler.post(heroTick)
        if (needsDisclaimerAtLaunch(
                DisclaimerPrefs.acceptedVersion(this),
                DisclaimerPrefs.CURRENT_VERSION,
            ) &&
            activeDisclaimer?.isShowing != true
        ) {
            showDisclaimer(requireAcceptance = true)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(KEY_DISCLAIMER_DEADLINE, disclaimerDeadlineAt)
        outState.putInt(KEY_ACTIVE_TAB, activeTab)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isFinishing || isDestroyed) return
        val landscape = newConfig.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        applyNavLayout(landscape)
        PanelWindow.resizeShowing(this)
        targetPicker?.window?.let {
            val width = (resources.displayMetrics.widthPixels * PanelWindow.WIDTH_FRACTION).toInt()
            it.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(heroTick)
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { activeDisclaimer?.dismiss() }
        activeDisclaimer = null
        runCatching { hotspotPresetDialog?.dismiss() }
        hotspotPresetDialog = null
        runCatching { shellStateDialog?.dismiss() }
        shellStateDialog = null
        shizukuPermissionListener?.let {
            runCatching { rikka.shizuku.Shizuku.removeRequestPermissionResultListener(it) }
        }
        shizukuPermissionListener = null
        pendingShizukuThenConnect = false
        runCatching { stopTargetScan() }
        targetPicker = null
        if (SessionController.logListener === logListener) SessionController.logListener = null
        if (SessionController.uiHintSink === uiHintSinkRef) SessionController.uiHintSink = null
        SessionController.dialogSink = null
        if (SessionController.ssidSink === ssidSink) SessionController.ssidSink = null
    }
}
