package com.bilimind.data.asr

import com.bilimind.core.common.log.AppLogger
import com.bilimind.core.common.repo.LocalAsrModelFile
import com.bilimind.core.common.repo.LocalAsrModelInfo
import com.bilimind.core.common.repo.LocalAsrModelManager
import com.bilimind.core.common.repo.LocalAsrModelState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * SenseVoice 本地语音模型的清单常量。
 *
 * 两个文件来自 `csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17`（int8 量化版，
 * 与 `SenseVoiceBridge` 加载的 `model.int8.onnx` + `tokens.txt` 一一对应）：
 * - `model.int8.onnx`：239,233,841 字节
 * - `tokens.txt`：315,894 字节
 * 合计 239,549,735 字节（约 228.5 MiB）。大小是硬校验：下载结束必须与声明字节数完全相等。
 *
 * 下载走 hf-mirror.com 镜像（国内直连 huggingface.co 不稳定）；镜像可能 302 到 CDN，
 * OkHttp 默认跟随重定向。若 CDN 忽略 `Range` 返回 200，[SenseVoiceModelManager] 会从头重写。
 */
object SenseVoiceModelSpec {
    const val VERSION_LABEL: String = "SenseVoice-Small int8 (2024-07-17)"

    private const val BASE_URL: String =
        "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main"

    const val MODEL_SIZE_BYTES: Long = 239_233_841L
    const val TOKENS_SIZE_BYTES: Long = 315_894L

    /** 默认清单；单测可传更小的自造清单以覆盖续传/截断分支。 */
    val defaultInfo: LocalAsrModelInfo = LocalAsrModelInfo(
        label = VERSION_LABEL,
        files = listOf(
            LocalAsrModelFile(
                name = AsrConfig.MODEL_FILE_NAME,
                sizeBytes = MODEL_SIZE_BYTES,
                url = "$BASE_URL/${AsrConfig.MODEL_FILE_NAME}",
            ),
            LocalAsrModelFile(
                name = AsrConfig.TOKENS_FILE_NAME,
                sizeBytes = TOKENS_SIZE_BYTES,
                url = "$BASE_URL/${AsrConfig.TOKENS_FILE_NAME}",
            ),
        ),
    )
}

/**
 * SenseVoice 本地模型的下载器与安装状态机。
 *
 * 行为约定（与 [LocalAsrModelManager] 接口契约一致）：
 * 1. **顺序下载**两个文件；单个文件先写 `xxx.part`，校验字节数完全匹配后再原子重命名到正式名。
 *    绝不直接写正式文件：否则 App 中途被杀会留下一个「名字对、内容半截」的模型，
 *    加载器只检查 `fileExists`（见 [SenseVoiceBridge]），会把损坏文件当成可用模型。
 * 2. **续传**：已有 `.part` 时发 `Range: bytes=N-`；只接受 206 且 `Content-Range` 起始等于 N；
 *    服务端返回 200（忽略 Range）时从头重写。`.part` 大小超过声明大小时作废重下。
 * 3. **取消保留 `.part`**：协程取消不删 `.part`，下次 [download] 从断点续传；
 *    取消不当失败上报（状态由 [cancel] 置为 NotInstalled）。
 * 4. **生命周期**：下载协程跑在构造时注入的 [scope]（组合根里是进程级 IO 作用域），
 *    不随设置页销毁而取消。
 *
 * 并发：所有状态写入都在调用线程/下载协程内完成，[download] 与 [cancel]/[delete] 幂等；
 * `download()` 在已有下载进行中时直接返回，不会并发写同一个 `.part`。
 */
