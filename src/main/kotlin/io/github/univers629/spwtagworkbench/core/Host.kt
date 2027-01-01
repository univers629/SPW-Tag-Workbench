// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.core

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import org.jetbrains.skia.Image

/**
 * 宿主能力封装。所有对宿主内部的反射集中在这里，失败一律返回空值并在
 * [lastError] 里留下痕迹，绝不让插件因为宿主版本差异整体崩掉。
 */
object Host {
    private val loader: ClassLoader
        get() = Host::class.java.classLoader ?: ClassLoader.getSystemClassLoader()

    /**
     * 最近一次反射失败的说明，便于在界面上给出可见终态。
     *
     * 写入方是任意线程上的 [guard]，读取方是界面/日志线程，故必须 volatile。
     */
    @Volatile
    var lastError: String? = null
        private set

    /**
     * [lastError] 的对外读取入口。
     *
     * 字段本身只写不读；启动期的 [sans] 会把它带进诊断日志，界面也可从这里取。
     */
    fun lastFailure(): String? = lastError

    private inline fun <T> guard(
        what: String,
        block: () -> T,
    ): T? =
        try {
            block()
        } catch (t: Throwable) {
            val reason = "$what: ${t.javaClass.simpleName} ${t.message.orEmpty().take(60)}"
            lastError = reason
            // 每个失败点只记一行：guard 会在热路径（主题、播放条）上被反复调用，
            // 但反射失败本身稀有，logOnce 让日志面板能看到原因又不会刷屏。
            Diag.logOnceLazy("host:$what") { "host: 反射失败 $reason" }
            null
        }

    // ── AppConfig ────────────────────────────────────────────────────────────

    private val appConfig: Any? by lazy {
        guard("AppConfig") {
            Class
                .forName("com.xuncorp.voxzen.util.AppConfig", false, loader)
                .getField("INSTANCE")
                .get(null)
        }
    }

    /**
     * `AppConfig` 的 getter 方法缓存。
     *
     * 这些 getter 会被主题/播放条判定反复调用（每次读 `windowStyle`、`floatingMiniPlayer`），
     * 不缓存的话每次都要 `getMethod` 反射查找（首次还要解析宿主类）。
     */
    private val configMethods = java.util.concurrent.ConcurrentHashMap<String, java.lang.reflect.Method>()

    private fun config(name: String): Any? =
        guard("AppConfig.$name") {
            val instance = appConfig ?: return@guard null
            val method = configMethods[name] ?: instance.javaClass.getMethod(name).also { configMethods[name] = it }
            method.invoke(instance)
        }

    val windowStyle: String get() = config("getSpwWindowStyle")?.toString() ?: "None"

    /**
     * 宿主窗口材质名（`AppConfig.getWallpaperMaterialType()`），读不到时为 null。
     *
     * 1.20.0 起宿主不再混淆 SaltUI，这里读得到
     * `None` / `BlurryGlass` / `Acrylic` / `Mica` / `Premium`；
     * 1.19.0～1.19.3 的 `MaterialType` 与 `SpwWindowStyle` 都被混淆成单码点，
     * 读出来只是不可比较的标识，交给 [materialOf] 降级处理。
     */
    val materialType: String? get() = config("getWallpaperMaterialType")?.toString()

    /** 归一后的窗口材质，见 [materialOf]。 */
    val material: HostMaterial get() = materialOf(materialType, windowStyle)

    /**
     * 窗口是否启用了材质（亚克力／云母／模糊）。
     *
     * 取代原先的 `windowStyle != "None"`：那条判据在宿主混淆枚举名之后，
     * 只要反射成功就恒为 true，等于「总是认为有材质」。
     */
    val materialAvailable: Boolean get() = material != HostMaterial.NONE

    /**
     * 是否深色主题。宿主 isDarkTheme 是 @Composable，无法反射调用，
     * 因此按指南的近似策略：显式 Light / Dark 直读，FollowSystem 退化为系统主题。
     */
    fun detectDark(): Boolean {
        when (config("getLightDarkTheme")?.toString()) {
            "Dark" -> return true
            "Light" -> return false
        }
        val system =
            guard("SystemTheme") {
                Class
                    .forName("org.jetbrains.skiko.SystemTheme_awtKt", false, loader)
                    .getMethod("getCurrentSystemTheme")
                    .invoke(null)
                    ?.toString()
            }
        return system == "DARK"
    }

