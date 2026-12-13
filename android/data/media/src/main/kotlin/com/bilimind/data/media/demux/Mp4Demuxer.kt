package com.bilimind.data.media.demux

import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.error.appError
import com.bilimind.core.common.log.AppLogger
import java.io.File

/**
 * 自研的 MP4 / fragmented-MP4 **音频轨** 解复用器。
 *
 * ## 为什么不用 `MediaExtractor`
 * AOSP 的 `MPEG4Extractor` 对 fragmented MP4 的支持是有条件的：早期版本只认非分片布局，
 * `sidx` + 多 `traf` + `sgpd` 的组合在 OEM ROM 上行为不一致。B 站音频 m4s 恰好是
 * 「moov 里 stbl 全是空壳、真正的帧索引全在 43 组 moof/trun」这种形态
 * （实测：`stts`/`stsc`/`stsz`/`stco` 各 16~20 字节，都是 0 条目）。
 * 把「fMP4 能被 MediaExtractor 打开」当前提属于高风险假设，
 * 所以这里自己按 ISO/IEC 14496-12 解析 box，只做音频这一条窄路。
 *
 * ## 双路径
 * - **fMP4 路径（主）**：`moof` → `traf` → `tfhd`/`tfdt`/`trun` 拿每帧 offset/size/duration。
 * - **普通 MP4 路径（降级）**：`moov/trak/mdia/minf/stbl` 的
 *   `stts`/`stsc`/`stsz`/`stco` 重建采样表。用户也可能直接喂一个整段 mp4。
 *
 * ## 支持的 box
 * `ftyp`（仅确认容器）、`moov`、`trak`、`tkhd`（track_ID）、`mdia`、`mdhd`（timescale）、
 * `minf`、`stbl`、`stsd`、`mp4a`、`esds`（取 ASC）、`stts`、`stsc`、`stsz`、`stco`、`co64`、
 * `mvex`、`trex`、`moof`、`mfhd`、`traf`、`tfhd`、`tfdt`、`trun`、`mdat`（只校验偏移）、
 * `sidx`/`sbgp`/`sgpd`（按 size 跳过）。
 *
 * 未知 box 一律按声明的 size 跳过，绝不因为「没见过」就失败——容器演进比解析器快。
 */
object Mp4Demuxer {

    private const val TAG = "Mp4Demuxer"

    /** 兜底 ASC：AAC-LC / 48kHz / 2ch 固定为 `0x11 0x90`（docs 第 4.1 节实测）。 */
    private val FALLBACK_ASC_48K_STEREO = byteArrayOf(0x11, 0x90.toByte())

    /** 兜底 ASC：AAC-LC / 48kHz / 1ch。 */
    private val FALLBACK_ASC_48K_MONO = byteArrayOf(0x11, 0x88.toByte())

    /** 兜底 ASC：AAC-LC / 44.1kHz / 2ch。 */
    private val FALLBACK_ASC_44K_STEREO = byteArrayOf(0x12, 0x10)

    /**
     * 解析音频文件。
     *
     * @throws com.bilimind.core.common.error.AppException 文件不是 MP4 容器、
     *   没有音频轨、或帧索引损坏时抛出带 [ErrorCode] 的异常。
     */
    fun demux(file: File): DemuxResult = FileByteSource(file).use { demux(it) }

