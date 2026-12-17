package com.huanchengfly.tieba.post.utils.forumbackup

import kotlinx.coroutines.delay
import kotlin.random.Random

/**
 * 请求节奏控制器：模拟用户高速滑动。
 *
 * ## 模型
 *
 * 「突发 + 冷却」：
 * - 连续发起 [burstSize] 次请求（默认 10），期间不等待；
 * - 然后随机等待 `[delayMin, delayMax]` 秒（默认 1~3 秒）；
 * - 循环。
 *
 * 用户的描述是「1 秒约 10 条，然后等待约 2 秒」——
 * 10 和 1 秒都是平均值，用「突发 N 次再冷却」实现最贴近。
 *
 * ## 首屏豁免
 *
 * 帖子正文 + 第一页评论属于「点进帖子立刻看到」的内容，
 * 由 [acquireFirstScreen] 标记后不参与计数与等待。
 *
 * ## 暂停条件
 *
 * 连续 [maxConsecutiveFailures] 次空响应或异常 → 触发暂停回调。
 * 由调用方（[ForumBackupEngine]）负责把任务置为 AUTO_PAUSED。
 */
class RequestPacer(
    burstSize: Int = DEFAULT_BURST_SIZE,
    delayMinSeconds: Double = DEFAULT_DELAY_MIN,
    delayMaxSeconds: Double = DEFAULT_DELAY_MAX,
    private val maxConsecutiveFailures: Int = DEFAULT_MAX_FAILURES,
    private val random: Random = Random.Default,
) {
    /**
     * 参数可变：备份中途允许用户调整节奏。
     *
     * 用 `@Volatile` 是因为更新来自 UI 线程、读取发生在引擎的 IO 协程里。
     * 单次读写的可见性由 volatile 保证；`update()` 里先校验再赋值，
     * 保证写入的永远是一组自洽的参数（不会出现 min > max 的中间态）。
     */
    @Volatile
    private var burstSize: Int = burstSize

    @Volatile
    private var delayMinSeconds: Double = delayMinSeconds

    @Volatile
    private var delayMaxSeconds: Double = delayMaxSeconds

    init {
        require(burstSize > 0) { "burstSize 必须大于 0" }
        require(delayMinSeconds >= 0) { "delayMin 不能为负" }
        require(delayMaxSeconds >= delayMinSeconds) { "delayMax 必须不小于 delayMin" }
    }

    /**
     * 更新节奏参数，**立即生效**（下一次 [beforeRequest] 就按新值计算）。
     *
     * 非法组合（如 min > max）会被就地纠正而不是抛异常：这是用户在
     * 备份中途调参，不该因为一次误操作让整个备份崩掉。
     */
    fun update(
        burstSize: Int = this.burstSize,
        delayMinSeconds: Double = this.delayMinSeconds,
        delayMaxSeconds: Double = this.delayMaxSeconds,
    ) {
        val fixedBurst = burstSize.coerceAtLeast(1)
        val fixedMin = delayMinSeconds.coerceAtLeast(0.0)
        // 上限不得小于下限，否则 nextDelayMs 会算出负数
        val fixedMax = delayMaxSeconds.coerceAtLeast(fixedMin)
        this.burstSize = fixedBurst
        this.delayMinSeconds = fixedMin
        this.delayMaxSeconds = fixedMax
    }

    private var burstCounter = 0
    private var consecutiveFailures = 0

    /** 本次备份累计请求数，用于进度展示。 */
    var totalRequests: Int = 0
        private set

    /** 累计等待时长（毫秒），便于统计。 */
    var totalWaitedMs: Long = 0
        private set

    /**
     * 在发起一次**常规**请求前调用。
     *
     * 若已完成一整轮突发，会挂起随机冷却时长。
     * 调用方应在网络请求成功后调用 [onSuccess]、失败后调用 [onFailure]。
     *
     * 注意：若此刻正在冷却中，[update] 改的新参数**不会缩短这一次等待**，
     * 而是从下一次冷却开始生效。刻意如此——中途打断 `delay` 会让节奏变得
     * 忽快忽慢，反而更容易被判定为异常流量。
     */
    suspend fun beforeRequest() {
        if (burstSize > 0 && burstCounter >= burstSize) {
            val waitMs = nextDelayMs()
            totalWaitedMs += waitMs
            delay(waitMs)
            burstCounter = 0
        }
        burstCounter++
        totalRequests++
    }

    /** 首屏请求（正文 + 第一页）不计入突发计数，也不触发冷却。 */
    fun markFirstScreen() {
        // 首屏后重置计数，让后续请求从新一轮突发开始，
        // 避免「首屏刚结束就立刻冷却」。
        burstCounter = 0
    }

    /** 请求成功且**有内容**时调用：清零失败计数。 */
    fun onSuccess() {
        consecutiveFailures = 0
    }

    /**
     * 请求返回空内容或抛异常时调用。
     *
     * @return true 表示已连续失败达到阈值，调用方应立即暂停备份。
     */
    fun onFailure(): Boolean {
        consecutiveFailures++
        return consecutiveFailures >= maxConsecutiveFailures
    }

    /** 手动重置（恢复备份时调用）。 */
    fun reset() {
        burstCounter = 0
        consecutiveFailures = 0
    }

    val currentConsecutiveFailures: Int
        get() = consecutiveFailures

    private fun nextDelayMs(): Long {
        val seconds = if (delayMaxSeconds <= delayMinSeconds) {
            delayMinSeconds
        } else {
            delayMinSeconds + random.nextDouble() * (delayMaxSeconds - delayMinSeconds)
        }
        return (seconds * 1000).toLong().coerceAtLeast(0)
    }

    companion object {
        /** 一轮突发内连续请求数。 */
        const val DEFAULT_BURST_SIZE = 10

        /** 冷却等待下限（秒），取自 AmberPost 的 `request_delay_min`。 */
        const val DEFAULT_DELAY_MIN = 1.0

        /** 冷却等待上限（秒），取自 AmberPost 的 `request_delay_max`。 */
        const val DEFAULT_DELAY_MAX = 3.0

        /** 连续失败阈值。 */
        const val DEFAULT_MAX_FAILURES = 3
    }
}
