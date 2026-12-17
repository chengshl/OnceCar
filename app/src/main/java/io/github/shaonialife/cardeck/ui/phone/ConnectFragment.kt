package io.github.shaonialife.cardeck.ui.phone

import android.animation.ObjectAnimator
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import io.github.shaonialife.cardeck.R
import io.github.shaonialife.cardeck.shizuku.ShizukuGate
import io.github.shaonialife.cardeck.ui.SignalWavesView

/** Tab 1「连接」：一屏零滚动的纯黑 OLED 连接台。 */
class ConnectFragment : Fragment() {
    private var rootView: View? = null
    private lateinit var btnTargetChip: LinearLayout
    private lateinit var targetChipText: TextView
    private lateinit var statusChip: LinearLayout
    private lateinit var statusChipDot: View
    private lateinit var statusChipText: TextView

    private lateinit var heroCard: LinearLayout
    private lateinit var heroWaveFrame: View
    private lateinit var signalWaves: SignalWavesView
    private lateinit var hubPlate: View
    private lateinit var hubCar: ImageView
    private lateinit var hubCaption: TextView
    private lateinit var heroStateText: TextView
    private lateinit var btnResidualCleanup: TextView
    private lateinit var heroSubline: TextView
    private lateinit var heroProgress: View
    private lateinit var ctaButton: LinearLayout
    private lateinit var ctaIcon: ImageView
    private lateinit var ctaLabel: TextView

    private lateinit var bottomStatusBar: LinearLayout
    private lateinit var bottomStatusDot: View
    private lateinit var bottomStatusWarnIcon: ImageView
    private lateinit var bottomStatusText: TextView
    private lateinit var bottomStatusChev: ImageView

