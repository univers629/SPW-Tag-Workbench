// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.backend.read

import java.io.File

/**
 * 自有 ID3v2 编解码器。
 *
 * 标签库（jaudiotagger）只对它认识的容器（MP3 / AIFF / DSF / WAV）写 ID3v2，
 * AAC 裸流、DFF 这类容器需要直接操作 ID3v2 字节，因此这里实现一层最小可用的
 * 读写：文本帧、歌词（USLT）、封面（APIC），版本 2.3 / 2.4。
 *
 * 结构要点：
 * - 头 10 字节：`ID3` + 主版本 + 修订 + 标志 + 4 字节**同步安全整数**长度（每字节 7 位）
 * - 2.3 帧长是普通大端 32 位；2.4 帧长同样是同步安全整数
 * - 文本帧首字节是编码：0=ISO-8859-1、1=UTF-16（带 BOM）、2=UTF-16BE、3=UTF-8
 */
object Id3v2 {
    const val HEADER_SIZE = 10

    /** 一张内嵌图片。 */
    class Picture(
        val type: Int,
        val mime: String,
        val description: String,
        val bytes: ByteArray,
    )

    /**
     * 一条 `COMM` 帧：`语言(3) + 描述符 + 0 + 正文`。
     *
     * 描述符是区分多条注释的唯一依据（iTunNORM / iTunSMPB 就是带描述符的 COMM），
     * 因此语言与描述符都要原样保存，写回时不能再统一成 `XXX` / 空。
     */
    class Comment(
        val language: String,
        val description: String,
        val text: String,
    )

    /**
     * 未解码的帧：帧 ID + **完整帧字节**（含 10 字节帧头）。
     *
     * 用于原样透传 —— 这类帧（`PRIV` / `UFID` / `POPM` / `MCDI` …）本模块不解析，
     * 重建标签时若按「认识的帧」重写，它们会被静默删除。
     */
    class RawFrame(
        val id: String,
        /** 完整帧字节（帧头 + 帧体），与 [major] 对应版本的编码一致。 */
        val bytes: ByteArray,
        /** 来源标签的主版本（2.3 / 2.4）。 */
        val major: Int,
        /** 帧格式标志字节；非 0 表示带压缩/加密/分组/长度指示。 */
        val formatFlags: Int,
    )

    /** 解析结果。 */
    class Tag(
        val major: Int,
        val fields: Map<String, String>,
        val lyrics: String?,
        val pictures: List<Picture>,
        /** 整个标签占用的字节数（含头与内边距）。 */
        val totalSize: Int,
        /**
         * `TXXX` 帧：**描述符 → 值**。
         *
         * 普通文本帧的 ID 是固定的四字符（`TIT2` 等），一个 ID 只能有一个值；
         * `TXXX` 不同 —— 帧 ID 全是 `TXXX`，靠帧内的描述符区分，数量不限。
         * ReplayGain 就靠它承载（四个键各占一个 TXXX）。
         *
         * 描述符按规范大小写不敏感，这里统一按原样存，查找时忽略大小写。
         */
        val userTexts: Map<String, String> = emptyMap(),
        /**
         * 未解码帧的原始字节（`PRIV` / `UFID` / `POPM` / `GEOB` / `MCDI` / `RVA2`
         * 以及带压缩/加密标志的帧）。
         *
         * 早先这些帧在重建时被静默丢掉：写一个标题，其余信息全部消失。
         * [build] 会按原字节透传，跨版本时再判断能否安全重写帧头。
         */
        val rawFrames: List<RawFrame> = emptyList(),
        /**
         * 全部 `COMM` 帧。
         *
         * `COMM` 靠帧内的**描述符**区分（`iTunNORM` / `iTunSMPB` 都住在这里），
         * 一个帧 ID 对应多条值，不能像普通文本帧那样只留第一条。
         */
        val comments: List<Comment> = emptyList(),
    ) {
        fun text(frameId: String): String? = fields[frameId]

        /** 按描述符取 `TXXX` 的值；找不到返回 null。描述符忽略大小写。 */
        fun userText(description: String): String? = userTexts.entries.firstOrNull { it.key.equals(description, ignoreCase = true) }?.value

        /** 是否含某个 `TXXX` 描述符。 */
        fun hasUserText(description: String): Boolean = userTexts.keys.any { it.equals(description, ignoreCase = true) }
    }

