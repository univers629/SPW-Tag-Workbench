// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

@file:OptIn(com.xuncorp.spw.workshop.api.UnstableSpwWorkshopApi::class)

package io.github.univers629.spwtagworkbench.backend.host

import com.xuncorp.spw.workshop.api.WorkshopApi
import io.github.univers629.spwtagworkbench.core.Diag
import io.github.univers629.spwtagworkbench.core.PluginEnv
import java.nio.file.Files
import java.nio.file.Path

/**
 * 混淆点位的解析、校验与有限自适应发现。
 *
 * ## 版本来源只有一个
 *
 * 三个解析入口都读 [PluginEnv.hostVersion]（宿主启动时注入），不再由调用方传版本号。
 * 参数化会产生第二个版本源，出现「按 A 版本选表、按 B 版本校验」的错配，
 * 且调用方需要各自记住传哪个版本。
 *
 * ## 开销只在未知版本上
 *
 * 已知版本（[HostHookPoints.isTested]）直取静态表，**不建索引**，启动开销与适配前一致。
 * 只有版本未知（宿主升级、或实测范围外的版本）才建一次字节码索引（约 1.4 秒），
 * 用于校验与发现。
 *
 * ## 自适应发现的能力边界（实测）
 *
 * | 点位 | 能否结构发现 | 依据 |
 * | --- | --- | --- |
 * | 层级 B `navCaller` | 能 | 「唯一 invoke `AppNavigationKt.AppNavigation` 的外部类」在 1.19.0～1.20.0 五个工件上唯一命中 |
 * | 层级 A 三点 | 能（2026-12-05 起） | 外壳入口形状 [TOP_LEVEL_ENTRY_PATTERN] + 唯一外部调用者，五个工件上唯一命中 |
 * | `PiscesMediaItem` id getter | 不能 | 六个同形 getter，只能校验静态值 |
 *
 * 层级 A 的旧结论「无原则性区分」已被推翻：引用全部锚点的类在 1.20.0 上有 3 个，
 * 但只有外壳带 `(内容, 布尔, 状态, Composer, I)` 这个入口描述符，
 * 见 [discoverTopLevel]。判据在 1.19.0／1.19.1／1.19.2／1.19.3／1.20.0 上都恰好命中 1 个候选，
 * 因此未知版本不再只能退回层级 B。
 *
 * 校验不过即返回 null，由调用方退回层级 B —— 这正是它原有的降级路径。
 */
object HostPointResolver {
    private const val NAV_CLASS_INTERNAL = "com/xuncorp/voxzen/ui/navigation/AppNavigationKt"
    private const val NAV_METHOD = "AppNavigation"

    /** `AppNavigationKt.AppNavigation` 的描述符：无业务参数的 Composable。 */
    private const val NAV_DESCRIPTOR = "(Landroidx/compose/runtime/Composer;I)V"

    private val NAV_TARGET =
        TitlebarDiscovery.HostMethod(NAV_CLASS_INTERNAL, NAV_METHOD, NAV_DESCRIPTOR)

    /** `PiscesMediaItem` 的内部名；类名本身未被混淆。 */
    private const val MEDIA_ITEM_CLASS_INTERNAL = "com/xuncorp/pisces/PiscesMediaItem"

    /** id getter 的描述符：无参、返回 String。 */
    private const val GETTER_DESCRIPTOR = "()Ljava/lang/String;"

    /**
     * 层级 A 类的**角色锚点**：必须**全部**引用。
     *
     * 依据点位清单 §1.3：层级 A 类（MainSurface 实现）同时引用
     * `AppNavigationKt`、`Navigator`、`PlayerSheetState`。
     * 这三个类名未被混淆，故是跨版本稳定的语义判据。
     *
     * 用途见 [verifyTopLevel]：只用「唯一调用点」判据会假阳性。
     */
    private val TOP_LEVEL_ANCHORS =
        listOf(
            "com/xuncorp/voxzen/ui/navigation/AppNavigationKt",
            "com/xuncorp/voxzen/ui/navigation/Navigator",
            "com/xuncorp/voxzen/ui/component/PlayerSheetState",
        )

