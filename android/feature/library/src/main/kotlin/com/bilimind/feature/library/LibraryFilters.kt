package com.bilimind.feature.library

import com.bilimind.core.common.model.VideoInfo

/**
 * 资料库筛选条件。
 *
 * 为什么用枚举而不是布尔开关：四个筛选项互斥（全量 / 有总结 / 仅转写 / 失败），
 * 枚举让状态机只有 4 个合法取值，`when` 穷尽检查也能在新增筛选项时提醒改全代码。
 */
enum class LibraryFilter(
    // TODO 抽取到 strings.xml（资源尚未铺开，先硬编码中文）
    val label: String,
) {
    /** 不筛选。 */
    ALL("全部"),

    /** 已有 AI 总结（summaries 表有记录）。 */
    WITH_SUMMARY("有总结"),

    /** 有转写但没有总结——对应首页「仅转文字」解析模式的结果。 */
    TEXT_ONLY("仅转写"),

    /** 有下载任务且状态为 FAILED。 */
    FAILED("失败"),
}

/**
 * 资料库排序方式。
 *
 * 三种排序都只依赖 [VideoInfo] 里真实存在的字段（或仓库已给出的顺序），
 * 不引入领域模型没有的「最近打开时间」等字段。
 */
enum class LibrarySort(
    // TODO 抽取到 strings.xml（资源尚未铺开，先硬编码中文）
    val label: String,
) {
    /**
     * 最近：保留 VideoRepository.observeRecent 返回的顺序。
     *
     * 为什么不在本地按 `fetchedAt` 重排：仓库的 `observeRecent` 按 `lastAccessedAt DESC`
     * 排序（「最近使用」），而 [VideoInfo] 没有暴露 lastAccessedAt；若改按 fetchedAt 重排，
     * 会把用户刚打开过的旧视频排到后面，与「最近」的直觉相反。因此 RECENT 只做过滤、
     * 不改变顺序，由仓库决定。
     */
    RECENT("最近"),

    /** 按标题字典序（忽略大小写）；相同时保持输入顺序（Kotlin sortedBy 是稳定排序）。 */
    TITLE("标题"),

    /** 按时长升序（短→长）；相同时保持输入顺序。 */
    DURATION("时长"),
}

/**
 * 单条视频在资料库里「能真实确定」的状态。
 *
 * 全部字段都由持久化数据推导，不包含任何占位/编造值：
 * - [hasSummary]：`SummaryRepository.getSummary(bvid) != null`
 * - [hasTranscript]：该视频任一分 P 在 `TranscriptRepository.getTranscript(bvid, cid)` 有记录
 * - [downloadFailed]：下载任务表里该 bvid 存在 `DownloadState.FAILED` 的任务
 */
data class LibraryStatus(
    val hasSummary: Boolean = false,
    val hasTranscript: Boolean = false,
    val downloadFailed: Boolean = false,
) {
    /** 是否至少有一个可展示的状态胶囊；全 false 时 UI 不渲染任何胶囊。 */
    val hasAnyBadge: Boolean
        get() = hasSummary || hasTranscript || downloadFailed
}

/**
 * 纯函数的资料库过滤 + 排序。
 *
 * 抽成纯函数而不是写在 ViewModel 里：筛选/排序是资料库最容易回归的逻辑，
 * 纯函数可以直接用 JUnit 覆盖各种组合，不需要构造 ViewModel、协程与仓库假实现。
 *
 * 规则：
 * 1. 先按 [query] 匹配标题或 UP 主（去除首尾空白后不区分大小写的子串匹配；空白串匹配全部）。
 * 2. 再按 [filter] 过滤：ALL 全保留；WITH_SUMMARY 要求 hasSummary；
 *    TEXT_ONLY 要求 hasTranscript 且 !hasSummary；FAILED 要求 downloadFailed。
 * 3. 最后按 [sort] 排序；**先过滤后排序**，保证 TITLE/DURATION 的稳定排序只在保留项之间生效。
 *
 * @param videos 仓库给出的原始列表（顺序即 RECENT 顺序）
 * @param statuses bvid → 状态的映射；缺失的 bvid 视为三项皆 false（仍会出现在 ALL 中）
 * @return 过滤并排序后的新列表；不修改入参
 */
fun filterAndSortVideos(
    videos: List<VideoInfo>,
    statuses: Map<String, LibraryStatus>,
    query: String,
    filter: LibraryFilter,
    sort: LibrarySort,
): List<VideoInfo> {
    val keyword = query.trim()
    val matched = videos.filter { video ->
        matchesQuery(video, keyword) &&
            matchesFilter(statuses[video.bvid] ?: LibraryStatus(), filter)
    }
    return when (sort) {
        // 仓库已按最近使用时间降序给出，保持原有相对顺序。
        LibrarySort.RECENT -> matched
        // 先把标题转小写再比较：让 "Alpha" / "alpha" 相邻，而不是按 ASCII 大写整体排前。
        LibrarySort.TITLE -> matched.sortedBy { it.title.lowercase() }
        LibrarySort.DURATION -> matched.sortedBy { it.durationMs }
    }
}

/**
 * 搜索匹配：标题或 UP 主包含关键词即命中（不区分大小写）。
 *
 * @param keyword 已 trim 的关键词；空串视为不筛选
 */
internal fun matchesQuery(video: VideoInfo, keyword: String): Boolean {
    if (keyword.isEmpty()) return true
    return video.title.contains(keyword, ignoreCase = true) ||
        video.ownerName.contains(keyword, ignoreCase = true)
}

/**
 * 筛选匹配。
 *
 * 「仅转写」必须排除已有总结的记录：用户选择「仅转写」是想找「转了文字但还没总结」的，
 * 把已经总结过的也算进去会让这个筛选失去意义。
 */
internal fun matchesFilter(status: LibraryStatus, filter: LibraryFilter): Boolean = when (filter) {
    LibraryFilter.ALL -> true
    LibraryFilter.WITH_SUMMARY -> status.hasSummary
    LibraryFilter.TEXT_ONLY -> status.hasTranscript && !status.hasSummary
    LibraryFilter.FAILED -> status.downloadFailed
}
