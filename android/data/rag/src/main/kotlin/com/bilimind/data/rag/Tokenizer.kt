package com.bilimind.data.rag

/**
 * 本地检索用的切词器：中文 2-gram + 英文/数字单词。
 *
 * 为什么中文用 2-gram 而不是接一个分词库：
 * 1. 中文分词需要词典或模型（jieba、HanLP 之类），会给 APK 增加几 MB 体积和初始化开销，
 *    而本模块的用途是**单视频内**的片段检索（通常几百到几千句），召回损失可以接受；
 * 2. 2-gram 无词典、无歧义、纯函数，切出来的词元与 SQL 里的 `LIKE '%kw%'` 子串匹配天然对齐
 *    —— 这是本模块唯一的数据来源通道（见 [Bm25RagRetriever] 里关于契约缺口的说明）；
 * 3. docs/01 第 8.1 节明确指定了 2-gram，本实现照做。
 *
 * 已知代价：2-gram 会产生「频讲」「了什」这类跨词边界的噪声词元。它们靠 BM25 的 IDF 自然降权
 * （噪声词元文档频率低、命中少），不需要额外的启发式规则去清洗 —— 规则越多越难解释。
 *
 * 全部是纯函数，不读文件、不依赖 Android，可直接 JVM 单测。
 */
object Tokenizer {

    // ---------- 字符分类 ----------

    /**
     * 是否 CJK 表意文字。
     *
     * 覆盖三个区段：
     * - `U+4E00..U+9FFF` 基本区（绝大多数常用汉字）；
     * - `U+3400..U+4DBF` 扩展 A（生僻字、姓氏用字）；
     * - `U+F900..U+FAFF` 兼容表意文字（历史遗留编码）。
     *
     * 日文假名 / 韩文谚文**不**在此列：它们会被当成「单词」整段保留，
     * 而不是按 2-gram 切。首版目标语言是中文，为它们做 n-gram 没有需求支撑。
     */
    private fun isCjk(c: Char): Boolean =
        c.code in 0x4E00..0x9FFF || c.code in 0x3400..0x4DBF || c.code in 0xF900..0xFAFF

    /**
     * 是否「单词字符」（英文/数字/其它非 CJK 字母）。
     *
     * `Char.isLetterOrDigit()` 对汉字也返回 true，所以必须先排除 CJK，
     * 否则整段中文会被当成一个巨大的英文单词。
     */
    private fun isWordChar(c: Char): Boolean = !isCjk(c) && c.isLetterOrDigit()

    // ---------- 切分 ----------

    /**
     * 中文 2-gram 切分。
     *
     * 规则：
     * - 连续的 CJK 字符视为一个「汉字串」，串内滑窗取 2-gram；
     * - **标点、空白、英文、数字都是边界**，不产生跨边界的 gram
     *   （否则「今天，天气」会切出「天，」「，天」这种永远匹配不到的词元）；
     * - 长度为 1 的汉字串直接返回该单字 —— 单字仍可能是有效检索词（如「猫」「狗」），
     *   丢弃会让短句完全不可检索。
     *
     * 例：`"今天天气不错"` → `[今天, 天天, 天气, 气不, 不错]`
     *     `"今天，天气"`   → `[今天, 天气]`
     *     `"好"`           → `[好]`
     *
     * 注意：本函数**不做停用词过滤**，过滤在 [tokenize] 里做。
     */
    fun tokenizeChinese(text: String): List<String> {
        val out = ArrayList<String>()
        val run = StringBuilder()

        fun flush() {
            when (run.length) {
                0 -> Unit
                1 -> out.add(run.toString())
                else -> {
                    val n = run.length
                    for (i in 0 until n - 1) {
                        out.add(run.substring(i, i + 2))
                    }
                }
            }
            run.setLength(0)
        }

        for (c in text) {
            if (isCjk(c)) run.append(c) else flush()
        }
        flush()
        return out
    }

    /**
     * 英文/数字切分：按非字母数字字符切分，统一小写。
     *
     * 小写化是必须的 —— 否则 `"Android"` 与 `"android"` 是两个不同的词元，
     * 倒排索引里会各占一项，互相拉低对方文档频率。
     *
     * 例：`"Hello, World 2024"` → `[hello, world, 2024]`
     *
     * 注意：本函数**不做停用词过滤**，过滤在 [tokenize] 里做。
     */
    fun tokenizeEnglish(text: String): List<String> {
        val out = ArrayList<String>()
        val run = StringBuilder()

        fun flush() {
            if (run.isNotEmpty()) {
                out.add(run.toString().lowercase())
                run.setLength(0)
            }
        }

        for (c in text) {
            if (isWordChar(c)) run.append(c) else flush()
        }
        flush()
        return out
    }

    /**
     * 混合文本切词，**含停用词过滤**。这是检索入口应该用的函数。
     *
     * 为什么中英文要一起扫而不是先 `split` 再分别处理：
     * 混排（「今天weather不错」）里中英边界本身就是词边界，
     * 一趟扫描同时保证「不产生跨类型 gram」和「词元保持原文顺序」，
     * 而顺序对调试和单测断言都很重要。
     *
     * 例：`"这个视频weather不错"` → 过滤停用词后 ≈ `[视频, weath..., 不错]`
     */
    fun tokenize(text: String): List<String> = filterStopwords(tokenizeRaw(text))

