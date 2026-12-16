package io.github.shaonialife.cardeck.launcher

import android.content.ComponentName
import android.content.Context

/**
 * 默认地图偏好（仪表盘 tile 与地图屏启动用）。
 *
 * 内置地图或用户选择的可启动应用；未设置时按 [VirtualLauncher.MAP_PACKAGES_PRIORITY] 优先序取
 * 第一个已安装者。持久化 key 为包名。
 *
 * ⚠️ 解析逻辑集中在 [resolveDefaultMap]（纯函数）。**不要**让解析路径回调
 * `VirtualLauncher.defaultMapComponent()`：后者只是转调本对象的 [resolve]，
 * 会构成无限递归 → StackOverflowError（2026-10-18 定谳，见 resolveDefaultMap 注释）。
 */
object DefaultMapPrefs {
    private const val PREFS_NAME = "settings"
    private const val KEY_DEFAULT_MAP = "defaultMapPackage"
    private const val KEY_AMAP_CAR_PAGE = "amap_car_page"
    private const val KEY_TAP_MAP_FULLSCREEN = "tap_map_card_fullscreen"
    private const val KEY_FIXED_SPLIT = "dash_split_fixed"
    private const val KEY_SPLIT_PERCENT = "dash_split_fixed_percent"

    fun fixedSplit(context: Context): Boolean = prefs(context).getBoolean(KEY_FIXED_SPLIT, false)
    fun fixedSplitPercent(context: Context): Int = prefs(context).getInt(KEY_SPLIT_PERCENT, 50).coerceIn(20, 80)
    fun setFixedSplit(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_FIXED_SPLIT, enabled).apply()
    }
    fun setFixedSplitPercent(context: Context, percent: Int) {
        prefs(context).edit().putInt(KEY_SPLIT_PERCENT, percent.coerceIn(20, 80)).apply()
    }

    /** 轻点地图卡片是否切换全屏；关闭后仍正常注入地图触摸。 */
    fun tapMapCardFullscreen(context: Context): Boolean = prefs(context).getBoolean(KEY_TAP_MAP_FULLSCREEN, true)

    fun setTapMapCardFullscreen(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_TAP_MAP_FULLSCREEN, enabled).apply()
    }

    /** 新会话读取；默认开启手机版高德 UCAR，运行中不切换任务。 */
    fun amapCarPage(context: Context): Boolean = prefs(context).getBoolean(KEY_AMAP_CAR_PAGE, true)

    fun setAmapCarPage(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AMAP_CAR_PAGE, enabled).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 用户显式设置的默认地图包名（null = 未设置，走优先序）。 */
    fun manualPackage(context: Context): String? = prefs(context).getString(KEY_DEFAULT_MAP, null)

    /** 当前生效的默认地图（显式设置优先；否则按优先序取第一个已安装的）。 */
    fun resolve(context: Context): ComponentName? =
        resolveDefaultMap(
            manual = manualPackage(context),
            priority = VirtualLauncher.MAP_PACKAGES_PRIORITY,
            componentFor = { pkg -> launchComponent(context, pkg) },
        )

    /** 该包的可启动 Activity（未安装 / 无启动入口 → null）。 */
    private fun launchComponent(
        context: Context,
        pkg: String,
    ): ComponentName? {
        val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return null
        val activity = context.packageManager.resolveActivity(launch, 0)?.activityInfo ?: return null
        // resolveActivity 在无匹配时可能给出其它包的兜底结果：只接受包名一致者，
        // 否则「已卸载」的显式设置会被误判为可用。
        if (activity.packageName != pkg || pkg == context.packageName || !activity.enabled ||
            !activity.exported || !activity.permission.isNullOrEmpty()) return null
        return ComponentName(pkg, activity.name)
    }

    fun set(
        context: Context,
        packageName: String?,
    ) {
        if (packageName == null) {
            prefs(context).edit().remove(KEY_DEFAULT_MAP).apply()
        } else {
            prefs(context).edit().putString(KEY_DEFAULT_MAP, packageName).apply()
        }
    }
}

/**
 * 默认地图解析的**纯函数**部分（显式设置优先 → 优先序扫描）。
 *
 * 独立出来的两个原因：
 *  1. 可单测（不需要 Context）——见 DefaultMapPrefsTest。
 *  2. 明确禁止回环：本函数只依赖传入的 [componentFor]，**不得**回调
 *     `VirtualLauncher.defaultMapComponent()`。旧实现里 `resolve()` 在「未设置默认
 *     地图」时回调它、而它又转调回 `resolve()`，构成无限递归 → StackOverflowError。
 *     症状（2026-10-18 实测）：卸载重装后地图卡不渲染（偏好被清空才进入该分支；
 *     异常被 `Bg.run` 吞进 logcat，文件日志完全静默），在设置里重选一次默认地图
 *     即恢复——极易被误判为虚拟屏/渲染问题。
 */
internal fun <T> resolveDefaultMap(
    manual: String?,
    priority: List<String>,
    componentFor: (String) -> T?,
): T? {
    // 显式设置优先；其应用已卸载时自然回落到优先序
    manual?.let { pkg -> componentFor(pkg)?.let { return it } }
    priority.forEach { pkg -> componentFor(pkg)?.let { return it } }
    return null
}
