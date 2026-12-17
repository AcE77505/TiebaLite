package com.huanchengfly.tieba.post.utils.forumbackup.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

/**
 * 分片格式与断点续传边界的回归测试。
 *
 * 重点覆盖「崩溃/强杀后分片尾部残留半条记录」这一场景：
 * 续传时必须能识别出残片，否则新数据会追加在残片之后，
 * 逐条扫描到残片就中断，后面的记录全部读不到。
 */
class ShardFormatTest {

    private fun payload(text: String) = text.toByteArray(Charsets.UTF_8)

    @Test
    fun frameRoundTrips() {
        val original = payload("hello 贴吧")
        val framed = ShardFormat.frame(original)

        assertEquals(ShardFormat.HEADER_SIZE + original.size, framed.size)
        assertContentEquals(original, ShardFormat.unframe(framed))
    }

    @Test
    fun unframeRejectsCorruptedPayload() {
        val framed = ShardFormat.frame(payload("hello"))
        framed[framed.size - 1] = (framed[framed.size - 1] + 1).toByte()

        assertNull("CRC 不匹配必须拒绝", ShardFormat.unframe(framed))
    }

    @Test
    fun completeBytesCountsAllIntactRecords() {
        val a = ShardFormat.frame(payload("aaa"))
        val b = ShardFormat.frame(payload("bbbb"))
        val c = ShardFormat.frame(payload("cc"))

        val total = a + b + c
        assertEquals(
            total.size.toLong(),
            ShardFormat.completeBytes(ByteArrayInputStream(total)),
        )
    }

    @Test
    fun completeBytesStopsBeforePartialTail() {
        val complete = ShardFormat.frame(payload("aaa")) + ShardFormat.frame(payload("bbb"))
        // 模拟强杀：第三条只写进去一半（头部齐全、payload 截断）
        val partial = ShardFormat.frame(payload("this record was cut off mid-write"))
        val truncated = complete + partial.copyOf(ShardFormat.HEADER_SIZE + 5)

        assertEquals(
            "只能算到最后一个完整记录的末尾",
            complete.size.toLong(),
            ShardFormat.completeBytes(ByteArrayInputStream(truncated)),
        )
    }

    @Test
    fun completeBytesStopsOnGarbageHeader() {
        val complete = ShardFormat.frame(payload("aaa"))
        // 尾部是无关的垃圾字节（例如被别的写入串进来）
        val garbage = ByteArray(ShardFormat.HEADER_SIZE) { 0x7F }
        val file = complete + garbage

        assertEquals(
            complete.size.toLong(),
            ShardFormat.completeBytes(ByteArrayInputStream(file)),
        )
    }

    @Test
    fun completeBytesTreatsEmptyFileAsZero() {
        assertEquals(0L, ShardFormat.completeBytes(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    fun shardFileNameRoundTripsThroughParse() {
        assertEquals("data-00000007.bin", ShardFormat.shardFileName(7))
        assertEquals(7, ShardFormat.parseShardIndex("data-00000007.bin"))
        assertNull(ShardFormat.parseShardIndex("index.bin"))
        assertNull(ShardFormat.parseShardIndex("threads.bin"))
        assertNotNull(ShardFormat.parseShardIndex("data-00000000.bin"))
    }

    private fun assertContentEquals(expected: ByteArray, actual: ByteArray?) {
        assertNotNull("解析结果不应为 null", actual)
        assertEquals(expected.toList(), actual!!.toList())
    }
}
