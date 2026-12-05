// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package io.github.univers629.spwtagworkbench

import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.SpwPlugin
import com.xuncorp.spw.workshop.api.WorkshopApi
import io.github.univers629.spwtagworkbench.backend.host.HostHookPoints
import io.github.univers629.spwtagworkbench.backend.host.HostPointResolver
import io.github.univers629.spwtagworkbench.backend.host.HostVersion
import io.github.univers629.spwtagworkbench.backend.host.ReplaceBridge
import io.github.univers629.spwtagworkbench.backend.host.TitlebarDiscovery
import io.github.univers629.spwtagworkbench.core.Diag
import io.github.univers629.spwtagworkbench.core.HostLanguage
import io.github.univers629.spwtagworkbench.core.PluginEnv
import io.github.univers629.spwtagworkbench.core.Settings
import io.github.univers629.spwtagworkbench.core.i18n.L10n
import io.github.univers629.spwtagworkbench.data.Repo
import io.github.univers629.spwtagworkbench.router.ShellState
import io.github.univers629.spwtagworkbench.router.SpacePage
import io.github.univers629.spwtagworkbench.router.SpaceRouter
import io.github.univers629.spwtagworkbench.ui.HostPassthrough
import io.github.univers629.spwtagworkbench.ui.PluginOverlay
import io.github.univers629.spwtagworkbench.ui.titlebar.TitlebarEntry
import io.github.univers629.spwtagworkbench.ui.titlebar.TitlebarHost
import java.nio.file.Files

/**
 * 内容区接管 + 全局侧栏。
 *
 * 两者都在应用页层（AppNavigation 的位置）：位于 PlayerSurfaceGlass 与
 * PlayerBottomSheet 之前，所以宽视图与侧栏都会被播放条底栏盖住 ——
 * 它们是「页面的一部分」，不是盖住一切。
 *
 * 注册方式用 [WorkshopApi.HookRegistrar.replaceComposable] 接管内容区：
 * 这样可以把宿主内容「测量但不放置」，让窗口的 DWM 材质裸露出来。
 * 替换失败时退回 append 方式，材质与透视一并退回不透明。
 */
