package io.github.shaonialife.cardeck.launcher

/**
 * 仪表盘右侧音乐卡片的纯几何比例计算器（按实际宽高 dp 自适应）：
 * - 方屏 / 竖长卡片（如别克 E5 移除上方地图条后的整高右侧卡）：居中大封面 + 居中标题/歌手 +
 *   独立双端进度时间 + 大热区播放键；
 * - 宽矮卡片（如竖屏底部分屏或极宽拖拉）：自动切换左图右文横排，避免垂直溢出。
 */
internal data class DashMediaLayoutMetrics(
    val stacked: Boolean,
    val showCover: Boolean,
    val coverSizeDp: Float,
    val coverCornerDp: Float,
    val coverPlaceholderPaddingDp: Float,
    val metaGapDp: Float,
    val titleSp: Float,
    val artistSp: Float,
    val sourceSp: Float,
    val playButtonDp: Float,
    val playPaddingDp: Float,
    val sideButtonDp: Float,
    val sidePaddingDp: Float,
    val buttonGapDp: Float,
    val paddingHorizontalDp: Float,
    val paddingVerticalDp: Float,
) {
    companion object {
        fun compute(
            widthDp: Float,
            heightDp: Float,
        ): DashMediaLayoutMetrics {
            val safeW = widthDp.coerceAtLeast(120f)
            val safeH = heightDp.coerceAtLeast(140f)
            val stacked = safeH >= 255f && safeW < safeH * 1.38f

            val compact = safeW < 225f || safeH < 235f
            val medium = !compact && (safeW < 305f || safeH < 310f)

            val showCover: Boolean
            val coverSizeDp: Float
            if (stacked) {
                showCover = true
                // 预留：上下内边距 + 来源标签 + 标题(最多2行)/歌手 + 进度条/时间 + 底部控制栏
                val reservedVerticalDp = if (compact) 186f else if (medium) 204f else 222f
                val maxByHeight = (safeH - reservedVerticalDp).coerceAtLeast(76f)
                val maxByWidth = safeW * (if (compact) 0.54f else 0.46f)
                coverSizeDp = minOf(maxByWidth, maxByHeight).coerceIn(76f, 156f)
            } else {
                showCover = safeW >= 185f
                coverSizeDp =
                    if (!showCover) {
                        0f
                    } else {
                        minOf(safeH * 0.46f, safeW * 0.30f).coerceIn(68f, 136f)
                    }
            }

            val coverCornerDp =
                if (coverSizeDp > 0f) (coverSizeDp * 0.115f).coerceIn(10f, 16f) else 10f
            val coverPlaceholderPaddingDp =
                if (coverSizeDp > 0f) (coverSizeDp * 0.27f).coerceIn(18f, 40f) else 18f

            val titleSp =
                when {
                    compact -> 15.5f
                    medium -> 17.5f
                    else -> 19.5f
                }
            val artistSp =
                when {
                    compact -> 11.5f
                    medium -> 12.5f
                    else -> 13.5f
                }
            val sourceSp = if (compact) 10.5f else 11.5f

            val playButtonDp =
                when {
                    compact -> 48f
                    medium -> 54f
                    else -> 58f
                }
            val sideButtonDp =
                when {
                    compact -> 42f
                    medium -> 46f
                    else -> 50f
                }
            val buttonGapDp =
                when {
                    compact -> 14f
                    medium -> 22f
                    else -> 28f
                }

            val paddingHorizontalDp =
                when {
                    safeW < 225f -> 12f
                    safeW < 305f -> 16f
                    else -> 20f
                }
            val paddingVerticalDp = if (safeH < 245f) 10f else 14f
            val metaGapDp =
                if (stacked) {
                    if (safeH < 300f) 8f else 12f
                } else {
                    14f
                }

            return DashMediaLayoutMetrics(
                stacked = stacked,
                showCover = showCover,
                coverSizeDp = coverSizeDp,
                coverCornerDp = coverCornerDp,
                coverPlaceholderPaddingDp = coverPlaceholderPaddingDp,
                metaGapDp = metaGapDp,
                titleSp = titleSp,
                artistSp = artistSp,
                sourceSp = sourceSp,
                playButtonDp = playButtonDp,
                playPaddingDp = (playButtonDp * 0.24f).coerceIn(10f, 15f),
                sideButtonDp = sideButtonDp,
                sidePaddingDp = (sideButtonDp * 0.24f).coerceIn(9f, 13f),
                buttonGapDp = buttonGapDp,
                paddingHorizontalDp = paddingHorizontalDp,
                paddingVerticalDp = paddingVerticalDp,
            )
        }
    }
}
