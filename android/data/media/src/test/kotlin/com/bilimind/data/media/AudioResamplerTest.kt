package com.bilimind.data.media

import com.bilimind.data.media.audio.AudioResampler
import com.bilimind.data.media.audio.DownmixMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * AudioResampler / StreamingResampler 的纯 JVM 单测。
 *
 * 期望值说明：
 * - 输出长度 = floor((n - 1) / ratio) + 1（ratio = 输入率 / 输出率），n 为输入样本数。
 *   48k→16k（ratio=3）：n=480→160，n=481→161。
 *   44.1k→16k（ratio=2.75625）：n=441→160，n=442→161，n=1000→363。
 * - 常量输入经归一化滤波后输出仍为同一常量（含尾部重新归一化），手算即为 0.5。
 * - 48k→16k 斜坡 x[n]=n（n=0..479）：
 *   半宽 halfWidth=19；m=0..153 在 feed(480) 时产出（154 个），m=154..159 在 finish() 产出（6 个）。
 *   m=6..153 时归一化 sinc 的矩已抵消，输出恰为 3m（float 误差 < 1e-3）；边缘 m=0/1/5/159
 *   受截断/归一化影响，不做数值断言。
 */
class AudioResamplerTest {

    private fun ramp(n: Int, step: Float = 1.0f): FloatArray = FloatArray(n) { it * step }

    private fun assertAllClose(expected: Float, actual: FloatArray, delta: Float = 1e-6f) {
        for (i in actual.indices) {
            assertEquals("index $i", expected, actual[i], delta)
        }
    }

    @Test
    fun resample48kTo16kProducesOneThirdOfOutputs() {
        val ramp = ramp(480)
        val out = AudioResampler.resample(ramp, 48000, 16000)
        assertEquals(160, out.size)

        // 内部稳态区间：输出 m 对应输入坐标 3m。
        for (m in 6..153) {
            assertEquals("m=$m", 3.0f * m, out[m], 1e-3f)
        }
        // 边缘 m=0 的中心在输入 0 处，左侧抽头被裁掉后「归一化加权平均」不等于 0
        //（实测约 0.42，是截断核的固有偏差），不在此做数值断言。
    }

    @Test
    fun resample48kTo16kHandlesNonMultipleTail() {
        // 481 个输入样本 = 160 个整倍输出 + 1 个尾部输入样本，仍应产出 161 个输出。
        val ramp = ramp(481)
        val out = AudioResampler.resample(ramp, 48000, 16000)
        assertEquals(161, out.size)

        // 稳态区间：m*3-18 >= 0 且 m*3+18 <= 480 → m = 6..154。
        // 尾部 m=155..160 受右边界截断影响（归一化后略小于 3m），不做数值断言。
        for (m in 6..154) {
            assertEquals("m=$m", 3.0f * m, out[m], 1e-3f)
        }
    }

    @Test
    fun resample44100To16kProducesExpectedLengths() {
        // ratio = 44100/16000 = 2.75625，非整数倍路径。
        assertEquals(160, AudioResampler.resample(FloatArray(441) { 0.5f }, 44100, 16000).size)
        assertEquals(161, AudioResampler.resample(FloatArray(442) { 0.5f }, 44100, 16000).size)
        assertEquals(363, AudioResampler.resample(FloatArray(1000) { 0.5f }, 44100, 16000).size)
    }

    @Test
    fun resample44100To16kPreservesConstantSignal() {
        val input = FloatArray(441) { 0.5f }
        val out = AudioResampler.resample(input, 44100, 16000)
        assertEquals(160, out.size)
        assertAllClose(0.5f, out)

        val input1000 = FloatArray(1000) { -0.25f }
        val out1000 = AudioResampler.resample(input1000, 44100, 16000)
        assertEquals(363, out1000.size)
        assertAllClose(-0.25f, out1000)
    }

    @Test
    fun resampleUpsampleDoublesLengthAndPreservesConstant() {
        // 8k→16k：ratio=0.5，n=160 → floor(159/0.5)+1 = 319。
        val input = FloatArray(160) { 0.5f }
        val out = AudioResampler.resample(input, 8000, 16000)
        assertEquals(319, out.size)
        assertAllClose(0.5f, out)
    }

    @Test
    fun resampleSameRateReturnsCopyAndEmptyStaysEmpty() {
        val input = floatArrayOf(0.0f, 0.25f, -0.5f, 1.0f)
        val same = AudioResampler.resample(input, 16000, 16000)
        assertEquals(4, same.size)
        assertArrayEquals(input, same, 0.0f)
        assertNotSame(input, same)

        assertEquals(0, AudioResampler.resample(FloatArray(0), 48000, 16000).size)
        assertEquals(0, AudioResampler.resample(FloatArray(0), 16000, 16000).size)
    }

