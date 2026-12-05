// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.ui.lyrics

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.univers629.spwtagworkbench.backend.source.GroupedCandidate
import io.github.univers629.spwtagworkbench.backend.source.flattenLyricCandidates
import io.github.univers629.spwtagworkbench.core.Card
import io.github.univers629.spwtagworkbench.core.Diag
import io.github.univers629.spwtagworkbench.core.EmptyState
import io.github.univers629.spwtagworkbench.core.Glyph
import io.github.univers629.spwtagworkbench.core.Host
import io.github.univers629.spwtagworkbench.core.MenuOptions
import io.github.univers629.spwtagworkbench.core.MenuPopup
import io.github.univers629.spwtagworkbench.core.MenuRow
import io.github.univers629.spwtagworkbench.core.Salt
import io.github.univers629.spwtagworkbench.core.T
import io.github.univers629.spwtagworkbench.core.TapChip
import io.github.univers629.spwtagworkbench.core.Txt
import io.github.univers629.spwtagworkbench.core.fmtTime
import io.github.univers629.spwtagworkbench.core.i18n.L10n
import io.github.univers629.spwtagworkbench.core.sourceDoneFraction
import io.github.univers629.spwtagworkbench.data.LyricMatch
import io.github.univers629.spwtagworkbench.data.Repo
import io.github.univers629.spwtagworkbench.router.SharedKey
import io.github.univers629.spwtagworkbench.router.SpacePage
import io.github.univers629.spwtagworkbench.ui.icons.IconChevronDown
import io.github.univers629.spwtagworkbench.ui.space.DetailScaffold
import io.github.univers629.spwtagworkbench.ui.space.SharedHero
import io.github.univers629.spwtagworkbench.ui.space.TopProgressBar
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/**
 * 歌词匹配页。
 *
 * 左侧按源分组罗列网络歌词候选（每源独立，不跨源合并），
 * 右侧是逐行编辑器；点候选 → 取歌词 → 解析 → 载入编辑区 → 进草稿。
 */
@Composable
fun LyricsPage(interactive: Boolean) {
    val palette = Salt
    val lines = Repo.editedLines.ifEmpty { Repo.lines }

    // 编辑框的待提交缓冲：按曲目一份。放在页面层而不是编辑框里，
    // 是为了「写入草稿」时能先把还没去抖落盘的那一笔 flush 掉。
    val editKey = Repo.focused().key
    val lyricEdit = remember(editKey) { LyricEditBuffer(editKey) }

    LaunchedEffect(Repo.focused().key) {
        if (Repo.focused().path.isNotBlank()) Repo.searchLyrics()
    }

    DetailScaffold(
        page = SpacePage.Lyrics,
        label = L10n.t("lyrics.title"),
        interactive = interactive,
        // 进度交给槽位自己读源状态：页面根不再建立「搜索进行中」的依赖，
        // 一次检索里源状态被反复改写时，只有顶栏这一条会重组。
        progressSlot = { SourceProgressSlot() },
        actions = {
            TapChip(
                label = if (Repo.lyricMatch is LyricMatch.Searching) L10n.t("lyrics.searching") else L10n.t("lyrics.searchAgain"),
                onClick = { Repo.searchLyrics() },
                enabled = interactive,
            )
            TapChip(
                label = L10n.t("action.writeDraft"),
                onClick = {
                    // 保存前强制 flush：去抖窗口里的最后一个字也进草稿
                    lyricEdit.flush()
                    Repo.saveLyricsToDraft()
                },
                enabled = interactive && lines.isNotEmpty() && Repo.focused().hasFile,
            )
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.weight(1f)) {
                // 左侧候选列表：与曲库列（LibraryPanel）同一套外壳——
                // 圆角卡片 + cardOverlay 底色 + 0.5dp 描边，
                // 并且「向左留距、向右贴边」：start 留 10dp，end 不留，
                // 于是左边缘空出一条缝隙，右侧紧贴中间的分隔位置。
                Column(
                    modifier =
                        Modifier
                            .width(320.dp)
                            .fillMaxHeight()
                            .padding(start = 10.dp, top = 8.dp, bottom = 10.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(palette.cardOverlay)
                            .border(0.5.dp, palette.border, RoundedCornerShape(14.dp)),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(50.dp).padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Txt(L10n.t("lyrics.candidates"), size = T.heading, color = palette.text, maxLines = 1)
                        Spacer(Modifier.weight(1f))
                        Txt(
                            text = Repo.lyricSource.ifBlank { "—" },
                            size = T.micro,
                            color = palette.textTertiary,
                            maxLines = 1,
                        )
                    }
                    // 不再画分割线：曲库列也没有，靠标题高度与列表留白区分层次
                    // weight(1f) 是必需的：LyricCandidateList 内部用 fillMaxSize，
                    // 不限制高度它会把下面的设置区整个挤出可视区。
                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        LyricCandidateList(interactive)
                    }
                    // 左下角：歌词设置区（对齐参考项目 1.2.0 的 lyricSettingsPanel）
                    LyricSettingsPanel()
                }

                // 中间不再画竖分割线：两侧都是圆角卡片，各自有描边，
                // 再加一条竖线会显得割裂。

                // 右侧歌词区：与主视图的「歌词编辑」是同一个共享元素，
                // 两页切换时这块会连续飞过去（和封面飞进封面匹配页同一机制）。
                SharedHero(
                    SpacePage.Lyrics,
                    SharedKey.Lyrics,
                    Modifier.weight(1f).fillMaxHeight().padding(10.dp),
                ) {
                    Card(
                        modifier = Modifier.fillMaxSize(),
                        color = palette.card,
                        outline = palette.border,
                    ) {
                        if (lines.isEmpty()) {
                            EmptyState(
                                glyph = "♪",
                                title = if (Repo.lyricsLoading) L10n.t("lyrics.loading") else L10n.t("lyrics.empty"),
                                hint = L10n.t("lyrics.emptyHint"),
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            SourceTextEditor(Modifier.fillMaxSize(), lyricEdit)
                        }
                    }
                }
            }
        }
    }
}

