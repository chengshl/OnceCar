package io.github.shaonialife.cardeck.launcher

import android.content.Context
import java.net.URLEncoder

/**
 * 仪表盘「回家 / 公司」快捷导航配置与 URI 构造。
 */
object NavShortcutPrefs {
    private const val PREFS_NAME = "settings"
    private const val KEY_HOME_NAME = "nav_home_name"
    private const val KEY_HOME_LAT = "nav_home_lat"
    private const val KEY_HOME_LON = "nav_home_lon"
    private const val KEY_WORK_NAME = "nav_work_name"
    private const val KEY_WORK_LAT = "nav_work_lat"
    private const val KEY_WORK_LON = "nav_work_lon"

    fun usesNativeAmapNavigation(pkg: String?, carPage: Boolean): Boolean =
        pkg == "com.autonavi.minimap" && carPage

    data class Destination(
        val name: String,
        val lat: Double? = null,
        val lon: Double? = null,
    ) {
        fun hasCoords(): Boolean = lat != null && lon != null

        fun summary(): String =
            if (hasCoords()) {
                "$name (${String.format(java.util.Locale.US, "%.4f,%.4f", lat, lon)})"
            } else {
                name
            }
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun home(context: Context): Destination? = read(context, KEY_HOME_NAME, KEY_HOME_LAT, KEY_HOME_LON)

    fun work(context: Context): Destination? = read(context, KEY_WORK_NAME, KEY_WORK_LAT, KEY_WORK_LON)

    fun setHome(
        context: Context,
        dest: Destination?,
    ) = write(context, KEY_HOME_NAME, KEY_HOME_LAT, KEY_HOME_LON, dest)

    fun setWork(
        context: Context,
        dest: Destination?,
    ) = write(context, KEY_WORK_NAME, KEY_WORK_LAT, KEY_WORK_LON, dest)

    private fun read(
        context: Context,
        nameKey: String,
        latKey: String,
        lonKey: String,
    ): Destination? {
        val p = prefs(context)
        val name = p.getString(nameKey, null)?.trim().orEmpty()
        val lat = p.getString(latKey, null)?.toDoubleOrNull()
        val lon = p.getString(lonKey, null)?.toDoubleOrNull()
        if (name.isEmpty() && (lat == null || lon == null)) return null
        return Destination(name = name, lat = lat, lon = lon)
    }

    private fun write(
        context: Context,
        nameKey: String,
        latKey: String,
        lonKey: String,
        dest: Destination?,
    ) {
        val editor = prefs(context).edit()
        if (dest == null) {
            editor.remove(nameKey).remove(latKey).remove(lonKey)
        } else {
            editor.putString(nameKey, dest.name.trim())
            if (dest.lat != null && dest.lon != null) {
                editor.putString(latKey, dest.lat.toString())
                editor.putString(lonKey, dest.lon.toString())
            } else {
                editor.remove(latKey).remove(lonKey)
            }
        }
        editor.apply()
    }

    /**
     * 解析用户输入的地址、坐标或地图分享链接。
     * 支持：
     * - 纯地名（如「陆家嘴环路1000号」）
     * - 「名称 31.2304,121.4737」或「31.2304,121.4737」或「121.4737,31.2304」
     * - 含 lat=...&lon=... / location=lat,lon / q=lat,lon 的高德/百度链接
     */
    fun parseDestinationInput(
        raw: String,
        fallbackName: String,
    ): Destination? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        val urlLat = Regex("""(?:^|[?&])lat=(-?\d+(?:\.\d+)?)""").find(trimmed)?.groupValues?.get(1)?.toDoubleOrNull()
        val urlLon = Regex("""(?:^|[?&])(?:lon|lng)=(-?\d+(?:\.\d+)?)""").find(trimmed)?.groupValues?.get(1)?.toDoubleOrNull()
        if (urlLat != null && urlLon != null) {
            val urlName =
                Regex("""(?:^|[?&])(?:poiname|name|dname|q)=([^&\s]+)""")
                    .find(trimmed)
                    ?.groupValues
                    ?.get(1)
                    ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                    ?.takeIf { !it.matches(Regex("""-?\d+(?:\.\d+)?,-?\d+(?:\.\d+)?""")) }
                    ?.trim()
                    .orEmpty()
            val (lat, lon) = normalizeLatLon(urlLat, urlLon)
            return Destination(name = urlName.ifBlank { fallbackName }, lat = lat, lon = lon)
        }

        val pairMatch = Regex("""(-?\d{1,3}\.\d+)\s*[,，\s]\s*(-?\d{1,3}\.\d+)""").find(trimmed)
        if (pairMatch != null) {
            val a = pairMatch.groupValues[1].toDoubleOrNull()
            val b = pairMatch.groupValues[2].toDoubleOrNull()
            if (a != null && b != null) {
                val (lat, lon) = normalizeLatLon(a, b)
                val urlName =
                    Regex("""(?:^|[?&])(?:poiname|name|dname|title|q)=([^&\s]+)""")
                        .find(trimmed)
                        ?.groupValues
                        ?.get(1)
                        ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                        ?.takeIf { !it.matches(Regex("""-?\d+(?:\.\d+)?,-?\d+(?:\.\d+)?""")) }
                        ?.trim()
                        .orEmpty()
                val label =
                    urlName.ifBlank {
                        trimmed
                            .removeRange(pairMatch.range)
                            .replace(Regex("""https?://\S+"""), "")
                            .trim(' ', ',', '，', '(', ')', '（', '）', '-', ':')
                    }
                return Destination(name = label.ifBlank { fallbackName }, lat = lat, lon = lon)
            }
        }

        return Destination(name = trimmed, lat = null, lon = null)
    }