    @Test
    fun streamingResamplerBuffersTailUntilFinish() {
        val resampler = AudioResampler.StreamingResampler(48000, 16000)
        assertEquals(0L, resampler.expectedOutputCount())

        val head = resampler.feed(FloatArray(480) { 0.5f })
        // 半宽 19：非收尾阶段只有 base+19 <= 479（base=3m<=459，m<=153）的输出可算 → 154 个。
        assertEquals(154, head.size)
        assertEquals(160L, resampler.expectedOutputCount())
        assertAllClose(0.5f, head)

        // 收尾阶段把 m=154..159 的 6 个输出补齐。
        val tail = resampler.finish()
        assertEquals(6, tail.size)
        assertAllClose(0.5f, tail)

        // finish 幂等；之后 feed 抛 IllegalStateException；空输入返回空。
        assertEquals(0, resampler.finish().size)
        assertThrows(IllegalStateException::class.java) {
            resampler.feed(floatArrayOf(0.1f))
        }
    }

    @Test
    fun streamingResamplerMatchesOneShotFor44100To16k() {
        val input = FloatArray(1000) { i -> (i % 7) * 0.1f - 0.3f }

        val whole = AudioResampler.StreamingResampler(44100, 16000).let { r ->
            val a = r.feed(input)
            val b = r.finish()
            assertEquals(363L, r.expectedOutputCount())
            a + b
        }
        assertEquals(363, whole.size)

        // 分块喂入（块长不是输出周期整数倍）结果应与整段一致。
        val resampler = AudioResampler.StreamingResampler(44100, 16000)
        val parts = ArrayList<FloatArray>()
        var offset = 0
        val chunks = intArrayOf(0, 123, 500, 1000)
        while (offset < input.size) {
            val next = chunks.firstOrNull { it > offset } ?: input.size
            parts.add(resampler.feed(input.copyOfRange(offset, next)))
            offset = next
        }
        parts.add(resampler.finish())
        assertEquals(363L, resampler.expectedOutputCount())

        val chunked = parts.flatMap { it.toList() }.toFloatArray()
        assertEquals(363, chunked.size)
        for (i in whole.indices) {
            assertEquals("index $i", whole[i], chunked[i], 1e-6f)
        }

        // 与一次性 resample 也一致。
        val oneShot = AudioResampler.resample(input, 44100, 16000)
        assertEquals(363, oneShot.size)
        for (i in oneShot.indices) {
            assertEquals("index $i", oneShot[i], whole[i], 1e-6f)
        }
    }

    @Test
    fun streamingResamplerHandlesEmptyFeedAndEmptyFinish() {
        val resampler = AudioResampler.StreamingResampler(48000, 16000)
        assertEquals(0, resampler.feed(FloatArray(0)).size)
        assertEquals(0L, resampler.expectedOutputCount())
        assertEquals(0, resampler.finish().size)
        assertEquals(0L, resampler.expectedOutputCount())
    }

    @Test
    fun streamingResamplerRejectsNonPositiveRates() {
        assertThrows(IllegalArgumentException::class.java) {
            AudioResampler.StreamingResampler(0, 16000)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AudioResampler.StreamingResampler(48000, -1)
        }
    }

    @Test
    fun pcm16RoundTripsWithClamping() {
        // x*32767 后 Math.round（ties 向 +∞）再夹到 [-32768, 32767]：
        // 1→32767, -1→-32767, 0.5→16384, -0.25→-8192, 0.25→8192, 1.5→32767, -1.5→-32768。
        val out = AudioResampler.pcm16(
            floatArrayOf(0.0f, 1.0f, -1.0f, 0.5f, -0.25f, 0.25f, 1.5f, -1.5f),
        )
        assertArrayEquals(
            shortArrayOf(0, 32767, -32767, 16384, -8192, 8192, 32767, -32768),
            out,
        )
        assertArrayEquals(ShortArray(0), AudioResampler.pcm16(FloatArray(0)))
    }

    @Test
    fun floatsDivisionMatchesPcm16Range() {
        val out = AudioResampler.floats(shortArrayOf(0, 16384, -16384, 32767, -32768))
        assertEquals(5, out.size)
        assertEquals(0.0f, out[0], 0.0f)
        assertEquals(0.5f, out[1], 0.0f)
        assertEquals(-0.5f, out[2], 0.0f)
        assertEquals(32767.0f / 32768.0f, out[3], 0.0f)
        assertEquals(-1.0f, out[4], 0.0f)
    }

