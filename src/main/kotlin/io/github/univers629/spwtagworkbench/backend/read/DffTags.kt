// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.backend.read

import java.io.File
import java.io.RandomAccessFile

/**
 * DFF（DSDIFF）标签读写。
 *
 * 文件是「表单 + 块」结构：`FRM8` + 8 字节大端长度 + 表单类型 `DSD `，
 * 之后是若干块：`FVER`、`PROP`（内含 `FS`/`CHNL`/`CMPR` 等子块）、`DSD`（音频）。
 * 块头 = 4 字节 ID + 8 字节大端长度，负载按偶数对齐补 1 字节。
 *
 * 标签是 `ID3 ` 块，规范允许两种位置：根层（最常见）或 `PROP` 内部。
 * 写入时统一重建：删掉两处的旧 `ID3 `，在末尾追加一份根层 `ID3 `，并修正
 * `FRM8` 与 `PROP` 的长度——音频块原样保留。
 *
 * **音频区按块搬运，不整文件读入内存**：DFF 常见 0.5~4GB，
 * `readBytes()` 会一次性分配同等大小的数组，1~2GB 即有明显 OOM 风险。
 * 这里只把需要改写的块（`ID3 `、`PROP`）读进内存，`DSD` 等大块用流式拷贝转发。
 */
object DffTags {
    private const val FORM_ID = "FRM8"
    private const val ID3_ID = "ID3 "
    private const val CHUNK_HEADER = 12

    /** 解析结果：标签 + 音频数据范围（供上层断言「音频未被改动」）。 */
    class Parsed(
        val tag: Id3v2.Tag?,
        val fileSize: Long,
        val formSize: Long,
    )

    /** 读标签（根层优先，其次 PROP 内部）。 */
    fun read(file: File): Id3v2.Tag? =
        try {
            RandomAccessFile(file, "r").use { raf -> readTag(raf) }
        } catch (_: Throwable) {
            null
        }

    private fun readTag(raf: RandomAccessFile): Id3v2.Tag? {
        val end = raf.length()
        if (end < 16) return null
        val head = ByteArray(16)
        raf.seek(0)
        if (raf.read(head, 0, 16) < 16) return null
        if (String(head, 0, 4, Charsets.ISO_8859_1) != FORM_ID) return null
        val formSize = be64(head, 4)
        val formEnd = (CHUNK_HEADER + formSize).coerceAtMost(end)

        var tagBytes: ByteArray? = null
        walkChunks(raf, 16L, formEnd) { id, dataOffset, dataSize ->
            if (id == ID3_ID && tagBytes == null) {
                // 只读标签块本身（通常几十 KB）
                tagBytes = readChunkBytes(raf, dataOffset, dataSize, "ID3 ")
            }
            if (id == "PROP" && tagBytes == null) {
                // PROP 可能被伪造出天文数字长度：先按上限拦下，避免一次分配几个 GB
                val prop = readChunkBytes(raf, dataOffset, dataSize, "PROP")
                if (prop != null) {
                    val inner = parseProp(prop)?.firstOrNull { it.id == ID3_ID }
                    if (inner != null) tagBytes = inner.data
                }
            }
        }
        return tagBytes?.let { Id3v2.readAt(it, 0) }
    }

    /** 需要整个读进内存的块大小上限（`ID3 ` / `PROP` 正常只有几十字节到几十 KB）。 */
    private const val MAX_CHUNK_BYTES = 16L * 1024 * 1024

    /** 读一个块的负载；超过上限或有符号溢出时抛错（宁可拒绝，也不做巨额分配）。 */
    private fun readChunkBytes(
        raf: RandomAccessFile,
        offset: Long,
        size: Long,
        label: String,
    ): ByteArray? {
        if (size < 0 || size > MAX_CHUNK_BYTES || size > Int.MAX_VALUE) {
            throw IllegalStateException("DFF $label 块长度异常（$size 字节），已拒绝读取")
        }
        return readFully(raf, offset, size.toInt())
    }

    /**
     * 以流式方式把 [source] 重建成 [target]：转发其余块、重建 `FRM8` 与 `PROP` 长度，
     * 末尾追加新的根层 `ID3 `。
     *
     * **输出目标由调用方给出**（`AudioTagWriter` 传自己的临时副本，写完由它统一
     * fsync + 替换原文件），这里不创建、不替换任何文件 —— 早先的实现在这里再
     * `createTempFile` 重建整份文件并 `renameTo` 覆盖，与调用方已复制的那份等大副本
     * 叠加，4GB DFF 的磁盘峰值 ≈ 12GB。
     *
     * **源与目标不能是同一个文件**：就地重写需要先 `setLength(0)`，而那时源数据
     * 已被截断，后续块拷贝会读到空。只有 `ID3 ` 与 `PROP` 读进内存，`DSD`（音频）
     * 等大块用固定缓冲拷贝，因此内存占用与文件总大小无关。
     *
     * @return 新文件的总字节数
     */
    fun writeInto(
        source: File,
        target: File,
        tagBytes: ByteArray,
    ): Long {
        if (source.absoluteFile == target.absoluteFile) {
            throw IllegalStateException("DFF 重建的输出目标不能是源文件本身")
        }
        return buildInto(source, target, tagBytes)
    }