    /** 文本帧 ID（2.3 与 2.4 多数相同，年份字段不同）。 */
    fun yearFrameId(major: Int): String = if (major >= 4) "TDRC" else "TYER"

    // ── 头 ──────────────────────────────────────────────────────────────────

    /** 解析出的 ID3v2 头。 */
    class Header(
        val major: Int,
        val revision: Int,
        val flags: Int,
        /** 标签体长度（不含 10 字节头）。 */
        val bodySize: Int,
    ) {
        /** 整个标签占用的字节数（头 + 体）。 */
        val totalSize: Int get() = HEADER_SIZE + bodySize
    }

    /**
     * 解析 10 字节 ID3v2 头；不是合法头时返回 null。
     *
     * **「前三个字节是 ID3」不等于「这是一个 ID3v2 标签」**：实测样本
     * `almostempty.mpc` 的内容就是 `ID3` + 一段输入的文字（`ID3 dsfdsfds MP+`）。
     * 只看魔数就会把 `0x20` 当版本号、把 `s f d s` 当同步安全长度，得出
     * 「ID3v2.32.100、两亿字节」这种明显失真的结果，容器布局卡据此画出一条
     * 不存在的块。因此这里要求版本在 2..4、修订号不是 0xFF、
     * 长度字段每个字节的最高位为 0（同步安全整数）。
     *
     * 调用方仍需自行确认 [Header.totalSize] 落在文件内。
     */
    fun header(head: ByteArray): Header? {
        if (head.size < HEADER_SIZE || !hasMagic(head, 0)) return null
        val major = head[3].toInt() and 0xFF
        if (major !in 2..4) return null
        val revision = head[4].toInt() and 0xFF
        if (revision == 0xFF) return null
        for (i in 6..9) if ((head[i].toInt() and 0x80) != 0) return null
        return Header(major, revision, head[5].toInt() and 0xFF, syncsafe(head, 6))
    }

    // ── 读 ──────────────────────────────────────────────────────────────────

    /**
     * 读文件开头的 ID3v2 标签；没有返回 null。
     *
     * **只读标签本身**：先读 10 字节头拿到声明长度，再按需读那么长。
     * 早先是 `file.readBytes()` 把整个文件读进来 —— 一首 100 MB 的 DSD 为此白读 100 MB，
     * 而真正需要的标签通常只有几十 KB。
     */
    fun read(file: File): Tag? =
        try {
            val head = readPrefix(file, HEADER_SIZE)
            // 头不合法就不是 ID3v2 文件（可能只是恰好以 ID3 开头的其它内容）
            val parsed = head?.let { header(it) } ?: return null
            // 声明长度超出文件：标签被截断，不按半截解析（那会读出残缺帧）
            if (parsed.totalSize > file.length()) return null
            val bytes = readPrefix(file, parsed.totalSize) ?: return null
            readAt(bytes, 0)
        } catch (_: Throwable) {
            null
        }

