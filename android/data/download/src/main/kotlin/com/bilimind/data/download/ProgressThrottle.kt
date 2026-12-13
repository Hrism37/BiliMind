package com.bilimind.data.download

/**
 * 整体进度的节流闸门：**每 200ms 一次，或者进度前进满 1%**，两个条件满足任一就放行。
 *
 * ## 为什么需要它
 *
 * 一个 200MB 的音频按 64KiB 的 buffer 读，全程会触发约 3200 次进度回调。
 * 如果每次都写 Room，等于 3200 次磁盘事务 + 3200 次 UI 重组，中端机上会明显卡顿，
 * 而且 SQLite 的写入放大让「下载」这件事被自己的进度记录拖慢。
 * 但反过来只按时间节流的话，**下载特别快时进度条会跳 15% 一格**，观感很差；
 * 只按百分比节流的话，最后 1% 可能卡很久不动（因为剩余字节不足 1%），
 * 用户会以为卡死。所以取「时间 OR 百分比」的双条件。
 *
 * ## 为什么不用 Kotlin 的 `throttleFirst` / Flow 操作符
 *
 * 这里不是 Flow，是回调式写入路径，套一层 Flow 只会增加一个 channel 和一次
 * 协程切换，还得额外管生命周期。一个带 `@Volatile` 的比较判断就够，
 * 而且**必须**够便宜——它会被每 64KiB 调一次。
 *
 * ## 线程安全
 *
 * `lastEmitMillis` / `lastEmitBytes` 用 `@Volatile`：只被「多个下载块的 IO 线程」
 * 并发调用，但不能保证同一时刻只有一个线程。放行判断本身允许轻微 race
 * （极端并发下可能多放行一两次），代价是多写一两次数据库；
 * 用锁保证互斥反而会让 4 个下载线程在这个几乎无意义的地方排队。
 * 这是**故意的**：节流是「性能优化」不是「正确性约束」，不该为它付锁的代价。
 *
 * @param totalBytes 文件总字节数。<=0 时退化为只按时间节流（长度未知的场景）。
 * @param intervalMillis 最小发车间隔，默认 200ms。
 * @param percentStep 最小进度台阶（百分比），默认 1.0 表示每 1% 放行一次。
 * @param clock 可注入的时钟，单测用假时间驱动，不依赖真实 `Thread.sleep`。
 */
internal class ProgressThrottle(
    private val totalBytes: Long,
    private val intervalMillis: Long = DEFAULT_INTERVAL_MILLIS,
    private val percentStep: Double = DEFAULT_PERCENT_STEP,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    @Volatile
    private var lastEmitMillis: Long = Long.MIN_VALUE

    @Volatile
    private var lastEmitBytes: Long = -1L

    /**
     * 判断这次进度是否值得上报。
     *
     * 副作用：**放行时会更新内部时间戳与字节数**，所以调用方不要「先问后判」
     * 重复调用——问一次就消耗掉这次机会。
     */
    fun shouldEmit(downloadedBytes: Long): Boolean {
        val now = clock()
        // 第一次调用永远放行：否则 UI 要等到 200ms 后才看到第一个 0% 之外的数字，
        // 期间用户面对的是一个「没反应」的界面。
        if (lastEmitBytes < 0L) {
            lastEmitMillis = now
            lastEmitBytes = downloadedBytes
            return true
        }

        val intervalPassed = now - lastEmitMillis >= intervalMillis
        val percentPassed = if (totalBytes <= 0L) {
            false
        } else {
            // 用 Double 算百分比：totalBytes 可能是几百 MB，先乘 100 会溢出 Int，
            // 用 Long 也仍有溢出风险（4GB*100），Double 的精度对 1% 的判断绰绰有余。
            val lastPercent = lastEmitBytes.toDouble() / totalBytes.toDouble() * 100.0
            val nowPercent = downloadedBytes.toDouble() / totalBytes.toDouble() * 100.0
            nowPercent - lastPercent >= percentStep
        }

        if (intervalPassed || percentPassed) {
            lastEmitMillis = now
            lastEmitBytes = downloadedBytes
            return true
        }
        return false
    }

    companion object {
        /** 200ms：人眼对进度条的更新频率感知阈值大约在这里，再密就是浪费。 */
        const val DEFAULT_INTERVAL_MILLIS: Long = 200L

        /** 1%：屏幕宽度 360dp 时 1% 约 3.6dp，已经是肉眼可见的一格。 */
        const val DEFAULT_PERCENT_STEP: Double = 1.0
    }
}

/**
 * 一个按时间放行的简单闸门。
 *
 * 与 [ProgressThrottle] 的区别：它**不看进度量**，只保证「两次放行至少间隔 interval」。
 * 用在「逐块进度落库」上——这个动作只在进程被杀、需要续传时才有价值，
 * 1 秒粒度足以把损失控制在 1 秒的下载量以内，没必要更密。
 *
 * 同样故意不加锁：多线程下最多多写一两次，不影响正确性。
 */
internal class TimeGate(
    private val intervalMillis: Long,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    @Volatile
    private var lastAllowMillis: Long = Long.MIN_VALUE

    /** 放行返回 true，并记录本次时间；否则返回 false。 */
    fun allow(): Boolean {
        val now = clock()
        if (lastAllowMillis == Long.MIN_VALUE || now - lastAllowMillis >= intervalMillis) {
            lastAllowMillis = now
            return true
        }
        return false
    }
}
