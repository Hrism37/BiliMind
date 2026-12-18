package com.bilimind.data.media

import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.data.media.demux.AacFrame
import com.bilimind.data.media.demux.ByteArraySource
import com.bilimind.data.media.demux.Mp4Demuxer
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mp4Demuxer 的纯 JVM 单测。
 *
 * 所有夹具都在测试里用大端字节手工拼出来（`ftyp` + `moov` + `moof`/`traf`/`tfhd`/`trun` + `mdat`），
 * 不依赖任何真实样本文件；期望的帧偏移/大小/时间戳全部按 ISO BMFF 布局手算后写死。
 * 注意：`android/data/media/build.gradle.kts` 里打开了 `testOptions.unitTests.isReturnDefaultValues`，
 * 否则 Mp4Demuxer 内部的 AppLogger 会调 android.util.Log 并在 JVM 单测里抛 "not mocked"。
 */
class Mp4DemuxerTest {

    // ------------------------------------------------------------------ 字节与 box 构造工具

    private fun u16(v: Int): ByteArray = byteArrayOf((v ushr 8).toByte(), v.toByte())

    private fun u32(v: Long): ByteArray = byteArrayOf(
        (v ushr 24).toByte(),
        (v ushr 16).toByte(),
        (v ushr 8).toByte(),
        v.toByte(),
    )

    private fun u32(v: Int): ByteArray = u32(v.toLong())

    private fun u64(v: Long): ByteArray {
        val out = ByteArray(8)
        for (i in 0 until 8) {
            out[i] = (v ushr (56 - i * 8)).toByte()
        }
        return out
    }

