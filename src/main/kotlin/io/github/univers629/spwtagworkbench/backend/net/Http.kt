// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.backend.net

import io.github.univers629.spwtagworkbench.core.Diag
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import kotlin.coroutines.cancellation.CancellationException

/**
 * HTTP 客户端（单例）。
 *
 * **只用 java.net.HttpURLConnection。**
 * 宿主是 jpackage 打包的裁剪运行时，实测不含 `java.net.http` 模块：
 * 此前用 JDK HttpClient 时，连异常类型 `HttpTimeoutException` 都会触发
 * NoClassDefFoundError，所有在线源立即失败。
 * HttpURLConnection 在 java.base 里，一定存在。
 *
 * 行为：连接/读取都有超时；网络类失败重试；4xx 不重试；中文参数正确编码；错误按类别区分。
 */
object Http {
    /** 请求结果。error 非空即失败。 */
    data class Response(
        val status: Int,
        val body: String,
        val error: String = "",
    ) {
        val ok: Boolean get() = error.isEmpty() && status in 200..299
    }

    /**
     * 一次 `Http.get`（含全部重试）的**总预算**，单位毫秒。
     *
     * 单次尝试的真实最坏耗时是 `connectTimeout + readTimeout`（[request] 里两者
     * 都设为同一个值），即 `2 × timeoutMs`；再加上重试次数，总最坏为
     * `2 × timeoutMs × (retries + 1)`。各音源显式传 7000 / 8000 / 9000，
     * 最坏会到 16~36 秒，远超任何合理的界面等待。
     *
     * **本常量是硬上限，由 [requestWithBudget] 统一执行**：每次尝试的上限取
     * `min(调用方要求, 剩余预算 / 2)`（除以 2 是给 connect 与 read 各留一半），
     * 因此总耗时被压在 [SOURCE_BUDGET_MS] 附近，不依赖调用方自觉。
     * `get` 之外的入口走同一条预算逻辑，各自的预算见 [POST_BUDGET_MS] / [IMAGE_BUDGET_MS]。
     *
     * 为什么不靠外层超时兜底：音源实现走 `HttpURLConnection` 的**阻塞 IO**，
     * 没有挂起点，`Aggregator` 的 `withTimeoutOrNull` **无法中断它**
     * —— 实测 `outer=300ms` 包住阻塞 900ms 时实际耗时 900ms 且正常返回。
     * 因此内层必须自己限时，外层超时只是「不再等待结果」，不是硬中断。
     *
     * 重试策略：首次快速失败（连接被重置、DNS 抖动、瞬时 5xx）时剩余预算充足，
     * 第二次尝试会真的跑；首次已耗时到预算下限时直接放弃，不再空等。
     */
    const val SOURCE_BUDGET_MS = 7000L

    /**
     * `postJson` / `postForm` 的**总预算**（含连接、发送、读取）。
     *
     * 这两个入口原本直接调 [request]，只设了单次的 `connectTimeout` / `readTimeout`，
     * 一次最坏 `2 × timeoutMs`（默认 10s 时就是 20s）。8.5s 与 [SOURCE_BUDGET_MS]
     * 同一量级，又给网易云 `cloudsearch/pc` 这类慢接口留了余量。
     */
    private const val POST_BUDGET_MS = 8500L

    /**
     * `getBytes`（封面下载）的**总预算**。
     *
     * 封面比 JSON 大，单次读取需要更长时间；但仍远小于原来「连接 9s + 读取 9s = 18s」
     * 的最坏耗时，队列里排队的候选图能更快轮到下一张。
     */
    private const val IMAGE_BUDGET_MS = 12000L

    /** 剩余预算低于此值就不再重试：一次注定来不及的尝试只会多等。 */
    private const val MIN_RETRY_BUDGET_MS = 1200L

