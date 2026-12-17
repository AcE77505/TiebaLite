package com.huanchengfly.tieba.post.services

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.huanchengfly.tieba.post.MainActivityV2
import com.huanchengfly.tieba.post.R
import com.huanchengfly.tieba.post.models.backup.BackupState
import com.huanchengfly.tieba.post.pendingIntentFlagImmutable
import com.huanchengfly.tieba.post.ui.common.theme.utils.ThemeUtils
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupEngine
import com.huanchengfly.tieba.post.utils.forumbackup.ForumBackupManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 整吧备份的前台服务。
 *
 * ## 为什么需要它
 *
 * 一个吧的备份动辄几小时（4 万帖的列表阶段就要跑很久，正文更是按天算）。
 * 如果只在 Activity 的协程里跑：
 *
 * - 应用退到后台，系统随时可能冻结进程或回收，任务无声中断；
 * - 屏幕熄灭后 CPU 进入深度休眠，`delay()` 的冷却时间会被拉长甚至不触发；
 * - 用户完全不知道后台在干什么（没有通知）。
 *
 * 前台服务解决三件事：**进程优先级**（不被轻易杀）、**唤醒锁**
 * （熄屏也继续跑）、**可见通知**（随时知道进度）。
 *
 * ## 与 ForumBackupManager 的分工
 *
 * 真正的抓取逻辑仍在 `ForumBackupManager` 的协程里，本服务只负责
 * 「告诉系统我们在干活」：持有唤醒锁、维护通知、在任务结束时自行收尾。
 * 这样业务代码不用关心 Android 的后台限制。
 *
 * ## 唤醒锁
 *
 * 用 `PARTIAL_WAKE_LOCK`（只保 CPU，不亮屏），并且在任务结束时
 * **务必释放**——否则会持续耗电。`stopSelf()` 之前统一释放。
 */