/**
 * 顶栏进度槽位：**自己读源状态、自己画条**。
 *
 * 一次多源检索里 `Repo.lyricMatch` 会被反复改写（搜索中 → 逐源回填 → 完成），
 * 如果像原来那样在页面根算 `sourceDoneFraction(...)`，每写一次整页
 * （候选列表 + 编辑框）都要重组一遍。这里把读取收进槽位，
 * 再用 `derivedStateOf` 只暴露「已完成源数 / 总源数」这一个比例：
 * 比例没变就不通知，顶栏这几 dp 也不会重画。
 */
@Composable
private fun SourceProgressSlot() {
    val fraction by remember { derivedStateOf { sourceDoneFraction(Repo.lyricSourceStates()) } }
    val value = fraction ?: return
    TopProgressBar(value)
}

/** 摊平后的候选行：逐字标记在摊平时算一次，行内不再回查 [Repo]。 */
private data class CandidateRowData(
    val item: GroupedCandidate,
    val wordSynced: Boolean,
)

@Composable
private fun LyricCandidateList(interactive: Boolean) {
    val palette = Salt
    when (val state = Repo.lyricMatch) {
        is LyricMatch.Idle ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Txt(L10n.t("lyrics.autoSearchHint"), size = T.micro, color = palette.textTertiary, maxLines = 1)
            }

        is LyricMatch.Searching ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Txt(L10n.t("lyrics.multiSearching"), size = T.caption, color = palette.textSecondary, maxLines = 1)
            }

        is LyricMatch.Failed ->
            Column(Modifier.fillMaxSize().padding(14.dp)) {
                Txt(L10n.t("lyrics.searchFailed"), size = T.caption, color = palette.error, maxLines = 1)
                Spacer(Modifier.height(4.dp))
                Txt(state.reason, size = T.micro, color = palette.textTertiary, maxLines = 4)
            }

        is LyricMatch.Done -> {
            val groups = state.groups
            // 不再按源分组：五个源摊平成一张表，已确认逐字的全部排在最前。
            // 每行副标题已带源名，摊平不损失信息；组间顺序（源权重）留作第三层 tie-break。
            //
            // **摊平只在结果集或逐字确认集变化时重做**：逐字粒度是补取回来的，
            // 每到一批都会改确认集（这确实要重排，逐字优先是排序键之一），
            // 但滚动、悬停、页面动画这些无关重组不该把整张表再摊一遍。
            // 逐字标记也在这里算进行数据，行内不再每条回查一次 Repo。
            val confirmed = Repo.wordSyncedCandidates
            val rows =
                remember(groups, confirmed) {
                    flattenLyricCandidates(groups) {
                        Repo.isWordSyncedCandidate(it.candidate.sourceId, it.candidate.remoteId)
                    }.map { item ->
                        CandidateRowData(
                            item = item,
                            wordSynced =
                                Repo.isWordSyncedCandidate(
                                    item.candidate.sourceId,
                                    item.candidate.remoteId,
                                ),
                        )
                    }
                }
            // 顺序是本页最容易「看着像 bug」的东西：逐字是补取回来的，会分几批落位。
            // 记一行完整顺序进 diag.log，「逐字没排到前面」这类反馈能直接对着日志看。
            LaunchedEffect(rows) {
                if (rows.isEmpty()) return@LaunchedEffect
                Diag.log(
                    "lyric-candidates: " +
                        rows.joinToString(" | ") { row ->
                            val c = row.item.candidate
                            "${c.sourceLabel}/${c.title}#${row.item.level}${if (row.wordSynced) "·逐字" else ""}"
                        },
                )
            }
            if (rows.isEmpty()) {
                EmptyState(
                    glyph = "♪",
                    title = L10n.t("lyrics.noMatch"),
                    hint = L10n.t("lyrics.noMatchHint"),
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                // 候选列表要**显式持有滚动状态**：不传 state 时滚动位置不受控，
                // 新一轮搜索结束后会停在上一次翻到的位置，用户得往上翻才看得到
                // 排在最前的候选。这里在结果集变化时滚回顶部。
                val listState = rememberLazyListState()
                // 用「源数 + 候选总数」当信号：只有换了结果集才回顶。
                // 不能用行的顺序当 key：逐字粒度确认后行会重排，滚动位置会被重置。
                val resultKey = groups.size to rows.size
                LaunchedEffect(resultKey) {
                    if (rows.isNotEmpty()) listState.scrollToItem(0)
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    // 与曲库列表一致：横向 8 / 纵向 4，行间距由每行自身的 1dp padding 提供
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    // 上限已在数据层截断（Aggregator.MAX_PER_SOURCE，按源），这里不再重复 take
                    items(
                        items = rows,
                        key = { "${it.item.candidate.sourceId}-${it.item.candidate.remoteId}" },
                    ) { row ->
                        CandidateRow(
                            row = row,
                            interactive = interactive,
                            onClick = { Repo.chooseGroupedLyrics(row.item.candidate.sourceId, row.item.candidate) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CandidateRow(
    row: CandidateRowData,
    interactive: Boolean,
    onClick: () -> Unit,
) {
    val palette = Salt
    val item = row.item
    val duration = item.candidate.durationMs
    // 与曲库列表（LibraryPanel.LibraryRow）保持同一套视觉：
    // 圆角 9dp、行间 1dp、选中用 selected 底色、两行文本（标题 + 副标题）。
    //
    // 「逐字」只在**已确认**时标：搜索接口不告诉粒度，没取过词的候选不加标记。
    // 已确认的来源只有两个：点击候选时取得的歌词，以及逐字能力源的粒度补取
    // （见 Repo.inspectWordSyncedCandidates）。
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(vertical = 1.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(Color.Transparent)
                .clickable(enabled = interactive, onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Txt(
                text = item.candidate.title.ifBlank { L10n.t("sidebar.unknownTitle") },
                size = T.label,
                color = palette.textSecondary,
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            Txt(
                text =
                    buildString {
                        append(item.candidate.sourceLabel)
                        append(" · ")
                        append(item.candidate.artist.ifBlank { L10n.t("sidebar.unknownArtist") })
                        if (item.candidate.album.isNotBlank()) append(" · ").append(item.candidate.album)
                    },
                size = T.micro,
                color = palette.textTertiary,
                maxLines = 1,
            )
        }

        // 「逐字」：已确认才显示，未确认的候选不加标记。
        // 判定结果随摊平数据一起带下来（row.wordSynced），行内不再回查 Repo。
        if (row.wordSynced) {
            Spacer(Modifier.width(8.dp))
            Txt(
                text = L10n.t("lyrics.wordSynced"),
                size = T.micro,
                color = palette.accent,
                maxLines = 1,
            )
        }

        // 右侧：时长（分:秒）。原来这里是「精确/核心/相似/弱」评分，
        // 对挑歌词没有参考价值——用户关心的是时长对不对得上。
        if (duration > 0) {
            Spacer(Modifier.width(8.dp))
            Txt(
                text = fmtTime(duration),
                size = T.micro,
                color = palette.textTertiary,
                maxLines = 1,
            )
        }
    }
}

/**
 * 歌词源文本编辑区：显示文件里的原始歌词，**不做任何解析**。
 *
 * 与主视图右栏的「歌词编辑」是同一份内容、同一个共享元素，
 * 两页切换时这块会连续移动过去。
 *
 * 显示内容**直接来自 [Repo.lyricText]**，不透过草稿：
 * 草稿是「等待写盘的内容」，而 `lyricText` 是「按当前设置渲染出来的显示内容」。
 * 之前先读草稿，导致轨道一过滤就把中间结果钉在草稿里，
 * 之后再怎么改设置界面都读那份旧草稿——看起来就是「点了没反应」。
 *
 * **写回是去抖的**：原来每个按键都调一次 `Repo.updateLyricText`，
 * 那一次调用会连改 `lyricBase` / `lyricText` / 草稿版本号三处全局状态，
 * 一次按键就引发整页（含候选列表）重组。现在按键只改本地缓冲，
 * 停手 [LYRIC_EDIT_DEBOUNCE_MS] 毫秒后才写一次；失焦、切页、写草稿前强制 flush。
 */
@Composable
private fun SourceTextEditor(
    modifier: Modifier,
    edit: LyricEditBuffer,
) {
    val palette = Salt
    // 单一真相：Repo.lyricText（由 renderLyrics 从基准算出）
    val current = Repo.lyricText

    // 外部改动（切格式 / 调偏移 / 切轨道 / 换歌）必须覆盖本地缓冲，
    // 否则编辑过的内容会一直盖住新算出的文本——这正是「点了设置没反应」的原因。
    LaunchedEffect(current) { edit.externalChanged(current) }

    // 去抖：`collectLatest` 在每次按键时取消上一轮 delay，等价于 debounce，
    // 又不用 FlowPreview 的 debounce 操作符。
    LaunchedEffect(edit) {
        snapshotFlow { edit.pending }
            .collectLatest { value ->
                if (value == null) return@collectLatest
                delay(LYRIC_EDIT_DEBOUNCE_MS)
                edit.flush()
            }
    }

    // 切页 / 切歌会卸载本子树：卸载前把还没去抖出去的那一笔落进 Repo。
    // 缓冲自己会挡住「已经切歌」与「外部文本已变」两种情况，不会写错曲目。
    DisposableEffect(edit) {
        onDispose { edit.flush() }
    }

    val text = edit.pending ?: current

    Box(
        modifier =
            modifier
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(palette.hover)
                .padding(horizontal = 10.dp, vertical = 8.dp),
    ) {
        BasicTextField(
            value = text,
            onValueChange = { value ->
                // 只动本地缓冲：基准内容等去抖到点再一起改
                edit.type(value)
            },
            modifier =
                Modifier
                    .fillMaxSize()
                    // 失焦是「用户以为写完了」的信号：立即 flush，不等去抖
                    .onFocusChanged { state -> if (!state.isFocused) edit.flush() },
            textStyle =
                TextStyle(
                    color = palette.text,
                    fontSize = T.body,
                    fontFamily = Host.sans,
                    lineHeight = 20.sp,
                ),
            cursorBrush = SolidColor(palette.accent),
            decorationBox = { inner ->
                Box {
                    if (text.isEmpty()) {
                        Txt(
                            text = L10n.t("lyrics.emptyHint"),
                            size = T.body,
                            color = palette.textTertiary,
                            maxLines = 1,
                        )
                    }
                    inner()
                }
            },
        )
    }
}

/**
 * 打轴之外的一笔歌词编辑缓冲（按曲目一份，由页面持有）。
 *
 * 只做三件事：暂存按键、去抖后写回、外部改动优先。
 */
private class LyricEditBuffer(
    /** 这份缓冲归属的曲目 key；写回时校验，避免旧歌的文本落进新歌的草稿。 */
    private val ownerKey: String,
) {
    /** 用户正在编辑的文本；null 表示没有本地改动，显示 [Repo.lyricText]。 */
    var pending by mutableStateOf<String?>(null)
        private set

    /** 这份缓冲最后一次观察到的 `Repo.lyricText`；null 表示还没观察过。 */
    private var external: String? = null

    fun type(value: String) {
        pending = value
    }

    /** Repo 侧文本变了：记下新值；有本地改动就作废（外部改动优先）。 */
    fun externalChanged(current: String) {
        external = current
        val value = pending ?: return
        if (value != current) pending = null
    }

    /**
     * 把缓冲写回 Repo。重复调用幂等。
     *
     * 两道门槛都是为了「写对地方」：
     * - 曲目已经切走：`updateLyricText` 写的是**当前聚焦曲目**的草稿，
     *   此时写旧文本等于把 A 歌的歌词录进 B 歌；
     * - Repo 的文本在观察之后又被改过（清空 / 重新解析）：外部改动优先。
     */
    fun flush() {
        val value = pending ?: return
        val current = Repo.lyricText
        val seen = external
        if (ownerKey.isEmpty() || Repo.focused().key != ownerKey || (seen != null && current != seen)) {
            pending = null
            return
        }
        external = value
        if (value == current) return
        Repo.updateLyricText(value)
    }
}

/** 歌词编辑去抖窗口（毫秒）：停手这么久才写一次 Repo。 */
private const val LYRIC_EDIT_DEBOUNCE_MS = 150L

/**
 * 歌词设置区：候选列表下方的圆角卡片。
 *
 * 对齐参考项目 1.2.0 的 `lyricSettingsPanel`（两组两列）：
 * - 歌词格式：LRC / SPL / TTML / 纯文本
 * - 偏移量：整首歌词时间轴平移（毫秒）
 * - 转简 / 转繁：中文简繁互换
 * - 原文 / 译文 / 罗马音：按语言类别筛选（逐行/逐字后缀由解析器识别）
 *
 * 所有改动都直接作用于右栏的源文本，改完即进草稿，点保存才写文件。
 */
@Composable
private fun LyricSettingsPanel() {
    val palette = Salt
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.hover)
                .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // 第一行：歌词格式下拉 + 偏移量
        // 偏移的「重置」不单独给按钮：把加减调到 0 就是归零，符合直觉。
        Row(verticalAlignment = Alignment.CenterVertically) {
            Txt(L10n.t("lyrics.format"), size = T.micro, color = palette.textTertiary, maxLines = 1)
            Spacer(Modifier.width(6.dp))
            LyricFormatDropdown(
                current = Repo.lyricFormatChoice ?: L10n.t("lyrics.original"),
                onPick = { pick ->
                    if (pick == L10n.t("lyrics.original")) Repo.clearLyricFormat() else Repo.convertLyricFormat(pick)
                },
            )
            Spacer(Modifier.weight(1f))
            Txt(L10n.t("lyrics.offset"), size = T.micro, color = palette.textTertiary, maxLines = 1)
            Spacer(Modifier.width(6.dp))
            // 偏移量是「设置值」而不是对文本的累积修改，所以减到 0 就等于完全没偏移过。
            StepButton("−", enabled = Repo.lyricOffsetMs > -1000) { Repo.shiftLyrics(-100) }
            Spacer(Modifier.width(2.dp))
            // 带单位：只写数字会让人不知道是毫秒还是别的
            Txt(
                text = "${Repo.lyricOffsetMs} ms",
                size = T.micro,
                color = if (Repo.lyricOffsetMs == 0) palette.textTertiary else palette.accent,
                maxLines = 1,
            )
            Spacer(Modifier.width(2.dp))
            StepButton("+", enabled = Repo.lyricOffsetMs < 1000) { Repo.shiftLyrics(100) }
        }
        // 第二行：简繁转换 + 语言轨道筛选（原文 / 译文 / 罗马音）
        Row(verticalAlignment = Alignment.CenterVertically) {
            Txt(L10n.t("lyrics.script"), size = T.micro, color = palette.textTertiary, maxLines = 1)
            Spacer(Modifier.width(6.dp))
            TapChip(label = L10n.t("lyrics.toSimplified"), onClick = { Repo.convertLyricsChinese(false) })
            Spacer(Modifier.width(4.dp))
            TapChip(label = L10n.t("lyrics.toTraditional"), onClick = { Repo.convertLyricsChinese(true) })
            Spacer(Modifier.weight(1f))
            // 语言轨道：同一时间戳的第 1/2/3 条依次是原文/译文/罗马音
            LanguageToggle(L10n.t("lyrics.sourceText"), Repo.lyricShowOriginal) { Repo.setLyricLanguage(0, it) }
            Spacer(Modifier.width(4.dp))
            LanguageToggle(L10n.t("lyrics.translation"), Repo.lyricShowTranslation) { Repo.setLyricLanguage(1, it) }
            Spacer(Modifier.width(4.dp))
            LanguageToggle(L10n.t("lyrics.romanization"), Repo.lyricShowRomanization) { Repo.setLyricLanguage(2, it) }
        }
    }
}

/** 语言轨道开关：选中时 accent 描边，未选时灰字。 */
@Composable
private fun LanguageToggle(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val palette = Salt
    Box(
        modifier =
            Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(if (checked) palette.selected else palette.hover)
                .clickable { onChange(!checked) }
                .padding(horizontal = 6.dp, vertical = 3.dp),
    ) {
        Txt(
            text = label,
            size = T.micro,
            color = if (checked) palette.accent else palette.textTertiary,
            maxLines = 1,
        )
    }
}

/**
 * 歌词格式下拉：与工具栏「标签源」用同一套 [MenuPopup] / [MenuRow]。
 *
 * 设置区在窗口底部附近，下拉必须**向上展开**——[MenuPopup] 的定位器会在
 * 下方放不下时自动翻到按钮上方，所以这里不用额外判断。
 */
@Composable
private fun LyricFormatDropdown(
    current: String,
    onPick: (String) -> Unit,
) {
    val palette = Salt
    var open by remember { mutableStateOf(false) }
    Box {
        // 触发按钮：与工具栏 ToolButton 同样的形状与 hover 反馈
        Row(
            modifier =
                Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(if (open) palette.selected else palette.cardRaised)
                    .clickable { open = !open }
                    .padding(start = 8.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Txt(current, size = T.micro, color = palette.textSecondary, maxLines = 1)
            Spacer(Modifier.width(4.dp))
            IconChevronDown(color = palette.textTertiary, modifier = Modifier.size(10.dp))
        }
        MenuPopup(
            expanded = open,
            onDismiss = { open = false },
            width = 140.dp,
        ) {
            // 「原始」也是选项（不做转换），和其余格式一起进受高度限制的滚动区
            MenuOptions(count = LYRIC_FORMATS.size + 1, maxRows = FORMAT_MENU_MAX_ROWS) {
                item {
                    MenuRow(
                        label = L10n.t("lyrics.original"),
                        checked = current == L10n.t("lyrics.original"),
                        onClick = {
                            open = false
                            onPick(L10n.t("lyrics.original"))
                        },
                    )
                }
                items(LYRIC_FORMATS) { format ->
                    MenuRow(
                        label = format,
                        checked = format == current,
                        onClick = {
                            open = false
                            if (format != current) onPick(format)
                        },
                    )
                }
            }
        }
    }
}

/** 小圆形加减按钮（偏移量用）。 */
@Composable
private fun StepButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val palette = Salt
    Box(
        modifier =
            Modifier
                .size(20.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (enabled) palette.cardRaised else palette.hover)
                .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Txt(label, size = Glyph.inline, color = palette.textSecondary, maxLines = 1)
    }
}

/**
 * 下拉里列出的**可写出**格式。
 *
 * 直接取 [LyricsFormat.Format] 的 label 再排除掉只读的那几个，避免两处维护：
 * - `TTML`：只保留解析（用户自带的 TTML 文件能读），不提供写出
 *   因为 TTML 实际只存在于 Apple Music，而取它需要账号凭据，本插件没有合法取源。
 */
private val LYRIC_FORMATS =
    io.github.univers629.spwtagworkbench.backend.lyrics.LyricsFormat.Format.entries
        .filter { it != io.github.univers629.spwtagworkbench.backend.lyrics.LyricsFormat.Format.TTML }
        .map { it.label }

/** 歌词格式下拉最多显示的行数（含「原始」），其余滚动。 */
private const val FORMAT_MENU_MAX_ROWS = 8
