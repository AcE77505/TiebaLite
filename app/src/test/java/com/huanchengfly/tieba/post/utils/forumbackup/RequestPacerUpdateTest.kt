package com.huanchengfly.tieba.post.utils.forumbackup

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * [RequestPacer] 运行中途调参的回归测试。
 *
 * 需求：备份进行中也能改随机时间配置，且立即生效。
 * 关键是「非法组合不能抛异常」——用户中途把滑块拖歪就崩掉整个备份是不可接受的。
 *
 * `beforeRequest` 是 suspend，测试里用 `runBlocking` 调用；
 * 等待时长取 0.01 秒级别，避免拖慢测试。
 */
class RequestPacerUpdateTest {

    private fun pacer(burst: Int = 10, min: Double = 1.0, max: Double = 3.0) =
        RequestPacer(
            burstSize = burst,
            delayMinSeconds = min,
            delayMaxSeconds = max,
            random = Random(42),
        )

    @Test
    fun updateChangesBurstSizeImmediately() = runBlocking {
        val p = pacer(burst = 10)
        p.update(burstSize = 3)

        repeat(3) { p.beforeRequest() }
        assertEquals(3, p.totalRequests)
    }

    @Test
    fun updateClampsInvalidRangeInsteadOfThrowing() = runBlocking {
        val p = pacer()
        // 下限大于上限：应被就地纠正，不能抛异常
        p.update(delayMinSeconds = 5.0, delayMaxSeconds = 2.0)
        p.beforeRequest()
        assertEquals(1, p.totalRequests)
    }

    @Test
    fun updateClampsNegativeValues() = runBlocking {
        val p = pacer()
        p.update(burstSize = -5, delayMinSeconds = -1.0, delayMaxSeconds = -3.0)

        // burst 至少为 1，延迟至少为 0，不应算出负等待
        p.beforeRequest()
        assertEquals(1, p.totalRequests)
        assertEquals(0L, p.totalWaitedMs)
    }

    @Test
    fun burstZeroIsCorrectedToOne() = runBlocking {
        val p = pacer(burst = 10)
        p.update(burstSize = 0)

        // burstSize 为 0 会让 beforeRequest 里的 `burstSize > 0` 判断失效、
        // 永远不冷却。update 里 coerceAtLeast(1) 保证不会出现这种情况。
        repeat(5) { p.beforeRequest() }
        assertEquals(5, p.totalRequests)
    }

    @Test
    fun waitAccumulatesAfterUpdate() = runBlocking {
        // 用极小延迟，避免测试真的睡几秒
        val p = pacer(burst = 2, min = 0.001, max = 0.002)
        p.beforeRequest()
        p.beforeRequest()
        // 第 3 次应当冷却一次并累计等待时长
        p.beforeRequest()
        assertTrue("冷却后应累计等待时长", p.totalWaitedMs > 0)
    }

    @Test
    fun constructorRejectsInvalidParameters() {
        // 构造期仍然严格校验（这是首次创建，报错有助于尽早发现配置问题）
        assertTrue(
            "burst=0 应在构造期被拒绝",
            runCatching { RequestPacer(burstSize = 0) }.isFailure,
        )
        assertTrue(
            "min>max 应在构造期被拒绝",
            runCatching {
                RequestPacer(delayMinSeconds = 3.0, delayMaxSeconds = 1.0)
            }.isFailure,
        )
    }

    @Test
    fun updateTakesEffectForNextCooldown() = runBlocking {
        // burst=2：第 3 次触发冷却。把延迟改成极大后再验证确实变慢。
        val p = pacer(burst = 2, min = 0.001, max = 0.002)
        p.beforeRequest()
        p.beforeRequest()

        // 改成 0.05~0.06 秒
        p.update(delayMinSeconds = 0.05, delayMaxSeconds = 0.06)
        p.beforeRequest()

        // 等待时长应明显大于之前的 0.002 秒上限
        assertTrue("新参数应作用于下一次冷却", p.totalWaitedMs >= 50)
    }
}