    /**
     * 混合文本切词，**不做停用词过滤**。
     *
     * 存在的理由：问句「这个视频讲了什么」切完全是停用词，过滤后一个词元都不剩。
     * 检索器拿不到任何词元就无法去数据源捞候选，只能返回空 —— 而空结果在 UI 上等于
     * 「视频里没有相关内容」，这是个错误结论。检索器因此在过滤结果为空时退回本函数，
     * 用带停用词的词元去捞候选（详见 [Bm25RagRetriever.resolveScoringTokens]）。
     */
    fun tokenizeRaw(text: String): List<String> {
        val out = ArrayList<String>()
        val cjkRun = StringBuilder()
        val wordRun = StringBuilder()

        fun flushCjk() {
            when (cjkRun.length) {
                0 -> Unit
                1 -> out.add(cjkRun.toString())
                else -> {
                    val n = cjkRun.length
                    for (i in 0 until n - 1) {
                        out.add(cjkRun.substring(i, i + 2))
                    }
                }
            }
            cjkRun.setLength(0)
        }

        fun flushWord() {
            if (wordRun.isNotEmpty()) {
                out.add(wordRun.toString().lowercase())
                wordRun.setLength(0)
            }
        }

        for (c in text) {
            when {
                isCjk(c) -> {
                    flushWord()
                    cjkRun.append(c)
                }

                isWordChar(c) -> {
                    flushCjk()
                    wordRun.append(c)
                }

                else -> {
                    flushCjk()
                    flushWord()
                }
            }
        }
        flushCjk()
        flushWord()
        return out
    }

    /** 去掉停用词，保持原有顺序。 */
    fun filterStopwords(tokens: List<String>): List<String> = tokens.filter { it !in STOPWORDS }

    // ---------- 停用词 ----------

    /**
     * 中文单字停用词。
     *
     * **实际作用很有限**：中文词元绝大多数是 2-gram，单个汉字只有在汉字串长度为 1 时
     * 才会成为词元。这张表主要是为了满足「停用词过滤」的规格要求，
     * 真正起作用的是下面的 [ZH_STOPWORDS_BIGRAM]。
     */
    private val ZH_STOPWORDS_UNIGRAM: Set<String> = setOf(
        "的", "了", "是", "在", "我", "有", "和", "就", "不", "人", "都", "一",
        "上", "也", "很", "到", "说", "要", "去", "你", "会", "着", "看", "好", "这",
        "他", "她", "它", "们", "那", "又", "还", "把", "被", "给", "让", "对", "从",
        "呢", "吗", "吧", "啊", "呀", "哦", "嗯", "么", "个", "而", "或", "与", "及",
    )

    /**
     * 中文 2-gram 停用词。
     *
     * 为什么必须单独有一张 2-gram 表：词元是 2-gram，所以「这」「么」「个」这些单字
     * 几乎永远不会独立成词元；真正会命中、且真正没有检索价值的是「这个」「什么」
     * 「为什么」这类**双字虚词组合**。只放单字表等于停用词过滤形同虚设。
     *
     * 刻意**不**收录任何内容词：「视频」「内容」「主要」这类看似泛化，但在「讲了什么」
     * 场景下仍能区分片段，收进来会直接伤召回。
     */
    private val ZH_STOPWORDS_BIGRAM: Set<String> = setOf(
        "这个", "那个", "这些", "那些", "这样", "那样", "这里", "那里",
        "什么", "怎么", "怎样", "为何", "如何", "哪些", "哪个", "多少",
        "是否", "能否", "可以", "应该", "需要", "一个", "一些", "一下",
        "我们", "你们", "他们", "她们", "它们", "咱们", "自己", "大家",
        "就是", "还是", "也是", "但是", "可是", "因为", "所以", "然后",
        "如果", "虽然", "而且", "并且", "或者", "不过", "已经", "正在",
        "非常", "特别", "其实", "可能", "知道", "告诉", "觉得", "认为",
        "没有", "不是", "不会", "不能", "起来", "出来", "下来", "过来",
        "时候", "现在", "以前", "以后", "之后", "之前", "的话", "一般",
    )

    /** 英文停用词（已小写）。 */
    private val EN_STOPWORDS: Set<String> = setOf(
        "the", "a", "an", "is", "are", "was", "were", "be", "been", "being",
        "of", "to", "in", "for", "on", "at", "it", "its", "this", "that",
        "these", "those", "with", "and", "or", "but", "not", "no", "do",
        "does", "did", "have", "has", "had", "i", "you", "he", "she", "we",
        "they", "them", "his", "her", "their", "our", "my", "me", "as", "by",
        "from", "what", "which", "who", "when", "where", "why", "how", "there",
        "here", "if", "then", "than", "so", "such", "can", "could", "would",
        "should", "will", "shall", "may", "might", "must", "about", "into",
        "over", "after", "before", "up", "down", "out", "just", "also", "very",
    )

    /** 合并后的停用词全集。 */
    val STOPWORDS: Set<String> = ZH_STOPWORDS_UNIGRAM + ZH_STOPWORDS_BIGRAM + EN_STOPWORDS
}