    /** 同 [demux]，但接受任意字节源（单测用内存源）。 */
    fun demux(source: ByteSource): DemuxResult {
        if (source.size < 16) {
            throw notMp4("文件过小（${source.size} 字节）")
        }
        val topLevel = BoxReader.topLevelBoxes(source)
        val types = topLevel.joinToString(",") { it.type }
        AppLogger.d(TAG, "顶层 box: $types")

        val moovBox = topLevel.firstOrNull { it.type == "moov" }
            ?: throw notMp4("缺少 moov box（顶层 box: $types）")
        if (topLevel.none { it.type == "ftyp" }) {
            // ftyp 缺失不算致命：部分流式转封装产物没有 ftyp，但一定得有 moov。
            AppLogger.w(TAG, "缺少 ftyp box，按裸 moov 容器处理")
        }

        val moovBuf = readBox(source, moovBox)
        // moovBuf[0] 对应文件里的 moovBox.start，所有子 box 的绝对偏移都要减它才能当下标用。
        val moov = BoxReader.childBoxes(moovBuf, 0, moovBuf.size, moovBox.start)
            .firstOrNull { it.type == "moov" }
            ?: throw notMp4("moov box 头损坏")

        val track = findAudioTrack(moovBuf, moov, moovBox.start)
        val moofBoxes = topLevel.filter { it.type == "moof" }

        val frames = if (moofBoxes.isNotEmpty()) {
            readFramesFromMoofs(source, moofBoxes, track)
        } else {
            AppLogger.i(TAG, "没有 moof，按普通 MP4 的 stbl 采样表解析")
            readFramesFromStbl(moovBuf, moovBox.start, track)
        }

        if (frames.isEmpty()) {
            throw appError(
                ErrorCode.AUDIO_EXTRACT_FAILED,
                "音频文件里没有可解码的帧",
                "moof=${moofBoxes.size} box=$types",
            )
        }

        val last = frames.last()
        val timelineTicks = last.ptsTs + last.durationTs
        val timescale = if (track.timescale > 0) track.timescale else track.asc.sampleRate
        val durationMs = if (timescale > 0) timelineTicks * 1000L / timescale else 0L
        AppLogger.i(TAG, "解复用完成：${frames.size} 帧 / ${durationMs}ms / ${track.asc}")
        return DemuxResult(
            asc = track.asc.bytes,
            sampleRate = track.asc.sampleRate,
            channelCount = track.asc.channelCount,
            frames = frames,
            durationMs = durationMs,
            timescale = timescale,
        )
    }

    // ------------------------------------------------------------------ 音轨定位

    /** 一条音轨的静态信息。[stbl] 里各 box 的 header 只有普通 MP4 降级路径会用到。 */
    private class AudioTrack(
        val trackId: Long,
        val timescale: Int,
        val asc: AudioSpecificConfig,
        val stts: BoxHeader?,
        val stsc: BoxHeader?,
        val stsz: BoxHeader?,
        val stco: BoxHeader?,
        val co64: BoxHeader?,
    )

    /**
     * 选出音频轨。
     *
     * B 站 m4s 只有一条 trak，但用户也可能拿一个完整 mp4（视频 + 音频）来提取，
     * 所以必须按 `stsd` 里能找到 `mp4a`/`esds` 这个条件筛选，而不是「取第一条 trak」。
     */
    private fun findAudioTrack(moovBuf: ByteArray, moov: BoxHeader, base: Long): AudioTrack {
        val traks = BoxReader.child(moovBuf, moov, base).filter { it.type == "trak" }
        if (traks.isEmpty()) throw notMp4("moov 里没有 trak")

        var skipped = 0
        for (trak in traks) {
            val mdia = BoxReader.firstChild(moovBuf, trak, base, "mdia") ?: continue
            val minf = BoxReader.firstChild(moovBuf, mdia, base, "minf") ?: continue
            val stbl = BoxReader.firstChild(moovBuf, minf, base, "stbl") ?: continue
            val stsd = BoxReader.firstChild(moovBuf, stbl, base, "stsd") ?: continue
            val asc = tryParseAscFromStsd(moovBuf, stsd, base)
            if (asc == null) {
                // 没有 mp4a/esds：这是视频轨（avc1/hvc1）或其它编码，跳过。
                skipped += 1
                continue
            }
            val mdhd = BoxReader.firstChild(moovBuf, mdia, base, "mdhd")
            val declaredTimescale = mdhd?.let { readTimescale(moovBuf, it, base) } ?: 0
            return AudioTrack(
                trackId = readTrackId(moovBuf, trak, base),
                // timescale 缺失（空壳 moov）时用采样率兜底：AAC 轨的 timescale 恒等于采样率，
                // 这个等价关系在 fMP4 里是事实标准，tick 与采样点一一对应。
                timescale = if (declaredTimescale > 0) declaredTimescale else asc.sampleRate,
                asc = asc,
                stts = BoxReader.firstChild(moovBuf, stbl, base, "stts"),
                stsc = BoxReader.firstChild(moovBuf, stbl, base, "stsc"),
                stsz = BoxReader.firstChild(moovBuf, stbl, base, "stsz"),
                stco = BoxReader.firstChild(moovBuf, stbl, base, "stco"),
                co64 = BoxReader.firstChild(moovBuf, stbl, base, "co64"),
            )
        }
        throw appError(
            ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
            "文件里找不到可解码的音轨（只支持 AAC）",
            "traks=${traks.size} skipped=$skipped",
        )
    }

