// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

@file:OptIn(androidx.compose.runtime.InternalComposeApi::class)

package io.github.univers629.spwtagworkbench.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composer
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.currentComposer
import androidx.compose.ui.Modifier
import com.xuncorp.spw.workshop.api.hook.UiHookCall
import io.github.univers629.spwtagworkbench.backend.host.HostPointResolver
import io.github.univers629.spwtagworkbench.core.Diag
import io.github.univers629.spwtagworkbench.core.LayerTitlebarInset
import io.github.univers629.spwtagworkbench.router.ShellState
import java.lang.reflect.Method

/**
 * 把宿主原来的内容区容器（Salt Layer）方法转回去。
 *
 * `replaceComposable` 只把调用换成插件的替换体，宿主原本要画的内容要靠这个转发补回来：
 * 原方法是 `static` 的 Composable，参数依次是 `Modifier`、`boolean`、`Function3`、
 * `Composer` 与两个 changed mask（传 0，与调用点一致）。
 */
internal class LayerForwarder private constructor(
    private val method: Method,
) {
    fun render(
        modifier: Modifier,
        decoration: Boolean,
        content: Any,
        composer: Composer,
    ) {
        method.invoke(null, modifier, decoration, content, composer, 0, 0)
    }

    companion object {
        /** 解析失败返回 null：拿不到转发方法就不能接管这一层，否则宿主内容区会空白。 */
        fun resolve(site: HostPointResolver.LayerSite): LayerForwarder? =
            runCatching {
                val loader = LayerForwarder::class.java.classLoader
                val owner = Class.forName(site.ownerInternal.replace('/', '.'), false, loader)
                val function3 = Class.forName("kotlin.jvm.functions.Function3", false, loader)
                val method =
                    owner.getDeclaredMethod(
                        site.methodName,
                        Modifier::class.java,
                        Boolean::class.javaPrimitiveType,
                        function3,
                        Composer::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    )
                method.isAccessible = true
                LayerForwarder(method)
            }.onFailure { t ->
                Diag.log("layer: 转发方法解析失败 ${t.javaClass.simpleName}: ${t.message.orEmpty().take(120)}")
            }.getOrNull()
    }
}

/**
 * 内容区容器的替换体：宿主内容 + 插件界面同层。
 *
 * 与 [HostPassthrough]（替换 `AppNavigation`）的区别：这一层是宿主渲染**任何**页面
 * （工作台、设置页、模组管理）都要经过的容器，宿主重新组合页面时不会丢弃它，
 * 因此 `hostContentTakenOver` 不会在启动约 2 秒后掉回 false —— 透明页面与窗口材质
 * 的判据因此始终成立。
 *
 * 宿主内容仍然只由 [RetainedHostContent] 转发与隐身，插件界面叠在其上；
 * 两者顺序不可交换，否则宿主内容会盖住插件界面。
 */
@Composable
internal fun LayerHost(
    call: UiHookCall,
    forwarder: LayerForwarder,
) {
    // 看门狗据此区分「宿主没调用替换体」与「调用了但组合中途抛异常」。
    ShellState.replaceInvocations += 1

    // 声明宿主内容由本层接管：透明页面与材质的唯一判据。
    DisposableEffect(Unit) {
        ShellState.hostContentTakenOver = true
        Diag.log("material: layer 已接管（展开时隐藏宿主内容）")
        onDispose {
            ShellState.hostContentTakenOver = false
            Diag.log("material: layer 不再接管（宿主恢复自绘）")
        }
    }

    Box(Modifier.fillMaxSize()) {
        val args = call.arguments
        if (args.size < 3) {
            Diag.log("layer: 参数数量异常 ${args.size}，跳过宿主内容转发")
        } else {
            RetainedHostContent(hidden = ShellState.onScreen) {
                forwarder.render(
                    modifier = args[0] as? Modifier ?: Modifier,
                    decoration = args[1] as? Boolean ?: false,
                    content = requireNotNull(args[2]) { "layer content 为空" },
                    composer = currentComposer,
                )
            }
        }
        // 宿主标题栏压在内容区顶部（窗口按钮 + 拖动区）：插件界面从标题栏之下开始。
        // 这里用 layer 自己的让位（比层级 A 侧栏窄），过大会在标题栏下多出一段空白。
        Box(Modifier.fillMaxSize().padding(top = LayerTitlebarInset)) {
            PluginOverlay()
        }
    }
    // 存活标记放在最后：整个组合体走完才置位，中途抛异常则不置位。
    SideEffect { ShellState.replaceAlive = true }
}
