package io.github.shaonialife.cardeck.ui.phone

import android.annotation.SuppressLint
import android.os.Bundle
import android.text.method.ScrollingMovementMethod
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import io.github.shaonialife.cardeck.R
import io.github.shaonialife.cardeck.SessionController
import io.github.shaonialife.cardeck.iap2.CarPlayIdentityPrefs
import io.github.shaonialife.cardeck.ui.DarkMessageDialog
import io.github.shaonialife.cardeck.util.InstalledReleaseNotes

/** Tab 3「诊断」：本地实时运行日志、环境自检、Shell 状态、标识轮换、版本信息与使用声明。 */
class DiagnosticsFragment : Fragment() {
    private var rootView: View? = null
    private lateinit var switchLog: SwitchCompat
    private lateinit var logText: TextView
    private lateinit var btnLogBottom: ImageView
    private lateinit var envCheckBadge: TextView
    private lateinit var identityEpochBadge: TextView
    private lateinit var updateVersionBadge: TextView
    private lateinit var currentChangelogBadge: TextView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_tab_diagnostics, container, false)

    @SuppressLint("ClickableViewAccessibility")
    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        rootView = view
        switchLog = view.findViewById(R.id.switchLog)
        logText = view.findViewById(R.id.logText)
        btnLogBottom = view.findViewById(R.id.btnLogBottom)
        envCheckBadge = view.findViewById(R.id.envCheckBadge)
        identityEpochBadge = view.findViewById(R.id.identityEpochBadge)
        updateVersionBadge = view.findViewById(R.id.updateVersionBadge)
        currentChangelogBadge = view.findViewById(R.id.currentChangelogBadge)

        logText.movementMethod = ScrollingMovementMethod()
        logText.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.parent.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> updateLogBottomButton()
            }
            false
        }
        btnLogBottom.setOnClickListener { scrollConsoleToBottom() }

        switchLog.isChecked = SessionController.logEnabled
        switchLog.setOnCheckedChangeListener { _, checked ->
            host()?.onToggleLogEnabled(checked)
            renderConsole(SessionController.logText())
        }

        view.findViewById<View>(R.id.btnClearLog).setOnClickListener {
            host()?.onClearLogClicked()
            renderConsole(SessionController.logText())
        }
        view.findViewById<View>(R.id.btnCopyLog).setOnClickListener { host()?.onCopyLogClicked() }
        view.findViewById<View>(R.id.btnExportLog).apply {
            setOnClickListener { host()?.onExportLogClicked(all = false) }
            setOnLongClickListener {
                host()?.onExportLogClicked(all = true)
                true
            }
        }

        view.findViewById<View>(R.id.rowEnvCheck).setOnClickListener { host()?.onOpenEnvCheckDialog() }
        view.findViewById<View>(R.id.rowShellState).setOnClickListener { host()?.onOpenShellStateDialog() }
        view.findViewById<View>(R.id.rowResetCarPlayIdentity).setOnClickListener { promptRotateCarPlayIdentity() }
        view.findViewById<View>(R.id.rowSoftwareUpdate).setOnClickListener {
            val act = activity ?: return@setOnClickListener
            val ver = host()?.currentAppVersionSummary() ?: "?"
            DarkMessageDialog.show(
                activity = act,
                title = "OnceCar $ver",
                message = "当前为开源离线构建版本，仅保留本地日志查看与导出，不含任何后台上报或私有更新源。如需更新请前往 GitHub Releases 获取。",
                actions = listOf(DarkMessageDialog.Action("知道了", DarkMessageDialog.Emphasis.PRIMARY) {}),
            )
        }
        view.findViewById<View>(R.id.rowCurrentChangelog).setOnClickListener { showCurrentReleaseNotesDialog() }
        view.findViewById<View>(R.id.rowDisclaimer).setOnClickListener { host()?.onDisclaimerClicked() }

        renderConsole(SessionController.logText())
        renderStatus()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) renderStatus()
    }

    override fun onResume() {
        super.onResume()
        renderStatus()
    }

    override fun onDestroyView() {
        rootView = null
        super.onDestroyView()
    }

    fun renderStatus() {
        if (rootView == null || !isAdded) return
        val h = host() ?: return
        val env = h.currentEnv()
        val ctx = requireContext()

        if (env.allCoreReady) {
            envCheckBadge.text = "✓ ${env.coreReadyCount}/${env.coreTotalCount}"
            envCheckBadge.setTextColor(ContextCompat.getColor(ctx, R.color.m3_ok))
        } else {
            envCheckBadge.text = "${env.coreReadyCount}/${env.coreTotalCount}"
            envCheckBadge.setTextColor(ContextCompat.getColor(ctx, R.color.m3_amber))
        }
        identityEpochBadge.text = "#${CarPlayIdentityPrefs.currentEpoch(ctx)}"
        updateVersionBadge.text = h.currentAppVersionSummary()
        val versionCode =
            runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode }
                .getOrNull()
        currentChangelogBadge.text = if (versionCode != null) "#$versionCode" else "查看"
    }

    private fun showCurrentReleaseNotesDialog() {
        val act = activity ?: return
        val pkgInfo = runCatching { act.packageManager.getPackageInfo(act.packageName, 0) }.getOrNull()
        val versionName = pkgInfo?.versionName?.takeIf { it.isNotBlank() } ?: "?"
        val versionCode = pkgInfo?.longVersionCode ?: 0L
        val appLabel =
            runCatching { act.applicationInfo.loadLabel(act.packageManager).toString() }
                .getOrDefault("OnceCar")
        val info = InstalledReleaseNotes.load(act)
        DarkMessageDialog.show(
            activity = act,
            title = info.title.ifBlank { "当前版本更新内容" },
            message = InstalledReleaseNotes.formatDialogMessage(appLabel, versionName, versionCode, info),
            actions = listOf(DarkMessageDialog.Action("知道了", DarkMessageDialog.Emphasis.PRIMARY) {}),
        )
    }

    private fun promptRotateCarPlayIdentity() {
        val act = activity ?: return
        val current = CarPlayIdentityPrefs.currentEpoch(act)
        DarkMessageDialog.show(
            activity = act,
            title = "重置 CarPlay 设备标识？",
            message =
                "当前标识代次：#$current。\n\n" +
                    "轮换后会生成新的 0x4300 deviceId 与 0x4E0C UUID（保留真实蓝牙 MAC 不变），" +
                    "用于绕开车机对旧 CarPlay 会话记录的异常锁定。\n\n" +
                    "下次连接时，车机可能会再次弹出「使用条款」，点「启用」即可。",
            actions =
                listOf(
                    DarkMessageDialog.Action("取消") {},
                    DarkMessageDialog.Action("轮换标识", DarkMessageDialog.Emphasis.PRIMARY) {
                        val next = CarPlayIdentityPrefs.rotate(act)
                        SessionController.appendLog("IDENTITY: 手动轮换 CarPlay 设备标识 epoch=#$current -> #$next（下次连接生效）")
                        renderStatus()
                        host()?.showSnack("已轮换 CarPlay 标识至 #$next，请断开后重新连接")
                    },
                ),
        )
    }

    fun renderConsole(text: String) {
        if (rootView == null || !isAdded) return
        val follow = consoleAtBottom()
        logText.text =
            if (SessionController.logEnabled) {
                text.ifEmpty { "等待运行日志…" }
            } else {
                "日志采集已关闭（打开上方开关恢复）"
            }
        logText.post {
            if (rootView == null) return@post
            if (follow) scrollConsoleToBottom() else updateLogBottomButton()
        }
    }

    fun appendConsole(line: String) {
        if (rootView == null || !isAdded) return
        val follow = consoleAtBottom()
        if (logText.text.length > 44_000) {
            renderConsole(SessionController.logText())
            return
        }
        if (logText.text.toString() == "等待运行日志…") {
            logText.text = line
        } else {
            logText.append(line)
        }
        logText.post {
            if (rootView == null) return@post
            if (follow) scrollConsoleToBottom() else updateLogBottomButton()
        }
    }

    private fun updateLogBottomButton() {
        if (rootView == null) return
        btnLogBottom.visibility = if (consoleAtBottom()) View.INVISIBLE else View.VISIBLE
    }

    private fun consoleMaxScroll(): Int {
        val layout = logText.layout ?: return 0
        return (layout.getLineBottom(layout.lineCount - 1) + logText.paddingBottom - logText.height)
            .coerceAtLeast(0)
    }

    private fun consoleAtBottom(): Boolean = consoleMaxScroll() - logText.scrollY <= 40

    private fun scrollConsoleToBottom() {
        logText.scrollTo(0, consoleMaxScroll() + 16)
        logText.post { updateLogBottomButton() }
    }

    private fun host(): PhoneUiHost? = activity as? PhoneUiHost
}
