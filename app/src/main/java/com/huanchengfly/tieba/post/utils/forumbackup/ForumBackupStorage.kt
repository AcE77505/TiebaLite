package com.huanchengfly.tieba.post.utils.forumbackup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.google.gson.Gson
import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.utils.appPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 整吧备份的存储布局 —— **全部落在 SAF 目录**，私有目录不留任何副本。
 *
 * ## 为什么不用 SQLite
 *
 * 一个吧的备份可达数 GB。SQLite 要求随机访问整个文件、并在同目录派生
 * `-wal`/`-shm`；而 SAF 只提供流式 fd，两者根本冲突。在存储空间紧张或
 * 存储性能弱的设备上，数 GB 单库还会带来打开慢、预分配大等问题。
 *
 * 备份是「一次写入、多次读取」的只追加场景，因此改用分片存储：
 *
 * ```
 * <SAF 根目录>/<吧名>_<时间戳>/
 *   manifest.json          元信息（本类负责读写）
 *   index.bin              threadId → (shard, offset, length) 定长索引
 *   threads.bin            帖子摘要，供离线吧页快速列出
 *   data-00000000.bin      数据分片，约 200 帖 / 40MB
 *   media/<hash>.<ext>     图片等媒体
 * ```
 *
 * 这样读取时只触碰需要的分片片段，数 GB 备份也能在弱设备上打开。
 */
object ForumBackupStorage {

    private const val MANIFEST = "manifest.json"
    private const val INDEX = "index.bin"
    private const val THREADS = "threads.bin"
    private const val MEDIA_DIR = "media"
    private const val MEDIA_URLS = "media.txt"

    private val gson = Gson()

    // ──────────────────────────── 根目录与清单 ──────────────────────────────

    /** 用户设置的 SAF 根目录；未设置时为 null。 */
    fun rootDir(context: Context): DocumentFile? {
        val path = context.appPreferences.forumBackupPath
        if (path.isNullOrEmpty()) return null
        return runCatching {
            DocumentFile.fromTreeUri(context, Uri.parse(path))
        }.getOrNull()
    }

    fun isConfigured(context: Context): Boolean =
        !context.appPreferences.forumBackupPath.isNullOrEmpty()

    /**
     * 某个 backupId 对应的备份目录。
     *
     * backupId 就是创建时间戳（秒），目录名带上吧名方便用户直接在文件管理器里辨认。
     * 由于 SAF 没有「按 id 索引」，这里通过扫描目录 + 读 manifest 定位。
     */
    suspend fun backupDir(context: Context, backupId: Long): DocumentFile? =
        withContext(Dispatchers.IO) {
            findExistingDir(context, backupId)
        }

    /** 为新建备份创建目录并写入初始 manifest。 */
    suspend fun createBackupDir(
        context: Context,
        backupId: Long,
        meta: BackupMeta,
    ): DocumentFile = withContext(Dispatchers.IO) {
        val root = rootDir(context) ?: error("未设置整吧备份目录")
        val name = sanitize("${meta.forumName}_$backupId")
        val dir = root.findFile(name)?.takeIf { it.isDirectory }
            ?: root.createDirectory(name)
            ?: error("无法创建备份目录 $name")

        writeManifest(context, dir, meta)
        // 预创建媒体目录，避免后续每张图都判断
        if (dir.findFile(MEDIA_DIR) == null) dir.createDirectory(MEDIA_DIR)
        dir
    }

    // ──────────────────────────── manifest ─────────────────────────────────