class SenseVoiceModelManager(
    private val modelDir: File,
    private val fetcher: ModelFileFetcher,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    override val info: LocalAsrModelInfo = SenseVoiceModelSpec.defaultInfo,
) : LocalAsrModelManager {

    private val _state = MutableStateFlow<LocalAsrModelState>(
        if (isInstalled()) {
            LocalAsrModelState.Installed(info.totalBytes)
        } else {
            LocalAsrModelState.NotInstalled
        },
    )

    override val state: StateFlow<LocalAsrModelState> = _state.asStateFlow()

    private var downloadJob: Job? = null

    override fun refresh() {
        // 下载进行中不能把状态刷成 NotInstalled：磁盘上只有半截 .part，isInstalled() 必然 false。
        if (downloadJob?.isActive == true) return
        _state.value = if (isInstalled()) {
            LocalAsrModelState.Installed(info.totalBytes)
        } else {
            LocalAsrModelState.NotInstalled
        }
    }

    override fun download() {
        if (downloadJob?.isActive == true) return
        if (isInstalled()) {
            _state.value = LocalAsrModelState.Installed(info.totalBytes)
            return
        }
        _state.value = LocalAsrModelState.Downloading(
            downloadedBytes = currentDownloadedBytes(),
            totalBytes = info.totalBytes,
            currentFileName = currentFile()?.name,
        )
        downloadJob = scope.launch { runDownload() }
    }

    override fun cancel() {
        val job = downloadJob ?: return
        if (!job.isActive) return
        job.cancel()
        // 状态由这里同步落定：下载协程的 CancellationException 分支只负责向上传播，不写状态，
        // 避免「取消后马上重新下载」时旧协程迟到的写入覆盖掉新进度。
        _state.value = if (isInstalled()) {
            LocalAsrModelState.Installed(info.totalBytes)
        } else {
            LocalAsrModelState.NotInstalled
        }
    }

    override suspend fun delete() {
        val job = downloadJob
        if (job != null) {
            // 必须先取消并等下载协程退出：否则它可能在我们删完 .part 之后又写出新字节。
            job.cancel()
            runCatching { job.join() }
        }
        downloadJob = null

        var failure: String? = null
        for (file in info.files) {
            val target = File(modelDir, file.name)
            val part = File(modelDir, file.name + PART_SUFFIX)
            if (target.exists() && !target.delete()) {
                failure = "无法删除模型文件（${file.name}），请重试"
            }
            if (part.exists() && !part.delete()) {
                failure = "无法删除模型临时文件（${file.name}$PART_SUFFIX），请重试"
            }
        }
        // 删除失败不谎报 NotInstalled：磁盘上还有残文件，保持真实状态并给可重试提示。
        _state.value = if (failure != null) {
            LocalAsrModelState.Failed(failure, retryable = true)
        } else {
            LocalAsrModelState.NotInstalled
        }
    }

    // --- 内部实现 -----------------------------------------------------------

    private suspend fun runDownload() {
        try {
            ensureModelDir()
            var completedBytes = 0L
            for (file in info.files) {
                downloadFile(file, completedBytes)
                completedBytes += file.sizeBytes
            }
            if (!isInstalled()) {
                throw IOException("模型文件校验失败，请重试")
            }
            _state.value = LocalAsrModelState.Installed(info.totalBytes)
            AppLogger.i(TAG, "本地 ASR 模型安装完成（${info.totalBytes} 字节）")
        } catch (e: CancellationException) {
            // 取消后的状态由 cancel()/delete() 落定；这里只保证异常向上传播，不包成 Failed。
            throw e
        } catch (e: ModelStorageException) {
            AppLogger.w(TAG, "模型下载失败（存储）：${e.message}")
            _state.value = LocalAsrModelState.Failed(
                message = e.message ?: MSG_STORAGE,
                retryable = false,
            )
        } catch (e: HttpStatusException) {
            AppLogger.w(TAG, "模型下载失败（HTTP ${e.code}）")
            _state.value = LocalAsrModelState.Failed(
                message = e.message ?: MSG_HTTP,
                retryable = e.retryable,
            )
        } catch (e: IncompleteDownloadException) {
            AppLogger.w(TAG, "模型下载不完整（${e.message}）")
            _state.value = LocalAsrModelState.Failed(
                message = e.message ?: MSG_INCOMPLETE,
                retryable = true,
            )
        } catch (e: ResumeMismatchException) {
            AppLogger.w(TAG, "续传响应不匹配，已作废临时文件")
            _state.value = LocalAsrModelState.Failed(
                message = e.message ?: MSG_RESUME_MISMATCH,
                retryable = true,
            )
        } catch (e: PayloadOverflowException) {
            AppLogger.w(TAG, "响应内容超出预期大小")
            _state.value = LocalAsrModelState.Failed(
                message = e.message ?: MSG_OVERFLOW,
                retryable = true,
            )
        } catch (e: SocketTimeoutException) {
            AppLogger.w(TAG, "模型下载超时")
            _state.value = LocalAsrModelState.Failed(message = MSG_TIMEOUT, retryable = true)
        } catch (e: IOException) {
            // 网络层异常（连接重置、DNS 失败等）：技术细节只记异常类名，界面给可读文案。
            AppLogger.w(TAG, "模型下载中断：${e::class.java.simpleName}")
            _state.value = LocalAsrModelState.Failed(message = MSG_NETWORK, retryable = true)
        } catch (e: Exception) {
            AppLogger.w(TAG, "模型下载失败：${e::class.java.simpleName}")
            _state.value = LocalAsrModelState.Failed(message = MSG_UNKNOWN, retryable = true)
        } finally {
            // 只清理「自己仍是当前下载任务」的引用：若取消后立刻重新 download()，
            // 旧协程的 finally 不能把新任务引用清掉（否则新任务无法被 cancel/delete 等到）。
            val self = currentCoroutineContext()[Job]
            if (downloadJob === self) {
                downloadJob = null
            }
        }
    }

    private fun ensureModelDir() {
        if (modelDir.isDirectory) return
        val created = modelDir.mkdirs()
        if (!created && !modelDir.isDirectory) {
            throw ModelStorageException("无法创建模型存储目录，请检查存储空间与权限")
        }
    }

    /**
     * 下载单个文件到 `xxx.part`，校验字节数后原子落位。
     *
     * @param completedBefore 前面已完整文件的总字节数，用于拼全局进度。
     */
    private suspend fun downloadFile(file: LocalAsrModelFile, completedBefore: Long) {
        val target = File(modelDir, file.name)
        val part = File(modelDir, file.name + PART_SUFFIX)

        // 目标已完整：跳过（上一次下载已装好这个文件）。
        if (target.isFile && target.length() == file.sizeBytes) {
            reportProgress(completedBefore + file.sizeBytes, file.name)
            return
        }
        // 目标存在但大小不符（异常残留）：删除后重下，绝不能把旧文件当新的。
        if (target.exists() && !target.delete()) {
            throw ModelStorageException("无法清理旧的模型文件（${file.name}），请重试")
        }

        var existing = if (part.isFile) part.length() else 0L
        if (existing > file.sizeBytes) {
            // 比声明还大的 .part 不可能由合法下载产生（或被换源），作废重下。
            if (!part.delete()) throw ModelStorageException("无法清理异常的临时文件（${file.name}$PART_SUFFIX）")
            existing = 0L
        }
        if (existing == file.sizeBytes && existing > 0L) {
            // .part 已完整但上次在重命名前中断：直接落位，不重复下载。
            moveIntoPlace(part, target)
            reportProgress(completedBefore + file.sizeBytes, file.name)
            return
        }

        val result = fetcher.fetch(file.url, existing)
        result.use { resp ->
            val append: Boolean
            val startOffset: Long
            when (resp.code) {
                206 -> {
                    val start = parseContentRangeStart(resp.contentRange)
                    if (start != existing) {
                        // 响应区间与请求不符：这份响应的字节偏移不可信，作废 .part 让下次从头下。
                        part.delete()
                        throw ResumeMismatchException(
                            "续传响应不匹配（期望从 $existing 开始，实际 ${resp.contentRange ?: "未知"}），请重试",
                        )
                    }
                    append = existing > 0L
                    startOffset = existing
                }

                200 -> {
                    // 服务端忽略 Range（如 302 后 CDN 不支持断点）：已有半截作废，从头重写。
                    if (existing > 0L) part.delete()
                    append = false
                    startOffset = 0L
                }

                else -> throw HttpStatusException(resp.code)
            }

            val expectedDelta = file.sizeBytes - startOffset
            var written = 0L
            BufferedOutputStream(FileOutputStream(part, append)).use { out ->
                val input = resp.body
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    if (written + n > expectedDelta) {
                        // 响应体多出字节：已写入的仍是合法前缀（长度刚好等于声明大小时下次会直接落位），
                        // 但要立即停手，绝不把多余字节写进 .part。
                        throw PayloadOverflowException("下载内容超出预期大小，请重试")
                    }
                    out.write(buffer, 0, n)
                    written += n
                    reportProgress(completedBefore + startOffset + written, file.name)
                }
                out.flush()
            }

            if (written != expectedDelta) {
                // 提前 EOF（连接被掐断等）：保留已写入的 .part 供下次续传。
                throw IncompleteDownloadException(
                    "下载不完整（已下载 ${startOffset + written}/${file.sizeBytes} 字节），可重试续传",
                )
            }
            moveIntoPlace(part, target)
            reportProgress(completedBefore + file.sizeBytes, file.name)
        }
    }

    private fun reportProgress(downloadedBytes: Long, fileName: String) {
        _state.value = LocalAsrModelState.Downloading(
            downloadedBytes = downloadedBytes,
            totalBytes = info.totalBytes,
            currentFileName = fileName,
        )
    }

    private fun moveIntoPlace(part: File, target: File) {
        if (target.exists() && !target.delete()) {
            throw ModelStorageException("无法替换模型文件（${target.name}），请重试")
        }
        if (!part.renameTo(target)) {
            throw ModelStorageException("模型文件保存失败（${target.name}），请重试")
        }
    }

    private fun currentFile(): LocalAsrModelFile? = info.files.firstOrNull { file ->
        val target = File(modelDir, file.name)
        !(target.isFile && target.length() == file.sizeBytes)
    }

    /**
     * 当前磁盘上「已下载」的估计字节数（完整文件按声明大小计，`.part` 按实际大小截断计），
     * 只用于下载启动瞬间的初始进度展示；真正的进度以流式读取为准。
     */
    private fun currentDownloadedBytes(): Long {
        var total = 0L
        for (file in info.files) {
            val target = File(modelDir, file.name)
            if (target.isFile && target.length() == file.sizeBytes) {
                total += file.sizeBytes
                continue
            }
            val part = File(modelDir, file.name + PART_SUFFIX)
            if (part.isFile) {
                total += part.length().coerceAtMost(file.sizeBytes)
            }
        }
        return total.coerceAtMost(info.totalBytes)
    }

    private fun isInstalled(): Boolean =
        info.files.isNotEmpty() && info.files.all { file ->
            val target = File(modelDir, file.name)
            target.isFile && target.length() == file.sizeBytes
        }

    private companion object {
        const val TAG = "SenseVoiceModel"
        const val PART_SUFFIX = ".part"
        const val BUFFER_SIZE = 64 * 1024
        const val MSG_STORAGE = "模型存储不可用，请检查存储空间与权限"
        const val MSG_HTTP = "模型下载失败（服务端返回错误）"
        const val MSG_INCOMPLETE = "下载不完整，可重试续传"
        const val MSG_RESUME_MISMATCH = "续传响应不匹配，请重试"
        const val MSG_OVERFLOW = "下载内容超出预期大小，请重试"
        const val MSG_TIMEOUT = "网络超时，下载已中断，可重试续传"
        const val MSG_NETWORK = "网络异常，下载已中断，可重试续传"
        const val MSG_UNKNOWN = "模型下载失败，请重试"

        /**
         * 解析 `Content-Range: bytes 1024-2047/2048` 的起始偏移；格式不符返回 null。
         * 只关心起点：终点与总长由响应体实际读取字节数兜底校验。
         */
        fun parseContentRangeStart(header: String?): Long? {
            if (header == null) return null
            val trimmed = header.trim()
            if (!trimmed.startsWith("bytes", ignoreCase = true)) return null
            val rest = trimmed.substring(5).trim().substringBefore('/')
            return rest.substringBefore('-').trim().toLongOrNull()
        }
    }

    // --- 内部异常：把「该给用户看什么文案、能不能重试」编码在类型里 ---------------------

    private class ModelStorageException(message: String) : IOException(message)

    private class HttpStatusException(val code: Int) : IOException("模型下载失败（HTTP $code）") {
        val retryable: Boolean = code >= 500 || code == 408 || code == 429
    }

    private class IncompleteDownloadException(message: String) : IOException(message)

    private class ResumeMismatchException(message: String) : IOException(message)

    private class PayloadOverflowException(message: String) : IOException(message)
}