    private var lastRenderedState: HeroState? = null
    private var hubBlink: ObjectAnimator? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_tab_connect, container, false)

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        rootView = view
        btnTargetChip = view.findViewById(R.id.btnTargetChip)
        targetChipText = view.findViewById(R.id.targetChipText)
        statusChip = view.findViewById(R.id.statusChip)
        statusChipDot = view.findViewById(R.id.statusChipDot)
        statusChipText = view.findViewById(R.id.statusChipText)

        heroCard = view.findViewById(R.id.heroCard)
        heroWaveFrame = view.findViewById(R.id.heroWaveFrame)
        signalWaves = view.findViewById(R.id.signalWaves)
        hubPlate = view.findViewById(R.id.hubPlate)
        hubCar = view.findViewById(R.id.hubCar)
        hubCaption = view.findViewById(R.id.hubCaption)
        heroStateText = view.findViewById(R.id.heroStateText)
        btnResidualCleanup = view.findViewById(R.id.btnResidualCleanup)
        heroSubline = view.findViewById(R.id.heroSubline)
        heroProgress = view.findViewById(R.id.heroProgress)
        ctaButton = view.findViewById(R.id.ctaButton)
        ctaIcon = view.findViewById(R.id.ctaIcon)
        ctaLabel = view.findViewById(R.id.ctaLabel)

        bottomStatusBar = view.findViewById(R.id.bottomStatusBar)
        bottomStatusDot = view.findViewById(R.id.bottomStatusDot)
        bottomStatusWarnIcon = view.findViewById(R.id.bottomStatusWarnIcon)
        bottomStatusText = view.findViewById(R.id.bottomStatusText)
        bottomStatusChev = view.findViewById(R.id.bottomStatusChev)

        btnTargetChip.setOnClickListener { host()?.onPickTargetClicked() }
        statusChip.setOnClickListener { host()?.onTopStatusBadgeClicked() }
        ctaButton.setOnClickListener { host()?.onPrimaryCtaClicked() }
        btnResidualCleanup.setOnClickListener { host()?.onResidualCleanupClicked() }
        bottomStatusBar.setOnClickListener { host()?.onConnectBottomBarClicked() }

        applyOrientationLayout(
            resources.configuration.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE,
        )
        render()
    }

    override fun onDestroyView() {
        hubBlink?.cancel()
        hubBlink = null
        rootView = null
        lastRenderedState = null
        super.onDestroyView()
    }

    fun applyOrientationLayout(landscape: Boolean) {
        if (rootView == null || !isAdded) return
        val density = resources.displayMetrics.density
        val waveH = ((if (landscape) 86 else 176) * density).toInt()
        val waveW = ((if (landscape) 128 else 210) * density).toInt()
        heroWaveFrame.layoutParams =
            heroWaveFrame.layoutParams.apply {
                width = waveW
                height = waveH
            }
        val plateSize = ((if (landscape) 48 else 78) * density).toInt()
        hubPlate.layoutParams =
            hubPlate.layoutParams.apply {
                width = plateSize
                height = plateSize
            }
        val carSize = ((if (landscape) 22 else 30) * density).toInt()
        hubCar.layoutParams =
            hubCar.layoutParams.apply {
                width = carSize
                height = carSize
            }
        hubCaption.visibility = if (landscape) View.GONE else View.VISIBLE
        val padV = ((if (landscape) 10 else 18) * density).toInt()
        heroCard.setPadding(heroCard.paddingStart, padV, heroCard.paddingEnd, padV)
    }

    fun render() {
        val h = host() ?: return
        if (rootView == null || !isAdded) return
        val ctx = requireContext()
        val state = h.currentHeroState()
        val env = h.currentEnv()

        targetChipText.text = env.targetChipLabel

        val topBadge = PhoneUiFormatter.topBadge(state, env)
        statusChipText.text = topBadge.label
        val topColor =
            when (topBadge.tone) {
                BadgeTone.OK -> ContextCompat.getColor(ctx, R.color.m3_ok)
                BadgeTone.ACTIVE -> ContextCompat.getColor(ctx, R.color.m3_primary)
                BadgeTone.WARN -> ContextCompat.getColor(ctx, R.color.m3_amber)
            }
        statusChipText.setTextColor(topColor)
        statusChipDot.backgroundTintList = ColorStateList.valueOf(topColor)

        if (state != lastRenderedState) {
            lastRenderedState = state
            applyHeroVisualState(state)
        }

        val pendingResidual = h.currentPendingResidualCount()
        btnResidualCleanup.visibility = if (pendingResidual > 0) View.VISIBLE else View.GONE

        val startupChecking = state == HeroState.IDLE && h.isStartupCheckRunning()
        heroProgress.visibility =
            if (state == HeroState.CONNECTING || startupChecking) View.VISIBLE else View.GONE

        when (state) {
            HeroState.IDLE -> {
                if (startupChecking) {
                    heroStateText.text = "检查中"
                    heroSubline.text = "正在检查上次残留虚拟屏…"
                } else {
                    heroStateText.text = "未连接"
                    heroSubline.text =
                        when {
                            pendingResidual > 0 -> "上次会话异常退出，遗留 $pendingResidual 个虚拟屏待清理"
                            !env.shizukuReady ->
                                "${ShizukuGate.guidanceOf(env.shizukuState).title} · 请先完成环境准备"
                            !env.btEnabled -> "请先开启手机蓝牙并完成车机配对"
                            env.targetMissing -> "已选目标车机不在配对列表，请重新选择"
                            env.bondedCount <= 0 -> "请先与车机完成蓝牙配对后再发起连接"
                            else -> "蓝牙已配对 · 点击发起无线连接"
                        }
                }
                if (env.shizukuReady) {
                    styleCta(R.drawable.bg_cta_fill, R.color.m3_on_primary, R.drawable.ic_play, "启动连接", 1f)
                } else {
                    styleCta(R.drawable.bg_cta_outline_neutral, R.color.m3_on_var, R.drawable.ic_play, "启动连接", 0.65f)
                }
            }

            HeroState.CONNECTING -> {
                heroStateText.text = "正在连接"
                heroSubline.text = h.currentPhaseHint() ?: "蓝牙 iAP2 握手 → 加入车机热点 → 建立会话"
                styleCta(R.drawable.bg_cta_outline_neutral, R.color.m3_on_surface, R.drawable.ic_close, "取消连接", 1f)
            }

            HeroState.CONNECTED -> {
                heroStateText.text = "已连接"
                val duration = PhoneUiFormatter.formatDuration(h.currentConnectedElapsedMs())
                heroSubline.text =
                    if (h.isScreenPausedByCar()) {
                        "$duration · 车机处于原车界面（音频/会话在线）"
                    } else {
                        "$duration · 分辨率 ${h.currentScalePercent()}% · ${h.currentActualFps()}/${h.currentTargetFps()} fps"
                    }
                styleCta(R.drawable.bg_cta_outline_err, R.color.m3_error, R.drawable.ic_power, "断开连接", 1f)
            }
        }

        val bar = PhoneUiFormatter.bottomBar(state, env, h.currentPhaseHint())
        bottomStatusText.text = bar.text
        if (bar.tone == BadgeTone.WARN) {
            bottomStatusBar.setBackgroundResource(R.drawable.bg_bar_warn)
            bottomStatusDot.visibility = View.GONE
            bottomStatusWarnIcon.visibility = View.VISIBLE
            bottomStatusText.setTextColor(ContextCompat.getColor(ctx, R.color.m3_amber))
        } else {
            bottomStatusBar.setBackgroundResource(R.drawable.bg_bar_oled)
            bottomStatusDot.visibility = View.VISIBLE
            bottomStatusWarnIcon.visibility = View.GONE
            val dotColor =
                ContextCompat.getColor(
                    ctx,
                    if (bar.tone == BadgeTone.ACTIVE) R.color.m3_primary else R.color.m3_ok_dot,
                )
            bottomStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
            bottomStatusText.setTextColor(ContextCompat.getColor(ctx, R.color.m3_on_surface))
        }
        bottomStatusChev.visibility = if (bar.clickable) View.VISIBLE else View.GONE
    }

    private fun applyHeroVisualState(state: HeroState) {
        val ctx = requireContext()
        signalWaves.setState(
            when (state) {
                HeroState.IDLE -> SignalWavesView.State.IDLE
                HeroState.CONNECTING -> SignalWavesView.State.CONNECTING
                HeroState.CONNECTED -> SignalWavesView.State.CONNECTED
            },
        )
        hubPlate.setBackgroundResource(
            when (state) {
                HeroState.IDLE -> R.drawable.bg_plate_idle
                HeroState.CONNECTING -> R.drawable.bg_plate_connecting
                HeroState.CONNECTED -> R.drawable.bg_plate_connected
            },
        )
        val iconTint =
            ContextCompat.getColor(
                ctx,
                when (state) {
                    HeroState.IDLE -> R.color.m3_on_surface
                    HeroState.CONNECTING -> R.color.m3_primary
                    HeroState.CONNECTED -> R.color.m3_primary
                },
            )
        hubCar.imageTintList = ColorStateList.valueOf(iconTint)
        hubCaption.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (state == HeroState.CONNECTED) R.color.m3_primary else R.color.m3_on_var,
            ),
        )

        hubBlink?.cancel()
        hubBlink = null
        hubCar.alpha = 1f
        if (state == HeroState.CONNECTING) {
            hubBlink =
                ObjectAnimator.ofFloat(hubCar, View.ALPHA, 1f, 0.4f).apply {
                    duration = 1_200L
                    repeatCount = ObjectAnimator.INFINITE
                    repeatMode = ObjectAnimator.REVERSE
                    start()
                }
        }
    }

    private fun styleCta(
        bgRes: Int,
        colorRes: Int,
        iconRes: Int,
        label: String,
        alpha: Float,
    ) {
        val color = ContextCompat.getColor(requireContext(), colorRes)
        ctaButton.setBackgroundResource(bgRes)
        ctaButton.alpha = alpha
        ctaLabel.setTextColor(color)
        ctaIcon.imageTintList = ColorStateList.valueOf(color)
        ctaIcon.setImageResource(iconRes)
        ctaLabel.text = label
    }

    private fun host(): PhoneUiHost? = activity as? PhoneUiHost
}