    /**
     * 层级 A 外壳的**入口形状**：`(内容, 布尔, 状态, Composer, I)`。
     *
     * 混淆会让类名与方法名全部变掉，但**参数个数与顺序由源码决定**：
     * 外壳 Composable 收一个内容槽、一个布尔开关、一个状态对象与 Composer。
     * 1.19.0～1.20.0 五个工件上，这个描述符在每个版本里只命中一个类，
     * 且同一个类里只有它被**一个外部类调用恰好一次**。
     *
     * 判据不能放宽成「被外部调用一次」：内容区（`ҹ`/`ୡ`/`ʜ`）同样被同一个外部类
     * 调用一次，两者只能靠入口形状分开。
     */
    private val TOP_LEVEL_ENTRY_PATTERN =
        Regex("""^\(L[^;]+;ZL[^;]+;Landroidx/compose/runtime/Composer;I\)V$""")

    /** 索引缓存：一次进程内只建立一次。 */
    @Volatile
    private var cachedIndex: TitlebarDiscovery.HostBytecodeIndex? = null

    @Volatile
    private var indexFailed = false

    /** 清空索引缓存；插件停用时调用，避免热重载后复用旧宿主的索引。 */
    @Synchronized
    fun clear() {
        cachedIndex = null
        indexFailed = false
    }

    // ── 解析入口 ────────────────────────────────────────────────────────────

    /**
     * 层级 B `inClass`（应用页层的插入点）。
     *
     * - 已知版本：直取静态表，不建索引。
     * - 未知版本：校验静态值，失效则结构发现；两者都不可用时沿用静态值
     *   （可为 null），由 Hook 框架报错并走原有降级。
     *
     * 返回值不做非空保证：调用方需要「尽可能试一次」而不是「拿不到就整个挂载失败」。
     */
    fun resolveNavCaller(): String? {
        val version = PluginEnv.hostVersion
        val points = HostHookPoints.forVersion(version)
        val static = points.navCaller

        // 已测**工件**（版本 + 工件指纹都对得上）：静态表零扫描直接用。
        // 版本号已测但工件指纹不符（其它渠道、热修包）时不能信任静态值，
        // 走下面的「建索引 + 运行时校验」慢路径。
        if (HostHookPoints.trustedForThisHost(version, artifactSize())) {
            Diag.log(
                "host-points: navCaller=${static ?: "(无)"} source=static " +
                    "version=${HostVersion.label(version)} points=${HostHookPoints.labelOf(points)}",
            )
            return static
        }

        val idx =
            index() ?: run {
                // 索引不可用 = 点位未被验证。此时把静态值交出去等于「未验证也注册」，
                // 与 point-discovery §2 相违背，宁可放弃该点位走降级。
                Diag.log("host-points: 索引不可用，navCaller 放弃（version=${HostVersion.label(version)}）")
                return null
            }

        if (static != null) {
            val reason = verifyUniqueCallSite(idx, static.replace('.', '/'), NAV_TARGET)
            if (reason == null) {
                Diag.log("host-points: navCaller=$static source=verified version=${HostVersion.label(version)}")
                return static
            }
            Diag.log("host-points: 静态 navCaller 校验失败（$reason），改用结构发现")
        }

        val found = discoverNavCaller(idx)
        if (found == null) {
            Diag.log("host-points: navCaller 解析失败（静态与结构发现都不可用）")
            return null
        }
        Diag.log(
            "host-points: navCaller=$found source=discovered " +
                "version=${HostVersion.label(version)} points=${HostHookPoints.labelOf(points)}",
        )
        return found
    }

    /**
     * 层级 A 三点 `(className, methodName, inClass)`。
     *
     * - 已测工件：直取静态表，不建索引。
     * - 版本号已测但工件指纹不符，或版本未知：建索引后**先结构发现**，
     *   发现不出口子才退回「校验静态值」；两者都不过则返回 null（退回层级 B）。
     *
     * 发现优先于校验：静态表只对量过的那份工件成立，发现依据的是跨版本稳定的形状，
     * 在热修包上更可能命中。
     */
    fun resolveTopLevel(): Triple<String, String, String>? {
        val version = PluginEnv.hostVersion
        val static = HostHookPoints.forVersion(version).topLevel()
        if (static != null && HostHookPoints.trustedForThisHost(version, artifactSize())) {
            return static
        }

        val idx =
            index() ?: run {
                Diag.log("host-points: 索引不可用，层级 A 放弃（改用层级 B）")
                return null
            }

        val discovered = discoverTopLevel(idx)
        if (discovered != null) {
            Diag.log(
                "host-points: 层级 A=${discovered.first}.${discovered.second} inClass=${discovered.third} " +
                    "source=discovered version=${HostVersion.label(version)}",
            )
            return discovered
        }
        if (static == null) {
            Diag.log("host-points: 层级 A 无静态点位且结构发现失败，改用层级 B")
            return null
        }

        val reason = verifyTopLevel(idx, static)
        if (reason == null) {
            Diag.log(
                "host-points: 层级 A=${static.first}.${static.second} inClass=${static.third} " +
                    "source=verified version=${HostVersion.label(version)}",
            )
            return static
        }

        Diag.log("host-points: 层级 A 校验失败（$reason），改用层级 B")
        return null
    }