    @Test
    fun downmixStereoAverageAndLeft() {
        val stereo = shortArrayOf(1000, 3000, -1000, -3000, 100, 101)

        val avg = AudioResampler.downmixToMono(stereo, 2, DownmixMode.AVERAGE)
        assertEquals(3, avg.size)
        assertEquals(2000.0f / 32768.0f, avg[0], 1e-7f)
        assertEquals(-2000.0f / 32768.0f, avg[1], 1e-7f)
        assertEquals(100.5f / 32768.0f, avg[2], 1e-7f)

        val left = AudioResampler.downmixToMono(stereo, 2, DownmixMode.LEFT)
        assertEquals(3, left.size)
        assertEquals(1000.0f / 32768.0f, left[0], 1e-7f)
        assertEquals(-1000.0f / 32768.0f, left[1], 1e-7f)
        assertEquals(100.0f / 32768.0f, left[2], 1e-7f)
    }

    @Test
    fun downmixMonoPassthroughAndChannelEdgeCases() {
        // 单声道直接除以 32768，与 mode 无关。
        val mono = shortArrayOf(0, 16384, -16384)
        for (mode in DownmixMode.values()) {
            val out = AudioResampler.downmixToMono(mono, 1, mode)
            assertEquals(3, out.size)
            assertEquals(0.0f, out[0], 0.0f)
            assertEquals(0.5f, out[1], 0.0f)
            assertEquals(-0.5f, out[2], 0.0f)
        }

        // channelCount<=0 时按单声道处理。
        val zeroChannel = AudioResampler.downmixToMono(shortArrayOf(16384), 0, DownmixMode.AVERAGE)
        assertArrayEquals(floatArrayOf(0.5f), zeroChannel, 0.0f)

        // 尾部不足一帧的样本被丢弃：5 个样本、2 声道 → 2 帧。
        val odd = AudioResampler.downmixToMono(shortArrayOf(1000, 3000, 100, 300, 777), 2, DownmixMode.AVERAGE)
        assertEquals(2, odd.size)
        assertEquals(2000.0f / 32768.0f, odd[0], 1e-7f)
        assertEquals(200.0f / 32768.0f, odd[1], 1e-7f)

        // 三声道：先 Int 累加再除 3。
        val three = AudioResampler.downmixToMono(shortArrayOf(300, 600, 900, -300, 0, 300), 3, DownmixMode.AVERAGE)
        assertEquals(2, three.size)
        assertEquals(600.0f / 32768.0f, three[0], 1e-7f)
        assertEquals(0.0f, three[1], 0.0f)
    }

    @Test
    fun toMonoFloatAt16kPassesThroughAtTargetRate() {
        val pcm = shortArrayOf(16384, -16384, 0)
        val out = AudioResampler.toMonoFloatAt16k(pcm, 16000, 1, DownmixMode.AVERAGE)
        assertArrayEquals(floatArrayOf(0.5f, -0.5f, 0.0f), out, 0.0f)
    }

    @Test
    fun toMonoFloatAt16kResamples48kMonoConstant() {
        // 480 帧 48k 单声道常量 0.5 → 160 个输出，全为 0.5。
        val pcm = ShortArray(480) { 16384 }
        val out = AudioResampler.toMonoFloatAt16k(pcm, 48000, 1, DownmixMode.AVERAGE)
        assertEquals(160, out.size)
        assertAllClose(0.5f, out)
    }

    @Test
    fun toMonoFloatAt16kDownmixesAndResamples44k1Stereo() {
        // 441 帧（882 样本）双声道，左右都 0.5 → 降混 0.5 → 44.1k→16k 共 160 个输出全 0.5。
        val pcm = ShortArray(882) { 16384 }
        val out = AudioResampler.toMonoFloatAt16k(pcm, 44100, 2, DownmixMode.AVERAGE)
        assertEquals(160, out.size)
        assertAllClose(0.5f, out)

        // 左右反相：AVERAGE 降混为 0，重采样后仍全 0；LEFT 模式保留左声道的 0.5。
        val anti = ShortArray(882) { i -> if (i % 2 == 0) 16384 else -16384 }
        val silent = AudioResampler.toMonoFloatAt16k(anti, 44100, 2, DownmixMode.AVERAGE)
        assertEquals(160, silent.size)
        assertAllClose(0.0f, silent)
        val leftOnly = AudioResampler.toMonoFloatAt16k(anti, 44100, 2, DownmixMode.LEFT)
        assertEquals(160, leftOnly.size)
        assertAllClose(0.5f, leftOnly)
        assertTrue(leftOnly[0] > 0f)
    }
}
