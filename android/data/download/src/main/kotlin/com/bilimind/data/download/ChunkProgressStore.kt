package com.bilimind.data.download

import com.bilimind.core.common.log.AppLogger
import java.io.File
import java.io.IOException

/**
 * 分块进度的**文件侧**记录，用于跨进程重启的断点续传。
 *
 * ## 为什么不是直接读数据库
 *
 * `DownloadRepository`（`android/core/common/.../repo/Repositories.kt`）目前只有**写**通道
 * （`updateProgress` / `updateChunkProgress` / …），**没有读回分块进度的 API**：
 * 既没有 `loadChunks(taskId)`，`observeTask()` 返回的 `DownloadTaskView` 也只有聚合的
 * `downloadedBytes` + `chunkCompleted/chunkTotal`，拿不到「第 3 块写了多少字节」。
 *
 * 而单 `.part` + 绝对偏移写入的方案里，聚合进度**不能**反推出每块的进度
 * （块是乱序完成的，只知道自己写了多少，不知道别人的分布）。所以续传必须有逐块进度，
 * 这里用与 `.part` 同目录的伴生文本文件承接，直到契约补上读接口。
 *
 * 好处是顺带解决了另一个场景：数据库写入是按块 1 MiB 打点、整体 200ms 节流的，
 * 进程被系统杀掉时最后一次落库可能刚好没赶上；伴生文件在暂停/失败时同步写一次，
 * 更接近真实已写字节。
 *
 * ## 格式
 *
 * 每行 `块下标:已写字节数`，`#` 开头为注释。刻意不用 JSON：本模块没有
 * kotlinx-serialization 依赖，且这个文件是给人看诊断用的，一行一块最好读。
 * 解析容错到「整文件废掉」的程度——任何一行坏掉只跳过该行，不要因为一行手抖
 * 就让用户丢掉几百 MB 的已下载数据。
 */
class ChunkProgressStore(private val file: File) {

    /** 读取已记录的逐块进度。文件不存在或整体不可读时返回空表（当作从头下载）。 */
    fun load(): Map<Int, Long> {
        if (!file.isFile) return emptyMap()
        val lines = try {
            file.readLines()
        } catch (e: IOException) {
            // 读不到就当没有：续传退化成重下，虽然慢但不会产生错误文件。
            AppLogger.w(TAG, "读取分块进度文件失败，按从头下载处理：${e.message}")
            return emptyMap()
        }
        val result = LinkedHashMap<Int, Long>()
        for (raw in lines) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val sep = line.indexOf(':')
            if (sep <= 0 || sep == line.length - 1) continue
            val index = line.substring(0, sep).trim().toIntOrNull() ?: continue
            val bytes = line.substring(sep + 1).trim().toLongOrNull() ?: continue
            if (index < 0 || bytes < 0L) continue
            result[index] = bytes
        }
        return result
    }

    /**
     * 覆盖写入逐块进度。
     *
     * 先写 `.tmp` 再 rename：直接覆盖原文件时若进程在写一半被杀，
     * 会留下一个半截文件，下次读出来是「部分块进度为 0」，等于把已下载数据判了死刑。
     * rename 在同一目录内是原子的，要么是旧的完整内容，要么是新的完整内容。
     */
    fun save(progress: Map<Int, Long>) {
        val parent = file.absoluteFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val text = buildString {
            appendLine("# BiliMind 分块断点续传记录，格式 块下标:已写字节数")
            progress.toSortedMap().forEach { (index, bytes) ->
                if (bytes > 0L) appendLine("$index:$bytes")
            }
        }
        val tmp = File(parent, file.name + ".tmp")
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                // 某些文件系统不允许覆盖式 rename，退化成「删了再改名」。
                // 这个窗口里被杀会丢进度文件，但不会丢 .part 数据，只影响续传速度。
                file.delete()
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            }
        } catch (e: IOException) {
            AppLogger.w(TAG, "写入分块进度文件失败：${e.message}")
            tmp.delete()
        }
    }

    /** 任务完成或取消后清理。 */
    fun clear() {
        if (file.exists() && !file.delete()) {
            AppLogger.w(TAG, "删除分块进度文件失败：${file.name}")
        }
    }

    private companion object {
        const val TAG = "DlProgress"
    }
}