    /**
     * `PiscesMediaItem` 的 id getter 名。
     *
     * 未知版本校验形状，不符或索引不可用即返回 null（调用方跳过该只读探测）。
     */
    fun resolveMediaItemIdGetter(): String? {
        val version = PluginEnv.hostVersion
        val getter = HostHookPoints.forVersion(version).mediaItemIdGetter ?: return null
        if (HostHookPoints.trustedForThisHost(version, artifactSize())) return getter

        val idx =
            index() ?: run {
                Diag.log("host-points: 索引不可用，跳过队列 id 探测")
                return null
            }
        val reason = verifyMediaItemIdGetter(idx, getter)
        if (reason == null) return getter

        Diag.log("host-points: id getter 校验失败（$reason），跳过队列 id 探测")
        return null
    }

    // ── 索引 ────────────────────────────────────────────────────────────────

    /** 宿主 jar 路径：从宿主自身的 codeSource 取。 */
    private fun hostSource(): Path {
        val host = WorkshopApi.instance.javaClass
        val codeSource =
            checkNotNull(host.protectionDomain.codeSource) { "host code source unavailable" }
        return Path.of(codeSource.location.toURI())
    }

    /**
     * 宿主工件的字节数（只 stat，不读内容）。
     *
     * 用来区分「同版本号、不同打包」：Steam / MS 渠道、热修包的 jar 大小不同。
     * 取不到时返回 null，调用方按「无指纹」处理。
     */
    private fun artifactSize(): Long? =
        try {
            Files.size(hostSource())
        } catch (_: Throwable) {
            null
        }

    /**
     * 取（或建立）字节码索引；**阻塞约 1.4 秒**。
     *
     * 建立失败、或索引不完整（有 class 读/解析失败）时返回 null 并只记一次日志：
     * 不完整的索引不能用来证明「点位不存在」，调用方必须按失败降级。
     */
    @Synchronized
    private fun index(): TitlebarDiscovery.HostBytecodeIndex? {
        cachedIndex?.let { return it }
        if (indexFailed) return null
        return runCatching {
            TitlebarDiscovery.read(hostSource())
        }.onFailure { t ->
            indexFailed = true
            Diag.log(
                "host-points: 字节码索引建立失败 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(120)}",
            )
        }.getOrNull()
            ?.also { idx ->
                if (!idx.complete) {
                    indexFailed = true
                    Diag.log(
                        "host-points: 索引不完整（classes=${idx.classCount} errors=${idx.parseErrors} " +
                            "multi-release=${idx.multiReleaseSkipped}），不使用其结论",
                    )
                    return null
                }
                cachedIndex = idx
            }
    }

    /**
     * 供标题栏发现复用的字节码索引（**只在索引完整时返回**）。
     *
     * 未测版本的启动路径上，`mount()` 会先建一次索引（约 1.4 秒）用于校验点位；
     * 标题栏的结构发现如果自己再扫一遍 111 MB 工件，启动成本就翻倍。
     * 这里把同一份索引交出去，`TitlebarHost` 直接复用。
     */
    internal fun sharedIndex(): TitlebarDiscovery.HostBytecodeIndex? = index()

    // ── 判据（纯函数，索引由调用方注入，便于单元测试） ──────────────────────