class MainPlugin(
    pluginContext: PluginContext,
) : SpwPlugin(pluginContext) {
    /** 替换体句柄（replace 模式）。 */
    private var replaceHandle: AutoCloseable? = null

    /** 宿主是否有窗口材质。没材质时页面本来就是实色，不需要接管内容区。 */
    private var materialAvailable = false

    /** 内容区接管方式：替换 `AppNavigation`，让宿主内容按需隐身。 */
    private enum class ReplaceMode { NONE, NAV }

    private var replaceMode = ReplaceMode.NONE

    /** 浮层句柄（append 模式）。 */
    private var appendHandle: AutoCloseable? = null

    /**
     * 宿主导航 hook 句柄。
     *
     * 宿主文档说停用时会自动清理，但**不依赖它**：主动保存并在 [stop] 关闭，
     * 避免「宿主某版本不清理」或「热重载后新旧 hook 叠加」时同一次跳页
     * 触发多次回调、旧类加载器持有的状态无法回收。
     */
    private val navHandles = ArrayList<AutoCloseable>()

    /** 插件动作快捷键句柄；宿主停用时会自动清理，[stop] 里主动注销。 */
    private var shortcutHandle: AutoCloseable? = null

    /** 顶部标题栏召唤按钮的句柄。 */
    private var titlebarHandle: AutoCloseable? = null

    /**
     * 停用标记（实例级）。
     *
     * 宿主用 `DefaultPluginManager` 且未重写生命周期：停用后同一实例会被复用，
     * 再启用时是同一个对象再走一遍 [start]。所以这里不能用伴生静态量，
     * 而是 [start] 复位、[stop] 置位。
     *
     * 所有注册入口开头都要检查它：宿主是否清理钩子，与插件自己是否已经收手是两件事，
     * 看门狗线程与迟延注册回调在 [stop] 之后仍可能注册出新的钩子。
     */
    @Volatile
    private var closed = false

    /**
     * 实例代次：每次 [start] / [stop] 自增。
     *
     * [closed] 会被下一次 [start] 复位成 false，单靠它挡不住「上一轮遗留的后台回调」
     * 在下一轮启用时抢着注册；代次对不上就作废。
     */
    @Volatile
    private var generation = 0

    /**
     * [start] 是否已经返回。
     *
     * 宿主只允许「starting or started」状态注册钩子：后台线程在 [start] 还在执行时提交，
     * 会抛 `IllegalStateException: Hooks require a starting or started plugin`。
     * 因此后台注册先等这一步（见 [awaitStarted]），等的是「start 已返回」这个事实，
     * 不是固定睡眠。
     */
    @Volatile
    private var startReturned = false

    /** 替换看门狗线程；[stop] 里 interrupt 后短暂 join。 */
    @Volatile
    private var watchdog: Thread? = null

    /**
     * 所有 Hook 句柄的读写锁。
     *
     * 顶部按钮的注册从句 [start] 线程挪到后台线程后，句柄的赋值与关闭就跨线程了，
     * 必须成对加锁，否则会出现「[stop] 关了旧句柄、后台线程又赋了新的」。
     */
    private val handleLock = Any()

    override fun start() {
        // start() 在宿主界面线程执行，任何一步变重都会直接卡住宿主，
        // 所以每一步都在 diag 里留耗时，不依赖主观判断。
        val startedAt = System.nanoTime()
        // 后台注册线程靠它判断"start 已经返回"，见 awaitStarted()
        startReturned = false
        // 实例可能被宿主复用：先复位上一轮留下的生命周期状态。
        // 代次先自增，让上一轮尚未结束的后台回调（顶部按钮 bind）直接作废。
        closed = false
        generation++
        forceOpaqueByReplace = false
        // 先绑定宿主给出的插件 ID 与宿主版本：后面所有落数据目录、按版本选点位的逻辑都依赖它
        val bindAt = System.nanoTime()
        PluginEnv.bind(
            pluginId = pluginContext.pluginId,
            spwVersion = pluginContext.spwVersion,
            spwChannel = pluginContext.spwChannel.name,
        )
        val envMs = msSince(bindAt)
        // 文案表：install 只记语言，真正的 properties 读取在后台预热线程（见 spw-prestart），
        // 这里只留一次解析语言的耗时。
        val l10nAt = System.nanoTime()
        L10n.install(HostLanguage.effectiveTag())
        val l10nMs = msSince(l10nAt)
        val bindMs = msSince(bindAt)
        // 配置体量小（实测个位毫秒），后面的逻辑依赖它，留在启动线程同步读
        val settingsAt = System.nanoTime()
        Settings.load()
        val settingsMs = msSince(settingsAt)
        // forceOpaque 是进程级状态：上一轮替换体失败时被置成 true，宿主复用实例再启用时
        // 它仍然在，界面就会一直不透明。每次启动显式复位。
        Settings.forceOpaque = false
        Diag.session(
            "start v=" + pluginContext.pluginVersion +
                " spw=" + pluginContext.spwVersion +
                " channel=" + pluginContext.spwChannel.name +
                // 工件身份：同版本号的 Steam / MS 渠道、热修包大小不同，只靠版本号无法定位线上问题
                " " + hostArtifact() +
                " pointSource=" + pointSource(pluginContext.spwVersion) +
                " points=" + HostHookPoints.labelOf(HostHookPoints.forVersion(pluginContext.spwVersion)) +
                " path=" + pluginContext.pluginPath,
        )

        // 权限查询 + 宿主外观（三条反射 getter）都是小开销，但作为证据一起计时
        val probeAt = System.nanoTime()
        val canHook =
            runCatching {
                WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)
            }.getOrDefault(false)

        Diag.log(
            "canHook=" + canHook + " material=" + io.github.univers629.spwtagworkbench.core.Host.material +
                " materialType=" + io.github.univers629.spwtagworkbench.core.Host.materialType +
                " windowStyle=" + io.github.univers629.spwtagworkbench.core.Host.windowStyle + " dark=" +
                io.github.univers629.spwtagworkbench.core.Host
                    .detectDark(),
        )
        val probeMs = msSince(probeAt)

        // 快捷键先注册：它只依赖 KEY_BINDINGS 权限，不该排在任何可选入口后面 ——
        // 顶部按钮的结构发现实测要 1.2~1.9 秒，排在它后面会让快捷键一起等。
        registerShortcut()
        val hooksAt = System.nanoTime()
        if (canHook) {
            if (pointsNeedScan(pluginContext.spwVersion)) {
                // 未测版本：点位解析要先扫宿主 jar（实测 1.46 秒 / 28 852 方法 / 44 291 类），
                // 放在界面线程上等于把宿主冻住一轮。整组注册转后台，装完按 closed + 代次复查。
                Diag.log("perf: 版本未测，点位解析与 Hook 注册转后台线程")
                val gen = generation
                kotlin.concurrent.thread(isDaemon = true, name = "spw-hooks") {
                    if (closed || gen != generation) return@thread
                    // 扫描不依赖宿主状态，先扫（这里是唯一的重活）
                    val at = System.nanoTime()
                    val pointsReady = HostPointResolver.resolveTopLevel() != null
                    Diag.log("perf: 后台点位解析完成 " + msSince(at) + "ms（层级A=" + pointsReady + "）")
                    // 注册必须等 start() 返回，否则宿主以「尚未 started」拒绝（见 awaitStarted）
                    if (!awaitStarted()) {
                        Diag.log("perf: 后台 Hook 注册时机已失效（已停用或等不到 start 返回）")
                        return@thread
                    }
                    mount()
                    registerHostNavigation()
                    registerTitlebarEntry()
                    Diag.log("perf: 后台 Hook 注册完成 " + msSince(at) + "ms")
                }
            } else {
                // 已测版本：静态点位零扫描，注册留在 start() 线程内同步完成
                // （Hook 注册属于启动生命周期的一部分，不该整体丢给后台）。
                mount()
                registerHostNavigation()
                registerTitlebarEntry()
            }
        }
        val hooksMs = msSince(hooksAt)

        val prestartAt = System.nanoTime()
        // 磁盘扫描与字体加载都不决定「插件能不能用」，一律挪到后台线程。
        // start() 跑在宿主 UI 线程，实测它曾占住 UI 线程 2.58 秒，
        // 宿主首次组合浮层因此被推到 +6.6 秒。
        val prestartGen = generation
        kotlin.concurrent.thread(isDaemon = true, name = "spw-prestart") {
            // 停用发生在启动尾部时，本线程不该再发布任何结果
            if (closed || prestartGen != generation) return@thread
            // 文案表是界面第一帧就要用的，在这里预热：install 只记语言不读文件，
            // 真正的读取留到本线程（`t()` 仍有同步兜底，不会露出原始 key）。
            runCatching { L10n.load() }
                .onFailure { t -> Diag.log("i18n: 加载失败 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}") }
            // 清掉上次异常退出可能残留的草稿图片临时文件
            runCatching {
                io.github.univers629.spwtagworkbench.data.Drafts
                    .sweepImageDir()
            }.onFailure { t ->
                Diag.log("drafts: 清理图片临时目录失败 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}")
            }
            // 字体：确认用的是宿主 MiSans，而不是系统默认。
            // Host.sans 本身是 by lazy 且失败回退 FontFamily.Default，预热失败不影响界面。
            runCatching {
                io.github.univers629.spwtagworkbench.core.Host.sans
                Diag.log("font: " + io.github.univers629.spwtagworkbench.core.Host.fontStatus)
            }.onFailure { t ->
                Diag.log("font: 预热失败 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}")
            }
        }
        // 调试自检：数据目录存在 debug-sweep.flag 时，依次打开四个专题页各 700ms，
        // 让每个页面的顶栏组合一次并把 header: 日志写进 diag.log。
        val dataDir = java.io.File(Diag.path).parentFile
        if (dataDir != null && java.io.File(dataDir, "debug-sweep.flag").exists()) {
            Diag.log("sweep: 检测到调试标记，开始逐页自检")
            kotlin.concurrent.thread(isDaemon = true, name = "spw-sweep") {
                Thread.sleep(4000)
                runCatching { SpaceRouter.open(SpacePage.Desk) }
                Thread.sleep(1200)
                for (page in listOf(SpacePage.Lyrics, SpacePage.Cover, SpacePage.Spectrum, SpacePage.Artist)) {
                    runCatching { SpaceRouter.navigate(page) }
                    Thread.sleep(1500)
                }
                runCatching { SpaceRouter.closeShell() }
                Diag.log("sweep: 自检结束")
            }
        }
        // Repo 的协程作用域在 stop() 里被取消，宿主复用实例再启用时必须先重建生命周期，
        // 否则 bootstrap 与轮询都跑在已取消的 scope 上，界面永远等不到数据。
        //
        // **不能在启动线程上做**：`Repo` 是 Kotlin object，第一次触碰就会跑它的静态初始化
        // （聚合器、缓存、批量写入器一整串对象），实测 320ms —— 正是性能页说的
        // 「属性初始化、类的静态初始化同样不能做这些」。这里换成后台线程，界面立刻可用。
        val prestartMs = msSince(prestartAt)
        val repoGen = generation
        kotlin.concurrent.thread(isDaemon = true, name = "spw-repo") {
            // 与停用赛跑：onStart 会复位 stopped 并重建作用域，
            // 若此刻已经停用，重启出来的作用域没有人再取消 —— 必须先确认代次再动手。
            if (closed || repoGen != generation) return@thread
            val at = System.nanoTime()
            Repo.onStart()
            if (closed || repoGen != generation) {
                Repo.shutdown()
                return@thread
            }
            Repo.bootstrap()
            if (closed || repoGen != generation) return@thread
            Repo.startPlaybackFollow()
            Diag.log("perf: Repo 启动 " + msSince(at) + "ms")
        }
        // 启动即探网：网络可达性直接从 diag.log 判断，不需要先操作界面
        val netGen = generation
        kotlin.concurrent.thread(isDaemon = true, name = "spw-netprobe") {
            if (closed || netGen != generation) return@thread
            io.github.univers629.spwtagworkbench.backend.net.NetProbe
                .probe()
        }
        // 启动耗时汇总：这一行就是"启动有没有卡界面"的实测证据
        Diag.log(
            "perf: start 总计 " + msSince(startedAt) + "ms（bind=" + bindMs + "［env=" + envMs +
                " l10n=" + l10nMs + "］settings=" + settingsMs +
                " probe=" + probeMs + " hooks=" + hooksMs + " prestart=" + prestartMs + "）",
        )
        // 后台注册线程可以动了：宿主从这一刻起把插件当作 started
        startReturned = true
    }

    /**
     * 等 [start] 返回，供后台线程开始注册钩子。
     *
     * 宿主对注册时机的要求是「starting or started」：`start()` 在跑的同一线程上注册没问题，
     * 但后台线程在它返回前提交会被拒绝（实测
     * `IllegalStateException: Hooks require a starting or started plugin`）。
     * 这里等的是「start 已返回」这个事件，不靠猜时长；超时或已停用都返回 false。
     */
    private fun awaitStarted(): Boolean {
        val deadline = System.nanoTime() + START_HANDOFF_TIMEOUT_MS * 1_000_000
        while (!startReturned) {
            if (closed) return false
            if (System.nanoTime() > deadline) return false
            Thread.sleep(START_HANDOFF_POLL_MS)
        }
        return !closed
    }

    override fun stop() {
        // ① 先落闸：所有注册入口（看门狗、迟延注册回调、界面触发的重装）看到 closed
        //    立即收手。顺序不能反 —— 先关句柄再置位，关闭期间进来的注册会让钩子在
        //    停用之后继续生效。
        closed = true
        generation++
        // ② 看门狗：interrupt 打断它的 sleep，再短暂 join 等它退出。
        //    runCatching 会吞掉 InterruptedException，所以循环里还要自己检查 closed。
        watchdog?.interrupt()
        runCatching { watchdog?.join(200L) }
        watchdog = null
        // ③ 配置监听器：匿名 lambda 移不掉，停用后仍会回调已停用实例的 Compose 状态
        Settings.unload()
        ReplaceBridge.reinstall = null
        ReplaceBridge.close = null
        // 句柄的赋值与关闭都走 handleLock：顶部按钮的注册可能在后台线程进行中
        synchronized(handleLock) {
            runCatching { replaceHandle?.close() }
            runCatching { appendHandle?.close() }
            runCatching { topLevelHandle?.close() }
            runCatching { titlebarHandle?.close() }
            replaceHandle = null
            appendHandle = null
            topLevelHandle = null
            titlebarHandle = null
            // 主动注销宿主导航 hook 与快捷键：句柄一个不漏地关掉
            for (h in navHandles) runCatching { h.close() }
            navHandles.clear()
            runCatching { shortcutHandle?.close() }
            shortcutHandle = null
        }
        // 清空宿主方法绑定：下次启用重新扫描，不复用旧句柄
        TitlebarHost.clear()
        // 点位解析缓存同理：宿主升级后旧点位会失效，缓存不得跨启用复用
        navCallerCache = null
        HostPointResolver.clear()
        Repo.shutdown()
        SpaceRouter.hideForHostNavigation()
    }

    /**
     * 宿主删除插件时调用：清理**只有插件自己会写**的数据文件。
     *
     * 只动两处，其它一概不碰（用户音乐文件、宿主数据目录里的别的内容都不属于本插件）：
     *
     * | 目标 | 路径 | 内容 |
     * | --- | --- | --- |
     * | 草稿图片临时目录 | `dataDir/draft-images` | `Drafts.imageDir`，草稿只存路径，图都是插件自己落的临时文件 |
     * | 诊断日志 | `Diag.path` | 插件自己的 `diag.log` |
     *
     * **顺序不能反**：日志最后删 —— 前面几步失败时才有地方记原因；先删日志就等于
     * 把失败说明也一起删掉。全部 `runCatching`：清理是尽力而为，删不掉不能让宿主卸载失败。
     *
     * 注意 `Diag` 的写线程是异步的：本方法之后若还有一行日志入队，`diag.log` 会被重新创建。
     * 这在卸载路径上可接受 —— 那行日志本身就是「插件已被要求删除」之后新产生的内容。
     */
    override fun delete() {
        // ① 草稿图片临时目录：整目录删掉。目录里只有 `Drafts` 写的临时图，
        //    不递归到 dataDir 本身 —— 配置等其它数据由宿主自己的卸载流程处理。
        runCatching {
            PluginEnv.dataDir?.resolve(DRAFT_IMAGES_DIR)?.deleteRecursively()
        }.onFailure { t ->
            Diag.log("delete: 清理草稿图片目录失败 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}")
        }
        // ② 诊断日志：放在最后。只删绝对路径 —— 宿主还没注入数据目录时 `Diag.path` 是
        //    "<unavailable>"，按相对路径删会误伤工作目录里的同名文件。
        runCatching {
            val log = java.io.File(Diag.path)
            if (log.isAbsolute) log.delete()
        }.onFailure { t ->
            Diag.log("delete: 删除 diag.log 失败 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}")
        }
    }

    /**
     * 宿主本地更新流程**不保证**会调用这里（外部直接替换工件时，插件实例往往连重建都没有），
     * 因此更新时不清理任何数据；数据清理只在 [delete] 里做。
     */
    override fun update() {}

    // ── 宿主工件身份 ──────────────────────────────────────────────────────────

    /**
     * 宿主工件（jar）的路径；取不到返回 null。
     *
     * 与 `HostPointResolver` 建索引用的是同一个来源（宿主自身的 codeSource），
     * 保证日志里的工件就是点位实际作用的那个。只取路径，不打开、不读内容。
     */
    private fun hostSource(): java.nio.file.Path? {
        // 用 return@runCatching 而不是裸 return：表达式体函数里不允许 return
        return runCatching {
            val host = WorkshopApi.instance
            val codeSource = host.javaClass.protectionDomain.codeSource ?: return@runCatching null
            java.nio.file.Path
                .of(codeSource.location.toURI())
        }.getOrNull()
    }

    /** 宿主工件的字节数（只 stat，不读内容）；取不到返回 null。 */
    private fun hostArtifactSize(): Long? =
        try {
            Files.size(hostSource() ?: return null)
        } catch (_: Throwable) {
            null
        }

    /**
     * 工件身份串：`artifact=<绝对路径>(<字节数>B)`，取不到时 `artifact=?`。
     *
     * 线上「按钮没了 / 点位没命中」时要能直接回答「是哪一个宿主工件」：
     * 同版本号的 Steam / MS 渠道与热修包大小不同，静态点位表正是按工件大小失效的。
     * 只 stat：工件 111 MB，启动路径上不能为了一行日志去读它；异常一律不外抛。
     */
    private fun hostArtifact(): String {
        val path = hostSource() ?: return "artifact=?"
        val size = hostArtifactSize() ?: return "artifact=$path"
        return "artifact=$path(${size}B)"
    }

    /**
     * 点位来源：启动这一刻能确定的那部分。
     *
     * - `static`：版本已实测且工件大小对得上，`HostPointResolver` 会直接走静态表（零扫描）
     * - `verify`：静态表不可信，会建索引校验 / 结构发现；具体结论由 resolver 自己记 `source=`
     * - `unknown`：工件大小取不到，无法判断（此时 resolver 也按不可信处理）
     *
     * 与 resolver 的判定共用 [HostHookPoints.trustedForThisHost]，
     * 避免日志里的来源和实际走的路径不是同一套判据。
     */
    private fun pointSource(version: String): String {
        val size = hostArtifactSize() ?: return "unknown"
        return if (HostHookPoints.trustedForThisHost(version, size)) "static" else "verify"
    }

    /**
     * 这个版本的点位是否需要「现扫」。
     *
     * 为 true 时 [HostPointResolver] 会建索引校验静态值、失败再结构发现，
     * 实测一次扫描 1.46 秒（28 852 方法 / 44 291 类）—— 不能放在启动线程上。
     * 判据与 [pointSource] 共用 [HostHookPoints.trustedForThisHost]，两边永远一致。
     */
    private fun pointsNeedScan(version: String?): Boolean = !HostHookPoints.trustedForThisHost(version, hostArtifactSize())

    /** 从 [since]（`System.nanoTime()`）到现在的毫秒数，用于 diag 里的启动耗时。 */
    private fun msSince(since: Long): Long = (System.nanoTime() - since) / 1_000_000

    // ── 快捷键 ────────────────────────────────────────────────────────────────

    /**
     * 注册打开工作台的宿主快捷键。
     *
     * 注册后该动作出现在宿主的「快捷键」设置页，用户可自行改键或配置全局热键；
     * 应用内默认 Ctrl+Alt+T。文本输入框聚焦时应用内键不触发，冲突键不触发。
     *
     * 需要 KEY_BINDINGS 权限，且必须在 [start] 线程内注册。
     */
    private fun registerShortcut() {
        if (closed) return
        runCatching {
            if (!WorkshopApi.manager.isPermissionGranted(PluginPermission.KEY_BINDINGS)) {
                Diag.log("shortcut: 未授予 KEY_BINDINGS，跳过注册")
                return
            }
            val handle =
                WorkshopApi.manager.keyBindingManager.register(
                    actionId = "open-workbench",
                    title = L10n.t("shortcut.toggleWorkbench"),
                    defaultShortcut =
                        com.xuncorp.spw.workshop.api.ActionShortcut(
                            java.awt.event.KeyEvent.VK_T,
                            com.xuncorp.spw.workshop.api.ActionShortcut.CONTROL or
                                com.xuncorp.spw.workshop.api.ActionShortcut.ALT,
                        ),
                    hasGlobal = true,
                ) {
                    // 回调可能不在界面线程：切到 EDT 再改 Compose 状态。
                    //
                    // 走 toggle 而不是 open：快捷键是开关（开 → 关 → 开），
                    // 与宽视图右上角的关闭按钮形成同一对动作。
                    runCatching { javax.swing.SwingUtilities.invokeLater { toggleWorkbench() } }
                }
            synchronized(handleLock) {
                if (closed) {
                    // 注册与停用赛跑：句柄不能留给一个已经停用的实例
                    runCatching { handle.close() }
                } else {
                    shortcutHandle = handle
                    Diag.log("shortcut: 已注册 open-workbench（开合工作台，默认 Ctrl+Alt+T，可在宿主快捷键设置中改键）")
                }
            }
        }.onFailure { t ->
            Diag.log("shortcut: 注册失败 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}")
        }
    }

    // ── 挂载 ──────────────────────────────────────────────────────────────────

    /**
     * 两个钩子分工明确，缺一不可但互不拖累：
     *
     * | 钩子 | 内容 | 作用 |
     * | --- | --- | --- |
     * | `afterComposable` | [PluginOverlay] | 插件自己的界面（FAB / 侧栏 / 宽视图）。**必须成功** |
     * | `replaceComposable` | [HostPassthrough] | 只把宿主内容画回去（或按需隐身）。可选增强 |
     *
     * 之所以拆开：替换体一旦画了插件界面，插件界面出问题就会连带宿主内容区一起失效
     * （设置页卡加载、导航点不动）。现在替换体只透传宿主内容，最坏情况只是材质透不出来。
     *
     * - Win11：替换体正常 → 宽视图展开时宿主内容隐身 → DWM 材质透出
     * - Win10 / 替换失效：关掉替换句柄，宿主自绘，插件界面照常
     * - 有其它模组：接管点在 `AppNavigation`，与模组层替换 Salt Layer 的点位不重叠
     */
    private fun mount() {
        // 层级 A（侧栏、顶部按钮）挂在全局层，与内容区接管互不影响，先装它们
        installTopLevelSidebar()
        materialAvailable = io.github.univers629.spwtagworkbench.core.Host.materialAvailable
        // 界面先挂到浮层钩子上：替换体只是「材质加强」，不该成为界面存在的前提。
        // 同一点位被别的模组替换时（宿主按优先级裁定，优先级较低的一方界面整块消失），这一层仍然在。
        if (!installAppend()) {
            Diag.log("mount: FATAL — afterComposable 失败，插件界面无法挂载")
            return
        }
        // 无材质（Win10 / 宿主关掉材质）时替换没有收益，却会让宿主自己的页面（设置/模组管理）
        // 在"替换 → 看门狗关闭 → 恢复自绘"的一轮里跑到坏掉的组合树上，界面卡在加载态。
        if (!materialAvailable) {
            Diag.log("mount: 无材质 -> 跳过 replace，宿主自绘（不影响宿主页面）")
            return
        }
        // 有材质：替换 `AppNavigation` 换取宿主内容隐身。接管点是页面区入口，
        // 与模组层（Salt Layer）的接管点不重叠，因此不会和其它模组互斥。
        if (tryInstallReplace()) {
            ReplaceBridge.reinstall = ::reinstallReplace
            ReplaceBridge.close = ::closeReplace
            startReplaceWatchdog()
        }
    }

    /**
     * **顶层（层级 A）侧栏挂载**：画在宿主底栏与玻璃浮层之上。
     *
     * guide §9.2 的两个全局层级里，当前 [PluginOverlay] 挂在应用页层（层级 B），
     * 会被 PlayerSurfaceGlass / PlayerBottomSheet 盖住 —— 侧栏与 FAB 在宿主底栏
     * 出现时被遮挡。层级 A 画在它们之上，正是「侧边抽屉、悬浮面板」的指定位置。
     *
     * 失败容忍：顶层三点位全是混淆名，跨版本风险比层级 B 高。
     * 挂不上时侧栏退回层级 B 渲染（[PluginOverlay] 内），功能不丢、只是可能被底栏盖。
     */
    private var topLevelHandle: AutoCloseable? = null

    /** 是否因为替换体失败而把界面强制成不透明（用于透传成功后恢复材质）。 */
    @Volatile
    private var forceOpaqueByReplace = false

    private fun installTopLevelSidebar() {
        if (closed) return
        // 层级 A 三点：已测版本直取静态表（零扫描）；未测版本经角色 + 调用点校验，
        // 不过即返回 null，退回层级 B。不做自动发现（两个候选无原则性判据可区分）。
        val points = HostPointResolver.resolveTopLevel()
        if (points == null) {
            Diag.log("mount: 层级 A 不可用（版本 ${HostVersion.label(pluginContext.spwVersion)}），侧栏使用层级 B")
            return
        }
        val (className, methodName, inClass) = points
        val handle =
            runCatching {
                WorkshopApi.hookRegistrar.afterComposable(
                    className = className,
                    methodName = methodName,
                    inClass = inClass,
                    parameterTypes = null,
                ) {
                    io.github.univers629.spwtagworkbench.ui.sidebar
                        .SidebarLayer()
                }
            }.onFailure { t ->
                // 失败原因必须进日志：三个混淆点位任何一个对不上都会走到这里，
                // 没有具体异常就无法判断是「调用点不唯一」还是「签名不匹配」
                Diag.log(
                    "mount: 顶层注册异常 ${t.javaClass.name}: ${t.message.orEmpty().take(120)}",
                )
            }.getOrNull()
        if (handle == null) {
            Diag.log("mount: 顶层注册失败，侧栏退回应用页层（层级 B）")
            return
        }
        synchronized(handleLock) {
            if (closed) {
                // 注册与停用赛跑：句柄不能留给一个已经停用的实例
                runCatching { handle.close() }
                return
            }
            topLevelHandle = handle
        }
        io.github.univers629.spwtagworkbench.ui.sidebar.SidebarLayerState.location =
            io.github.univers629.spwtagworkbench.ui.sidebar.SidebarLayerLocation.TOP
        Diag.log("mount: 顶层侧栏已注册（层级 A）")
    }

    /**
     * **顶部标题栏召唤按钮**。
     *
     * bind 要扫描宿主 jar（4 万多个 class，实测 1.2~1.9 秒），而 start() 跑在宿主界面线程上，
     * 所以这里**一律转后台线程**：不在启动线程上做任何 `Future.get` 之类的等待。
     *
     * 注册晚于宿主本次组合时，按钮会在宿主下一次重组标题栏时出现（标题栏随播放状态
     * 频繁重组），不会影响已有功能 —— 可选入口不值得为它拖住 start()。
     *
     * 失败容忍：顶部点位是纯结构推断，跨版本风险高于未混淆的类名。
     * 任何一步对不上都只记日志，插件其余功能照常。
     */
    private fun registerTitlebarEntry() {
        if (closed) return
        val position = TitlebarDiscovery.Position.fromKey(Settings.titlebarPosition)
        val gen = generation
        kotlin.concurrent.thread(isDaemon = true, name = "spw-titlebar-bind") {
            val at = System.nanoTime()
            val ok = runCatching { TitlebarHost.bind(position) }.getOrDefault(false)
            // 停用或已经重新启用过一轮：迟延注册一律作废，否则钩子会装到已停用的实例上
            if (closed || gen != generation) {
                Diag.log("mount: 顶部按钮 bind 结束时插件已停用/已重启，跳过注册")
                return@thread
            }
            if (!ok) {
                logTitlebarUnavailable()
                return@thread
            }
            // 宿主只接受「start 已返回」之后的注册，见 awaitStarted
            if (!awaitStarted()) {
                Diag.log("mount: 顶部按钮注册时机已失效（已停用或等不到 start 返回），跳过")
                return@thread
            }
            registerTitlebarHook(position)
            Diag.log("perf: 顶部按钮 bind " + msSince(at) + "ms")
        }
    }

    /**
     * 用已完成的 bind 结果注册顶部按钮。
     *
     * 可能在后台线程被调用（[registerTitlebarEntry] 的慢路径），
     * 因此句柄写入走 [handleLock]，并在写入前复查 [closed]。
     */
    private fun registerTitlebarHook(position: TitlebarDiscovery.Position) {
        if (closed) return
        runCatching {
            val anchor = checkNotNull(TitlebarHost.anchor) { "anchor unavailable" }
            val inClass = checkNotNull(TitlebarHost.inClass) { "inClass unavailable" }
            val handle = TitlebarEntry.register(anchor, inClass)
            synchronized(handleLock) {
                if (closed) {
                    runCatching { handle.close() }
                } else {
                    titlebarHandle = handle
                    Diag.log("mount: 顶部召唤按钮已注册（position=${position.key}）")
                }
            }
        }.onFailure { t ->
            Diag.log("mount: 顶部召唤按钮不可用 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(120)}")
            synchronized(handleLock) { titlebarHandle = null }
        }
    }

    /** 顶部按钮拿不到点位：只记日志，其余功能照常。 */
    private fun logTitlebarUnavailable() {
        Diag.log("mount: 顶部召唤按钮不可用 ${TitlebarHost.lastError ?: "bind failed"}")
        synchronized(handleLock) { titlebarHandle = null }
    }

    /** 主界面：浮层模式。宿主自己画内容，插件叠一层，未展开时完全透明。 */
    private fun installAppend(): Boolean {
        if (closed) return false
        return try {
            val handle =
                WorkshopApi.hookRegistrar.afterComposable(
                    className = NAV_CLASS,
                    methodName = NAV_METHOD,
                    inClass = navCaller(),
                    parameterTypes = null,
                ) {
                    PluginOverlay()
                }
            synchronized(handleLock) {
                if (closed) {
                    // 注册与停用赛跑：句柄不能留给一个已经停用的实例
                    runCatching { handle.close() }
                    appendHandle = null
                    false
                } else {
                    appendHandle = handle
                    Diag.log("mount: afterComposable registered (plugin overlay)")
                    true
                }
            }
        } catch (e: Throwable) {
            Diag.log("mount: afterComposable FAILED ${e.javaClass.name}: ${e.message}")
            synchronized(handleLock) { appendHandle = null }
            false
        }
    }

    /** 材质增强：宿主内容透传。异常必须进日志，不能被吞掉。 */
    private fun tryInstallReplace(): Boolean {
        if (closed) return false
        return try {
            ShellState.replaceAlive = false
            ShellState.resetReplaceInvocations()
            val handle =
                WorkshopApi.hookRegistrar.replaceComposable(
                    className = NAV_CLASS,
                    methodName = NAV_METHOD,
                    inClass = navCaller(),
                    parameterTypes = null,
                ) {
                    HostPassthrough()
                }
            synchronized(handleLock) {
                if (closed) {
                    // 停用发生在注册期间：句柄必须立刻关掉，否则停用后宿主仍被替换体接管
                    runCatching { handle.close() }
                    replaceHandle = null
                    Diag.log("mount: replaceComposable 注册完成时插件已停用，句柄已关闭")
                    false
                } else {
                    replaceHandle = handle
                    replaceMode = ReplaceMode.NAV
                    Diag.log("mount: replaceComposable registered (host passthrough)")
                    true
                }
            }
        } catch (e: Throwable) {
            Diag.log("mount: replaceComposable FAILED ${e.javaClass.name}: ${e.message}")
            synchronized(handleLock) { replaceHandle = null }
            false
        }
    }

    /**
     * 重装替换体：界面侧在「宽视图打开、但宿主内容未被接管」时调用。
     *
     * 只在有窗口材质时成立 —— 没材质时页面本身就是实色，不需要隐藏宿主内容。
     * 句柄失效就重装，宿主内容便会重新按需隐身。
     */
    private fun reinstallReplace(): Boolean {
        if (closed) return false
        if (!materialAvailable) return false
        synchronized(handleLock) {
            runCatching { replaceHandle?.close() }
            replaceHandle = null
        }
        ShellState.resetReplaceInvocations()
        return tryInstallReplace()
    }

    /** 只关闭替换句柄：宿主进过组合但没走完时用，避免宿主内容区留下空白。 */
    private fun closeReplace() {
        synchronized(handleLock) {
            runCatching { replaceHandle?.close() }
            replaceHandle = null
        }
        Settings.forceOpaque = true
    }

    /**
     * 等存活标记落地；返回等结束时是否已存活。
     *
     * 停用会 interrupt 看门狗线程：这里必须把 [InterruptedException] 当成「立刻交还」，
     * 而不是让 `runCatching` 吞掉后继续按原节奏睡 —— 调用方会在返回后按 `closed` 收手。
     */
    private fun awaitReplaceAlive(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (ShellState.replaceAlive) return true
            try {
                Thread.sleep(250L)
            } catch (_: InterruptedException) {
                // 交还中断标志，由调用方决定退出
                Thread.currentThread().interrupt()
                return ShellState.replaceAlive
            }
        }
        return ShellState.replaceAlive
    }

    /**
     * 重装替换体：插件状态还没到 STARTED 时宿主会拒绝注册，
     * 这类失败隔一拍再试即可，不必占用看门狗的轮次。
     */
    private fun installReplaceWithRetry(): Boolean {
        repeat(REPLACE_INSTALL_TRIES) { index ->
            if (closed) return false
            if (tryInstallReplace()) return true
            if (index < REPLACE_INSTALL_TRIES - 1) {
                try {
                    Thread.sleep(REPLACE_INSTALL_RETRY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    /**
     * 看门狗：确认透传体被组合过；失败时重试注册，成功后恢复材质。
     *
     * 注册成功只代表「没抛异常」。宿主什么时候把内容区组合起来是不确定的：
     * 实测同一份构建，有时 2.5 秒内就调用替换体，有时更晚——固定超时会让材质
     * 「时灵时不灵」。因此这里按轮次探测：
     *
     * | 情况 | 判据 | 处理 |
     * | --- | --- | --- |
     * | 正常 | 存活信号已置位 | 记日志；若之前因失败置过 `forceOpaque`，清回去 |
     * | 组合失败（会白屏） | 进入过组合但始终没有存活信号 | 先宽限一拍复查，仍没有才关替换并重装 |
     * | 宿主尚未调用 | 一次都没进入组合 | 只等、不关句柄：关掉会让宿主之后的组合落空 |
     *
     * 观察总时长是 [REPLACE_BUDGET_MS]；窗口内没有进入组合就按实色呈现，句柄保留，
     * 界面照常可开，宿主下次组合页面时材质自己回来。
     */
    private fun startReplaceWatchdog() {
        if (closed) return
        val gen = generation
        val thread =
            Thread({
                runCatching {
                    val deadline = System.currentTimeMillis() + REPLACE_BUDGET_MS
                    var round = 0
                    while (System.currentTimeMillis() < deadline && !ShellState.replaceAlive) {
                        // 停用（或已经重新启用过一轮）就立刻退出：
                        // 旧实例不得再改新实例的材质状态，更不得再注册钩子。
                        if (closed || gen != generation) return@runCatching
                        round++
                        awaitReplaceAlive(REPLACE_WAIT_MS)
                        // runCatching 会吞掉 InterruptedException，所以这里必须自己判停用
                        if (closed || gen != generation) return@runCatching
                        if (ShellState.replaceAlive) break
                        if (ShellState.replaceInvocations == 0) {
                            // 宿主还没调用替换体。句柄仍然有效，关掉它反而会让宿主之后的
                            // 组合落空（插件启动占着 EDT 约 5 秒，期间不会有页面组合），
                            // 因此这里只等，由总观察时长兜底。
                            continue
                        }
                        // 宿主刚进入替换体：存活标记要等这一帧组合结束才置位。这里的判断与
                        // 上面的分支必须基于同一次观察，否则状态在两次读取之间翻转会误判。
                        awaitReplaceAlive(REPLACE_ALIVE_GRACE_MS)
                        if (closed || gen != generation) return@runCatching
                        if (ShellState.replaceAlive) break
                        // 宽限过后仍没有存活信号：替换体可能白屏，关掉再重装。
                        Diag.log(
                            "material: replace 第 $round 轮未存活 " +
                                "invocations=${ShellState.replaceInvocations} err=${ShellState.replaceError ?: "-"}",
                        )
                        synchronized(handleLock) {
                            runCatching { replaceHandle?.close() }
                            replaceHandle = null
                        }
                        forceOpaqueByReplace = true
                        Settings.forceOpaque = true
                        Thread.sleep(REPLACE_RETRY_DELAY_MS)
                        ShellState.resetReplaceInvocations()
                        ShellState.replaceError = null
                        installReplaceWithRetry()
                    }
                    // 观察窗口收尾时也要判停用：否则停用后的收尾会去改 forceOpaque / 补注册钩子
                    if (closed || gen != generation) return@runCatching
                    if (ShellState.replaceAlive) {
                        Diag.log("material: replace alive ✓ (宿主内容透传中)")
                        if (forceOpaqueByReplace) {
                            // 之前失败时把界面转成了不透明，现在透传成功要恢复材质
                            Settings.forceOpaque = false
                            forceOpaqueByReplace = false
                            Diag.log("material: 恢复材质（forceOpaque=false）")
                        }
                    } else {
                        // 观察窗口内没等到组合：界面按实色呈现，照常可开可用。
                        // 句柄保留：宿主之后任何一次组合页面都会重新接管，材质随之恢复。
                        Diag.log(
                            "material: replace ${REPLACE_BUDGET_MS}ms 内未被组合 -> 本次实色呈现" +
                                "（句柄保留，宿主下次组合仍会接管）",
                        )
                        // 兜底：界面挂在浮层钩子上，替换失败只丢材质。浮层钩子在启动时
                        // 未装上时这里补一次，避免点开没有界面。
                        if (!closed && appendHandle == null) installAppend()
                    }
                }.onFailure { t ->
                    // 停用时 interrupt 打断 sleep 会走到这里，属正常路径，不当失败记录
                    if (t !is InterruptedException) {
                        Diag.log("material: 看门狗异常 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}")
                    }
                }
                // 循环结束（含被停用打断）后清掉引用：只在仍指向自己时才清，
                // 避免把「停用后重新启用」新建的那一个看门狗引用抹掉。
                if (watchdog === Thread.currentThread()) watchdog = null
            }, "spw-replace-watchdog")
        thread.isDaemon = true
        watchdog = thread
        thread.start()
    }

    // ── 宿主跳页时收起宽视图，避免盖住宿主自己的页面 ───────────────────────────

    private fun registerHostNavigation() {
        if (closed) return
        runCatching {
            val handles = ArrayList<AutoCloseable>()
            for (method in listOf("navigate", "replace")) {
                handles +=
                    WorkshopApi.hookRegistrar.hookMethod(
                        className = "com.xuncorp.voxzen.ui.navigation.Navigator",
                        methodName = method,
                        parameterTypes = listOf("com.xuncorp.voxzen.ui.navigation.ScreenRoute"),
                    ) {
                        before { SpaceRouter.hideForHostNavigation() }
                    }
            }
            handles +=
                WorkshopApi.hookRegistrar.hookMethod(
                    className = "com.xuncorp.voxzen.ui.navigation.Navigator",
                    methodName = "forward",
                    parameterTypes = emptyList(),
                ) {
                    before { SpaceRouter.hideForHostNavigation() }
                }
            synchronized(handleLock) {
                if (closed) {
                    // 注册与停用赛跑：这批句柄一个都不能留
                    for (h in handles) runCatching { h.close() }
                    return
                }
                navHandles += handles
                Diag.log("mount: 宿主导航 hook 已注册 ${navHandles.size} 个")
            }
        }
    }

    companion object {
        /** 应用页层的插入点：位于 PlayerSurfaceGlass / PlayerBottomSheet 之前。 */
        private const val NAV_CLASS = "com.xuncorp.voxzen.ui.navigation.AppNavigationKt"
        private const val NAV_METHOD = "AppNavigation"

        /**
         * 草稿图片临时目录名：`<dataDir>/draft-images`。
         *
         * 名称必须与 `Drafts.imageDir` 里 `base.resolve("draft-images")` 一致。
         * 那里是私有的，只有 [delete] 需要跨到这个目录，所以在这里留一份常量，
         * 而不是为了删目录去给 `Drafts` 开新接口（改布局时两处一起改）。
         */
        private const val DRAFT_IMAGES_DIR = "draft-images"

        /**
         * 层级 B 的 `inClass`（`AppNavigation` 的实际调用方，Compose 混淆名）。
         *
         * **只在首次需要时解析一次**，之后缓存 —— Hook 注册会调用两次
         * （append 与 replace），而未知版本可能触发一次约 1.4 秒的字节码扫描。
         *
         * 取值路径见 [HostPointResolver]：
         * 已知版本直接用静态表（零开销）；未知版本先校验静态值，
         * 校验不过再结构发现「唯一 invoke AppNavigationKt.AppNavigation 的外部类」。
         *
         * 缓存的生命周期与插件一致，在 [stop] 里由 [HostPointResolver.clear] 清掉：
         * 宿主升级后旧点位会失效，缓存只会让下次启用用一个已经不对的值。
         */
        @Volatile
        private var navCallerCache: String? = null

        /**
         * 解析（或取缓存的）层级 B `inClass`。
         *
         * 解析失败时返回空串：调用方仍会注册，由 Hook 框架报错并走既有降级路径 ——
         * 比在这里提前放弃更接近原有行为。
         */
        private fun navCaller(): String =
            navCallerCache
                ?: synchronized(this) {
                    navCallerCache
                        ?: HostPointResolver.resolveNavCaller().orEmpty().also { navCallerCache = it }
                }

        /** 每轮观察宿主是否调用替换体的间隔。 */
        private const val REPLACE_WAIT_MS = 1_000L

        /** 组合进过替换体、存活标记还没落地时的宽限复查时长。 */
        private const val REPLACE_ALIVE_GRACE_MS = 1_500L

        /** 等宿主组合替换体的总观察时长：插件启动约用掉 5 秒，再留几次页面组合。 */
        private const val REPLACE_BUDGET_MS = 15_000L

        /** 组合进过替换体但没有存活信号时，关掉句柄后隔多久重装。 */
        private const val REPLACE_RETRY_DELAY_MS = 400L

        /** 插件还没到 STARTED 时宿主会拒绝注册钩子，隔一小段重装的次数与间隔。 */
        private const val REPLACE_INSTALL_TRIES = 3

        private const val REPLACE_INSTALL_RETRY_MS = 300L

        /** 后台注册线程等 [start] 返回的上限；正常是几百毫秒，超时即放弃本次可选入口。 */
        private const val START_HANDOFF_TIMEOUT_MS = 5_000L

        /** 等 [start] 返回时的轮询间隔：只等一个布尔翻转，不必更密。 */
        private const val START_HANDOFF_POLL_MS = 20L

        /**
         * 设置页按钮入口：**只打开**，不收起。
         *
         * 设置页那一项写的是「打开音乐标签工作台」，语义是跳转过去；
         * 在这里做成开关会让「点按钮反而关掉」不符合按钮文案。
         */
        @JvmStatic
        fun openWorkbench() {
            SpaceRouter.open(SpacePage.Desk)
        }

        /**
         * 快捷键入口：**开合**工作台。
         *
         * 与 [openWorkbench] 分开，是因为两个入口的语义不同：
         * 快捷键是一对动作（按一次开、再按关），设置页按钮是单向跳转。
         * 收起走的是宽视图右上角关闭按钮的同一条路径。
         */
        @JvmStatic
        fun toggleWorkbench() {
            SpaceRouter.toggle(SpacePage.Desk)
        }

        /** 设置页「快捷键设置」入口：宿主的快捷键管理页由用户侧打开，这里给出路径提示。 */
        @JvmStatic
        fun showShortcutHint() {
            runCatching {
                WorkshopApi.ui.toast(L10n.t("shortcut.hint"), WorkshopApi.Ui.ToastType.Success)
            }
        }

        /**
         * 插件仓库地址。
         *
         * 与 `build.gradle.kts` 的 `PluginOpenSourceUrl`（写进清单的
         * `Plugin-Open-Source-Url`，宿主模组设置页显示的那个链接）保持一致。
         */
        const val SOURCE_URL = "https://github.com/univers629/SPW-Tag-Workbench"

        /** 设置页「开源项目」入口：用系统默认浏览器打开仓库。 */
        @JvmStatic
        fun openSourcePage() {
            try {
                check(java.awt.Desktop.isDesktopSupported()) { L10n.t("misc.browserUnsupported") }
                java.awt.Desktop
                    .getDesktop()
                    .browse(java.net.URI.create(SOURCE_URL))
            } catch (t: Throwable) {
                // 宿主环境里调不起浏览器时给可见反馈，不静默失败
                Diag.log("openSourcePage 失败：${t.javaClass.simpleName} ${t.message.orEmpty().take(80)}")
                runCatching {
                    WorkshopApi.ui.toast(
                        L10n.t("misc.openSourceFailed", t.message.orEmpty().take(60)),
                        WorkshopApi.Ui.ToastType.Error,
                    )
                }
            }
        }
    }
}
