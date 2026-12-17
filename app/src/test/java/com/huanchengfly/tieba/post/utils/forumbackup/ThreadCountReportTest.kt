package com.huanchengfly.tieba.post.utils.forumbackup

import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.models.backup.ListStopReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 帖子数的三口径对照。
 *
 * 关注点是「**最终会收集到多少**」，不是「此刻已收多少」：
 * 后者在扫描中一直涨，没有参考价值。
 *
 * 素材来自实测：
 * - 弱智吧：`thread_num` 与 `total_count` 都是 125159，未截断
 * - 某超大吧：`total_count` 封顶 10000，实际能扫到 17000+
 * - 审核帖：声称 30 楼只放行 15 楼
 */
class ThreadCountReportTest {

    private fun report(
        forumThreadNum: Int = 0,
        pageTotalCount: Int = 0,
        collected: Int = 0,
        listComplete: Boolean? = true,
    ) = ThreadCountReport(forumThreadNum, pageTotalCount, collected, listComplete)

    @Test
    fun `serverMax takes the larger field`() {
        assertEquals(125159, report(forumThreadNum = 125159, pageTotalCount = 10000).serverMax)
        assertEquals(125159, report(forumThreadNum = 10000, pageTotalCount = 125159).serverMax)
    }

    @Test
    fun `no server value means zero max`() {
        assertEquals(0, report().serverMax)
    }

    // ──────────────────────── 最终数量：已扫完 ────────────────────────

    @Test
    fun `when list complete the final count is exactly what was collected`() {
        // 扫完了就没有「还会更多」的可能，区间塌缩成单点
        val r = report(forumThreadNum = 1000, pageTotalCount = 1000, collected = 880)
        assertTrue(r.isFinalKnown)
        assertEquals(880, r.finalAtLeast)
        assertEquals(880, r.finalAtMost)
    }

    @Test
    fun `collected exceeds capped total_count`() {
        // 实测场景：total_count 封顶 10000，实际扫到 17000+
        val r = report(forumThreadNum = 10000, pageTotalCount = 10000, collected = 17000)
        assertTrue(r.serverUnderReported)
        assertFalse(r.serverOverReported)
        assertEquals(17000, r.finalAtLeast)
    }

    @Test
    fun `completed but far below claim means hidden or unreachable`() {
        // 审核帖场景：声称 30，实际 15
        val r = report(forumThreadNum = 30, pageTotalCount = 30, collected = 15)
        assertTrue(r.serverOverReported)
        assertEquals(15, r.finalAtLeast)
    }

    @Test
    fun `slight shortfall within ten percent is not flagged`() {
        // 服务端统计本就含广告/直播帖，差几个不该报异常
        val r = report(forumThreadNum = 1000, pageTotalCount = 1000, collected = 950)
        assertFalse(r.serverOverReported)
        assertFalse(r.serverUnderReported)
    }

    // ──────────────────────── 最终数量：未扫完 ────────────────────────

    @Test
    fun `while scanning the final count is unknown so a range is given`() {
        // 关键区别：扫描到 300 帖不代表最终只会有 300 帖
        val r = report(
            forumThreadNum = 1000, pageTotalCount = 1000,
            collected = 300, listComplete = false,
        )
        assertFalse(r.isFinalKnown)
        assertEquals(300, r.finalAtLeast)
        assertEquals(1000, r.finalAtMost)
    }

    @Test
    fun `pending range lower bound grows but upper bound follows collection when it exceeds claim`() {
        // 服务端声称 100，已收集 150（截断场景）→ 上界至少是 150
        val r = report(
            forumThreadNum = 100, pageTotalCount = 100,
            collected = 150, listComplete = false,
        )
        assertEquals(150, r.finalAtLeast)
        assertEquals(150, r.finalAtMost)
    }

    @Test
    fun `legacy backup with unknown list state is treated as pending`() {
        // listComplete = null（旧 manifest）不能当成「已扫完」而给出确定的最终值
        val r = report(
            forumThreadNum = 500, pageTotalCount = 500,
            collected = 400, listComplete = null,
        )
        assertFalse(r.isFinalKnown)
        assertEquals(400, r.finalAtLeast)
        assertEquals(500, r.finalAtMost)
    }

    @Test
    fun `over reporting is never claimed while still scanning`() {
        // 扫描中数量当然少于声称值，此时下「服务端多报」的结论是错的
        val r = report(
            forumThreadNum = 10000, pageTotalCount = 10000,
            collected = 100, listComplete = false,
        )
        assertFalse(r.serverOverReported)
    }

    @Test
    fun `missing server fields do not produce false alarms`() {
        val r = report(collected = 42, listComplete = true)
        assertFalse(r.serverOverReported)
        assertFalse(r.serverUnderReported)
        assertEquals(42, r.finalAtLeast)
    }

    // ──────────────────────── 终止原因 ────────────────────────

    @Test
    fun `normal completion has no reason to show`() {
        // 正常扫完不需要解释，否则界面上全是噪音
        assertEquals(null, ThreadCountCalculator.describeStopReason(null))
        assertEquals(null, ThreadCountCalculator.describeStopReason(ListStopReason.COMPLETED))
    }

    @Test
    fun `every abnormal reason produces a distinct message`() {
        val reasons = listOf(
            ListStopReason.EMPTY_STREAK,
            ListStopReason.PAGE_BUDGET_EXHAUSTED,
            ListStopReason.PAGES_FAILED,
            ListStopReason.INCREMENTAL_CAUGHT_UP,
            ListStopReason.INTERRUPTED,
        )
        val messages = reasons.map {
            ThreadCountCalculator.describeStopReason(it, failedPageCount = 3)
        }
        assertTrue(messages.all { !it.isNullOrBlank() })
        // 五种原因必须区分得开，不能都退化成同一句话
        assertEquals(reasons.size, messages.toSet().size)
    }

    @Test
    fun `failed pages reason includes the count`() {
        val msg = ThreadCountCalculator.describeStopReason(
            ListStopReason.PAGES_FAILED, failedPageCount = 7,
        )!!
        assertTrue(msg.contains("7"))
    }

    @Test
    fun `failed pages reason works without a count`() {
        val msg = ThreadCountCalculator.describeStopReason(ListStopReason.PAGES_FAILED)!!
        assertTrue(msg.isNotBlank())
        assertFalse(msg.contains("0"))
    }

    @Test
    fun `calculator reads all four fields from meta`() {
        val meta = BackupMeta(
            forumThreadNum = 800,
            expectedThreads = 1000,
            threadTotal = 700,
            listComplete = false,
        )
        val r = ThreadCountCalculator.report(meta)
        assertEquals(800, r.forumThreadNum)
        assertEquals(1000, r.pageTotalCount)
        assertEquals(700, r.collected)
        assertFalse(r.isFinalKnown)
        assertEquals(1000, r.finalAtMost)
    }
}
