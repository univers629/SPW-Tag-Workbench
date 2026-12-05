// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.core

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.xuncorp.spw.workshop.api.WorkshopApi

/**
 * 插件设置。读写宿主提供的配置文件，并在设置页改动时实时同步到界面。
 */
object Settings {
    var sidebarRail by mutableStateOf(true)
        private set

    /**
     * 是否在宿主顶部标题栏显示插件的「召唤按钮」。
     *
     * 由宿主「模组管理」页的 `titlebar.entry` 开关控制；关闭时按钮不绘制，
     * 但注册仍然保留 —— 反复装卸钩子比「画个空按钮」更容易出问题。
     */
    var titlebarEntry by mutableStateOf(true)
        private set

    /**
     * 顶部按钮排在宿主 Quick 按钮的哪一侧：`left`（默认）或 `right`。
     *
     * 由宿主「模组管理」页的 `titlebar.position` 列表项控制。这是**插入点**的选择，
     * 不是像素坐标：宿主标题栏是固定结构的 Row，插件只能挑「挂在哪个兄弟之后」。
     */
    var titlebarPosition by mutableStateOf("left")
        private set

    /**
     * 顶部按钮**点击时做什么**：`workbench`（默认）或 `sidebar`。
     *
     * 由宿主「模组管理」页的 `titlebar.action` 列表项控制。
     *
     * 按钮本身**没有下拉菜单**：单击就执行这里选定的动作。
     * 选择放在宿主设置页，而不是点开菜单再选 —— 标题栏按钮应当一键直达。
     */
    var titlebarAction by mutableStateOf(TITLEBAR_ACTION_WORKBENCH)
        private set

    /**
     * 主视图是否显示封面下方那两个「艺术家封面」小槽。
     *
     * 由宿主「模组管理」页的 `view.showArtistSlots` 开关控制——插件的所有设置项
     * 统一在那里改，插件自己不再维护一份界面。这里只是把值读进内存供界面使用。
     */
    var showArtistSlots by mutableStateOf(true)

    /**
     * 批量匹配时「已有标签」的处理策略，取值见 [io.github.univers629.spwtagworkbench.data.MatchingPolicy]。
     *
     * 由宿主「模组管理」页的 `matching.policy` 列表项控制。
     */
    var matchingPolicy by mutableStateOf("fill")
        private set

    /**
     * 写 MP3 等 ID3v2 容器时使用的标签版本与文本编码。
     *
     * 3 = ID3v2.3 + UTF-16，4 = ID3v2.4 + UTF-8；由宿主「模组管理」页的
     * `tags.id3v2` 列表项控制，默认 3（旧播放器兼容性更好）。
     */
    var id3v2Version by mutableStateOf(3)
        internal set

    /**
     * 强制不透明：`replaceComposable` 失败时置位。
     * 那种情况下宿主内容还在自己画，让页面透明不会透出材质，只会露出宿主 UI。
     */
    var forceOpaque by mutableStateOf(false)

    /**
     * 各音源启用状态。
     *
     * 默认值与 `preference_config.json` 里声明的 `sources.<id>.enabled` 保持一致；
     * 真实值由 [read] 从配置读入，宿主「模组管理」页改完即生效。
     */
    private val sourceEnabled =
        mutableStateMapOf(
            "itunes" to true,
            "lrclib" to true,
            "netease" to true,
            "qqmusic" to true,
            "kugou" to true,
        )

    fun isSourceEnabled(id: String): Boolean = sourceEnabled[id] ?: true

    /**
     * 检索到 QQ 的 `volume`（回放增益）时，是否自动预填进草稿。
     *
     * 默认**关闭**：源侧增益是摘要型数据，检索歌词 / 封面时顺手改掉草稿，
     * 会让「只想看候选」变成「多了两行未保存字段」。开启后由
     * `Repo.stageQqGainDraft` 在命中 QQ 候选时暂存，仍要用户点保存才落盘。
     *
     * 由宿主「模组管理」页的 `sources.qqmusic.gain` 开关控制。
     */
    var qqGainAutoStage by mutableStateOf(false)
        private set

    /** 源开关变化标记：聚合器在下一次取可用源时消费并清空检索缓存。 */
    private val sourceToggleFlag = java.util.concurrent.atomic
        .AtomicBoolean(false)

    /** 取出并清除「源开关已变化」标记。 */
    fun consumeSourceToggle(): Boolean = sourceToggleFlag.getAndSet(false)

