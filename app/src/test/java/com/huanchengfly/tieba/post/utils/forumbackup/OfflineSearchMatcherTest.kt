package com.huanchengfly.tieba.post.utils.forumbackup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 离线搜索的匹配逻辑。
 *
 * 用子串包含（LIKE 语义）：FTS5 + unicode61 对中文不可靠，
 * 参考实现 AmberPost 也退回 LIKE。
 */
class OfflineSearchMatcherTest {

    // ──────────────────────── 匹配 ────────────────────────

    @Test
    fun `substring match within chinese text`() {
        assertTrue(OfflineSearchMatcher.matches("杯子用完怎么洗啊", "怎么洗"))
        assertTrue(OfflineSearchMatcher.matches("杯子用完怎么洗啊", "杯子"))
        assertTrue(OfflineSearchMatcher.matches("杯子用完怎么洗啊", "洗啊"))
    }

    @Test
    fun `match is case insensitive for latin`() {
        assertTrue(OfflineSearchMatcher.matches("iPhone 15 Pro", "iphone"))
        assertTrue(OfflineSearchMatcher.matches("hello world", "WORLD"))
    }

    @Test
    fun `no match returns false`() {
        assertFalse(OfflineSearchMatcher.matches("杯子用完怎么洗啊", "手机"))
    }

    @Test
    fun `empty keyword never matches`() {
        // 空关键词若判真，会在正文阶段把每一帖都收进来
        assertFalse(OfflineSearchMatcher.matches("任何内容", ""))
    }

    // ──────────────────────── 片段 ────────────────────────

    @Test
    fun `snippet contains the keyword`() {
        val text = "前面很多字".repeat(20) + "关键词在这里" + "后面很多字".repeat(20)
        val snippet = OfflineSearchMatcher.snippet(text, "关键词")!!
        assertTrue(snippet.contains("关键词"))
    }

    @Test
    fun `snippet is much shorter than the original`() {
        val text = "x".repeat(1000) + "目标" + "y".repeat(1000)
        val snippet = OfflineSearchMatcher.snippet(text, "目标")!!
        assertTrue("片段应远短于原文，实际 ${snippet.length}", snippet.length < 200)
    }

    @Test
    fun `snippet marks truncation at both ends`() {
        val text = "x".repeat(500) + "目标" + "y".repeat(500)
        val snippet = OfflineSearchMatcher.snippet(text, "目标")!!
        assertTrue(snippet.startsWith("…"))
        assertTrue(snippet.endsWith("…"))
    }

    @Test
    fun `snippet at start has no leading ellipsis`() {
        val text = "目标" + "y".repeat(500)
        val snippet = OfflineSearchMatcher.snippet(text, "目标")!!
        assertFalse(snippet.startsWith("…"))
    }

    @Test
    fun `snippet at end has no trailing ellipsis`() {
        val text = "x".repeat(500) + "目标"
        val snippet = OfflineSearchMatcher.snippet(text, "目标")!!
        assertFalse(snippet.endsWith("…"))
    }

    @Test
    fun `no hit yields null snippet`() {
        assertNull(OfflineSearchMatcher.snippet("无关内容", "目标"))
    }

    // ──────────────────────── 帖内查找 ────────────────────────

    @Test
    fun `findInThread returns first hit across posts`() {
        val posts = listOf("第一楼没有", "第二楼有关键词", "第三楼也有关键词")
        val snippet = OfflineSearchMatcher.findInThread(posts, "关键词")!!
        assertTrue(snippet.contains("第二楼"))
    }

    @Test
    fun `findInThread returns null when no post matches`() {
        assertNull(OfflineSearchMatcher.findInThread(listOf("甲", "乙"), "丙"))
    }

    @Test
    fun `findInThread tolerates empty post list`() {
        assertNull(OfflineSearchMatcher.findInThread(emptyList(), "关键词"))
    }

    // ──────────────────────── 阶段状态 ────────────────────────

    @Test
    fun `done total sums both phases without double counting`() {
        // 标题命中的帖不再进正文结果，所以两者相加就是去重后的总数
        val done = BackupSearchState.Done(titleHits = 3, contentHits = 5)
        assertEquals(8, done.total)
    }

    @Test
    fun `searching content carries enough for a progress bar`() {
        val state = BackupSearchState.SearchingContent(
            titleHits = 2, scannedThreads = 1200, totalThreads = 40000,
        )
        assertEquals(2, state.titleHits)
        assertTrue(state.scannedThreads < state.totalThreads)
    }
}
