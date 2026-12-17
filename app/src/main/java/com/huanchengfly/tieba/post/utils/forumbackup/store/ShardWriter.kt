package com.huanchengfly.tieba.post.utils.forumbackup.store

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * 分片写入器：向 SAF 目录里追加 `data-NNNNNNNN.bin`。
 *
 * ## 为什么保持流打开
 *
 * SAF 每次 `openOutputStream` 都是一次跨进程调用，按帖开关会严重拖慢备份。
 * 所以维持一个打开的流，直到分片写满才切换。
 *
 * ## 追加的两种模式
 *
 * 1. **首选 `wa` 模式**：`openFileDescriptor(uri, "wa")` 拿到可追加的 fd，
 *    这样还能调用 `sync()` 把数据真正刷到存储。注意必须持有 [ParcelFileDescriptor]
 *    引用，否则它可能在写入期间被 GC 关闭。
 * 2. **降级缓冲**：部分 provider（云盘常见）不支持 `wa`。此时整片攒在内存
 *    （上限 [maxBufferBytes]），写满后一次性覆盖写入。代价是内存峰值高，
 *    但不会丢数据。
 *
 * ## 崩溃安全
 *
 * 每条记录都 flush，每 [SYNC_EVERY] 条 sync 一次。崩溃最多丢掉最后几条，
 * 已 sync 的部分仍在。
 */
