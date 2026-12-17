package com.huanchengfly.tieba.post.utils.forumbackup.store

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.InputStream

/**
 * 分片读取器：按索引定位，从 SAF 分片里取出单条记录。
 *
 * ## 免复制读取
 *
 * 这是整个方案的核心：直接从 SAF 的 `data-*.bin` 读取，**不落任何本地副本**。
 * 数 GB 的备份也能在弱设备上打开，因为：
 *
 * - 只读需要的那一条记录（几十 KB），不整片载入
 * - 分片本身 40MB 封顶，最坏情况（provider 不支持 skip）也只读这么多
 * - 没有任何 WAL / 锁 / 预分配开销
 *
 * ## skip 的降级
 *
 * 理想路径是 `InputStream.skip(offset)` 跳过前文。但 SAF 的 fd 不保证可 seek：
 * 云盘 provider 可能返回不可 seek 的流，`skip` 会退化为「边读边丢」。
 * 因此这里对 skip 的结果做校验——若返回的跳过字节数不足，就把剩余部分读掉
 * （顺序读，代价可控），而不是直接失败。
 */
internal class ShardReader(
    private val context: Context,
    private val dir: DocumentFile,
) {

    /** 分片 uri 缓存，避免每读一帖都做一次 SAF 查找。 */
    private val shardUris = HashMap<Int, Uri>()

    /**
     * 读取一条记录并返回 payload。
     *
     * @param shardIndex 分片序号
     * @param offset     记录在分片内的起始字节
     * @param length     记录总长度（含 [ShardFormat.HEADER_SIZE]）
     * @return payload；分片缺失、越界或 CRC 失败时返回 null
     */
    suspend fun read(
        shardIndex: Int,
        offset: Long,
        length: Int,
    ): ByteArray? = withContext(Dispatchers.IO) {
        if (offset < 0 || length < ShardFormat.HEADER_SIZE) return@withContext null
        val uri = shardUri(shardIndex) ?: return@withContext null

        val frame = readFrame(uri, offset, length)
        frame?.let { ShardFormat.unframe(it) }
    }

    /**
     * 按 threadId 在指定分片里顺序查找一条记录。
     *
     * ## 为什么需要
     *
     * [read] 依赖索引给出的 (offset, length)。索引可能落后于分片——崩溃或
     * 强杀时最后几帖的数据已写入，索引却还没落盘（索引是每 50 条刷一次）。
     * 此时按索引读会拿到错位的字节，CRC 校验失败，表现为「数据已损坏」，
     * 而那些数据其实好端端躺在分片里。
     *
     * 这里退化成顺序扫描，按记录自带的内容找回来。代价是扫一个分片
     * （最多 40MB），只在索引失准时发生。
     *
     * @return payload；分片里确实没有这帖时返回 null
     */
    suspend fun findByThreadId(shardIndex: Int, threadId: Long): ByteArray? =
        withContext(Dispatchers.IO) {
            var found: ByteArray? = null
            scanShard(shardIndex) { payload, _, _ ->
                if (found != null) return@scanShard
                val decoded = runCatching {
                    com.huanchengfly.tieba.post.models.backup.store.BackupThreadRecord.ADAPTER
                        .decode(payload)
                }.getOrNull()
                if (decoded?.thread_id == threadId) found = payload
            }
            found
        }

    /**
     * 读出 [offset] 处的 [length] 字节。
     *
     * ## 为什么优先用 fd + seek
     *
     * `openInputStream` 是**流**，要从文件头顺序读到 offset 才能拿到目标数据。
     * 分片 40MB、一条记录可能落在 30MB 处 —— 每打开一帖就要读掉前面几十 MB，
     * 表现为「进入任意帖子都卡一下」。
     *
     * `openFileDescriptor` + `FileInputStream.channel.position()` 能直接定位，
     * 常规本地 provider 都支持。失败时（云盘返回管道等）退回流式读取。
     */
    private fun readFrame(uri: Uri, offset: Long, length: Int): ByteArray? {
        // 优先：fd 直接 seek
        val viaSeek = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                java.io.FileInputStream(pfd.fileDescriptor).use { input ->
                    input.channel.position(offset)
                    val out = ByteArray(length)
                    var read = 0
                    while (read < length) {
                        val n = input.read(out, read, length - read)
                        if (n < 0) return@use null
                        read += n
                    }
                    out
                }
            }
        }.getOrNull()
        if (viaSeek != null && viaSeek.size == length) return viaSeek

        // 兜底：流式跳过（不可 seek 的 provider）
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                skipFully(input, offset)
                readFully(input, length)
            }
        }.getOrNull()
    }

    /**
     * 顺序遍历某个分片里的全部记录。
     *
     * 用于搜索、重建索引、或在索引缺失时兜底扫描。
     * 每条记录都会校验 CRC，损坏的记录被跳过而不是中断整个遍历。
     *
     * @param onRecord 回调 (payload, offset, length)：offset 是该记录在分片内的
     *                 起始字节，length 含 12 字节头部。重建索引需要它们。
     */
    suspend fun scanShard(
        shardIndex: Int,
        onRecord: suspend (payload: ByteArray, offset: Long, length: Int) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val uri = shardUri(shardIndex) ?: return@withContext
        // 注意这里**不能**用 runCatching 包住整个循环：
        // 它会连 CancellationException 一起吞掉，导致「取消搜索」点了没反应，
        // 而且回调里抛出的任何异常都会被静默变成「没读到东西」——
        // 这正是「正文有命中数、结果列表却空」的根源。
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                var position = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val header = readFully(input, ShardFormat.HEADER_SIZE) ?: break
                    if (header.size < ShardFormat.HEADER_SIZE) break

                    val buffer = java.nio.ByteBuffer
                        .wrap(header)
                        .order(java.nio.ByteOrder.BIG_ENDIAN)
                    val magic = buffer.int
                    if (magic != ShardFormat.MAGIC) break

                    val payloadLength = buffer.int
                    if (payloadLength < 0) break

                    val payload = readFully(input, payloadLength) ?: break
                    if (payload.size < payloadLength) break

                    val recordLength = ShardFormat.HEADER_SIZE + payloadLength
                    // 逐条校验 CRC，坏记录跳过（但仍要前进，否则会读错位）
                    if (ShardFormat.unframe(header + payload) != null) {
                        onRecord(payload, position, recordLength)
                    }
                    position += recordLength
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            // 读取中断：分片可能在写入中被并发读取，或 provider 出错。
            // 已经处理过的记录保留，不再继续。
        }
    }

    /** 当前备份里已存在的分片序号。 */
    suspend fun shardIndexes(): List<Int> = withContext(Dispatchers.IO) {
        dir.listFiles()
            .mapNotNull { it.name }
            .mapNotNull { ShardFormat.parseShardIndex(it) }
            .sorted()
    }

    private suspend fun shardUri(shardIndex: Int): Uri? {
        shardUris[shardIndex]?.let { return it }
        val name = ShardFormat.shardFileName(shardIndex)
        val uri = dir.findFile(name)?.uri ?: return null
        shardUris[shardIndex] = uri
        return uri
    }

    companion object {
        /**
         * 跳过 [count] 字节。
         *
         * `skip` 在不可 seek 的流上可能只前进一部分，所以循环直到跳过足量，
         * 不足的部分用读取丢弃，避免拿到错位的数据。
         */
        private fun skipFully(input: InputStream, count: Long) {
            var remaining = count
            while (remaining > 0) {
                val skipped = input.skip(remaining)
                if (skipped > 0) {
                    remaining -= skipped
                    continue
                }
                // skip 返回 0：说明该流不支持跳过，只能读掉
                if (input.read() < 0) error("分片在偏移 $count 处意外结束")
                remaining--
            }
        }

        /** 精确读满 [count] 字节；不足时返回已读到的部分。 */
        private fun readFully(input: InputStream, count: Int): ByteArray? {
            if (count == 0) return ByteArray(0)
            val out = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = input.read(out, read, count - read)
                if (n < 0) break
                read += n
            }
            if (read == 0) return null
            return if (read == count) out else out.copyOf(read)
        }
    }
}