    /**
     * 发起 GET。
     *
     * @param isActive 取消判据（**尾部参数，带默认值**：既有调用点不必改动）。
     *   在协程里调用时传 `{ coroutineContext.isActive }`，排队等闸门许可才真正可放弃；
     *   阻塞 IO 本身仍不可中断，但至少不会再「已经取消还给别人白跑一个请求」。
     */
    fun get(
        url: String,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 8000,
        retries: Int = 1,
        isActive: () -> Boolean = { true },
    ): Response =
        // 总预算与分片策略原样保留，实现下沉到 requestWithBudget（四个入口共用）
        requestWithBudget(
            url = buildUrl(url, query),
            method = "GET",
            body = null,
            headers = headers,
            timeoutMs = timeoutMs,
            budgetMs = SOURCE_BUDGET_MS,
            maxBytes = MAX_RESPONSE_BYTES,
            overflow = Overflow.TRUNCATE,
            retries = retries,
            isActive = isActive,
        ).toResponse()

    /** 下载二进制（封面用）。失败返回 null。 */
    fun getBytes(
        url: String,
        timeoutMs: Long = 10000,
        isActive: () -> Boolean = { true },
    ): ByteArray? {
        if (url.isBlank()) return null
        // 总预算 [IMAGE_BUDGET_MS]、不重试（与改动前一致），超限直接放弃而不是截断
        val raw =
            requestWithBudget(
                url = url,
                method = "GET",
                body = null,
                // 原来这条路径不设 Accept（默认 */*），显式写出来免得被 JSON 的默认头带偏
                headers = mapOf("Accept" to "image/*,*/*"),
                timeoutMs = timeoutMs,
                budgetMs = IMAGE_BUDGET_MS,
                maxBytes = MAX_IMAGE_BYTES,
                overflow = Overflow.ABANDON,
                retries = 0,
                isActive = isActive,
            )
        return when {
            raw.ok -> raw.body
            raw.oversize -> {
                Diag.log("http: 响应超过 ${MAX_IMAGE_BYTES / 1024 / 1024}MB，放弃 ${url.take(96)}")
                null
            }
            raw.status > 0 -> {
                Diag.log("http: 下载 HTTP ${raw.status} $url")
                null
            }
            else -> {
                Diag.log("http: 下载失败 ${raw.error}")
                null
            }
        }
    }

    /**
     * POST 表单。
     *
     * 网易云的 `cloudsearch/pc` 只接受 POST 表单（老的那个 GET 接口
     * 返回的 `album` 里只有 `picId` 没有 `picUrl`，取不到封面）。
     */
    fun postForm(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 10000,
        isActive: () -> Boolean = { true },
    ): Response = post(url, body, headers, timeoutMs, isActive)

    /** POST JSON 文本（QQ 的 musicu.fcg 要这样发）。 */
    fun postJson(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 10000,
        isActive: () -> Boolean = { true },
    ): Response = post(url, body, headers, timeoutMs, isActive)

    /** 两个 POST 入口共用的实现：总预算 [POST_BUDGET_MS]，不重试（与改动前一致）。 */
    private fun post(
        url: String,
        body: String,
        headers: Map<String, String>,
        timeoutMs: Long,
        isActive: () -> Boolean,
    ): Response =
        requestWithBudget(
            url = url,
            method = "POST",
            body = body.toByteArray(Charsets.UTF_8),
            headers = headers,
            timeoutMs = timeoutMs,
            budgetMs = POST_BUDGET_MS,
            maxBytes = MAX_RESPONSE_BYTES,
            overflow = Overflow.TRUNCATE,
            retries = 0,
            isActive = isActive,
        ).toResponse()

