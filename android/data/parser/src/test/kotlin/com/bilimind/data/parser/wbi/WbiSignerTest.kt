package com.bilimind.data.parser.wbi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [WbiSigner] / [WbiMixinTable] 的纯 JVM 单测。
 *
 * 所有期望值都用 Python 按源码算法的等价实现算过（`urllib.parse.quote_plus(v, safe="")`
 * + 按 key 升序拼接 + 末尾直接拼 mixinKey + `hashlib.md5(...).hexdigest()`），
 * 不是手写或猜的。mixinKey 的期望值由源码里的 64 项重排表直接算出。
 */
class WbiSignerTest {

    /** 真实形态的 imgKey + subKey（各 32 位），拼成 64 位原始 key。 */
    private val rawKey: String =
        "7cd084941338484aae1ad9425b84077c" + "4932caff0ff746eab6f01bf08b70ac45"

    /** 上面 rawKey 经 WbiMixinTable 重排后取前 32 位。 */
    private val mixinKey: String = "ea1db124af3c7062474693fa704f4ff8"

    // -----------------------------------------------------------------------
    // WbiMixinTable.mixinKey
    // -----------------------------------------------------------------------

    @Test
    fun mixinKeyReordersRawKeyPerTableAndTakesFirst32() {
        assertEquals(mixinKey, WbiMixinTable.mixinKey(rawKey))
        assertEquals(32, WbiMixinTable.mixinKey(rawKey)!!.length)
    }

    @Test
    fun mixinKeyLocksEachTableIndexViaAlphabetRawKey() {
        // raw2[i] 唯一：第 i 位分别是 A..Z(0-25)、a..z(26-51)、0..9(52-61)、'-'(62)、'_'(63)。
        // 输出前 32 位 = TABLE[0..31] 对应字符：
        // 46->u, 47->v, 18->S, 2->C, 53->1, 8->I, 23->X, 32->g, 15->P, 50->y, 10->K, 31->f,
        // 58->6, 3->D, 45->t, 35->j, 27->b, 43->r, 5->F, 49->x, 33->h, 9->J, 42->q, 19->T,
        // 29->d, 28->c, 14->O, 39->n, 12->M, 38->m, 41->p, 13->N
        val raw2 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        assertEquals(64, raw2.length)
        assertEquals("uvSC1IXgPyKf6DtjbrFxhJqTdcOnMmpN", WbiMixinTable.mixinKey(raw2))
    }

    @Test
    fun mixinKeyReturnsNullWhenRawShorterThan64() {
        assertNull(WbiMixinTable.mixinKey(rawKey.take(63)))
        assertNull(WbiMixinTable.mixinKey(""))
        assertNotNull(WbiMixinTable.mixinKey(rawKey))
        // 超过 64 位时只取前 64 位参与重排
        assertEquals(mixinKey, WbiMixinTable.mixinKey(rawKey + "extra"))
    }

    @Test
    fun tableConstantsMatchContract() {
        assertEquals(64, WbiMixinTable.RAW_KEY_LENGTH)
        assertEquals(32, WbiMixinTable.MIXIN_KEY_LENGTH)
    }

    // -----------------------------------------------------------------------
    // WbiSigner.sign
    // -----------------------------------------------------------------------

    @Test
    fun signSortsParamsAppendsWtsAndPutsWRidLast() {
        val signed = WbiSigner.sign(
            params = mapOf("foo" to "114", "bar" to "514", "zab" to "1919810"),
            mixinKey = mixinKey,
            timestampSeconds = 1702204169L,
        )
        assertEquals(
            "bar=514&foo=114&wts=1702204169&zab=1919810&w_rid=8f6f2b5b3d485fe1886cec6a0be8c5d4",
            signed.query,
        )
        assertEquals(1702204169L, signed.wts)
        assertEquals("8f6f2b5b3d485fe1886cec6a0be8c5d4", signed.wRid)
        assertTrue(signed.query.endsWith("&w_rid=${signed.wRid}"))
    }

    @Test
    fun signEmptyParamsOnlyHasWtsAndWRid() {
        val signed = WbiSigner.sign(
            params = emptyMap(),
            mixinKey = mixinKey,
            timestampSeconds = 1702204169L,
        )
        assertEquals(
            "wts=1702204169&w_rid=5295f8a00b73f35334f058ac0f8b70da",
            signed.query,
        )
        assertEquals("5295f8a00b73f35334f058ac0f8b70da", signed.wRid)
    }

    @Test
    fun signStripsFilteredCharsFromValuesBeforeSigning() {
        // 值里的 ! ' ( ) * 必须被剔除：a!b'c(d)e*f -> abcdef
        val signed = WbiSigner.sign(
            params = mapOf("foo" to "a!b'c(d)e*f"),
            mixinKey = mixinKey,
            timestampSeconds = 1702204169L,
        )
        assertEquals(
            "foo=abcdef&wts=1702204169&w_rid=e7c5e77b0648f32acd569412123aad92",
            signed.query,
        )
        assertEquals("e7c5e77b0648f32acd569412123aad92", signed.wRid)
    }

