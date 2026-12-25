package com.bilimind.data.media.local

import com.bilimind.core.common.dispatch.AppDispatchers
import com.bilimind.core.common.dispatch.DefaultAppDispatchers
import com.bilimind.core.common.error.AppError
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.media.LocalMediaImporter
import com.bilimind.core.common.model.VideoInfo
import com.bilimind.core.common.model.VideoPart
import com.bilimind.core.common.result.AppResult
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext

/**
 * 本地音频导入实现：
 * SAF 输入流 → SHA-256 流式摘要 + 复制到应用私有 `imports/`（不碰原始文件）→ 生成
 * `bvid = local_<hash24>` 与 `desc = local://imports/<hash16>.<ext>` 的 [VideoInfo]。
 *
 * 文件内容是身份：同一文件重复导入得到同一个 bvid 与目标文件；不重复占空间。
 */
class LocalMediaImporterImpl(
    private val importsDir: File,
    private val dispatchers: AppDispatchers = DefaultAppDispatchers,
) : LocalMediaImporter {

    override suspend fun import(
        displayName: String?,
        mimeType: String?,
        input: InputStream,
    ): AppResult<VideoInfo> = withContext(dispatchers.io) {
        val extension = resolveExtension(displayName, mimeType)
            ?: return@withContext AppResult.Failure(
                AppError(
                    code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                    message = "暂不支持这种本地文件，请选择 MP3、M4A、AAC、WAV、FLAC、OGG 或 OPUS 音频",
                    detail = "local_import_unsupported mime=$mimeType",
                    retryable = false,
                ),
            )

        val tempFile = File(importsDir, "import-${UUID.randomUUID()}.tmp")
        try {
            if (!importsDir.exists() && !importsDir.mkdirs()) {
                return@withContext AppResult.Failure(
                    AppError(
                        code = ErrorCode.UNKNOWN,
                        message = "无法创建本地音频存储目录",
                        detail = "local_import_mkdir_failed",
                        retryable = true,
                    ),
                )
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            input.use { source ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        totalBytes += read
                        if (totalBytes > LocalMediaImporter.MAX_IMPORT_BYTES) {
                            return@withContext AppResult.Failure(
                                AppError(
                                    code = ErrorCode.STORAGE_FULL,
                                    message = "本地音频文件超过 1GB，无法导入",
                                    detail = "local_import_too_large bytes=$totalBytes",
                                    retryable = false,
                                ),
                            )
                        }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            if (totalBytes == 0L) {
                return@withContext AppResult.Failure(
                    AppError(
                        code = ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                        message = "选择的文件是空的，无法导入",
                        detail = "local_import_empty",
                        retryable = false,
                    ),
                )
            }
            val hash = digest.digest().toHex()
            val fileName = "${hash.substring(0, 16)}.$extension"
            val target = File(importsDir, fileName)
            if (target.exists() && target.isFile) {
                tempFile.delete()
            } else if (!tempFile.renameTo(target)) {
                tempFile.copyTo(target, overwrite = true)
                tempFile.delete()
            }
            AppResult.Success(
                buildVideoInfo(
                    hash = hash,
                    fileName = fileName,
                    extension = extension,
                    displayName = displayName,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppResult.Failure(
                AppError(
                    code = ErrorCode.UNKNOWN,
                    message = "导入本地音频失败，请重试",
                    detail = "local_import_error ${e::class.simpleName}: ${e.message ?: ""}",
                    retryable = true,
                    cause = e,
                ),
            )
        } finally {
            if (tempFile.exists()) tempFile.delete()
        }
    }

    override fun resolveFile(desc: String): File? {
        val name = LocalMediaImporter.fileNameFromDesc(desc) ?: return null
        val file = File(importsDir, name)
        val canonicalDir = runCatching { importsDir.canonicalFile }.getOrDefault(importsDir)
        val canonicalFile = runCatching { file.canonicalFile }.getOrNull() ?: return null
        if (canonicalFile.parentFile != canonicalDir) return null
        return canonicalFile.takeIf { it.isFile && it.canRead() }
    }

    private fun buildVideoInfo(
        hash: String,
        fileName: String,
        extension: String,
        displayName: String?,
    ): VideoInfo {
        val rawTitle = displayName
            ?.let { it.substringBeforeLast('.', it).trim() }
            .orEmpty()
        val title = rawTitle.ifBlank { "本地音频" }.take(120)
        val bvid = LocalMediaImporter.BVID_PREFIX + hash.substring(0, 24)
        val cid = positiveCid(hash)
        return VideoInfo(
            bvid = bvid,
            aid = 0L,
            title = title,
            ownerName = "本地文件",
            coverUrl = null,
            desc = LocalMediaImporter.DESC_PREFIX + fileName,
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
            fetchedAt = System.currentTimeMillis(),
            sourceNote = "本地音频 · ${extension.uppercase()}",
        )
    }

    private fun positiveCid(hash: String): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or hash.substring(i * 2, i * 2 + 2).toLong(16)
        }
        val positive = value and Long.MAX_VALUE
        return if (positive == 0L) 1L else positive
    }

    private fun ByteArray.toHex(): String {
        val chars = "0123456789abcdef"
        val out = StringBuilder(size * 2)
        for (byte in this) {
            val v = byte.toInt() and 0xFF
            out.append(chars[v ushr 4])
            out.append(chars[v and 0x0F])
        }
        return out.toString()
    }

    private fun resolveExtension(displayName: String?, mimeType: String?): String? {
        val rawExtension = displayName
            ?.substringAfterLast('.', "")
            ?.trim()
            ?.lowercase()
            .orEmpty()
        val extensionFromName = rawExtension.takeIf { it in LocalMediaImporter.SUPPORTED_EXTENSIONS }
        if (extensionFromName != null) return extensionFromName
        val normalizedMime = mimeType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            .orEmpty()
        return when (normalizedMime) {
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/mp4", "audio/x-m4a", "audio/m4a" -> "m4a"
            "audio/aac", "audio/x-aac" -> "aac"
            "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
            "audio/flac", "audio/x-flac" -> "flac"
            "audio/ogg", "application/ogg" -> "ogg"
            "audio/opus" -> "opus"
            else -> null
        }
    }
}
