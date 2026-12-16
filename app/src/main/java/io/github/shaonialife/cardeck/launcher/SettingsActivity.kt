package io.github.shaonialife.cardeck.launcher

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.ImageView
import android.view.View
import android.view.ViewGroup
import io.github.shaonialife.cardeck.buick.BuickSettingsInsets
import io.github.shaonialife.cardeck.ui.WallpaperStore
import io.github.shaonialife.cardeck.util.Bg
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import io.github.shaonialife.cardeck.PhoneSettingsActivity
import io.github.shaonialife.cardeck.R
import io.github.shaonialife.cardeck.launcher.settings.DefaultMapPanelFragment
import io.github.shaonialife.cardeck.launcher.settings.DesktopPanelFragment
import io.github.shaonialife.cardeck.launcher.settings.DisplayPanelFragment
import io.github.shaonialife.cardeck.launcher.settings.DockPanelFragment
import io.github.shaonialife.cardeck.launcher.settings.OrientationPanelFragment
import io.github.shaonialife.cardeck.launcher.settings.SettingsMenus
import io.github.shaonialife.cardeck.launcher.settings.SettingsToastHost
import io.github.shaonialife.cardeck.launcher.settings.SupersamplePanelFragment

/**
 * 车机设置（双栏宿主：左菜单 / 右内容 Fragment 容器）。
 * 内容页以 Fragment 实现（settings 包），车机双栏与手机侧二级菜单共用同一套面板。
 */