    /** `tkhd` 里的 track_ID：version 0 在 payload+12，version 1 在 payload+20。 */
    private fun readTrackId(buf: ByteArray, trak: BoxHeader, base: Long): Long {
        val tkhd = BoxReader.firstChild(buf, trak, base, "tkhd") ?: return 0L
        val p = (tkhd.payloadStart - base).toInt()
        if (p < 0 || p >= buf.size) return 0L
        return if (BoxReader.u8(buf, p) == 1) {
            if (p + 24 <= buf.size) BoxReader.u32(buf, p + 20) else 0L
        } else {
            if (p + 16 <= buf.size) BoxReader.u32(buf, p + 12) else 0L
        }
    }

    /** `mdhd` timescale：version 0 在 payload+12，version 1 在 payload+20。 */
    private fun readTimescale(buf: ByteArray, mdhd: BoxHeader, base: Long): Int {
        val p = (mdhd.payloadStart - base).toInt()
        if (p < 0 || p >= buf.size) return 0
        val version = BoxReader.u8(buf, p)
        val offset = if (version == 1) p + 20 else p + 12
        if (offset + 4 > buf.size) return 0
        return BoxReader.u32(buf, offset).toInt()
    }

    /** 在 `stsd` 里找 `mp4a` 条目并取出 ASC；没有则返回 null（说明不是 AAC 音轨）。 */
    private fun tryParseAscFromStsd(buf: ByteArray, stsd: BoxHeader, base: Long): AudioSpecificConfig? {
        val p = (stsd.payloadStart - base).toInt()
        if (p + 8 > buf.size) return null
        val entryCount = BoxReader.u32(buf, p + 4).toInt()
        if (entryCount <= 0) return null
        val entries = BoxReader.childBoxes(buf, p + 8, (stsd.end - base).toInt(), base)
        val entry = entries.firstOrNull() ?: return null
        if (entry.type != "mp4a") {
            // 明确不是 AAC：alac / Opus / FLAC 都不在本模块范围内。
            AppLogger.w(TAG, "stsd 条目是 ${entry.type}，不是 mp4a")
            return null
        }
        // AudioSampleEntry 固定 36 字节（含 8 字节 box 头）：
        //   8 box + 6 reserved + 2 data_ref + 8 (version/revision/vendor)
        //   + 2 channels + 2 sampleSize + 2 compressionId + 2 packetSize + 4 sampleRate(16.16)
        // 下标说明（相对 entry.start）：
        //   16 → version(u16)，24 → channelCount(u16)，32 → sampleRate(16.16 定点)。
        // QuickTime 的 version 1/2 条目会在固定头后面再追加 16/36 字节，子 box 起点要相应后移。
        val entryStart = (entry.start - base).toInt()
        val version = if (entryStart + 18 <= buf.size) BoxReader.u16(buf, entryStart + 16) else 0
        val channelCount = if (entryStart + 26 <= buf.size) BoxReader.u16(buf, entryStart + 24) else 0
        val declaredRate = if (entryStart + 36 <= buf.size) {
            (BoxReader.u32(buf, entryStart + 32) ushr 16).toInt()
        } else {
            0
        }
        val childrenStart = entryStart + when (version) {
            1 -> 52
            2 -> 72
            else -> 36
        }
        val esds = BoxReader.childBoxes(buf, childrenStart, (entry.end - base).toInt(), base)
            .firstOrNull { it.type == "esds" }
        if (esds == null) {
            // 极少数封装把 esds 放在 mp4a 外面（或干脆没有）。只在能确定采样率组合时
            // 用固定 ASC 兜底；否则宁可直接失败——拿错采样率的 ASC 配解码器会得到
            // 「能出声音但全是噪声」的结果，比明确报错更难查。
            AppLogger.w(TAG, "mp4a 里没有 esds，尝试按声明值兜底（rate=$declaredRate ch=$channelCount）")
            return when {
                declaredRate == 48000 && channelCount == 2 -> EsdsParser.parseAsc(FALLBACK_ASC_48K_STEREO)
                declaredRate == 48000 && channelCount == 1 -> EsdsParser.parseAsc(FALLBACK_ASC_48K_MONO)
                declaredRate == 44100 && channelCount == 2 -> EsdsParser.parseAsc(FALLBACK_ASC_44K_STEREO)
                else -> null
            }
        }
        // esds 解析失败不吞：它意味着后面 configure 一定失败，早报错信息更准确。
        return EsdsParser.parseEsds(BoxReader.payload(buf, esds, base))
    }

