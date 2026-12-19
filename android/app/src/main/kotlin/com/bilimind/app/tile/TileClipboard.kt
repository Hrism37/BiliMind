package com.bilimind.app.tile

import android.content.ClipboardManager
import android.content.Context

/**
 * 快捷设置磁贴点击后，在 Activity 前台读取一次剪贴板并做的「内容分类」。
 *
 * 为什么把「读剪贴板」和「分类」拆开：
 * - 读剪贴板受系统限制（只能在用户刚点击磁贴、应用进入前台后做一次），
 *   放在 [TileClipboard.readOnce] 里，便于一眼审查「只在正确时机读了一次」。
 * - 分类是纯函数，可单测（[TileLinkClassifier]）。
 */

/** 磁贴流程对剪贴板内容的三种判定，对应需求里的情况 A / B / C。 */
sealed interface TileClipResult {
    /** 情况 A：检测到有效 B站链接，交由界面弹确认框。 */
    data class ValidLink(val raw: String) : TileClipResult

    /** 情况 C：内容里像是有 B站痕迹（bilibili/BV/av 字样）但过不了校验，进输入页让用户改。 */
    data class Suspicious(val raw: String) : TileClipResult

    /** 情况 B：没有检测到链接，进首页并聚焦输入框。 */
    data object NoLink : TileClipResult
}

object TileClipboard {

    /** 长度上限：超长文本不可能是一条视频链接，截断避免把整段文章带进界面状态。 */
    private const val MAX_CLIP_CHARS = 4096

    /**
     * 读取一次剪贴板原始文本。
     *
     * 调用时机是硬约束：**必须在 Activity 已进入前台、且系统未锁屏时**调用；
     * 禁止在 TileService 里调用、也禁止任何轮询/监听。
     * 锁屏时返回 null（等用户解锁后由 Activity 再次获得焦点时重走流程）。
     */
    fun readNow(context: Context): String? {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        // Android 10+ 只有前台/默认输入法能读剪贴板；非前台会返回 null，这里不当作错误。
        val clip = manager.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        val text = clip.getItemAt(0).coerceToText(context)?.toString() ?: return null
        return text.trim().take(MAX_CLIP_CHARS)
    }

    /** 把剪贴板文本归类。纯函数，零 Android 依赖，便于单测。 */
    fun classify(raw: String?): TileClipResult {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return TileClipResult.NoLink
        return when (val verdict = TileLinkClassifier.classify(text)) {
            is TileLinkClassifier.Verdict.Valid -> TileClipResult.ValidLink(verdict.raw)
            is TileLinkClassifier.Verdict.Suspicious -> TileClipResult.Suspicious(text)
            TileLinkClassifier.Verdict.NotLink -> TileClipResult.NoLink
        }
    }
}

/**
 * 磁贴场景的 B站链接识别器。
 *
 * 与 `feature:home` 里输入框的 `validateLinkInput` 有意分开：
 * 那边是「用户主动输入的宽松校验」，这里是「自动从剪贴板抓内容时的严格识别」——
 * 剪贴板里常是分享文案、普通文章，必须能区分「确定是链接」和「看着有点像」。
 *
 * 支持形态：BV 号、AV 号、b23.tv 短链、bilibili.com 标准视频 URL（含 `?p=`）。
 */
object TileLinkClassifier {

    sealed interface Verdict {
        /** 明确识别出 B站视频链接/编号。 */
        data class Valid(val raw: String) : Verdict

        /** 内容里有 bilibili / BV / av 字样但不像完整链接，交给输入页让用户编辑。 */
        data class Suspicious(val raw: String) : Verdict

        /** 与 B站无关。 */
        data object NotLink : Verdict
    }

    /** BV 号：BV 前缀 + 10 位大小写字母数字。 */
    private val BV_REGEX = Regex("[Bb][Vv][0-9A-Za-z]{10}")

    /** AV 号：av/AV + 数字。 */
    private val AV_REGEX = Regex("(?i)(?<![0-9A-Za-z])av[0-9]{1,12}")

    /** 标准视频 URL（www / m / bilibili.com/video/...）。 */
    private val VIDEO_URL_REGEX = Regex(
        "(?i)https?://(?:www\\.|m\\.)?bilibili\\.com/video/[0-9A-Za-z]+(?:[^\\s]*)",
    )

    /** b23.tv 短链。 */
    private val SHORT_URL_REGEX = Regex("(?i)(?:https?://)?b23\\.tv/[0-9A-Za-z]+")

    /** 其它 bilibili.com 链接（番剧/动态等）——不是视频，但属于「可疑内容」交给用户判断。 */
    private val OTHER_BILI_URL_REGEX = Regex("(?i)https?://(?:[0-9A-Za-z-]+\\.)*bilibili\\.com/\\S*")

    /** 任意 http(s) 直链：媒体直链的支持交给解析器判定，这里只负责把它识别成链接。 */
    private val ANY_URL_REGEX = Regex("(?i)https?://[^\\s]+")

    /**
     * 分类输入文本。
     *
     * 顺序很重要：先找**完整的视频 URL**（最可信），再找 BV/AV 号，
     * 再找 b23.tv 短链（要联网跳转才知道具体视频，但格式上确定是 B站）；
     * 都没有时才看是否只是「带了 bilibili 字样的其它内容」→ Suspicious。
     */
    fun classify(raw: String): Verdict {
        val text = raw.trim()
        if (text.isEmpty()) return Verdict.NotLink

        VIDEO_URL_REGEX.find(text)?.let { return Verdict.Valid(it.value) }
        BV_REGEX.find(text)?.let { return Verdict.Valid(it.value) }
        AV_REGEX.find(text)?.let { return Verdict.Valid(it.value) }
        SHORT_URL_REGEX.find(text)?.let { return Verdict.Valid(it.value) }
        ANY_URL_REGEX.find(text)?.let { return Verdict.Valid(it.value.trimEnd('。', '，', ')', '）', '」')) }

        // 其它 bilibili.com 链接或含 bilibili / b23.tv / BV 字样：不像链接，但值得让用户看一眼。
        val lower = text.lowercase()
        val looksBili = OTHER_BILI_URL_REGEX.containsMatchIn(text) ||
            lower.contains("bilibili.com") ||
            lower.contains("b23.tv") ||
            lower.contains("bv1")
        return if (looksBili) Verdict.Suspicious(text) else Verdict.NotLink
    }
}
