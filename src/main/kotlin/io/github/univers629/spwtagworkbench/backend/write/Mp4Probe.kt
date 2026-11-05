// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.backend.write

import io.github.univers629.spwtagworkbench.core.Diag
import io.github.univers629.spwtagworkbench.core.i18n.L10n
import java.io.File
import java.io.RandomAccessFile

/**
 * MP4 / M4A（ISO-BMFF）容器探测，用于在写入前识别两类无法安全处理的文件。
 *
 * Apple Music 与 iTunes 的文件是 MP4 容器：标签在 `moov/udta/meta/ilst`，音频在 `mdat`，
 * 而 `stco` / `co64` 记录每个音频块的**绝对偏移**。改标签会改变 `moov` 大小，块偏移必须
 * 同步重算；索引与真实数据对不上时，写入库在定位时会越过缓冲区（例如 JDK 的
 * `java.nio.Buffer` 抛出 `newPosition > limit`）。另外加密文件（FairPlay，`sinf` / `drms`）
 * 的音频数据本身不可读，写标签没有意义。
 *
 * 这类文件在动手写之前就能判断出来，因此这里只做「读结构与索引」，不修改任何内容。
 */
object Mp4Probe {
    /** 写入前发现的问题。 */
    sealed interface Issue {
        val message: String
    }

    /** Apple Music / iTunes 的加密文件（FairPlay），标签写入无意义。 */
    data object Drm : Issue {
        override val message: String get() = L10n.t("err.mp4Encrypted")
    }

    /** 容器结构或索引异常，继续写会破坏文件。 */
    data class Broken(
        override val message: String,
    ) : Issue

    /** 只有一套封面（`covr`）的容器，写入艺术家图会覆盖专辑封面。 */
    val SINGLE_ARTWORK_MESSAGE: String get() = L10n.t("err.mp4SingleArtwork")

    private val BRANDS =
        setOf("M4A ", "M4B ", "M4P ", "M4V ", "M4R ", "mp41", "mp42", "isom", "iso2", "qt  ", "3gp4", "3gp5", "f4v ")

    /** 需要继续向下遍历的容器原子。 */
    private val CONTAINERS =
        setOf("moov", "trak", "mdia", "minf", "stbl", "udta", "meta", "ilst", "dinf", "edts", "mvex", "moof", "traf")

    private const val MAX_DEPTH = 10

    /** `meta` 原子在子原子之前有 4 字节 version/flags。 */
    private const val META_PREAMBLE = 4L

    private class State {
        var moov = false
        var drm = false
        var offsetOverflow: Long? = null
        var broken: String? = null
    }

    /** 是否是 MP4 系容器（按 `ftyp` 品牌判断，而不是只看扩展名）。 */
    fun isMp4(file: File): Boolean =
        try {
            RandomAccessFile(file, "r").use { raf -> hasMp4Brand(raf) }
        } catch (_: Throwable) {
            false
        }

    /**
     * 检查文件能否安全写入。
     *
     * @return 非 MP4 或结构正常时返回 null；探测**过程本身**出错时也返回
     *   [Broken] —— 那是「没验成」，不是「验过了没问题」
     */
    fun inspect(file: File): Issue? {
        var mp4 = false
        return try {
            RandomAccessFile(file, "r").use { raf ->
                if (!hasMp4Brand(raf)) return null
                mp4 = true
                val fileSize = raf.length()
                val state = State()
                walk(raf, 0L, fileSize, 0, state)
                when {
                    state.drm -> Drm
                    state.broken != null -> Broken(state.broken!!)
                    !state.moov -> Broken("文件容器结构异常（缺少 moov），写入会破坏文件")
                    state.offsetOverflow != null ->
                        Broken(
                            "文件容器索引异常（音频块偏移 ${state.offsetOverflow} 超出文件大小 $fileSize），写入会破坏文件",
                        )
                    else -> null
                }
            }
        } catch (t: Throwable) {
            // **不能在这里返回 null**：null 的含义是「结构验证通过」，
            // 探测过程中读失败 / 解析崩溃说明根本没验过，放行到写入阶段只会更晚出错。
            Diag.log(
                "mp4probe: 探测 ${file.name} 失败 -> ${t.javaClass.name}: ${t.message}\n" +
                    t.stackTraceToString().take(2000),
            )
            if (!mp4) return null // 连 ftyp 都没读到：不是 MP4，交给写入路径按普通错误处理
            Broken("文件容器结构异常（写前探测失败：${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}），写入会破坏文件")
        }
    }

    private fun hasMp4Brand(raf: RandomAccessFile): Boolean {
        raf.seek(0)
        val head = ByteArray(12)
        if (raf.read(head, 0, 12) < 12) return false
        if (String(head, 4, 4, Charsets.ISO_8859_1) != "ftyp") return false
        return String(head, 8, 4, Charsets.ISO_8859_1) in BRANDS
    }

