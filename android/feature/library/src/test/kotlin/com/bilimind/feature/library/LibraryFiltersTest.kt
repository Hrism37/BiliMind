package com.bilimind.feature.library

import com.bilimind.core.common.model.VideoInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [filterAndSortVideos] 及其匹配函数的纯逻辑单测。
 *
 * 覆盖：空输入、搜索（标题/UP 主/大小写/首尾空白）、四种筛选（含「仅转写」排除已总结的边界）、
 * 三种排序（最近保持输入顺序、标题忽略大小写稳定排序、时长升序）、筛选+搜索+排序组合、
 * 以及仓库没有状态记录时的默认行为。
 */
class LibraryFiltersTest {

    // -------------------------------------------------------------------------
    // 搜索
    // -------------------------------------------------------------------------

    @Test
    fun emptyVideos_returnsEmpty_forAnyQueryFilterSort() {
        val result = filterAndSortVideos(
            videos = emptyList(),
            statuses = emptyMap(),
            query = "任意",
            filter = LibraryFilter.WITH_SUMMARY,
            sort = LibrarySort.TITLE,
        )
        assertTrue(result.isEmpty())
    }

    @Test
    fun blankQuery_keepsAllVideos() {
        val videos = listOf(video("BV1", "Alpha"), video("BV2", "Beta"))
        val result = filterAndSortVideos(
            videos = videos,
            statuses = emptyMap(),
            query = "   ",
            filter = LibraryFilter.ALL,
            sort = LibrarySort.RECENT,
        )
        assertEquals(listOf("BV1", "BV2"), result.map { it.bvid })
    }

    @Test
    fun query_matchesTitle_caseInsensitively() {
        val videos = listOf(
            video("BV1", "Kotlin 协程入门"),
            video("BV2", "Compose 布局"),
            video("BV3", "kotlin 进阶"),
        )
        val result = filterAndSortVideos(
            videos = videos,
            statuses = emptyMap(),
            query = "KOTLIN",
            filter = LibraryFilter.ALL,
            sort = LibrarySort.RECENT,
        )
        assertEquals(listOf("BV1", "BV3"), result.map { it.bvid })
    }

    @Test
    fun query_matchesOwnerName() {
        val videos = listOf(
            video("BV1", "无关标题", ownerName = "某位UP主"),
            video("BV2", "另一个标题", ownerName = "技术宅"),
        )
        val result = filterAndSortVideos(
            videos = videos,
            statuses = emptyMap(),
            query = "up主",
            filter = LibraryFilter.ALL,
            sort = LibrarySort.RECENT,
        )
        assertEquals(listOf("BV1"), result.map { it.bvid })
    }

    @Test
    fun query_trimsLeadingAndTrailingWhitespace() {
        val videos = listOf(video("BV1", "Android 进阶"), video("BV2", "iOS 入门"))
        val result = filterAndSortVideos(
            videos = videos,
            statuses = emptyMap(),
            query = "  android  ",
            filter = LibraryFilter.ALL,
            sort = LibrarySort.RECENT,
        )
        assertEquals(listOf("BV1"), result.map { it.bvid })
    }

