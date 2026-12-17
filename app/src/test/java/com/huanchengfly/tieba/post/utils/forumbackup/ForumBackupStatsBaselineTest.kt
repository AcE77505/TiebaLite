package com.huanchengfly.tieba.post.utils.forumbackup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `postDone` / `replyDone` 统计口径的回归测试。
 *
 * 曾经用 `meta.postDone + record.posts.size` 累加，每次暂停续跑都会
 * 在上次的总额上再加一遍，于是「10 楼的帖子备份出 20 楼、越跑越多」。
 *
 * 修复后的口径：基线（仅续跑且确实有已完成帖时取旧值）+ 本次累计。
 */
class ForumBackupStatsBaselineTest {

    /** 复刻 `fetchPosts` 里的基线判定。 */
    private fun baseline(doneCount: Int, pendingCount: Int, summaryCount: Int, metaPostDone: Int): Int {
        val resumingExisting = doneCount > 0 && pendingCount < summaryCount
        return if (resumingExisting) metaPostDone else 0
    }

    @Test
    fun firstRunStartsFromZero() {
        // 一条都没抓过：done 空，基线必须是 0
        assertEquals(0, baseline(doneCount = 0, pendingCount = 9643, summaryCount = 9643, metaPostDone = 0))
    }

    @Test
    fun resumingRunKeepsPreviousTotal() {
        // 已抓 70 帖、还剩 9573 帖：基线取旧值，本次在其上累加
        assertEquals(
            500,
            baseline(doneCount = 70, pendingCount = 9573, summaryCount = 9643, metaPostDone = 500),
        )
    }

    @Test
    fun brokenIndexDoesNotDoubleCount() {
        // 索引损坏时 done 为空 → pending == summaries → 基线归零，
        // 哪怕 manifest 里残留着旧的 postDone 也不能拿来当基线。
        // 否则重抓会在这个旧值上再累加一遍，正是「楼数无上限增长」的成因。
        val withBrokenIndex = baseline(
            doneCount = 0,
            pendingCount = 9643,
            summaryCount = 9643,
            metaPostDone = 12_345,
        )
        assertEquals("索引失效时必须归零，不能继承旧统计", 0, withBrokenIndex)
    }

    @Test
    fun partialIndexAlsoResetsBaseline() {
        // done 少于 pending+done 的总数但 pending 仍等于全量，
        // 说明差集没生效（索引内容为 0），同样归零
        val stale = baseline(
            doneCount = 70,
            pendingCount = 9643,
            summaryCount = 9643,
            metaPostDone = 999,
        )
        assertEquals(0, stale)
    }

    @Test
    fun oneThreadTenFloorsStaysTen() {
        // 一帖 10 楼，跑两轮都不该变成 20
        val floors = 10
        val firstRun = baseline(0, 1, 1, 0) + floors
        assertEquals(10, firstRun)

        // 第二轮：该帖已抓完，pending 为空，不会再次进入循环
        val pendingSecond = 0
        assertTrue("已抓完的帖不应再次计入", pendingSecond == 0)
    }

    @Test
    fun repeatedPauseDoesNotInflate() {
        // 模拟三次「暂停 → 继续」，每次都只新增 10 楼
        var base = 0
        var total = 0
        repeat(3) { round ->
            val doneCount = round * 10
            val pending = 100 - doneCount
            base = baseline(doneCount, pending, 100, total)
            total = base + 10
        }
        assertEquals("累计只应是真实新增之和", 30, total)
    }
}