    // ── 字体：直接复用宿主 classpath 里的字形资源 ─────────────────────────────

    private fun readResource(vararg paths: String): ByteArray? {
        for (path in paths) {
            val stream =
                guard("resource:$path") {
                    loader.getResourceAsStream(path) ?: ClassLoader.getSystemResourceAsStream(path)
                } ?: continue
            try {
                val bytes = stream.readBytes()
                if (bytes.isNotEmpty()) return bytes
            } catch (_: Throwable) {
                // 换下一条路径
            } finally {
                runCatching { stream.close() }
            }
        }
        return null
    }

    private fun family(vararg faces: Pair<String, Pair<String, FontWeight>>): FontFamily? {
        val fonts =
            faces.mapNotNull { (path, spec) ->
                val (identity, weight) = spec
                readResource(path)?.let { bytes ->
                    guard("font:$path") { Font(identity, bytes, weight) }
                }
            }
        if (fonts.isEmpty()) return null
        return guard("FontFamily") { FontFamily(fonts) }
    }

    /** 字体加载状态，便于在日志里确认到底用没用上宿主字体。 */
    var fontStatus: String = "未加载"
        private set

    private const val MISANS_FULL =
        "composeResources/voxzen.composeapp.generated.resources/font/misans.ttf"

    private const val MISANS_SHORT = "font/misans.ttf"

    /** 主字体：宿主 MiSans（dev23 指南 9.15），失败回退系统默认。 */
    val sans: FontFamily by lazy {
        val loaded =
            family(
                MISANS_FULL to ("HostMiSans" to FontWeight.Normal),
                MISANS_SHORT to ("HostMiSansShort" to FontWeight.Normal),
                "misans.ttf" to ("MiSansPlain" to FontWeight.Normal),
            )
        fontStatus = if (loaded != null) "MiSans 已加载" else "MiSans 加载失败，回退默认字体"
        // 字体是启动期必经路径（MainPlugin 会读 fontStatus，必然触发本 lazy）：
        // 在这里带出 lastError，否则反射失败只写不读，日志里完全看不到。
        lastFailure()?.let { Diag.log("host: 最近一次反射失败 $it") }
        loaded ?: FontFamily.Default
    }

    /** 等宽字体：用于时间码、数值对齐。 */
    val mono: FontFamily by lazy {
        family(
            "fonts/jetbrains-mono/JetBrainsMono-Regular.ttf" to ("HostMonoRegular" to FontWeight.Normal),
            "fonts/jetbrains-mono/JetBrainsMono-Medium.ttf" to ("HostMonoMedium" to FontWeight.Medium),
            "composeResources/voxzen.composeapp.generated.resources/font/jetbrains-mono/JetBrainsMono-Regular.ttf" to
                ("HostMonoAlt" to FontWeight.Normal),
        ) ?: sans
    }

    // ── Navigator ────────────────────────────────────────────────────────────

    private val localNavigator: ProvidableCompositionLocal<*>? by lazy {
        guard("LocalNavigator") {
            Class
                .forName("com.xuncorp.voxzen.ui.navigation.AppNavigationKt", false, loader)
                .getMethod("getLocalNavigator")
                .invoke(null) as? ProvidableCompositionLocal<*>
        }
    }

    /** 只能在组合内读取。 */
    @Composable
    fun rememberNavigator(): Any? = localNavigator?.current

    private val libraryRoutes =
        setOf(
            "Track",
            "MusicLibrary",
            "Album",
            "AlbumContent",
            "Artist",
            "ArtistContent",
            "Genre",
            "GenreContent",
            "Folder",
            "FolderContent",
            "PlaylistContent",
        )

    // 只缓存方法，路由栈和面板状态必须在组合中读取，以便跟随返回、拖动和播放页动画。
    private class NavigationAccess(nav: Class<*>) {
        val stack = nav.getMethod("getNavBackStack")
        val player = nav.getMethod("getPlayerSheetState")

