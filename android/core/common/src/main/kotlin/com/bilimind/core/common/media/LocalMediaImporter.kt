package com.bilimind.core.common.media

import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.result.AppResult
import java.io.File
import java.io.InputStream

/**
 * 本地音频/视频文件导入（SAF → 应用私有 imports 目录 → 可解析/转写的 VideoInfo）。
 *
 * 实现位于 `:data:media`，由 `:app` 注入给 feature 层；feature 不直接碰文件系统。
 * 导入会复制文件到应用私有目录，不修改或移动用户选择的原始文件。
 */
interface LocalMediaImporter {

    /**
     * 校验并把输入流复制到应用私有 imports 目录，生成稳定的 `local_` 标识与 [VideoInfo]。
     *
     * 实现负责关闭 [input]。文件名仅用于推断标题/扩展名，不参与磁盘路径（防路径穿越）。
     * 支持的音频扩展名：mp3、m4a、aac、wav、flac、ogg、opus。
     */
    suspend fun import(
        displayName: String?,
        mimeType: String?,
        input: InputStream,
    ): AppResult<VideoInfo>

    /**
     * 把 [VideoInfo.desc] 里的本地引用（`local://imports/<文件名>`）解析为现存可读文件。
     * 引用非法或文件已不存在时返回 null。
     */
    fun resolveFile(desc: String): File?

    /** 本地导入文件最大字节数（1 GiB），超过按不支持处理，避免复制撑爆私有存储。 */
    val maxBytes: Long get() = MAX_IMPORT_BYTES

    companion object {
        const val BVID_PREFIX = "local_"
        const val DESC_PREFIX = "local://imports/"
        const val MAX_IMPORT_BYTES: Long = 1024L * 1024L * 1024L
        val SUPPORTED_EXTENSIONS: Set<String> = setOf(
            "mp3", "m4a", "aac", "wav", "flac", "ogg", "opus",
        )

        fun isLocalBvid(bvid: String): Boolean = bvid.startsWith(BVID_PREFIX)

        /** 从 desc 取 imports 目录内的纯文件名；不合法（穿越、空名、带路径分隔符）返回 null。 */
        fun fileNameFromDesc(desc: String): String? {
            if (!desc.startsWith(DESC_PREFIX)) return null
            val name = desc.removePrefix(DESC_PREFIX)
            if (name.isBlank() || name != name.trim()) return null
            if (name.contains('/') || name.contains('\\') || name == "." || name == "..") return null
            return name.takeIf { it.startsWith(".").not() }
        }
    }
}
