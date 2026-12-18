package com.bilimind.feature.download

import com.bilimind.core.common.model.DownloadState
import com.bilimind.core.ui.component.PillTone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 下载页展示逻辑的纯函数单测。
 *
 * 为什么测这些：阶段映射与模式文案是「从真实字段推导用户看到的话」，
 * 一旦字段语义或引擎状态机被改，这里会先红，而不是等用户在界面上看到编造的信息。
 * 不测 Compose 渲染（本机不跑编译/界面测试），只锁文案与序列。
 */
class DownloadPresentationTest {

    private fun statuses(
        state: DownloadState,
        downloadedBytes: Long = 0L,
        chunkCompleted: Int = 0,
        chunkTotal: Int = 0,
    ): List<StageStepStatus> =
        stageStepsFor(state, downloadedBytes, chunkCompleted, chunkTotal).map { it.status }

    private fun row(
        state: DownloadState,
        taskId: String = "task-1",
        detailText: String = "",
        downloadedBytes: Long = 0L,
        chunkCompleted: Int = 0,
        chunkTotal: Int = 0,
        concurrency: Int = 0,
        rangeSupported: Boolean = false,
    ): DownloadRowUi = DownloadRowUi(
        taskId = taskId,
        title = "测试视频",
        state = state,
        stateLabel = stateLabel(state),
        progress = 0f,
        percentText = "--",
        bytesText = "0 B",
        speedText = null,
        etaText = null,
        errorText = null,
        detailText = detailText,
        targetPath = "",
        downloadedBytes = downloadedBytes,
        chunkCompleted = chunkCompleted,
        chunkTotal = chunkTotal,
        concurrency = concurrency,
        rangeSupported = rangeSupported,
    )

    // --- 阶段映射 -------------------------------------------------------------

    @Test
    fun `阶段顺序固定为 排队-下载-合并-完成`() {
        val labels = stageStepsFor(DownloadState.DOWNLOADING, 1L, 0, 4).map { it.stage.label }
        assertEquals(listOf("排队", "下载", "合并", "完成"), labels)
    }

    @Test
    fun `排队时只把第一步标为当前`() {
        assertEquals(
            listOf(
                StageStepStatus.CURRENT,
                StageStepStatus.TODO,
                StageStepStatus.TODO,
                StageStepStatus.TODO,
            ),
            statuses(DownloadState.WAITING),
        )
    }

    @Test
    fun `下载中时排队已完成 下载为当前`() {
        assertEquals(
            listOf(
                StageStepStatus.DONE,
                StageStepStatus.CURRENT,
                StageStepStatus.TODO,
                StageStepStatus.TODO,
            ),
            statuses(DownloadState.DOWNLOADING, downloadedBytes = 1024L, chunkTotal = 4),
        )
    }

    @Test
    fun `合并中时前两步已完成 合并为当前`() {
        assertEquals(
            listOf(
                StageStepStatus.DONE,
                StageStepStatus.DONE,
                StageStepStatus.CURRENT,
                StageStepStatus.TODO,
            ),
            statuses(DownloadState.MERGING, downloadedBytes = 4096L, chunkCompleted = 4, chunkTotal = 4),
        )
    }

    @Test
    fun `完成时前三步已完成 最后一步为当前`() {
        assertEquals(
            listOf(
                StageStepStatus.DONE,
                StageStepStatus.DONE,
                StageStepStatus.DONE,
                StageStepStatus.CURRENT,
            ),
            statuses(
                DownloadState.COMPLETED,
                downloadedBytes = 4096L,
                chunkCompleted = 4,
                chunkTotal = 4,
            ),
        )
    }

    @Test
    fun `排队阶段暂停标在排队步`() {
        assertEquals(
            listOf(
                StageStepStatus.PAUSED,
                StageStepStatus.TODO,
                StageStepStatus.TODO,
                StageStepStatus.TODO,
            ),
            statuses(DownloadState.PAUSED, downloadedBytes = 0L, chunkCompleted = 0, chunkTotal = 4),
        )
    }

    @Test
    fun `已下载过字节时暂停标在下载步`() {
        assertEquals(
            listOf(
                StageStepStatus.DONE,
                StageStepStatus.PAUSED,
                StageStepStatus.TODO,
                StageStepStatus.TODO,
            ),
            statuses(DownloadState.PAUSED, downloadedBytes = 2048L, chunkCompleted = 1, chunkTotal = 4),
        )
    }

