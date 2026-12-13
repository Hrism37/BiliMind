package com.bilimind.data.asr

/**
 * 一个带时间的识别 token。
 *
 * SenseVoice 直出的是 token 级时间戳（中文逐字、英文 BPE 子词），
 * 60 ms 粒度。这里把「文本 + 起止毫秒」收拢成一个结构，
 * 好让 [mergeTokensToSentences] 变成不依赖 sherpa-onnx 的纯函数，能纯 JVM 单测。
 *
 * @param text token 文本（可能带前导空格，英文 BPE 子词常见）。
 * @param startMs 该 token 在**原始音频**中的起始毫秒（已加上分块偏移）。
 * @param endMs 结束毫秒。若上游只给起点，取 startMs + 60 ms 兜底。
 */
data class TimedToken(
    val text: String,
    val startMs: Long,
    val endMs: Long,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/**
 * 合成出来的句子跨度。
 *
 * 注意 [startMs] 是该句**第一个 token** 的时间，[endMs] 是**最后一个 token** 的结束时间，
 * 不是 VAD 段边界——句子边界比 VAD 段边界更精确，这也是本地 ASR 能标
 * `SENTENCE_LEVEL` 而云端只能标 `CHUNK_LEVEL` 的根本原因。
 */
data class SentenceSpan(
    val startMs: Long,
    val endMs: Long,
    val text: String,
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

/** 句末断句标点。逗号也算断句，因为 ASR 输出的长句常常只有一个句号。 */
private const val HARD_BREAK_CHARS = "。！？.!?"

private const val SOFT_BREAK_CHARS = "，；、,;：:"

/** 两个 token 间隔超过这个值就认为中间有停顿，可以断句。 */
const val SENTENCE_GAP_THRESHOLD_MS = 800L

/** SenseVoice 每个 token 的时间粒度（frame_shift 10 ms × subsampling 6）。 */
const val SENSE_VOICE_TOKEN_SHIFT_MS = 60L

/** SenseVoice 输出开头固定有 4 个控制 token（`<|lang|><|emotion|><|event|>` + 1 个占位）。 */
const val SENSE_VOICE_CONTROL_TOKEN_COUNT = 4

/**
 * 把 token 级时间戳合成句子（纯函数）。
 *
 * 三条断句规则（对应 docs/asr-feasibility.md 第 5.2 节）：
 * 1. 遇到句末/句中标点就断（标点本身保留在句子里）；
 * 2. 相邻 token 间隔 > [SENTENCE_GAP_THRESHOLD_MS]（默认 800 ms）就断，视为说话人停顿；
 * 3. 时间倒流（endMs < 上一个 token 的 endMs）视为上游数据异常，强制断句并重置起点，
 *    避免合成出一个 startMs > endMs 的坏区间——那会让 UI 的点击跳转直接跳飞。
 *
 * 输入为空返回空列表；全空白 token 会被跳过而不是产生空句子。
 */
fun mergeTokensToSentences(tokens: List<TimedToken>): List<SentenceSpan> {
    if (tokens.isEmpty()) return emptyList()

    val sentences = ArrayList<SentenceSpan>()
    val buffer = StringBuilder()
    var sentenceStartMs = -1L
    var sentenceEndMs = -1L
    var lastEndMs = -1L

    for (token in tokens) {
        val text = token.text
        if (text.isBlank()) continue

        // 时间倒流：数据坏了，先把已攒的句子收尾，再以当前 token 重新开始。
        val timeWentBackwards = sentenceStartMs >= 0L && token.startMs < lastEndMs
        if (timeWentBackwards) {
            flushSentence(sentences, buffer, sentenceStartMs, sentenceEndMs)
            sentenceStartMs = -1L
            sentenceEndMs = -1L
        }

        // 规则 2：停顿超阈值 → 断句（在追加当前 token 之前断，当前 token 属于下一句）。
        if (sentenceStartMs >= 0L && lastEndMs >= 0L &&
            token.startMs - lastEndMs > SENTENCE_GAP_THRESHOLD_MS
        ) {
            flushSentence(sentences, buffer, sentenceStartMs, sentenceEndMs)
            sentenceStartMs = -1L
            sentenceEndMs = -1L
        }

        if (sentenceStartMs < 0L) sentenceStartMs = token.startMs
        sentenceEndMs = token.endMs.coerceAtLeast(token.startMs)
        buffer.append(text)

        // 规则 1：标点断句。
        if (endsWithBreakPunctuation(text)) {
            flushSentence(sentences, buffer, sentenceStartMs, sentenceEndMs)
            sentenceStartMs = -1L
            sentenceEndMs = -1L
        }

        lastEndMs = token.endMs.coerceAtLeast(token.startMs)
    }

    // 收尾：最后一句没有标点时也要吐出来，否则整段末尾会丢字。
    flushSentence(sentences, buffer, sentenceStartMs, sentenceEndMs)
    return sentences
}

/**
 * 把 sherpa-onnx 的原始输出转成 [TimedToken] 列表。
 *
 * @param tokens `OfflineRecognizerResult.tokens`
 * @param timestamps 秒为单位的浮点时间戳，与 tokens **一一对应**（长度相等）。
 * @param offsetMs 该音频分块在原视频中的起始偏移，用于把分块内时间换算成全局时间。
 * @param stripControlTokens 是否剥掉开头 4 个控制 token（默认剥）。
 */
fun senseVoiceTokensToTimedTokens(
    tokens: Array<String>,
    timestamps: FloatArray,
    offsetMs: Long = 0L,
    stripControlTokens: Boolean = true,
): List<TimedToken> {
    if (tokens.isEmpty()) return emptyList()
    val startIndex = if (stripControlTokens) {
        SENSE_VOICE_CONTROL_TOKEN_COUNT.coerceAtMost(tokens.size)
    } else {
        0
    }

    val result = ArrayList<TimedToken>(tokens.size - startIndex)
    for (i in startIndex until tokens.size) {
        val text = tokens[i]
        if (text.isBlank()) continue
        // 时间戳数组可能比 token 短（异常上游），此时按 token 序号推算，保证不越界。
        val startSec = if (i < timestamps.size) timestamps[i] else i * SENSE_VOICE_TOKEN_SHIFT_MS / 1000f
        val startMs = offsetMs + (startSec * 1000f).toLong().coerceAtLeast(0L)
        val endMs = startMs + SENSE_VOICE_TOKEN_SHIFT_MS
        result.add(TimedToken(text = text, startMs = startMs, endMs = endMs))
    }
    return result
}

private fun flushSentence(
    out: MutableList<SentenceSpan>,
    buffer: StringBuilder,
    startMs: Long,
    endMs: Long,
) {
    val text = buffer.toString().trim()
    buffer.setLength(0)
    if (text.isEmpty()) return
    val safeStart = if (startMs < 0L) 0L else startMs
    val safeEnd = if (endMs < safeStart) safeStart else endMs
    out.add(SentenceSpan(startMs = safeStart, endMs = safeEnd, text = text))
}

private fun endsWithBreakPunctuation(text: String): Boolean {
    if (text.isEmpty()) return false
    // 英文 BPE 子词可能带尾随空格，先看最后一个非空白字符。
    val last = text.trimEnd().lastOrNull() ?: return false
    return HARD_BREAK_CHARS.indexOf(last) >= 0 || SOFT_BREAK_CHARS.indexOf(last) >= 0
}