    private fun buildInto(
        source: File,
        target: File,
        tagBytes: ByteArray,
    ): Long {
        RandomAccessFile(source, "r").use { raf ->
            val end = raf.length()
            if (end < 16) throw IllegalStateException("不是可识别的 DFF（DSDIFF）文件")
            val head = ByteArray(16)
            raf.seek(0)
            if (raf.read(head, 0, 16) < 16) throw IllegalStateException("不是可识别的 DFF（DSDIFF）文件")
            if (String(head, 0, 4, Charsets.ISO_8859_1) != FORM_ID) {
                throw IllegalStateException("不是可识别的 DFF（DSDIFF）文件")
            }
            val formSize = be64(head, 4)
            val formEnd = (CHUNK_HEADER + formSize).coerceAtMost(end)
            val formType = head.copyOfRange(12, 16)

            // 收集块清单（只记偏移与长度，不读负载）
            val plan = mutableListOf<ChunkPlan>()
            val walk =
                walkChunks(raf, 16L, formEnd) { id, offset, size ->
                    plan += ChunkPlan(id, offset, size)
                }
            // 块链必须**完整覆盖** [16, formEnd)。块链中段一旦损坏，旧实现会就地停下、
            // 把后面的块当成不存在并返回成功 —— 重建出来的文件少了一截音频。
            if (!walk.complete || !coversForm(plan, 16L, formEnd)) {
                throw IllegalStateException("DFF 块链不完整，未写入")
            }

            RandomAccessFile(target, "rw").use { out ->
                out.setLength(0)
                out.seek(0)
                out.write(FORM_ID.toByteArray(Charsets.ISO_8859_1))
                out.write(ByteArray(8)) // 长度占位
                out.write(formType)
                // 表单头 = 4（FRM8）+ 8（长度）+ 4（formType）
                var written = 16L
                for (chunk in plan) {
                    when (chunk.id) {
                        ID3_ID -> Unit // 旧标签丢弃，最后统一追加
                        "PROP" -> {
                            // PROP 需重写内部长度：读进内存（通常几百字节，上限见 MAX_CHUNK_BYTES）
                            val data = readChunkBytes(raf, chunk.offset, chunk.size, "PROP")
                                ?: throw IllegalStateException("DFF 块结构异常")
                            val stripped = stripId3FromProp(data)
                            writeChunkTo(out, "PROP", stripped)
                            written += CHUNK_HEADER + stripped.size + (stripped.size % 2).toLong()
                        }
                        else -> {
                            copyChunk(raf, out, chunk)
                            written += CHUNK_HEADER + chunk.size + (chunk.size % 2L)
                        }
                    }
                }
                writeChunkTo(out, ID3_ID, tagBytes)
                written += CHUNK_HEADER + tagBytes.size + (tagBytes.size % 2).toLong()
                // FRM8 长度 = 总长 - (4 字节 ID + 8 字节长度)
                out.seek(4)
                out.write(be64Bytes(written - CHUNK_HEADER))
                return written
            }
        }
    }

    /** 一个块的位置信息（不含负载）。 */
    private class ChunkPlan(
        val id: String,
        val offset: Long,
        val size: Long,
    )