    private fun normalizeLatLon(
        first: Double,
        second: Double,
    ): Pair<Double, Double> =
        if (kotlin.math.abs(first) > 60.0 && kotlin.math.abs(second) <= 60.0) {
            second to first
        } else {
            first to second
        }

    /**
     * 构造高德/百度/腾讯直达导航或路线规划 URI。
     */
    fun buildNavigationUri(
        pkg: String,
        dest: Destination?,
        fallbackKeyword: String,
    ): String {
        val label = dest?.name?.takeIf(String::isNotBlank) ?: fallbackKeyword
        val encodedLabel = URLEncoder.encode(label, "UTF-8")
        val hasCoords = dest?.hasCoords() == true
        return when (pkg) {
            "com.autonavi.minimap" ->
                if (hasCoords) {
                    "amapuri://navi?sourceApplication=OnceCar&poiname=$encodedLabel&lat=${dest!!.lat}&lon=${dest.lon}&dev=0&style=2"
                } else {
                    "amapuri://route/plan/?sourceApplication=OnceCar&dname=$encodedLabel&dev=0&t=0"
                }

            "com.autonavi.amapauto" ->
                if (hasCoords) {
                    "androidauto://navi?sourceApplication=OnceCar&poiname=$encodedLabel&lat=${dest!!.lat}&lon=${dest.lon}&dev=0&style=2"
                } else {
                    "androidauto://route?sourceApplication=OnceCar&dname=$encodedLabel&dev=0&m=0"
                }

            "com.baidu.BaiduMap" ->
                if (hasCoords) {
                    "baidumap://map/navi?location=${dest!!.lat},${dest.lon}&query=$encodedLabel&coord_type=gcj02&src=OnceCar"
                } else {
                    "baidumap://map/navi?query=$encodedLabel&src=OnceCar"
                }

            "com.tencent.map" ->
                if (hasCoords) {
                    "qqmap://map/routeplan?type=drive&to=$encodedLabel&tocoord=${dest!!.lat},${dest.lon}&referer=OnceCar"
                } else {
                    "qqmap://map/routeplan?type=drive&to=$encodedLabel&referer=OnceCar"
                }

            else ->
                if (hasCoords) {
                    "geo:${dest!!.lat},${dest.lon}?q=${dest.lat},${dest.lon}($encodedLabel)"
                } else {
                    "geo:0,0?q=$encodedLabel"
                }
        }
    }
}