    /**
     * 带**总预算**的请求（四个对外入口共用）。
     *
     * 预算语义与 [get] 原先的循环完全相同：
     * - 每次尝试的上限取 `min(timeoutMs, 剩余预算 / 2)`；除以 2 是给 connect 与 read
     *   各留一半，单次尝试最坏占用 2 倍；
     * - 失败后剩余预算不足 [MIN_RETRY_BUDGET_MS] 就不再重试，直接放弃。
     *
     * 为什么必须下沉到这一层：`postJson` / `postForm` / `getBytes` 原先直接调 [request]，
     * 只设了单次的 `connectTimeout` / `readTimeout`，一次最坏 `2 × timeoutMs`；
     * 而外层 `withTimeoutOrNull` 对阻塞 IO 无效（见 [SOURCE_BUDGET_MS] 的说明），
     * 所以限时必须由每个入口自己完成。调用方传的 `timeoutMs` 仍然生效（取两者最小值）。
     *
     * @param maxBytes 响应体上限；超限时按 [overflow] 处理。
     * @param isActive 取消判据，透传给 [NetGate.run]；默认恒为 `true`。
     * @return 内部结果，由调用方折成 [Response] 或字节数组。
     */
    private fun requestWithBudget(
        url: String,
        method: String,
        body: ByteArray?,
        headers: Map<String, String>,
        timeoutMs: Long,
        budgetMs: Long,
        maxBytes: Int,
        overflow: Overflow,
        retries: Int,
        isActive: () -> Boolean,
    ): Raw {
        val startedAt = System.nanoTime()

        fun elapsedMs(): Long = (System.nanoTime() - startedAt) / 1_000_000

        var attempt = 0
        var lastError = ""
        while (attempt <= retries) {
            attempt++
            // 每次尝试都必须落在剩余预算内。除以 2 是因为单次尝试会先 connect 再 read，
            // 两者各自计时且各自取这个上限，所以「一次尝试」最坏占用 2 倍。
            val remainingMs = budgetMs - elapsedMs()
            val attemptMs = minOf(timeoutMs, (remainingMs / 2).coerceAtLeast(1L))
            val result = request(url, method, body, headers, attemptMs, maxBytes, overflow, isActive)
            if (result.ok) return result
            if (result.status in 400..499) return result
            lastError = result.error
            val leftAfter = budgetMs - elapsedMs()
            if (attempt <= retries && leftAfter >= MIN_RETRY_BUDGET_MS) {
                Diag.log("http: 第 $attempt 次失败（${result.error.take(60)}），剩余 ${leftAfter}ms 预算，重试")
            } else {
                break
            }
        }
        return Raw(status = -1, error = lastError.ifEmpty { "请求失败" })
    }

    /** 响应体超限时的处理方式。 */
    private enum class Overflow {
        /** 截断到上限继续返回（文本用：让 JSON 解析报格式错，便于定位是谁返回了巨物）。 */
        TRUNCATE,

        /** 直接放弃（二进制用：半张封面没有意义，让候选列表继续往后替补）。 */
        ABANDON,
    }

    /** 内部请求结果。不对外暴露，只为让二进制与文本共用同一条预算/重试链路。 */
    private class Raw(
        val status: Int,
        val body: ByteArray = ByteArray(0),
        val error: String = "",
        val oversize: Boolean = false,
    ) {
        val ok: Boolean get() = error.isEmpty() && status in 200..299

        fun text(): String = body.toString(Charsets.UTF_8)
    }

    /** 折成对外的 [Response]：映射与改动前 `get` / `post*` 的行为一致。 */
    private fun Raw.toResponse(): Response =
        if (ok) {
            Response(status, text())
        } else {
            Response(status, "", error.ifEmpty { "请求失败" })
        }

