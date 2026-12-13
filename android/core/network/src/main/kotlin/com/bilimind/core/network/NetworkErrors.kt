package com.bilimind.core.network

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 网络异常到结构化错误的映射。禁止把「接口不可用」伪装成「网络错误」。
 */
object NetworkErrors {

    fun fromIOException(e: IOException): AppError = when (e) {
        is UnknownHostException -> AppError(
            code = ErrorCode.NETWORK,
            message = "无法解析服务器地址，请检查网络连接",
            detail = e.message,
            retryable = true,
            cause = e,
        )
        is SocketTimeoutException, is InterruptedIOException -> AppError(
            code = ErrorCode.PROVIDER_TIMEOUT,
            message = "请求超时，服务器响应过慢或网络不稳定",
            detail = e.message,
            retryable = true,
            cause = e,
        )
        is SSLException -> AppError(
            code = ErrorCode.NETWORK,
            message = "安全连接失败，请检查系统时间或网络环境",
            detail = e.message,
            retryable = false,
            cause = e,
        )
        else -> AppError(
            code = ErrorCode.NETWORK,
            message = "网络请求失败：" + (e.message ?: "未知原因"),
            detail = e::class.java.simpleName,
            retryable = true,
            cause = e,
        )
    }

    /** 按 HTTP 状态码给出可读、可操作的错误。 */
    fun fromHttpCode(code: Int, bodySnippet: String?, context: String): AppError = when (code) {
        400 -> AppError(ErrorCode.UNKNOWN, "$context：请求参数不被接受", bodySnippet, false)
        401, 403 -> AppError(ErrorCode.API_KEY_INVALID, "$context：鉴权失败，请检查 API Key 或访问权限", "HTTP $code", false)
        404 -> AppError(ErrorCode.VIDEO_NOT_FOUND, "$context：请求的资源不存在", "HTTP 404", false)
        408 -> AppError(ErrorCode.PROVIDER_TIMEOUT, "$context：服务器报告请求超时", "HTTP 408", true)
        413 -> AppError(ErrorCode.CONTEXT_OVERFLOW, "$context：提交内容超出服务端限制", "HTTP 413", false)
        429 -> AppError(ErrorCode.RATE_LIMITED, "$context：请求过于频繁，已被限流，请稍后重试", "HTTP 429", true)
        in 500..599 -> AppError(ErrorCode.NETWORK, "$context：服务端错误（$code），请稍后重试", "HTTP $code", true)
        else -> AppError(ErrorCode.UNKNOWN, "$context：请求失败（HTTP $code）", bodySnippet, code in 400..599)
    }
}
