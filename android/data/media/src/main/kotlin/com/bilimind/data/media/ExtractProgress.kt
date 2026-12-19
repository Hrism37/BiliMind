package com.bilimind.data.media

import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.error.appError
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 提取阶段进度口径（0..100）。
 *
 * 解码帧数占 0..99，最后落盘收尾再报 100，保证调用方看到的百分比单调且
 * 「100」只在真正生成目标文件之后出现，不会出现「进度 100% 但文件还没好」。
 */
internal fun extractionPercent(
    decodedFrames: Int,
    totalFrames: Int,
    finalized: Boolean = false,
): Int {
    if (finalized) return 100
    if (totalFrames <= 0) return 0
    return (decodedFrames.toLong() * 99L / totalFrames.toLong()).toInt().coerceIn(0, 99)
}

/**
 * 给提取阶段套一层超时。
 *
 * 用 `withTimeoutOrNull` 而不是裸 `withTimeout`：前者在超时与正常返回之间
 * 用 null 区分，这里正常结果不可能为 null（路径/对象非空），所以超时能被
 * 明确转成可读的中文错误，而不是一个难以辨认的 `TimeoutCancellationException`。
 * 外层协程取消仍然以 `CancellationException` 原样向上抛，取消可以中断提取。
 */
internal suspend fun <T> withExtractionTimeout(
    timeoutMs: Long,
    block: suspend () -> T,
): T {
    if (timeoutMs <= 0L) return block()
    val timedOut = withTimeoutOrNull(timeoutMs) { block() }
    if (timedOut != null) return timedOut
    throw appError(
        ErrorCode.AUDIO_EXTRACT_FAILED,
        "音频提取超时，请稍后重试",
        "timeout=${timeoutMs}ms",
    )
}
