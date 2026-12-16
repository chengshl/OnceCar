package io.github.shaonialife.cardeck.launcher

import android.content.ComponentName
import android.content.Context

/** Port of shaonialife/cardeck 332d51e2 DashCardPrefs (MIT).
 * A selected app gets a dedicated car screen, never a phone task removal.
 * Mode changes take effect on the next car session. */
object DashCardPrefs {
    const val MODE_MUSIC = "music"
    const val MODE_APP = "app"
    private const val KEY_MODE = "dashCardMode"
    private const val KEY_PKG = "dashCardPackage"
    private fun prefs(context: Context) = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    fun pinnedPackage(context: Context): String? = prefs(context).getString(KEY_PKG, null)
    fun mode(context: Context): String = prefs(context).getString(KEY_MODE, MODE_MUSIC) ?: MODE_MUSIC
    fun set(context: Context, packageName: String?) {
        val edit = prefs(context).edit().putString(KEY_MODE, if (packageName == null) MODE_MUSIC else MODE_APP)
        if (packageName != null) edit.putString(KEY_PKG, packageName)
        edit.apply()
    }
    fun resolve(context: Context): ComponentName? = resolveDashCard(mode(context), pinnedPackage(context)) { pkg ->
        if (pkg == context.packageName || VirtualLauncher.isMapPackage(pkg) ||
            pkg == DefaultMapPrefs.manualPackage(context)) return@resolveDashCard null
        val pm = context.packageManager
        val launch = pm.getLaunchIntentForPackage(pkg) ?: return@resolveDashCard null
        val info = pm.resolveActivity(launch, 0)?.activityInfo ?: return@resolveDashCard null
        if (info.packageName != pkg || !info.enabled || !info.exported || !info.permission.isNullOrEmpty()) null
        else ComponentName(pkg, info.name)
    }
}

internal fun <T> resolveDashCard(mode: String?, pkg: String?, componentFor: (String) -> T?): T? =
    if (mode == DashCardPrefs.MODE_APP && !pkg.isNullOrBlank()) componentFor(pkg) else null
