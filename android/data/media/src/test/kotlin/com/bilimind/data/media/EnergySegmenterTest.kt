package com.bilimind.data.media

import com.bilimind.data.media.audio.EnergySegmenter
import com.bilimind.data.media.audio.SegmentRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * EnergySegmenter 的纯 JVM 单测。
 *
 * 期望边界全部按源码手推：
 * - 切点搜索区间 = [start + target*0.75, start + target]，取区间内能量最低且
 *   <= maxEnergy - 18dB 的帧的右边界；找不到就切在 idealEnd。
 * - min(target/2, overlap) 截断重叠；尾段 < 1500ms 时只并入前一段一次。
 */
class EnergySegmenterTest {

    @Test
    fun frameSamplesFollows20msRule() {
        assertEquals(320, EnergySegmenter.frameSamples(16000))
        assertEquals(960, EnergySegmenter.frameSamples(48000))
        assertEquals(882, EnergySegmenter.frameSamples(44100))
        assertEquals(160, EnergySegmenter.frameSamples(8000))
        assertEquals(1, EnergySegmenter.frameSamples(10))
        assertEquals(20L, EnergySegmenter.FRAME_MS)
        assertEquals(1500L, EnergySegmenter.MIN_TAIL_MS)
    }

    @Test
    fun dbfsOfConstantAndSilentRanges() {
        val half = ShortArray(8) { 16384 }
        assertEquals(-6.020599913279624, EnergySegmenter.dbfs(half, 0, 8), 1e-9)

        val loud = ShortArray(2) { 32767 }
        assertEquals(-0.00026507636037961915, EnergySegmenter.dbfs(loud, 0, 2), 1e-9)

        val silent = ShortArray(4)
        assertEquals(-100.0, EnergySegmenter.dbfs(silent, 0, 4), 0.0)

        // 空区间/越界区间返回底噪 -100。
        val pcm = shortArrayOf(16384, 16384, -16384, -16384)
        assertEquals(-100.0, EnergySegmenter.dbfs(pcm, 2, 2), 0.0)
        assertEquals(-100.0, EnergySegmenter.dbfs(pcm, 10, 20), 0.0)
        assertEquals(-100.0, EnergySegmenter.dbfs(pcm, 3, 1), 0.0)

        // from/until 会被夹到 [0, size]。
        assertEquals(EnergySegmenter.dbfs(pcm, 0, 4), EnergySegmenter.dbfs(pcm, -5, 100), 0.0)
        assertEquals(EnergySegmenter.dbfs(pcm, 2, 4), EnergySegmenter.dbfs(pcm, 2, 500), 0.0)
    }

    @Test
    fun segmentRangeDurationNeverNegative() {
        assertEquals(150L, SegmentRange(100L, 250L).durationMs)
        assertEquals(0L, SegmentRange(300L, 100L).durationMs)
        assertEquals(0L, SegmentRange(100L, 100L).durationMs)
    }

    @Test
    fun segmentFromEnergiesCoversWholeAudioWithoutOverlap() {
        // 600 帧 × 20ms = 12s，全部 -10dBFS → 处处都高于门限(-28)，只能切在 idealEnd。
        val energies = DoubleArray(600) { -10.0 }
        val result = EnergySegmenter.segmentFromEnergies(energies, 20L, 12000L, 2000L, 0L)
        assertEquals(
            listOf(
                SegmentRange(0L, 2000L),
                SegmentRange(2000L, 4000L),
                SegmentRange(4000L, 6000L),
                SegmentRange(6000L, 8000L),
                SegmentRange(8000L, 10000L),
                SegmentRange(10000L, 12000L),
            ),
            result,
        )
        // 尾段 2000ms >= 1500ms，不应被合并。
        assertEquals(6, result.size)
    }

    @Test
    fun segmentFromEnergiesAppliesOverlap() {
        val energies = DoubleArray(600) { -10.0 }
        // target=2000, overlap=500（<= target/2=1000）。
        val result = EnergySegmenter.segmentFromEnergies(energies, 20L, 12000L, 2000L, 500L)
        assertEquals(
            listOf(
                SegmentRange(0L, 2000L),
                SegmentRange(1500L, 3500L),
                SegmentRange(3000L, 5000L),
                SegmentRange(4500L, 6500L),
                SegmentRange(6000L, 8000L),
                SegmentRange(7500L, 9500L),
                SegmentRange(9000L, 11000L),
                SegmentRange(10500L, 12000L),
            ),
            result,
        )
    }

    @Test
    fun segmentFromEnergiesClampsOverlapToHalfTarget() {
        val energies = DoubleArray(600) { -10.0 }
        // overlap=5000 超过 target/2=1000，被截到 1000：等价于 11 段、每段起点前进 1000ms。
        val result = EnergySegmenter.segmentFromEnergies(energies, 20L, 12000L, 2000L, 5000L)
        assertEquals(11, result.size)
        assertEquals(SegmentRange(0L, 2000L), result[0])
        assertEquals(SegmentRange(1000L, 3000L), result[1])
        assertEquals(SegmentRange(10000L, 12000L), result.last())

        // 负重叠被夹到 0，等价于无重叠。
        val negative = EnergySegmenter.segmentFromEnergies(energies, 20L, 12000L, 2000L, -300L)
        val zero = EnergySegmenter.segmentFromEnergies(energies, 20L, 12000L, 2000L, 0L)
        assertEquals(zero, negative)
    }

