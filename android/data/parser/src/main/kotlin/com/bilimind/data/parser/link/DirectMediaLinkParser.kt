package com.bilimind.data.parser.link

import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.model.VideoPart
import java.net.URLDecoder
import java.security.MessageDigest

/** 直链媒体类型：只按扩展名粗判，未知扩展名仍按直链接受。 */
enum class DirectMediaKind {
    VIDEO,
    AUDIO,
    UNKNOWN,
}

/**
 * 任意 http/https 音视频直链的纯函数解析器（无 IO、无 Android 依赖）。
 *
 * 非 B站链接才走这里：B站主站域名与 b23.tv 短链一律返回 null，交给 [LinkParser] 走原有分支。
 * 直链拿不到标题/时长等元数据：标题取路径最后一段文件名（URL 解码后），否则用主机名；
 * 时长记 0 表示未知。
 */
object DirectMediaLinkParser {

    /** 直链视频的 bvid 前缀，用于和 B站 BV 号区分。 */
    const val ID_PREFIX = "direct_"

    private const val SHORT_HOST = "b23.tv"
    private const val HASH_HEX_CHARS = 24

    /** 与 [LinkParser] 保持一致：只抽 ASCII URL，避免把中文标题/全角标点吸进来。 */
    private val URL_REGEX = Regex("""(?i)https?://[^\s\u4e00-\u9fa5\u3000-\u303F\uFF00-\uFFEF"']+""")

    /** 域名只允许字母、数字、点和中划线；下划线与 IPv6 字面量不接受（下载器也不认）。 */
    private val HOST_REGEX = Regex("""^[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?$""")

    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "m4v", "mov", "mkv", "webm", "avi", "flv", "wmv",
        "mpg", "mpeg", "ts", "m2ts", "3gp", "ogv",
    )

    private val AUDIO_EXTENSIONS = setOf(
        "mp3", "m4a", "aac", "wav", "flac", "ogg", "oga", "opus",
        "wma", "amr", "mka", "ape",
    )

    private val MIME_TYPES = mapOf(
        "mp4" to "video/mp4",
        "m4v" to "video/mp4",
        "mov" to "video/quicktime",
        "mkv" to "video/x-matroska",
        "webm" to "video/webm",
        "avi" to "video/x-msvideo",
        "flv" to "video/x-flv",
        "wmv" to "video/x-ms-wmv",
        "mpg" to "video/mpeg",
        "mpeg" to "video/mpeg",
        "ts" to "video/mp2t",
        "m2ts" to "video/mp2t",
        "3gp" to "video/3gpp",
        "ogv" to "video/ogg",
        "mp3" to "audio/mpeg",
        "m4a" to "audio/mp4",
        "aac" to "audio/aac",
        "wav" to "audio/wav",
        "flac" to "audio/flac",
        "ogg" to "audio/ogg",
        "oga" to "audio/ogg",
        "opus" to "audio/opus",
        "wma" to "audio/x-ms-wma",
        "amr" to "audio/amr",
        "mka" to "audio/x-matroska",
        "ape" to "audio/ape",
    )

    /** 判断一个 bvid 是否来自直链解析（而不是 B站 BV 号）。 */
    fun isDirectVideoId(bvid: String): Boolean = bvid.startsWith(ID_PREFIX)

    /**
     * 解析用户输入里的第一个非 B站 http/https URL。
     *
     * @return 非法输入（空串、非 http/https、host 不合法、B站域名/b23.tv 短链）返回 null
     */
    fun parse(rawInput: String): DirectMediaLink? {
        val input = rawInput.trim()
        if (input.isEmpty()) return null
        val url = URL_REGEX.find(input)?.value ?: return null
        val scheme = url.substringBefore("://", "").lowercase()
        if (scheme != "http" && scheme != "https") return null

        val host = LinkParser.hostOf(url) ?: return null
        if (!isValidHost(host) || isBilibiliRelatedHost(host)) return null

        val fileName = fileNameOf(url)
        val extension = extensionOf(fileName)
        val title = fileName.ifBlank { host }
        val kind = kindOf(extension)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
        val videoId = ID_PREFIX + hexOf(digest, HASH_HEX_CHARS)

        return DirectMediaLink(
            url = url,
            host = host,
            title = title,
            extension = extension,
            kind = kind,
            videoId = videoId,
            cid = positiveCidOf(digest),
            mimeType = mimeTypeOf(extension),
        )
    }

    /** 扩展名 → 媒体类型；未知扩展名回退 `application/octet-stream`。 */
    fun mimeTypeOf(extension: String?): String =
        extension?.lowercase()?.let(MIME_TYPES::get) ?: "application/octet-stream"

    private fun isValidHost(host: String): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (!HOST_REGEX.matches(host)) return false
        if (host.contains("..")) return false
        return host.any { it.isLetterOrDigit() }
    }

    /** B站主站任意子域与 b23.tv 都不走直链分支。 */
    private fun isBilibiliRelatedHost(host: String): Boolean {
        if (LinkParser.isBilibiliHost(host)) return true
        if (host == "bilibili.com" || host.endsWith(".bilibili.com")) return true
        return host == SHORT_HOST || host.endsWith(".$SHORT_HOST")
    }

    /** 取 URL 路径最后一段并做百分号解码；没有路径返回空串。 */
    private fun fileNameOf(url: String): String {
        val end = url.indexOfFirst { it == '?' || it == '#' }
            .let { if (it < 0) url.length else it }
        val head = url.substring(0, end)
        val schemeEnd = head.indexOf("://")
        if (schemeEnd < 0) return ""
        val pathStart = head.indexOf('/', schemeEnd + 3)
        if (pathStart < 0) return ""
        val rawSegment = head.substring(pathStart + 1).substringAfterLast('/')
        if (rawSegment.isEmpty()) return ""
        // URLDecoder 会把 '+' 当空格；文件名里的 '+' 是字面量，先转义再解码。
        return try {
            URLDecoder.decode(rawSegment.replace("+", "%2B"), "UTF-8").trim()
        } catch (e: IllegalArgumentException) {
            rawSegment
        }
    }

    /** 只认「最后一段点后 1..8 位字母数字」的扩展名，避免把 `v1.2` 之类当成格式。 */
    private fun extensionOf(fileName: String): String? {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return null
        val ext = fileName.substring(dot + 1).lowercase()
        if (ext.length !in 1..8) return null
        return ext.takeIf { candidate -> candidate.all { it in 'a'..'z' || it in '0'..'9' } }
    }

    private fun kindOf(extension: String?): DirectMediaKind = when (extension) {
        null -> DirectMediaKind.UNKNOWN
        in AUDIO_EXTENSIONS -> DirectMediaKind.AUDIO
        in VIDEO_EXTENSIONS -> DirectMediaKind.VIDEO
        else -> DirectMediaKind.UNKNOWN
    }

    private fun hexOf(bytes: ByteArray, count: Int): String = buildString(count * 2) {
        for (i in 0 until minOf(count, bytes.size)) {
            val value = bytes[i].toInt() and 0xFF
            append(HEX_CHARS[value ushr 4])
            append(HEX_CHARS[value and 0x0F])
        }
    }

    /** 取 SHA-256 前 8 字节当作全局唯一 cid，去掉符号位并保证 > 0。 */
    private fun positiveCidOf(digest: ByteArray): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (digest[i].toLong() and 0xFFL)
        }
        value = value and Long.MAX_VALUE
        return if (value == 0L) 1L else value
    }

    private const val HEX_CHARS = "0123456789abcdef"
}