class SettingsActivity :
    AppCompatActivity(),
    SettingsToastHost {
    @Volatile private var sessionFinishSignal: java.util.concurrent.CountDownLatch? = null
    private var toastView: TextView? = null
    private val menus = mutableListOf<LinearLayout>()
    private var currentMenu = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeSessionActivity = java.lang.ref.WeakReference(this)
        if (!VirtualLauncher.sessionAttached) {
            finish()
            return
        }
        if (VirtualLauncher.dockAtBottom) {
            // 竖屏窄屏：双栏挤压——转发手机侧二级菜单（列表 → 内容页）
            startActivity(
                android.content.Intent(
                    this,
                    PhoneSettingsActivity::class.java,
                ),
            )
            finish()
            return
        }
        setContentView(R.layout.activity_settings)
        // Clip the whole Settings surface as ONE rounded shell. The matching
        // unblurred wallpaper slice behind it must remain visible at corners.
        findViewById<FrameLayout>(android.R.id.content)
            .getChildAt(0)?.apply {
                clipToOutline = true
            }
        // T35: T34 expanded the left Dock to place home controls after the
        // receiver's curved corner. The Settings Activity runs on the separate
        // app display, so it needs ONLY the remaining right/top/bottom insets.
        // Pad the content inside its existing opaque background; never shrink
        // or stretch the AirPlay framebuffer, virtual display, or touch space.
        VirtualLauncher.safeViewport?.let { safe ->
            val uiWidth = resources.displayMetrics.widthPixels
            val uiHeight = resources.displayMetrics.heightPixels
            val insets = BuickSettingsInsets.forApp(
                safe, VirtualLauncher.streamWidthPx, VirtualLauncher.streamHeightPx,
                VirtualLauncher.appAreaWidth, uiWidth, uiHeight,
            )
            val content = findViewById<FrameLayout>(android.R.id.content)
            val root = content.getChildAt(0)
            // T36: T35 padded an opaque BLACK root, inadvertently turning the
            // entire unsafe right edge into a conspicuous black rectangle.
            // Use actual view margins instead and paint the matching wallpaper
            // slice BEHIND it. App content still avoids the curved corners.
            if (root != null) {
                val params = root.layoutParams as FrameLayout.LayoutParams
                params.topMargin = insets.top
                params.rightMargin = insets.right
                params.bottomMargin = insets.bottom
                root.layoutParams = params
                // Also paint the wallpaper where the rounded settings shell is
                // transparent, even when the receiver reports zero safe insets.
                showReceiverSafeBorderWallpaper(content)
            }
            VirtualLauncher.logSink?.invoke(
                "BUICK T36: 设置安全边距 左${insets.left}/上${insets.top}/" +
                    "右${insets.right}/下${insets.bottom}；边缘使用连续壁纸而非黑色底",
            )
        }
        toastView = findViewById(R.id.settingsToast)
        findViewById<TextView>(R.id.btnBack).setOnClickListener { close() }

        collectMenus()
        if (savedInstanceState == null) showMenu(0) else restoreCurrentMenu()
    }

    /**
     * Only the safe-border strip is visible; the setting panel remains opaque
     * and readable. Use the same full-stream aspectFill bitmap as the Dock and
     * Grid so no black letterbox or wallpaper mismatch appears on the right.
     * Do not add touch overlays or alter the existing display geometry.
     */
    private fun showReceiverSafeBorderWallpaper(parent: FrameLayout) {
        val streamW = VirtualLauncher.streamWidthPx
        val streamH = VirtualLauncher.streamHeightPx
        val dockW = VirtualLauncher.dockWidthPx
        val appW = streamW - dockW
        if (streamW <= 0 || streamH <= 0 || dockW < 0 || appW <= 0) return
        val backdrop = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        parent.addView(
            backdrop, 0,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        Bg.run("buick-settings-wallpaper") {
            val image = runCatching {
                val full = WallpaperStore.aspectFillCanvas(this@SettingsActivity, streamW, streamH)
                    ?: return@runCatching null
                android.graphics.Bitmap.createBitmap(full, dockW, 0, appW, streamH)
            }.getOrNull()
            if (image != null) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) backdrop.setImageBitmap(image)
                }
            } else {
                VirtualLauncher.logSink?.invoke("BUICK T36: 设置页安全边缘壁纸生成失败")
            }
        }
    }

    /** 从 XML 菜单条目收集（按 id 顺序即菜单顺序）。 */
    private fun collectMenus() {
        val ids =
            intArrayOf(
                R.id.menuDesktopApps,
                R.id.menuSupersample,
                R.id.menuOrientation,
                R.id.menuDock,
                R.id.menuDefaultMap,
                R.id.menuDisplay,
            )
        ids.forEach { id -> menus.add(findViewById<LinearLayout>(id)) }
        menus.forEachIndexed { index, menu ->
            menu.setOnClickListener { showMenu(index) }
        }
    }

    /** 菜单切换：选中态样式 + 替换右栏 Fragment。 */
    private fun showMenu(index: Int) {
        if (index == currentMenu) {
            applyMenuStyle(index)
            return
        }
        currentMenu = index
        applyMenuStyle(index)
        val fragment = fragmentFor(index)
        supportFragmentManager
            .beginTransaction()
            .replace(R.id.settingsContainer, fragment)
            .commit()
    }

    private fun restoreCurrentMenu() {
        currentMenu = -1
        val restored = supportFragmentManager.findFragmentById(R.id.settingsContainer)
        val index =
            when (restored) {
                is DesktopPanelFragment -> SettingsMenus.DESKTOP
                is SupersamplePanelFragment -> SettingsMenus.SUPERSAMPLE
                is OrientationPanelFragment -> SettingsMenus.ORIENTATION
                is DockPanelFragment -> SettingsMenus.DOCK
                is DefaultMapPanelFragment -> SettingsMenus.DEFAULT_MAP
                is DisplayPanelFragment -> SettingsMenus.DISPLAY
                else -> 0
            }
        showMenu(index)
    }

    private fun applyMenuStyle(index: Int) {
        val ripple =
            runCatching {
                val out = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
                getDrawable(out.resourceId)
            }.getOrNull()
        val activeText = getColor(R.color.m3_on_primary)
        val idleText = getColor(R.color.m3_on_var)
        menus.forEachIndexed { i, menu ->
            menu.background = if (i == index) getDrawable(R.drawable.bg_menu_item) else ripple
            for (c in 0 until menu.childCount) {
                val child = menu.getChildAt(c)
                if (child is TextView) {
                    child.setTextColor(if (i == index) activeText else idleText)
                    child.paint.isFakeBoldText = i == index
                }
            }
        }
    }

    private fun fragmentFor(index: Int): Fragment = SettingsMenus.createFragment(index)

    private fun close() {
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (!VirtualLauncher.sessionAttached ||
            display?.displayId == android.view.Display.DEFAULT_DISPLAY
        ) finish()
    }

    override fun onDestroy() {
        if (activeSessionActivity?.get() === this) activeSessionActivity = null
        sessionFinishSignal?.countDown()
        sessionFinishSignal = null
        super.onDestroy()
    }

    override fun onBackPressed() = close()

    /** 页内轻提示（不用系统 Toast：虚拟屏上显示位置不可控）。 */
    override fun showToast(text: String) {
        val view = toastView ?: return
        view.text = text
        view.animate().cancel()
        view.alpha = 0f
        view
            .animate()
            .alpha(1f)
            .setDuration(160)
            .withEndAction {
                view.postDelayed({
                    view
                        .animate()
                        .alpha(0f)
                        .setDuration(220)
                        .start()
                }, 1_250)
            }.start()
    }
    companion object {
        @Volatile private var activeSessionActivity: java.lang.ref.WeakReference<SettingsActivity>? = null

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
    }
}