    @Test
    fun query_withoutMatch_returnsEmpty() {
        val videos = listOf(video("BV1", "Alpha"), video("BV2", "Beta"))
        val result = filterAndSortVideos(
            videos = videos,
            statuses = emptyMap(),
            query = "不存在",
            filter = LibraryFilter.ALL,
            sort = LibrarySort.RECENT,
        )
        assertTrue(result.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 筛选
    // -------------------------------------------------------------------------

    @Test
    fun filterAll_keepsEveryVideo_evenWithoutStatusEntry() {
        val videos = listOf(video("BV1", "A"), video("BV2", "B"), video("BV3", "C"))
        // 只给 BV1 状态；缺省的 BV2/BV3 按「三项皆 false」处理，仍应保留在「全部」中。
        val statuses = mapOf("BV1" to LibraryStatus(hasSummary = true))
        val result = filterAndSortVideos(
            videos = videos,
            statuses = statuses,
            query = "",
            filter = LibraryFilter.ALL,
            sort = LibrarySort.RECENT,
        )
        assertEquals(listOf("BV1", "BV2", "BV3"), result.map { it.bvid })
    }

    @Test
    fun filterWithSummary_keepsOnlySummarized() {
        val videos = listOf(video("BV1", "A"), video("BV2", "B"), video("BV3", "C"))
        val statuses = mapOf(
            "BV1" to LibraryStatus(hasSummary = true),
            "BV2" to LibraryStatus(hasTranscript = true),
            "BV3" to LibraryStatus(hasSummary = true, hasTranscript = true),
        )
        val result = filterAndSortVideos(
            videos = videos,
            statuses = statuses,
            query = "",
            filter = LibraryFilter.WITH_SUMMARY,
            sort = LibrarySort.RECENT,
        )
        assertEquals(listOf("BV1", "BV3"), result.map { it.bvid })
    }

    @Test
    fun filterTextOnly_keepsTranscriptWithoutSummary() {
        val videos = listOf(video("BV1", "A"), video("BV2", "B"), video("BV3", "C"))
        val statuses = mapOf(
            "BV1" to LibraryStatus(hasSummary = true),
            "BV2" to LibraryStatus(hasTranscript = true),
            "BV3" to LibraryStatus(hasSummary = true, hasTranscript = true),
        )
        val result = filterAndSortVideos(
            videos = videos,
            statuses = statuses,
            query = "",
            filter = LibraryFilter.TEXT_ONLY,
            sort = LibrarySort.RECENT,
        )
        // 「仅转写」必须排除已有总结的 BV3：否则该筛选与「有总结」出现交集，失去意义。
        assertEquals(listOf("BV2"), result.map { it.bvid })
    }

    @Test
    fun filterFailed_keepsOnlyDownloadFailed() {
        val videos = listOf(video("BV1", "A"), video("BV2", "B"), video("BV3", "C"))
        val statuses = mapOf(
            "BV1" to LibraryStatus(downloadFailed = true),
            "BV2" to LibraryStatus(hasSummary = true),
            "BV3" to LibraryStatus(hasTranscript = true, downloadFailed = true),
        )
        val result = filterAndSortVideos(
            videos = videos,
            statuses = statuses,
            query = "",
            filter = LibraryFilter.FAILED,
            sort = LibrarySort.RECENT,
        )
        assertEquals(listOf("BV1", "BV3"), result.map { it.bvid })
    }

    @Test
    fun missingStatusEntry_isTreatedAsNoBadges() {
        val status = LibraryStatus()
        assertFalse(status.hasAnyBadge)
        assertTrue(matchesFilter(LibraryStatus(), LibraryFilter.ALL))
        assertFalse(matchesFilter(LibraryStatus(), LibraryFilter.WITH_SUMMARY))
        assertFalse(matchesFilter(LibraryStatus(), LibraryFilter.TEXT_ONLY))
        assertFalse(matchesFilter(LibraryStatus(), LibraryFilter.FAILED))
    }

    // -------------------------------------------------------------------------
    // 排序
    // -------------------------------------------------------------------------

    @Test
    fun sortRecent_preservesRepositoryOrder() {
        // 仓库按 lastAccessedAt DESC 给出：[BV3, BV1, BV2]；RECENT 不应按 fetchedAt 重排。
        val videos = listOf(
            video("BV3", "C", durationMs = 100L),
            video("BV1", "A", durationMs = 300L),
            video("BV2", "B", durationMs = 200L),
        )
        val result = filterAndSortVideos(
            videos = videos,
            statuses = emptyMap(),
            query = "",
            filter = LibraryFilter.ALL,
            sort = LibrarySort.RECENT,
        )
        assertEquals(listOf("BV3", "BV1", "BV2"), result.map { it.bvid })
    }

    @Test
    fun sortTitle_ignoresCase_andIsStableForDuplicates() {
        val videos = listOf(
            video("BV1", "beta"),
            video("BV2", "Alpha"),
            video("BV3", "alpha"),
            video("BV4", "Gamma"),
        )
        val result = filterAndSortVideos(
            videos = videos,
            statuses = emptyMap(),
            query = "",
            filter = LibraryFilter.ALL,
            sort = LibrarySort.TITLE,
        )
        // "Alpha"/"alpha" 转小写后相等，按输入顺序保持 BV2 在 BV3 前（稳定排序）。
        assertEquals(listOf("BV2", "BV3", "BV1", "BV4"), result.map { it.bvid })
    }

    @Test
    fun sortDuration_ascending_andIsStableForDuplicates() {
        val videos = listOf(
            video("BV1", "A", durationMs = 300L),
            video("BV2", "B", durationMs = 100L),
            video("BV3", "C", durationMs = 200L),
            video("BV4", "D", durationMs = 100L),
        )
        val result = filterAndSortVideos(
            videos = videos,
            statuses = emptyMap(),
            query = "",
            filter = LibraryFilter.ALL,
            sort = LibrarySort.DURATION,
        )
        assertEquals(listOf("BV2", "BV4", "BV3", "BV1"), result.map { it.bvid })
    }

    // -------------------------------------------------------------------------
    // 组合与不可变性
    // -------------------------------------------------------------------------

    @Test
    fun combinesQueryFilterAndSort() {
        val videos = listOf(
            video("BV1", "Kotlin 基础", ownerName = "甲", durationMs = 300L),
            video("BV2", "Kotlin 高级", ownerName = "乙", durationMs = 100L),
            video("BV3", "Compose 入门", ownerName = "丙", durationMs = 50L),
            video("BV4", "Kotlin 实战", ownerName = "丁", durationMs = 200L),
        )
        val statuses = mapOf(
            "BV1" to LibraryStatus(hasSummary = true),
            "BV2" to LibraryStatus(hasSummary = true),
            "BV3" to LibraryStatus(hasSummary = true),
            "BV4" to LibraryStatus(hasTranscript = true),
        )
        val result = filterAndSortVideos(
            videos = videos,
            statuses = statuses,
            query = "kotlin",
            filter = LibraryFilter.WITH_SUMMARY,
            sort = LibrarySort.DURATION,
        )
        // 搜索命中 BV1/BV2/BV4 → 有总结筛掉 BV4 → 按时长升序 BV2(100) 在 BV1(300) 前。
        assertEquals(listOf("BV2", "BV1"), result.map { it.bvid })
    }

    @Test
    fun doesNotMutateInputOrder() {
        val videos = mutableListOf(
            video("BV1", "Zeta", durationMs = 300L),
            video("BV2", "Alpha", durationMs = 100L),
        )
        val original = videos.toList()
        filterAndSortVideos(
            videos = videos,
            statuses = emptyMap(),
            query = "",
            filter = LibraryFilter.ALL,
            sort = LibrarySort.TITLE,
        )
        assertEquals(original, videos)
    }

    @Test
    fun matchesQuery_handlesTitleAndOwnerOnly() {
        val v = video("BV1", "标题内容", ownerName = "UP")
        assertTrue(matchesQuery(v, "标题"))
        assertTrue(matchesQuery(v, "up"))
        assertFalse(matchesQuery(v, "BV1"))
        assertTrue(matchesQuery(v, ""))
    }

    // -------------------------------------------------------------------------
    // 测试夹具
    // -------------------------------------------------------------------------

    private fun video(
        bvid: String,
        title: String,
        ownerName: String = "测试UP",
        durationMs: Long = 60_000L,
        coverUrl: String? = null,
    ): VideoInfo = VideoInfo(
        bvid = bvid,
        aid = 0L,
        title = title,
        ownerName = ownerName,
        coverUrl = coverUrl,
        desc = "",
        durationMs = durationMs,
        parts = emptyList(),
        subtitleTracks = emptyList(),
        fetchedAt = 0L,
    )
}
