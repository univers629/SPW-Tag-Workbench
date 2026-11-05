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
 * 新增版本时照 `docs/saltplayer-re/宿主点位扫描规范.md` 扫描并填表。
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
         * 1.19.2 点位表。
         *
         * 1.19.2 相对 1.19.1 只少 4 个方法，**R8 映射表沿用、点位未变**，
         * 两个版本共用同一套值（见扫描规范 §2 基线）。
         *
         * 1.19.2 实测：索引 22629 个方法；层级 B 调用点 1 处；
         * 层级 A 调用点 1 处（字节码偏移 179）。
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
         * 1.19.3 点位表（2026-10-29 扫描确认）。
         *
         * 该版本**点位整体重排**：
         * - 1.19.2 的 navCaller `у`(U+0443) 已无调用点（校验报 `no call site`），
         *   结构发现给出新值 `Ɏ`(U+024E)，调用点 1 处；
         * - 层级 A 三点同样重排，`Ϳ`(U+037F) 方法名与 id getter **未变**；
         * - 索引 25993 个方法（1.19.2 为 22629）。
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
         * 1.19.3（Steam 渠道）的**标题栏**点位，由结构发现实测得到。
         *
         * 采信依据：本机 8 次会话的 `titlebar: 发现成功 …` 结果完全一致，
         * 且 2026-11-05 用 [TitlebarDiscovery.discover] 对同一工件（`app\ffmpeg-x64.dll`，
         * 111,314,231 字节）复跑，得到 `inClass` / 6 个有序兄弟 / `quickIndex=4` / control 三处签名。
         *
         * 命中本表时**完全跳过 111 MB 工件的全量扫描**（实测省 1.2~1.9 s）。
         * 表只对**同一工件**（`artifactSize` 相等）生效：同版本号但重新打包的工件
         * （MS 渠道、热修包）大小不同，会退回结构发现，不会用错点位。
         */
        val TITLEBAR_V1_19_3 =
            TitlebarPoint(
                artifactSize = 111_314_231L,
                inClass = "androidx/compose/ui/ઈ",
                control =
                    TitlebarDiscovery.HostMethod(
                        owner = "com/xuncorp/voxzen/ui/component/ԩ",
                        name = "Ϳ",
                        descriptor = TitlebarDiscovery.CAPTION,
                    ),
                entries =
                    listOf(
                        "androidx/compose/ui/Ǯ",
                        "androidx/compose/ui/Ԇ",
                        "androidx/compose/ui/ҫ",
                        "androidx/compose/ui/ݕ",
                        "androidx/compose/ui/ϫ",
                        "androidx/compose/ui/ݏ",
                    ).map { owner ->
                        TitlebarDiscovery.HostMethod(owner, "Ϳ", "(Landroidx/compose/runtime/Composer;I)V")
                    },
                quickIndex = 4,
            )

        /**
         * 未知版本的回退表：取**最新已测**点位。
         *
         * 宿主小版本升级常常不改混淆名，沿用最近一次实测值的命中率高于任何猜测。
         * 但**高版本也可能整体重排**（1.19.3 就是如此），
         * 因此携带这些点位的注册路径必须先经运行时校验
         * （[HostPointResolver.verifyUniqueCallSite] / [HostPointResolver.verifyTopLevel]）：
         * 校验不过就放弃该点位并降级 —— 不允许「试一下能不能用」。
         */
        val FALLBACK: HostHookPoints = V1_19_3

        /**
         * 已实测的 1.19.x 小版本 → 点位表。
         *
         * 只收录**实际扫描确认过**的版本。其余（含 1.19.0 / 1.19.1）
         * 一律走 [FALLBACK] 加运行时校验：navCaller 可由结构发现自动纠正，
         * 层级 A 若角色校验不过则退回层级 B，不会静默用错点位。
         */
        private val MINOR_TABLE: Map<Int, HostHookPoints> =
            mapOf(
                2 to V1_19_2,
                3 to V1_19_3,
            )

        /**
         * 按宿主版本选取点位表。
         *
         * 命中 [MINOR_TABLE] 返回对应表；其余情况返回 [FALLBACK]。
         */
        fun forVersion(raw: String?): HostHookPoints {
            val v = HostVersion.parse(raw)
            if (v.size >= 3 && v[0] == 1 && v[1] == 19) {
                MINOR_TABLE[v[2]]?.let { return it }
            }
            return FALLBACK
        }

        /**
         * 这个版本号是否**已实测过**。
         *
         * 命中表示静态表可信，走**零扫描**路径（不建字节码索引）——
         * 这是保证既有用户启动开销不变的关键：1.19.2 与 1.19.3 都走这条路径。
         *
         * 未命中（含 1.19.0 / 1.19.1、两段式版本号、无法解析的串）会先建索引校验，
         * 代价约 1.4 秒，但能自动纠正失效点位。
         */
        fun isTested(raw: String?): Boolean {
            val v = HostVersion.parse(raw)
            return v.size >= 3 && v[0] == 1 && v[1] == 19 && MINOR_TABLE.containsKey(v[2])
        }

        /** 表标识，写进日志用于确认选中的是哪张表。 */
        fun labelOf(points: HostHookPoints): String =
            when (points) {
                V1_19_2 -> "1.19.2"
                V1_19_3 -> "1.19.3"
                else -> "unknown"
            }

        /**
         * 已测版本的**工件指纹**：宿主 jar 的字节数。
         *
         * 只收录真正量过的版本；`null` 表示「这个版本只验证过版本号」，
         * 维持旧行为（不做工件比对）。用大小而不是散列：工件有 111 MB，
         * 启动路径上不能为了校验去算哈希。
         */
        fun expectedArtifactSize(raw: String?): Long? =
            when (forVersion(raw)) {
                V1_19_3 -> TITLEBAR_V1_19_3.artifactSize
                else -> null
            }

        /**
         * 静态点位是否**对这台宿主**可信：版本已实测，且（有指纹时）工件大小一致。
         *
         * 版本号相同但工件不同（其它渠道、热修包）时返回 false，调用方必须退回
         * 「建索引 + 运行时校验」这条慢路径，而不是继续用静态值。
         */
        fun trustedForThisHost(
            raw: String?,
            artifactSize: Long?,
        ): Boolean {
            if (!isTested(raw)) return false
            val expected = expectedArtifactSize(raw) ?: return true
            return artifactSize != null && artifactSize == expected
        }

        /**
         * 已测工件的**标题栏**点位；工件大小对不上时返回 null。
         *
         * 命中即可完全跳过宿主工件的全量扫描（本机实测 1.2~1.9 秒）。
         */
        fun titlebarFor(
            raw: String?,
            artifactSize: Long?,
        ): TitlebarPoint? {
            if (!isTested(raw)) return null
            val v = HostVersion.parse(raw)
            if (v.size < 3 || v[0] != 1 || v[1] != 19 || v[2] != 3) return null
            val point = TITLEBAR_V1_19_3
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
) {
    /** 还原成结构发现的产物，交给 [TitlebarHost] 走同一条绑定路径。 */
    fun sites(): TitlebarDiscovery.Sites =
        TitlebarDiscovery.Sites(
            inClass = inClass,
            control = control,
            entries = entries,
            quick = entries.getOrElse(quickIndex) { entries.last() },
            quickIndex = quickIndex,
        )
}
