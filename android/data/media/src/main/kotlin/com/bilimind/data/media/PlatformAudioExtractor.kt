package com.bilimind.data.media

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.bilimind.core.common.error.ErrorCode
import com.bilimind.core.common.error.AppException
import com.bilimind.core.common.error.appError
import com.bilimind.core.common.log.AppLogger
import com.bilimind.data.media.audio.AudioResampler
import com.bilimind.data.media.audio.DownmixMode
import com.bilimind.data.media.audio.WavWriter
import java.io.File
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 系统 MediaExtractor + MediaCodec 通用音频解码。
 *
 * 内置的 Mp4Demuxer 只认识 MP4/fMP4 里的 AAC，B站视频与普通 .mp4/.m4a 走它；
 * 用户输入直链音视频时还会遇到 MP3、FLAC、WebM(Opus/Vorbis)、MKV、WAV 等容器，
 * 这里用 Android 自带的解封装/解码器兜底，统一产出 16kHz 单声道 WAV。
 *
 * 只在设备上运行，不参与 JVM 单测；失败时抛出中文 AppError 交给上层展示。
 */
internal object PlatformAudioExtractor {
    private const val TAG = "PlatformAudio"

    suspend fun extractToWav(
        source: File,
        temp: File,
        onProgress: (Int) -> Unit,
    ) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var decoderStarted = false
        try {
            extractor.setDataSource(source.absolutePath)
            var trackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    inputFormat = format
                    break
                }
            }
            if (trackIndex < 0 || inputFormat == null) {
                throw appError(
                    ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                    "这个文件里没有可提取的音轨",
                    "tracks=${extractor.trackCount}",
                )
            }
            extractor.selectTrack(trackIndex)
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw appError(
                    ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                    "系统没有报告音频编码格式",
                    "track=$trackIndex",
                )

            val codec = MediaCodec.createDecoderByType(mime)
            decoder = codec
            codec.configure(inputFormat, null, null, 0)
            codec.start()
            decoderStarted = true

            var sampleRate = inputFormat.intOr(MediaFormat.KEY_SAMPLE_RATE, 44_100)
                .takeIf { it > 0 } ?: 44_100
            var channelCount = inputFormat.intOr(MediaFormat.KEY_CHANNEL_COUNT, 1)
                .takeIf { it > 0 } ?: 1
            val durationUs = inputFormat.longOr(MediaFormat.KEY_DURATION, 0L)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var decodedBlocks = 0
            var lastPercent = -1

            WavWriter.open(
                file = temp,
                sampleRate = AudioResampler.TARGET_SAMPLE_RATE,
                channelCount = 1,
            ).use { sink ->
                var resampler = AudioResampler.StreamingResampler(
                    inputRate = sampleRate,
                    outputRate = AudioResampler.TARGET_SAMPLE_RATE,
                )
                var resamplerRate = sampleRate
                fun useRate(rate: Int) {
                    if (rate <= 0 || rate == resamplerRate) return
                    val tail = resampler.finish()
                    if (tail.isNotEmpty()) sink.append(AudioResampler.pcm16(tail))
                    resampler = AudioResampler.StreamingResampler(
                        inputRate = rate,
                        outputRate = AudioResampler.TARGET_SAMPLE_RATE,
                    )
                    resamplerRate = rate
                }

                while (!outputDone) {
                    currentCoroutineContext().ensureActive()
                    if (!inputDone) {
                        val inIndex = codec.dequeueInputBuffer(10_000L)
                        if (inIndex >= 0) {
                            val inputBuffer = codec.getInputBuffer(inIndex)
                            if (inputBuffer == null) {
                                codec.queueInputBuffer(
                                    inIndex,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputDone = true
                            } else {
                                val size = extractor.readSampleData(inputBuffer, 0)
                                if (size < 0) {
                                    codec.queueInputBuffer(
                                        inIndex,
                                        0,
                                        0,
                                        0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                    )
                                    inputDone = true
                                } else {
                                    codec.queueInputBuffer(
                                        inIndex,
                                        0,
                                        size,
                                        extractor.sampleTime.coerceAtLeast(0L),
                                        0,
                                    )
                                    extractor.advance()
                                }
                            }
                        }
                    }
                    when (val outIndex = codec.dequeueOutputBuffer(info, 10_000L)) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFormat = codec.outputFormat
                            sampleRate = outFormat.intOr(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                                .takeIf { it > 0 } ?: sampleRate
                            channelCount = outFormat.intOr(MediaFormat.KEY_CHANNEL_COUNT, channelCount)
                                .takeIf { it > 0 } ?: channelCount
                            useRate(sampleRate)
                        }
                        MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                        else -> if (outIndex >= 0) {
                            val outputBuffer = codec.getOutputBuffer(outIndex)
                            if (outputBuffer != null && info.size >= 2) {
                                outputBuffer.position(info.offset)
                                outputBuffer.limit(info.offset + info.size)
                                val shorts = outputBuffer.order(ByteOrder.LITTLE_ENDIAN)
                                    .asShortBuffer()
                                val pcm = ShortArray(shorts.remaining())
                                shorts.get(pcm)
                                val mono = AudioResampler.downmixToMono(
                                    pcm,
                                    channelCount,
                                    DownmixMode.AVERAGE,
                                )
                                val resampled = resampler.feed(mono)
                                if (resampled.isNotEmpty()) {
                                    sink.append(AudioResampler.pcm16(resampled))
                                }
                                decodedBlocks += 1
                                if (durationUs > 0L) {
                                    val percent = (info.presentationTimeUs * 99L / durationUs)
                                        .toInt()
                                        .coerceIn(0, 99)
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        runCatching { onProgress(percent) }
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(outIndex, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                outputDone = true
                            }
                        }
                    }
                }
                val tail = resampler.finish()
                if (tail.isNotEmpty()) sink.append(AudioResampler.pcm16(tail))
                AppLogger.i(
                    TAG,
                    "系统解码完成 mime=$mime 块=$decodedBlocks 时长=${sink.durationMs}ms " +
                        "字节=${sink.bytesWritten}",
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: AppException) {
            AppLogger.w(TAG, "系统解码中止：${e.error.detail ?: e.error.message}")
            throw e
        } catch (e: Throwable) {
            AppLogger.w(TAG, "系统解码失败 kind=${e.javaClass.simpleName}")
            throw appError(
                ErrorCode.AUDIO_UNSUPPORTED_FORMAT,
                "系统无法解码这个音视频文件，请换一个 MP4/MP3/M4A 再试",
                "kind=${e.javaClass.simpleName}",
                cause = e,
            )
        } finally {
            if (decoderStarted) {
                runCatching { decoder?.stop() }
            }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun MediaFormat.intOr(key: String, fallback: Int): Int =
        runCatching { getInteger(key) }.getOrNull() ?: fallback

    private fun MediaFormat.longOr(key: String, fallback: Long): Long =
        runCatching { getLong(key) }.getOrNull() ?: fallback
}
