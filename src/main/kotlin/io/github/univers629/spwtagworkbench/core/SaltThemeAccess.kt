// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

@file:OptIn(UnstableSaltUiApi::class)

package io.github.univers629.spwtagworkbench.core

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import com.moriafly.salt.ui.SaltTheme
import com.moriafly.salt.ui.UnstableSaltUiApi

/**
 * 读宿主 SaltUI 主题，映射成插件色板；宿主没有 SaltUI 时返回 null。
 *
 * **这是全工程唯一引用 SaltUI 类型的文件。** 1.19.x 宿主只有被混淆的
 * `com.moriafly.salt.ui` 下的 181–198 个 class（没有 `SaltTheme`），
 * 所以调用方必须先过 [SaltUiProbe.available]；本文件里的 `SaltTheme.xxx`
 * 只在那个守卫为 true 时才会执行，JVM 按指令惰性解析，不会在 1.19.x 上
 * 触发 `NoClassDefFoundError`。
 *
 * 取的是「宿主此刻真正生效」的主题：宿主把 `SaltTheme.configs/colors/material/dimens`
 * 放在 CompositionLocal 里，插件界面作为宿主组合树的一部分，直接读就能拿到同一份取值
 * （含系统强调色）。但**材质档位不用它** —— 1.20.0 实测这一层报 `None`，
 * 原因见 [hostPalette] 的注释。
 *
 * @param material `AppConfig` 判定的窗口材质，由调用方传入
 * @param forceOpaque 替换体组合中途抛异常时强制不透明（看门狗置位）
 * @return 宿主色板；宿主未内置 SaltUI 时为 null，调用方回退 `saltPalette`
 */
@Composable
internal fun rememberSaltThemePalette(
    material: HostMaterial,
    forceOpaque: Boolean,
): Palette? {
    if (!SaltUiProbe.available) return null

    val configs = SaltTheme.configs
    val colors = SaltTheme.colors
    val themeMaterial = SaltTheme.material
    val dimens = SaltTheme.dimens

    val tokens =
        SaltTokens(
            dark = configs.isDarkTheme,
            materialName = themeMaterial.type.name,
            highlight = colors.highlight,
            onHighlight = colors.onHighlight,
            text = colors.text,
            subText = colors.subText,
            background = colors.background,
            subBackground = colors.subBackground,
            popup = colors.popup,
            stroke = colors.stroke,
            success = colors.success,
            warning = colors.warning,
            error = colors.error,
            cornerDp = dimens.corner.value,
        )

    return remember(tokens, material, forceOpaque) {
        SaltUiProbe.report(tokens, material)
        hostPalette(tokens, material, forceOpaque)
    }
}
