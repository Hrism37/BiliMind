package com.bilimind.data.media

import com.bilimind.core.common.repo.AudioExtractor
import com.bilimind.core.common.result.AppResult

/** 提取阶段的默认超时：5 分钟。超时后以可读中文错误返回，而不是无限等待。 */
const val DEFAULT_EXTRACT_TIMEOUT_MS: Long = 300_000L

/**
 * 带进度的音频提取扩展接口。
 *
 * 之所以不在 [AudioExtractor] 上直接加 `onProgress` 参数：那个接口在
 * `core/common`，本模块不改公共契约；这里用子接口向上层暴露进度，
 * 上层做 `extractor is ProgressAudioExtractor` 判断，老实现/测试假实现不受影响。
 */
interface ProgressAudioExtractor : AudioExtractor {

    /**
     * 把视频/音频容器里的音轨提取成 16kHz 单声道 WAV，并回报进度。
     *
     * @param onProgress 0..100 的进度回调；100 只在文件落盘完成后发出。
     */
    suspend fun extractWithProgress(
        videoPath: String,
        outDir: String,
        onProgress: (Int) -> Unit,
        timeoutMs: Long = DEFAULT_EXTRACT_TIMEOUT_MS,
    ): AppResult<String>
}
