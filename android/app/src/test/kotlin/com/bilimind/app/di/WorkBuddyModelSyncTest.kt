package com.bilimind.app.di

import com.bilimind.core.common.model.AiProviderConfig
import com.bilimind.core.common.model.ProviderKind
import com.bilimind.data.llm.workbuddy.WbContextWindow
import com.bilimind.data.llm.workbuddy.WbModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [planWorkBuddyModelSync] 的纯函数单测：目录模型 → 现有配置的合并计划。
 *
 * 重点验证「不销毁用户手工配置」与首次同步默认模型的两条边界。
 */
class WorkBuddyModelSyncTest {

    private fun model(
        id: String,
        name: String = id,
        context: Int? = null,
        maxOutput: Int = 8192,
    ) = WbModel(
        id = id,
        name = name,
        maxOutputTokens = maxOutput,
        contextWindow = context?.let { WbContextWindow(defaultLength = it) },
    )

    private fun existing(
        id: String,
        kind: ProviderKind = ProviderKind.WORKBUDDY,
    ) = AiProviderConfig(
        id = id,
        kind = kind,
        displayName = "我的自定义名",
        baseUrl = "https://example.com/custom",
        modelId = id.substringAfter(":"),
        hasKey = false,
        maxContextTokens = 1,
        temperature = 0.7,
        maxOutputTokens = 4096,
        timeoutMs = 60_000L,
        supportsStream = true,
        supportsMultiTurn = true,
        isDefaultForSummary = true,
        isDefaultForChat = false,
        disabledReason = "disabled-by-user",
    )

    @Test
    fun `空仓库首次同步给第一个模型设默认且忽略空白 id`() {
        val models = listOf(model("blank-ignored").copy(id = ""), model("m1", "模型一", context = 128_000), model("m2"))
        val plan = planWorkBuddyModelSync(models, existing = emptyList())

        assertEquals(2, plan.total)
        assertEquals(2, plan.added)
        assertEquals(0, plan.updated)
        assertEquals(0, plan.unchanged)
        assertEquals(2, plan.toSave.size)

        val first = plan.toSave[0]
        assertEquals("workbuddy:m1", first.id)
        assertEquals(ProviderKind.WORKBUDDY, first.kind)
        assertEquals("模型一", first.displayName)
        assertEquals(128_000, first.maxContextTokens)
        assertTrue(first.isDefaultForSummary)
        assertTrue(first.isDefaultForChat)

        val second = plan.toSave[1]
        assertEquals("workbuddy:m2", second.id)
        assertFalse(second.isDefaultForSummary)
        assertFalse(second.isDefaultForChat)
    }

    @Test
    fun `重复模型 id 只保留一个`() {
        val plan = planWorkBuddyModelSync(
            models = listOf(model("m1", "A"), model("m1", "B")),
            existing = emptyList(),
        )
        assertEquals(1, plan.total)
        assertEquals(1, plan.added)
        assertEquals("A", plan.toSave.single().displayName)
    }

    @Test
    fun `已存在同 id 配置时保留用户字段并刷新目录派生字段`() {
        val old = existing("workbuddy:m1")
        val plan = planWorkBuddyModelSync(
            models = listOf(model("m1", "新名字", context = 200_000, maxOutput = 16_000)),
            existing = listOf(old),
        )
        assertEquals(0, plan.added)
        assertEquals(1, plan.updated)
        assertEquals(0, plan.unchanged)
        val saved = plan.toSave.single()
        // 用户字段原样保留
        assertEquals("我的自定义名", saved.displayName)
        assertEquals("https://example.com/custom", saved.baseUrl)
        assertEquals(0.7, saved.temperature, 0.0)
        assertEquals(4096, saved.maxOutputTokens)
        assertEquals(60_000L, saved.timeoutMs)
        assertTrue(saved.isDefaultForSummary)
        assertFalse(saved.isDefaultForChat)
        assertEquals("disabled-by-user", saved.disabledReason)
        // 目录派生字段按新目录刷新
        assertEquals(200_000, saved.maxContextTokens)
        assertEquals("m1", saved.modelId)
    }

    @Test
    fun `已存在且内容一致时视为未变化且不重写`() {
        val wb = model("m1", "模型一", context = 128_000, maxOutput = 8192)
        // 先在没有已有配置的前提下得到一份目录派生结果，再把「用户差异」抹平，
        // 只留下仓库读回时必然为 false 的 hasKey。
        val stored = planWorkBuddyModelSync(listOf(wb), existing = emptyList()).toSave.single().copy(
            hasKey = false,
            isDefaultForSummary = false,
            isDefaultForChat = false,
        )
        val plan = planWorkBuddyModelSync(
            models = listOf(wb),
            existing = listOf(stored),
        )
        assertEquals("hasKey 差异不应触发重写", 0, plan.toSave.size)
        assertEquals(0, plan.added)
        assertEquals(0, plan.updated)
        assertEquals(1, plan.unchanged)
    }

    @Test
    fun `同 id 被非 WorkBuddy 手工配置占用时跳过`() {
        val manual = existing("workbuddy:m1", kind = ProviderKind.DEEPSEEK)
        val plan = planWorkBuddyModelSync(
            models = listOf(model("m1")),
            existing = listOf(manual),
        )
        assertEquals(1, plan.total)
        assertEquals(0, plan.added)
        assertEquals(0, plan.updated)
        assertEquals(0, plan.unchanged)
        assertTrue(plan.toSave.isEmpty())
    }

    @Test
    fun `目录里消失的旧模型不进入写入计划也不被删除`() {
        val old = existing("workbuddy:old")
        val plan = planWorkBuddyModelSync(
            models = listOf(model("m1")),
            existing = listOf(old),
        )
        assertEquals(1, plan.total)
        assertEquals(1, plan.added)
        assertTrue(plan.toSave.none { it.id == "workbuddy:old" })
        // 已有配置非空，新模型不带默认标记
        assertFalse(plan.toSave.single().isDefaultForSummary)
    }
}