class ForumBackupService : android.app.Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * 服务自己的协程作用域。
     *
     * 必须是 var：收尾时 cancel() 会让它永久失效，而服务实例可能被系统复用
     * （stopSelf 后再次 start 不一定会走构造函数），所以 onCreate 里每次重建。
     */
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var watchJob: Job? = null

    /**
     * 观察 Manager.running 的协程。
     *
     * 必须单独持有：`onStartCommand` 可能被调用多次（重新开始任务时），
     * 若每次都新起一个「running 变 null 就收尾」的观察者，它们会重复
     * 改写通知、重复 stopSelf。
     */
    private var runningJob: Job? = null

    /** 上次推给通知的文案，用于去重。 */
    private var lastNotifiedText: String? = null

    /** 上次推送时间（elapsedRealtime），用于限速。 */
    private var lastNotifyAt: Long = 0L

    /** 当前服务正在跟踪的备份 id，用于通知点击回跳。 */
    private var currentBackupId: Long = 0L

    /** 是否已进入前台（避免重复 stopForeground）。 */
    private var isForeground: Boolean = false

    override fun onCreate() {
        super.onCreate()
        // 每次创建都重建作用域：上一次 stopSelfSafely() 已经把它 cancel 了
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        createNotificationChannel()
        acquireWakeLock()
    }

    /**
     * 确保 [scope] 处于可用状态。
     *
     * `stopSelfSafely()` 里 `scope.cancel()` 是永久性的：`stopSelf()` 之后
     * 系统可能复用同一个 Service 实例接新的 start，那时 `onCreate` 不会再跑，
     * 直接 launch 会立刻被取消（表现为新一轮任务完全没有通知更新）。
     */
    private fun ensureScopeAlive() {
        if (scope.coroutineContext[Job]?.isActive == true) return
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 上一轮收尾时 cancel 过 scope（stopSelf 之后实例可能还没销毁），
        // 此时直接 launch 会立刻被取消——表现是「第二次启动没有任何通知更新」。
        ensureScopeAlive()

        if (intent?.action == ACTION_STOP) {
            // 用户在通知里点「暂停」：走 Manager 的暂停，让它把状态写对。
            //
            // 不在这里直接 stopSelfSafely()：暂停的落盘是异步的，
            // 立刻收尾会让通知停在「准备中」。交给下面那个观察 running
            // 的协程——它看到 running 变 null 时会先把终态写进通知，再收尾。
            ForumBackupManager.pause()
            if (watchJob == null && currentBackupId != 0L) {
                watchBackupProgress(currentBackupId)
            }
            return START_NOT_STICKY
        }

        val backupId = intent?.getLongExtra(EXTRA_BACKUP_ID, 0L) ?: 0L
        if (backupId != 0L) currentBackupId = backupId
        // 新任务（或重新开始）时清空文案去重状态：
        // 否则上一轮留下的文案可能把新一轮的首个进度事件当成「没变化」吞掉。
        lastNotifiedText = null

        // 必须尽快进入前台，否则 Android 12+ 会抛 ForegroundServiceStartNotAllowedException
        startAsForeground(
            title = getString(R.string.forum_backup_notification_title),
            text = getString(R.string.forum_backup_notification_preparing),
        )

        if (backupId != 0L) {
            watchBackupProgress(backupId)
        }
        return START_NOT_STICKY
    }

    /** 跟随 Manager 的进度刷新通知，任务结束后自行停止。 */
    private fun watchBackupProgress(backupId: Long) {
        watchJob?.cancel()
        watchJob = scope.launch {
            try {
                ForumBackupManager
                    .progress
                    .collect { latest ->
                        if (latest == null || latest.backupId != backupId) return@collect
                        val text = describe(latest.event)
                        // 节流：文案没变就不重推，且最小间隔 1 秒。
                        // 真机上原来每个进度事件都 notify，实测 0.5 秒一次刷屏，
                        // 既耗电也把日志冲干净（排查时很致命）。
                        if (text == lastNotifiedText) return@collect
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastNotifyAt < NOTIFY_MIN_INTERVAL_MS) return@collect
                        lastNotifiedText = text
                        lastNotifyAt = now
                        updateNotification(
                            title = getString(R.string.forum_backup_notification_title),
                            text = text,
                        )
                    }
            } catch (_: CancellationException) {
                // 正常取消
            }
        }

        // 任务结束（running 变为 null）时：先把**终态**写进通知，
        // 再退出前台并释放唤醒锁。
        //
        // 不能像以前那样直接 stopForeground(REMOVE)：那样通知会凭空消失，
        // 用户只看到「备份悄悄没了」，不知道是完成、暂停还是失败。
        runningJob?.cancel()
        runningJob = scope.launch {
            try {
                ForumBackupManager
                    .running
                    .collect { runningId ->
                        if (runningId == null) {
                            // 等一帧，让最后的进度事件先落到通知上
                            delay(300)
                            // 期间用户可能已经点了「继续」：那就别再写「已停止」，
                            // 也别把服务收掉——新任务正由同一个实例继续跑。
                            if (ForumBackupManager.running.value != null) return@collect
                            syncStoppedStateToNotification()
                            if (ForumBackupManager.running.value != null) return@collect
                            stopSelfSafely(keepNotification = true)
                        }
                    }
            } catch (_: CancellationException) {
            }
        }
    }

    /** 把进度事件翻成通知文案。 */
    private fun describe(event: ForumBackupEngine.Progress): String =
        when (event) {
            is ForumBackupEngine.Progress.Listing ->
                getString(R.string.forum_backup_notification_listing, event.collected)
            is ForumBackupEngine.Progress.FetchingThread ->
                if (event.current <= 0) {
                    getString(R.string.forum_backup_notification_fetching_start, event.total)
                } else {
                    getString(
                        R.string.forum_backup_notification_fetching,
                        event.doneBefore + event.current,
                        event.doneBefore + event.total,
                    )
                }
            is ForumBackupEngine.Progress.FetchingFloors ->
                getString(
                    R.string.forum_backup_notification_fetching,
                    event.doneBefore + event.index,
                    event.doneBefore + event.total,
                )
            is ForumBackupEngine.Progress.MediaProgress ->
                getString(R.string.forum_backup_notification_media, event.current, event.total)
            is ForumBackupEngine.Progress.ThreadRetrying ->
                getString(R.string.forum_backup_notification_retrying, event.attempt)
            is ForumBackupEngine.Progress.ThreadSkipped ->
                getString(R.string.forum_backup_notification_skipped)
            is ForumBackupEngine.Progress.FailedThreadsSummary ->
                getString(R.string.forum_backup_notification_failed_summary, event.count)
            is ForumBackupEngine.Progress.Finished ->
                getString(R.string.forum_backup_notification_done)
            is ForumBackupEngine.Progress.ListStagePaused ->
                getString(R.string.forum_backup_notification_list_paused)
            is ForumBackupEngine.Progress.ListStoppedOnEmptyStreak ->
                getString(R.string.forum_backup_notification_list_paused)
            else -> getString(R.string.forum_backup_notification_preparing)
        }

    /**
     * 任务停止后把**停止状态**同步到通知。
     *
     * 之前任务一结束就 `stopForeground(REMOVE)`，通知凭空消失，用户看不出
     * 是完成、手动暂停、连续失败自动暂停还是彻底失败。这里读 manifest 的
     * 终态，换成对应文案并去掉「进行中」标记，让通知变成一条可点开的回执。
     */
    private suspend fun syncStoppedStateToNotification() {
        val backupId = currentBackupId
        var title = getString(R.string.forum_backup_notification_title)
        var text = getString(R.string.forum_backup_notification_stopped)
        if (backupId != 0L) {
            // 暂停/失败是**异步落盘**的：Manager.pause() 只是投递取消信号，
            // 引擎要先把索引与摘要写完才把 state 改成 PAUSED。
            // 读得太早会拿到 RUNNING，通知就会退化成含糊的「备份已停止」。
            var meta = runCatching { ForumBackupManager.meta(this, backupId) }.getOrNull()
            var waited = 0L
            while (meta?.state == BackupState.RUNNING && waited < STOP_STATE_WAIT_MS) {
                delay(STOP_STATE_POLL_MS)
                waited += STOP_STATE_POLL_MS
                meta = runCatching { ForumBackupManager.meta(this, backupId) }.getOrNull()
            }
            if (meta != null) {
                title = meta.forumName.ifBlank { title }
                text = when (meta.state) {
                    BackupState.COMPLETED -> {
                        val failed = meta.failedThreads.orEmpty().size
                        if (failed > 0) {
                            getString(R.string.forum_backup_notification_completed_with_failed, failed)
                        } else {
                            getString(R.string.forum_backup_notification_completed)
                        }
                    }
                    BackupState.AUTO_PAUSED ->
                        getString(
                            R.string.forum_backup_notification_auto_paused,
                            meta.lastError.orEmpty(),
                        )
                    BackupState.FAILED ->
                        getString(
                            R.string.forum_backup_notification_failed,
                            meta.lastError.orEmpty(),
                        )
                    BackupState.PAUSED ->
                        getString(R.string.forum_backup_notification_paused, meta.threadDone)
                    else ->
                        getString(R.string.forum_backup_notification_stopped)
                }
            }
        }
        pushNotification(title = title, text = text, ongoing = false)
    }

    // ──────────────────────────── 前台与通知 ─────────────────────────────

    private fun startAsForeground(title: String, text: String) {
        val notification = buildNotification(title = title, text = text, ongoing = true).build()
        // androidx 的 ServiceCompat 会按 SDK 版本选择正确的重载，
        // specialUse 需在 manifest 里声明过才能用
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                0,
            )
        }
        isForeground = true
    }

    private fun updateNotification(title: String, text: String) {
        pushNotification(title = title, text = text, ongoing = true)
    }

    /** 统一的推送入口：`ongoing` 决定是否常驻、是否带「暂停」按钮。 */
    private fun pushNotification(
        title: String,
        text: String,
        ongoing: Boolean,
    ) {
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        runCatching {
            NotificationManagerCompat.from(this)
                .notify(
                    NOTIFICATION_ID,
                    buildNotification(title, text, ongoing).build(),
                )
        }
    }

    /**
     * 构建通知。
     *
     * 点击后回跳：带上 [ACTION_OPEN_PROGRESS] 与 backupId，由
     * `MainActivityV2` 重新打开进度窗口（已经打开时会忽略）。
     *
     * @param ongoing 进行中的通知（常驻、带「暂停」按钮）；false 表示
     *                任务已停止的回执——不留常驻、不带暂停、点击自动消失。
     */
    private fun buildNotification(
        title: String,
        text: String,
        ongoing: Boolean,
    ): NotificationCompat.Builder {
        val openProgress = PendingIntent.getActivity(
            this,
            REQUEST_OPEN_PROGRESS,
            Intent(this, MainActivityV2::class.java).apply {
                // NEW_TASK：服务上下文起 Activity 必需；
                // SINGLE_TOP：应用已在栈里时复用，不重建界面。
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                action = ACTION_OPEN_PROGRESS
                // backupId 必须放进 **data** 而不是 extra：
                //
                // PendingIntent 复用只比较 `Intent.filterEquals`，它**不看 extras**。
                // 用固定 requestCode + 只改 extra 的话，第二次任务会拿到第一次
                // 缓存的 PendingIntent，点开永远是旧 backupId（切换任务后点通知
                // 会打开错误的备份，甚至打不开）。
                data = Uri.parse("$DATA_SCHEME://$currentBackupId")
                putExtra(EXTRA_BACKUP_ID, currentBackupId)
            },
            pendingIntentFlagImmutable(),
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSubText(getString(R.string.title_forum_backup_progress))
            .setSmallIcon(R.drawable.ic_oksign)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setSilent(true)
            .setShowWhen(false)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openProgress)
            .apply {
                // 只有「还在跑」才需要暂停按钮
                if (ongoing) {
                    val stopIntent = PendingIntent.getService(
                        this@ForumBackupService,
                        REQUEST_STOP,
                        Intent(this@ForumBackupService, ForumBackupService::class.java)
                            .setAction(ACTION_STOP),
                        pendingIntentFlagImmutable(),
                    )
                    addAction(0, getString(R.string.btn_pause_backup), stopIntent)
                }
            }
            .setColor(ThemeUtils.getColorByAttr(this, R.attr.colorPrimary))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.forum_backup_notification_channel),
            // LOW：不发声、不弹横幅，但常驻状态栏
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.forum_backup_notification_channel_desc)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    // ──────────────────────────── 唤醒锁 ────────────────────────────────

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "$packageName:forum-backup",
        ).apply {
            // 非引用计数：多次 acquire 不会叠加，避免忘记配对释放
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    /** 统一收尾：退前台、放锁、停自己。任何路径都应走这里。 */
    private fun stopSelfSafely(keepNotification: Boolean = false) {
        releaseWakeLock()
        watchJob?.cancel()
        runningJob?.cancel()
        scope.cancel()
        if (isForeground) {
            // DETACH：保留通知（任务结束后的回执），只撤销「前台服务」这个身份。
            // 否则 REMOVE 会把刚写好的终态通知一起抹掉。
            ServiceCompat.stopForeground(
                this,
                if (keepNotification) {
                    ServiceCompat.STOP_FOREGROUND_DETACH
                } else {
                    ServiceCompat.STOP_FOREGROUND_REMOVE
                },
            )
            isForeground = false
        }
        stopSelf()
    }

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        watchJob?.cancel()
        runningJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "forum_backup"
        private const val NOTIFICATION_ID = 3001

        const val ACTION_STOP = "com.huanchengfly.tieba.post.action.STOP_FORUM_BACKUP"

        /**
         * 点击通知：重新打开该备份的进度窗口。
         *
         * 由 `MainActivityV2` 处理——若该备份的进度窗口已经开着就忽略，
         * 否则导航到备份管理页把它打开。
         */
        const val ACTION_OPEN_PROGRESS =
            "com.huanchengfly.tieba.post.action.OPEN_FORUM_BACKUP_PROGRESS"

        /** 备份 id（ACTION_OPEN_PROGRESS 的载荷，也是启动服务的参数）。 */
        const val EXTRA_BACKUP_ID = "backup_id"

        /**
         * 通知点击 Intent 的 data scheme。
         *
         * 用 data 携带 backupId 是为了让不同任务的 PendingIntent 真正区分开
         * （`filterEquals` 不含 extras）；同时它也在 manifest 的 `tblite` 之外，
         * 自成一套，不会被误当成深链。
         */
        const val DATA_SCHEME = "tblite-backup"

        private const val REQUEST_OPEN_PROGRESS = 100
        private const val REQUEST_STOP = 101

        /** 通知最小刷新间隔：进度文本变化再快也不超过 1 秒一次。 */
        private const val NOTIFY_MIN_INTERVAL_MS = 1000L

        /**
         * 任务结束后等待 manifest 落成终态的上限。
         *
         * 暂停/失败要先写完索引与摘要才改 state，读得太早会拿到 RUNNING，
         * 通知只能退化成含糊的「备份已停止」。
         */
        private const val STOP_STATE_WAIT_MS = 5000L

        /** 轮询 manifest 终态的间隔。 */
        private const val STOP_STATE_POLL_MS = 250L

        /** 启动（或更新）备份前台服务。 */
        fun start(context: Context, backupId: Long) {
            val intent = Intent(context, ForumBackupService::class.java)
                .putExtra(EXTRA_BACKUP_ID, backupId)
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
