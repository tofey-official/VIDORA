package com.tensei.ytxtube.mirnahplayer

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat

enum class SubSize(val px1080: Int) { SMALL(32), MEDIUM(40), LARGE(48), XLARGE(56) }
enum class SubColor(val rgb: Int) { WHITE(0xFFFFFF), YELLOW(0xFFEB3B), CYAN(0x4DD0E1), GREEN(0x66BB6A) }
enum class SubBackground(val alpha: Float) { NONE(0f), SEMI(0.55f), OPAQUE(1f) }
enum class SubOutline { NONE, THIN, THICK }
enum class SubPosition(val bottomFraction: Float) { BOTTOM(0.06f), RAISED(0.14f), HIGH(0.28f), HIGHER(0.36f), HIGHEST(0.45f) }

data class SubtitleStyle(
    val size: SubSize = SubSize.MEDIUM,
    val color: SubColor = SubColor.WHITE,
    val background: SubBackground = SubBackground.SEMI,
    val outline: SubOutline = SubOutline.THIN,
    val position: SubPosition = SubPosition.BOTTOM,
    val delayMs: Int = 0,
) {
    companion object {
        val DEFAULT = SubtitleStyle()
        const val DELAY_STEP_MS = 100
        const val DELAY_MAX_MS = 10_000
    }
    fun withDelay(ms: Int) = copy(delayMs = ms.coerceIn(-DELAY_MAX_MS, DELAY_MAX_MS))
}

data class CaptionSpec(
    val foregroundArgb: Int,
    val backgroundArgb: Int,
    val edgeType: Int,
    val edgeArgb: Int,
    val textSizeFraction: Float,
    val bottomPaddingFraction: Float,
    val areaLiftFraction: Float = 0f,
)

object SubtitleStyleMapper {
    private const val OPAQUE = 0xFF000000.toInt()

    @OptIn(UnstableApi::class)
    fun toCaption(s: SubtitleStyle): CaptionSpec = CaptionSpec(
        foregroundArgb = OPAQUE or s.color.rgb,
        backgroundArgb = ((s.background.alpha * 255).toInt() shl 24),
        edgeType = when (s.outline) {
            SubOutline.NONE -> CaptionStyleCompat.EDGE_TYPE_NONE
            SubOutline.THIN -> CaptionStyleCompat.EDGE_TYPE_OUTLINE
            SubOutline.THICK -> CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW
        },
        edgeArgb = OPAQUE,
        textSizeFraction = s.size.px1080 / 1080f,
        bottomPaddingFraction = SubPosition.BOTTOM.bottomFraction,
        areaLiftFraction = s.position.bottomFraction - SubPosition.BOTTOM.bottomFraction,
    )

    fun toVlcOptions(s: SubtitleStyle): List<String> = buildList {
        add("--freetype-rel-fontsize=${(1080f / s.size.px1080 / 1.5f).toInt().coerceIn(6, 40)}")
        add("--freetype-color=${s.color.rgb}")
        add("--freetype-opacity=255")
        add("--freetype-background-color=0")
        add("--freetype-background-opacity=${(s.background.alpha * 255).toInt()}")
        add("--freetype-outline-thickness=${when (s.outline) { SubOutline.NONE -> 0; SubOutline.THIN -> 1; SubOutline.THICK -> 3 }}")
        add("--freetype-outline-color=0")
        add("--sub-margin=${((s.position.bottomFraction * 1080).toInt() - 65).coerceAtLeast(0)}")
    }
}