    /** 读文件开头最多 [count] 字节；文件更短时返回实际读到的部分。 */
    private fun readPrefix(
        file: File,
        count: Int,
    ): ByteArray? {
        if (count <= 0) return null
        return file.inputStream().use { input ->
            val buffer = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = input.read(buffer, read, count - read)
                if (n <= 0) break
                read += n
            }
            when (read) {
                0 -> null
                count -> buffer
                else -> buffer.copyOf(read)
            }
        }
    }

    /** 判断 [offset] 处是不是 `ID3` 魔数。 */
    private fun hasMagic(
        bytes: ByteArray,
        offset: Int,
    ): Boolean =
        offset + 3 <= bytes.size &&
            bytes[offset] == 'I'.code.toByte() &&
            bytes[offset + 1] == 'D'.code.toByte() &&
            bytes[offset + 2] == '3'.code.toByte()

    /** 从 [offset] 处读标签。 */
    fun readAt(
        bytes: ByteArray,
        offset: Int,
    ): Tag? {
        if (offset + HEADER_SIZE > bytes.size) return null
        if (!hasMagic(bytes, offset)) return null
        // 头本身合法但版本是 2.2：2.2 用 3 字节帧 ID，与 2.3/2.4 完全不同的解析。
        // **不能当成「没有标签」返回 null** —— AAC 裸流会把旧标签当音频保留，
        // 再追加一份新标签，得到一个两份标签的文件。
        val parsed = header(bytes.copyOfRange(offset, offset + HEADER_SIZE)) ?: return null
        val major = parsed.major
        if (major == 2) {
            throw IllegalStateException(
                "ID3v2.2 标签使用 3 字节帧 ID，暂不支持解析与重写；为避免留下双标签，已拒绝写入",
            )
        }
        if (major !in 3..4) return null
        val flags = bytes[offset + 5].toInt() and 0xFF
        val declared = syncsafe(bytes, offset + 6)
        val bodyEnd = minOf(offset + HEADER_SIZE + declared, bytes.size)
        var body = bytes.copyOfRange(offset + HEADER_SIZE, bodyEnd)
        if ((flags and 0x80) != 0) body = deUnsynchronise(body)

        var p = 0
        // 扩展头：2.3 是 4 字节大小（不含自身），2.4 是同步安全整数（含自身）
        if ((flags and 0x40) != 0) {
            p =
                if (major == 4) {
                    val size = syncsafe(body, 0)
                    size.coerceIn(0, body.size)
                } else {
                    val size = be32(body, 0)
                    (size + 4).coerceIn(0, body.size)
                }
        }

        val fields = LinkedHashMap<String, String>()
        val userTexts = LinkedHashMap<String, String>()
        val comments = mutableListOf<Comment>()
        val rawFrames = mutableListOf<RawFrame>()
        var lyrics: String? = null
        val pictures = mutableListOf<Picture>()
        while (p + 10 <= body.size) {
            if (body[p] == 0.toByte()) break // 进入内边距
            val id = String(body, p, 4, Charsets.ISO_8859_1)
            if (!id.matches(FRAME_ID)) break
            val size = if (major == 4) syncsafe(body, p + 4) else be32(body, p + 4)
            if (size <= 0 || p + 10 + size > body.size) break
            val frameEnd = p + 10 + size
            // 完整帧字节（帧头 + 帧体），未解码时原样透传
            val raw = body.copyOfRange(p, frameEnd)
            val formatFlags = body[p + 9].toInt() and 0xFF
            if (isCompressedOrEncrypted(major, formatFlags)) {
                // 帧体是压缩/加密后的数据，**绝不能**按文本解码
                rawFrames += RawFrame(id, raw, major, formatFlags)
            } else {
                val frame = payloadOf(raw, size, major, formatFlags)
                val handled =
                    when {
                        // TXXX 必须排在通用 `T` 分支前面：它的帧体是「编码 + 描述符 + 0 + 值」，
                        // 被 parseText 当成普通文本会连描述符一起读进来
                        id == "TXXX" ->
                            parseUserText(frame)?.let { (desc, value) ->
                                userTexts[desc] = value
                                true
                            } ?: false
                        id == "USLT" ->
                            parseLyrics(frame)?.let {
                                lyrics = it
                                true
                            } ?: false
                        id == "APIC" ->
                            parsePicture(frame)?.let {
                                pictures += it
                                true
                            } ?: false
                        id == "COMM" ->
                            parseComment(frame)?.let {
                                comments += it
                                true
                            } ?: false
                        id.startsWith("T") ->
                            parseText(frame)?.let {
                                fields.putIfAbsent(id, it)
                                true
                            } ?: false
                        else -> false
                    }
                // 解析不出来（编码非法 / 帧体残缺）与本来就不认识的帧一律原样留着，
                // 重建时再按「这次有没有重写同 ID 的帧」决定要不要写回
                if (!handled) rawFrames += RawFrame(id, raw, major, formatFlags)
            }
            p = frameEnd
        }
        // 「主注释」= 没有描述符的那条：读取侧仍按 fields["COMM"] 取注释。
        // 带描述符的（iTunNORM 等）只留在 comments 里，不会被当成用户注释显示。
        comments.firstOrNull { it.description.isEmpty() }?.text?.trim()?.takeIf { it.isNotEmpty() }?.let {
            fields["COMM"] = it
        }
        val total = HEADER_SIZE + declared
        return Tag(
            major = major,
            fields = fields,
            lyrics = lyrics,
            pictures = pictures,
            totalSize = total,
            userTexts = userTexts,
            rawFrames = rawFrames,
            comments = comments,
        )
    }

    /** 帧 ID 的形状：四个大写字母/数字。 */
    private val FRAME_ID = Regex("^[A-Z0-9]{4}$")

    /** 帧是否带压缩（0.8/0.4 两种版本的位置不同）或加密标志。 */
    private fun isCompressedOrEncrypted(
        major: Int,
        formatFlags: Int,
    ): Boolean =
        if (major == 4) {
            (formatFlags and 0x0C) != 0 // 0x08 压缩、0x04 加密
        } else {
            (formatFlags and 0xC0) != 0 // 0x80 压缩、0x40 加密
        }

    /**
     * 帧体前面附加字段的长度：分组标识 1 字节，2.4 的数据长度指示再 4 字节。
     *
     * 压缩帧不走这里（帧体整个透传），所以 2.3 的「解压后长度」字段不用处理。
     */
    private fun bodyPrefix(
        major: Int,
        formatFlags: Int,
    ): Int {
        val grouped = if (major == 4) (formatFlags and 0x40) != 0 else (formatFlags and 0x20) != 0
        val dataLength = major == 4 && (formatFlags and 0x01) != 0
        return (if (grouped) 1 else 0) + (if (dataLength) 4 else 0)
    }

    /** 剥掉分组标识 / 数据长度指示，取出真正的帧体。 */
    private fun payloadOf(
        raw: ByteArray,
        size: Int,
        major: Int,
        formatFlags: Int,
    ): ByteArray {
        val skip = bodyPrefix(major, formatFlags)
        if (skip <= 0) return raw.copyOfRange(HEADER_SIZE, raw.size)
        val from = HEADER_SIZE + minOf(skip, size)
        return raw.copyOfRange(from, raw.size)
    }

    /**
     * 解析 `TXXX` 帧体：`编码 + 描述符 + 0 + 值`。
     *
     * 与 COMM 的区别是没有 3 字节语言码，多出来的反而是描述符承担了区分作用。
     * 描述符为空时视为无效帧（规范要求描述符非空才有意义）。
     */
    private fun parseUserText(frame: ByteArray): Pair<String, String>? {
        if (frame.size < 3) return null
        val encoding = frame[0].toInt() and 0xFF
        if (encoding !in 0..3) return null

        val descEnd = terminatorEnd(frame, 1, encoding)
        val description = decodeText(encoding, frame, 1, descEnd)?.trim().orEmpty()
        if (description.isEmpty()) return null

        val step = if (encoding == 1 || encoding == 2) 2 else 1
        val valueStart = (descEnd + step).coerceAtMost(frame.size)
        val value = decodeText(encoding, frame, valueStart)?.trimEnd().orEmpty()
        return description to value
    }

    private fun parseText(frame: ByteArray): String? {
        if (frame.isEmpty()) return null
        val text = decodeText(frame[0].toInt() and 0xFF, frame, 1)
        return text?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun parseLyrics(frame: ByteArray): String? {
        if (frame.size < 5) return null
        val encoding = frame[0].toInt() and 0xFF
        // 3 字节语言 + 描述（以 0 结尾）+ 正文
        var p = 4
        p = skipTerminated(frame, p, encoding)
        val text = decodeText(encoding, frame, p)
        return text?.trimEnd()?.takeIf { it.isNotBlank() }
    }

    /**
     * 解析 `COMM` 帧体：`编码 + 语言(3) + 描述 + 0 + 文本`。
     *
     * 描述符必须保留：`iTunNORM` / `iTunSMPB` 这类帧都靠它区分，
     * 统一成空描述符会让它们在写回后互相覆盖，也会把机器数据当成用户注释显示。
     */
    private fun parseComment(frame: ByteArray): Comment? {
        if (frame.size < 5) return null
        val encoding = frame[0].toInt() and 0xFF
        if (encoding !in 0..3) return null
        val language = String(frame, 1, 3, Charsets.ISO_8859_1)
        val descEnd = terminatorEnd(frame, 4, encoding)
        val description = decodeText(encoding, frame, 4, descEnd).orEmpty()
        val step = if (encoding == 1 || encoding == 2) 2 else 1
        val textStart = (descEnd + step).coerceAtMost(frame.size)
        val text = decodeText(encoding, frame, textStart).orEmpty()
        if (text.isEmpty() && description.isEmpty()) return null
        return Comment(
            language = if (language.length == 3) language else "XXX",
            description = description,
            text = text,
        )
    }

    private fun parsePicture(frame: ByteArray): Picture? {
        if (frame.size < 6) return null
        val encoding = frame[0].toInt() and 0xFF
        var p = 1
        val mimeEnd = (p until frame.size).firstOrNull { frame[it] == 0.toByte() } ?: return null
        val mime = String(frame, p, mimeEnd - p, Charsets.ISO_8859_1)
        p = mimeEnd + 1
        if (p >= frame.size) return null
        val type = frame[p].toInt() and 0xFF
        p += 1
        val descEnd = terminatorEnd(frame, p, encoding)
        val description = decodeText(encoding, frame, p, descEnd)?.trimStart('\u0000') ?: ""
        p = descEnd + if (encoding == 1 || encoding == 2) 2 else 1
        if (p > frame.size) return null
        val data = frame.copyOfRange(p, frame.size)
        if (data.isEmpty()) return null
        return Picture(type = type, mime = mime, description = description, bytes = data)
    }

    private fun skipTerminated(
        frame: ByteArray,
        start: Int,
        encoding: Int,
    ): Int {
        val end = terminatorEnd(frame, start, encoding)
        val step = if (encoding == 1 || encoding == 2) 2 else 1
        return (end + step).coerceAtMost(frame.size)
    }

    /** 找到以 0 结尾的字符串的终止位置（UTF-16 是双字节 0）。 */
    private fun terminatorEnd(
        frame: ByteArray,
        start: Int,
        encoding: Int,
    ): Int {
        if (encoding == 1 || encoding == 2) {
            var i = start
            while (i + 1 < frame.size) {
                if (frame[i] == 0.toByte() && frame[i + 1] == 0.toByte()) return i
                i += 2
            }
            return frame.size
        }
        for (i in start until frame.size) if (frame[i] == 0.toByte()) return i
        return frame.size
    }

    private fun decodeText(
        encoding: Int,
        frame: ByteArray,
        from: Int,
        to: Int = frame.size,
    ): String? {
        if (from > to || from >= frame.size) return null
        val slice = frame.copyOfRange(from, minOf(to, frame.size))
        return when (encoding) {
            0 -> String(slice, Charsets.ISO_8859_1)
            1 -> String(slice, Charsets.UTF_16)
            2 -> String(slice, Charsets.UTF_16BE)
            3 -> String(slice, Charsets.UTF_8)
            else -> null
        }?.trim('\u0000')
    }

    // ── 写 ──────────────────────────────────────────────────────────────────

    /**
     * 构造 ID3v2 标签字节。
     *
     * @param version 3 = ID3v2.3（文本用 UTF-16）、4 = ID3v2.4（文本用 UTF-8）
     * @param values 帧 ID → 文本值（null 或空串表示不写）
     * @param userTexts 描述符 → 值，每个非空项写成一个 `TXXX` 帧。
     *   ReplayGain 的四个键走这里（`REPLAYGAIN_TRACK_GAIN` 等）。
     *   值传 null 或空串表示不写该帧；**删除已有帧是调用方的事**，
     *   因为 `build` 只负责构造，不知道原标签里有什么。
     * @param comments 原标签里的 `COMM` 帧（按描述符区分），原样写回；
     *   [comment] 非空时替换掉其中**空描述符**的那条。
     * @param rawFrames 未解码帧的原始字节，原样透传（见 [rawFrameBytes]）。
     */
    fun build(
        version: Int,
        values: Map<String, String?>,
        lyrics: String? = null,
        comment: String? = null,
        pictures: List<Picture> = emptyList(),
        padding: Int = 1024,
        userTexts: Map<String, String?> = emptyMap(),
        comments: List<Comment> = emptyList(),
        rawFrames: List<RawFrame> = emptyList(),
    ): ByteArray {
        val major = if (version == 4) 4 else 3
        val encoding = if (major == 4) 3 else 1
        val frames = java.io.ByteArrayOutputStream()
        for ((id, value) in values) {
            val text = value?.trim().orEmpty()
            if (text.isEmpty() || !id.matches(FRAME_ID)) continue
            // COMM 的帧体不是纯文本（多 3 字节语言码 + 描述），由下面单独写
            if (id == "COMM") continue
            frames.write(frameBytes(major, id, textFrameBody(encoding, text)))
        }
        for ((description, value) in userTexts) {
            val text = value?.trimEnd().orEmpty()
            val desc = description.trim()
            if (text.isEmpty() || desc.isEmpty()) continue
            frames.write(frameBytes(major, "TXXX", userTextBody(encoding, desc, text)))
        }
        lyrics?.takeIf { it.isNotBlank() }?.let {
            frames.write(frameBytes(major, "USLT", lyricsBody(encoding, it)))
        }
        // 多条 COMM 全部写回：带描述符的（iTunNORM / iTunSMPB）各占一帧，
        // comment 参数只覆盖「空描述符」那条（就是界面上的「注释」）
        val outgoing = comments.toMutableList()
        comment?.takeIf { it.isNotBlank() }?.let { text ->
            val index = outgoing.indexOfFirst { it.description.isEmpty() }
            if (index >= 0) {
                outgoing[index] = Comment(outgoing[index].language, "", text)
            } else {
                outgoing += Comment("XXX", "", text)
            }
        }
        for (c in outgoing) {
            if (c.text.isBlank()) continue
            frames.write(frameBytes(major, "COMM", commentBody(encoding, c.language, c.description, c.text)))
        }
        for (picture in pictures) {
            frames.write(frameBytes(major, "APIC", pictureBody(encoding, picture)))
        }
        // 未解码帧原样透传。这次重写过的帧 ID 不能再透传一份，否则会出现重复帧：
        // 文本帧以 values 的键为准，TXXX/USLT/APIC 由上面各自的结构重建。
        val rebuilt = HashSet<String>(values.keys.filter { it != "COMM" })
        rebuilt += listOf("TXXX", "USLT", "APIC")
        if (outgoing.any { it.text.isNotBlank() }) rebuilt += "COMM"
        for (frame in rawFrames) {
            if (frame.id in rebuilt) continue
            frames.write(rawFrameBytes(frame, major))
        }
        val frameBytes = frames.toByteArray()
        val bodySize = frameBytes.size + padding
        val out = java.io.ByteArrayOutputStream(HEADER_SIZE + bodySize)
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(major)
        out.write(0) // 修订号
        out.write(0) // 标志位（不写 unsynchronisation，保持结构简单）
        out.write(syncsafeBytes(bodySize))
        out.write(frameBytes)
        if (padding > 0) out.write(ByteArray(padding))
        return out.toByteArray()
    }

    private fun frameBytes(
        major: Int,
        id: String,
        body: ByteArray,
        statusFlags: Int = 0,
    ): ByteArray {
        val out = java.io.ByteArrayOutputStream(HEADER_SIZE + body.size)
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(if (major == 4) syncsafeBytes(body.size) else be32Bytes(body.size))
        out.write(statusFlags and 0xFF)
        out.write(0) // 格式标志：重写的帧不带压缩/加密/分组
        out.write(body)
        return out.toByteArray()
    }

    /**
     * 透传一个未解码帧。
     *
     * 版本相同：**原字节照抄**，帧头、状态/格式标志、帧体都不碰。
     *
     * 版本不同：只能重建帧头 ——
     * - 帧体本身与版本无关（`PRIV` / `UFID` / `POPM` 等），仍是原样字节；
     * - 状态标志（标签/文件变更保留、只读）在 2.3 与 2.4 里相差一位，需要平移；
     * - 但压缩/加密/分组/数据长度指示这些**格式**标志的语义与版本强绑定
     *   （例如 2.3 的压缩帧体以 4 字节大端解压长度开头，2.4 改成同步安全整数并要置
     *   长度指示位），改帧头会直接破坏帧体，因此拒绝整标签写入。
     */
    private fun rawFrameBytes(
        frame: RawFrame,
        major: Int,
    ): ByteArray {
        if (frame.major == major) return frame.bytes
        if (frame.formatFlags != 0) {
            throw IllegalStateException(
                "ID3v2.${frame.major} 转 ID3v2.$major 时无法透传帧 ${frame.id}" +
                    "（带压缩/加密/分组标志），已拒绝写入以免丢帧",
            )
        }
        val body = frame.bytes.copyOfRange(HEADER_SIZE, frame.bytes.size)
        val status = frame.bytes[8].toInt() and 0xFF
        val mapped = if (major == 4) status shr 1 else (status shl 1) and 0xFF
        return frameBytes(major, frame.id, body, mapped)
    }

    private fun textFrameBody(
        encoding: Int,
        text: String,
    ): ByteArray = byteArrayOf(encoding.toByte()) + encodeText(encoding, text)

    private fun lyricsBody(
        encoding: Int,
        lyrics: String,
    ): ByteArray =
        byteArrayOf(encoding.toByte()) +
            "XXX".toByteArray(Charsets.ISO_8859_1) +
            terminator(encoding) +
            encodeText(encoding, lyrics)

    /**
     * `COMM` 帧体：`编码 + 语言(3) + 描述 + 0 + 文本`。
     *
     * 与 `TXXX` 的区别就是多了 3 字节语言码。**不能当普通文本帧写**：
     * `parseComment` 会跳过语言码与描述，写成纯文本时读回来是空串，
     * 走手写写入器的容器（DFF、AAC 裸流、带 ID3v2 的 TTA）会直接回读校验失败。
     *
     * 语言与描述符按原值写回：`iTunNORM` / `iTunSMPB` 靠描述符区分，
     * 统一成 `XXX` / 空会在多条 COMM 时互相覆盖。
     */
    private fun commentBody(
        encoding: Int,
        language: String,
        description: String,
        text: String,
    ): ByteArray =
        byteArrayOf(encoding.toByte()) +
            language.padEnd(3).take(3).toByteArray(Charsets.ISO_8859_1) +
            encodeText(encoding, description) +
            terminator(encoding) +
            encodeText(encoding, text)

    /**
     * `TXXX` 帧体：`编码 + 描述符 + 0 + 值`。
     *
     * 描述符和值用同一种编码。ReplayGain 的键都是 ASCII，因此在
     * ISO-8859-1 与 UTF-8 下字节完全一致，两种编码都能被通用播放器读出。
     */
    private fun userTextBody(
        encoding: Int,
        description: String,
        value: String,
    ): ByteArray =
        byteArrayOf(encoding.toByte()) +
            encodeText(encoding, description) +
            terminator(encoding) +
            encodeText(encoding, value)

    private fun pictureBody(
        encoding: Int,
        picture: Picture,
    ): ByteArray =
        byteArrayOf(encoding.toByte()) +
            picture.mime.toByteArray(Charsets.ISO_8859_1) +
            byteArrayOf(0) +
            byteArrayOf(picture.type.toByte()) +
            encodeText(encoding, picture.description) +
            terminator(encoding) +
            picture.bytes

    private fun terminator(encoding: Int): ByteArray = if (encoding == 1 || encoding == 2) ByteArray(2) else ByteArray(1)

    private fun encodeText(
        encoding: Int,
        text: String,
    ): ByteArray =
        when (encoding) {
            0 -> text.toByteArray(Charsets.ISO_8859_1)
            1 -> text.toByteArray(Charsets.UTF_16) // 会带 BOM
            2 -> text.toByteArray(Charsets.UTF_16BE)
            else -> text.toByteArray(Charsets.UTF_8)
        }

    // ── 小工具 ──────────────────────────────────────────────────────────────

    fun syncsafe(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        ((bytes[offset].toInt() and 0x7F) shl 21) or
            ((bytes[offset + 1].toInt() and 0x7F) shl 14) or
            ((bytes[offset + 2].toInt() and 0x7F) shl 7) or
            (bytes[offset + 3].toInt() and 0x7F)

    fun syncsafeBytes(value: Int): ByteArray =
        byteArrayOf(
            ((value ushr 21) and 0x7F).toByte(),
            ((value ushr 14) and 0x7F).toByte(),
            ((value ushr 7) and 0x7F).toByte(),
            (value and 0x7F).toByte(),
        )

    fun be32(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    fun be32Bytes(value: Int): ByteArray =
        byteArrayOf(
            ((value ushr 24) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte(),
        )

    private fun deUnsynchronise(body: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(body.size)
        var i = 0
        while (i < body.size) {
            val b = body[i]
            out.write(b.toInt())
            if (b == 0xFF.toByte() && i + 1 < body.size && body[i + 1] == 0.toByte()) i += 2 else i += 1
        }
        return out.toByteArray()
    }
}