    /**
     * 校验 `inClass` 内对目标方法的调用点是否恰好 1 处。
     *
     * @return `null` 表示通过，否则返回原因串。返回原因而非布尔：
     * `0 处`（点位失效）与 `N 处`（ambiguous）的处理不同，日志必须能区分。
     */
    fun verifyUniqueCallSite(
        index: TitlebarDiscovery.HostBytecodeIndex,
        ownerInternal: String,
        target: TitlebarDiscovery.HostMethod,
    ): String? =
        when (val count = index.callCount(ownerInternal, target)) {
            1 -> null
            0 -> "no call site (owner=$ownerInternal target=${target.owner}.${target.name})"
            else ->
                "$count call sites, ambiguous (owner=$ownerInternal target=${target.owner}.${target.name})"
        }

    /**
     * 结构发现层级 B 的 `inClass`：宿主 jar 里**唯一** invoke 了
     * `AppNavigationKt.AppNavigation` 且**不是自调用**的那个类。
     *
     * 自调用必须排除：`AppNavigationKt` 自身的 Composable 会 invoke 自己，
     * 那不是 Hook 框架眼里的调用点。
     *
     * 匹配用 [NAV_TARGET]（含描述符），不能用「方法名相同」代替：
     * 同名重载与编译器生成的桥接方法会被错误计入候选。
     *
     * @return JVM 名（点分隔）；候选数不为 1、或发现结果在类内不唯一时返回 null。
     */
    fun discoverNavCaller(index: TitlebarDiscovery.HostBytecodeIndex): String? {
        val candidates =
            index.methods
                .filter { body ->
                    body.method.owner != NAV_CLASS_INTERNAL &&
                        body.calls.contains(NAV_TARGET)
                }.map { it.method.owner }
                .distinct()

        if (candidates.size != 1) {
            Diag.log(
                "host-points: nav callers 发现失败，候选 ${candidates.size} 个：${candidates.take(5)}",
            )
            return null
        }
        val caller = candidates.single()
        // 「候选类唯一」不等于「调用点唯一」：还要确认这个类里对该方法的调用恰好 1 处，
        // 否则宿主注册时仍会报 ambiguous（而这里能提前给出可诊断原因）。
        val reason = verifyUniqueCallSite(index, caller, NAV_TARGET)
        if (reason != null) {
            Diag.log("host-points: 发现的 nav caller 校验失败（$reason）")
            return null
        }
        return caller.replace('/', '.')
    }

    /**
     * 结构发现层级 A 三点：外壳类 + 入口方法名 + 调用外壳的那个类。
     *
     * 两道判据组合，缺一不可：
     *
     * 1. **角色**：候选类必须引用 [TOP_LEVEL_ANCHORS] 的全部锚点。
     *    1.20.0 上满足这条的有 3 个类（CompositionLocal 持有者、外壳、内容区），
     *    单靠它还分不开。
     * 2. **入口形状**：候选类里存在一个方法，描述符匹配 [TOP_LEVEL_ENTRY_PATTERN]，
     *    且被**另一个类**调用恰好 1 次。内容区的入口是
     *    `(内容, 状态, 状态, Modifier, Composer, II)`（6 参、无中间布尔），
     *    CompositionLocal 持有者的是 `(Function2, Composer, I)`，两者都不匹配。
     *
     * 命中数必须**恰好 1**：0 个说明判据在本版本上失效，多个说明判据不够强，
     * 两种情况都返回 null 由调用方降级，不允许取首个候选。
     *
     * @return `(className, methodName, inClass)`，均为 JVM 名（点分隔）。
     */
    fun discoverTopLevel(index: TitlebarDiscovery.HostBytecodeIndex): Triple<String, String, String>? {
        // 角色判据：先按锚点引用把候选收到 3 个左右，再做形状匹配。
        val anchorRefs = HashMap<String, MutableSet<String>>()
        for (body in index.methods) {
            val refs = anchorRefs.getOrPut(body.method.owner) { HashSet() }
            for (call in body.calls) refs.add(call.owner)
        }
        val candidates =
            anchorRefs.filterValues { refs -> TOP_LEVEL_ANCHORS.all { it in refs } }.keys
        if (candidates.isEmpty()) {
            Diag.log("host-points: 层级 A 发现失败，没有引用全部锚点的类")
            return null
        }

        // 形状判据：候选类里「被另一个类唯一调用一次」的入口形状方法。
        val hits = LinkedHashSet<Triple<String, String, String>>()
        for (candidate in candidates) {
            val entryPoints =
                index.methods.filter {
                    it.method.owner == candidate && TOP_LEVEL_ENTRY_PATTERN.matches(it.method.descriptor)
                }
            for (entry in entryPoints) {
                for (caller in index.methods) {
                    if (caller.method.owner == candidate) continue
                    if (caller.calls.count { it == entry.method } != 1) continue
                    hits += Triple(candidate, entry.method.name, caller.method.owner)
                }
            }
        }

        if (hits.size != 1) {
            Diag.log(
                "host-points: 层级 A 发现失败，候选 ${hits.size} 个：" +
                    hits.take(4).joinToString { "${it.first}.${it.second} <- ${it.third}" },
            )
            return null
        }
        val hit = hits.single()
        return Triple(hit.first.replace('/', '.'), hit.second, hit.third.replace('/', '.'))
    }