    // ------------------------------------------------------------------ fMP4 路径

    /**
     * 从 moof 序列重建帧表。
     *
     * 关键偏移算法（整个 demuxer 最容易错的地方）：
     * - `trun` 的 `data_offset` 是**有符号 i32**，相对于「base」；
     * - base 的取法由 `tfhd` flags 决定：
     *   `0x000001` base-data-offset-present → base = 该 u64（绝对文件偏移）；
     *   `0x020000` default-base-is-moof → base = 本 moof 的起始偏移；
     *   两者都没有时按 ISO 规范「前一个 box 是 moof 则用 moof 起点」，即默认 moof 起点。
     * - 帧在 mdat 里**连续排列**，所以后续帧 offset = 上一帧 offset + size。
     *
     * 实测校验：本样本第一个 moof 在 1482、`trun.data_offset = 1992`，
     * 1482 + 1992 = 3474 = 该 moof（size 1984）之后的 mdat payload 起点（3466 + 8）。
     */
    private fun readFramesFromMoofs(
        source: ByteSource,
        moofBoxes: List<BoxHeader>,
        track: AudioTrack,
    ): List<AacFrame> {
        val frames = ArrayList<AacFrame>(8192)
        var matchedTraf = 0

        for (moofBox in moofBoxes) {
            val buf = readBox(source, moofBox)
            val moof = BoxReader.childBoxes(buf, 0, buf.size, moofBox.start)
                .firstOrNull { it.type == "moof" } ?: continue
            val moofStart = moofBox.start

            for (traf in BoxReader.child(buf, moof, moofStart).filter { it.type == "traf" }) {
                val tfhd = BoxReader.firstChild(buf, traf, moofStart, "tfhd") ?: continue
                val tfhdPos = (tfhd.payloadStart - moofStart).toInt()
                if (tfhdPos < 0 || tfhdPos + 8 > buf.size) continue
                val tfhdFlags = BoxReader.u32(buf, tfhdPos) and 0xFFFFFF
                val trackId = BoxReader.u32(buf, tfhdPos + 4)
                if (track.trackId != 0L && trackId != track.trackId) {
                    // 视频轨的 traf：整段 mp4 分片时一个 moof 里会有多条 traf。
                    continue
                }
                matchedTraf += 1

                var cursor = tfhdPos + 8
                // base-data-offset 是唯一会改写基准的字段，必须先读它再跳过其它可选字段。
                val dataBase = if (tfhdFlags and 0x000001L != 0L) {
                    if (cursor + 8 <= buf.size) BoxReader.u64(buf, cursor) else moofStart
                } else {
                    // 0x020000(default-base-is-moof) 与「都未设置」在这里同解为 moof 起点。
                    moofStart
                }

                // tfdt 给的是本分片首帧的**绝对解码时间**。有它就不必依赖前面所有分片
                // 的累计时长——丢了中间某个 moof 也不会让整条时间轴平移。
                val tfdt = BoxReader.firstChild(buf, traf, moofStart, "tfdt")
                var ticks = if (tfdt != null) readBaseMediaDecodeTime(buf, tfdt, moofStart) else -1L
                if (ticks < 0L) {
                    ticks = frames.lastOrNull()?.let { it.ptsTs + it.durationTs } ?: 0L
                }

                for (trun in BoxReader.child(buf, traf, moofStart).filter { it.type == "trun" }) {
                    ticks = appendTrunFrames(buf, trun, moofStart, dataBase, ticks, frames)
                }
            }
        }

        if (matchedTraf == 0) {
            AppLogger.w(TAG, "moof 里没有匹配 track_ID=${track.trackId} 的 traf")
        }
        return frames
    }

