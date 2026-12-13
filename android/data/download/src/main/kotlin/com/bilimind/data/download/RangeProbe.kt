package com.bilimind.data.download

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.model.RangeProbeResult
import com.bilimind.core.common.result.AppResult

/**
 * Range 支持探测。
 *
 * 为什么必须真发一次 `Range: bytes=0-0`，而不是只看 `Accept-Ranges` 响应头：
 * 现实中两种情况都会遇到——声明了 `Accept-Ranges: bytes` 但真带 Range 时返回 200 整文件，
 * 以及完全不声明却老老实实返回 206。**只有真实的 206 才算支持**。
 * 探测判断错的代价不是「慢一点」，而是「多个块按错误假设写同一个文件，把文件写花」。
 *
 * 探测顺序：先 HEAD 拿长度（不消耗下载流量），再用 0-0 的 GET 做最终判据。
 * HEAD 失败不算整体失败：部分 CDN 直接禁用 HEAD（405），此时 0-0 GET 仍能给出结论。
 */
class RangeProbe(private val source: HttpRangeSource) {

    /**
     * 探测该地址的 Range 能力与总长度。
     *
     * 注意 [RangeProbeResult.supported] 为 false 时**仍然是 Success**：
     * 那是「只能单线程下载」的明确标志，而不是错误。调用方据此降级，
     * 而不是先假装支持、下到一半再失败。
     *
     * 只有网络错误、鉴权错误（401/403）这类真实故障才返回 Failure。
     */
    suspend fun probe(): AppResult<RangeProbeResult> {
        val headResult = source.head()
        val head: HttpHead? = when (headResult) {
            is AppResult.Success -> headResult.data
            is AppResult.Failure -> null
        }

        return when (val ranged = source.openRange(0L, 0L)) {
            is AppResult.Success -> {
                val stream = ranged.data
                val result = try {
                    readProbe(stream, head)
                } finally {
                    // 只读一个字节，但连接必须显式关：不关就会一直占着连接池，
                    // 后面的分块请求全在排队，看起来像「卡住了」。
                    stream.close()
                }
                logResult(result)
                AppResult.Success(result)
            }
            is AppResult.Failure -> fallbackToHeadOnly(ranged.error, head)
        }
    }

    /** 用 0-0 的响应判断能力与长度。 */
    private fun readProbe(stream: HttpStream, head: HttpHead?): RangeProbeResult {
        val supported = stream.code == HTTP_PARTIAL_CONTENT
        val totalBytes = when {
            // 206 时 Content-Length 是「这一小段的长度」（这里是 1），真实总长只在 Content-Range 里。
            // 取错字段会得到 totalBytes=1，切块会切出 1 个块（还能下），但进度永远算不对。
            supported -> parseContentRangeTotal(stream.contentRange)
                ?: head?.contentLength
                ?: UNKNOWN_TOTAL
            // 200 说明服务器无视 Range 回了整文件，Content-Length 就是总长。
            stream.contentLength > 0L -> stream.contentLength
            else -> head?.contentLength ?: UNKNOWN_TOTAL
        }
        return RangeProbeResult(
            supported = supported,
            totalBytes = totalBytes,
            acceptRanges = head?.acceptRanges ?: if (supported) ACCEPT_RANGES_BYTES else null,
            etag = head?.etag,
            lastModified = head?.lastModified,
        )
    }

    /**
     * 0-0 探测失败时的降级判断。
     *
     * 只有 416（区间不可满足）才翻译成「不支持分块」——那是服务器对区间请求的明确拒绝。
     * 其它错误必须如实上报：把「探测失败」伪装成「不支持 Range」，用户会拿到一个又慢
     * 又可能失败的单线程任务，而真正的原因（例如直链过期 403）被永久掩盖。
     */
    private fun fallbackToHeadOnly(error: AppError, head: HttpHead?): AppResult<RangeProbeResult> {
        if (error.code != ErrorCode.RANGE_UNSUPPORTED) {
            AppLogger.w(TAG, "Range 探测失败：${error.logLine()}")
            return AppResult.Failure(error)
        }
        AppLogger.w(TAG, "服务器拒绝 0-0 区间请求（416），按单线程下载处理")
        return AppResult.Success(
            RangeProbeResult(
                supported = false,
                totalBytes = head?.contentLength ?: UNKNOWN_TOTAL,
                acceptRanges = head?.acceptRanges,
                etag = head?.etag,
                lastModified = head?.lastModified,
            )
        )
    }

    private fun logResult(result: RangeProbeResult) {
        if (result.supported) {
            AppLogger.i(TAG, "Range 探测通过：total=${result.totalBytes} acceptRanges=${result.acceptRanges}")
        } else {
            AppLogger.w(TAG, "资源不支持 Range，只能单线程下载：total=${result.totalBytes}")
        }
    }

    companion object {
        private const val TAG = "DlProbe"

        /** 总长度未知时的占位值。用 -1 而不是 0：0 是「空文件」这个合法值。 */
        const val UNKNOWN_TOTAL: Long = -1L

        const val ACCEPT_RANGES_BYTES = "bytes"
    }
}

/**
 * 从 `Content-Range: bytes 0-0/12345` 里取出总长度。
 *
 * 为什么要单独写成可测的纯函数：这是整条链路里最容易写错、后果又最隐蔽的一处——
 * 取成「区间长度」或解析失败时静默给 0，都会让切块与进度计算全盘失准。
 *
 * 约定：`*`（总长未知）与任何非法格式都返回 null，由调用方决定回退到 Content-Length。
 */
fun parseContentRangeTotal(contentRange: String?): Long? {
    if (contentRange.isNullOrBlank()) return null
    val slashIndex = contentRange.lastIndexOf('/')
    if (slashIndex < 0 || slashIndex == contentRange.length - 1) return null
    val tail = contentRange.substring(slashIndex + 1).trim()
    if (tail == "*") return null
    return tail.toLongOrNull()?.takeIf { it > 0L }
}