        // PlayerSheetState 的方法名被混淆，按 SaltUI 返回类型定位。
        val sheet =
            player.returnType.methods.single {
                it.parameterCount == 0 && it.returnType.name == "com.moriafly.salt.ui.BottomSheetState"
            }
        val collapsed = sheet.returnType.getMethod("isFullyCollapsed")
    }

    private val navigationAccess by lazy {
        guard("Navigator access") {
            NavigationAccess(Class.forName("com.xuncorp.voxzen.ui.navigation.Navigator", false, loader))
        }
    }

    fun showLibraryFab(navigator: Any?): Boolean {
        navigator ?: return false
        val access = navigationAccess ?: return false
        return guard("Navigator library FAB") {
            val stack = access.stack.invoke(navigator) as List<*>
            val route = stack.lastOrNull()?.javaClass?.simpleName
            if (route !in libraryRoutes) return@guard false
            val player = access.player.invoke(navigator)
            val sheet = access.sheet.invoke(player)
            access.collapsed.invoke(sheet) == true
        } ?: false
    }

    /**
     * 播放条对宽视图的占位方式。
     *
     * @param heightDp 底栏自身占用的高度：非浮动底栏 74dp（贴窗口底边）；
     *   浮动胶囊 88dp（底边距 24 + 胶囊 64，胶囊顶边就在这个高度上）。
     *   之前浮动胶囊按 104dp 预留，把胶囊上方那段间距也计入，底部多留一段空白。
     *   开关在未混淆的 `com.xuncorp.voxzen.util.AppConfig.floatingMiniPlayer`，默认 true。
     * @param floating 是否是浮动胶囊：贴底底栏必须整块让开；浮动胶囊是悬浮在内容之上的，
     *   内容可以铺到窗口底边，只在滚动末尾留出它的高度即可
     * @param floating 是否是浮动胶囊：贴底底栏必须整块让开；浮动胶囊是悬浮在内容之上的，
     *   内容可以铺到窗口底边，只在滚动末尾留出它的高度即可
     */
    data class PlayerBarInset(
        val heightDp: Int,
        val floating: Boolean,
    )

    /** 读取播放条的占位信息；`floatingMiniPlayer` 读不到时按浮动胶囊处理。 */
    fun playerBarInset(): PlayerBarInset {
        val floating = guard("AppConfig.floatingMiniPlayer") {
            val cls = Class.forName("com.xuncorp.voxzen.util.AppConfig", false, loader)
            val instance = cls.getField("INSTANCE").get(null)
            val prop = instance.javaClass.methods.firstOrNull {
                it.name == "getFloatingMiniPlayer"
            }
            prop?.invoke(instance) as? Boolean
        } ?: null
        return when (floating) {
            false -> PlayerBarInset(heightDp = 74, floating = false)
            true -> PlayerBarInset(heightDp = 88, floating = true)
            null -> PlayerBarInset(heightDp = 88, floating = true)
        }
    }

    /** 跳到本插件的配置页（宿主 ModConfigContent 路由）。 */
    fun openPluginConfig(
        navigator: Any?,
        pluginId: String,
    ): Boolean {
        navigator ?: return false
        return guard("Navigator.navigate(ModConfigContent)") {
            val routeCls =
                Class.forName(
                    "com.xuncorp.voxzen.ui.navigation.ScreenRoute\$ModConfigContent",
                    false,
                    loader,
                )
            val route = routeCls.getConstructor(String::class.java).newInstance(pluginId)
            val routeBase = Class.forName("com.xuncorp.voxzen.ui.navigation.ScreenRoute", false, loader)
            val navCls = Class.forName("com.xuncorp.voxzen.ui.navigation.Navigator", false, loader)
            navCls.getMethod("navigate", routeBase).invoke(navigator, route)
            true
        } ?: false
    }

    /** 让宿主 Navigator 执行返回。 */
    fun hostBack(navigator: Any?): Boolean =
        guard("Navigator.back") {
            navigator ?: return@guard false
            navigator.javaClass.getMethod("back").invoke(navigator)
            true
        } ?: false

    // ── 曲库刷新：写完标签后让宿主立即重读 ────────────────────────────────────