    fun setSourceEnabled(
        id: String,
        enabled: Boolean,
    ) {
        sourceEnabled[id] = enabled
        sourceToggleFlag.set(true)
        runCatching {
            val config = helper ?: return@runCatching
            config.set("sources.$id.enabled", enabled)
            config.save()
        }
    }

    private var helper: com.xuncorp.spw.workshop.api.config.ConfigHelper? = null

    /**
     * 创建 [helper] 的配置管理器。
     *
     * 必须留引用：移除监听器要拿同一个 manager，之前 `load()` 里新建即丢，
     * 结果监听器永远移不掉。
     */
    private var configManager: com.xuncorp.spw.workshop.api.config.ConfigManager? = null

    private var listenerRegistered = false

    /** 配置是否已装载：停用（[unload]）后迟到的监听回调不再写 Compose 状态。 */
    @Volatile
    private var loaded = false

    /**
     * 配置变化监听器。
     *
     * **必须是字段**：注册时传匿名 lambda 的话，[unload] 里的
     * `removeConfigChangeListener` 拿不到同一个实例，监听器就永远留在宿主里 ——
     * 停用后仍会回调，并去改一个已经停用实例的 Compose 状态。
     *
     * 类型写成 `Consumer` 而不是 Kotlin 函数类型：宿主 API 的参数就是
     * `java.util.function.Consumer`，函数类型值无法原样传给移除接口。
     *
     * **只在 [load] 里创建、[unload] 里丢弃**，不要写成带初始化器的 `val`：
     * 那会让 `Settings.<clinit>` 去解析 `ConfigHelper`，而宿主 API 是 `compileOnly`，
     * 纯 JVM 单测（写标签路径会读 `Settings.id3v2Version`）没有这个类，
     * 类初始化会直接抛 `NoClassDefFoundError`，把「写标签」整条链路带崩。
     */
    private var changeListener: java.util.function.Consumer<com.xuncorp.spw.workshop.api.config.ConfigHelper>? = null

    /**
     * 配置回调入口：在这里做线程切换。
     *
     * 回调线程由宿主决定，而 [read] 要写 Compose 状态，只能在 EDT 上做。
     */
    private fun applyFrom(changed: com.xuncorp.spw.workshop.api.config.ConfigHelper) {
        if (!loaded) return
        if (javax.swing.SwingUtilities.isEventDispatchThread()) {
            read(changed)
            return
        }
        javax.swing.SwingUtilities.invokeLater {
            // 排队期间可能已经停用：二次检查，不写已停用实例的状态
            if (loaded) runCatching { read(changed) }
        }
    }

    fun load() {
        runCatching {
            val manager = WorkshopApi.manager.createConfigManager()
            // 与 preference_config.json 里声明的 config 文件名一致
            val config = manager.getConfig("config.json").also { runCatching { it.reload() } }
            helper = config
            configManager = manager
            loaded = true
            read(config)
            // 重复 load()（停用 → 再启用）不重复注册
            if (!listenerRegistered) {
                val listener = changeListener ?: newChangeListener().also { changeListener = it }
                listenerRegistered = true
                runCatching { manager.addConfigChangeListener(listener) }
                    .onFailure { listenerRegistered = false }
            }
        }
    }

    /** 延迟创建监听器：见 [changeListener] 上关于 `compileOnly` 宿主 API 的说明。 */
    private fun newChangeListener() =
        java.util.function.Consumer<com.xuncorp.spw.workshop.api.config.ConfigHelper> { changed ->
            applyFrom(changed)
        }

    /**
     * 停用：移除配置监听器并断开 manager / helper 引用。
     *
     * 宿主用 `DefaultPluginManager`，停用后实例被复用、再启用时又会调一次 [load]：
     * 不移除就会累积监听器，而且已停用实例仍会响应配置变化。
     */
    fun unload() {
        loaded = false
        changeListener?.let { listener ->
            runCatching { configManager?.removeConfigChangeListener(listener) }
        }
        changeListener = null
        helper = null
        configManager = null
        listenerRegistered = false
    }

