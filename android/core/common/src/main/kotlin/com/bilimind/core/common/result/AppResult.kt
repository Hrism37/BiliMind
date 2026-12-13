package com.bilimind.core.common.result

import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode

/**
 * 全应用统一结果类型。所有跨模块调用都必须返回它，禁止向上抛裸异常。
 */
sealed interface AppResult<out T> {
    data class Success<T>(val data: T) : AppResult<T>
    data class Failure(val error: AppError) : AppResult<Nothing>
}

/** 成功值或 null。 */
fun <T> AppResult<T>.getOrNull(): T? = when (this) {
    is AppResult.Success -> data
    is AppResult.Failure -> null
}

fun <T> AppResult<T>.getOrElse(fallback: T): T = getOrNull() ?: fallback

inline fun <T, R> AppResult<T>.map(transform: (T) -> R): AppResult<R> = when (this) {
    is AppResult.Success -> AppResult.Success(transform(data))
    is AppResult.Failure -> this
}

inline fun <T, R> AppResult<T>.flatMap(transform: (T) -> AppResult<R>): AppResult<R> = when (this) {
    is AppResult.Success -> transform(data)
    is AppResult.Failure -> this
}

inline fun <T> AppResult<T>.onSuccess(action: (T) -> Unit): AppResult<T> {
    if (this is AppResult.Success) action(data)
    return this
}

inline fun <T> AppResult<T>.onFailure(action: (AppError) -> Unit): AppResult<T> {
    if (this is AppResult.Failure) action(error)
    return this
}

fun <T> AppResult<T>.errorOrNull(): AppError? = when (this) {
    is AppResult.Failure -> error
    is AppResult.Success -> null
}

/**
 * 捕获异常并转成 AppResult。不准吞掉 CancellationException。
 */
inline fun <T> appRunCatching(block: () -> T): AppResult<T> = try {
    AppResult.Success(block())
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: com.bilimind.core.common.error.AppException) {
    AppResult.Failure(e.error)
} catch (e: Throwable) {
    AppResult.Failure(
        AppError(
            code = ErrorCode.UNKNOWN,
            message = "发生未预期的错误",
            detail = e::class.java.simpleName + ": " + (e.message ?: ""),
            retryable = true,
            cause = e,
        )
    )
}

/** 同上，但允许指定错误码与用户可见文案。 */
inline fun <T> appRunCatchingAs(
    code: ErrorCode,
    userMessage: String,
    retryable: Boolean = false,
    block: () -> T,
): AppResult<T> = try {
    AppResult.Success(block())
} catch (e: kotlinx.coroutines.CancellationException) {
    throw e
} catch (e: com.bilimind.core.common.error.AppException) {
    AppResult.Failure(e.error)
} catch (e: Throwable) {
    AppResult.Failure(
        AppError(
            code = code,
            message = userMessage,
            detail = e::class.java.simpleName + ": " + (e.message ?: ""),
            retryable = retryable,
            cause = e,
        )
    )
}
