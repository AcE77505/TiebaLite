package com.huanchengfly.tieba.post.utils.forumbackup

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * 电池优化白名单的请求。
 *
 * ## 为什么备份需要它
 *
 * Android 的 Doze / 应用待机会在熄屏一段时间后限制后台网络与 CPU。
 * 整吧备份要跑几小时、期间持续发请求，被限制后表现为：
 *
 * - 进度长时间不动（请求被挂起）
 * - 冷却 `delay()` 被拉长到远超设定值
 * - 甚至在没有任何错误的情况下任务被系统掐掉
 *
 * 后台服务 + 唤醒锁能撑住一时，但厂商 ROM（尤其 MIUI / EMUI）会额外
 * 做「后台应用管理」，只有加入电池优化白名单才真正可靠。
 *
 * ## 为什么不在启动时无脑弹
 *
 * 这是系统级弹窗，打断性很强。只在用户**主动开始备份**时询问一次，
 * 且已在白名单里就静默跳过。
 */
object BatteryOptimizationUtil {

    /** 是否已被排除在电池优化之外（即已加入白名单）。 */
    fun isIgnoring(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * 请求加入电池优化白名单。
     *
     * 用 `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 会弹系统原生对话框，
     * 用户点「允许」即生效，不需要跳设置页手动找。
     *
     * 部分 ROM 禁用或拦截该 Intent，此时退回到「电池优化设置列表」。
     *
     * @return true 表示成功拉起了某个界面；false 表示都没有可用的入口
     */
    @SuppressLint("BatteryLife")
    fun requestIgnore(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        if (isIgnoring(context)) return false

        // 首选：直接弹「是否允许忽略电池优化」
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            .setData(Uri.parse("package:${context.packageName}"))
        if (startSafely(context, direct)) return true

        // 退路：电池优化设置列表，让用户自己找到本应用
        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        return startSafely(context, fallback)
    }

    private fun startSafely(context: Context, intent: Intent): Boolean =
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            // 某些 ROM 声明了但实际不允许启动
            false
        }
}