    @Test
    fun segmentFromEnergiesCutsAtQuietestFrameInSearchWindow() {
        // 1000 帧 × 20ms = 20s。索引 350 为 -50dBFS、360 为 -60dBFS，其余 -10dBFS；
        // 门限 = -10 - 18 = -28dBFS。第一段搜索窗 [6000, 8000] 中只有 350、360 两帧够安静，
        // 取最安静的 360 → 切在其右边界 361*20 = 7220ms。
        val energies = DoubleArray(1000) { -10.0 }
        energies[350] = -50.0
        energies[360] = -60.0
        val result = EnergySegmenter.segmentFromEnergies(energies, 20L, 20000L, 8000L, 0L)
        assertEquals(
            listOf(
                SegmentRange(0L, 7220L),
                SegmentRange(7220L, 15220L),
                SegmentRange(15220L, 20000L),
            ),
            result,
        )
        // 第二段搜索窗 [13220, 15220] 内没有安静帧 → 切在 idealEnd 15220。
        assertEquals(SegmentRange(7220L, 15220L), result[1])
    }

    @Test
    fun segmentFromEnergiesMergesShortTailOnlyOnce() {
        val energies = DoubleArray(1050) { -10.0 }

        // 21000ms、target 20000ms：尾段 1000ms < 1500ms → 并入前一段。
        assertEquals(
            listOf(SegmentRange(0L, 21000L)),
            EnergySegmenter.segmentFromEnergies(energies, 20L, 21000L, 20000L, 0L),
        )

        // 尾段恰好 1500ms → 不合并。
        assertEquals(
            listOf(SegmentRange(0L, 20000L), SegmentRange(20000L, 21500L)),
            EnergySegmenter.segmentFromEnergies(energies, 20L, 21500L, 20000L, 0L),
        )

        // 尾段 1499ms → 合并。
        assertEquals(
            listOf(SegmentRange(0L, 21499L)),
            EnergySegmenter.segmentFromEnergies(energies, 20L, 21499L, 20000L, 0L),
        )

        // 整段不超过 target：单段原样返回。
        assertEquals(
            listOf(SegmentRange(0L, 20000L)),
            EnergySegmenter.segmentFromEnergies(energies, 20L, 20000L, 20000L, 0L),
        )
    }

    @Test
    fun segmentFromEnergiesHandlesDegenerateInputs() {
        val energies = DoubleArray(10) { -10.0 }
        assertTrue(EnergySegmenter.segmentFromEnergies(DoubleArray(0), 20L, 1000L, 500L, 0L).isEmpty())
        assertTrue(EnergySegmenter.segmentFromEnergies(energies, 20L, 0L, 500L, 0L).isEmpty())
        assertTrue(EnergySegmenter.segmentFromEnergies(energies, 20L, -1L, 500L, 0L).isEmpty())
        assertTrue(EnergySegmenter.segmentFromEnergies(energies, 0L, 1000L, 500L, 0L).isEmpty())
        assertTrue(EnergySegmenter.segmentFromEnergies(energies, -20L, 1000L, 500L, 0L).isEmpty())

        assertThrows(IllegalArgumentException::class.java) {
            EnergySegmenter.segmentFromEnergies(energies, 20L, 1000L, 0L, 0L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            EnergySegmenter.segmentFromEnergies(energies, 20L, 1000L, -5L, 0L)
        }
    }

    @Test
    fun segmentFromPcmCutsAtQuietFrameAndMergesShortTail() {
        // 16kHz、3s（150 帧 × 320 样本）。除第 57 帧（[1140ms,1160ms)）静音外全部为 10000 幅度。
        // 第一段搜索窗 [1125,1500] 中 57 帧的右边界 1160 是最安静处 → 切 1160；
        // 第二段剩余 1840ms > 1500ms，窗口 [2285,2660] 内无静音帧 → 切 2660；
        // 尾段 [2660,3000) 仅 340ms → 并入第二段。
        val pcm = ShortArray(48000) { 10000 }
        for (i in 57 * 320 until 58 * 320) pcm[i] = 0
        val result = EnergySegmenter.segment(pcm, 16000, 1500L, 0L)
        assertEquals(
            listOf(SegmentRange(0L, 1160L), SegmentRange(1160L, 3000L)),
            result,
        )
    }

    @Test
    fun segmentFromPcmConstantSignalMergesIntoSingleRange() {
        // 1s 常量信号、target=500ms：先切出 [0,500)、[500,1000)，尾段 500ms < 1500ms → 合并为 [0,1000)。
        val pcm = ShortArray(16000) { 1000 }
        val result = EnergySegmenter.segment(pcm, 16000, 500L, 0L)
        assertEquals(listOf(SegmentRange(0L, 1000L)), result)
    }

    @Test
    fun segmentFromPcmHandlesEmptyAndInvalidInput() {
        assertTrue(EnergySegmenter.segment(ShortArray(0), 16000, 1000L, 0L).isEmpty())
        assertTrue(EnergySegmenter.segment(ShortArray(100), 0, 1000L, 0L).isEmpty())
        assertTrue(EnergySegmenter.segment(ShortArray(100), -16000, 1000L, 0L).isEmpty())
    }
}