    @Test
    fun signEncodesLikePythonQuotePlus() {
        // 空格 -> '+'；& = / 等保留字符 -> %XX 大写；仅 _ . - ~ 与字母数字原样保留
        val signed = WbiSigner.sign(
            params = mapOf(
                "q" to "hello world",
                "next" to "2",
                "spm_id_from" to "333.788",
                "x" to "a&b=c/d",
            ),
            mixinKey = mixinKey,
            timestampSeconds = 1700000000L,
        )
        assertEquals(
            "next=2&q=hello+world&spm_id_from=333.788&wts=1700000000" +
                "&x=a%26b%3Dc%2Fd&w_rid=b639cce132a8e9e0d269be224f00e7c8",
            signed.query,
        )
    }

    @Test
    fun signIgnoresIncomingWRidAndOverridesWts() {
        val signed = WbiSigner.sign(
            params = mapOf("wts" to "999", "foo" to "1", "w_rid" to "deadbeef"),
            mixinKey = mixinKey,
            timestampSeconds = 1702204169L,
        )
        assertEquals(
            "foo=1&wts=1702204169&w_rid=3e6307914658cdfff27631e787472b19",
            signed.query,
        )
        assertEquals(1702204169L, signed.wts)
        assertEquals("3e6307914658cdfff27631e787472b19", signed.wRid)
    }

    @Test
    fun signSortsKeysByAsciiCodeOrder() {
        // 'A'(65) < '_'(95) < 'a'(97) < 'm' < 'wts' < 'z'(122)
        val signed = WbiSigner.sign(
            params = mapOf("z" to "1", "a" to "2", "m" to "3", "A" to "4", "_" to "5"),
            mixinKey = mixinKey,
            timestampSeconds = 1702204169L,
        )
        assertEquals(
            "A=4&_=5&a=2&m=3&wts=1702204169&z=1&w_rid=7f24e5e3602d5ff973a25b986e096dbc",
            signed.query,
        )
    }

    @Test
    fun signKeepsEmptyValueAsEmptyComponent() {
        val signed = WbiSigner.sign(
            params = mapOf("empty" to ""),
            mixinKey = mixinKey,
            timestampSeconds = 1702204169L,
        )
        assertEquals(
            "empty=&wts=1702204169&w_rid=4c4052585469919660b9d9b5f8e35f7b",
            signed.query,
        )
    }

    @Test
    fun signPreservesUnreservedAndPercentEncodesUtf8Uppercase() {
        val signed = WbiSigner.sign(
            params = mapOf(
                "url" to "https://a.b/c?x=1&y=2",
                "t" to "~-._+%中",
            ),
            mixinKey = mixinKey,
            timestampSeconds = 1702204169L,
        )
        assertEquals(
            "t=~-._%2B%25%E4%B8%AD" +
                "&url=https%3A%2F%2Fa.b%2Fc%3Fx%3D1%26y%3D2" +
                "&wts=1702204169&w_rid=528f3b1303752f7e80b2097b684f02f2",
            signed.query,
        )
    }

    @Test
    fun signOnlyUsesFirst32CharsOfMixinKey() {
        val padded = mixinKey + "0123456789abcdef"
        assertEquals(48, padded.length)
        val signed = WbiSigner.sign(
            params = mapOf("foo" to "114", "bar" to "514", "zab" to "1919810"),
            mixinKey = padded,
            timestampSeconds = 1702204169L,
        )
        assertEquals("8f6f2b5b3d485fe1886cec6a0be8c5d4", signed.wRid)
        assertEquals(
            "bar=514&foo=114&wts=1702204169&zab=1919810&w_rid=8f6f2b5b3d485fe1886cec6a0be8c5d4",
            signed.query,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun signRejectsMixinKeyShorterThan32() {
        WbiSigner.sign(
            params = mapOf("a" to "1"),
            mixinKey = "0123456789abcdef0123456789abcde", // 31 位
            timestampSeconds = 1702204169L,
        )
    }

    @Test
    fun buildQueryMatchesSignQuery() {
        val params = mapOf("foo" to "114", "bar" to "514", "zab" to "1919810")
        val signed = WbiSigner.sign(params, mixinKey, 1702204169L)
        val built = WbiSigner.buildQuery(params, mixinKey, 1702204169L)
        assertEquals(signed.query, built)
        assertEquals(
            "bar=514&foo=114&wts=1702204169&zab=1919810&w_rid=8f6f2b5b3d485fe1886cec6a0be8c5d4",
            built,
        )
    }
}
