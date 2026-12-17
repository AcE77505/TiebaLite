package com.huanchengfly.tieba.post.utils.forumbackup

import com.huanchengfly.tieba.post.models.backup.BackupPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 备份阶段决策。
 *
 * ## 这组测试要钉住的，是两个真实发生过的无用功
 *
 * 1. 点「重试这一组」→ 引擎重扫了几万帖的列表
 * 2. 暂停后再重试 → 索引被判定损坏 → 全分片重建（几十 GB 读盘）
 *
 * 两者的共同根因是「靠 phase 反推意图」。这里把意图变成显式输入后，
 * 每个入口的允许行为都由用例固定下来。
 */
class BackupPlannerTest {

    private fun plan(
        intent: BackupIntent,
        phase: BackupPhase = BackupPhase.FETCH_POSTS,
        summaryCount: Int = 100,
        pendingCount: Int = 0,
        failedCount: Int = 0,
        mediaPending: Int = 0,
        listComplete: Boolean? = true,
    ) = BackupPlanner.plan(
        intent, phase, summaryCount, pendingCount, failedCount, mediaPending, listComplete,
    )

    // ──────────────────────── 重试失败帖 ────────────────────────

    @Test
    fun `retry failed never rescans list even when phase is LIST_THREADS`() {
        // 这是用户在真机上遇到的第一个浪费：
        // phase 停在 LIST_THREADS（上次 listOnly 停下时留下的），
        // 用户点「重试这一组」，引擎重跑了整份列表。
        val p = plan(
            intent = BackupIntent.RETRY_FAILED,
            phase = BackupPhase.LIST_THREADS,
            pendingCount = 3,
        )
        assertEquals(ListScanMode.SKIP, p.listScan)
        assertTrue(p.fetchPosts)
    }

    @Test
    fun `retry failed does not allow index rebuild`() {
        // 这是第二个浪费：重试时索引一致性检查失败 → 全分片重建。
        // 重试那几帖根本不需要重建索引。
        assertFalse(plan(BackupIntent.RETRY_FAILED, pendingCount = 3).allowIndexRebuild)
    }

    @Test
    fun `retry failed with no summaries falls back to rescan and says why`() {
        // 摘要丢了就没法定位那些帖——但必须**明说**，不能静默替用户决定
        val p = plan(BackupIntent.RETRY_FAILED, summaryCount = 0, pendingCount = 0)
        assertEquals(ListScanMode.RESTART, p.listScan)
        assertTrue(p.reason.contains("摘要"))
    }

    @Test
    fun `retry failed with nothing pending does no work`() {
        // 清除失败记录没生效时不该空跑一遍再标「完成」
        val p = plan(BackupIntent.RETRY_FAILED, failedCount = 0, pendingCount = 0)
        assertFalse(p.doesAnyWork)
    }

    // ──────────────────────── 通用继续 ────────────────────────

    @Test
    fun `continue skips list when summaries exist and phase moved on`() {
        // 核心原则：列表扫过就别再扫（4 万帖几小时）
        for (phase in listOf(BackupPhase.FETCH_POSTS, BackupPhase.DOWNLOAD_IMAGES, BackupPhase.DONE)) {
            assertEquals(
                "phase=$phase 不应重扫列表",
                ListScanMode.SKIP,
                plan(BackupIntent.CONTINUE, phase = phase).listScan,
            )
        }
    }

    @Test
    fun `continue resumes list when it was mid-scan`() {
        assertEquals(
            ListScanMode.RESUME,
            plan(BackupIntent.CONTINUE, phase = BackupPhase.LIST_THREADS).listScan,
        )
    }

    @Test
    fun `continue rescans list only when summaries are empty`() {
        val p = plan(BackupIntent.CONTINUE, summaryCount = 0)
        assertEquals(ListScanMode.RESTART, p.listScan)
        assertTrue(p.reason.isNotBlank())
    }

    @Test
    fun `completed backup does not rescan list on continue`() {
        // 已完成只代表上一轮跑到尽头，不代表列表要重来
        val p = plan(
            intent = BackupIntent.CONTINUE,
            phase = BackupPhase.DONE,
            pendingCount = 5,
        )
        assertEquals(ListScanMode.SKIP, p.listScan)
        assertTrue(p.fetchPosts)
    }

    @Test
    fun `continue allows index rebuild because it is the general entry`() {
        assertTrue(plan(BackupIntent.CONTINUE).allowIndexRebuild)
    }

