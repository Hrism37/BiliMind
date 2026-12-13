package com.bilimind.core.network

import com.bilimind.core.common.log.AppLogger
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import java.util.concurrent.TimeUnit

/**
 * 全局 OkHttp 实例。
 *
 * 安全约定：
 * - 不安装任何放宽 TLS 校验的 TrustManager / HostnameVerifier。
 * - 日志拦截器只输出行级摘要，且经过 AppLogger 脱敏；**不输出请求体与响应体**。
 */
object HttpClientFactory {

    private const val TAG = "HttpClient"

    private val loggingInterceptor: HttpLoggingInterceptor = HttpLoggingInterceptor { message ->
        AppLogger.d(TAG, message)
    }.apply {
        // 只到 BASIC：不含 header 与 body，从源头杜绝 Cookie / Authorization 泄漏。
        level = HttpLoggingInterceptor.Level.BASIC
        redactHeader("Cookie")
        redactHeader("Set-Cookie")
        redactHeader("Authorization")
        redactHeader("SESSDATA")
    }

    val bilibili: OkHttpClient by lazy {
        baseBuilder()
            // B站接口对移动端 UA 友好，但这里使用明确的桌面 UA，避免被判定为客户端模拟。
            .addInterceptor { chain ->
                val req = chain.request().newBuilder()
                    .header("User-Agent", DEFAULT_UA)
                    .header("Referer", "https://www.bilibili.com/")
                    .build()
                chain.proceed(req)
            }
            .build()
    }

    val generic: OkHttpClient by lazy { baseBuilder().build() }

    /** 大文件下载：超时放宽，禁用重定向以外的额外行为。 */
    val download: OkHttpClient by lazy {
        baseBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun baseBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .addInterceptor(loggingInterceptor)

    const val DEFAULT_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
}
