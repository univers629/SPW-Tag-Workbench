// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.backend.net

import io.github.univers629.spwtagworkbench.core.Diag
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

/**
 * 全局网络闸门。
 *
 * 所有出站请求都必须经过这里，保证**同时最多 [MAX_CONCURRENT] 个在跑**。
 *
 * 为什么需要：
 * - 一次匹配会同时打 5~6 个源；封面页每源还要再下 2~3 张图，
 *   瞬时请求数能到 20 个，低配机器（4 核）直接被网络等待拖住；
 * - iTunes 官方限制约 20 次/分钟/IP，裸打批量匹配几首就会超限。
 *
 * 上限为什么是 8：
 * - 用户实机可能只有 4 个物理核，并发开满也吃不下；
 * - 8 个并发已经能覆盖「6 个源同时搜索」，再多只是排队。
 * [PEAK_LIMIT] 是硬上限，任何情况下都不允许超过 16。
 */
object NetGate {
    /**
     * 常规并发上限。
     *
     * 为什么是 12：
     * - 单次匹配最多 6 个源并发，8 够用；
     * - 但封面页是「4 个源 × 最多 6 张图并行下载」，峰值能到 24 个请求，
     *   8 会让图片排队，等到一张接一张地出，体验上就是「只有一张图」；
     * - 12 既能明显提速，又没到 [PEAK_LIMIT] 16 的极限，低配 4 核机器也吃得下。
     */
    const val MAX_CONCURRENT = 12

    /** 硬上限：绝对不允许超过这个值。 */
    const val PEAK_LIMIT = 16

    /** 等待许可的轮询时间片：太短空转费 CPU，太长取消响应迟钝。 */
    private const val ACQUIRE_POLL_MS = 25L

    private val permits = Semaphore(MAX_CONCURRENT, true)

    private val inFlight = AtomicInteger(0)
    private val peakSeen = AtomicInteger(0)
    private val totalRequests = AtomicLong(0)
    private val totalWaitMs = AtomicLong(0)

    /**
     * 在闸门内执行一次网络操作。
     *
     * 获取许可**可取消**：不再用阻塞的 `acquire()`，改成 `tryAcquire(时间片)` 轮询，
     * 每个时间片检查一次取消信号。
     *
     * 为什么必须改：协程取消**不会中断阻塞线程**，被取消的协程原本会一直卡在
     * `acquire()` 里，拿到许可后还要把一个早已没人要的请求完整跑完（既占并发又占
     * IO 线程），外层 `withTimeoutOrNull` 也拦不住它。
     *
     * @param isActive 取消判据，默认恒为 `true`（既有调用点行为不变）。
     *   协程侧传入 `{ coroutineContext.isActive }` 之类的判据后，排队等待才真正可放弃。
     * @throws CancellationException 等待期间被取消，或拿到许可时判据已失效
     *   （此时许可**已释放**，不会泄漏，也不会执行 block）。
     */
    fun <T> run(
        isActive: () -> Boolean = { true },
        block: () -> T,
    ): T {
        acquire(isActive)
        // 排队期间可能已经被取消：立刻核对，无效就归还许可，绝不白跑一次请求。
        if (!isActive()) {
            permits.release()
            throw CancellationException("网络请求已取消：拿到许可时已失效")
        }

        val now = inFlight.incrementAndGet()
        peakSeen.updateAndGet { prev -> maxOf(prev, now) }
        totalRequests.incrementAndGet()
        try {
            return block()
        } finally {
            inFlight.decrementAndGet()
            permits.release()
        }
    }

    /**
     * 可取消地获取一个许可。
     *
     * `tryAcquire` 每次最多等 [ACQUIRE_POLL_MS]，超时就回到循环顶部重新核对判据；
     * 因此最坏多花一个时间片就能停下，而不是无限期阻塞。
     * 线程被 `interrupt()` 时 `tryAcquire` 抛 `InterruptedException`（抛出时中断标志
     * 已被清除），一律按取消处理。
     */
    private fun acquire(isActive: () -> Boolean) {
        val waitStart = System.nanoTime()
        while (true) {
            if (!isActive()) throw CancellationException("网络请求已取消：等待许可时已失效")
            val acquired =
                try {
                    permits.tryAcquire(ACQUIRE_POLL_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    throw CancellationException("网络请求被中断")
                }
            if (acquired) {
                val waited = (System.nanoTime() - waitStart) / 1_000_000
                if (waited > 50) totalWaitMs.addAndGet(waited)
                return
            }
        }
    }

    /** 诊断用：当前并发、历史峰值、累计请求数、累计排队时间。 */
    fun snapshot(): String =
        "net: inflight=${inFlight.get()} peak=${peakSeen.get()}/$PEAK_LIMIT " +
            "total=${totalRequests.get()} waitTotal=${totalWaitMs.get()}ms"

    /** 把统计写进日志（排查限流时用）。 */
    fun logSnapshot(tag: String) {
        Diag.log("$tag ${snapshot()}")
    }
}
