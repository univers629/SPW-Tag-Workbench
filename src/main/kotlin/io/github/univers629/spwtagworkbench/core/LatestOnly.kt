// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.core

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 「只保留最新值」的投递闸门。
 *
 * 播放位置这类高频回调一次启用里会来很多次，而界面任何时候只需要最后那个值。
 * 为每个事件各排一次主线程任务，代价与事件数成正比：事件密集时排队、积压、
 * 还会把一堆已经过期位置依次算一遍。这里把「次数」压成「一次」：
 *
 * ```kotlin
 * if (!gate.offer(ms)) return                    // 已有一次投递在排队，值已被最新值覆盖
 * postOnMain { gate.take()?.let { use(it) } }    // 取走的是此刻最新的那个值
 * ```
 *
 * [offer] 与 [take] 都是无锁操作，可从任意线程调用（回调线程与主线程各用一半）。
 */
internal class LatestOnly<T : Any> {
    private val latest = AtomicReference<T?>(null)
    private val scheduled = AtomicBoolean(false)

    /**
     * 记下最新值，并回答「是否该由调用方安排一次投递」。
     *
     * 返回 `false` 表示已经有一次投递在排队：值照旧更新，
     * 排队那次取走时看到的就是这个最新值，不必再排。
     */
    fun offer(item: T): Boolean {
        latest.set(item)
        return scheduled.compareAndSet(false, true)
    }

    /** 取走最新值并允许下一次投递；没有待投递的值时返回 `null`。 */
    fun take(): T? {
        scheduled.set(false)
        return latest.getAndSet(null)
    }

    /**
     * 丢弃待投递的值并复位闸门。
     *
     * 停用后主线程投递会被取消，闸门会一直停在「已安排」；
     * 重新启用前必须复位，否则新实例永远收不到位置更新。
     */
    fun reset() {
        latest.set(null)
        scheduled.set(false)
    }
}
