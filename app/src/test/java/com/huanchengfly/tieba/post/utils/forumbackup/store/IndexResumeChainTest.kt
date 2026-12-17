package com.huanchengfly.tieba.post.utils.forumbackup.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 索引「读回」链路的回归测试。
 *
 * 真机上出现过：manifest 记着已抓 159 帖，继续时却从第 1 帖重来。
 * 这意味着 `readIndex` 读回来的条目没能与 `threads.bin` 的摘要对上。
 *
 * 这里直接把「写入字节 → 读回 → 差集」整条链路跑一遍，确保编码/解码
 * 本身不是问题所在（若问题在 SAF 层，这里测不出来，但至少能排除算法错误）。
 */
class IndexResumeChainTest {

    private fun entry(threadId: Long) = IndexEntry(
        threadId = threadId,
        shardIndex = 0,
        offset = threadId * 100,
        length = 100,
    )

    @Test
    fun roundTripThenDiffLeavesOnlyUnfinishedThreads() {
        // 假设列表里有 1..5 号帖，已抓完 1..3
        val allThreadIds = listOf(1L, 2L, 3L, 4L, 5L)
        val finishedIds = listOf(1L, 2L, 3L)

        // 写入索引 → 模拟落盘 → 读回
        val bytes = BackupIndex.encode(finishedIds.map { entry(it) })
        val readBack = BackupIndex.decode(bytes).entries()

        assertEquals("读回的条目数必须等于写入的条数", 3, readBack.size)

        // 差集：应当只剩 4、5
        val done = readBack.mapTo(HashSet()) { it.threadId }
        val pending = allThreadIds.filter { it !in done }

        assertEquals(listOf(4L, 5L), pending)
        assertEquals("不应重抓已完成的帖", 2, pending.size)
    }

    @Test
    fun emptyIndexMeansEverythingIsPending() {
        // 索引读回为空 → 全部重抓。这正是真机上的现象，
        // 所以「读回为空」必须被当作异常来处理，而不是正常状态。
        val allThreadIds = (1L..5L).toList()
        val done = BackupIndex.decode(ByteArray(0)).entries().mapTo(HashSet()) { it.threadId }
        val pending = allThreadIds.filter { it !in done }

        assertEquals("索引为空时差集等于全集——这就是从第 1 帖重来的成因", 5, pending.size)
        assertTrue(done.isEmpty())
    }

    @Test
    fun encodeSizeMatchesEntryCount() {
        // index.bin 没有头部，长度必须恰好是 条目数 × 24。
        // 若多出字节（例如被追加写坏了），decode 会按整条截断，
        // 不会报错但会静默丢失信息。
        listOf(0, 1, 3, 159).forEach { n ->
            val bytes = BackupIndex.encode(List(n) { entry(it.toLong()) })
            assertEquals("$n 条索引的长度", n * IndexEntry.ENTRY_SIZE, bytes.size)
        }
    }

    @Test
    fun duplicateEntriesDoNotBreakLookup() {
        // 若历史上有重复写入（早期按 20 帖整份重写 + 追加混用），
        // 同一 threadId 可能出现多条。查找必须仍然命中。
        val entries = listOf(entry(7), entry(7), entry(8))
        val index = BackupIndex.decode(BackupIndex.encode(entries))

        assertEquals(3, index.size)
        assertTrue("重复条目下仍应能查到", index.contains(7L))
        assertTrue(index.contains(8L))
    }
}
