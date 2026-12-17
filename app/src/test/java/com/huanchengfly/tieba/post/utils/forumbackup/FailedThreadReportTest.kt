package com.huanchengfly.tieba.post.utils.forumbackup

import com.huanchengfly.tieba.post.models.backup.FailedThreadInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 失败帖的合并、分组与剔除。
 *
 * 这几条直接决定「备份窗口里列出的清单是否可信」：
 * - 偶发失败**不该**在清单里（那会让用户面对一堆本可自动恢复的帖）
 * - 同一帖重复失败**不该**出现多行
 * - 续跑时**必须**真的跳过已记录的帖，否则每轮都撞在同一批上
 */
class FailedThreadReportTest {

    private fun info(
        id: Long,
        title: String = "t$id",
        reason: String = "timeout",
        at: Long = 0,
        attempts: Int = 1,
    ) = FailedThreadInfo(
        threadId = id,
        title = title,
        reason = reason,
        failedAt = at,
        attempts = attempts,
    )

    @Test
    fun `first failure is recorded as is`() {
        val result = FailedThreadReport.merge(emptyList(), info(1))
        assertEquals(1, result.size)
        assertEquals(1, result[0].attempts)
    }

    @Test
    fun `same thread merges into one row with attempts accumulated`() {
        var list = FailedThreadReport.merge(emptyList(), info(1, at = 100))
        list = FailedThreadReport.merge(list, info(1, at = 200))
        list = FailedThreadReport.merge(list, info(1, at = 300))
        assertEquals(1, list.size)
        assertEquals(3, list[0].attempts)
        // 保留最近一次的时间，用户关心的是「最近一次失败在何时」
        assertEquals(300, list[0].failedAt)
    }

    @Test
    fun `latest reason wins because it is what user needs to see`() {
        var list = FailedThreadReport.merge(emptyList(), info(1, reason = "timeout"))
        list = FailedThreadReport.merge(list, info(1, reason = "请求被风控拦截"))
        assertEquals("请求被风控拦截", list[0].reason)
    }

    @Test
    fun `blank incoming title does not erase existing title`() {
        var list = FailedThreadReport.merge(emptyList(), info(1, title = "原标题"))
        list = FailedThreadReport.merge(list, info(1, title = ""))
        assertEquals("原标题", list[0].title)
    }

    @Test
    fun `groupByReason puts the biggest group first`() {
        val items = listOf(
            info(1, reason = "timeout"),
            info(2, reason = "风控"),
            info(3, reason = "风控"),
            info(4, reason = "风控"),
            info(5, reason = ""),
        )
        val groups = FailedThreadReport.groupByReason(items)
        assertEquals(3, groups.size)
        assertEquals("风控", groups[0].reason)
        assertEquals(3, groups[0].items.size)
        // 空原因归一成「未知错误」，不能变成一个空标题的分组
        assertTrue(groups.any { it.reason == FailedThreadReport.UNKNOWN_REASON })
    }

    @Test
    fun `group items are sorted by most recent failure`() {
        val items = listOf(
            info(1, reason = "timeout", at = 100),
            info(2, reason = "timeout", at = 300),
            info(3, reason = "timeout", at = 200),
        )
        val group = FailedThreadReport.groupByReason(items).single()
        assertEquals(listOf(2L, 3L, 1L), group.items.map { it.threadId })
    }

    @Test
    fun `reason is truncated so manifest does not swallow an error page`() {
        val long = "x".repeat(FailedThreadReport.MAX_REASON_LEN * 3)
        val normalized = FailedThreadReport.normalizeReason(long)
        assertEquals(FailedThreadReport.MAX_REASON_LEN, normalized.length)
    }

    @Test
    fun `excludeSkipped removes previously failed threads from pending`() {
        val pending = listOf(
            summary(1), summary(2), summary(3),
        )
        val kept = FailedThreadReport.excludeSkipped(pending, listOf(info(2)))
        assertEquals(listOf(1L, 3L), kept.map { it.threadId })
    }

    @Test
    fun `excludeSkipped tolerates null and empty`() {
        val pending = listOf(summary(1), summary(2))
        assertEquals(pending, FailedThreadReport.excludeSkipped(pending, null))
        assertEquals(pending, FailedThreadReport.excludeSkipped(pending, emptyList()))
    }

    @Test
    fun `rule-filtered skips are a different concept from failures`() {
        // 手动跳过要进清单（用户之后可能想补），但原因固定，便于单独成组
        val manual = FailedThreadReport.normalizeReason(FailedThreadReport.REASON_MANUAL_SKIP)
        assertEquals("手动跳过", manual)
        // 「水经验」「楼层过多」不在这里出现——这是本组件只接收失败帖的前提
        val groups = FailedThreadReport.groupByReason(listOf(info(1, reason = manual)))
        assertEquals("手动跳过", groups.single().reason)
    }

    private fun summary(id: Long) = com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary(
        threadId = id,
        title = "t$id",
        authorId = 0,
        authorName = "",
        authorPortrait = "",
        replyNum = 0,
        viewNum = 0,
        createTime = 0,
        lastReplyTime = 0,
        isGood = false,
        isTop = false,
        shardIndex = -1,
        offset = -1,
        length = 0,
    )
}
