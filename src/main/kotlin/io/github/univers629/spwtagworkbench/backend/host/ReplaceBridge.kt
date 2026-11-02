// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.backend.host

/**
 * 替换体钩子的重装入口。
 *
 * `replaceComposable` 的句柄归 `MainPlugin` 所有，而「什么时候值得重装」由界面决定：
 * 宿主会在启动后丢弃替换体，宿主内容回到自绘，透明页面与窗口材质的前提随之消失。
 * 只有宽视图打开、且宿主内容此刻没有被接管时才值得把它装回去。
 */
object ReplaceBridge {
    /** 关闭旧句柄并重新注册替换体；插件未挂载时为 null。返回注册是否成功。 */
    @Volatile
    var reinstall: (() -> Boolean)? = null

    /**
     * 只关闭句柄。
     *
     * 用于「宿主进过组合但没走完」的情况：替身半途抛异常会留下空白的内容区，
     * 关掉句柄让宿主自绘比留着一个坏掉的替换安全。
     */
    @Volatile
    var close: (() -> Unit)? = null
}

/**
 * 一次展开内接管恢复的等待间隔（毫秒）。
 *
 * 间隔递增、最多三次：宿主哪个时刻重新组合内容区不受插件控制，
 * 装得太密只会反复注册钩子而没有收益。
 */
internal val REPLACE_RECOVERY_DELAYS_MS = longArrayOf(1_500L, 4_000L, 10_000L)

/** 每次重装后等宿主组合替换体的最长时间。 */
internal const val REPLACE_RECOVERY_PROBE_MS = 2_500L

/** 第 [attempt] 次（0 起）恢复尝试前的等待；超出次数返回 null，本次展开不再重试。 */
internal fun replaceRecoveryDelayMs(attempt: Int): Long? = REPLACE_RECOVERY_DELAYS_MS.getOrNull(attempt)