    /** 单次 HTTP 请求（一次尝试，不重试）。超时由 [requestWithBudget] 算好传入。 */
    private fun request(
        fullUrl: String,
        method: String,
        postBody: ByteArray?,
        headers: Map<String, String>,
        timeoutMs: Long,
        maxBytes: Int,
        overflow: Overflow,
        isActive: () -> Boolean,
    ): Raw =
        // 所有请求都从这里出去，闸门放这儿就能保证全局并发不超过上限；
        // 判据也一并交给闸门，排队期间被取消就立刻放弃许可而不是白跑一次请求。
        NetGate.run(isActive) {
            var connection: HttpURLConnection? = null
            try {
                connection = URI.create(fullUrl).toURL().openConnection() as HttpURLConnection
                connection.requestMethod = method
                connection.connectTimeout = timeoutMs.toInt()
                connection.readTimeout = timeoutMs.toInt()
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("User-Agent", USER_AGENT)
                connection.setRequestProperty("Accept", "application/json")
                headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }

                if (postBody != null) {
                    connection.doOutput = true
                    connection.setRequestProperty("Content-Length", postBody.size.toString())
                    connection.outputStream.use { it.write(postBody) }
                }

                val status = connection.responseCode
                if (status in 200..299) {
                    val read = readBounded(connection, maxBytes, overflow)
                    if (read == null) {
                        // 只有 ABANDON 会返回 null：交给调用方记一条带 URL 的日志
                        Raw(status, error = "响应超过 ${maxBytes / 1024 / 1024}MB", oversize = true)
                    } else {
                        Raw(status, read)
                    }
                } else {
                    Raw(status, error = "源返回 HTTP $status")
                }
            } catch (cancel: CancellationException) {
                // 闸门拒绝许可 / 线程被中断导致的取消不能当成普通网络错误吞掉
                throw cancel
            } catch (t: Throwable) {
                Raw(-1, error = describe(t))
            } finally {
                try {
                    connection?.disconnect()
                } catch (_: Throwable) {
                    // 忽略
                }
            }
        }

    /**
     * 读取响应体，**限制总字节数**。
     *
     * 不设上限时，一个异常或被劫持的响应可以让 `readText()` 一直读到内存耗尽；
     * 音源接口返回的是几百 KB 以内的 JSON，8MB 已远超正常用量。
     * 超过上限时按 [overflow] 处理：
     * - [Overflow.TRUNCATE]（文本）：截断返回，JSON 解析会失败并记为「响应格式异常」；
     * - [Overflow.ABANDON]（二进制）：返回 null，由调用方放弃这次下载。
     */
    private fun readBounded(
        connection: HttpURLConnection,
        maxBytes: Int,
        overflow: Overflow,
    ): ByteArray? {
        val out = java.io.ByteArrayOutputStream(minOf(64 * 1024, maxBytes))
        connection.inputStream.use { input ->
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                val room = maxBytes - total
                if (room <= 0) {
                    if (overflow == Overflow.ABANDON) return null
                    Diag.log("http: 响应超过 ${maxBytes / 1024}KB，已截断")
                    break
                }
                val take = minOf(n, room)
                out.write(buf, 0, take)
                total += take
                if (take < n) {
                    if (overflow == Overflow.ABANDON) return null
                    Diag.log("http: 响应超过 ${maxBytes / 1024}KB，已截断")
                    break
                }
            }
        }
        return out.toByteArray()
    }

    /** 响应体上限：8MB。 */
    private const val MAX_RESPONSE_BYTES = 8 * 1024 * 1024

    /**
     * 封面（二进制）响应上限：8MB。
     *
     * 原值 16MB 是给「超高清无损封面」留的余量，但实测各源最大也就 1200~2000px 的
     * JPEG（200~600KB），16MB 只会让一个异常响应把一次性缓冲区撑到十几 MB。
     * 封面页一次要下 20~30 张，单张上限翻倍就是几十 MB 的峰值差异，降到 8MB。
     */
    private const val MAX_IMAGE_BYTES = 8 * 1024 * 1024

    /**
     * 错误分类。
     *
     * 只用 java.base 里的异常类型做判断；**不要**引用 `java.net.http.*` 的异常类，
     * 那会在缺模块的运行时里再抛 NoClassDefFoundError。
     */
    private fun describe(t: Throwable): String {
        val cause = t.cause ?: t
        return when {
            cause is SocketTimeoutException -> "请求超时"
            cause is UnknownHostException -> "域名解析失败"
            cause is java.net.ConnectException -> "网络不可达"
            cause is java.net.NoRouteToHostException -> "无路由"
            cause is java.net.SocketException -> "连接被重置（防火墙/代理？）"
            cause is javax.net.ssl.SSLException -> "TLS 握手失败"
            cause is IOException -> "IO 异常：${cause.message.orEmpty().take(50)}"
            else -> "${cause.javaClass.simpleName}: ${cause.message.orEmpty().take(50)}"
        }
    }

    private fun buildUrl(
        base: String,
        query: Map<String, String>,
    ): String {
        if (query.isEmpty()) return base
        val encoded =
            query.entries
                .filter { it.value.isNotBlank() }
                .joinToString("&") { (k, v) ->
                    "${URLEncoder.encode(k, Charsets.UTF_8)}=${URLEncoder.encode(v, Charsets.UTF_8)}"
                }
        if (encoded.isEmpty()) return base
        return if (base.contains('?')) "$base&$encoded" else "$base?$encoded"
    }

    private const val USER_AGENT = "SaltWorkshop/1.0 (SPW plugin)"
}
