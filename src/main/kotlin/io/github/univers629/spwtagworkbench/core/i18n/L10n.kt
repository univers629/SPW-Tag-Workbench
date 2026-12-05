// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.core.i18n

import io.github.univers629.spwtagworkbench.backend.model.TagField
import io.github.univers629.spwtagworkbench.core.Diag
import java.util.Properties

/**
 * 插件界面文案。
 *
 * 语言在插件启动时确定（见 [install]），之后界面直接读 [t]，不再随宿主切换语言变化。
 * 查表顺序：当前语言 → 英文 → 中文 → key 本身，保证任何缺失翻译都能显示可读文本。
 */
object L10n {
    private var current: Lang = Lang.ZH
    private var primary: Map<String, String> = emptyMap()
    private var english: Map<String, String> = emptyMap()
    private var chinese: Map<String, String> = emptyMap()

    @Volatile
    private var requested: String = ""

    /** 当前生效语言。 */
    val lang: Lang get() = current

    /**
     * 按语言标签确定本次启用使用的文案表。
     *
     * **这里不读文件**：`start()` 在宿主界面线程上执行，而加载两条 properties 实测要 97ms
     * （首次触发 `java.util.Properties` 与 zip 读取的类初始化，见
     * `perf: start 总计 …［env=… l10n=…］`）。真正的读取交给 [load]，由后台线程预热，
     * 万一界面先查表，[t] 会同步兜底，保证任何情况下都不会显示原始 key。
     */
    fun install(tag: String) {
        val resolved = Lang.resolve(tag)
        if (resolved != current) {
            primary = emptyMap()
            english = emptyMap()
            chinese = emptyMap()
        }
        current = resolved
        requested = tag
    }

    /**
     * 读入文案表；重复调用无副作用（已加载就直接返回）。
     *
     * 由启动后的后台线程调用，也可由首次 [t] 兜底触发。
     */
    @Synchronized
    fun load() {
        if (primary.isNotEmpty()) return
        chinese = loadBundle(Lang.ZH)
        english = loadBundle(Lang.EN)
        primary =
            when (current) {
                Lang.ZH -> chinese
                Lang.EN -> english
                else -> loadBundle(current)
            }
        Diag.log("i18n: tag=$requested lang=${current.tag} keys=${primary.size}")
    }

    /** 取文案；[args] 会按 `String.format` 规则替换占位符。 */
    fun t(
        key: String,
        vararg args: Any?,
    ): String {
        // 后台预热还没完成时（例如宿主启动后立即组合插件界面）在这里同步补齐
        if (primary.isEmpty()) {
            load()
        }
        val raw = primary[key] ?: english[key] ?: chinese[key] ?: key
        return if (args.isEmpty()) raw else raw.format(*args)
    }

    /** 标签字段名（标题 / 艺术家 / 增益 …）。 */
    fun tagLabel(field: TagField): String = t(fieldKey(field))

    /** 标签字段名，按宿主字段枚举的固定顺序给键，未知字段回退到宿主原始标签。 */
    private fun fieldKey(field: TagField): String =
        when (field) {
            TagField.Title -> "field.title"
            TagField.Artist -> "field.artist"
            TagField.Album -> "field.album"
            TagField.Year -> "field.year"
            TagField.Track -> "field.track"
            TagField.Disc -> "field.disc"
            TagField.Genre -> "field.genre"
            TagField.AlbumArtist -> "field.albumArtist"
            TagField.Composer -> "field.composer"
            TagField.Lyricist -> "field.lyricist"
            TagField.Comment -> "field.comment"
            TagField.ReplayGainTrackGain -> "field.replayGainTrackGain"
            TagField.ReplayGainTrackPeak -> "field.replayGainTrackPeak"
            TagField.ReplayGainAlbumGain -> "field.replayGainAlbumGain"
            TagField.ReplayGainAlbumPeak -> "field.replayGainAlbumPeak"
            TagField.Lyrics -> field.tagKey
        }

    private fun loadBundle(lang: Lang): Map<String, String> {
        val name = "/i18n/strings-${lang.tag}.properties"
        val stream = L10n::class.java.getResourceAsStream(name) ?: run {
            Diag.log("i18n: 缺少资源 $name")
            return emptyMap()
        }
        return stream.use { input ->
            val properties = Properties()
            properties.load(input.reader(Charsets.UTF_8))
            properties.stringPropertyNames().associateWith { properties.getProperty(it) }
        }
    }
}
