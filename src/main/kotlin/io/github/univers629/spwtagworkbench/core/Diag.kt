// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.core

import java.io.File
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 诊断日志。
 *
 * 运行时没有调试通道，只能靠文件：日志写到插件数据目录的 diag.log，
 * 用于判断 Hook 是否注册、材质是否可用、动画锚点是否拿到。
 * 只记关键节点，不刷屏。
 *
 * **写入是异步的**：[log] / [logOnce] 只把整行推进有界队列就返回，
 * 由一条 daemon 线程落盘。转场日志、逐源检索日志都是热路径，
 * 以前同步写文件会在 60fps 下变成每秒几十次 open/write/close。
 * 队列满时丢弃并计数，并在下一条成功写入时补一行说明——
 * 宁可丢日志，也不能让界面卡在磁盘 I/O 上。
 *
 * **轮转**：文件超过 [MAX_BYTES] 时改名 `diag.log.1` 再新建，只保留一份历史。
 * 以前只在 [session] 处截断，长会话里单文件会一直膨胀；
 * 现在每次真正落盘前都检查，任意时刻都不会越过上限太多。
 *
 * 进程退出时由 shutdown hook 同步写完残留行；hook 里**不再新建线程**，
 * 只置关停标记 + 唤醒写线程 + 有限等待，避免退出阶段死锁。
 */
object Diag {
    private const val MAX_BYTES = 256 * 1024L

    /** 待写队列上限（约 4096 行）。 */
    private const val QUEUE_CAPACITY = 4096

    /** 写线程等新行的超时：既让队列几乎实时落盘，也让关停标记能被及时看到。 */
    private const val WAIT_MS = 200L

    /** shutdown 时等待写线程收尾的上限，避免拖住 JVM 退出。 */
    private const val JOIN_MS = 2000L

    /** 历史文件名后缀：`diag.log` 轮转成 `diag.log.1`。 */
    private const val ROTATED_SUFFIX = ".1"
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")

    private val file: File? by lazy {
        PluginEnv.dataDir?.resolve("diag.log")
    }

    val path: String get() = file?.absolutePath ?: "<unavailable>"

    /** 队列与文件写入共用一把锁：入队、出队、落盘同序，flush 时不会把日志写乱。 */
    private val lock = ReentrantLock()

    /** 有新行可写（或已关停）时唤醒写线程。 */
    private val notEmpty = lock.newCondition()

    /** 待写行（已带时间戳与换行）。 */
    private val pending = ArrayDeque<String>(QUEUE_CAPACITY)

    /** 写线程：首次入队时创建，daemon，进程退出不阻塞。 */
    private var worker: Thread? = null

    /** 因队列满被丢弃的行数，全部在 [lock] 内读写。 */
    private var dropped = 0

    /** 写盘失败次数（磁盘满、文件被占用等），同样补记成一行。 */
    private var writeFailures = 0

    /** 当前文件已写字节数；-1 表示还没读过盘上的实际大小。 */
    private var written = -1L

    /** 关停标记：置位后不再接受新行，写线程写完残留行即退出。 */
    private var closed = false

    /** shutdown hook 只装一次。 */
    private var hookInstalled = false

    /**
     * 开一个新会话：写一行分隔头，并重置「只记一次」与「变化才记」的记忆。
     *
     * 与以前不同，这里**不再截断文件**：轮转由写线程按 [MAX_BYTES] 处理，
     * 会话头只是一条普通的队列行，顺序仍和旧日志对得上。
     */
    fun session(header: String) {
        if (file == null) return
        enqueue("\n===== $header @ ${LocalTime.now().format(timeFmt)} =====\n")
        // 新会话重置转场记忆：同一进程内重新启用插件时，首个值要能记下来
        resetOnChange()
        synchronized(once) { once.clear() }
    }

    fun log(message: String) {
        if (file == null) return
        // 时间戳取调用时刻，而不是落盘时刻：异步写不能改变日志的先后与时间
        enqueue("${stamp()}$message\n")
    }

    /** 行首时间戳，`HH:mm:ss.SSS` 后跟两个空格。 */
    private fun stamp(): String = "${LocalTime.now().format(timeFmt)}  "

