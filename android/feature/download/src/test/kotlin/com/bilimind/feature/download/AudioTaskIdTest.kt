package com.bilimind.feature.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 下载页「去转写」入口依赖的 taskId 解析：只认转写音频任务的 `audio-{bvid}-{partId}`，
 * 普通视频下载任务不能被误判成音频任务。
 */
class AudioTaskIdTest {

    @Test
    fun `解析转写音频任务 id`() {
        assertEquals("BV1xx411c7mD" to 123456L, parseAudioTaskId("audio-BV1xx411c7mD-123456"))
        assertEquals("BV1xx411c7mD" to 1L, parseAudioTaskId("audio-BV1xx411c7mD-1"))
    }

    @Test
    fun `普通下载任务不解析`() {
        assertNull(parseAudioTaskId("dl-BV1xx411c7mD-123456"))
        assertNull(parseAudioTaskId("BV1xx411c7mD"))
        assertNull(parseAudioTaskId(""))
    }

    @Test
    fun `非法分 P 或缺少 bvid 返回 null`() {
        assertNull(parseAudioTaskId("audio-BV1xx411c7mD-"))
        assertNull(parseAudioTaskId("audio--1"))
        assertNull(parseAudioTaskId("audio-BV1xx411c7mD-abc"))
        assertNull(parseAudioTaskId("audio-BV1xx411c7mD-0"))
    }
}
