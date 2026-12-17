package com.huanchengfly.tieba.post.utils.forumbackup.store

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * 分片文件内单条记录的物理格式。
 *
 * ```
 * [4B magic][4B payloadLength][4B crc32][payload...]
 * ```
 *
 * - magic 用于识别错位的读取（例如索引损坏后读到半个记录）
 * - length 只算 payload，不含 12 字节头部
 * - crc32 校验 payload，读取时可发现损坏
 */
internal object ShardFormat {

    /** "BKP1" —— Backup Post，v1。 */
    const val MAGIC: Int = 0x424B5031

    /** 头部长度：magic + length + crc = 12 字节。 */
    const val HEADER_SIZE = 12

    fun shardFileName(index: Int): String = "data-%08d.bin".format(index)

    private val SHARD_NAME = Regex("""data-(\d{8})\.bin""")

    /** 从文件名反解分片序号；不是分片文件时返回 null。 */
    fun parseShardIndex(name: String): Int? =
        SHARD_NAME.matchEntire(name)?.groupValues?.get(1)?.toIntOrNull()

    /** 给 payload 加上头部，得到最终写入分片的字节。 */
    fun frame(payload: ByteArray): ByteArray {
        val crc = CRC32().apply { update(payload) }.value
        return ByteBuffer
            .allocate(HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(MAGIC)
            .putInt(payload.size)
            .putInt(crc.toInt())
            .put(payload)
            .array()
    }

    /**
     * 解析一段完整记录（长度含头部，来自索引的 length 字段）。
     *
     * @return payload；magic 或长度不匹配、CRC 校验失败时返回 null
     */
    fun unframe(record: ByteArray): ByteArray? {
        if (record.size < HEADER_SIZE) return null
        val buffer = ByteBuffer.wrap(record).order(ByteOrder.BIG_ENDIAN)
        val magic = buffer.int
        if (magic != MAGIC) {
            // 兼容旧版本号前缀也一并拒绝，交由调用方跳过
            return null
        }
        val length = buffer.int
        val expectedCrc = buffer.int
        if (length < 0 || length > record.size - HEADER_SIZE) return null
        val payload = ByteArray(length)
        buffer.get(payload)

        val actualCrc = CRC32().apply { update(payload) }.value.toInt()
        if (actualCrc != expectedCrc) return null
        return payload
    }

    /**
     * 从头逐帧前进，返回**最后一个完整记录结束处**的字节偏移。
     *
     * 崩溃或强杀时，分片尾部可能残留一条写了一半的记录。续传时若直接从
     * 文件末尾追加，这条残缺记录就永久卡在中间，后续 [ShardReader.scanShard]
     * 会在这里断掉，看不到它之后的任何数据。所以续传前先用它算出有效长度，
     * 把尾部残片截掉。
     *
     * @return 有效字节数；遇到 magic 或长度不自洽时停在上一条记录的边界
     */
    fun completeBytes(input: InputStream): Long {
        var position = 0L
        val header = ByteArray(HEADER_SIZE)
        val skipBuffer = ByteArray(64 * 1024)
        while (true) {
            var read = 0
            while (read < HEADER_SIZE) {
                val n = input.read(header, read, HEADER_SIZE - read)
                if (n < 0) return position
                read += n
            }
            val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
            if (buffer.int != MAGIC) return position
            val length = buffer.int
            if (length < 0) return position

            // 跳过 payload（不校验 CRC：这里只关心边界，坏记录留给读取方跳过）。
            // 必须分块读，逐字节读一个 40MB 分片会慢到不可接受。
            var remaining = length
            while (remaining > 0) {
                val n = input.read(skipBuffer, 0, minOf(remaining, skipBuffer.size))
                if (n < 0) return position
                remaining -= n
            }
            position += HEADER_SIZE + length
        }
    }
}
