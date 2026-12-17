package com.huanchengfly.tieba.post.utils.forumbackup

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「跳过超长楼层帖」过滤的回归测试。
 *
 * 两个阶段判据不同：
 * - 扫描期只有 `replyNum`（回复数，不含楼主层）→ 估值
 * - 正文期有 `page.total_num`（楼层总数）→ 权威
 *
 * 关键约束：**宁可不跳也不能误杀**。服务端没给数时一律不跳。
 */
class FloorLimitFilterTest {

    private val max = 500

    // ── 扫描期：按回复数预估 ────────────────────────────────────────────

    @Test
    fun replyNumBelowLimitIsKept() {
        assertFalse(FloorLimitFilter.exceedsByReplyNum(0, max, enabled = true))
        assertFalse(FloorLimitFilter.exceedsByReplyNum(100, max, enabled = true))
        assertFalse(FloorLimitFilter.exceedsByReplyNum(499, max, enabled = true))
    }

    @Test
    fun replyNumAtBoundaryIsKept() {
        // replyNum 不含楼主层，所以 500 条回复 ≈ 501 层。
        // 边界取「回复 499 层 + 1 = 500 层」仍不超过 500，应保留。
        assertFalse(FloorLimitFilter.exceedsByReplyNum(499, max, enabled = true))
        // 回复 500 → 501 层 > 500，应跳过
        assertTrue(FloorLimitFilter.exceedsByReplyNum(500, max, enabled = true))
    }

    @Test
    fun replyNumAboveLimitIsSkipped() {
        assertTrue(FloorLimitFilter.exceedsByReplyNum(501, max, enabled = true))
        assertTrue(FloorLimitFilter.exceedsByReplyNum(10_000, max, enabled = true))
    }

    // ── 正文期：按楼层总数判定 ─────────────────────────────────────────

    @Test
    fun totalFloorsAboveLimitIsSkipped() {
        assertTrue(FloorLimitFilter.exceedsByTotalFloors(501, max, enabled = true))
        assertTrue(FloorLimitFilter.exceedsByTotalFloors(50_000, max, enabled = true))
    }

    @Test
    fun totalFloorsAtOrBelowLimitIsKept() {
        assertFalse(FloorLimitFilter.exceedsByTotalFloors(500, max, enabled = true))
        assertFalse(FloorLimitFilter.exceedsByTotalFloors(10, max, enabled = true))
    }

    @Test
    fun unknownTotalIsNeverSkipped() {
        // 服务端没给 total_num（为 0）时不能跳过——宁可多抓也不能误杀
        assertFalse(FloorLimitFilter.exceedsByTotalFloors(0, max, enabled = true))
        assertFalse(FloorLimitFilter.exceedsByTotalFloors(-1, max, enabled = true))
    }

    // ── 开关与阈值 ─────────────────────────────────────────────────────

    @Test
    fun disabledMeansNeverSkip() {
        assertFalse(FloorLimitFilter.exceedsByReplyNum(99_999, max, enabled = false))
        assertFalse(FloorLimitFilter.exceedsByTotalFloors(99_999, max, enabled = false))
    }

    @Test
    fun nonPositiveLimitMeansUnlimited() {
        // maxFloors <= 0 视为不限制
        assertFalse(FloorLimitFilter.exceedsByTotalFloors(99_999, 0, enabled = true))
        assertFalse(FloorLimitFilter.exceedsByTotalFloors(99_999, -1, enabled = true))
        assertFalse(FloorLimitFilter.exceedsByReplyNum(99_999, 0, enabled = true))
    }

    @Test
    fun customLimitWorks() {
        // 把上限调到 50：60 楼的帖子应跳过，40 楼的保留
        assertTrue(FloorLimitFilter.exceedsByTotalFloors(60, 50, enabled = true))
        assertFalse(FloorLimitFilter.exceedsByTotalFloors(40, 50, enabled = true))
    }

    @Test
    fun defaultThresholdIs500() {
        assertTrue(FloorLimitFilter.DEFAULT_MAX_FLOORS == 500)
    }
}