/**
 * 直链元数据。为了不改动 [VideoInfo] 与数据库 schema：
 * - [videoId] 填 `bvid`；
 * - [cid] 填唯一分 P id；
 * - [url] 通过 `description` 列保存，下载/转写时由 `resolveAudioUrl` 返回。
 */
data class DirectMediaLink(
    val url: String,
    val host: String,
    val title: String,
    val extension: String?,
    val kind: DirectMediaKind,
    val videoId: String,
    val cid: Long,
    val mimeType: String,
) {
    /** 映射成现有解析模型；时长未知按 0（模型非空 Long 的既有约定）。 */
    fun toVideoInfo(now: Long): VideoInfo = VideoInfo(
        bvid = videoId,
        aid = 0L,
        title = title,
        ownerName = host,
        coverUrl = null,
        desc = url,
        durationMs = 0L,
        parts = listOf(
            VideoPart(
                cid = cid,
                page = 1,
                title = title,
                durationMs = 0L,
            ),
        ),
        subtitleTracks = emptyList(),
        fetchedAt = now,
        sourceNote = sourceNote(),
    )

    /** 简短来源说明，直接展示在视频信息里。 */
    fun sourceNote(): String {
        val base = when (kind) {
            DirectMediaKind.VIDEO -> "直链视频"
            DirectMediaKind.AUDIO -> "直链音频"
            DirectMediaKind.UNKNOWN -> "直链媒体"
        }
        // 未知类型不再标扩展名，只留「直链媒体」，避免把 .bin 之类的非媒体后缀当格式展示。
        if (kind == DirectMediaKind.UNKNOWN) return base
        val suffix = extension?.let { " · " + it.uppercase() } ?: ""
        return base + suffix
    }
}
