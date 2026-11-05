// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.backend.replaygain

import io.github.univers629.spwtagworkbench.backend.audio.ReplayGainScanner
import io.github.univers629.spwtagworkbench.backend.model.TagField
import io.github.univers629.spwtagworkbench.backend.model.TagPatch
import io.github.univers629.spwtagworkbench.backend.model.Track
import io.github.univers629.spwtagworkbench.backend.model.WriteOutcome
import io.github.univers629.spwtagworkbench.backend.write.AudioTagWriter
import io.github.univers629.spwtagworkbench.core.Diag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 回放增益的完整流程：**测量 → 换算 → 写标签**。
 *
 * 三件事分工明确：
 * - [ReplayGainScanner] 解码 + 测响度（BASS → libebur128）
 * - 本对象把结果翻成 ReplayGain 2.0 的四个标签值
 * - [AudioTagWriter] 落盘（各容器的标签体系由它分派）
 *
 * ## 写哪几个键
 *
 * 规范固定四个：`REPLAYGAIN_TRACK_GAIN` / `_TRACK_PEAK` / `_ALBUM_GAIN` / `_ALBUM_PEAK`。
 * **不写 `REPLAYGAIN_REFERENCE_LOUDNESS`** —— 规范明确把它标记为「有害」：
 * 标准只有一个参考目标（−18 LUFS），改参考应当在播放器侧做，
 * 写进文件反而会让不同工具对同一份数据理解不一致。
 *
 * ## 单曲与专辑的关系
 *
 * - 单曲：只算音轨增益，不碰专辑键（专辑增益要整张一起测才有意义）
 * - 专辑：逐条测音轨 + 整张合并测专辑，一次把四个键都写下
 *
 * ## 取消与超时
 *
 * 解码循环是阻塞的、没有挂起点，外层 `withTimeoutOrNull` **拦不住**它
 * （`TimeoutSemanticsProbeTest` 有实测）。因此超时/取消要两头一起做：
 * 外层负责到点取消，[ReplayGainScanner.scan] 的 `isActive` 负责让循环真的停下来。
 * 无论走哪条路径（正常 / 取消 / 超时 / 异常），[state] 都必须回到 [State.Idle]，
 * 不允许把界面留在「测量中」。
 */
object ReplayGainService {
    /**
     * 单次扫描的默认超时。
     *
     * 整首歌是**边解边测**的，远快于实时（实测约 30~60 倍），
     * 两分钟足够覆盖十来分钟的曲目；超时只用来兜住「解码卡死 / 网络盘抖动」。
     */
    const val SCAN_TIMEOUT_MS = 120_000L

    /**
     * 测量状态。
     *
     * 只描述「有没有在测」，不重复界面那套状态机；界面侧要把
     * [state]（或 [Outcome.cancelled]）当作复位依据，否则取消/超时后会停在「测量中」。
     */
    sealed interface State {
        data object Idle : State

        data class Measuring(
            val path: String,
            val progress: Float,
        ) : State
    }

    /** 当前测量状态；出口路径一律回到 [State.Idle]。 */
    @Volatile
    var state: State = State.Idle
        private set

    /** 一次测量 + 写入的结果。 */
    data class Outcome(
        val path: String,
        val scan: ReplayGainScanner.TrackScan,
        /** 标签写入结果；测量失败或取消时为 null。 */
        val write: WriteOutcome?,
        /** 整体是否成功（测量成功且写入成功）。 */
        val ok: Boolean,
        /** 失败原因；成功时为 null。 */
        val error: String?,
        /** 是否因取消/超时提前结束 —— 不是测量失败，界面应回到「未测量」。 */
        val cancelled: Boolean = false,
    )

    /**
     * 阻塞口径的测量 + 写入。
     *
     * 只写 `REPLAYGAIN_TRACK_GAIN` 与 `REPLAYGAIN_TRACK_PEAK`。
     * 专辑键需要把整张专辑当作一段音频合并测量，单曲流程拿不到，
     * 因此这里不产生专辑值 —— 文件里已有的专辑值原样保留，由读取侧展示。
     *
     * 没有协程上下文可用，超时只能折进 `isActive`：解码循环每块查一次，
     * 到点即返回取消结果。需要真正的外层超时请用 [scanTrackTimed]。
     *
     * @param truePeak true 用真实峰值（ITU-R BS.1770-4，慢约 4 倍）；
     *   ReplayGain 标签惯例用采样峰值
     * @param write 是否落盘；false 时只测不写（用于预览）
     * @param timeoutMs 扫描预算；`<= 0` 表示不设超时
     * @param isActive 取消点，返回 false 即提前收尾
     * @param onProgress 进度回调；放在最后，保留尾随 lambda 的写法
     */
    fun scanTrack(
        path: String,
        truePeak: Boolean = false,
        write: Boolean = true,
        refreshHost: Boolean = true,
        timeoutMs: Long = SCAN_TIMEOUT_MS,
        isActive: () -> Boolean = { true },
        onProgress: (Float) -> Unit = {},
    ): Outcome {
        val startNanos = System.nanoTime()
        val budgetNanos = if (timeoutMs > 0L) timeoutMs * 1_000_000L else Long.MAX_VALUE
        // 用「已耗时」比较而不是保存绝对截止点：nanoTime 的基准不确定，加法还可能溢出
        val withinBudget = { budgetNanos == Long.MAX_VALUE || System.nanoTime() - startNanos < budgetNanos }
        return measure(path, truePeak, write, refreshHost, onProgress) { isActive() && withinBudget() }
    }

