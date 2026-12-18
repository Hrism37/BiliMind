package com.bilimind.feature.parse

import com.bilimind.core.common.repo.ParseMode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 解析模式文案与底部提示的单测。
 *
 * 这些文案决定了用户能否分清「仅转文字（不花钱、不调 AI）」与「AI 智能解析（需要模型）」，
 * 以及点下主按钮到底会发生什么；写错会直接造成误选，值得钉住。
 */
class ParseModeCopyTest {

    @Test
    fun `仅转文字 标签与副说明`() {
        assertEquals("仅转文字", parseModeLabel(ParseMode.TEXT_ONLY))
        assertEquals(
            "只出转写稿，不调用 AI；不需要 LLM Key",
            parseModeDescription(ParseMode.TEXT_ONLY),
        )
        assertEquals("开始转写", startButtonLabel(ParseMode.TEXT_ONLY))
    }

    @Test
    fun `AI 解析 标签与副说明`() {
        assertEquals("AI 智能解析", parseModeLabel(ParseMode.AI))
        assertEquals(
            "转写后生成总结与对话；需要配置模型",
            parseModeDescription(ParseMode.AI),
        )
        assertEquals("开始转写并总结", startButtonLabel(ParseMode.AI))
    }

    @Test
    fun `一个分 P 都没选时提示先勾选`() {
        assertEquals("至少选择一个分 P 才能开始。", partSelectionHint(0, 3))
        // totalParts 为 0 时同样不应显示「已选 0 / 0 个分 P」。
        assertEquals("至少选择一个分 P 才能开始。", partSelectionHint(0, 0))
    }

    @Test
    fun `多 P 视频显示已选数量`() {
        assertEquals("已选 1 / 3 个分 P", partSelectionHint(1, 3))
        assertEquals("已选 3 / 3 个分 P", partSelectionHint(3, 3))
    }

    @Test
    fun `单 P 视频不显示比例`() {
        assertEquals("将转写 1 个分 P", partSelectionHint(1, 1))
    }
}
