package com.huanchengfly.tieba.post.utils.forumbackup

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.huanchengfly.tieba.post.models.backup.BackupMeta
import com.huanchengfly.tieba.post.models.backup.BackupPhase
import com.huanchengfly.tieba.post.models.backup.BackupState
import com.huanchengfly.tieba.post.services.ForumBackupService
import com.huanchengfly.tieba.post.utils.appPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 整吧备份任务管理器。
 *
 * 负责创建任务、启动/暂停、删除，并对外暴露运行状态。
 *
 * 与分片存储版的区别：任务状态不再存在 SQLite，而是每个备份目录下的
 * `manifest.json`。所以这里所有读写都通过 [ForumBackupStorage] 完成，
 * 私有目录不留任何数据。
 */
object ForumBackupManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _running = MutableStateFlow<Long?>(null)

    /** 当前正在执行的 backupId；null 表示空闲。 */
    val running: StateFlow<Long?> = _running.asStateFlow()

    private val _progress = MutableStateFlow<LatestProgress?>(null)

    /** 最近一次进度事件，供 UI 展示。 */
    val progress: StateFlow<LatestProgress?> = _progress.asStateFlow()

    private var currentJob: Job? = null

    /**
     * 当前运行中的节奏控制器。
     *
     * 备份中途修改节奏参数时，由 [updateTaskSettings] 直接改这个实例，
     * 下一次请求就按新值走，不需要重启任务。
     */
    @Volatile
    private var activePacer: RequestPacer? = null

    /**
     * 当前运行中的引擎，用于把「过滤开关」等设置推给它。
     *
     * 与 [activePacer] 分开持有是因为两者生命周期不同：pacer 在建引擎时创建，
     * 引擎则在 run() 全程存活。设置项要能改到正在跑的那一轮。
     */
    @Volatile
    private var activeEngine: ForumBackupEngine? = null

    // ── 通知点击 → 重新打开进度窗口 ────────────────────────────────────────

    /**
     * 当前有哪个页面的进度窗口正在展示某个备份。
     *
     * 用计数而不是布尔：理论上可能同时有两个页面持有同一任务的窗口
     * （吧页与备份管理页都在返回栈里、都弹了框），计数能避免先关的那个
     * 把后者的登记一起抹掉。
     */
    private val progressViewers = HashMap<Long, Int>()

    private val _viewedBackupIds = MutableStateFlow<Set<Long>>(emptySet())

    /** 正在被某个页面展示进度窗口的备份 id。 */
    val viewedBackupIds: StateFlow<Set<Long>> = _viewedBackupIds.asStateFlow()

    private val _openProgressRequest = MutableStateFlow<Long?>(null)

    /**
     * 「请打开这个备份的进度窗口」请求。
     *
     * 点击备份通知时由 [MainActivityV2] 写入，仍停留在组合里的
     * `BackupManagePage` 会消费它并弹出进度框。
     */
    val openProgressRequest: StateFlow<Long?> = _openProgressRequest.asStateFlow()

    /** 某个页面开始展示该备份的进度窗口。 */
    @Synchronized
    fun beginWatchingProgress(backupId: Long) {
        progressViewers[backupId] = (progressViewers[backupId] ?: 0) + 1
        _viewedBackupIds.value = progressViewers.keys.toSet()
    }

    /** 某个页面不再展示该备份的进度窗口。 */
    @Synchronized
    fun stopWatchingProgress(backupId: Long) {
        val count = progressViewers[backupId] ?: return
        if (count <= 1) progressViewers.remove(backupId) else progressViewers[backupId] = count - 1
        _viewedBackupIds.value = progressViewers.keys.toSet()
    }

    /**
     * 请求打开某备份的进度窗口。
     *
     * **已经打开时直接忽略**：用户点通知只是想把应用调回前台，
     * 不该把已经开着的窗口再弹一遍。
     *
     * @return true 表示没有任何页面在展示它，调用方应导航到备份管理页
     *         让窗口真正被打开（进程刚被系统杀掉时就是这种情况）
     */
    @Synchronized
    fun requestOpenProgress(backupId: Long): Boolean {
        if ((progressViewers[backupId] ?: 0) > 0) return false
        _openProgressRequest.value = backupId
        return true
    }

    /**
     * 消费一次打开请求。
     *
     * 必须「认领后清除」，否则同一个请求会被反复消费，
     * 表现为窗口关了又自己弹出来。
     */
    @Synchronized
    fun consumeOpenProgressRequest(backupId: Long): Boolean {
        if (_openProgressRequest.value != backupId) return false
        _openProgressRequest.value = null
        return true
    }

    /**
     * 备份中途调整任务属性，**立即生效**并落盘到 manifest。
     *
     * 覆盖：请求节奏（连发数 / 冷却范围）与「跳过水经验帖」开关。
     * 只影响正在运行的任务；未在运行时也允许改（下次启动会用新值），
     * 因为用户可能想先改好再开始。
     */
    suspend fun updateTaskSettings(
        context: Context,
        backupId: Long,
        burstSize: Int,
        delayMin: Float,
        delayMax: Float,
        skipWaterExp: Boolean,
        skipHugeThreads: Boolean,
        maxFloors: Int,
    ) {
        val min = delayMin.coerceAtLeast(0f)
        val max = delayMax.coerceAtLeast(min)
        val burst = burstSize.coerceAtLeast(1)

        // 运行时：直接改活跃实例，下一次请求/下一帖即生效
        activePacer?.update(
            burstSize = burst,
            delayMinSeconds = min.toDouble(),
            delayMaxSeconds = max.toDouble(),
        )
        activeEngine?.updateFilters(
            skipWaterExp = skipWaterExp,
            skipHugeThreads = skipHugeThreads,
            maxFloors = maxFloors,
        )

        // 落盘：下次恢复沿用新值
        val dir = ForumBackupStorage.backupDir(context, backupId) ?: return
        val meta = ForumBackupStorage.readManifest(context, dir) ?: return
        ForumBackupStorage.writeManifest(
            context,
            dir,
            meta.copy(
                burstSize = burst,
                delayMin = min,
                delayMax = max,
                skipWaterExpThreads = skipWaterExp,
                skipHugeThreads = skipHugeThreads,
                maxFloors = maxFloors,
                updatedAt = System.currentTimeMillis() / 1000,
            ),
        )
    }

    /**
     * 清除部分失败帖的记录，让它们回到待抓清单。
     *
     * ## 为什么需要
     *
     * 失败帖会被记入 `BackupMeta.failedThreads`，续跑时直接跳过，避免每轮
     * 都撞在同一批帖上。但那是「暂时」跳过——用户可能修好了网络、或者
     * 服务端风控已解除，此时需要把它们放回去重试。
     *
     * @param threadIds 要重试的帖子；传 null 表示全部重试
     * @return 仍在失败清单里的条数
     */
    suspend fun clearFailedThreads(
        context: Context,
        backupId: Long,
        threadIds: Collection<Long>? = null,
    ): Int {
        val dir = ForumBackupStorage.backupDir(context, backupId) ?: return 0
        val meta = ForumBackupStorage.readManifest(context, dir) ?: return 0
        val current = meta.failedThreads.orEmpty()
        val remaining = if (threadIds == null) {
            emptyList()
        } else {
            val ids = threadIds.toHashSet()
            current.filterNot { it.threadId in ids }
        }
        ForumBackupStorage.writeManifest(
            context,
            dir,
            meta.copy(
                failedThreads = remaining,
                updatedAt = System.currentTimeMillis() / 1000,
            ),
        )
        return remaining.size
    }

    /**
     * 把某份备份的列表状态重置为「未扫完」，下次继续会从头重扫列表。
     *
     * ## 为什么需要用户可撤销
     *
     * 「列表是否扫完整」是引擎推断出来的结论，推断可能出错——比如服务端
     * 当时恰好深页返回空、或用户在预算耗尽时停了。用户看到备份结果后
     * 可能有更可靠的判断（比如对照网页版发现少了很多帖）。
     *
     * 所以这个状态必须**可见、可撤销**：重置 `listPage` 与 `listComplete`，
     * 已抓的正文与索引完全不动（续跑照样按差集跳过），只是重新收集列表。
     */
    suspend fun resetListState(context: Context, backupId: Long) {
        val dir = ForumBackupStorage.backupDir(context, backupId) ?: return
        val meta = ForumBackupStorage.readManifest(context, dir) ?: return
        ForumBackupStorage.writeManifest(
            context,
            dir,
            meta.copy(
                listPage = 0,
                listComplete = false,
                phase = BackupPhase.LIST_THREADS,
                failedPages = emptyList(),
                updatedAt = System.currentTimeMillis() / 1000,
            ),
        )
    }

    /**
     * 新建一份备份任务。
     *
     * @return 新建的 backupId（= 创建时间戳，秒）
     */
    suspend fun createTask(
        context: Context,
        forumName: String,
        forumId: Long = 0L,
        useLogin: Boolean = true,
        withAvatar: Boolean = false,
        burstSize: Int = 10,
        delayMin: Float = 1.0f,
        delayMax: Float = 3.0f,
        skipWaterExpThreads: Boolean = true,
        skipHugeThreads: Boolean = true,
        maxFloors: Int = FloorLimitFilter.DEFAULT_MAX_FLOORS,
    ): Long {
        require(ForumBackupStorage.isConfigured(context)) { "未设置整吧备份目录" }

        val now = System.currentTimeMillis() / 1000L
        // 同一秒内重复创建时递增进位，避免目录名冲突
        var backupId = now
        while (ForumBackupStorage.backupDir(context, backupId) != null) {
            backupId++
        }

        val meta = BackupMeta(
            id = backupId,
            forumName = forumName,
            forumId = forumId,
            createdAt = now,
            updatedAt = now,
            state = BackupState.IDLE,
            phase = BackupPhase.LIST_THREADS,
            useLogin = useLogin,
            withAvatar = withAvatar,
            withImages = true,
            burstSize = burstSize,
            delayMin = delayMin,
            delayMax = delayMax,
            skipWaterExpThreads = skipWaterExpThreads,
            skipHugeThreads = skipHugeThreads,
            maxFloors = maxFloors,
        )
        ForumBackupStorage.createBackupDir(context, backupId, meta)
        return backupId
    }

    /**
     * 启动（或继续）某份备份。
     *
     * 同时只允许一个任务运行——多个备份并发会成倍放大请求量，容易触发风控。
     *
     * @param listOnly 只跑「收集帖子列表」阶段，结束即停（状态置 PAUSED），
     *                 不自动进入正文抓取。供用户独立控制扫描过程。
     * @param intent 本次运行的意图。**必须由调用方显式声明**：
     *               重试失败帖与继续备份是两件事，前者绝不能重扫列表，
     *               否则几万帖的列表会被无谓地重跑几小时。
     */
    fun start(
        context: Context,
        backupId: Long,
        listOnly: Boolean = false,
        intent: BackupIntent = BackupIntent.CONTINUE,
    ) {
        val previous = currentJob
        currentJob = null
        _running.value = backupId

        // 拉起前台服务：由它持有唤醒锁并常驻通知。
        // 备份动辄几小时，没有前台服务的话应用进后台就会被冻结、
        // 熄屏后 CPU 休眠还会让冷却 delay 变得不稳定。
        runCatching { ForumBackupService.start(context, backupId) }

        // 请求加入电池优化白名单。已在白名单时 requestIgnore() 内部直接返回，
        // 所以每次 start 调用都没有副作用；不在白名单时才弹系统对话框。
        // 放这里而不是放各个 UI 入口，是为了覆盖全部启动路径（新建/继续/重试）。
        runCatching { BatteryOptimizationUtil.requestIgnore(context) }

        currentJob = scope.launch {
            // 先等上一轮真正结束（含它 catch 里的索引落盘）。
            // 只 cancel 不 join 的话，新一轮可能在旧索引尚未写盘时就去读，
            // 于是读到的还是上一轮开始时的内容 —— 表现为「从第 1 帖重抓」。
            if (previous != null) {
                previous.cancel()
                runCatching { previous.join() }
            }
            try {
                val dir = ForumBackupStorage.backupDir(context, backupId)
                    ?: error("备份目录不存在: $backupId")
                val meta = ForumBackupStorage.readManifest(context, dir)
                    ?: error("备份清单不存在: $backupId")

                // 节奏参数以任务元数据为准，恢复时沿用同一套
                val pacer = RequestPacer(
                    burstSize = meta.burstSize.coerceAtLeast(1),
                    delayMinSeconds = meta.delayMin.toDouble(),
                    delayMaxSeconds = meta.delayMax.toDouble(),
                )
                // 注册给 updateTaskSettings()，让备份中途调参能立刻作用到这个实例
                activePacer = pacer
                val engine = ForumBackupEngine(
                    context = context,
                    dir = dir,
                    metaId = backupId,
                    pacer = pacer,
                )
                // 注册给 updateTaskSettings()，让中途改的过滤开关立刻生效
                activeEngine = engine
                engine.run(
                    onProgress = { p -> _progress.value = LatestProgress(backupId, p) },
                    listOnly = listOnly,
                    intent = intent,
                )
            } catch (_: CancellationException) {
                // 用户暂停：引擎已写 PAUSED
            } catch (t: Throwable) {
                runCatching {
                    val dir = ForumBackupStorage.backupDir(context, backupId)
                    val meta = dir?.let { ForumBackupStorage.readManifest(context, it) }
                    if (dir != null && meta != null && meta.state != BackupState.AUTO_PAUSED) {
                        ForumBackupStorage.writeManifest(
                            context,
                            dir,
                            meta.copy(state = BackupState.FAILED, lastError = t.message),
                        )
                    }
                }
            } finally {
                if (_running.value == backupId) _running.value = null
                // 任务结束就摘掉引用，避免 updateTaskSettings 改到已废弃的实例
                activePacer = null
                activeEngine = null
            }
        }
    }

    /**
     * 暂停：取消协程，引擎会把状态写成 PAUSED 并落盘。
     *
     * **必须等落盘真正完成**再返回。`cancel()` 只是投递取消信号，
     * 引擎 catch 里的 `persistOnInterrupt()`（写索引/摘要）是之后才跑的。
     * 若用户暂停后立刻点「继续」，新一轮会在索引尚未写盘时就去读它，
     * 结果读到的是旧内容 —— 表现为「从第 1 帖重新抓」，而 manifest 里的
     * threadDone 却是有值的，看起来像进度丢失。
     */
    suspend fun pauseAndWait() {
        val job = currentJob
        currentJob = null
        _running.value = null
        job?.cancel()
        // join 会等 job 的 finally 与 catch 里的 NonCancellable 落盘全部跑完
        runCatching { job?.join() }
    }

    /** 暂停（不等待落盘）。仅供不需要立即续跑的场合使用。 */
    fun pause() {
        currentJob?.cancel()
        currentJob = null
        _running.value = null
    }

    /**
     * 请求跳过当前正在抓取的那一帖。
     *
     * 用户看到某帖长时间没进展（服务端卡住、楼层翻不完）时手动触发。
     * 引擎会在下一次翻页/翻楼时退出该帖，并把它记进失败清单（原因「手动跳过」），
     * 之后可在「未备份成功的帖子」里单独重试。
     *
     * @return false 表示没有正在运行的任务，或当前没有正在抓取的帖
     */
    fun skipCurrentThread(): Boolean =
        activeEngine?.requestSkipCurrent() ?: false

    fun isRunning(backupId: Long): Boolean = _running.value == backupId

    /** 进度事件包装，带 backupId 便于 UI 过滤。 */
    data class LatestProgress(
        val backupId: Long,
        val event: ForumBackupEngine.Progress,
    )

    suspend fun meta(context: Context, backupId: Long): BackupMeta? {
        val dir = ForumBackupStorage.backupDir(context, backupId) ?: return null
        return ForumBackupStorage.readManifest(context, dir)
    }

    /**
     * 找一个「同吧、尚未完成」的备份，用于续传而不是重开一份。
     *
     * 判定用 [BackupState.isResumable]，即一切非 COMPLETED 的状态。
     * 多个候选时取最近更新的一份——用户上次真正动过的那个。
     *
     * @param excludeIds 排除的任务 id（用户刚选「重新开始」的那些：它们仍是
     *                   暂停状态，不排除的话下次又会提示续传它们）
     */
    suspend fun findResumable(
        context: Context,
        forumName: String,
        excludeIds: Set<Long> = emptySet(),
    ): BackupMeta? =
        listAll(context)
            .asSequence()
            .filter { it.forumName == forumName && it.state.isResumable }
            .filter { it.id !in excludeIds }
            .sortedByDescending { it.updatedAt }
            .firstOrNull()

    /** 列出全部备份。 */
    suspend fun listAll(context: Context): List<BackupMeta> =
        ForumBackupStorage.listBackups(context)

    /** 删除一份备份（整目录）。 */
    suspend fun delete(context: Context, backupId: Long) {
        if (_running.value == backupId) pause()
        ForumBackupStorage.deleteBackup(context, backupId)
    }

    /** 打开一份备份的目录，供离线页读取。 */
    suspend fun openDir(context: Context, backupId: Long): DocumentFile? =
        ForumBackupStorage.backupDir(context, backupId)

    /** 阶段的中文描述，供 UI 直接展示。 */
    fun phaseLabel(phase: BackupPhase): String = when (phase) {
        BackupPhase.LIST_THREADS -> "收集帖子列表"
        BackupPhase.FETCH_POSTS -> "抓取正文与楼中楼"
        BackupPhase.DOWNLOAD_IMAGES -> "下载图片"
        BackupPhase.DONE -> "已完成"
    }
}
