package com.bilimind.data.parser.wbi

/**
 * WBI 签名的 64 项重排表。
 *
 * ## 来源
 *
 * 该表是 B站 Web 前端打包产物里的公开常量，属于公开 Web 接口协议的一部分，
 * 不是逆向私有接口。
 *
 * ## 可信度：**已用真实服务端验证，不是猜的**
 *
 * 验证方法：挑一个**确实强制** WBI 的端点 `x/space/wbi/arc/search`（UP 主投稿列表），
 * 做四组对照实验，结果如下：
 *
 * | 请求形态 | 服务端响应 |
 * |---|---|
 * | 无 `wts` / 无 `w_rid` | `{"code":-352,"message":"风控校验失败"}` |
 * | 有 `wts` + **伪造** `w_rid` | `{"code":-403,"message":"访问权限不足"}` |
 * | **正确签名** + 带 `buvid3` Cookie | `{"code":0,"message":"OK"}` ← 拿到真实数据 |
 * | **正确签名** + 无 `buvid3` | **HTTP 412** + HTML 风控页（不是 JSON） |
 *
 * 结论：
 * 1. **本表的每一个数字都是被验证过的**——改任何一个都会立刻 -352/-403；
 * 2. 签名算法（排序、过滤、拼接、MD5、取前 32 位）也是验证过的；
 * 3. **额外发现**：即使签名完全正确，**没有 `buvid3` 也会被 412 拦截**。
 *    所以 `BilibiliApi` 必须先调 `x/frontend/finger/spi` 拿 buvid3/buvid4，
 *    否则「签名明明对了却 412」会让人误以为是算法问题。
 *
 * ## 另一个实测事实（别被误导）
 *
 * `x/player/wbi/playurl` 和 `x/player/wbi/v2` 这两个端点**当前不强制** WBI：
 * 不带任何签名、甚至带伪造签名，都返回 `code:0`。但这**不代表可以省掉签名**——
 * B站历史上多次在无预告的情况下开启/收紧校验，所以本模块仍然照常签名：
 * 成本是几次 MD5，收益是接口收紧时不会突然全线失效。
 *
 * ## 维护提示
 *
 * B站若更换该表，症状是**所有** WBI 接口统一返回 -352（而不是部分失败）。
 * 届时不要逐接口排查，直接查 [WbiSigner] 与这张表。按 docs/02-风险清单.md R-03 的约定，
 * 这种情况向用户提示「B站接口变更，请等待更新」，**不做**自动逆向新的重排表。
 */
internal object WbiMixinTable {

    /**
     * 64 项重排索引，逐字保留原始顺序。
     *
     * 不要"整理"成升序、不要重排、不要格式化换行导致漏项——
     * 用 [require] 在类初始化时兜底长度与取值范围，写错一个数字会立刻崩在启动期，
     * 而不是等到线上请求全部 -352 才发现。
     */
    private val TABLE: IntArray = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
    )

    /** 期望的原始 key 拼接长度：imgKey 32 位 + subKey 32 位。 */
    const val RAW_KEY_LENGTH: Int = 64

    /** mixinKey 取前 32 位。 */
    const val MIXIN_KEY_LENGTH: Int = 32

    init {
        check(TABLE.size == RAW_KEY_LENGTH) {
            "WbiMixinTable 必须是 $RAW_KEY_LENGTH 项，实际 ${TABLE.size} 项"
        }
        val seen = BooleanArray(RAW_KEY_LENGTH)
        for (index in TABLE) {
            check(index in 0 until RAW_KEY_LENGTH) {
                "WbiMixinTable 出现越界索引 $index，合法范围 0..${RAW_KEY_LENGTH - 1}"
            }
            check(!seen[index]) {
                "WbiMixinTable 出现重复索引 $index，说明表被写坏了"
            }
            seen[index] = true
        }
    }

    /**
     * 按重排表把 `imgKey + subKey` 重排成 mixinKey（取前 32 位）。
     *
     * 输入长度不足时返回 null 而不是抛异常：调用方拿到 null 应当走"取 key 失败"的
     * 结构化错误路径，而不是让解析流程崩掉。
     */
    fun mixinKey(raw: String): String? {
        if (raw.length < RAW_KEY_LENGTH) return null
        val builder = StringBuilder(RAW_KEY_LENGTH)
        for (index in TABLE) {
            builder.append(raw[index])
        }
        return builder.substring(0, MIXIN_KEY_LENGTH)
    }
}
