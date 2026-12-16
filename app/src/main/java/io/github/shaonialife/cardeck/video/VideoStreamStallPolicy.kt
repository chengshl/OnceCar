package io.github.shaonialife.cardeck.video

/** Monotonic video socket progress, independent of the RTSP control channel. */
internal object VideoStreamStallPolicy {
    fun isStalled(nowMs: Long, lastProgressMs: Long, timeoutMs: Long, running: Boolean): Boolean =
        running && timeoutMs > 0L && lastProgressMs > 0L &&
            nowMs >= lastProgressMs && nowMs - lastProgressMs >= timeoutMs
}
