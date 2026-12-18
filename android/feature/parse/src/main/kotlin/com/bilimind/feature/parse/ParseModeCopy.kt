package com.bilimind.feature.parse

import com.bilimind.core.common.repo.ParseMode

/**
 * 解析页与首页共用的模式文案（纯函数，便于单测）。
 *
 * 两个页面各自维护一份实现而不是跨 feature 互相依赖：
 * feature 模块之间不应建立编译期依赖，文案只有两行，重复的成本远小于模块耦合。
 */
internal fun parseModeLabel(mode: ParseMode): String = when (mode) {
    ParseMode.TEXT_ONLY -> "仅转文字"
    ParseMode.AI -> "AI 智能解析"
}

internal fun parseModeDescription(mode: ParseMode): String = when (mode) {
    ParseMode.TEXT_ONLY -> "只出转写稿，不调用 AI；不需要 LLM Key"
    ParseMode.AI -> "转写后生成总结与对话；需要配置模型"
}

/**
 * 底部主按钮文案。
 *
 * 直接写出动作结果（转写 / 转写并总结），而不是笼统的「开始」：
 * 用户选完模式后最需要确认的就是「点下去会发生什么」。
 */
internal fun startButtonLabel(mode: ParseMode): String = when (mode) {
    ParseMode.TEXT_ONLY -> "开始转写"
    ParseMode.AI -> "开始转写并总结"
}

/**
 * 分 P 选择提示。
 *
 * [selectedCount] 由调用方按视频实际存在的分 P 统计，而不是直接用 selectedCids.size：
 * 勾选集合里可能残留已不存在的 cid，直接取集合大小会显示「已选 3 / 2」这种自相矛盾的数。
 */
internal fun partSelectionHint(selectedCount: Int, totalParts: Int): String = when {
    selectedCount <= 0 -> "至少选择一个分 P 才能开始。"
    totalParts > 1 -> "已选 $selectedCount / $totalParts 个分 P"
    else -> "将转写 1 个分 P"
}