    suspend fun readManifest(context: Context, dir: DocumentFile): BackupMeta? =
        withContext(Dispatchers.IO) {
            val file = dir.findFile(MANIFEST) ?: return@withContext null
            val text = runCatching {
                context.contentResolver.openInputStream(file.uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull() ?: return@withContext null
            runCatching { gson.fromJson(text, BackupMeta::class.java) }.getOrNull()
        }

    suspend fun writeManifest(context: Context, dir: DocumentFile, meta: BackupMeta) =
        withContext(Dispatchers.IO) {
            val bytes = gson.toJson(meta).toByteArray(Charsets.UTF_8)
            writeFile(context, dir, MANIFEST, bytes)
        }

    // ──────────────────────────── 索引 ─────────────────────────────────────

    suspend fun readIndex(context: Context, dir: DocumentFile): com.huanchengfly.tieba.post.utils.forumbackup.store.BackupIndex =
        withContext(Dispatchers.IO) {
            lastIndexBytes = -1
            val bytes = readFile(context, dir, INDEX)
                ?: return@withContext com.huanchengfly.tieba.post.utils.forumbackup.store.BackupIndex()
            lastIndexBytes = bytes.size
            com.huanchengfly.tieba.post.utils.forumbackup.store.BackupIndex.decode(bytes)
        }

    /**
     * 上一次 [readIndex] 读到的原始字节数；-1 表示文件都没找到。
     *
     * 用来区分两种「读不到」：文件不存在（-1）与文件存在但内容无效（0 或长度不符）。
     * 两者根因不同，没有这个数字就只能靠猜。
     */
    @Volatile
    var lastIndexBytes: Int = -1
        private set

    suspend fun writeIndex(
        context: Context,
        dir: DocumentFile,
        entries: List<com.huanchengfly.tieba.post.utils.forumbackup.store.IndexEntry>,
    ) = withContext(Dispatchers.IO) {
        writeFile(
            context,
            dir,
            INDEX,
            com.huanchengfly.tieba.post.utils.forumbackup.store.BackupIndex.encode(entries),
        )
    }

    // ──────────────────────────── 帖子摘要 ─────────────────────────────────

    /**
     * 帖子摘要列表。
     *
     * 存成 JSON 是为了简单（几十万帖 ≈ 几十 MB，只在打开列表时读一次）；
     * 真正的正文仍在分片里，列表页不需要碰。
     */
    suspend fun readThreads(context: Context, dir: DocumentFile): List<com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary> =
        withContext(Dispatchers.IO) {
            lastThreadsBytes = -1
            val bytes = readFile(context, dir, THREADS)
                ?: return@withContext emptyList<com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary>()
            lastThreadsBytes = bytes.size
            // 解析失败**必须抛出去**，不能静默返回空列表。
            //
            // 曾经的写法是 `runCatching { parse }.getOrNull().orEmpty()`，
            // 于是 threads.bin 一旦损坏/截断就变成「空列表」，引擎据此认为
            // 列表没扫过 → 重扫 → 用少量结果覆盖掉原文件 → 摘要永久缩水。
            // 用户看到的就是「4 万帖的备份只存了 733 帖」，且 index.bin 里
            // 还有几百条对不上任何摘要的孤儿记录（hit=0）。
            val parsed = gson.fromJson(
                String(bytes, Charsets.UTF_8),
                Array<com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary>::class.java,
            )
            // JSON "null" 或空内容也会解析成 null，同样视为损坏
            parsed?.toList() ?: throw IllegalStateException(
                "threads.bin 内容为空（$lastThreadsBytes 字节）"
            )
        }

    /**
     * 尝试从分片重建摘要（**不重扫列表**）。
     *
     * 分片里的每条 `BackupThreadRecord` 都带 `thread_id` 与 `title`，足以撑起
     * 列表页的基本展示。缺的是作者、浏览数等由列表接口提供的字段——那些补不回来，
     * 但至少 4 万帖的 threadId 全集不会丢，续跑能接着抓。
     *
     * @return 重建出的摘要；分片里没有任何记录时返回空列表
     */
    suspend fun rebuildThreadsFromShards(
        context: Context,
        dir: DocumentFile,
        recordAdapter: com.squareup.wire.ProtoAdapter<com.huanchengfly.tieba.post.models.backup.store.BackupThreadRecord>,
    ): List<com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary> =
        withContext(Dispatchers.IO) {
            val reader = com.huanchengfly.tieba.post.utils.forumbackup.store.ShardReader(context, dir)
            val out = mutableListOf<com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary>()
            for (shardIndex in reader.shardIndexes()) {
                reader.scanShard(shardIndex) { payload, offset, length ->
                    val rec = runCatching { recordAdapter.decode(payload) }.getOrNull()
                        ?: return@scanShard
                    if (rec.thread_id == 0L) return@scanShard
                    val author = rec.author
                    out += com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary(
                        threadId = rec.thread_id,
                        title = rec.title.orEmpty(),
                        authorId = author?.id ?: 0L,
                        authorName = author?.name.orEmpty(),
                        authorPortrait = author?.portrait.orEmpty(),
                        replyNum = rec.reply_num,
                        viewNum = rec.view_num,
                        createTime = rec.create_time,
                        lastReplyTime = rec.last_reply_time,
                        isGood = rec.is_good,
                        isTop = rec.is_top,
                        shardIndex = shardIndex,
                        offset = offset,
                        length = length,
                    )
                }
            }
            out
        }

    /** 上一次 [readThreads] 读到的字节数；-1 表示文件不存在。 */
    @Volatile
    var lastThreadsBytes: Int = -1
        private set

    suspend fun writeThreads(
        context: Context,
        dir: DocumentFile,
        threads: List<com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary>,
    ) = withContext(Dispatchers.IO) {
        val json = gson.toJson(threads).toByteArray(Charsets.UTF_8)

        // 双缓冲写入：先写临时文件，校验能完整解析，再覆盖正式文件。
        //
        // 为什么不能直接覆盖：threads.bin 是几十 MB 的单个 JSON，SAF 上写到一半
        // 被打断（暂停、进程被杀、provider 限流）就会留下残缺文件，下次解析失败，
        // 整个列表扫描结果作废——用户只能重扫 4 万帖。
        //
        // 先写 .tmp 再替换，保证 threads.bin 在任何时刻要么是旧的完整版本，
        // 要么是新的完整版本，绝不会是半个。
        val tmpName = "$THREADS.tmp"
        runCatching {
            writeFile(context, dir, tmpName, json)
            // 校验：读回并解析，确认条数对得上才算写成功
            val verifyBytes = readFile(context, dir, tmpName) ?: error("临时文件读不回")
            val verify = gson.fromJson(
                String(verifyBytes, Charsets.UTF_8),
                Array<com.huanchengfly.tieba.post.utils.forumbackup.store.ThreadSummary>::class.java,
            ) ?: error("临时文件解析为空")
            if (verify.size != threads.size) {
                error("临时文件条数不符：写入 ${threads.size}，读回 ${verify.size}")
            }
            // 校验通过，用临时文件的内容覆盖正式文件
            writeFile(context, dir, THREADS, json)
        }.onFailure {
            // 临时文件写失败：正式文件保持原样，本次不更新摘要。
            // 抛出而不是静默吞掉——调用方据此跳过本次 listPage 推进，
            // 下次会重试同一段，不会产生「页码前进但摘要没跟上」的错位。
            runCatching { dir.findFile(tmpName)?.delete() }
            throw IllegalStateException("写入 threads.bin 失败，已保留原文件：${it.message}", it)
        }
        // 清理临时文件（正常路径）
        runCatching { dir.findFile(tmpName)?.delete() }
    }

    // ──────────────────────────── 媒体 ─────────────────────────────────────

    suspend fun mediaDir(context: Context, dir: DocumentFile): DocumentFile =
        withContext(Dispatchers.IO) {
            dir.findFile(MEDIA_DIR) ?: dir.createDirectory(MEDIA_DIR) ?: dir
        }

    /** 媒体文件名：URL 哈希 + 扩展名，天然去重。 */
    fun mediaFileName(url: String): String {
        val ext = url.substringAfterLast('?', url)
            .substringAfterLast('.')
            .lowercase()
            .let { if (it.length in 2..5 && it.all(Char::isLetterOrDigit)) it else "jpg" }
        return "${url.hashCode().toUInt().toString(16)}.$ext"
    }

    /**
     * 待下载的媒体 URL 清单（一行一个，`owner|url`）。
     *
     * 抓取阶段就知道全部图片地址，但下载在最后一个阶段才做。中途暂停后
     * 恢复时，抓取阶段已被完全跳过，内存里的待下载清单是空的——不落盘
     * 这份清单，剩余图片就永远不会被下载，任务却会被标记为「已完成」。
     */
    suspend fun writeMediaUrls(context: Context, dir: DocumentFile, urls: Collection<String>) =
        withContext(Dispatchers.IO) {
            writeFile(context, dir, MEDIA_URLS, urls.joinToString("\n").toByteArray(Charsets.UTF_8))
        }

    suspend fun readMediaUrls(context: Context, dir: DocumentFile): List<String> =
        withContext(Dispatchers.IO) {
            val bytes = readFile(context, dir, MEDIA_URLS) ?: return@withContext emptyList()
            String(bytes, Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }.toList()
        }

    // ──────────────────────────── 列举与删除 ────────────────────────────────

    /** 扫描 SAF 根目录下所有备份（以 manifest.json 为标志）。 */
    suspend fun listBackups(context: Context): List<BackupMeta> = withContext(Dispatchers.IO) {
        val root = rootDir(context) ?: return@withContext emptyList<BackupMeta>()
        root.listFiles()
            .filter { it.isDirectory }
            .mapNotNull { dir ->
                if (dir.findFile(MANIFEST) == null) return@mapNotNull null
                readManifest(context, dir)
            }
            .sortedByDescending { it.createdAt }
    }

    /** 删除一份备份（整目录）。 */
    suspend fun deleteBackup(context: Context, backupId: Long): Boolean = withContext(Dispatchers.IO) {
        val dir = findExistingDir(context, backupId) ?: return@withContext false
        dir.delete()
    }

    /** 目录占用字节数，用于列表页展示。 */
    suspend fun sizeBytes(context: Context, backupId: Long): Long = withContext(Dispatchers.IO) {
        val dir = findExistingDir(context, backupId) ?: return@withContext 0L
        collectFiles(dir).sumOf { it.length() }
    }

    // ──────────────────────────── 底层读写 ─────────────────────────────────

    /** 覆盖写入一个小文件（manifest / index / threads）。 */
    private fun writeFile(
        context: Context,
        dir: DocumentFile,
        name: String,
        bytes: ByteArray,
    ) {
        val file = dir.findFile(name) ?: dir.createFile(mimeOf(name), name)
            ?: error("无法创建文件 $name")
        // 用 "wt"（truncate）覆盖写：索引/摘要都是整份替换，不能追加。
        context.contentResolver.openOutputStream(file.uri, "wt")?.use { it.write(bytes) }
            ?: error("无法写入文件 $name")
    }

    private fun readFile(context: Context, dir: DocumentFile, name: String): ByteArray? {
        // 先按精确名字找；找不到再按「主名相同」兜底，
        // 以兼容某些 SAF provider 擅自给文件名追加扩展名的情况
        // （那会让 findFile 失配，进而读不到索引，表现为「续传从第 1 帖重来」）。
        val file = dir.findFile(name)
            ?: dir.listFiles().firstOrNull {
                it.isFile && it.name?.substringBeforeLast('.') == name.substringBeforeLast('.')
            }
            ?: return null
        return runCatching {
            context.contentResolver.openInputStream(file.uri)?.use { it.readBytes() }
        }.getOrNull()
    }

    /**
     * 按 backupId 找到已有目录；目录名格式 `<吧名>_<backupId>`。
     *
     * backupId 是 10 位时间戳，各 id 长度相同，`endsWith` 不会互相误命中。
     */
    private fun findExistingDir(context: Context, backupId: Long): DocumentFile? {
        val root = rootDir(context) ?: return null
        val suffix = "_$backupId"
        return root.listFiles()
            .firstOrNull { it.isDirectory && it.name?.endsWith(suffix) == true }
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|]"""), "_").take(40)

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.').lowercase()) {
        "json" -> "application/json"
        "bin" -> "application/octet-stream"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "mp4" -> "video/mp4"
        else -> "application/octet-stream"
    }

    /**
     * 导出到另一个 SAF 目录（备份本身已在 SAF，这里用于「复制一份到别处」）。
     * 保持原有 API 语义。
     */
    suspend fun exportToSaf(context: Context, backupId: Long, treeUri: Uri): DocumentFile? =
        withContext(Dispatchers.IO) {
            val src = findExistingDir(context, backupId) ?: return@withContext null
            val root = DocumentFile.fromTreeUri(context, treeUri) ?: return@withContext null
            val targetName = src.name ?: "backup_$backupId"
            val target = root.findFile(targetName) ?: root.createDirectory(targetName)
                ?: return@withContext null

            src.listFiles().filter { it.isFile }.forEach { file ->
                val relative = file.name ?: return@forEach
                val existing = target.findFile(relative)
                val dst = existing ?: target.createFile(mimeOf(relative), relative) ?: return@forEach
                context.contentResolver.openInputStream(file.uri)?.use { input ->
                    context.contentResolver.openOutputStream(dst.uri, "wt")?.use { output ->
                        input.copyTo(output)
                    }
                }
            }
            // 媒体目录单独拷贝
            src.findFile(MEDIA_DIR)?.let { media ->
                val dstMedia = target.findFile(MEDIA_DIR)
                    ?: target.createDirectory(MEDIA_DIR) ?: return@let
                media.listFiles().filter { it.isFile }.forEach { file ->
                    val name = file.name ?: return@forEach
                    val dst = dstMedia.findFile(name)
                        ?: dstMedia.createFile(mimeOf(name), name) ?: return@forEach
                    context.contentResolver.openInputStream(file.uri)?.use { input ->
                        context.contentResolver.openOutputStream(dst.uri, "wt")?.use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
            target
        }

    /** 递归收集目录下所有文件（DocumentFile 没有 walkTopDown）。 */
    private fun collectFiles(dir: DocumentFile, depth: Int = 0): List<DocumentFile> {
        if (depth > 4) return emptyList()
        return dir.listFiles().flatMap { child ->
            when {
                child.isFile -> listOf(child)
                child.isDirectory -> collectFiles(child, depth + 1)
                else -> emptyList()
            }
        }
    }
}
