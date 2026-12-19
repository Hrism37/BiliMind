package com.bilimind.core.common.repo

import kotlinx.coroutines.flow.StateFlow

/**
 * 本地 ASR 模型的一个文件（下载所需的最小元数据）。
 *
 * 大小是硬约束：下载完成后必须与实际字节数逐个核对，宁可失败也不让半截模型
 * 被加载器当成完整文件（加载器只检查文件存在，不校验大小）。
 */
data class LocalAsrModelFile(
    val name: String,
    val sizeBytes: Long,
    val url: String,
)

/**
 * 本地 ASR 模型的版本信息。
 *
 * 只描述「应该装什么」，不包含落盘路径：路径由实现（[LocalAsrModelManager]）持有，
 * 设置页只需要展示版本与体积。
 */
data class LocalAsrModelInfo(
    val label: String,
    val files: List<LocalAsrModelFile>,
) {
    /** 所有文件合计字节数（含权重与词表）。 */
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }
}

/**
 * 本地 ASR 模型的安装状态。
 *
 * 与 [com.bilimind.core.common.repo.AsrProvider] 的 `isReady()` 分开：这里关心的是
 * 「模型文件在不在、下载到了哪」，`isReady()` 关心的是「现在能不能立刻跑识别」。
 */
sealed interface LocalAsrModelState {
    /** 尚未安装；也可能存在未完成的 `.part`（可续传）。 */
    data object NotInstalled : LocalAsrModelState

    /**
     * 正在下载。
     *
     * [downloadedBytes] 是**全局已下载字节数**（前面文件按各自声明大小计入，当前文件按已写字节计入），
     * 这样进度条不需要知道文件顺序；[currentFileName] 仅用于文案提示「正在下载 xxx」。
     */
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val currentFileName: String? = null,
    ) : LocalAsrModelState {
        /** 0f..1f 的全局进度；总字节数非法时返回 0f，不产生 NaN。 */
        val progress: Float
            get() = if (totalBytes <= 0L) 0f else (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
    }

    /** 所有文件均已安装且字节数匹配。 */
    data class Installed(val totalBytes: Long) : LocalAsrModelState

    /**
     * 失败。[retryable] 为 true 时界面应允许重试（网络中断、截断等）；
     * 为 false 表示重试大概率无意义（如存储不可写、文件被占用）。
     */
    data class Failed(val message: String, val retryable: Boolean) : LocalAsrModelState
}

/**
 * 本地 ASR 模型的下载与管理接口。
 *
 * 放在 `:core:common` 是为了让 `:feature:settings` 不依赖 `:data:*`：
 * 实现（`:data:asr` 的 SenseVoice 管理器）由 `:app` 组合根注入。
 *
 * 生命周期约定：管理器本身活在组合根（进程级），`download()` 的协程跑在管理器自己的
 * 作用域里，**不随设置页销毁而取消**——用户下载模型时可以离开设置页。
 */
interface LocalAsrModelManager {
    /** 当前版本信息（版本标签、文件清单与 URL）。 */
    val info: LocalAsrModelInfo

    /** 安装状态流；初始值由实现根据磁盘现状计算。 */
    val state: StateFlow<LocalAsrModelState>

    /**
     * 重新检查磁盘并刷新 [state]。
     *
     * 下载进行中调用应保持当前进度（不能被磁盘上的半截 `.part` 覆盖成 NotInstalled）。
     */
    fun refresh()

    /**
     * 开始（或续传）下载。
     *
     * 幂等：已安装或正在下载时调用不做任何事；失败后调用会从 `.part` 续传/重试。
     */
    fun download()

    /** 取消进行中的下载；保留 `.part` 供下次续传，状态回到 [LocalAsrModelState.NotInstalled]。 */
    fun cancel()

    /** 删除已安装文件与所有 `.part`；也会取消进行中的下载。 */
    suspend fun delete()
}
