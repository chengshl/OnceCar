package io.github.shaonialife.cardeck.service

/**
 * 线程安全的 MediaProjection 生命周期槽位（纯 Kotlin，便于单测验证竞态）。
 *
 * 解决两个真机竞态：
 *  1. 断开/取消连接时 `stopService()` 是异步的，若不立即同步清零并停用旧投影，用户秒点重连会
 *     误把即将被系统回收的旧投影当成「权限已就绪」，连上后随即丢失音频；
 *  2. 旧投影 `stop()` 后 Android 异步投递迟到的 `MediaProjection.Callback.onStop()`，若不比对
 *     引用身份，可能把刚刚重新授权的新投影误清为 null。
 */
internal class MediaProjectionSlot<T : Any> {
    @Volatile
    private var currentValue: T? = null

    val current: T?
        get() = currentValue

    /** 写入新投影；若先前已有残留投影则先取出交由调用方安全停止。 */
    fun install(
        projection: T,
        stopPrevious: (T) -> Unit = {},
    ) {
        val previous =
            synchronized(this) {
                val old = currentValue
                currentValue = projection
                if (old !== projection) old else null
            }
        if (previous != null) {
            stopPrevious(previous)
        }
    }

    /** 主动失效当前投影并回调停止；返回调用前是否持有有效投影。 */
    fun invalidate(stopAction: (T) -> Unit = {}): Boolean {
        val stale =
            synchronized(this) {
                val old = currentValue
                currentValue = null
                old
            }
        if (stale != null) {
            stopAction(stale)
            return true
        }
        return false
    }

    /**
     * 响应系统 `MediaProjection.Callback.onStop()`：仅当当前槽位仍指向同一实例时才清零。
     * 返回 true 表示当前有效投影确实被系统终止；返回 false 表示该回调属于已失效或已替换的旧实例。
     */
    fun onSystemStopped(projection: T): Boolean =
        synchronized(this) {
            if (currentValue === projection) {
                currentValue = null
                true
            } else {
                false
            }
        }
}