internal class ShardWriter(
    private val context: Context,
    private val dir: DocumentFile,
    private val shardTargetBytes: Long = DEFAULT_SHARD_BYTES,
    private val maxBufferBytes: Long = DEFAULT_BUFFER_BYTES,
) {

    /** 当前分片序号；-1 表示尚未创建。 */
    var currentShardIndex: Int = -1
        private set

    /** 当前分片已写入字节数，即下一条记录的 offset。 */
    var currentShardSize: Long = 0
        private set

    private var currentUri: Uri? = null
    private var pfd: ParcelFileDescriptor? = null
    private var stream: OutputStream? = null
    private var writesSinceSync = 0

    /** 距上次关闭并重开分片已写入的记录数。 */
    private var writesSinceReopen = 0

    /** 待续传的分片序号（由 [resumeAt] 设置，首次 append 时消费）。 */
    private var pendingResumeShard: Int? = null

    /** `wa` 不可用时的整片缓冲；null 表示走直写模式。 */
    private var fallbackBuffer: ByteArrayOutputStream? = null

    /**
     * 追加一条记录。
     *
     * @return 记录在分片中的位置，供索引记录
     */
    suspend fun append(payload: ByteArray): Appended = withContext(Dispatchers.IO) {
        ensureShardOpen()

        val frame = ShardFormat.frame(payload)
        // 分片达到目标大小就滚动（在写入前判断，避免单片超标）
        if (currentShardSize > 0 && currentShardSize + frame.size > shardTargetBytes) {
            rollToNextShard()
        }

        val offset = currentShardSize
        writeFrame(frame)
        currentShardSize += frame.size

        Appended(currentShardIndex, offset, frame.size)
    }

    /** 结束写入。必须调用，否则缓冲模式下的尾部数据不会落盘。 */
    suspend fun finish() = withContext(Dispatchers.IO) {
        flushAndClose()
    }

    /**
     * 断点续传：记录「应该从哪个分片继续」。
     *
     * 不记录偏移：真正的大小在打开文件时用 `statSize` 与逐帧扫描**实测**得到，
     * manifest 里的数字可能落后于真实写入，信它反而会读到半条记录。
     */
    fun resumeAt(shardIndex: Int) {
        if (shardIndex < 0) return
        pendingResumeShard = shardIndex
    }

    // ──────────────────────────── 内部实现 ───────────────────────────────────

    private fun ensureShardOpen() {
        if (stream != null || fallbackBuffer != null) return

        val resumeShard = pendingResumeShard
        if (resumeShard != null) {
            // 续传：打开原分片，而不是新的一片
            pendingResumeShard = null
            openShard(resumeShard, resume = true)
            return
        }
        openShard(currentShardIndex + 1, resume = false)
    }

    /**
     * 打开分片。
     *
     * @param resume 为 true 时表示续写已有分片，此时 `currentShardSize`
     *               由文件实际大小决定，而不是从 0 开始——否则新数据会覆盖旧数据。
     *
     * 续传时若发现尾部残片，**换一个新分片**而不是截断文件。
     *
     * 之所以不截断：SAF 没有「按长度截断」的 API，唯一的办法是用 `"rwt"`
     * 重新打开再写回有效前缀，而 `rwt` 在打开的瞬间就把文件清空了 ——
     * 此时还没读完的旧内容已经没了。换分片只依赖「读」和「建新文件」，
     * 任何 provider 都能用，代价是最多浪费一个几 MB 的分片。
     *
     * 也不能「先读进内存再写回」：单片可达 40MB，在弱设备上峰值太高。
     */
    /**
     * 打开（或续写）分片。
     *
     * @param resume 是否为续写已有分片
     * @param checkTail 是否检查尾部残片。只在**进程重启后的首次续传**需要——
     *                  那才可能出现「写了一半」的残片。运行中定期重开时文件一定
     *                  是完整的，跳过它可省掉每几十帖扫一遍 40MB 分片的开销。
     */
    private fun openShard(shardIndex: Int, resume: Boolean, checkTail: Boolean = resume) {
        flushAndClose()

        var target = shardIndex
        if (resume && checkTail && hasPartialTail(target)) target += 1

        currentShardIndex = target
        currentShardSize = 0

        val name = ShardFormat.shardFileName(target)
        val file = dir.findFile(name) ?: dir.createFile(MIME, name)
            ?: error("无法创建分片 $name")
        currentUri = file.uri
        // 换分片后就不是续写了
        val resuming = resume && target == shardIndex

        // 首选追加模式
        val direct = runCatching {
            val descriptor = context.contentResolver.openFileDescriptor(file.uri, "wa")
                ?: return@runCatching false
            pfd = descriptor
            stream = FileOutputStream(descriptor.fileDescriptor)
            true
        }.getOrDefault(false)

        if (direct) {
            fallbackBuffer = null
            // 已写大小以文件实际长度为准：续传时 manifest 可能落后于真实写入
            currentShardSize = if (resuming) {
                runCatching { pfd?.statSize ?: 0L }.getOrDefault(0L)
            } else {
                0L
            }
            return
        }

        // 降级：整片缓冲。
        //
        // 关键：缓冲模式无法追加，最终用「覆盖写」落盘，所以必须先把旧内容
        // 读进缓冲。否则续写会把此前已写入的记录整片抹掉——索引里那些条目
        // 会全部 CRC 失败，等于丢掉整片。
        pfd = null
        stream = null
        fallbackBuffer = if (resuming) {
            val existing = runCatching {
                context.contentResolver.openInputStream(file.uri)?.use { it.readBytes() }
                    ?: ByteArray(0)
            }.getOrElse { ByteArray(0) }
            ByteArrayOutputStream().apply { if (existing.isNotEmpty()) write(existing) }
        } else {
            ByteArrayOutputStream()
        }
        currentShardSize = fallbackBuffer?.size()?.toLong() ?: 0L
    }

    /**
     * 分片末尾是否存在写了一半的记录。
     *
     * 崩溃或强杀时可能出现。若直接从文件末尾续写，这条残片就永久卡在中间，
     * 之后 [ShardReader.scanShard] 会在它这里断掉，看不到后面的任何数据。
     * 因为 SAF 无法截断文件，这里只做**检测**，由调用方改换新分片。
     */
    private fun hasPartialTail(shardIndex: Int): Boolean {
        val name = ShardFormat.shardFileName(shardIndex)
        val uri = dir.findFile(name)?.uri ?: return false
        val actual = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        }.getOrNull() ?: return false
        if (actual <= 0L) return false
        val valid = runCatching {
            context.contentResolver.openInputStream(uri)?.use { ShardFormat.completeBytes(it) }
        }.getOrNull() ?: return false
        return valid < actual
    }

    private fun rollToNextShard() {
        // 缓冲模式下先把当前片落盘
        flushFallbackIfNeeded()
        openShard(currentShardIndex + 1, resume = false)
    }

    private fun writeFrame(frame: ByteArray) {
        val buffer = fallbackBuffer
        if (buffer != null) {
            // 超出内存上限：落盘当前片，换个新片继续
            if (buffer.size().toLong() + frame.size > maxBufferBytes) {
                flushFallbackIfNeeded()
                openShard(currentShardIndex + 1, resume = false)
                fallbackBuffer!!.write(frame)
            } else {
                buffer.write(frame)
            }
            return
        }

        val out = stream ?: error("分片流未打开")
        out.write(frame)
        out.flush()
        writesSinceSync++
        if (writesSinceSync >= SYNC_EVERY) {
            runCatching { pfd?.fileDescriptor?.sync() }
            writesSinceSync = 0
        }

        // 定期把 fd 关掉再重开。
        //
        // 一直开着文件描述符意味着整个备份期间都挂着 ExternalStorageProvider
        // 的连接。真机日志显示华为的耗电管控会定期杀掉该 provider 进程，
        // 而 AMS 会把「依赖该 provider」的进程一起清掉——
        // `depends on provider ... in dying proc`。
        //
        // 关掉再开不影响正确性：重开时用 statSize 校正实际长度（见 openShard），
        // 数据在 flush/sync 之后已经落到文件里。
        writesSinceReopen++
        if (writesSinceReopen >= REOPEN_EVERY) {
            writesSinceReopen = 0
            runCatching { pfd?.fileDescriptor?.sync() }
            // 记下当前片与长度，重开时按续写模式接上
            val shardIdx = currentShardIndex
            flushAndClose()
            openShard(shardIdx, resume = true, checkTail = false)
        }
    }

    /** 缓冲模式：把攒下的整片用覆盖模式一次性写入。 */
    private fun flushFallbackIfNeeded() {
        val buffer = fallbackBuffer ?: return
        if (buffer.size() == 0) {
            fallbackBuffer = null
            return
        }
        val bytes = buffer.toByteArray()
        buffer.reset()
        val uri = currentUri
        if (uri != null) {
            runCatching {
                context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) }
            }
        }
        currentShardSize = bytes.size.toLong()
        fallbackBuffer = null
    }

    private fun flushAndClose() {
        runCatching { pfd?.fileDescriptor?.sync() }
        runCatching { stream?.flush() }
        runCatching { stream?.close() }
        runCatching { pfd?.close() }
        stream = null
        pfd = null
        writesSinceSync = 0

        flushFallbackIfNeeded()
        // flushFallbackIfNeeded 会把 fallbackBuffer 置 null 并写入文件；
        // 若当前片为空（刚滚动过），这里无需再建。
    }

    /** 追加结果：记录落在哪个分片、什么偏移、占多少字节。 */
    data class Appended(
        val shardIndex: Int,
        val offset: Long,
        val length: Int,
    )

    companion object {
        const val MIME = "application/octet-stream"

        /** 单分片目标大小：40MB（约 200 帖，你选的中分片粒度）。 */
        const val DEFAULT_SHARD_BYTES = 40L * 1024 * 1024

        /** 降级缓冲上限：64MB。 */
        const val DEFAULT_BUFFER_BYTES = 64L * 1024 * 1024

        private const val SYNC_EVERY = 20


        /**
         * 每写多少条就关闭并重开分片文件。
         *
         * 目的是让 ExternalStorageProvider 的连接间断而非全程持有——
         * 华为的耗电管控会杀掉该 provider，AMS 随之连坐依赖它的进程。
         * 50 条 ≈ 几十秒一次，兼顾开销与连接占用。
         */
        private const val REOPEN_EVERY = 50
    }
}