    /** `tfdt` 的 baseMediaDecodeTime，version 1 是 u64。解析失败返回 -1 由调用方回退。 */
    private fun readBaseMediaDecodeTime(buf: ByteArray, tfdt: BoxHeader, base: Long): Long {
        val p = (tfdt.payloadStart - base).toInt()
        if (p < 0 || p + 8 > buf.size) return -1L
        return if (BoxReader.u8(buf, p) == 1) {
            if (p + 12 <= buf.size) BoxReader.u64(buf, p + 4) else -1L
        } else {
            BoxReader.u32(buf, p + 4)
        }
    }

    /**
     * 展开一个 `trun`。
     *
     * trun flags（低位起）：
     * - `0x000001` data-offset-present：**i32 有符号**，相对 base；
     * - `0x000004` first-sample-flags-present：多 4 字节；
     * - `0x000100` sample-duration-present，`0x000200` sample-size-present，
     *   `0x000400` sample-flags-present，`0x000800` sample-composition-time-offsets-present。
     *
     * 每帧按 flags 的**固定顺序**读字段（规范强制），不能按需跳读，跳错一位后面全错。
     *
     * @return 本 trun 结束后的累计 tick，供下一个 trun / 下一个分片接续。
     */
    private fun appendTrunFrames(
        buf: ByteArray,
        trun: BoxHeader,
        base: Long,
        dataBase: Long,
        startTicks: Long,
        into: MutableList<AacFrame>,
    ): Long {
        val p = (trun.payloadStart - base).toInt()
        if (p < 0 || p + 8 > buf.size) return startTicks
        val flags = BoxReader.u32(buf, p) and 0xFFFFFF
        val sampleCount = BoxReader.u32(buf, p + 4).toInt()
        var cursor = p + 8
        var dataOffset = 0
        if (flags and 0x000001L != 0L) {
            if (cursor + 4 > buf.size) return startTicks
            dataOffset = BoxReader.i32(buf, cursor)
            cursor += 4
        }
        if (flags and 0x000004L != 0L) cursor += 4 // first-sample-flags

        val hasDuration = flags and 0x000100L != 0L
        val hasSize = flags and 0x000200L != 0L
        val hasFlags = flags and 0x000400L != 0L
        val hasCts = flags and 0x000800L != 0L
        val perSampleBytes = (if (hasDuration) 4 else 0) + (if (hasSize) 4 else 0) +
            (if (hasFlags) 4 else 0) + (if (hasCts) 4 else 0)

        // 缺 size 就无法定位帧边界。宁可跳过该 trun 也不要硬猜着读——
        // 硬读出来的是一串看似合法的垃圾，后面解码器报的错会指向完全无关的地方。
        if (!hasSize) {
            AppLogger.w(TAG, "trun 缺少 sample-size 字段（flags=0x${flags.toString(16)}），跳过")
            return startTicks
        }
        if (sampleCount <= 0) return startTicks
        if (cursor.toLong() + perSampleBytes.toLong() * sampleCount > buf.size) {
            throw appError(
                ErrorCode.AUDIO_EXTRACT_FAILED,
                "音频分片索引损坏（帧表越界）",
                "trun count=$sampleCount flags=0x${flags.toString(16)} perSample=$perSampleBytes",
            )
        }

        var offset = dataBase + dataOffset
        var ticks = startTicks
        for (i in 0 until sampleCount) {
            var duration = 0L
            if (hasDuration) {
                duration = BoxReader.u32(buf, cursor)
                cursor += 4
            }
            val size = BoxReader.u32(buf, cursor).toInt()
            cursor += 4
            if (hasFlags) cursor += 4
            if (hasCts) cursor += 4
            if (size <= 0) {
                throw appError(
                    ErrorCode.AUDIO_EXTRACT_FAILED,
                    "音频分片索引损坏（帧长度为 0）",
                    "trun 第 ${into.size} 帧 size=0",
                )
            }
            into += AacFrame(offset = offset, size = size, durationTs = duration, ptsTs = ticks)
            offset += size
            ticks += duration
        }
        return ticks
    }