    @Test
    fun `只有已完成块没有字节统计时也认为下载已开始`() {
        assertEquals(
            listOf(
                StageStepStatus.DONE,
                StageStepStatus.PAUSED,
                StageStepStatus.TODO,
                StageStepStatus.TODO,
            ),
            statuses(DownloadState.PAUSED, downloadedBytes = 0L, chunkCompleted = 1, chunkTotal = 4),
        )
    }

    @Test
    fun `分块未完成时失败标在下载步`() {
        assertEquals(
            listOf(
                StageStepStatus.DONE,
                StageStepStatus.FAILED,
                StageStepStatus.TODO,
                StageStepStatus.TODO,
            ),
            statuses(DownloadState.FAILED, downloadedBytes = 2048L, chunkCompleted = 2, chunkTotal = 4),
        )
    }

    @Test
    fun `全部块完成但状态为失败时标在合并步`() {
        assertEquals(
            listOf(
                StageStepStatus.DONE,
                StageStepStatus.DONE,
                StageStepStatus.FAILED,
                StageStepStatus.TODO,
            ),
            statuses(DownloadState.FAILED, downloadedBytes = 4096L, chunkCompleted = 4, chunkTotal = 4),
        )
    }

    @Test
    fun `chunkTotal 为 0 的失败不会被误判成合并失败`() {
        assertEquals(
            listOf(
                StageStepStatus.DONE,
                StageStepStatus.FAILED,
                StageStepStatus.TODO,
                StageStepStatus.TODO,
            ),
            statuses(DownloadState.FAILED, downloadedBytes = 0L, chunkCompleted = 0, chunkTotal = 0),
        )
    }

    // --- 模式文案 -------------------------------------------------------------

    @Test
    fun `不支持 Range 时显示普通流式`() {
        assertEquals(
            "普通流式",
            downloadModeLabel(
                state = DownloadState.DOWNLOADING,
                rangeSupported = false,
                chunkTotal = 4,
                concurrency = 4,
            ),
        )
    }

    @Test
    fun `支持 Range 时显示分块并发且并发数不超过块数`() {
        assertEquals(
            "分块并发 ×4",
            downloadModeLabel(
                state = DownloadState.DOWNLOADING,
                rangeSupported = true,
                chunkTotal = 10,
                concurrency = 4,
            ),
        )
        assertEquals(
            "分块并发 ×3",
            downloadModeLabel(
                state = DownloadState.DOWNLOADING,
                rangeSupported = true,
                chunkTotal = 3,
                concurrency = 8,
            ),
        )
    }

    @Test
    fun `排队且未探测 Range 时显示模式待探测`() {
        assertEquals(
            "模式待探测",
            downloadModeLabel(
                state = DownloadState.WAITING,
                rangeSupported = false,
                chunkTotal = 4,
                concurrency = 4,
            ),
        )
    }

    @Test
    fun `排队但已带上 Range 结论时按真实结论显示`() {
        assertEquals(
            "分块并发 ×2",
            downloadModeLabel(
                state = DownloadState.WAITING,
                rangeSupported = true,
                chunkTotal = 4,
                concurrency = 4,
            ),
        )
    }

    @Test
    fun `行模型的模式文案拼接 且分块说明为空时不带分隔符`() {
        val chunked = row(
            state = DownloadState.DOWNLOADING,
            detailText = "1/4 块",
            downloadedBytes = 1024L,
            chunkCompleted = 1,
            chunkTotal = 4,
            concurrency = 2,
            rangeSupported = true,
        )
        assertEquals("分块并发 ×2", chunked.modeLabel)
        assertEquals("分块并发 ×2 · 1/4 块", chunked.modeText)

        val noDetail = row(
            state = DownloadState.DOWNLOADING,
            detailText = "",
            chunkTotal = 0,
            concurrency = 0,
            rangeSupported = false,
        )
        assertEquals("普通流式", noDetail.modeText)
    }

    @Test
    fun `行模型的阶段来自真实字段`() {
        val merging = row(
            state = DownloadState.MERGING,
            downloadedBytes = 4096L,
            chunkCompleted = 4,
            chunkTotal = 4,
            concurrency = 4,
            rangeSupported = true,
        )
        assertEquals(
            listOf(
                StageStepStatus.DONE,
                StageStepStatus.DONE,
                StageStepStatus.CURRENT,
                StageStepStatus.TODO,
            ),
            merging.stageSteps.map { it.status },
        )
    }

