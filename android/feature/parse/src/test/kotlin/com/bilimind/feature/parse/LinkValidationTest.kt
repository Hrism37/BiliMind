package com.bilimind.feature.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [validateLinkInput] 的单测。
 *
 * 这个函数是「本地先判」的唯一一道闸，判太严会误伤合法输入（用户看到莫名其妙的错误），
 * 判太松只是多一次必然失败的联网（有网络错误兜底）。所以每条断言都在钉住这个取舍的方向。
 */
class LinkValidationTest {

    @Test
    fun `空串被拦下`() {
        assertNotNull(validateLinkInput(""))
    }

    @Test
    fun `纯空格被拦下`() {
        // 用户从别处复制常常只带过来空白字符，必须先 trim 再判。
        assertNotNull(validateLinkInput("   "))
        assertNotNull(validateLinkInput("\n\t  \n"))
    }

    @Test
    fun `纯中文句子被拦下`() {
        // 这是最常见的误输入：把标题或弹幕粘进了输入框。
        assertNotNull(validateLinkInput("帮我看看这个视频讲了什么"))
        assertNotNull(validateLinkInput("今天的直播回放在哪里"))
    }

    @Test
    fun `单个字符被拦下`() {
        assertNotNull(validateLinkInput("a"))
    }

    @Test
    fun `标准 BV 号放行`() {
        assertNull(validateLinkInput("BV1xx411c7mD"))
    }

    @Test
    fun `小写 BV 号同样放行`() {
        // B站分享出来的链接大小写不定，本地不该做大小写敏感的格式判断。
        assertNull(validateLinkInput("bv1xx411c7md"))
    }

    @Test
    fun `av 号放行`() {
        assertNull(validateLinkInput("av12345"))
    }

    @Test
    fun `av 开头但后面不是数字的单词被拦下`() {
        // 防止 "avalon" / "avatar" 这类英文单词被误当成 AV 号。
        assertNotNull(validateLinkInput("avalon"))
        assertNotNull(validateLinkInput("avatar 头像"))
    }

    @Test
    fun `带分 P 参数的完整链接放行`() {
        assertNull(validateLinkInput("https://www.bilibili.com/video/BV1xx411c7mD?p=2"))
    }

    @Test
    fun `b23 短链放行`() {
        assertNull(validateLinkInput("b23.tv/xxxx"))
        assertNull(validateLinkInput("https://b23.tv/abcd123"))
    }

    @Test
    fun `share 链接带 query 放行`() {
        assertNull(
            validateLinkInput(
                "https://www.bilibili.com/video/BV1xx411c7mD?share_source=copy_web&vd_source=abc",
            ),
        )
    }

    @Test
    fun `分享文案里带 BV 号放行`() {
        val share = "【标题】 https://www.bilibili.com/video/BV1xx411c7mD 来看看"
        assertNull(validateLinkInput(share))
    }

    @Test
    fun `分享文案里只有 BV 号没有域名也放行`() {
        assertNull(validateLinkInput("快去看 BV1xx411c7mD 这个"))
    }

    @Test
    fun `分享文案里带域名但链接不完整也放行`() {
        // 短链常被 IM 截断，本地无法判断完整性，交给解析层展开。
        assertNull(validateLinkInput("来自 bilibili.com 的一个视频"))
        assertNull(validateLinkInput("分享自 b23.tv"))
    }

    @Test
    fun `首尾空白被忽略`() {
        assertNull(validateLinkInput("  BV1xx411c7mD  "))
        assertNull(validateLinkInput("\nhttps://www.bilibili.com/video/BV1xx411c7mD\n"))
    }

    @Test
    fun `中文句子里碰巧有 BV 形状字符串放行`() {
        // 刻意宽松：宁可多发一次请求，也不要让真实用户被本地校验挡住。
        assertNull(validateLinkInput("这个 BV1xx411c7mD 是什么"))
    }

    @Test
    fun `报错文案是给用户看的中文短句`() {
        // 取到非空值再断言：assertNotNull 不会对变量做智能转换，
        // 直接 message.xxx 会因为 String? 而编译失败。
        val message: String = validateLinkInput("") ?: ""
        assertEquals(false, message.isBlank())
        // 文案会直接显示在输入框下方，不能混进异常类名之类的技术信息。
        assertEquals(false, message.contains("Exception"))
        assertEquals(false, message.contains("null"))
    }
}