    // ------------------------------------------------------------------ 普通 MP4 路径

    /**
     * 普通 MP4 的采样表重建：`stts` 给每帧时长，`stsc`+`stsz`+`stco/co64` 给位置。
     *
     * 算法：先按 `stsz` 铺出「每帧大小」；再按 `stsc` 的 run 描述
     * （first_chunk, samples_per_chunk）算出每个 chunk 装几帧；从 chunk 的文件偏移起
     * 顺序累加帧大小得到每帧偏移；最后用 `stts` 的 (count, delta) run 展开每帧时长。
     *
     * 这条路径只在**没有 moof** 时才会走到，B 站 m4s 永远不会进来，
     * 所以容错优先于完备：任何一张表缺失都返回空列表让上层报「没有可解码的帧」。
     */
    private fun readFramesFromStbl(
        buf: ByteArray,
        base: Long,
        track: AudioTrack,
    ): List<AacFrame> {
        val stsz = track.stsz ?: run {
            AppLogger.w(TAG, "既没有 moof 也没有 stsz，无法定位音频帧")
            return emptyList()
        }
        val sizes = readSampleSizes(buf, stsz, base)
        if (sizes.isEmpty()) return emptyList()
        val chunkOffsets = readChunkOffsets(buf, base, track)
        val stsc = track.stsc ?: run {
            AppLogger.w(TAG, "缺少 stsc，无法把帧映射到 chunk")
            return emptyList()
        }
        val stscEntries = readStsc(buf, stsc, base)
        val durations = readSampleDurations(buf, track.stts, base, sizes.size)

        val frames = ArrayList<AacFrame>(sizes.size)
        var sampleIndex = 0
        var ticks = 0L
        for ((chunkIdx, chunkOffset) in chunkOffsets.withIndex()) {
            // stsc 的 first_chunk 是 **1 基**的。
            val perChunk = samplesPerChunk(stscEntries, chunkIdx + 1)
            var cursor = chunkOffset
            for (n in 0 until perChunk) {
                if (sampleIndex >= sizes.size) break
                val size = sizes[sampleIndex]
                if (size <= 0) break
                val duration = durations.getOrElse(sampleIndex) { 0L }
                frames += AacFrame(offset = cursor, size = size, durationTs = duration, ptsTs = ticks)
                cursor += size
                ticks += duration
                sampleIndex += 1
            }
            if (sampleIndex >= sizes.size) break
        }
        if (sampleIndex < sizes.size) {
            AppLogger.w(TAG, "stbl 采样表不完整：期望 ${sizes.size} 帧，实际定位 $sampleIndex 帧")
        }
        return frames
    }

    private fun readSampleSizes(buf: ByteArray, stsz: BoxHeader, base: Long): IntArray {
        val p = (stsz.payloadStart - base).toInt()
        if (p < 0 || p + 12 > buf.size) return IntArray(0)
        val uniformSize = BoxReader.u32(buf, p + 4).toInt()
        val sampleCount = BoxReader.u32(buf, p + 8).toInt()
        if (sampleCount <= 0) return IntArray(0)
        // sample_size != 0 表示所有帧同尺寸（CBR 编码常见），此时没有尺寸表。
        if (uniformSize > 0) return IntArray(sampleCount) { uniformSize }
        val tableStart = p + 12
        if (tableStart.toLong() + sampleCount.toLong() * 4 > buf.size) {
            AppLogger.w(TAG, "stsz 尺寸表越界，按可读长度截断")
            val available = (buf.size - tableStart) / 4
            if (available <= 0) return IntArray(0)
            return IntArray(available) { BoxReader.u32(buf, tableStart + it * 4).toInt() }
        }
        return IntArray(sampleCount) { BoxReader.u32(buf, tableStart + it * 4).toInt() }
    }