    /**
     * 重新从磁盘读一次配置。
     *
     * 宿主配置页的写入**不会**触发 [addConfigChangeListener]——那个回调只在
     * 插件自己 `save()` 时来。所以从宿主配置页改完开关回到工作台时，
     * 内存里的值还是旧的，结果是改了设置但主视图不变。
     *
     * 工作台每次打开时调用本方法，即可让外部改动生效。
     *
     * **失败要能看出来**：以前整段 `runCatching` 吞掉，页面照常打开、设置仍是旧值，
     * 现象和「没改配置」一模一样。现在返回是否成功，失败写一条 diag.log。
     *
     * @return true 表示配置已重新读入并应用；false 表示失败（原因见日志）。
     */
    fun refresh(): Boolean {
        val config = helper
        if (config == null) {
            // 从未 load 成功（或已 unload）：重装一次，而不是静默 return
            Diag.log("settings: refresh 时还没有配置句柄（从未装载或已卸载），尝试重新 load()")
            load()
            if (helper == null) {
                Diag.log("settings: refresh 失败 —— 重新 load() 仍未拿到配置句柄")
                return false
            }
            // load() 内部已经 read() 过一遍，这里不必再读
            return true
        }
        val reloaded = runCatching { config.reload() }
        val failure = reloaded.exceptionOrNull()
        if (failure != null) {
            Diag.log("settings: refresh 失败 —— reload() 抛 ${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(120)}")
            return false
        }
        if (!reloaded.getOrDefault(false)) {
            Diag.log("settings: refresh 失败 —— reload() 返回 false（配置文件不存在或读不出来）")
            return false
        }
        return runCatching {
            read(config)
            true
        }.getOrElse { t ->
            Diag.log("settings: refresh 失败 —— 应用配置时抛 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(120)}")
            false
        }
    }

    private fun read(config: com.xuncorp.spw.workshop.api.config.ConfigHelper) {
        sidebarRail =
            runCatching {
                config.get<Boolean>("sidebar.rail", true) ?: true
            }.getOrDefault(true)
        titlebarEntry =
            runCatching {
                config.get<Boolean>(TITLEBAR_ENTRY_KEY, true) ?: true
            }.getOrDefault(true)
        titlebarPosition =
            runCatching {
                when (config.get<String>(TITLEBAR_POSITION_KEY, "left") ?: "left") {
                    "right" -> "right"
                    else -> "left"
                }
            }.getOrDefault("left")
        titlebarAction =
            runCatching {
                when (config.get<String>(TITLEBAR_ACTION_KEY, TITLEBAR_ACTION_WORKBENCH)) {
                    TITLEBAR_ACTION_SIDEBAR -> TITLEBAR_ACTION_SIDEBAR
                    else -> TITLEBAR_ACTION_WORKBENCH
                }
            }.getOrDefault(TITLEBAR_ACTION_WORKBENCH)
        showArtistSlots =
            runCatching {
                config.get<Boolean>(SHOW_ARTIST_SLOTS_KEY, true) ?: true
            }.getOrDefault(true)
        matchingPolicy =
            runCatching {
                config.get<String>(MATCHING_POLICY_KEY, "fill") ?: "fill"
            }.getOrDefault("fill")
        // 音源开关也从配置读，宿主「模组管理」页改完才能反映到工具栏下拉
        id3v2Version =
            runCatching {
                when (config.get<String>(ID3V2_VERSION_KEY, "23") ?: "23") {
                    "24" -> 4
                    else -> 3
                }
            }.getOrDefault(3)
        // 音源开关也从配置读，宿主「模组管理」页改完才能反映到主视图的音源条
        for (id in sourceEnabled.keys.toList()) {
            sourceEnabled[id] =
                runCatching {
                    config.get<Boolean>("sources.$id.enabled", true) ?: true
                }.getOrDefault(true)
        }
        qqGainAutoStage =
            runCatching {
                config.get<Boolean>(QQ_GAIN_KEY, false) ?: false
            }.getOrDefault(false)
    }

    private const val QQ_GAIN_KEY = "sources.qqmusic.gain"

    private const val SHOW_ARTIST_SLOTS_KEY = "view.showArtistSlots"
    private const val MATCHING_POLICY_KEY = "matching.policy"
    private const val ID3V2_VERSION_KEY = "tags.id3v2"
    private const val TITLEBAR_ENTRY_KEY = "titlebar.entry"
    private const val TITLEBAR_POSITION_KEY = "titlebar.position"
    private const val TITLEBAR_ACTION_KEY = "titlebar.action"

    /** `titlebar.action` 的取值：打开工作台（默认） / 开合侧边栏。 */
    const val TITLEBAR_ACTION_WORKBENCH = "workbench"
    const val TITLEBAR_ACTION_SIDEBAR = "sidebar"
}