    /**
     * 触发宿主重读曲库。RepoService 是单例，rebuildMusicLibrary() 未混淆，
     * 调用后宿主列表与正在播放的元数据都会刷新。
     */
    fun reloadHostLibrary(): Boolean =
        guard("RepoService.rebuildMusicLibrary") {
            val repo =
                Class
                    .forName("com.xuncorp.voxzen.service.RepoService", false, loader)
                    .getField("INSTANCE")
                    .get(null)
                    ?: return@guard false
            repo.javaClass.getMethod("rebuildMusicLibrary").invoke(repo)
            true
        } ?: false

    // ── 图片 ────────────────────────────────────────────────────────────────

    fun decodeImage(bytes: ByteArray?): ImageBitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        // 先走 AWT：频谱那条通路已验证可用，不依赖 skiko 原生库
        try {
            val buffered = javax.imageio.ImageIO.read(bytes.inputStream())
            if (buffered != null) {
                return buffered.toComposeImageBitmap()
            }
        } catch (t: Throwable) {
            lastError = "decodeImage(awt): ${t.javaClass.simpleName}"
        }
        // 兜底：skiko
        return try {
            Image.makeFromEncoded(bytes).toComposeImageBitmap()
        } catch (t: Throwable) {
            lastError = "decodeImage(skiko): ${t.javaClass.simpleName}"
            null
        }
    }

    /**
     * **降采样解码**：解码结果最长边不超过 [maxEdge] 像素。
     *
     * 为什么需要它：候选列表一次可能驻留几十张网络图。全尺寸解码意味着
     * 一张 1500×1500 的图占 ~9MB 位图内存（宿主 `-Xmx512M` +
     * `SoftMaxHeapSize=128M`，25 张候选最坏 ~250MB，足以打穿软上限、
     * 触发高频 GC）。列表与预览的显示尺寸不超过 320dp，
     * 降采样到 512px 后视觉无差、内存降一个数量级。
     *
     * 用 AWT ImageReader 的子采样（只在解码阶段跳行跳列读像素），
     * 比先全解再缩更快也更省。原始终终由调用方保留：写入标签用的是原始 `bytes`，
     * 这里降的只是「给界面看的位图」。
     */
    fun decodeImageSampled(
        bytes: ByteArray?,
        maxEdge: Int = 512,
    ): ImageBitmap? {
        val buffered = decodeBufferedSampled(bytes, maxEdge) ?: return null
        return runCatching { buffered.toComposeImageBitmap() }.getOrNull()
    }

    /**
     * 降采样解码到 AWT BufferedImage（纯 JVM 可测，不依赖 skiko native）。
     *
     * 用 AWT ImageReader 的子采样（只在解码阶段跳行跳列读像素），
     * 比先全解再缩更快也更省。返回 null 表示两条路径都失败。
     */
    fun decodeBufferedSampled(
        bytes: ByteArray?,
        maxEdge: Int = 512,
    ): java.awt.image.BufferedImage? {
        if (bytes == null || bytes.isEmpty()) return null
        try {
            val stream = javax.imageio.ImageIO.createImageInputStream(bytes.inputStream())
            stream.use { s ->
                val readers = javax.imageio.ImageIO.getImageReaders(s)
                if (!readers.hasNext()) return decodeBufferedFull(bytes)
                val reader = readers.next()
                try {
                    reader.input = s
                    val w = reader.getWidth(0)
                    val h = reader.getHeight(0)
                    if (w <= 0 || h <= 0) return decodeBufferedFull(bytes)
                    val scale =
                        maxOf(w, h).let { longest ->
                            if (longest <= maxEdge) 1 else (longest + maxEdge - 1) / maxEdge
                        }
                    if (scale == 1) return decodeBufferedFull(bytes)
                    val param = reader.defaultReadParam
                    param.setSourceSubsampling(scale, scale, 0, 0)
                    return reader.read(0, param) ?: decodeBufferedFull(bytes)
                } finally {
                    reader.dispose()
                }
            }
        } catch (t: Throwable) {
            lastError = "decodeImageSampled: ${t.javaClass.simpleName}"
            return decodeBufferedFull(bytes)
        }
    }

    /** 全尺寸 AWT 解码（降采样的退回路径，同样可测）。 */
    private fun decodeBufferedFull(bytes: ByteArray): java.awt.image.BufferedImage? =
        runCatching { javax.imageio.ImageIO.read(bytes.inputStream()) }.getOrNull()

    /**
     * 只读图片尺寸，不解码像素。
     *
     * 界面要在封面旁标「宽 × 高 px」，用 `ImageReader` 读头部即可，
     * 比完整解码快得多（大图解码可达几百毫秒）。
     */
    fun imageSize(bytes: ByteArray?): Pair<Int, Int> {
        if (bytes == null || bytes.isEmpty()) return 0 to 0
        return try {
            val stream = javax.imageio.ImageIO.createImageInputStream(bytes.inputStream())
            stream.use { s ->
                val readers = javax.imageio.ImageIO.getImageReaders(s)
                if (!readers.hasNext()) return 0 to 0
                val reader = readers.next()
                try {
                    reader.input = s
                    reader.getWidth(0) to reader.getHeight(0)
                } finally {
                    reader.dispose()
                }
            }
        } catch (t: Throwable) {
            lastError = "imageSize: ${t.javaClass.simpleName}"
            0 to 0
        }
    }
}

