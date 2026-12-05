// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.backend.host

/**
 * 一个宿主版本段所用的**混淆点位**。
 *
 * 宿主把业务类名与方法名经 R8 混淆成小语种字母，每次发版都可能重新分配。
 * 这些点位无法像未混淆类名那样直接依赖，因此按版本固化在这里；
 * 字段为 `null` 表示该点位在这个版本上**尚未测出**，调用方必须跳过它，
 * 而不是猜一个值。
 *
 * 与之相对，[TitlebarDiscovery] 那条链路不写任何混淆名（运行时结构发现），
 * 不需要版本表。两套做法并存：能结构发现的就不写死。
 *
 * 新增版本时照 `docs/saltplayer-re/宿主点位扫描规范.md` 扫描并填表；
 * 每条点位都必须附上**采信依据**（工件字节数、索引规模、调用点计数），
 * 只写结论的条目在下一次发版时无法复核。
 */
internal data class HostHookPoints(
    /**
     * 应用页层（层级 B）的插入点 `inClass`。
     *
     * 语义：宿主 jar 里**唯一** invoke 了 `AppNavigationKt.AppNavigation` 的那个类。
     */
    val navCaller: String?,
    /** 层级 A：持有顶层 Composable 的混淆类（`className`）。 */
    val topLevelClass: String?,
    /** 层级 A：该类的 Composable 方法名（`methodName`）。 */
    val topLevelMethod: String?,
    /** 层级 A：对 `topLevelClass.topLevelMethod` 有唯一调用点的类（`inClass`）。 */
    val topLevelCaller: String?,
    /** `PiscesMediaItem` 的 id getter 名。 */
    val mediaItemIdGetter: String?,
) {
    /**
     * 层级 A 三点；任一项缺失即返回 null（表示该版本不支持层级 A）。
     *
     * 把「三缺一」这种半残状态收在这里判断，调用方不必各自拼 Triple。
     */
    fun topLevel(): Triple<String, String, String>? {
        val className = topLevelClass ?: return null
        val methodName = topLevelMethod ?: return null
        val inClass = topLevelCaller ?: return null
        return Triple(className, methodName, inClass)
    }

    companion object {
        /**
         * 1.19.0 点位表（2026-12-05 对 `5228450465644799412` 快照实测）。
         *
         * 工件 110,379,737 字节；索引 25,953 个方法 / 41,630 个类。
         * 层级 B：唯一 invoke 者是 `ۄ`(U+06C4)，类内调用点 1 处。
         * 层级 A：候选类 3 个（引用全部锚点），其中 `Է`(U+0537) 是外壳，
         * 被 `Պ`(U+054A) 唯一调用一次。
         */
        val V1_19_0 =
            HostHookPoints(
                navCaller = "androidx.compose.ui.\u06C4",
                topLevelClass = "androidx.compose.ui.\u0537",
                topLevelMethod = "\u037F",
                topLevelCaller = "androidx.compose.ui.\u054A",
                mediaItemIdGetter = "\u037F",
            )

        /**
         * 1.19.1 点位表（2026-12-05 对 `8376539273570839872` 快照实测）。
         *
         * 工件 110,981,532 字节；索引 25,967 个方法 / 41,950 个类。
         * 与 1.19.2 **混淆名完全一致**（`у`/`К`/`ѐ`），只有字节数与 4 个方法条目不同，
         * 可见 1.19.2 是 1.19.1 的补丁版、沿用同一张 R8 映射表。
         */
        val V1_19_1 =
            HostHookPoints(
                navCaller = "androidx.compose.ui.\u0443",
                topLevelClass = "androidx.compose.ui.\u041A",
                topLevelMethod = "\u037F",
                topLevelCaller = "androidx.compose.ui.\u0450",
                mediaItemIdGetter = "\u037F",
            )

        /**
         * 1.19.2 点位表（2026-12-05 对 `1226466686391261163` 快照复核，与 2026-10-29 首测一致）。
         *
         * 工件 110,975,334 字节；索引 25,963 个方法 / 41,949 个类；
         * 层级 B 调用点 1 处；层级 A 调用点 1 处。
         */
        val V1_19_2 =
            HostHookPoints(
                navCaller = "androidx.compose.ui.\u0443",
                topLevelClass = "androidx.compose.ui.\u041A",
                topLevelMethod = "\u037F",
                topLevelCaller = "androidx.compose.ui.\u0450",
                mediaItemIdGetter = "\u037F",
            )

        /**
         * 1.19.3 点位表（2026-12-05 对 `1566054380021023544` 快照复核）。
         *
         * 该版本**点位整体重排**：
         * - 1.19.2 的 navCaller `у`(U+0443) 已无调用点（校验报 `no call site`），
         *   结构发现给出新值 `Ɏ`(U+024E)，调用点 1 处；
         * - 层级 A 三点同样重排，`Ϳ`(U+037F) 方法名与 id getter **未变**；
         * - 工件 111,314,231 字节；索引 25,993 个方法 / 42,147 个类。
         */
        val V1_19_3 =
            HostHookPoints(
                navCaller = "androidx.compose.ui.\u024E",
                topLevelClass = "androidx.compose.ui.\u0525",
                topLevelMethod = "\u037F",
                topLevelCaller = "androidx.compose.ui.\u0537",
                mediaItemIdGetter = "\u037F",
            )

        /**
         * 1.20.0 点位表（2026-12-05 对安装版与 `8224251737537860803` 快照实测，两者字节数一致）。
         *
         * 工件 130,428,457 字节（首个内置 SaltUI 的版本，类数从 4.2 万涨到 4.43 万）；
         * 索引 28,852 个方法 / 44,291 个类，解析错误 0。
         *
         * - **层级 B**：唯一 invoke 者是 `Ƽ`(U+01BC)，类内调用点 1 处；
         * - **层级 A**：引用全部锚点的类有 3 个（`Λ` CompositionLocal 持有者、
         *   `я` 外壳、`ҹ` 内容区），三者都被 `ऎ`(U+090E) 各调用一次，
         *   只看「调用点 1 处」无法区分。判据是**外壳形状**：
         *   只有 `я` 含 `(Landroidx/compose/ui/<x>;ZLandroidx/compose/ui/<y>;Landroidx/compose/runtime/Composer;I)V`
         *   这个「内容 + 布尔 + 状态 + Composer」的入口描述符（`ऎ` 调用的正是它），
         *   且同族里只有它带 `HazeState` 与 `player/mini/ԩ` 参数。
         *   结构发现见 [HostPointResolver.discoverTopLevel]，同一判据在 1.19.0~1.20.0
         *   五个工件上都恰好命中 1 个候选；
         * - id getter 仍是 `Ϳ`(U+037F)，六参 `PiscesMediaItem` 构造器未变。
         */
        val V1_20_0 =
            HostHookPoints(
                navCaller = "androidx.compose.ui.\u01BC",
                topLevelClass = "androidx.compose.ui.\u044F",
                topLevelMethod = "\u037F",
                topLevelCaller = "androidx.compose.ui.\u090E",
                mediaItemIdGetter = "\u037F",
            )

        /**
         * 标题栏控件本体：宿主自绘标题栏里的图标按钮。
         *
         * 1.19.0~1.20.0 五个工件上 owner / 方法名 / 描述符**完全相同**，
         * 因此不按版本重复；若将来变了，结构发现会给出新值，静态表命中时才会走这里。
         */
        private val TITLEBAR_CONTROL =
            TitlebarDiscovery.HostMethod(
                owner = "com/xuncorp/voxzen/ui/component/\u0529",
                name = "\u037F",
                descriptor = TitlebarDiscovery.CAPTION,
            )

        /** 标题栏一排的兄弟方法描述符：`(Composer, I)V`。 */
        private const val TITLEBAR_ENTRY_DESCRIPTOR = "(Landroidx/compose/runtime/Composer;I)V"

        /**
         * 组装一条标题栏点位。
         *
         * [entries] 的顺序**就是**从左到右的组合顺序，[quickIndex] 指向宿主 Quick 按钮，
         * 两者都是结构发现的产物，不能按字母序重排。
         */
        private fun titlebar(
            artifactSize: Long,
            inClass: String,
            entries: List<String>,
            quickIndex: Int,
            leftAnchor: String,
        ): TitlebarPoint =
            TitlebarPoint(
                artifactSize = artifactSize,
                inClass = inClass,
                control = TITLEBAR_CONTROL,
                entries =
                    entries.map { owner ->
                        TitlebarDiscovery.HostMethod(owner, "\u037F", TITLEBAR_ENTRY_DESCRIPTOR)
                    },
                quickIndex = quickIndex,
                leftAnchor = entry(leftAnchor),
            )

        /** 一个兄弟组件方法：名字与描述符 5 版一致，只有所在类不同。 */
        private fun entry(owner: String): TitlebarDiscovery.HostMethod =
            TitlebarDiscovery.HostMethod(owner, "\u037F", TITLEBAR_ENTRY_DESCRIPTOR)

        /** 1.19.0 标题栏：`ȅ` 内 6 个兄弟，Quick 在 `ӌ`(下标 4)。 */
        private val TITLEBAR_V1_19_0 =
            titlebar(
                artifactSize = 110_379_737L,
                inClass = "androidx/compose/ui/\u0205",
                entries =
                    listOf(
                        "androidx/compose/ui/\u098C",
                        "androidx/compose/ui/\u0AB2",
                        "androidx/compose/ui/\u0F5C",
                        "androidx/compose/ui/\u04F4",
                        "androidx/compose/ui/\u04CC",
                        "androidx/compose/ui/\u04D6",
                    ),
                quickIndex = 4,
                leftAnchor = "androidx/compose/ui/\u04F4",
            )

        /** 1.19.1 标题栏：形状与 1.19.2 完全一致（同一张 R8 映射表）。 */
        private val TITLEBAR_V1_19_1 =
            titlebar(
                artifactSize = 110_981_532L,
                inClass = "androidx/compose/ui/\u09F1",
                entries =
                    listOf(
                        "androidx/compose/ui/\u05D7",
                        "androidx/compose/ui/\u0AAF",
                        "androidx/compose/ui/\u04CC",
                        "androidx/compose/ui/\u063A",
                        "androidx/compose/ui/\u01B0",
                        "androidx/compose/ui/\u05E2",
                    ),
                quickIndex = 4,
                leftAnchor = "androidx/compose/ui/\u063A",
            )

        /** 1.19.2 标题栏：与 1.19.1 同名同序，仅工件字节数不同。 */
        private val TITLEBAR_V1_19_2 =
            titlebar(
                artifactSize = 110_975_334L,
                inClass = "androidx/compose/ui/\u09F1",
                entries =
                    listOf(
                        "androidx/compose/ui/\u05D7",
                        "androidx/compose/ui/\u0AAF",
                        "androidx/compose/ui/\u04CC",
                        "androidx/compose/ui/\u063A",
                        "androidx/compose/ui/\u01B0",
                        "androidx/compose/ui/\u05E2",
                    ),
                quickIndex = 4,
                leftAnchor = "androidx/compose/ui/\u063A",
            )

        /**
         * 1.19.3 标题栏：`ઈ`(U+0A88) 内 6 个兄弟，Quick 在 `ϫ`(下标 4)。
         *
         * 采信依据：本机 8 次会话的 `titlebar: 发现成功 …` 结果完全一致，
         * 且 2026-11-05 与 2026-12-05 两次复跑 [TitlebarDiscovery.discover]
         * 都得到同一组 `inClass` / 6 个有序兄弟 / `quickIndex=4` / control 签名。
         */
        private val TITLEBAR_V1_19_3 =
            titlebar(
                artifactSize = 111_314_231L,
                inClass = "androidx/compose/ui/\u0A88",
                entries =
                    listOf(
                        "androidx/compose/ui/\u01EE",
                        "androidx/compose/ui/\u0506",
                        "androidx/compose/ui/\u04AB",
                        "androidx/compose/ui/\u0755",
                        "androidx/compose/ui/\u03EB",
                        "androidx/compose/ui/\u074F",
                    ),
                quickIndex = 4,
                leftAnchor = "androidx/compose/ui/\u0755",
            )

        /**
         * 1.20.0 标题栏：`ʅ`(U+0285) 内 **7** 个兄弟（比 1.19.x 多一个按钮），
         * Quick 移到下标 5（`პ`）。
         *
         * 兄弟数变化说明这张表不能跨版本复用：1.19.x 的下标 4 在 1.20.0 上是
         * 另一个按钮，用旧表会把入口插到错误的位置。
         */
        private val TITLEBAR_V1_20_0 =
            titlebar(
                artifactSize = 130_428_457L,
                inClass = "androidx/compose/ui/\u0285",
                entries =
                    listOf(
                        "androidx/compose/ui/\u03B3",
                        "androidx/compose/ui/\u0480",
                        "androidx/compose/ui/\u0E82",
                        "androidx/compose/ui/\u0920",
                        "androidx/compose/ui/\u0C17",
                        "androidx/compose/ui/\u10DE",
                        "androidx/compose/ui/\u06CB",
                    ),
                quickIndex = 5,
                leftAnchor = "androidx/compose/ui/\u0920",
            )

        /**
         * 一个已测版本的**全部**适配点：点位表 + 标题栏 + 工件指纹。
         *
         * 三者必须一起命中才算「可信」：只对上版本号就套用静态值，
         * 在其它渠道（MS 版、热修包）上会静默用错点位。
         */
        private class Profile(
            val label: String,
            val points: HostHookPoints,
            val titlebar: TitlebarPoint,
        )

        /**
         * 已实测版本 → 适配点。**唯一事实源**：加版本只改这里。
         *
         * 键是规范化后的 `major.minor.patch`（见 [keyOf]），不用 minor 单键：
         * 1.20.x 与 1.19.x 的 minor 段语义不同，混用一张 `Int` 表会撞键。
         */
        private val PROFILES: Map<String, Profile> =
            listOf(
                Profile("1.19.0", V1_19_0, TITLEBAR_V1_19_0),
                Profile("1.19.1", V1_19_1, TITLEBAR_V1_19_1),
                Profile("1.19.2", V1_19_2, TITLEBAR_V1_19_2),
                Profile("1.19.3", V1_19_3, TITLEBAR_V1_19_3),
                Profile("1.20.0", V1_20_0, TITLEBAR_V1_20_0),
            ).associateBy { it.label }

        /**
         * 未知版本的回退表：取**最新已测**点位。
         *
         * 宿主小版本升级常常不改混淆名，沿用最近一次实测值的命中率高于任何猜测。
         * 但**高版本也可能整体重排**（1.19.3 就是如此），
         * 因此携带这些点位的注册路径必须先经运行时校验
         * （[HostPointResolver.verifyUniqueCallSite] / [HostPointResolver.verifyTopLevel] /
         * [HostPointResolver.discoverTopLevel]）：
         * 校验不过就放弃该点位并降级 —— 不允许「试一下能不能用」。
         */
        val FALLBACK: HostHookPoints = V1_20_0

        /**
         * 版本号 → 表键。
         *
         * 两段式（`1.20`）、带前缀/后缀（`1.20.0-beta1`、`1.20.0+abc`）都归一到三段；
         * 不足三段即视为不可识别 —— 不能把 `1.20` 当成 `1.20.0` 用。
         */
        private fun keyOf(raw: String?): String? {
            val v = HostVersion.parse(raw)
            if (v.size < 3) return null
            return "${v[0]}.${v[1]}.${v[2]}"
        }

        /** 按宿主版本选取点位表；未测版本返回 [FALLBACK]。 */
        fun forVersion(raw: String?): HostHookPoints = PROFILES[keyOf(raw)]?.points ?: FALLBACK

        /**
         * 这个版本号是否**已实测过**。
         *
         * 命中表示静态表可信，走**零扫描**路径（不建字节码索引）——
         * 这是保证既有用户启动开销不变的关键：1.19.0~1.19.3 与 1.20.0 都走这条路径。
         *
         * 未命中（两段式版本号、无法解析的串、将来 1.21.x）会先建索引校验，
         * 代价约 1.4 秒，但能自动纠正失效点位。
         */
        fun isTested(raw: String?): Boolean = keyOf(raw)?.let { PROFILES.containsKey(it) } == true

        /**
         * 表标识，写进日志用于确认选中的是哪张表。
         *
         * 用**引用比较**而不是 `equals`：1.19.1 与 1.19.2 的字段值完全相同，
         * `when` 的值比较会把两者混为一谈。
         */
        fun labelOf(points: HostHookPoints): String = PROFILES.values.firstOrNull { it.points === points }?.label ?: "unknown"

        /**
         * 已测版本的**工件指纹**：宿主 jar 的字节数。
         *
         * `null` 表示「这个版本只验证过版本号」。用大小而不是散列：
         * 工件有 111~130 MB，启动路径上不能为了校验去算哈希。
         */
        fun expectedArtifactSize(raw: String?): Long? = PROFILES[keyOf(raw)]?.titlebar?.artifactSize

        /**
         * 静态点位是否**对这台宿主**可信：版本已实测，且（有指纹时）工件大小一致。
         *
         * 版本号相同但工件不同（其它渠道、热修包）时返回 false，调用方必须退回
         * 「建索引 + 运行时校验」这条慢路径，而不是继续用静态值。
         *
         * 取不到工件大小（`artifactSize == null`）时按「版本号可信」处理：
         * 版本号是宿主自己报的，比大小更权威；而慢路径本身就依赖能定位工件，
         * 定位不到时再拒绝静态表只会把可用功能关掉。
         */
        fun trustedForThisHost(
            raw: String?,
            artifactSize: Long?,
        ): Boolean {
            val profile = PROFILES[keyOf(raw)] ?: return false
            if (artifactSize == null) return true
            return artifactSize == profile.titlebar.artifactSize
        }

        /**
         * 已测工件的**标题栏**点位；工件大小对不上时返回 null。
         *
         * 命中即可完全跳过宿主工件的全量扫描（本机实测 1.2~1.9 秒）。
         * 标题栏是唯一**不允许**「大小对不上还敢用」的点位：兄弟顺序错了不会报错，
         * 只会把入口插到错误的位置。
         */
        fun titlebarFor(
            raw: String?,
            artifactSize: Long?,
        ): TitlebarPoint? {
            val point = PROFILES[keyOf(raw)]?.titlebar ?: return null
            return if (artifactSize != null && artifactSize == point.artifactSize) point else null
        }
    }
}

