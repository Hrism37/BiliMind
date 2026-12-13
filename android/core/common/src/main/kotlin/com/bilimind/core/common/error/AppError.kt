package com.bilimind.core.common.error

/**
 * 全应用错误码。每个码必须有独立、可读的用户文案，禁止用「解析失败」一概而论。
 */
enum class ErrorCode {
    // 链接与视频解析
    INVALID_URL,
    SHORT_URL_FAILED,
    VIDEO_NOT_FOUND,
    NO_PERMISSION,
    NO_SUBTITLE,
    MULTI_PART_EMPTY,

    // 下载
    RANGE_UNSUPPORTED,
    CHUNK_FAILED,
    DOWNLOAD_INCOMPLETE,
    CHECKSUM_MISMATCH,
    STORAGE_FULL,

    // 音频
    AUDIO_EXTRACT_FAILED,
    AUDIO_UNSUPPORTED_FORMAT,

    // ASR
    ASR_MODEL_LOAD_FAILED,
    ASR_MODEL_MISSING,
    ASR_OOM,
    ASR_TIMEOUT,
    ASR_NO_TIMESTAMP,

    // AI
    API_KEY_INVALID,
    QUOTA_EXCEEDED,
    CONTEXT_OVERFLOW,
    PROVIDER_UNSUPPORTED,
    PROVIDER_TIMEOUT,
    RATE_LIMITED,

    // 系统
    NETWORK,
    DB_WRITE_FAILED,
    PROCESS_KILLED,
    WORK_RESTORE_FAILED,
    UNKNOWN,
}

/**
 * 结构化错误。message 可直接展示给用户；detail 仅供排查，禁止包含任何密钥、Token、Cookie。
 */
data class AppError(
    val code: ErrorCode,
    val message: String,
    val detail: String? = null,
    val retryable: Boolean = false,
    val cause: Throwable? = null,
) {
    /** 供日志使用的单行摘要，已脱敏。 */
    fun logLine(): String = buildString {
        append(code.name)
        append(" | ")
        append(message)
        if (!detail.isNullOrBlank()) {
            append(" | ")
            append(com.bilimind.core.common.log.AppLogger.redact(detail))
        }
    }
}

/** 携带结构化错误的异常，用于在调用栈中透传。 */
class AppException(val error: AppError) : Exception(error.message, error.cause)

fun appError(
    code: ErrorCode,
    message: String,
    detail: String? = null,
    retryable: Boolean = false,
    cause: Throwable? = null,
): AppException = AppException(AppError(code, message, detail, retryable, cause))