    /**
     * 协程口径的测量 + 写入：外层 [withTimeoutOrNull] 到点取消，
     * 内层把 `isActive` 交给解码循环，让阻塞的解码真的停下来。
     *
     * @param timeoutMs 外层超时；`<= 0` 表示不设超时
     */
    suspend fun scanTrackTimed(
        path: String,
        truePeak: Boolean = false,
        write: Boolean = true,
        refreshHost: Boolean = true,
        timeoutMs: Long = SCAN_TIMEOUT_MS,
        isActive: () -> Boolean = { true },
        onProgress: (Float) -> Unit = {},
    ): Outcome {
        val limit = if (timeoutMs > 0L) timeoutMs else Long.MAX_VALUE
        val result =
            withTimeoutOrNull(limit) {
                withContext(Dispatchers.IO) {
                    // 这里的 isActive 属于 withTimeoutOrNull 的子作用域：
                    // 超时取消的就是它，解码循环下一轮立刻能看见
                    val scope = this
                    measure(path, truePeak, write, refreshHost, onProgress) { isActive() && scope.isActive }
                }
            }
        if (result != null) return result
        // 超时：不是测量失败，状态必须离开「测量中」
        abortState("扫描超时 ${limit}ms")
        return cancelledOutcome(path)
    }

    /**
     * 清除一首曲目的四个 ReplayGain 键。
     *
     * 传空值即删除（[AudioTagWriter] 对空值走删除分支）——
     * 这是「撤销响度数据」的唯一正确做法，写 0 会被播放器当作「增益为 0」而不是「没有数据」。
     */
    fun clear(
        path: String,
        refreshHost: Boolean = true,
    ): WriteOutcome {
        val patch = TagPatch()
        for (field in TagField.replayGainFields) patch.set(field, "")
        return AudioTagWriter.write(Track(id = "", path = path), patch, refreshHost = refreshHost)
    }

    // ── 内部：测量 + 状态复位 ────────────────────────────────────────────────

    /**
     * 测量 + 写入的唯一实现。
     *
     * 状态复位集中在 [abortState] 与 `finally` 兜底里：
     * 异常、取消、超时三条路径都先复位再返回/上抛，界面不会停在「测量中」。
     */
    private fun measure(
        path: String,
        truePeak: Boolean,
        write: Boolean,
        refreshHost: Boolean,
        onProgress: (Float) -> Unit,
        isActive: () -> Boolean,
    ): Outcome {
        state = State.Measuring(path, 0f)
        try {
            val scan =
                ReplayGainScanner.scan(
                    path = path,
                    truePeak = truePeak,
                    isActive = isActive,
                    onProgress = { progress ->
                        state = State.Measuring(path, progress)
                        onProgress(progress)
                    },
                )

            if (scan.cancelled) {
                // 取消/超时不是「测量失败」：不改写 scan，也不冒充错误
                abortState("扫描取消 ${fileName(path)}（已解码 ${scan.durationMs}ms）")
                return Outcome(
                    path = path,
                    scan = scan,
                    write = null,
                    ok = false,
                    error = scan.error,
                    cancelled = true,
                )
            }
            if (!scan.ok) {
                abortState("测量失败 ${fileName(path)}：${scan.error}")
                return Outcome(path = path, scan = scan, write = null, ok = false, error = scan.error)
            }
            if (!write) {
                // 只测不写：结果在返回值里，服务侧没有「测量中」要维持
                state = State.Idle
                return Outcome(path = path, scan = scan, write = null, ok = true, error = null)
            }

            val patch =
                TagPatch()
                    .apply {
                        set(TagField.ReplayGainTrackGain, scan.gainText())
                        set(TagField.ReplayGainTrackPeak, scan.peakText())
                    }
            val outcome = AudioTagWriter.write(Track(id = "", path = path), patch, refreshHost = refreshHost)
            if (!outcome.ok) {
                Diag.log("replaygain: 写标签失败 ${outcome.message}")
                abortState("写标签失败 ${fileName(path)}")
            } else {
                state = State.Idle
            }
            return Outcome(
                path = path,
                scan = scan,
                write = outcome,
                ok = outcome.ok,
                error = if (outcome.ok) null else outcome.message,
            )
        } catch (e: CancellationException) {
            // 协程被取消（离开页面 / 上层超时）：复位后继续上抛，取消语义不能吞掉
            abortState("扫描被取消 ${fileName(path)}")
            throw e
        } catch (t: Throwable) {
            abortState("扫描异常 ${fileName(path)} ${t.javaClass.simpleName}")
            val failed =
                ReplayGainScanner.TrackScan(
                    path = path,
                    error = "${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}",
                )
            return Outcome(path = path, scan = failed, write = null, ok = false, error = failed.error)
        } finally {
            // 兜底：任何漏掉的路径都不能把状态留在「测量中」
            if (state is State.Measuring) abortState("退出时仍在测量中 ${fileName(path)}")
        }
    }

    /** 取消/超时/异常的统一收尾：先复位状态，再留一条诊断。 */
    private fun abortState(reason: String) {
        state = State.Idle
        Diag.log("replaygain: $reason —— 状态复位为未测量")
    }

    /** 取消结果：`cancelled = true`，调用方据此回到「未测量」。 */
    private fun cancelledOutcome(path: String): Outcome =
        Outcome(
            path = path,
            scan = ReplayGainScanner.TrackScan.cancelled(path),
            write = null,
            ok = false,
            error = ReplayGainScanner.TrackScan.CANCELLED,
            cancelled = true,
        )

    /** 诊断里的短文件名：整条路径太长，日志里只留最后一段。 */
    private fun fileName(path: String): String = path.substringAfterLast('\\').substringAfterLast('/')
}
