package com.huanchengfly.tieba.post.utils.forumbackup.store

import com.huanchengfly.tieba.post.models.backup.BackupState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 索引编码与「可续传」判定的回归测试。
 *
 * 断点续传依赖两件事：
 * 1. `index.bin` 的内容与内存条目**逐字节一致**（整份重写策略）
 * 2. 恢复时能识别出索引损坏，避免「从第 1 帖重抓」
 */
class BackupIndexAppendTest {

    private fun entry(id: Long, shard: Int = 0, offset: Long = 0, length: Int = 100) =
        IndexEntry(threadId = id, shardIndex = shard, offset = offset, length = length)

    @Test
    fun encodedIndexRoundTrips() {
        // 索引改为「整份重写」，那么 解码(编码(entries)) 必须精确还原
        val entries = listOf(
            entry(1, shard = 0, offset = 0, length = 120),
            entry(2, shard = 0, offset = 120, length = 80),
            entry(3, shard = 1, offset = 0, length = 200),
        )

        val decoded = BackupIndex.decode(BackupIndex.encode(entries))

        assertEquals(3, decoded.size)
        listOf(1L, 2L, 3L).forEach { id ->
            assertTrue("按 threadId 应能查到 $id", decoded.contains(id))
        }
        assertEquals(1, decoded.find(3L)?.shardIndex)
        assertEquals(200, decoded.find(3L)?.length)
    }

    @Test
    fun zeroedIndexPassesSizeCheckButIsDetectableByValidCount() {
        // 这是真机上遇到过的损坏形态：SAF 的 "wa" 追加写错位置，
        // 结果是 index.bin 长度正确、内容全 0。
        val count = 70
        val zeroed = ByteArray(count * IndexEntry.ENTRY_SIZE)

        val decoded = BackupIndex.decode(zeroed)

        // 条目数对得上 —— 所以只比较 size 会漏判
        assertEquals(count, decoded.size)

        // 但每条的 threadId 都是 0，差集匹配不到任何真实帖子。
        // 引擎用「有效条目数」判定，正是为了抓住这种形态。
        val valid = decoded.entries().count { it.threadId != 0L }
        assertEquals("全 0 的索引没有任何有效条目", 0, valid)
        assertTrue("有效条目数少于条目总数，判定为损坏", valid < decoded.size)
    }

    @Test
    fun decodeIgnoresTrailingIncompleteEntry() {
        val bytes = BackupIndex.encode(listOf(entry(1), entry(2)))
        // 崩溃时可能只写进去半条：整条之外的尾部字节应被忽略
        val truncated = bytes + BackupIndex.encode(listOf(entry(3))).copyOf(5)

        val decoded = BackupIndex.decode(truncated)

        assertEquals(2, decoded.size)
        assertNull(decoded.find(3L))
    }

    @Test
    fun onlyCompletedBackupIsTerminal() {
        assertFalse("已完成的不再续传", BackupState.COMPLETED.isResumable)

        // 其余状态的分片与索引都还有效，续跑会跳过已抓的帖
        listOf(
            BackupState.IDLE,
            BackupState.RUNNING,
            BackupState.PAUSED,
            BackupState.AUTO_PAUSED,
            BackupState.FAILED,
        ).forEach { state ->
            assertTrue("$state 应可续传", state.isResumable)
        }
    }
}