    /** 只记一次的事件，避免每帧刷日志。 */
    private val once = mutableSetOf<String>()

    fun logOnce(
        key: String,
        message: String,
    ) {
        // 保持旧签名：参数已经是求值好的字符串，直接委托给惰性版本
        logOnceLazy(key) { message }
    }

    /**
     * 先判重、再求值：[logOnce] 的惰性版本，供热路径使用。
     *
     * 调用点常把整串拼在参数里（`"clip=$clip anchor=$anchor"`），
     * 即便这次已经被判重跳过，字符串也白拼了一次；传 lambda 后只有真的要写时才构造消息。
     */
    inline fun logOnceLazy(
        key: String,
        message: () -> String,
    ) {
        if (markOnce(key)) log(message())
    }

    /**
     * [logOnceLazy] 的判重入口。
     *
     * 单独抽出来是因为公开的 inline 函数只能调用 public 或 `@PublishedApi internal` 成员。
     */
    @PublishedApi
    internal fun markOnce(key: String): Boolean = synchronized(once) { once.add(key) }

    /** 上次记录过的值，供 [logOnChange] 比对。 */
    private val lastValue = mutableMapOf<String, Any?>()

    /**
     * 值**发生变化**时才记一行。首次调用即记录。
     *
     * 用于状态转场：这类事件按帧求值，直接 log 会刷屏，而 [logOnce] 又只能看首个值，
     * 转场（如「不透明 → 透明」）反而看不到。
     */
    fun logOnChange(
        key: String,
        value: Any?,
        message: (Any?) -> String,
    ) {
        synchronized(lastValue) {
            val previous = lastValue[key]
            if (previous == value && lastValue.containsKey(key)) return
            lastValue[key] = value
        }
        log(message(value))
    }

    /** 清掉 [logOnChange] 的记忆，使下次调用必定记录。 */
    private fun resetOnChange() {
        synchronized(lastValue) { lastValue.clear() }
    }

    /**
     * 读回最近 [maxLines] 行日志，供插件内的「日志」面板显示。
     *
     * 日志是异步写的，所以这里**先把队列里没落盘的行同步写完**再读文件，
     * 否则点开面板看不到刚发生的事件（顺序也靠这把锁保证）。
     *
     * 只取尾部：日志可能已经几 MB，全量读进来会把界面拖住。
     * 读失败返回空列表，不抛异常——日志面板本身不该因为日志出问题而崩。
     */
    fun tail(maxLines: Int = 800): List<String> {
        val f = file ?: return emptyList()
        flush()
        if (!f.isFile) return emptyList()
        return runCatching {
            // 读最后 128KB 已足够覆盖 maxLines 行，避免整份文件进内存
            val length = f.length()
            val maxBytes = 128 * 1024L
            val start = (length - maxBytes).coerceAtLeast(0L)
            java.io.RandomAccessFile(f, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray((length - start).toInt())
                raf.readFully(buf)
                String(buf, Charsets.UTF_8)
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .toList()
                    .takeLast(maxLines)
            }
        }.getOrDefault(emptyList())
    }

    /** 清空日志文件（面板上的「清空」按钮）。 */
    fun clear() {
        val f = file ?: return
        lock.withLock {
            // 先把在途日志写完再截断：否则清空之后旧队列内容还会「回填」
            drainLocked()
            runCatching {
                f.parentFile?.mkdirs()
                f.writeText("")
            }
            written = 0L
        }
        synchronized(once) { once.clear() }
        resetOnChange()
    }

    /** 同步把队列里等待的行写完。只在 [tail] / [clear] / 退出时调用，热路径不要用。 */
    private fun flush() {
        if (file == null) return
        lock.withLock { drainLocked() }
    }

    /** 入队一行。队列满就丢弃并计数，绝不阻塞调用线程。 */
    private fun enqueue(line: String) {
        lock.withLock {
            if (closed) return
            if (pending.size >= QUEUE_CAPACITY) {
                dropped++
                return
            }
            pending.addLast(line)
            ensureWorkerLocked()
            notEmpty.signal()
        }
    }

