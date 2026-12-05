// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.core

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb

/**
 * 宿主 SaltUI 主题里与插件配色相关的一组取值。
 *
 * 单独抽成纯数据是为了可测：真正的取值在 `SaltThemeAccess.kt` 里读，
 * 这里是「宿主主题 → 插件色板」的映射函数的入参，单测可以构造任意组合，
 * 不需要跑起宿主运行时。
 *
 * @param dark 宿主当前是否深色主题（`SaltTheme.configs.darkTheme`）
 * @param materialName `SaltTheme.material.type` 的名字，1.20.0 起是 `None` / `BlurryGlass` /
 *   `Acrylic` / `Mica` / `Premium`
 * @param cornerDp 宿主的卡片圆角（`SaltTheme.dimens.corner`），只用于诊断日志
 */
internal data class SaltTokens(
    val dark: Boolean,
    val materialName: String,
    val highlight: Color,
    val onHighlight: Color,
    val text: Color,
    val subText: Color,
    val background: Color,
    val subBackground: Color,
    val popup: Color,
    val stroke: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val cornerDp: Float,
)

/**
 * 宿主 SaltUI 是否可用。
 *
 * 判据是 `com.moriafly.salt.ui.SaltTheme` 能否被宿主类加载器找到：
 * 1.20.0 起宿主内置完整未混淆的 SaltUI 3.1.0（`com.moriafly.salt` 前缀下 1435 个 class），
 * 1.19.0–1.19.3 只有 181–198 个被混淆的 `com.moriafly.salt.ui` 下的类，**没有 SaltTheme**。
 *
 * 这个探测刻意放在不引用 SaltUI 类型的文件里：`SaltThemeAccess.kt` 里的
 * `@Composable` 只在 [available] 为 true 时才会被调用，JVM 按指令惰性解析，
 * 因此 1.19.x 上即使插件包里带了 SaltUI 类型引用也不会触发 `NoClassDefFoundError`。
 */
internal object SaltUiProbe {
    private const val THEME_CLASS = "com.moriafly.salt.ui.SaltTheme"

    /** 只报一次，避免每次重组刷日志。 */
    private var reported = false

    val available: Boolean by lazy {
        val found =
            try {
                Class.forName(THEME_CLASS, false, Host::class.java.classLoader)
                true
            } catch (t: Throwable) {
                Diag.log("saltui: 宿主未提供 SaltTheme（${t.javaClass.simpleName}），使用插件自带配色")
                false
            }
        found
    }

    /**
     * 记录一次取到的宿主主题，便于在 diag.log 里核对实际生效的材质与高亮色。
     *
     * `themeMaterial` 是 `SaltTheme.material.type` 的名字，`hostMaterial` 是 `AppConfig`
     * 判定的窗口材质：两者在 1.20.0 实测**不一致**（主题报 `None`、窗口是 `Premium`），
     * 记在一起才好判断配色到底按哪套走。
     */
    fun report(
        tokens: SaltTokens,
        hostMaterial: HostMaterial,
    ) {
        if (reported) return
        reported = true
        val details =
            "dark=${tokens.dark} themeMaterial=${tokens.materialName} windowMaterial=$hostMaterial " +
                "highlight=${tokens.highlight.toArgbHex()} text=${tokens.text.toArgbHex()} " +
                "subText=${tokens.subText.toArgbHex()} subBackground=${tokens.subBackground.toArgbHex()} " +
                "corner=${tokens.cornerDp}dp"
        Diag.log("saltui: 已接入宿主主题 $details")
    }
}

private fun Color.toArgbHex(): String = "#%08X".format(toArgb())

/**
 * 用宿主 SaltUI 主题色修正插件色板。
 *
 * **取值边界**（2026-12-05 实机取证，1.20.0 + Premium 窗口材质）：在插件的替换体与侧栏
 * 位置读 `SaltTheme`，`material` 报 `None`、`subBackground` 是 `#08FFFFFF`（8% 白）——
 * 宿主没有在这一层提供 `MaterialSource` 材质上下文，它的卡片底色是留给自己的模糊层用的，
 * 离开那层就几乎全透。所以这里刻意只取**不透明且语义明确**的那几项：
 *
 * 1. 材质档位仍由 `AppConfig` 判定（见 [HostMaterial]），SaltTheme 的材质名只进日志；
 * 2. 卡片 / 浮层 / 描边仍用插件验证过的配方（[saltPalette]），不采用宿主的半透明底；
 * 3. 正文、次级文字、强调色（宿主会跟随系统强调色）与成功/警告/错误语义色取自 SaltTheme，
 *    界面因此与宿主同一套色，又不会因为缺了宿主那层模糊而掉对比度。
 *
 * @param tokens 宿主主题取值
 * @param material `AppConfig` 判定的窗口材质
 * @param forceOpaque 替换体组合中途抛异常时强制不透明（看门狗置位）
 */
internal fun hostPalette(
    tokens: SaltTokens,
    material: HostMaterial,
    forceOpaque: Boolean,
): Palette {
    val base = saltPalette(tokens.dark, material, forceOpaque)
    // 宿主的次级色偏淡（浅色是 #8C8C8C，深色是 75% 白），叠在半透明卡片上更难看清，
    // 浅色尤其明显。往正文色方向推一档，浅色推得多、深色推得少；两级都用实色，
    // 宿主的 subText 在深色下带 alpha，直接沿用会在材质底上再淡一层。
    val secondaryWeight = if (tokens.dark) 0.34f else 0.52f
    // 深色下宿主的正文色与次级色几乎同色（#EBEEF1 / #E1E6EB），插值插不出层级，
    // 所以三级改由次级色向底色退一档：两种主题都保留「次级比三级明显」的层次。
    val mutedFade = if (tokens.dark) 0.16f else 0.22f
    val mutedAnchor = if (tokens.dark) Color(0xFF1A1A1A) else Color(0xFFF5F5F5)
    val secondary = lerp(tokens.subText, tokens.text, secondaryWeight).copy(alpha = 1f)
    return base.copy(
        text = tokens.text,
        textSecondary = secondary,
        textTertiary = lerp(secondary, mutedAnchor, mutedFade).copy(alpha = 1f),
        accent = tokens.highlight,
        accentOn = tokens.onHighlight,
        accentSoft = tokens.highlight.copy(alpha = 0.16f),
        saltBlue = tokens.highlight,
        ok = tokens.success,
        warn = tokens.warning,
        error = tokens.error,
    )
}
