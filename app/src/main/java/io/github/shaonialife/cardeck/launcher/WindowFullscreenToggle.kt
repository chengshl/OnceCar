package io.github.shaonialife.cardeck.launcher

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import io.github.shaonialife.cardeck.render.CARD_MARGIN_PX
import io.github.shaonialife.cardeck.render.OverlayCard

/** Screen-space bounds shared by the GL button and touch interception. */
internal data class WindowButtonBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    fun contains(x: Float, y: Float): Boolean =
        x >= left && x < right && y >= top && y < bottom
}

/** Allowed top-left travel, in stream coordinates. Positions are normalized for resize/reconnect. */
internal data class WindowButtonRange(
    val minX: Float,
    val minY: Float,
    val maxX: Float,
    val maxY: Float,
    val size: Float,
) {
    fun at(x: Float, y: Float): WindowButtonBounds {
        val left = minX + (maxX - minX) * x.coerceIn(0f, 1f)
        val top = minY + (maxY - minY) * y.coerceIn(0f, 1f)
        return WindowButtonBounds(left, top, left + size, top + size)
    }

    fun position(left: Float, top: Float): Pair<Float, Float> =
        (if (maxX > minX) ((left - minX) / (maxX - minX)).coerceIn(0f, 1f) else 0f) to
            (if (maxY > minY) ((top - minY) / (maxY - minY)).coerceIn(0f, 1f) else 1f)
}

/** Dashboard map-window maximize / restore. Never changes task or display ownership. */
internal object WindowFullscreenToggle {
    fun bounds(
        streamW: Int,
        streamH: Int,
        dockW: Int,
        dockAtBottom: Boolean,
        mapTileW: Int,
        mapTileH: Int,
        tileTop: Int,
        tileBottom: Int,
        maximized: Boolean,
    ): WindowButtonBounds? = range(
        streamW, streamH, dockW, dockAtBottom, mapTileW, mapTileH, tileTop, tileBottom, maximized,
    )?.at(0f, 1f)

    fun range(
        streamW: Int,
        streamH: Int,
        dockW: Int,
        dockAtBottom: Boolean,
        mapTileW: Int,
        mapTileH: Int,
        tileTop: Int,
        tileBottom: Int,
        maximized: Boolean,
    ): WindowButtonRange? {
        if (mapTileW <= 0 || mapTileH <= 0) return null
        val left = if (dockAtBottom) CARD_MARGIN_PX else dockW + CARD_MARGIN_PX
        val bottom = if (dockAtBottom) CARD_MARGIN_PX + mapTileH else streamH - tileBottom
        val top = if (dockAtBottom) CARD_MARGIN_PX else maxOf(tileTop, bottom - mapTileH)
        return appRange(streamW, streamH, left, top, mapTileW, bottom - top, maximized)
    }

    /** For third-party apps, use actual visible content bounds (including optional safe fit). */
    fun appBounds(
        streamW: Int,
        streamH: Int,
        windowLeft: Int,
        windowTop: Int,
        windowW: Int,
        windowH: Int,
        maximized: Boolean,
    ): WindowButtonBounds? =
        appRange(streamW, streamH, windowLeft, windowTop, windowW, windowH, maximized)?.at(0f, 1f)

    fun appRange(
        streamW: Int,
        streamH: Int,
        windowLeft: Int,
        windowTop: Int,
        windowW: Int,
        windowH: Int,
        maximized: Boolean,
    ): WindowButtonRange? {
        if (streamW <= 0 || streamH <= 0 || windowW <= 0 || windowH <= 0) return null
        val shorter = minOf(streamW, streamH).toFloat()
        val size = (shorter * 0.105f).coerceIn(48f, 84f)
        val inset = (shorter * 0.02f).coerceIn(8f, 20f)
        val left = (if (maximized) 0 else windowLeft.coerceAtLeast(0)).toFloat() + inset
        val top = (if (maximized) 0 else windowTop.coerceAtLeast(0)).toFloat() + inset
        val right = (if (maximized) streamW else minOf(streamW, windowLeft + windowW)).toFloat() - inset - size
        val bottom = (if (maximized) streamH else minOf(streamH, windowTop + windowH)).toFloat() - inset - size
        if (right < left || bottom < top) return null
        return WindowButtonRange(left, top, right, bottom, size)
    }

    fun paint(bounds: WindowButtonBounds, maximized: Boolean): OverlayCard {
        val edge = (bounds.right - bounds.left).toInt().coerceAtLeast(1)
        val bitmap = Bitmap.createBitmap(edge, edge, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val s = edge.toFloat()
        paint.color = Color.argb(64, 17, 22, 30)
        canvas.drawRoundRect(0f, 0f, s, s, s * .23f, s * .23f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeJoin = Paint.Join.ROUND
        paint.strokeWidth = s * .053f
        paint.color = Color.argb(210, 255, 255, 255)
        val cx = s * .5f
        for (sx in floatArrayOf(-1f, 1f)) {
            for (sy in floatArrayOf(-1f, 1f)) {
                if (maximized) {
                    val tipX = cx + sx * s * .09f
                    val tipY = cx + sy * s * .09f
                    canvas.drawLine(cx + sx * s * .29f, cx + sy * s * .29f, tipX, tipY, paint)
                    canvas.drawLine(tipX + sx * s * .11f, tipY, tipX, tipY, paint)
                    canvas.drawLine(tipX, tipY + sy * s * .11f, tipX, tipY, paint)
                } else {
                    val endX = cx + sx * s * .29f
                    val endY = cx + sy * s * .29f
                    canvas.drawLine(cx + sx * s * .09f, cx + sy * s * .09f, endX, endY, paint)
                    canvas.drawLine(endX - sx * s * .12f, endY, endX, endY, paint)
                    canvas.drawLine(endX, endY - sy * s * .12f, endX, endY, paint)
                }
            }
        }
        return OverlayCard(bitmap, bounds.left, bounds.top, bounds.right, bounds.bottom)
    }
}