    /** 首次入队时创建写线程并挂 shutdown hook；调用方必须持有 [lock]。 */
    private fun ensureWorkerLocked() {
        if (worker == null) {
            worker = Thread({ writerLoop() }, "spw-diag-writer").apply {
                // daemon：JVM 退出不等它，残留行交给 shutdown hook 同步写完
                isDaemon = true
                start()
            }
        }
        if (!hookInstalled) {
            hookInstalled = true
            runCatching {
                Runtime.getRuntime().addShutdownHook(Thread({ shutdown() }, "spw-diag-flush"))
            }
        }
    }

    /**
     * 写线程主循环：等通知 → 把队列里现有的行一次写完。
     *
     * 文件 I/O 全程持锁，代价是 flush 会等一次写盘；换来的是严格的写入顺序。
     */
    private fun writerLoop() {
        while (true) {
            lock.withLock {
                if (pending.isEmpty() && !closed) {
                    // 等待超时只是为了让关停标记能被看到，不影响正常入队（入队会 signal）
                    runCatching { notEmpty.await(WAIT_MS, TimeUnit.MILLISECONDS) }
                }
                drainLocked()
                if (pending.isEmpty() && closed) return
            }
        }
    }

    /** 把 [pending] 全部写进文件；调用方必须持有 [lock]。 */
    private fun drainLocked() {
        val f = file ?: return
        if (pending.isEmpty() && dropped == 0 && writeFailures == 0) return
        // 队列已空、只是来补写「失败说明」的一轮：这轮再写不进去就不再重试，避免空转刷屏
        val reportingOnly = pending.isEmpty()
        val sb = StringBuilder(pending.size * 64)
        if (dropped > 0) {
            // 丢弃计数补记成一行，读日志的人才知道中间缺了内容
            sb.append(stamp())
            sb.append("queue: 待写队列已满（上限 $QUEUE_CAPACITY 行），丢弃 $dropped 行\n")
            dropped = 0
        }
        if (writeFailures > 0) {
            val failures = writeFailures
            sb.append(stamp())
            sb.append("disk: 上次写盘失败 $failures 次\n")
            writeFailures = 0
        }
        while (pending.isNotEmpty()) sb.append(pending.removeFirst())
        val ok = appendLocked(f, sb)
        // 整批丢了才记账：下一批成功时会补一行说明
        if (!ok && !reportingOnly) writeFailures++
    }

    /**
     * 追加一段文本；调用方必须持有 [lock]。
     *
     * 超过 [MAX_BYTES] 先轮转再写，所以新的一段总是落在新文件的开头附近。
     * 返回是否真的写进去了。
     */
    private fun appendLocked(
        f: File,
        text: CharSequence,
    ): Boolean {
        if (text.isEmpty()) return true
        f.parentFile?.mkdirs()
        if (written < 0) written = runCatching { f.length() }.getOrDefault(0L)
        val bytes = text.toString().toByteArray(Charsets.UTF_8)
        val rotate = written > 0 && written + bytes.size > MAX_BYTES
        return runCatching {
            if (rotate) rotateLocked(f)
            f.appendBytes(bytes)
        }.onSuccess {
            written += bytes.size
        }.isSuccess
    }

    /** 把当前文件改名成 `diag.log.1`（旧的直接覆盖），随后从空文件重新开始。 */
    private fun rotateLocked(f: File) {
        runCatching {
            val history = File(f.parentFile, f.name + ROTATED_SUFFIX)
            history.delete()
            // 改名失败（被占用）就退回截断：历史文件丢了，但日志不能断
            if (!f.renameTo(history)) f.writeText("")
        }
        written = 0L
    }

    /**
     * 退出前收尾：置关停标记、唤醒写线程、同步写完残留行。
     *
     * 由 shutdown hook 调用。这里**不新建线程**（JVM 正在关闭，新线程未必起得来），
     * 只做有限等待；写线程是 daemon，即使等不到也不会拖住退出。
     */
    private fun shutdown() {
        lock.withLock {
            closed = true
            notEmpty.signalAll()
            drainLocked()
        }
        runCatching { worker?.join(JOIN_MS) }
    }
}
