package io.github.shaonialife.cardeck.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import io.github.shaonialife.cardeck.R

/**
 * 英雄卡「连接状态」视觉（OnceCar 纯黑 OLED 防烧屏同心环）：
 * 三层低眩光细同心圆环，避免大面积高亮像素长驻：
 *  IDLE       极暗静止三环
 *  CONNECTING 青环脉冲呼吸（1.8s，由内向外相位错开）
 *  CONNECTED  内环清晰柔和青 + 外两环低亮度慢呼吸（3.6s）
 * 设计稿坐标以 210×176 为基准，按较短边等比缩放。
 */
class SignalWavesView
    @JvmOverloads
    constructor(
        context: Context,
        attrs: AttributeSet? = null,
    ) : View(context, attrs) {
        enum class State { IDLE, CONNECTING, CONNECTED }

        var state: State = State.IDLE
            private set

        private val ringPaint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
            }

        private val designWidth = 210f
        private val designHeight = 176f
        private val radii = floatArrayOf(50f, 68f, 84f)
        private val ringWidths = floatArrayOf(2.0f, 1.4f, 1.1f)

        private var animator: ValueAnimator? = null
        private var phase = 0f

        fun setState(next: State) {
            if (state == next) return
            state = next
            startAnimation()
            invalidate()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            startAnimation()
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            animator = null
            super.onDetachedFromWindow()
        }

        private fun startAnimation() {
            animator?.cancel()
            if (state == State.IDLE) {
                invalidate()
                return
            }
            val period = if (state == State.CONNECTING) 1_800L else 3_600L
            val newAnim =
                ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = period
                    repeatCount = ValueAnimator.INFINITE
                    interpolator = LinearInterpolator()
                    addUpdateListener { a ->
                        phase = (a.animatedValue as Float) * 2f * Math.PI.toFloat()
                        invalidate()
                    }
                }
            animator = newAnim
            post(newAnim::start)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val scale = minOf(width / designWidth, height / designHeight)
            val centerX = width / 2f
            val centerY = height / 2f

            val baseColor =
                when (state) {
                    State.IDLE -> currentColor(R.color.m3_wave_idle)
                    State.CONNECTING -> currentColor(R.color.m3_wave_connecting)
                    State.CONNECTED -> currentColor(R.color.m3_wave_connected)
                }

            for (i in radii.indices) {
                val alpha =
                    when (state) {
                        State.IDLE -> when (i) {
                            0 -> 0.55f
                            1 -> 0.36f
                            else -> 0.22f
                        }
                        State.CONNECTING -> {
                            val wave = 0.5f + 0.5f * kotlin.math.sin(phase - i * 1.15f)
                            (0.18f + 0.52f * wave) * (1f - i * 0.16f)
                        }
                        State.CONNECTED -> {
                            if (i == 0) {
                                0.72f
                            } else {
                                val wave = 0.5f + 0.5f * kotlin.math.sin(phase - i * 1.4f)
                                (0.16f + 0.26f * wave) * (1f - (i - 1) * 0.25f)
                            }
                        }
                    }
                ringPaint.color = baseColor
                ringPaint.alpha = (alpha.coerceIn(0.12f, 0.85f) * 255).toInt()
                ringPaint.strokeWidth = ringWidths[i] * scale
                canvas.drawCircle(centerX, centerY, radii[i] * scale, ringPaint)
            }
        }

        private fun currentColor(id: Int) =
            androidx.core.content.ContextCompat
                .getColor(context, id)
    }