    private fun readChunkOffsets(buf: ByteArray, base: Long, track: AudioTrack): LongArray {
        val stco = track.stco
        if (stco != null) {
            val p = (stco.payloadStart - base).toInt()
            if (p < 0 || p + 8 > buf.size) return LongArray(0)
            val count = BoxReader.u32(buf, p + 4).toInt()
            if (count <= 0) return LongArray(0)
            val start = p + 8
            if (start.toLong() + count.toLong() * 4 > buf.size) return LongArray(0)
            return LongArray(count) { BoxReader.u32(buf, start + it * 4) }
        }
        val co64 = track.co64 ?: return LongArray(0)
        val p = (co64.payloadStart - base).toInt()
        if (p < 0 || p + 8 > buf.size) return LongArray(0)
        val count = BoxReader.u32(buf, p + 4).toInt()
        if (count <= 0) return LongArray(0)
        val start = p + 8
        if (start.toLong() + count.toLong() * 8 > buf.size) return LongArray(0)
        return LongArray(count) { BoxReader.u64(buf, start + it * 8) }
    }

    /** (firstChunk, samplesPerChunk) 对，按文件顺序。 */
    private fun readStsc(buf: ByteArray, stsc: BoxHeader, base: Long): List<LongArray> {
        val p = (stsc.payloadStart - base).toInt()
        if (p < 0 || p + 8 > buf.size) return emptyList()
        val count = BoxReader.u32(buf, p + 4).toInt()
        if (count <= 0) return emptyList()
        val start = p + 8
        val out = ArrayList<LongArray>(count)
        for (i in 0 until count) {
            val entry = start + i * 12
            if (entry + 12 > buf.size) break
            out += longArrayOf(
                BoxReader.u32(buf, entry),
                BoxReader.u32(buf, entry + 4),
                BoxReader.u32(buf, entry + 8),
            )
        }
        return out
    }

    /** 第 [chunkNumber]（1 基）个 chunk 装几帧：取最后一条 firstChunk <= 它的 run。 */
    private fun samplesPerChunk(entries: List<LongArray>, chunkNumber: Int): Int {
        if (entries.isEmpty()) return 1
        var result = entries.first()[1].toInt()
        for (entry in entries) {
            if (entry[0] <= chunkNumber.toLong()) {
                result = entry[1].toInt()
            } else {
                break
            }
        }
        return if (result > 0) result else 1
    }

    /** 用 `stts` 的 (count, delta) run 展开成逐帧时长；缺失时全部为 0。 */
    private fun readSampleDurations(
        buf: ByteArray,
        stts: BoxHeader?,
        base: Long,
        sampleCount: Int,
    ): LongArray {
        val out = LongArray(sampleCount)
        if (stts == null) return out
        val p = (stts.payloadStart - base).toInt()
        if (p < 0 || p + 8 > buf.size) return out
        val entryCount = BoxReader.u32(buf, p + 4).toInt()
        if (entryCount <= 0) return out
        val start = p + 8
        var index = 0
        for (i in 0 until entryCount) {
            val entry = start + i * 8
            if (entry + 8 > buf.size) break
            val runLength = BoxReader.u32(buf, entry).toInt()
            val delta = BoxReader.u32(buf, entry + 4)
            if (runLength <= 0) continue
            for (n in 0 until runLength) {
                if (index >= sampleCount) return out
                out[index] = delta
                index += 1
            }
            if (index >= sampleCount) return out
        }
        return out
    }

    // ------------------------------------------------------------------ 工具

    /** 把一个 box（含头）整段读进内存。`moov`/`moof` 都是 KB 级，整读比拼 seek 快得多。 */
    private fun readBox(source: ByteSource, box: BoxHeader): ByteArray {
        val length = box.end - box.start
        if (length <= 0L || length > Int.MAX_VALUE.toLong()) {
            throw notMp4("box ${box.type} 长度异常（$length）")
        }
        val bytes = source.readAt(box.start, length.toInt())
        if (bytes.size.toLong() != length) {
            throw notMp4("box ${box.type} 读取不完整（期望 $length，实得 ${bytes.size}）")
        }
        return bytes
    }

    private fun notMp4(detail: String) = appError(
        ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
        "文件不是可解析的 MP4/fMP4 容器",
        detail,
    )
}