    private fun ascii(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII)

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        var bodySize = 0
        for (p in parts) bodySize += p.size
        val out = ByteArray(8 + bodySize)
        val typeBytes = ascii(type)
        require(typeBytes.size == 4) { "box type 必须是 4 个 ASCII 字符: $type" }
        val header = u32(8 + bodySize)
        System.arraycopy(header, 0, out, 0, 4)
        System.arraycopy(typeBytes, 0, out, 4, 4)
        var pos = 8
        for (p in parts) {
            System.arraycopy(p, 0, out, pos, p.size)
            pos += p.size
        }
        return out
    }

    private fun fullBox(type: String, version: Int, flags: Int, vararg parts: ByteArray): ByteArray = box(
        type,
        byteArrayOf(
            version.toByte(),
            (flags ushr 16).toByte(),
            (flags ushr 8).toByte(),
            flags.toByte(),
        ),
        *parts,
    )

    // ------------------------------------------------------------------ MP4 盒子工厂

    /** 24 字节：ftyp。 */
    private fun ftyp(): ByteArray = box("ftyp", ascii("isom"), u32(0), ascii("isom"), ascii("mp42"))

    /** 24 字节 tkhd：track_ID 在 payload+12。 */
    private fun tkhd(trackId: Int): ByteArray = fullBox("tkhd", 0, 0, u32(0), u32(0), u32(trackId))

    /** 24 字节 mdhd：timescale 在 payload+12。 */
    private fun mdhd(timescale: Int): ByteArray = fullBox("mdhd", 0, 0, u32(0), u32(0), u32(timescale))

    /**
     * 39 字节 esds：fullbox(4) + ES_Descriptor(0x03) → DecoderConfigDescriptor(0x04) → DecoderSpecificInfo(0x05, ASC)。
     * 所有 length 都 < 128，用 1 字节 base-128 长度即可。
     */
    private fun esds(asc: ByteArray): ByteArray {
        val dsi: ByteArray = byteArrayOf(0x05, asc.size.toByte()) + asc
        val dcdBody: ByteArray = byteArrayOf(0x40, 0x15, 0x00, 0x00, 0x00) + u32(128000) + u32(128000) + dsi
        val dcd: ByteArray = byteArrayOf(0x04, dcdBody.size.toByte()) + dcdBody
        val sl: ByteArray = byteArrayOf(0x06, 0x01, 0x02)
        val esBody: ByteArray = u16(1) + byteArrayOf(0x00) + dcd + sl
        val es: ByteArray = byteArrayOf(0x03, esBody.size.toByte()) + esBody
        return fullBox("esds", 0, 0, es)
    }

    /** mp4a AudioSampleEntry：有 esds 时 75 字节，无 esds 时 36 字节。 */
    private fun mp4a(asc: ByteArray?, channels: Int = 2, rate: Int = 48000): ByteArray {
        val parts = ArrayList<ByteArray>()
        parts += ByteArray(6) // reserved
        parts += u16(1) // data_reference_index
        parts += u16(0) // version
        parts += u16(0) // revision
        parts += u32(0) // vendor
        parts += u16(channels)
        parts += u16(16) // sampleSize
        parts += u16(0) // compressionId
        parts += u16(0) // packetSize
        parts += u32((rate.toLong() shl 16) and 0xFFFFFFFFL) // 16.16 定点采样率
        if (asc != null) parts += esds(asc)
        return box("mp4a", *parts.toTypedArray())
    }

    private fun stsd(entry: ByteArray): ByteArray = fullBox("stsd", 0, 0, u32(1), entry)

    private fun stts(vararg runs: Pair<Int, Int>): ByteArray {
        val parts = ArrayList<ByteArray>()
        parts += u32(runs.size)
        for ((count, delta) in runs) {
            parts += u32(count)
            parts += u32(delta)
        }
        return fullBox("stts", 0, 0, *parts.toTypedArray())
    }

    private fun stsc(vararg entries: Pair<Int, Int>): ByteArray {
        val parts = ArrayList<ByteArray>()
        parts += u32(entries.size)
        for ((firstChunk, samplesPerChunk) in entries) {
            parts += u32(firstChunk)
            parts += u32(samplesPerChunk)
            parts += u32(1)
        }
        return fullBox("stsc", 0, 0, *parts.toTypedArray())
    }

    private fun stsz(vararg sizes: Int): ByteArray {
        val parts = ArrayList<ByteArray>()
        parts += u32(0) // sample_size = 0 → 后面跟尺寸表
        parts += u32(sizes.size)
        for (s in sizes) parts += u32(s)
        return fullBox("stsz", 0, 0, *parts.toTypedArray())
    }

    private fun stszUniform(size: Int, count: Int): ByteArray = fullBox("stsz", 0, 0, u32(size), u32(count))

    private fun stco(vararg offsets: Int): ByteArray {
        val parts = ArrayList<ByteArray>()
        parts += u32(offsets.size)
        for (o in offsets) parts += u32(o)
        return fullBox("stco", 0, 0, *parts.toTypedArray())
    }

    private fun co64(vararg offsets: Long): ByteArray {
        val parts = ArrayList<ByteArray>()
        parts += u32(offsets.size)
        for (o in offsets) parts += u64(o)
        return fullBox("co64", 0, 0, *parts.toTypedArray())
    }

    private fun stbl(vararg children: ByteArray): ByteArray = box("stbl", *children)

    private fun trak(stblBox: ByteArray, trackId: Int = 1, timescale: Int = 48000): ByteArray = box(
        "trak",
        tkhd(trackId),
        box("mdia", mdhd(timescale), box("minf", stblBox)),
    )

    private fun moov(stblBox: ByteArray, trackId: Int = 1, timescale: Int = 48000): ByteArray =
        box("moov", trak(stblBox, trackId, timescale))

    /** tfhd：baseDataOffset 非空 → flags 0x000001（带绝对 u64 基址）；否则 flags 0x020000（默认基址=moof 起点）。 */
    private fun tfhd(trackId: Int, baseDataOffset: Long? = null): ByteArray {
        val parts = ArrayList<ByteArray>()
        parts += u32(trackId)
        val flags: Int
        if (baseDataOffset != null) {
            parts += u64(baseDataOffset)
            flags = 0x000001
        } else {
            flags = 0x020000
        }
        return fullBox("tfhd", 0, flags, *parts.toTypedArray())
    }

    private fun tfdtV0(t: Long): ByteArray = fullBox("tfdt", 0, 0, u32(t))

    private fun tfdtV1(t: Long): ByteArray = fullBox("tfdt", 1, 0, u64(t))

    private class Sample(
        val duration: Long,
        val size: Int,
        val flags: Int = 0,
        val cts: Int = 0,
    )

    /**
     * trun。flags 决定字段顺序：dataOffset(0x1)、firstSampleFlags(0x4)、duration(0x100)、size(0x200)、
     * sampleFlags(0x400)、cts(0x800)。size 位默认打开（缺 size 的 trun 会被 demuxer 跳过）。
     */
    private fun trun(
        samples: List<Sample>,
        flags: Int = 0x000301,
        dataOffset: Int = 0,
        firstSampleFlags: Int = 0,
    ): ByteArray {
        val parts = ArrayList<ByteArray>()
        parts += u32(samples.size)
        if (flags and 0x000001 != 0) parts += u32(dataOffset)
        if (flags and 0x000004 != 0) parts += u32(firstSampleFlags)
        for (s in samples) {
            if (flags and 0x000100 != 0) parts += u32(s.duration)
            if (flags and 0x000200 != 0) parts += u32(s.size)
            if (flags and 0x000400 != 0) parts += u32(s.flags)
            if (flags and 0x000800 != 0) parts += u32(s.cts)
        }
        return fullBox("trun", 0, flags, *parts.toTypedArray())
    }

    private fun traf(
        tfhd: ByteArray,
        tfdt: ByteArray? = null,
        trun: ByteArray? = null,
        pre: ByteArray? = null,
    ): ByteArray {
        val parts = ArrayList<ByteArray>()
        if (pre != null) parts += pre
        parts += tfhd
        if (tfdt != null) parts += tfdt
        if (trun != null) parts += trun
        return box("traf", *parts.toTypedArray())
    }

    private fun moof(vararg trafs: ByteArray): ByteArray = box("moof", *trafs)

    private fun mdat(payload: ByteArray): ByteArray = box("mdat", payload)

    // ------------------------------------------------------------------ 共用 ASC / 夹具

    private val asc48Stereo = byteArrayOf(0x11, 0x90.toByte())
    private val asc44Stereo = byteArrayOf(0x12, 0x10)

    /**
     * 标准 fMP4 夹具（304 字节）：
     * ftyp 24 + moov 179（stbl 仅 stsd 91）→ moof 起始 203；
     * tfhd(16) + tfdt v0(16) + trun(36) → moof 84；mdat 起始 287，payload 295；
     * trun.dataOffset = 92（295 - 203），两帧 size 4、5，dur 1024，pts 0、1024。
     */
    private fun buildFmp4Standard(): ByteArray {
        val moov = moov(stbl(stsd(mp4a(asc48Stereo))))
        val trun = trun(
            samples = listOf(Sample(1024, 4), Sample(1024, 5)),
            dataOffset = 92,
        )
        val moof = moof(traf(tfhd(1), tfdtV0(0), trun))
        return ftyp() + moov + moof + mdat(ByteArray(9))
    }

    private fun assertFrame(
        expectedOffset: Long,
        expectedSize: Int,
        expectedDuration: Long,
        expectedPts: Long,
        actual: AacFrame,
    ) {
        assertEquals("offset", expectedOffset, actual.offset)
        assertEquals("size", expectedSize, actual.size)
        assertEquals("durationTs", expectedDuration, actual.durationTs)
        assertEquals("ptsTs", expectedPts, actual.ptsTs)
    }

    // ------------------------------------------------------------------ fMP4 用例

    @Test
    fun fmp4StandardTwoFramesOffsetsAndAsc() {
        val result = Mp4Demuxer.demux(ByteArraySource(buildFmp4Standard()))

        assertEquals(2, result.frames.size)
        assertFrame(295L, 4, 1024L, 0L, result.frames[0])
        assertFrame(299L, 5, 1024L, 1024L, result.frames[1])
        assertArrayEquals(asc48Stereo, result.asc)
        assertEquals(48000, result.sampleRate)
        assertEquals(2, result.channelCount)
        assertEquals(48000, result.timescale)
        assertEquals(42L, result.durationMs)
    }

    @Test
    fun fmp4BaseDataOffsetIsAbsolute() {
        // moof 76 字节（无 tfdt）：203 + 76 = 279 起是 mdat，payload 在 287。
        val moov = moov(stbl(stsd(mp4a(asc48Stereo))))
        val trun = trun(
            samples = listOf(Sample(1024, 4), Sample(1024, 5)),
            dataOffset = 0,
        )
        val moof = moof(traf(tfhd(1, baseDataOffset = 287L), trun))
        assertEquals(76, moof.size)
        val bytes = ftyp() + moov + moof + mdat(ByteArray(9))
        assertEquals(296, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(2, result.frames.size)
        assertFrame(287L, 4, 1024L, 0L, result.frames[0])
        assertFrame(291L, 5, 1024L, 1024L, result.frames[1])
        assertEquals(42L, result.durationMs)
    }

    @Test
    fun fmp4TfdtVersion1SetsAbsoluteTimeline() {
        // moof 88 字节（tfdt v1 多 4 字节）：203 + 88 = 291 起是 mdat，payload 299。
        val moov = moov(stbl(stsd(mp4a(asc48Stereo))))
        val trun = trun(
            samples = listOf(Sample(1024, 4), Sample(1024, 5)),
            dataOffset = 96,
        )
        val moof = moof(traf(tfhd(1), tfdtV1(48000L), trun))
        assertEquals(88, moof.size)
        val bytes = ftyp() + moov + moof + mdat(ByteArray(9))
        assertEquals(308, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(2, result.frames.size)
        assertFrame(299L, 4, 1024L, 48000L, result.frames[0])
        assertFrame(303L, 5, 1024L, 49024L, result.frames[1])
        // (49024 + 1024) * 1000 / 48000 = 1042
        assertEquals(1042L, result.durationMs)
    }

    @Test
    fun fmp4SecondMoofWithoutTfdtContinuesTimeline() {
        // 第一个 moof 68B（无 tfdt）→ 203..271；mdat1 17B → 271..288；
        // 第二个 moof 在 288，payload 364 = 288 + 76。
        val moov = moov(stbl(stsd(mp4a(asc48Stereo))))
        val moof1 = moof(
            traf(
                tfhd(1),
                trun = trun(listOf(Sample(1024, 4), Sample(1024, 5)), dataOffset = 76),
            ),
        )
        val moof2 = moof(
            traf(
                tfhd(1),
                trun = trun(listOf(Sample(1024, 6), Sample(1024, 7)), dataOffset = 76),
            ),
        )
        assertEquals(68, moof1.size)
        assertEquals(68, moof2.size)
        val bytes = ftyp() + moov + moof1 + mdat(ByteArray(9)) + moof2 + mdat(ByteArray(13))
        assertEquals(377, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(4, result.frames.size)
        assertFrame(279L, 4, 1024L, 0L, result.frames[0])
        assertFrame(283L, 5, 1024L, 1024L, result.frames[1])
        // 第二个 moof 没有 tfdt：从上一帧结束处继续，不回到 0。
        assertFrame(364L, 6, 1024L, 2048L, result.frames[2])
        assertFrame(370L, 7, 1024L, 3072L, result.frames[3])
        assertEquals(85L, result.durationMs)
    }

    @Test
    fun fmp4TrunOptionalFieldsAreSkippedInOrder() {
        // flags=0x000F05：dataOffset + firstSampleFlags + duration + size + sampleFlags + cts。
        // traf 80B → moof 88B；payload = 299；dataOffset = 96。
        val moov = moov(stbl(stsd(mp4a(asc48Stereo))))
        val trun = trun(
            samples = listOf(
                Sample(1024, 4, flags = 0x01010000, cts = 0),
                Sample(1024, 5, flags = 0x01010000, cts = 5),
            ),
            flags = 0x000F05,
            dataOffset = 96,
            firstSampleFlags = 0x02000000,
        )
        assertEquals(56, trun.size)
        val moof = moof(traf(tfhd(1), trun = trun))
        assertEquals(88, moof.size)
        val bytes = ftyp() + moov + moof + mdat(ByteArray(9))
        assertEquals(308, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(2, result.frames.size)
        assertFrame(299L, 4, 1024L, 0L, result.frames[0])
        assertFrame(303L, 5, 1024L, 1024L, result.frames[1])
        assertEquals(42L, result.durationMs)
    }

    @Test
    fun fmp4VideoTrafIsFilteredOutByTrackId() {
        // track_ID=2 的视频 traf 被跳过，只有 track_ID=1 的音频 traf 产出帧。
        // video traf 52B + audio traf 76B → moof 136B；payload 347 = 203 + 144。
        val moov = moov(stbl(stsd(mp4a(asc48Stereo))), trackId = 1)
        val videoTraf = traf(
            tfhd(2),
            trun = trun(listOf(Sample(512, 100)), dataOffset = 0),
        )
        val audioTraf = traf(
            tfhd(1),
            tfdt = tfdtV0(0),
            trun = trun(listOf(Sample(1024, 4), Sample(1024, 5)), dataOffset = 144),
        )
        assertEquals(52, videoTraf.size)
        assertEquals(76, audioTraf.size)
        val moof = moof(videoTraf, audioTraf)
        assertEquals(136, moof.size)
        val bytes = ftyp() + moov + moof + mdat(ByteArray(9))
        assertEquals(356, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(2, result.frames.size)
        assertFrame(347L, 4, 1024L, 0L, result.frames[0])
        assertFrame(351L, 5, 1024L, 1024L, result.frames[1])
        assertEquals(42L, result.durationMs)
    }

    @Test
    fun fmp4UnknownBoxesAreSkippedAtEveryLevel() {
        // 顶层 ftyp(24) + sidx(20) + moov(191，含 udta) = 235 → moof；
        // traf 内 sbgp(16) 前置；moof 100B；payload 343；dataOffset=108。
        val moov = box("moov", trak(stbl(stsd(mp4a(asc48Stereo)))), box("udta", ascii("abcd")))
        assertEquals(191, moov.size)
        val sidx = box("sidx", ByteArray(12))
        val sbgp = box("sbgp", ByteArray(8))
        val moof = moof(
            traf(
                tfhd(1),
                tfdt = tfdtV0(0),
                trun = trun(listOf(Sample(1024, 4), Sample(1024, 5)), dataOffset = 108),
                pre = sbgp,
            ),
        )
        assertEquals(100, moof.size)
        val bytes = ftyp() + sidx + moov + moof + mdat(ByteArray(9))
        assertEquals(352, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(2, result.frames.size)
        assertFrame(343L, 4, 1024L, 0L, result.frames[0])
        assertFrame(347L, 5, 1024L, 1024L, result.frames[1])
        assertArrayEquals(asc48Stereo, result.asc)
        assertEquals(42L, result.durationMs)
    }

    @Test
    fun fmp4MoovWith64BitLargesizeHeader() {
        // moov 用 size==1 + 64 位 largesize：头 16B + 171B trak payload = 187B。
        // ftyp 24 + moov 187 = 211 → moof；moof 84B；payload 303；dataOffset = 92。
        val trakBytes = trak(stbl(stsd(mp4a(asc48Stereo))))
        assertEquals(171, trakBytes.size)
        val moovLarge = u32(1) + ascii("moov") + u64((8 + trakBytes.size).toLong()) + trakBytes
        assertEquals(187, moovLarge.size)
        val moof = moof(
            traf(
                tfhd(1),
                tfdt = tfdtV0(0),
                trun = trun(listOf(Sample(1024, 4), Sample(1024, 5)), dataOffset = 92),
            ),
        )
        val bytes = ftyp() + moovLarge + moof + mdat(ByteArray(9))
        assertEquals(312, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(2, result.frames.size)
        assertFrame(303L, 4, 1024L, 0L, result.frames[0])
        assertFrame(307L, 5, 1024L, 1024L, result.frames[1])
        assertArrayEquals(asc48Stereo, result.asc)
        assertEquals(42L, result.durationMs)
    }

    // ------------------------------------------------------------------ 普通 MP4（stbl）用例

    @Test
    fun plainMp4UsesStblTables() {
        // ftyp 24 + moov 291 = 315 → mdat；payload 323；
        // chunk0@323：帧0(3B)@323、帧1(4B)@326；chunk1@330：帧2(5B)@330、帧3(6B)@335。
        val stbl = stbl(
            stsd(mp4a(asc44Stereo, channels = 2, rate = 44100)),
            stts(4 to 1024),
            stsc(1 to 2),
            stsz(3, 4, 5, 6),
            stco(323, 330),
        )
        val moov = moov(stbl, trackId = 1, timescale = 44100)
        assertEquals(291, moov.size)
        val bytes = ftyp() + moov + mdat(ByteArray(18))
        assertEquals(341, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(4, result.frames.size)
        assertFrame(323L, 3, 1024L, 0L, result.frames[0])
        assertFrame(326L, 4, 1024L, 1024L, result.frames[1])
        assertFrame(330L, 5, 1024L, 2048L, result.frames[2])
        assertFrame(335L, 6, 1024L, 3072L, result.frames[3])
        assertArrayEquals(asc44Stereo, result.asc)
        assertEquals(44100, result.sampleRate)
        assertEquals(2, result.channelCount)
        assertEquals(44100, result.timescale)
        assertEquals(92L, result.durationMs)
    }

    @Test
    fun plainMp4MultiRunStscAndSttsSpreadAcrossChunks() {
        // stsc：chunk1 装 2 帧、chunk2/3 各装 1 帧？不：stsc[(1,2),(3,1)] → chunk1、chunk2 各 2 帧，chunk3 1 帧。
        // moov 319 → mdat 343，payload 351；chunk 偏移 351/356/365。
        val stbl = stbl(
            stsd(mp4a(asc48Stereo)),
            stts(2 to 1024, 3 to 900),
            stsc(1 to 2, 3 to 1),
            stsz(2, 3, 4, 5, 6),
            stco(351, 356, 365),
        )
        val moov = moov(stbl)
        assertEquals(319, moov.size)
        val bytes = ftyp() + moov + mdat(ByteArray(20))
        assertEquals(371, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(5, result.frames.size)
        assertFrame(351L, 2, 1024L, 0L, result.frames[0])
        assertFrame(353L, 3, 1024L, 1024L, result.frames[1])
        assertFrame(356L, 4, 900L, 2048L, result.frames[2])
        assertFrame(360L, 5, 900L, 2948L, result.frames[3])
        assertFrame(365L, 6, 900L, 3848L, result.frames[4])
        // (3848 + 900) * 1000 / 48000 = 98
        assertEquals(98L, result.durationMs)
        assertEquals(48000, result.timescale)
    }

    @Test
    fun plainMp4UniformStszAndCo64() {
        // stsz sample_size=6（CBR 同尺寸，没有尺寸表）、co64 给 64 位 chunk 偏移。
        // moov 275 → mdat 299，payload 307；帧 307/313/319。
        val stbl = stbl(
            stsd(mp4a(asc44Stereo, channels = 2, rate = 44100)),
            stts(3 to 1024),
            stsc(1 to 3),
            stszUniform(6, 3),
            co64(307L),
        )
        val moov = moov(stbl, trackId = 1, timescale = 44100)
        assertEquals(275, moov.size)
        val bytes = ftyp() + moov + mdat(ByteArray(18))
        assertEquals(325, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(3, result.frames.size)
        assertFrame(307L, 6, 1024L, 0L, result.frames[0])
        assertFrame(313L, 6, 1024L, 1024L, result.frames[1])
        assertFrame(319L, 6, 1024L, 2048L, result.frames[2])
        assertArrayEquals(asc44Stereo, result.asc)
        // 3072 * 1000 / 44100 = 69
        assertEquals(69L, result.durationMs)
    }

    // ------------------------------------------------------------------ 无 esds / 非 AAC

    @Test
    fun mp4aWithoutEsdsFallsBackToDeclaredRateAndChannels() {
        // stsd 52B（mp4a 36B 不含 esds，声明 48000/2）→ moov 140 → moof 起始 164；
        // moof 84 → payload 256；dataOffset = 92。
        val moov = moov(stbl(stsd(mp4a(asc = null, channels = 2, rate = 48000))))
        assertEquals(140, moov.size)
        val moof = moof(
            traf(
                tfhd(1),
                tfdt = tfdtV0(0),
                trun = trun(listOf(Sample(1024, 4), Sample(1024, 5)), dataOffset = 92),
            ),
        )
        val bytes = ftyp() + moov + moof + mdat(ByteArray(9))
        assertEquals(265, bytes.size)

        val result = Mp4Demuxer.demux(ByteArraySource(bytes))

        assertEquals(2, result.frames.size)
        assertFrame(256L, 4, 1024L, 0L, result.frames[0])
        assertFrame(260L, 5, 1024L, 1024L, result.frames[1])
        assertArrayEquals(asc48Stereo, result.asc)
        assertEquals(48000, result.sampleRate)
        assertEquals(2, result.channelCount)
        assertEquals(42L, result.durationMs)
    }

    @Test
    fun nonAacTrackThrowsUnsupportedFormat() {
        val moov = moov(stbl(stsd(box("alac", ByteArray(36)))))
        assertEquals(148, moov.size)
        val bytes = ftyp() + moov

        val e = assertThrows(AppException::class.java) {
            Mp4Demuxer.demux(ByteArraySource(bytes))
        }
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, e.error.code)
        assertTrue(e.error.message.contains("找不到可解码的音轨"))
    }

    // ------------------------------------------------------------------ 截断 / 非法输入

    @Test
    fun truncatedPrefixesNeverThrowAnythingButAppException() {
        val full = buildFmp4Standard()
        assertEquals(304, full.size)
        for (len in 0 until full.size) {
            val prefix = full.copyOf(len)
            try {
                val result = Mp4Demuxer.demux(ByteArraySource(prefix))
                // 只有 moof 完整、帧表可读的前缀才会成功；成功时结果必须是完整的 2 帧。
                assertEquals("prefix=$len", 2, result.frames.size)
                assertArrayEquals(asc48Stereo, result.asc)
            } catch (e: AppException) {
                // 预期：截断只会以 AppException 失败，不允许 NPE / 数组越界等未捕获异常泄露。
            }
        }
    }

    @Test
    fun tinyAndMalformedInputsThrowAppException() {
        // < 16 字节：文件过小。
        val eEmpty = assertThrows(AppException::class.java) {
            Mp4Demuxer.demux(ByteArraySource(ByteArray(0)))
        }
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, eEmpty.error.code)

        // 全 0：顶层 box 解析不出任何合法 box → 缺 moov。
        val eZeros = assertThrows(AppException::class.java) {
            Mp4Demuxer.demux(ByteArraySource(ByteArray(32)))
        }
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, eZeros.error.code)

        // 只有 ftyp：缺 moov。
        val eFtypOnly = assertThrows(AppException::class.java) {
            Mp4Demuxer.demux(ByteArraySource(ftyp()))
        }
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, eFtypOnly.error.code)

        // ftyp + moov 头（44B）：moov 被截断，moov 里没有 trak。
        val full = buildFmp4Standard()
        val eMoovHead = assertThrows(AppException::class.java) {
            Mp4Demuxer.demux(ByteArraySource(full.copyOf(44)))
        }
        assertEquals(ErrorCode.AUDIO_UNSUPPORTED_FORMAT, eMoovHead.error.code)

        // 截到 270B：trun 只读到 header，dataOffset 还没读全 → 跳过该 trun → 没有帧。
        val eNoFrames = assertThrows(AppException::class.java) {
            Mp4Demuxer.demux(ByteArraySource(full.copyOf(270)))
        }
        assertEquals(ErrorCode.AUDIO_EXTRACT_FAILED, eNoFrames.error.code)

        // 截到 280B：trun 帧表不完整 → 帧表越界。
        val eTableOverflow = assertThrows(AppException::class.java) {
            Mp4Demuxer.demux(ByteArraySource(full.copyOf(280)))
        }
        assertEquals(ErrorCode.AUDIO_EXTRACT_FAILED, eTableOverflow.error.code)
        assertTrue(eTableOverflow.error.message.contains("帧表越界"))
    }

    // ------------------------------------------------------------------ FileByteSource 路径

    @Test
    fun demuxFromFileMatchesByteArraySource() {
        val bytes = buildFmp4Standard()
        val tmp = File.createTempFile("bilimind-media-demux-", ".mp4")
        try {
            tmp.writeBytes(bytes)
            val fromFile = Mp4Demuxer.demux(tmp)
            val fromArray = Mp4Demuxer.demux(ByteArraySource(bytes))
            assertEquals(fromArray, fromFile)
            assertEquals(2, fromFile.frames.size)
            assertArrayEquals(asc48Stereo, fromFile.asc)
        } finally {
            tmp.delete()
        }
    }
}
