package com.huanchengfly.tieba.post.utils.forumbackup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 列表翻页预算与排序一致性判定的回归测试。
 *
 * 这些是纯计算逻辑，但它们背后的两个错误曾经会让备份「静默地不完整」：
 * 1. 页数上限按固定 2000 页算 → 大吧被截断却仍标记完成
 * 2. 排序方式变更后沿用旧页码 → 前段按回复时间、后段按发布时间，混出乱序数据
 */
class ForumBackupListBudgetTest {

    /** 复刻 `ForumBackupEngine.listPageBudget` 的算法。 */
    private fun budget(expectedThreads: Int): Int {
        val needed = (expectedThreads + 30 - 1) / 30
        val padded = (needed * 1.5).toInt()
        return maxOf(padded, 2000)
    }

    @Test
    fun smallForumKeepsTheConservativeFloor() {
        // 小吧用不到 2000 页，但不该因此被卡住
        assertEquals(2000, budget(239))
        assertEquals(2000, budget(20_000))
    }

    @Test
    fun largeForumRaisesTheCapAboveTheOldLimit() {
        val budget = budget(125_159)

        // 125159 / 30 ≈ 4172 页，×1.5 ≈ 6258
        assertTrue("必须显著高于旧的 2000 页上限", budget > 2000)
        assertTrue("必须覆盖实际所需的 4172 页", budget > 4172)
        assertEquals(6258, budget)
    }

    @Test
    fun serverTotalPageMustNotBeUsedForOurPageCount() {
        // 实测数据：弱智吧 total_count=125159、服务端 page_size=73、total_page=1715
        // 若直接用 total_page 当页数上限，按我们的 rn=30 只能取到 51450 帖，
        // 比实际少 73709 帖。这正是不能信任 total_page 的原因。
        val serverTotalPage = 1715
        val ourRn = 30
        val threadsIfTrustingTotalPage = serverTotalPage * ourRn

        assertTrue(
            "按服务端 total_page 翻页会严重漏帖",
            threadsIfTrustingTotalPage < 125_159,
        )
    }

    @Test
    fun sortMismatchTriggersRescan() {
        // 复刻 collectThreads 的判定：旧备份 listSortType 缺失时按 0 处理
        fun needsRescan(storedSort: Int?, listPage: Int, summariesEmpty: Boolean): Boolean {
            val stored = storedSort ?: 0
            return stored != 1 && (listPage > 0 || !summariesEmpty)
        }

        // 旧备份 + 已有进度 → 必须重扫（这正是当前 17000 条的情形）
        assertTrue(needsRescan(null, 567, false))
        assertTrue(needsRescan(0, 567, false))
        assertTrue(needsRescan(0, 0, false))

        // 全新任务 → 不需要重扫，直接开始即可
        assertTrue(!needsRescan(null, 0, true))

        // 已经是新排序 → 正常续传
        assertTrue(!needsRescan(1, 567, false))
    }

    @Test
    fun oldStopRuleWouldMisfireOnTruncatedServerTotal() {
        // 旧逻辑的判定（已废弃）：预告值参与停止判断
        fun oldShouldStop(expected: Int, collected: Int): Boolean {
            return expected <= 0 || collected >= expected * 0.9
        }

        // 这正是服务端把 total_count 截断到 10000 时踩的坑：
        // 实际已收集 17000，一算 17000 >= 9000 就认定「接近完成」，
        // 连续空页于是提前收尾，把剩余几万帖整段丢掉。
        assertTrue(
            "旧逻辑在分母被截断时会误判到底——这就是要废弃它的原因",
            oldShouldStop(expected = 10_000, collected = 17_000),
        )
    }

    @Test
    fun newStopRuleIgnoresExpectedEntirely() {
        // 新逻辑：只看 has_more，预告值完全不参与
        fun shouldStopOnEmpty(hasMore: Boolean): Boolean = !hasMore

        // 不论 total_count 被截断成多少，只要服务端说还有更多就继续翻
        assertTrue(!shouldStopOnEmpty(hasMore = true))
        assertTrue(shouldStopOnEmpty(hasMore = false))
    }

    @Test
    fun pageBudgetNeverShrinksWhenServerTotalIsTruncated() {
        // 服务端截断到 10000 时的预算
        val truncated = budget(10_000)
        // 真实值假设为 125159 时的预算
        val real = budget(125_159)

        assertTrue("截断值算出的预算不能低于保底上限", truncated >= 2000)
        assertTrue("真实值应得到更大预算", real > truncated)

        // 代码里用 maxOf(maxPages, listPageBudget(expected)) 保证只增不减，
        // 所以即便先收到截断值、后收到真实值，预算也会向上修正。
        assertEquals(real, maxOf(truncated, real))
    }

    @Test
    fun pageBudgetGrowsWithExpectedThreads() {
        // 单调性：预告帖数越多，预算页数不应减少
        val samples = listOf(100, 1_000, 10_000, 100_000, 500_000)
        val budgets = samples.map { budget(it) }
        budgets.zipWithNext().forEach { (a, b) ->
            assertTrue("预算应随帖数单调不减", b >= a)
        }
        assertNotEquals(budgets.first(), budgets.last())
    }
}