    /**
     * 校验层级 A 三点，两道判据**缺一不可**：
     *
     * 1. **角色**：`className` 必须引用 [TOP_LEVEL_ANCHORS] 的全部锚点。
     * 2. **调用点**：`topLevelCaller` 对 `className.methodName` 的调用点恰好 1 处。
     *
     * 判据 1 不可省：2026-10-29 实测，1.19.2 的三点（`К`/`Ϳ`/`ѐ`）在 1.19.3 上
     * **通过了判据 2**（`ѐ` 确实对 `К.Ϳ` 唯一调用一次），但 `К` 在 1.19.3
     * 已不再引用 `Navigator`，角色已变。原因是混淆名会在版本间**复用**
     * （同一字母段分配给不同的类），于是「某类被某类唯一调用一次」这种局部关系
     * 极易偶然成立；锚点引用是跨类的语义关系，不会偶然成立。
     *
     * @return `null` 表示通过，否则返回原因串。
     */
    fun verifyTopLevel(
        index: TitlebarDiscovery.HostBytecodeIndex,
        expected: Triple<String, String, String>,
    ): String? {
        val (className, methodName, inClass) = expected
        val ownerInternal = className.replace('.', '/')

        // 判据 1：角色
        val referenced =
            index.methods
                .filter { it.method.owner == ownerInternal }
                .flatMap { it.calls }
                .map { it.owner }
                .toSet()
        val missingAnchors = TOP_LEVEL_ANCHORS.filter { it !in referenced }
        if (missingAnchors.isNotEmpty()) {
            return "role mismatch: $className does not reference $missingAnchors"
        }

        // 判据 2：调用点。按**完整描述符**精确匹配同名方法，
        // 不把重载的调用次数相加（那会把「1 处 + 1 处」误判成 ambiguous）。
        val methods =
            index.methods
                .map { it.method }
                .filter { it.owner == ownerInternal && it.name == methodName }
        if (methods.isEmpty()) {
            return "method '$methodName' not found on $className"
        }
        val callerInternal = inClass.replace('.', '/')
        val total = methods.sumOf { index.callCount(callerInternal, it) }
        return when (total) {
            1 -> null
            0 -> "no call site (inClass=$inClass -> $className.$methodName)"
            else -> "$total call sites, ambiguous (inClass=$inClass -> $className.$methodName)"
        }
    }

    /**
     * 校验 `PiscesMediaItem` 的 id getter 形状：无参、返回 String。
     *
     * 该点位需要 [TitlebarDiscovery] 的包白名单把它纳入索引
     * （`PiscesMediaItem` 是纯数据类，不引用 Compose，会被 Compose 粗筛跳过）。
     *
     * @return `null` 表示通过，否则返回原因串。
     */
    fun verifyMediaItemIdGetter(
        index: TitlebarDiscovery.HostBytecodeIndex,
        getter: String,
    ): String? {
        val matches =
            index.methods
                .map { it.method }
                .filter { it.owner == MEDIA_ITEM_CLASS_INTERNAL && it.name == getter }
        // 不取首个：同名重载（getter + 编译器生成的桥接）必须报歧义，
        // 由调用方跳过这次探测，而不是猜一个。
        if (matches.isEmpty()) {
            return "getter '$getter' not found on $MEDIA_ITEM_CLASS_INTERNAL"
        }
        if (matches.size > 1) {
            return "getter '$getter' matched ${matches.size} methods on $MEDIA_ITEM_CLASS_INTERNAL"
        }
        val method = matches.single()
        return if (method.descriptor == GETTER_DESCRIPTOR) {
            null
        } else {
            "getter '$getter' has descriptor ${method.descriptor}, expected $GETTER_DESCRIPTOR"
        }
    }
}
