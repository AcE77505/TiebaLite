package com.huanchengfly.tieba.post.utils.forumbackup.store

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 一条索引记录：把 threadId 映射到「某个分片里的某段字节」。
 *
 * 定长 [ENTRY_SIZE] 字节，所以索引文件长度 = 条目数 × ENTRY_SIZE，
 * 可以直接顺序读入内存后二分查找。
 *
 * 布局：threadId(8) + shardIndex(4) + offset(8) + length(4)
 */
data class IndexEntry(
    val threadId: Long,
    val shardIndex: Int,
    val offset: Long,
    val length: Int,
) {
    fun writeTo(buffer: ByteBuffer) {
        buffer.putLong(threadId)
        buffer.putInt(shardIndex)
        buffer.putLong(offset)
        buffer.putInt(length)
    }

    companion object {
        /** 单条固定长度，改动会影响既有备份的兼容性。 */
        const val ENTRY_SIZE = 8 + 4 + 8 + 4

        fun readFrom(buffer: ByteBuffer): IndexEntry = IndexEntry(
            threadId = buffer.long,
            shardIndex = buffer.int,
            offset = buffer.long,
            length = buffer.int,
        )
    }
}

/**
 * 定长索引的内存表示。
 *
 * ## 为什么不用 mmap
 *
 * SAF 的 fd 不保证可 seek/mmap，云盘 provider 甚至可能给管道。
 * 而索引本身很小（10 万帖 ≈ 2.4 MB），直接全量读入内存反而更简单、
 * 更安全，查询仍是 O(log n)。
 *
 * ## 为什么读时才排序
 *
 * 备份按抓取顺序追加索引，threadId 并不单调。写入时保持追加顺序（无需重排），
 * 打开时统一排序一次，之后的查找走二分。
 */
class BackupIndex(entries: List<IndexEntry> = emptyList()) {

    private val sorted: List<IndexEntry> = if (entries.isEmpty()) {
        emptyList()
    } else {
        entries.sortedBy { it.threadId }
    }

    val size: Int
        get() = sorted.size

    val isEmpty: Boolean
        get() = sorted.isEmpty()

    /** 按 threadId 二分查找；未命中返回 null。 */
    fun find(threadId: Long): IndexEntry? {
        var low = 0
        var high = sorted.size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val value = sorted[mid].threadId
            when {
                value < threadId -> low = mid + 1
                value > threadId -> high = mid - 1
                else -> return sorted[mid]
            }
        }
        return null
    }

    fun contains(threadId: Long): Boolean = find(threadId) != null

    /** 保持写入顺序的原始条目（序列化时需要）。 */
    fun entries(): List<IndexEntry> = sorted

    companion object {
        /**
         * 从字节反序列化。
         *
         * 尾部不完整的记录会被忽略（崩溃或中断时可能出现半条），
         * 不因此让整份索引失效。
         */
        fun decode(bytes: ByteArray): BackupIndex {
            if (bytes.isEmpty()) return BackupIndex()
            val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
            val count = bytes.size / IndexEntry.ENTRY_SIZE
            val list = ArrayList<IndexEntry>(count)
            repeat(count) {
                list += IndexEntry.readFrom(buffer)
            }
            return BackupIndex(list)
        }

        /** 序列化为定长字节数组。 */
        fun encode(entries: List<IndexEntry>): ByteArray {
            val buffer = ByteBuffer
                .allocate(entries.size * IndexEntry.ENTRY_SIZE)
                .order(ByteOrder.BIG_ENDIAN)
            entries.forEach { it.writeTo(buffer) }
            return buffer.array()
        }
    }
}

/**
 * 供离线吧页快速列出帖子的摘要记录。
 *
 * 与 [BackupIndex] 分开存放：`index.bin` 定长、用于随机定位；`threads.bin`
 * 变长、只顺序读。这样列表页无需触碰几十 MB 的数据分片。
 */
data class ThreadSummary(
    val threadId: Long,
    val title: String,
    val authorId: Long,
    val authorName: String,
    val authorPortrait: String,
    val replyNum: Int,
    val viewNum: Int,
    val createTime: Long,
    val lastReplyTime: Long,
    val isGood: Boolean,
    val isTop: Boolean,
    /** 该帖在数据分片里的位置 */
    val shardIndex: Int,
    val offset: Long,
    val length: Int,
)