/**
 * 归一后的宿主窗口材质。
 *
 * 1.20.0 起宿主不再混淆 SaltUI，`MaterialType` 的五个枚举值按原名可读，
 * 所以这里逐档保留，配方与诊断日志都要用到具体材质名。
 * 1.19.x 的 `MaterialType` 是单码点混淆名，只走 [materialOf] 回退分支，
 * 结果只会是 [NONE] 或 [ACRYLIC]。
 */
enum class HostMaterial {
    NONE,
    MICA,
    ACRYLIC,

    /** 1.20.0 新增的 Glass 玻璃效果（Windows 亚克力/云母之上的模糊层）。 */
    BLURRY_GLASS,

    /** 1.20.0 新增：宿主的高级材质层（比亚克力更重的模糊）。 */
    PREMIUM,
}

/**
 * 把宿主两个材质来源归一到 [HostMaterial]。
 *
 * 判据分层的原因：混淆状态随宿主版本变化，**语义可读性**不能假设；
 * 而两个来源在新的宿主上会互相矛盾，冲突时必须以「窗口真的透不透」为准。
 *
 * 1. `SpwWindowStyle` 可读且是 `None` → [NONE]。这是**第一优先**：Win10 实测
 *    `MaterialType=Premium` 但 `SpwWindowStyle=None`，宿主窗口在不支持材质的环境里
 *    仍会自绘实色底，照 `MaterialType` 做透明页只会在实色底上挖个洞。
 * 2. `MaterialType` 名字可读（1.20.0 起宿主不再混淆 SaltUI）→ 直接按名字判：
 *    `None` 无材质、含 `Mica` 云母、含 `Glass` 玻璃、含 `Premium` 高级层，
 *    其余（`Acrylic`）为亚克力。
 * 3. 名字不可读（1.19.x，`MaterialType` 与 `SpwWindowStyle` 都是单码点混淆名）→
 *    退回历史行为：`SpwWindowStyle` 能取到就视为有材质。这条不精确（分不出云母），
 *    但它在 1.19.x 上一直是实际生效的行为，保持它才不会给老版本引入回归。
 *
 * @param materialType [Host.materialType] 的原值，读不到为 null
 * @param windowStyle [Host.windowStyle] 的原值，取不到时为 "None"
 */
internal fun materialOf(
    materialType: String?,
    windowStyle: String?,
): HostMaterial {
    val style = windowStyle.orEmpty()
    if (style == "None") return HostMaterial.NONE

    val readable = materialType?.takeIf { isReadableName(it) }
    if (readable != null) {
        return when {
            readable == "None" -> HostMaterial.NONE
            readable.contains("Mica", ignoreCase = true) -> HostMaterial.MICA
            readable.contains("Glass", ignoreCase = true) -> HostMaterial.BLURRY_GLASS
            readable.contains("Premium", ignoreCase = true) -> HostMaterial.PREMIUM
            else -> HostMaterial.ACRYLIC
        }
    }
    return if (style.isEmpty()) HostMaterial.NONE else HostMaterial.ACRYLIC
}

/** 混淆后的枚举名是单个非 ASCII 码点；可读名只含 ASCII 字母。 */
internal fun isReadableName(name: String): Boolean = name.isNotEmpty() && name.all { it in 'A'..'Z' || it in 'a'..'z' }