    /** 流式拷贝一个块（头 + 负载 + 对齐），不把负载读进内存。 */
    private fun copyChunk(
        src: RandomAccessFile,
        dst: RandomAccessFile,
        chunk: ChunkPlan,
    ) {
        dst.write(chunk.id.toByteArray(Charsets.ISO_8859_1))
        dst.write(be64Bytes(chunk.size))
        src.seek(chunk.offset)
        var remaining = chunk.size
        val buf = ByteArray(COPY_BUFFER)
        while (remaining > 0) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = src.read(buf, 0, want)
            if (n <= 0) break
            dst.write(buf, 0, n)
            remaining -= n
        }
        if (chunk.size % 2L == 1L) dst.write(0)
    }

    private const val COPY_BUFFER = 1 shl 20

    /**
     * 块链遍历结果。
     *
     * @param complete 是否完整走到 [until]（允许 1 字节的末尾对齐差）
     * @param end 遍历停止的位置（最后一块的结束偏移，含补位字节）
     */
    private class Walk(
        val complete: Boolean,
        val end: Long,
    )

    /**
     * 遍历块链，对每个块回调 `(id, 负载偏移, 负载长度)`；不读负载。
     *
     * 遍历期间 [raf] 的读取位置会被移动，调用方若需读负载应自行 `seek`。
     *
     * 中途遇到坏块会**停下并如实返回**（[Walk.complete] = false），
     * 调用方据此拒绝写入 —— 旧实现停下后仍当作完整块链继续重建。
     */
    private fun walkChunks(
        raf: RandomAccessFile,
        from: Long,
        until: Long,
        onChunk: (id: String, dataOffset: Long, dataSize: Long) -> Unit,
    ): Walk {
        var p = from
        while (p + CHUNK_HEADER <= until) {
            raf.seek(p)
            val header = ByteArray(CHUNK_HEADER)
            if (raf.read(header, 0, CHUNK_HEADER) < CHUNK_HEADER) return Walk(false, p)
            val id = String(header, 0, 4, Charsets.ISO_8859_1)
            if (!id.matches(CHUNK_ID)) return Walk(false, p)
            val size = be64(header, 4)
            if (size < 0 || p + CHUNK_HEADER + size > until) return Walk(false, p)
            onChunk(id, p + CHUNK_HEADER, size)
            p += CHUNK_HEADER + size + (size % 2L)
        }
        return Walk(p >= until - 1, p)
    }

    /**
     * 块清单是否完整覆盖 [from, until)：首块紧接表单头、块与块首尾相接、
     * 最后一块正好到达表单末尾。
     *
     * 允许 1 字节的差：奇数长度的表单末尾可能多一个补位字节。
     */
    private fun coversForm(
        plan: List<ChunkPlan>,
        from: Long,
        until: Long,
    ): Boolean {
        if (plan.isEmpty()) return from in (until - 1)..(until + 1)
        var cursor = from
        for (chunk in plan) {
            val start = chunk.offset - CHUNK_HEADER
            if (start < cursor - 1 || start > cursor + 1) return false
            cursor = start + CHUNK_HEADER + chunk.size + (chunk.size % 2L)
        }
        return cursor >= until - 1 && cursor <= until + 1
    }

    private val CHUNK_ID = Regex("^[ -~]{4}$")

    /** 从指定偏移读 [size] 字节；越界或失败返回 null。 */
    private fun readFully(
        raf: RandomAccessFile,
        offset: Long,
        size: Int,
    ): ByteArray? {
        if (size < 0) return null
        val buf = ByteArray(size)
        raf.seek(offset)
        var read = 0
        while (read < size) {
            val n = raf.read(buf, read, size - read)
            if (n <= 0) return null
            read += n
        }
        return buf
    }

    // ── 块解析/写入 ─────────────────────────────────────────────────────────

    private class Chunk(
        val id: String,
        val data: ByteArray,
    )

    private fun parseProp(data: ByteArray): List<Chunk>? {
        if (data.size < 4) return null
        return parseChunks(data, 4, data.size)
    }

    private fun parseChunks(
        bytes: ByteArray,
        from: Int,
        until: Int,
    ): List<Chunk>? {
        val list = mutableListOf<Chunk>()
        var p = from
        while (p + 12 <= until) {
            val id = String(bytes, p, 4, Charsets.ISO_8859_1)
            if (!id.matches(CHUNK_ID)) break
            val size = be64(bytes, p + 4)
            if (size < 0 || p + 12 + size > until) break
            val data = bytes.copyOfRange(p + 12, (p + 12 + size).toInt())
            list += Chunk(id, data)
            p += 12 + size.toInt() + (size.toInt() % 2)
        }
        return list
    }

    private fun stripId3FromProp(data: ByteArray): ByteArray {
        if (data.size < 4) return data
        val children = parseChunks(data, 4, data.size) ?: return data
        if (children.none { it.id == ID3_ID }) return data
        val out = java.io.ByteArrayOutputStream(data.size)
        out.write(data, 0, 4) // 表单类型，例如 "SND "
        for (child in children) {
            if (child.id == ID3_ID) continue
            writeChunk(out, child.id, child.data)
        }
        return out.toByteArray()
    }

    private fun writeChunk(
        out: java.io.ByteArrayOutputStream,
        id: String,
        data: ByteArray,
    ) {
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(be64Bytes(data.size.toLong()))
        out.write(data)
        if (data.size % 2 == 1) out.write(0) // 偶数对齐
    }

    /** 同上，写进 [RandomAccessFile]（重写整个文件时用）。 */
    private fun writeChunkTo(
        out: RandomAccessFile,
        id: String,
        data: ByteArray,
    ) {
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(be64Bytes(data.size.toLong()))
        out.write(data)
        if (data.size % 2 == 1) out.write(0)
    }

    private fun be64(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (bytes[offset + i].toLong() and 0xFF)
        return v
    }

    private fun be64Bytes(value: Long): ByteArray {
        val out = ByteArray(8)
        for (i in 0 until 8) out[i] = ((value ushr (8 * (7 - i))) and 0xFF).toByte()
        return out
    }

    private fun putBe64(
        bytes: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) bytes[offset + i] = ((value ushr (8 * (7 - i))) and 0xFF).toByte()
    }
}
