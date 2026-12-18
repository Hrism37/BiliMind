package com.bilimind.feature.transcript

import kotlin.math.abs

/**
 * 阅读排版的数值映射（纯函数，不依赖 Compose / Android，方便单测与预览）。
 *
 * 为什么把映射独立出来：
 * 1. [com.bilimind.core.common.repo.PreferencesStore] 里存的是「倍率」而不是「行距倍数」，
 *    但工具条面向用户展示的是 1.5 / 1.65 / 1.8 三档——同一套换算 ViewModel（写偏好）和
 *    Screen（高亮当前档）都要用，散在两处容易不一致；
 * 2. 默认值 `readerLineHeightScale = 1f` 对应 [com.bilimind.core.ui.theme.ReaderTokens.bodyLineHeight]
 *    （28sp），即默认行距 = 28sp / 17sp ≈ 1.65 倍字号，所以 1.65 档的倍率恰好是 1.0；
 * 3. 数据层可能按百分位截断存储（见 DataStorePreferencesStore），所以换算结果统一
 *    四舍五入到两位小数，并选取 0.91 / 1.0 / 1.09 这类对截断不敏感的值。
 */
internal object ReaderDisplay {

    /** 默认行高与默认字号之比 ≈ 1.65（28sp / 17sp）。 */
    const val BASE_LINE_RATIO = 1.65f

    /** 行距三档（相对字号的倍数）：紧凑 / 默认 / 宽松。 */
    val LINE_HEIGHT_PRESETS = listOf(1.5f, 1.65f, 1.8f)

    /** 字号倍率下限（太小影响中文可读性）。 */
    const val MIN_FONT_SCALE = 0.85f

    /** 字号倍率上限（再大正文一屏放不下几行）。 */
    const val MAX_FONT_SCALE = 1.35f

    /** 每次点 A- / A+ 的步进。 */
    const val FONT_SCALE_STEP = 0.1f

    /**
     * 四舍五入到两位小数。
     *
     * 为什么不用 `DecimalFormat`：避免 Locale 差异（某些区域用逗号作小数点），
     * `Math.round(x * 100) / 100` 在 JVM/Android 上结果稳定。
     */
    fun roundScale(value: Float): Float = Math.round(value * 100f) / 100f

    /** 行距档位 → 存进 `UserPreferences.readerLineHeightScale` 的倍率（相对默认 28sp）。 */
    fun scaleForPreset(preset: Float): Float = roundScale(preset / BASE_LINE_RATIO)

    /** 行距档位的展示文案（1.5 / 1.65 / 1.8）。不用 String.format 是避免 Locale 把小数点变成逗号。 */
    fun labelForPreset(preset: Float): String = when (preset) {
        1.5f -> "1.5"
        1.65f -> "1.65"
        1.8f -> "1.8"
        else -> preset.toString()
    }

    /** 存下来的倍率 → 最接近的行距档位（用于高亮工具条上的当前档）。 */
    fun nearestPreset(scale: Float): Float =
        LINE_HEIGHT_PRESETS.minByOrNull { preset -> abs(scaleForPreset(preset) - scale) }
            ?: BASE_LINE_RATIO

    /** 把字号倍率夹到允许区间并四舍五入；界面与 ViewModel 共用，避免两边夹出不同值。 */
    fun clampFontScale(scale: Float): Float =
        roundScale(scale.coerceIn(MIN_FONT_SCALE, MAX_FONT_SCALE))
}
