package io.github.shaonialife.cardeck.launcher

import io.github.shaonialife.cardeck.render.CARD_MARGIN_PX
import io.github.shaonialife.cardeck.render.DASH_GAP_PX

/** Shared stream-space geometry: rendering, virtual display size and touch inverse mapping. */
internal data class PinnedRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    fun point(x: Int, y: Int, w: Int, h: Int, clamp: Boolean): Pair<Int, Int>? {
        if (width <= 0 || height <= 0 || w <= 0 || h <= 0) return null
        if (!clamp && (x !in left until right || y !in top until bottom)) return null
        return (((x.coerceIn(left, right - 1) - left).toLong() * w / width).toInt()) to
            (((y.coerceIn(top, bottom - 1) - top).toLong() * h / height).toInt())
    }
}
internal fun pinnedCardRect(
    portrait: Boolean, appW: Int, appH: Int, dockW: Int,
    splitCenter: Float, safeTop: Int, safeBottom: Int, safeRight: Int = 0,
): PinnedRect? {
    val start = (splitCenter + DASH_GAP_PX / 2f).toInt()
    val rect = if (portrait) PinnedRect(CARD_MARGIN_PX, start, appW - CARD_MARGIN_PX, appH - CARD_MARGIN_PX)
        else PinnedRect(start, safeTop, dockW + appW - safeRight.coerceAtLeast(0) - CARD_MARGIN_PX, appH - safeBottom)
    return rect.takeIf { it.width > 0 && it.height > 0 && splitCenter >= 0f }
}