    /** 遍历 [start, end) 区间内的原子。 */
    private fun walk(
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        depth: Int,
        state: State,
    ) {
        if (depth > MAX_DEPTH) return
        var pos = start
        while (pos + 8 <= end) {
            raf.seek(pos)
            val h = ByteArray(8)
            if (raf.read(h, 0, 8) < 8) return
            var size = readU32(h, 0)
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            var headerLen = 8L
            if (size == 1L) {
                val big = ByteArray(8)
                if (raf.read(big, 0, 8) < 8) return
                size = readU64(big, 0)
                headerLen = 16L
            } else if (size == 0L) {
                // 保留到父区间末尾
                size = end - pos
            }
            if (size < headerLen || pos + size > end) {
                state.broken = "原子 $type 长度越界（$pos + $size > $end）"
                return
            }
            if (type == "moov") state.moov = true
            when {
                type == "sinf" || type == "drms" || type == "pinf" -> state.drm = true
                type == "stco" -> checkChunkOffsets(raf, pos + headerLen, size - headerLen, state, raf.length(), wide = false)
                type == "co64" -> checkChunkOffsets(raf, pos + headerLen, size - headerLen, state, raf.length(), wide = true)
                type == "stsd" -> scanSampleDescriptions(raf, pos + headerLen, size - headerLen, state)
                type in CONTAINERS -> {
                    val childStart = pos + headerLen + if (type == "meta") META_PREAMBLE else 0L
                    if (childStart < pos + size) walk(raf, childStart, pos + size, depth + 1, state)
                }
            }
            pos += size
        }
    }

    /** 读取 `stco` / `co64` 的块偏移表，记录超出文件大小的最大值。 */
    private fun checkChunkOffsets(
        raf: RandomAccessFile,
        start: Long,
        length: Long,
        state: State,
        fileSize: Long,
        wide: Boolean,
    ) {
        if (length < 8) return
        raf.seek(start + 4)
        val countBytes = ByteArray(4)
        if (raf.read(countBytes, 0, 4) < 4) return
        val count = readU32(countBytes, 0).toInt()
        val entrySize = if (wide) 8 else 4
        val maxReadable = ((length - 8) / entrySize).toInt()
        val n = minOf(count, maxReadable, 20_000)
        if (n <= 0) return
        val buf = ByteArray(n * entrySize)
        if (raf.read(buf, 0, buf.size) < buf.size) return
        for (i in 0 until n) {
            val offset = if (wide) readU64(buf, i * 8) else readU32(buf, i * 4)
            if (offset > fileSize) {
                state.offsetOverflow = maxOf(state.offsetOverflow ?: 0L, offset)
            }
        }
    }

    /**
     * 样本描述（`stsd`）里分辨加密音频。
     *
     * 按 **box 头**解析：`stsd` 的负载是「version/flags + entry_count + 样本描述条目」，
     * 条目是标准 box（4 字节长度 + 4 字节类型），加密音频的类型是 `sinf` / `drms` / `pinf`，
     * 有时外面套一层 `wave`。
     *
     * 早先的实现把这段字节当文本做 `String.contains("sinf")`：只要音频参数、
     * 字符串表或编码器信息里恰好出现这四个字母，正常文件就会被判成 DRM 而拒绝写入。
     */
    private fun scanSampleDescriptions(
        raf: RandomAccessFile,
        start: Long,
        length: Long,
        state: State,
    ) {
        val n = minOf(length, MAX_STSD_BYTES).toInt()
        if (n < 16) return
        val buf = ByteArray(n)
        raf.seek(start)
        if (raf.read(buf, 0, n) < n) return
        var p = 8 // 4 字节 version/flags + 4 字节 entry_count
        while (p + 8 <= n) {
            val size = readU32(buf, p)
            if (size < 8 || size > n - p) break
            val end = (p + size).toInt()
            val type = String(buf, p + 4, 4, Charsets.ISO_8859_1)
            if (type in DRM_BOXES || containsDrmBox(buf, p + 8, end, 0)) {
                state.drm = true
                return
            }
            p = end
        }
    }

    /** FairPlay 的痕迹：加密样本描述本身，或其中的 `sinf` / `pinf` 子 box。 */
    private val DRM_BOXES = setOf("sinf", "drms", "pinf", "enca", "encv")

    /**
     * 样本描述条目里可能的子 box 起点（相对条目起点）：音频条目 28、QuickTime v1 44、
     * 视频条目 78 等。逐个试探，**只有整条 box 链正好走到条目末尾**才认定结构可信。
     */
    private val SAMPLE_ENTRY_OFFSETS = intArrayOf(28, 36, 44, 78)

    private fun containsDrmBox(
        buf: ByteArray,
        start: Int,
        end: Int,
        depth: Int,
    ): Boolean {
        if (depth > 4) return false
        for (offset in SAMPLE_ENTRY_OFFSETS) {
            val from = start + offset
            if (from + 8 > end) continue
            var p = from
            var parsed = true
            var hit = false
            while (p + 8 <= end) {
                val size = readU32(buf, p)
                if (size < 8 || size > end - p) {
                    parsed = false
                    break
                }
                val boxEnd = (p + size).toInt()
                val type = String(buf, p + 4, 4, Charsets.ISO_8859_1)
                if (type in DRM_BOXES) hit = true
                // 部分封装把 sinf 藏在 wave box 里
                if (type == "wave" && containsDrmBox(buf, p + 8, boxEnd, depth + 1)) return true
                p = boxEnd
            }
            if (parsed && p == end && hit) return true
        }
        return false
    }

    /** `stsd` 最多读多少字节：正常文件只有几百字节，这里只是防御。 */
    private const val MAX_STSD_BYTES = 64L * 1024

    private fun readU32(
        b: ByteArray,
        o: Int,
    ): Long =
        ((b[o].toLong() and 0xFF) shl 24) or
            ((b[o + 1].toLong() and 0xFF) shl 16) or
            ((b[o + 2].toLong() and 0xFF) shl 8) or
            (b[o + 3].toLong() and 0xFF)

    private fun readU64(
        b: ByteArray,
        o: Int,
    ): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[o + i].toLong() and 0xFF)
        return v
    }
}