/**
 * 一个已测工件的标题栏点位（结构发现结果的固化形式）。
 *
 * 与 [HostHookPoints] 里的其它点位一样按版本维护，但额外带 [artifactSize]：
 * 标题栏点位的推导链更长（控件 → 调用方 → Row → 兄弟顺序），
 * 一旦宿主重新打包，用旧值的代价是「按钮挂在错误的兄弟后面」，
 * 因此这里宁可退回扫描，也不跨工件复用。
 */
internal data class TitlebarPoint(
    /** 推导该点位时所用宿主工件的字节数。 */
    val artifactSize: Long,
    /** 标题栏这一排所在类（**内部名**，Hook 的 `className`/`inClass` 用 JVM 名）。 */
    val inClass: String,
    /** 宿主原生图标按钮控件的委托方法。 */
    val control: TitlebarDiscovery.HostMethod,
    /** 这一排的有序兄弟（组合顺序即从左到右）。 */
    val entries: List<TitlebarDiscovery.HostMethod>,
    /** [entries] 里宿主 Quick 按钮的下标。 */
    val quickIndex: Int,
    /**
     * 「入口插在 Quick 左侧」时挂靠的兄弟。
     *
     * 不能直接用 `entries[quickIndex - 1]`：1.20.0 紧挨 Quick 左边的是远程播放按钮，
     * 被特性开关包在 `if` 里，宿主关掉该特性时它不会被组合，挂在它后面等于没有入口。
     * 这里固化结构发现算出的**最近一个无条件兄弟**。
     */
    val leftAnchor: TitlebarDiscovery.HostMethod,
) {
    /** 还原成结构发现的产物，交给 [TitlebarHost] 走同一条绑定路径。 */
    fun sites(): TitlebarDiscovery.Sites =
        TitlebarDiscovery.Sites(
            inClass = inClass,
            control = control,
            entries = entries,
            quick = entries.getOrElse(quickIndex) { entries.last() },
            quickIndex = quickIndex,
            leftAnchor = leftAnchor,
        )
}
