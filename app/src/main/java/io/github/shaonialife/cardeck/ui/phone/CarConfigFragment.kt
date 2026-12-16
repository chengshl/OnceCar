package io.github.shaonialife.cardeck.ui.phone

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import io.github.shaonialife.cardeck.BuickSettingsActivity
import io.github.shaonialife.cardeck.R
import io.github.shaonialife.cardeck.SettingsContentActivity
import io.github.shaonialife.cardeck.buick.BuickVehiclePrefs
import io.github.shaonialife.cardeck.launcher.settings.DisplayPrefs
import io.github.shaonialife.cardeck.launcher.settings.SettingsMenus
import io.github.shaonialife.cardeck.ui.DarkMessageDialog
import io.github.shaonialife.cardeck.ui.WallpaperStore
import io.github.shaonialife.cardeck.util.Bg

/** Tab 2「车机」：统一收口屏幕、别克安全区、桌面应用与连接预设。 */
class CarConfigFragment : Fragment() {
    private var rootView: View? = null
    private lateinit var wallpaperDesc: TextView
    private lateinit var wallpaperPreview: ImageView
    private lateinit var displaySummary: TextView
    private lateinit var buickSafeAreaBadge: TextView
    private lateinit var targetHotspotSummary: TextView
    private var loadedWallpaperVersion = -1L

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_tab_car, container, false)

    override fun onViewCreated(
        view: View,
        savedInstanceState: Bundle?,
    ) {
        super.onViewCreated(view, savedInstanceState)
        rootView = view
        wallpaperDesc = view.findViewById(R.id.wallpaperDesc)
        wallpaperPreview = view.findViewById(R.id.wallpaperPreview)
        displaySummary = view.findViewById(R.id.displaySummary)
        buickSafeAreaBadge = view.findViewById(R.id.buickSafeAreaBadge)
        targetHotspotSummary = view.findViewById(R.id.targetHotspotSummary)

        view.findViewById<View>(R.id.rowWallpaper).setOnClickListener { showWallpaperActions() }
        view.findViewById<View>(R.id.rowDisplay).setOnClickListener { openSettingsPanel(SettingsMenus.DISPLAY) }
        view.findViewById<View>(R.id.rowBuickSafeArea).setOnClickListener {
            startActivity(Intent(requireContext(), BuickSettingsActivity::class.java))
        }
        view.findViewById<View>(R.id.rowDesktopApps).setOnClickListener { openSettingsPanel(SettingsMenus.DESKTOP) }
        view.findViewById<View>(R.id.rowDefaultMap).setOnClickListener { openSettingsPanel(SettingsMenus.DEFAULT_MAP) }
        view.findViewById<View>(R.id.rowDock).setOnClickListener { openSettingsPanel(SettingsMenus.DOCK) }
        view.findViewById<View>(R.id.rowOrientation).setOnClickListener { openSettingsPanel(SettingsMenus.ORIENTATION) }
        view.findViewById<View>(R.id.rowSupersample).setOnClickListener { openSettingsPanel(SettingsMenus.SUPERSAMPLE) }
        view.findViewById<View>(R.id.rowTargetAndHotspot).setOnClickListener {
            host()?.onOpenHotspotPresetDialog()
        }

        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) render()
    }

    override fun onDestroyView() {
        rootView = null
        loadedWallpaperVersion = -1L
        super.onDestroyView()
    }

    fun render() {
        if (rootView == null || !isAdded) return
        val ctx = requireContext()

        val customWallpaper = WallpaperStore.userWallpaperFile(ctx) != null
        wallpaperDesc.text = if (customWallpaper) "自定义图片 · 全屏铺满" else "内置默认 · 全屏铺满"
        loadWallpaperThumbnailIfNeeded()

        val scale = DisplayPrefs.scalePercent(ctx)
        val fps = DisplayPrefs.fps(ctx)
        displaySummary.text = "缩放 $scale% · $fps fps"

        val buickEnabled = BuickVehiclePrefs.enabled(ctx)
        val profile = BuickVehiclePrefs.selected(ctx)
        val badgeText = PhoneUiFormatter.buickSafeAreaBadge(buickEnabled, profile?.mode, profile != null)
        buickSafeAreaBadge.text = badgeText
        buickSafeAreaBadge.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (buickEnabled && profile != null && profile.mode != "off") R.color.m3_primary else R.color.m3_on_var,
            ),
        )

        val h = host()
        val env = h?.currentEnv()
        val targetPart = env?.targetName?.takeIf { it.isNotBlank() } ?: "自动选择车机"
        val ssidPart = h?.currentHotspotSsid()?.takeIf { it.isNotBlank() } ?: "热点自动获取"
        targetHotspotSummary.text = "$targetPart · $ssidPart"
    }

    private fun loadWallpaperThumbnailIfNeeded() {
        val currentVersion = WallpaperStore.version
        if (loadedWallpaperVersion == currentVersion) return
        loadedWallpaperVersion = currentVersion
        val appCtx = requireContext().applicationContext
        Bg.run("wallpaper-thumb") {
            val bmp = WallpaperStore.decode(appCtx, maxSize = 180)
            activity?.runOnUiThread {
                if (rootView == null || !isAdded) return@runOnUiThread
                if (bmp != null) {
                    wallpaperPreview.setImageBitmap(bmp)
                } else {
                    wallpaperPreview.setImageResource(R.drawable.ic_wallpaper)
                }
            }
        }
    }

    private fun showWallpaperActions() {
        val act = activity ?: return
        val h = host() ?: return
        val hasCustom = WallpaperStore.userWallpaperFile(act) != null
        val actions = mutableListOf<DarkMessageDialog.Action>()
        actions +=
            DarkMessageDialog.Action("更换图片", DarkMessageDialog.Emphasis.PRIMARY) {
                h.onPickWallpaperClicked()
            }
        if (hasCustom) {
            actions +=
                DarkMessageDialog.Action("恢复默认壁纸") {
                    h.onResetWallpaperClicked()
                    loadedWallpaperVersion = -1L
                    render()
                }
        }
        actions += DarkMessageDialog.Action("取消") {}
        DarkMessageDialog.show(
            activity = act,
            title = "车机壁纸",
            message = "选择图片后自动按全屏 aspectFill 铺满车机桌面；会话进行中约 1 秒内生效。",
            actions = actions,
        )
    }

    private fun openSettingsPanel(menuId: Int) {
        val item = SettingsMenus.ALL.firstOrNull { it.id == menuId } ?: return
        SettingsContentActivity.start(requireContext(), item)
    }

    private fun host(): PhoneUiHost? = activity as? PhoneUiHost
}