    // --- 顶栏统计 -------------------------------------------------------------

    @Test
    fun `空列表不生成统计副标题`() {
        assertNull(downloadSummary(emptyList()))
    }

    @Test
    fun `统计只列出非零分项 排队归入进行中`() {
        val rows = listOf(
            row(DownloadState.WAITING, taskId = "1"),
            row(DownloadState.DOWNLOADING, taskId = "2"),
            row(DownloadState.PAUSED, taskId = "3"),
            row(DownloadState.COMPLETED, taskId = "4"),
            row(DownloadState.FAILED, taskId = "5"),
            row(DownloadState.FAILED, taskId = "6"),
        )
        assertEquals("进行中 2 · 已暂停 1 · 已完成 1 · 失败 2", downloadSummary(rows))
    }

    @Test
    fun `只有完成任务时统计只显示已完成`() {
        assertEquals("已完成 1", downloadSummary(listOf(row(DownloadState.COMPLETED))))
    }

    // --- 失败原因与色调 -------------------------------------------------------

    @Test
    fun `非失败状态没有失败原因`() {
        assertNull(failureErrorOf(DownloadState.DOWNLOADING, "无关文案"))
        assertNull(failureErrorOf(DownloadState.COMPLETED, null))
    }

    @Test
    fun `失败时展示真实错误文案且可重试`() {
        val error = failureErrorOf(DownloadState.FAILED, "存储空间不足")
        assertTrue(error != null)
        assertEquals("存储空间不足", error?.message)
        assertTrue(error?.retryable == true)
    }

    @Test
    fun `失败但错误文案为空时给兜底文案`() {
        val error = failureErrorOf(DownloadState.FAILED, "   ")
        assertTrue(error != null)
        assertEquals("下载失败，请重试", error?.message)
        assertTrue(error?.retryable == true)
    }

    @Test
    fun `状态胶囊色调映射`() {
        assertEquals(PillTone.NEUTRAL, pillToneFor(DownloadState.WAITING))
        assertEquals(PillTone.ACCENT, pillToneFor(DownloadState.DOWNLOADING))
        assertEquals(PillTone.WARNING, pillToneFor(DownloadState.PAUSED))
        assertEquals(PillTone.ACCENT, pillToneFor(DownloadState.MERGING))
        assertEquals(PillTone.SUCCESS, pillToneFor(DownloadState.COMPLETED))
        assertEquals(PillTone.DANGER, pillToneFor(DownloadState.FAILED))
    }

    // --- 既有文案映射回归 -----------------------------------------------------

    @Test
    fun `状态徽标文案保持既有映射`() {
        assertEquals("排队中", stateLabel(DownloadState.WAITING))
        assertEquals("下载中", stateLabel(DownloadState.DOWNLOADING))
        assertEquals("已暂停", stateLabel(DownloadState.PAUSED))
        assertEquals("合并中", stateLabel(DownloadState.MERGING))
        assertEquals("已完成", stateLabel(DownloadState.COMPLETED))
        assertEquals("失败", stateLabel(DownloadState.FAILED))
    }

    @Test
    fun `格式化函数保持既有输出`() {
        assertEquals("0 B", DownloadFormat.bytes(0L))
        assertEquals("1 KB", DownloadFormat.bytes(1024L))
        assertEquals("2 MB", DownloadFormat.bytes(2L * 1024L * 1024L))
        assertEquals("512 B", DownloadFormat.bytes(512L))
        assertEquals("1 KB / 未知", DownloadFormat.bytesPair(1024L, 0L))
        assertEquals("1 KB / 2 KB", DownloadFormat.bytesPair(1024L, 2048L))
        assertEquals("2 KB/s", DownloadFormat.speed(2048L))
        assertEquals("不到 1 秒", DownloadFormat.shortDuration(0L))
        assertEquals("30 秒", DownloadFormat.shortDuration(30_000L))
        assertEquals("1 分 30 秒", DownloadFormat.shortDuration(90_000L))
        assertEquals("1 小时", DownloadFormat.shortDuration(3_600_000L))
        assertEquals("1 小时 1 分", DownloadFormat.shortDuration(3_660_000L))
    }
}