    @Test
    fun `continue with nothing pending and no media does no work`() {
        val p = plan(BackupIntent.CONTINUE, pendingCount = 0, mediaPending = 0)
        assertFalse(p.doesAnyWork)
    }

    // ──────────────────────── 重扫列表 ────────────────────────

    @Test
    fun `rescan list always restarts from first page`() {
        val p = plan(BackupIntent.RESCAN_LIST, phase = BackupPhase.FETCH_POSTS)
        assertEquals(ListScanMode.RESTART, p.listScan)
        // 重扫时不必再重建索引：列表阶段还没产出新帖
        assertFalse(p.allowIndexRebuild)
    }

    // ──────────────────────── 列表完整性 ────────────────────────

    @Test
    fun `continue resumes list when list is known incomplete`() {
        // 用户实际遇到的坑：图片下完点继续，只补抓了已有摘要里的正文，
        // 大量从未被收集到的帖子被直接跳过——因为 phase 已推进到正文阶段，
        // 「列表缺帖」这件事没有任何地方记得住。
        val p = plan(
            intent = BackupIntent.CONTINUE,
            phase = BackupPhase.DONE,
            summaryCount = 500,
            listComplete = false,
        )
        assertEquals(ListScanMode.RESUME, p.listScan)
        assertTrue(p.reason.contains("未扫完"))
    }

    @Test
    fun `continue skips list when list confirmed complete`() {
        val p = plan(
            intent = BackupIntent.CONTINUE,
            phase = BackupPhase.DONE,
            summaryCount = 500,
            listComplete = true,
        )
        assertEquals(ListScanMode.SKIP, p.listScan)
    }

    @Test
    fun `legacy backup with unknown list state is resumed once`() {
        // 旧 manifest 没有 listComplete 字段（null）：宁可多扫一次，
        // 也不能默认「已完整」而静默漏帖。
        val p = plan(
            intent = BackupIntent.CONTINUE,
            phase = BackupPhase.DONE,
            summaryCount = 500,
            listComplete = null,
        )
        assertEquals(ListScanMode.RESUME, p.listScan)
    }

    @Test
    fun `retry failed ignores list incompleteness`() {
        // 即使用户撤销过完成状态，点「重试这一组」也不该顺带扫列表
        val p = plan(
            intent = BackupIntent.RETRY_FAILED,
            summaryCount = 500,
            pendingCount = 2,
            listComplete = false,
        )
        assertEquals(ListScanMode.SKIP, p.listScan)
    }

    // ──────────────────────── 增量补扫 ────────────────────────

    @Test
    fun `incremental intent uses incremental mode`() {
        val p = plan(BackupIntent.RESCAN_LIST_INCREMENTAL)
        assertEquals(ListScanMode.INCREMENTAL, p.listScan)
        assertTrue(p.fetchPosts)
    }

    @Test
    fun `incremental and full rescan are distinct modes`() {
        // 两者代价差两个数量级，不能混为一谈
        assertNotEquals(
            plan(BackupIntent.RESCAN_LIST).listScan,
            plan(BackupIntent.RESCAN_LIST_INCREMENTAL).listScan,
        )
    }

    @Test
    fun `incremental does not rebuild index`() {
        assertFalse(plan(BackupIntent.RESCAN_LIST_INCREMENTAL).allowIndexRebuild)
    }

    // ──────────────────────── 索引损坏判定 ────────────────────────

    @Test
    fun `index within one flush window is not broken`() {
        // 索引每 50 条才落一次盘，threadDone 每帖都更新。
        // 运行中差几十条是正常的，判成损坏就等于每次暂停都要重建几十 GB。
        assertEquals(false, BackupPlanner.isIndexBroken(validEntries = 980, threadDone = 1000, readEntries = 980))
        assertEquals(false, BackupPlanner.isIndexBroken(validEntries = 950, threadDone = 1000, readEntries = 950))
    }

    @Test
    fun `index behind by more than a flush window is broken`() {
        assertTrue(BackupPlanner.isIndexBroken(validEntries = 900, threadDone = 1000, readEntries = 900))
    }

    @Test
    fun `zero threadId entries mean real corruption regardless of count`() {
        // SAF 追加写坏的典型形态：长度正确、内容全 0
        assertTrue(BackupPlanner.isIndexBroken(validEntries = 90, threadDone = 100, readEntries = 100))
    }

    @Test
    fun `no threadDone means nothing to compare`() {
        assertEquals(false, BackupPlanner.isIndexBroken(validEntries = 0, threadDone = 0, readEntries = 0))
    }
}
