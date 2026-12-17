package com.huanchengfly.tieba.post.utils.forumbackup

import okio.ByteString.Companion.decodeBase64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 失败请求导出时的脱敏。
 *
 * 这是安全边界：导出物是给人看的、可能被转发的文件，一旦漏了凭证
 * （BDUSS 等于账号登录态）就等于把账号送出去。所以这里全部按
 * 「绝对不能出现明文」来断言。
 */
class FailureCaptureRedactionTest {

    private val bduss = "abcdef0123456789abcdef0123456789"
    private val stoken = "st0ken-9f8e7d6c5b4a3210"
    private val tbs = "tbs1234567890abcdef"
    private val secrets = listOf(bduss, stoken, tbs)

    // ──────────────────────────── header / URL ────────────────────────────

    @Test
    fun `cookie header is fully redacted but keeps length`() {
        val cookie = "BDUSS=$bduss; STOKEN=$stoken"
        val out = FailureCapture.sanitizeHeaderValue("Cookie", cookie)
        assertFalse(out.contains(bduss))
        assertFalse(out.contains(stoken))
        assertTrue(out.contains("len=${cookie.length}"))
    }

    @Test
    fun `header name matching ignores case and separators`() {
        // X-Client-User-Token / x_client_user_token 都必须命中
        for (name in listOf("X-Client-User-Token", "x_client_user_token", "xclientusertoken")) {
            val out = FailureCapture.sanitizeHeaderValue(name, "secret-value")
            assertEquals("<redacted len=12>", out)
        }
    }

    @Test
    fun `tracking header keeps its value`() {
        val out = FailureCapture.sanitizeHeaderValue("User-Agent", "bdtb for Android 12.52.1.0")
        assertEquals("bdtb for Android 12.52.1.0", out)
    }

    @Test
    fun `credentials smuggled into an unrelated header are still caught`() {
        // 有些实现会把 Cookie 塞进自定义 header，不能只看名字
        val out = FailureCapture.sanitizeHeaderValue("X-Debug", "prefix BDUSS=$bduss")
        assertFalse(out.contains(bduss))
    }

    @Test
    fun `sensitive query params are redacted and others survive`() {
        val url = "https://tiebac.baidu.com/c/f/pb/page?cmd=302001&tbs=$tbs&sign=deadbeef&pn=1"
        val out = FailureCapture.sanitizeUrl(url)
        assertFalse(out.contains(tbs))
        assertFalse(out.contains("deadbeef"))
        // 无关键要保留，否则就看不出请求的是哪个接口
        assertTrue(out.contains("cmd=302001"))
        assertTrue(out.contains("pn=1"))
    }

    @Test
    fun `url without query is untouched`() {
        val url = "https://tiebac.baidu.com/c/f/pb/page"
        assertEquals(url, FailureCapture.sanitizeUrl(url))
    }

    // ──────────────────────────── 字节级 ──────────────────────────────────

    @Test
    fun `secret bytes are replaced with same-length stars`() {
        val payload = "xx$bduss yy$stoken".toByteArray()
        val out = FailureCapture.redactBytes(payload, secrets)
        // 长度必须完全不变，否则 protobuf 的长度前缀会错位
        assertEquals(payload.size, out.size)
        val text = String(out)
        assertFalse(text.contains(bduss))
        assertFalse(text.contains(stoken))
        assertTrue(text.contains("xx"))
        assertTrue(text.contains(" yy"))
    }

    @Test
    fun `redaction handles repeated occurrences`() {
        val payload = "$bduss|middle|$bduss".toByteArray()
        val out = String(FailureCapture.redactBytes(payload, secrets))
        assertFalse(out.contains(bduss))
        assertTrue(out.contains("|middle|"))
    }

    @Test
    fun `short secrets are not substituted to avoid mangling normal text`() {
        // 一个 1 字符的 tbs 会把整段文本打成星号，所以设了长度门槛
        val payload = "a normal sentence".toByteArray()
        val out = FailureCapture.redactBytes(payload, listOf("a", ""))
        assertEquals("a normal sentence", String(out))
    }

    @Test
    fun `empty secret list is a no-op`() {
        val payload = "anything".toByteArray()
        assertEquals("anything", String(FailureCapture.redactBytes(payload, emptyList())))
    }

    // ──────────────────────────── multipart ───────────────────────────────

    @Test
    fun `multipart with embedded credential part is parsed and redacted`() {
        val boundary = "----boundary"
        val body = buildString {
            append("--$boundary\r\n")
            append("Content-Disposition: form-data; name=\"STOKEN\"\r\n\r\n")
            append(stoken)
            append("\r\n--$boundary\r\n")
            append("Content-Disposition: form-data; name=\"data\"; filename=\"file\"\r\n")
            append("Content-Type: application/octet-stream\r\n\r\n")
            append("proto:$bduss")
            append("\r\n--$boundary--\r\n")
        }.toByteArray(Charsets.ISO_8859_1)

        val parts = FailureCapture.parseMultipart("multipart/form-data; boundary=$boundary", body, secrets)
        assertEquals(2, parts!!.size)

        val stokenPart = parts.first { it.name == "STOKEN" }
        assertFalse(stokenPart.value.contains(stoken))
        assertTrue(stokenPart.value.startsWith("<redacted"))

        // protobuf part 走 base64，且里面同样不能出现凭证
        val dataPart = parts.first { it.name == "data" }
        val decoded = dataPart.value.decodeBase64()!!.utf8()
        assertTrue(decoded.contains("proto:"))
        assertFalse(decoded.contains(bduss))
    }

    @Test
    fun `multipart without boundary returns null so caller falls back to raw`() {
        val body = "not multipart".toByteArray()
        assertEquals(null, FailureCapture.parseMultipart("text/plain", body, secrets))
    }

    @Test
    fun `multipart parsing does not crash on truncated body`() {
        val boundary = "----b"
        val body = "--$boundary\r\nContent-Disposition: form-data; name=\"x\"\r\n\r\nvalue".toByteArray()
        // 没有结束标记：允许解析失败返回 null，但绝不能抛异常
        FailureCapture.parseMultipart("multipart/form-data; boundary=$boundary", body, secrets)
    }
}
