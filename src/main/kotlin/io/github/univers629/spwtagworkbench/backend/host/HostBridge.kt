// SPDX-FileCopyrightText: 2026 salt-workshop contributors
// SPDX-License-Identifier: GPL-3.0-only

package io.github.univers629.spwtagworkbench.backend.host

import io.github.univers629.spwtagworkbench.core.Diag
import io.github.univers629.spwtagworkbench.core.PluginEnv
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * 播放状态信号。
 *
 * 由扩展点（宿主回调）写入，后端只读。放在后端而不是 UI 层，
 * 是为了让「写前释放播放」这条硬约束不依赖任何界面组件。
 */
object PlaybackSignal {
    @Volatile
    var isPlaying: Boolean = false

    @Volatile
    var currentId: String = ""

    @Volatile
    var currentPath: String = ""
}

/**
 * 宿主交互层。
 *
 * **全项目唯一允许反射的地方。** 其余模块只调这里的函数。
 * 三件事：写前释放播放、写后刷新音乐库、写后重载当前歌曲歌词。
 */
object HostBridge {
    private const val REPO_SERVICE = "com.xuncorp.voxzen.service.RepoService"
    private const val PLAYBACK_CONTROLLER = "com.xuncorp.voxzen.service.PlaybackController"
    private const val PLAYBACK_SERVICE = "com.xuncorp.voxzen.service.PlaybackService"
    private const val LYRICS_LOADER = "com.xuncorp.voxzen.service.PlaybackLyricsLoader"
    private const val MEDIA_ITEM = "com.xuncorp.pisces.PiscesMediaItem"

    // ── 反射缓存 ─────────────────────────────────────────────────────────────
    //
    // 宿主这些单例与方法此前每次调用都重新 `Class.forName` + `getMethod`：
    // 首次会触发宿主类加载/链接（磁盘 I/O），而这条路径会被点击处理器（倍速）
    // 与每次播放开始走到。缓存按「类」与「类#方法(参数)」键控，
    // 生命周期与插件一致 —— 插件类加载器一换，缓存随之重建，不会跨宿主版本复用。
    //
    // 失败也记一次就够：反复失败的调用只会刷日志，不能变成静默的 `null`。

    private val singletonCache = ConcurrentHashMap<String, Any>()
    private val methodCache = ConcurrentHashMap<String, Method>()
    private val failedKeys = ConcurrentHashMap.newKeySet<String>()

    /** 宿主单例（`…PlaybackController.INSTANCE` 这类）；失败返回 null 并记一次日志。 */
    private fun singleton(className: String): Any? {
        singletonCache[className]?.let { return it }
        if (className in failedKeys) return null
        val loader = HostBridge::class.java.classLoader
        return try {
            val instance = Class.forName(className, false, loader).getField("INSTANCE").get(null)
            if (instance == null) {
                failedKeys += className
                null
            } else {
                singletonCache[className] = instance
                instance
            }
        } catch (t: Throwable) {
            failedKeys += className
            Diag.log(
                "reflect: $className.INSTANCE 不可用（${t.javaClass.simpleName}: ${t.message.orEmpty().take(80)}）",
            )
            null
        }
    }

    /** 缓存反射方法；失败日志带完整签名，便于判断是「改名」还是「参数变了」。 */
    private fun method(
        target: Any,
        name: String,
        vararg params: Class<*>,
    ): Method? {
        val key = "${target.javaClass.name}#$name(${params.joinToString(",") { it.name }})"
        methodCache[key]?.let { return it }
        if (key in failedKeys) return null
        return try {
            target.javaClass.getMethod(name, *params).also { methodCache[key] = it }
        } catch (t: Throwable) {
            failedKeys += key
            Diag.log("reflect: 找不到 $key（${t.javaClass.simpleName}）")
            null
        }
    }

    /**
     * 写入前释放宿主对目标文件的占用。
     *
     * 宿主持有正在播放文件的解码句柄，直接改会在写一半时失败或损坏。
     * 只暂停、不碰引擎本身（宿主自己的 BASS 不归插件管）。
     *
     * @return 是否已安全（不需要暂停，或暂停后确认停止播放）
     */
    fun releasePlaybackFor(
        targetPath: String,
        waitMs: Long = 700L,
    ): Boolean {
        val target = normalize(targetPath)
        if (target.isEmpty()) return false

        // 只认路径：不是正在播的这首就不打断播放
        val playingThis =
            PlaybackSignal.currentPath.isNotEmpty() &&
                normalize(PlaybackSignal.currentPath) == target

        if (!playingThis) return true

        val paused = pause()
        if (!paused) {
            // 暂停失败也要给一次机会：有些版本解码句柄与播放状态无关
            Diag.log("release: pause() 未成功，仍继续尝试写入 $target")
            return false
        }

        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            if (!PlaybackSignal.isPlaying) {
                Diag.log("release: 已暂停，放行写入")
                return true
            }
            try {
                Thread.sleep(40L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        Diag.log("release: 等待暂停超时（${waitMs}ms），仍尝试写入")
        return false
    }

    /**
     * 设置宿主播放倍速。
     *
     * 点位：`PlaybackController.changeSpeed(float)`。插件 API 未暴露倍速，
     * 打轴需要降速精确定位，所以走反射。
     *
     * @return 是否成功；失败时调用方应保持原倍速显示
     */
    fun setPlaybackSpeed(speed: Float): Boolean {
        val controller = playbackControllerOrNull() ?: return false
        val change = method(controller, "changeSpeed", java.lang.Float.TYPE) ?: return false
        return runCatching {
            change.invoke(controller, speed)
            Diag.log("speed: 已设为 $speed")
            true
        }.getOrElse { t ->
            // invoke 的异常被包在 InvocationTargetException 里：取 cause 才是宿主真正的报错
            val cause = t.cause ?: t
            Diag.log("speed: changeSpeed 失败 ${cause.javaClass.simpleName}: ${cause.message.orEmpty().take(80)}")
            false
        }
    }

    /** 取 PlaybackController 单例；失败返回 null（原因见 [singleton] 的日志）。 */
    private fun playbackControllerOrNull(): Any? = singleton(PLAYBACK_CONTROLLER)

    /**
     * 释放宿主的音频引擎（写盘前必须先做）。
     *
     * 引擎不释放时，宿主持有正在播放文件的解码句柄，删除/改名会失败或写坏。
     *
     * 点位顺序（2026-12-05 在 1.19.0～1.20.0 五个工件上实测）：
     *
     * 1. `PlaybackController.releaseAudioEngine()V` —— 五版都在。
     * 2. `PlaybackService.releaseAudioEngine()V` —— 1.19.x 在；**1.20.0 起改成 suspend**
     *    （描述符多一个 `Continuation` 参数），所以必须按「参数个数为 0」挑选，
     *    直接 `getMethod("releaseAudioEngine")` 会抛 `NoSuchMethodException`。
     *
     * @return 是否已释放；两条路都不通时返回 false，由调用方决定是否继续写盘。
     */
    fun releaseAudioEngine(): Boolean {
        val controller = playbackControllerOrNull()
        if (controller == null) {
            Diag.log("releaseEngine: PlaybackController 不可用")
            return false
        }
        invokeRelease(controller, "PlaybackController")?.let { return it }

        val service = fieldOfType(controller, PLAYBACK_SERVICE)
        if (service == null) {
            Diag.log("releaseEngine: 找不到 PlaybackService 实例")
            return false
        }
        return invokeRelease(service, "PlaybackService") ?: false
    }

    /**
     * 调一次无参 `releaseAudioEngine()`。
     *
     * @return 成功或失败；**该类型上没有无参版本**时返回 null，让调用方换下一个点位。
     */
    private fun invokeRelease(
        target: Any,
        owner: String,
    ): Boolean? {
        val release =
            target.javaClass.methods.firstOrNull { it.name == "releaseAudioEngine" && it.parameterCount == 0 }
        if (release == null) {
            val others =
                target.javaClass.methods
                    .filter { it.name == "releaseAudioEngine" }
                    .joinToString { "${it.parameterCount} 参" }
            Diag.log("releaseEngine: $owner 上没有无参 releaseAudioEngine()（同名方法：$others）")
            return null
        }
        return try {
            release.invoke(target)
            Diag.log("releaseEngine: 已释放音频引擎（$owner）")
            true
        } catch (t: Throwable) {
            // invoke 的异常被包在 InvocationTargetException 里：取 cause 才是宿主真正的报错
            val cause = t.cause ?: t
            Diag.log(
                "releaseEngine: $owner.releaseAudioEngine 异常 " +
                    "${cause.javaClass.simpleName}: ${cause.message.orEmpty().take(80)}",
            )
            false
        }
    }

    /**
     * 主动查询宿主是否在播放。
     *
     * `PlaybackExtensionPoint.onIsPlayingChanged` 只在**状态变化**时回调，
     * 而宿主不重放初始状态：插件在歌曲播放途中被启用时永远收不到第一个 `true`，
     * 界面就一直是暂停态。1.20.0 起 API 提供了 `WorkshopApi.playback.isPlaying()`
     * （`@SinceApi("1.20.0", "0.1.0-dev24")`）用来补这个缺口。
     *
     * 1.19.x 的宿主没有这个方法，直接调用会抛 `NoSuchMethodError`（Error 而非异常），
     * 因此**先判版本**再调用；判据之外的异常也吞掉，这里只用于初始化对表。
     *
     * @return 宿主报告的播放状态；目标版本不支持或查询失败时为 null（调用方保持原状）
     */
    fun isPlayingNow(): Boolean? {
        if (!HostVersion.atLeast(PluginEnv.hostVersion, 1, 20)) return null
        val playback =
            try {
                com.xuncorp.spw.workshop.api.WorkshopApi.playback
            } catch (t: Throwable) {
                Diag.log("isPlaying: 取 WorkshopApi.playback 失败 ${t.javaClass.simpleName}")
                return null
            }
        return try {
            playback.isPlaying()
        } catch (t: Throwable) {
            Diag.log("isPlaying: 查询失败 ${t.javaClass.simpleName} ${t.message.orEmpty().take(60)}")
            null
        }
    }

    private fun pause(): Boolean {
        val playback =
            try {
                com.xuncorp.spw.workshop.api.WorkshopApi.playback
            } catch (t: Throwable) {
                Diag.log("release: 取 WorkshopApi.playback 失败 ${t.javaClass.simpleName}")
                return false
            }
        try {
            playback.pause()
            Diag.log("release: 已请求 pause()")
            return true
        } catch (t: Throwable) {
            Diag.log("release: pause() 抛异常 ${t.javaClass.simpleName} ${t.message.orEmpty().take(60)}")
            return false
        }
    }

    /**
     * 让宿主重读音乐库：歌单条目与列表里的元数据刷新。
     *
     * @return 是否成功触发
     */
    fun refreshLibrary(reason: String): Boolean {
        val instance =
            singleton(REPO_SERVICE) ?: run {
                Diag.log("refresh: $REPO_SERVICE 不可用（无 INSTANCE 或类不存在）")
                return false
            }
        val rebuild =
            method(instance, "rebuildMusicLibrary") ?: run {
                Diag.log("refresh: $REPO_SERVICE 无 rebuildMusicLibrary()，可用=${instance.javaClass.methods.joinToString { it.name }}")
                return false
            }
        try {
            rebuild.invoke(instance)
            Diag.log("refresh: 已触发音乐库重读（$reason）")
            return true
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            Diag.log("refresh: rebuildMusicLibrary 异常 ${cause.javaClass.simpleName} ${cause.message.orEmpty().take(60)}")
            return false
        }
    }

    /**
     * 重载**当前播放歌曲**的歌词。
     *
     * 只刷新音乐库不会让当前播放的歌词重读：
     * 歌词在加载时被缓存，必须显式触发 loader 的 reload。
     *
     * 链路：PlaybackController.INSTANCE → 字段(PlaybackService) → 字段(PlaybackLyricsLoader) → reload(String)
     */
    fun reloadLyrics(songId: String): Boolean {
        if (songId.isEmpty()) {
            Diag.log("lyrics-reload: 缺少歌曲 id，跳过")
            return false
        }
        val loader = findLyricsLoader()
        if (loader == null) {
            Diag.log("lyrics-reload: 未取得 PlaybackLyricsLoader")
            return false
        }
        val method =
            try {
                loader.javaClass.methods.firstOrNull {
                    it.name == "reload" && it.parameterCount == 1 && it.parameterTypes[0] == String::class.java
                }
            } catch (t: Throwable) {
                null
            }
        if (method == null) {
            Diag.log("lyrics-reload: loader 上没有 reload(String)")
            return false
        }
        try {
            method.invoke(loader, songId)
            Diag.log("lyrics-reload: 已请求重载 id=$songId")
            return true
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            Diag.log("lyrics-reload: reload 异常 ${cause.javaClass.simpleName} ${cause.message.orEmpty().take(60)}")
            return false
        }
    }

    private fun findLyricsLoader(): Any? {
        val loader = HostBridge::class.java.classLoader
        val controller =
            try {
                val clazz = Class.forName(PLAYBACK_CONTROLLER, false, loader)
                clazz.getField("INSTANCE").get(null)
            } catch (t: Throwable) {
                Diag.log("lyrics-reload: 取 PlaybackController.INSTANCE 失败（${t.javaClass.simpleName}）")
                return null
            }
        val service = fieldOfType(controller, PLAYBACK_SERVICE)
        if (service == null) {
            Diag.log("lyrics-reload: PlaybackController 上找不到 PlaybackService 字段")
            return null
        }
        val found = fieldOfType(service, LYRICS_LOADER)
        if (found == null) {
            Diag.log("lyrics-reload: PlaybackService 上找不到 PlaybackLyricsLoader 字段")
        }
        return found
    }

    /** 在对象自身及父类的字段里找指定类型的值。 */
    private fun fieldOfType(
        target: Any,
        typeName: String,
    ): Any? {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            for (field in cls.declaredFields) {
                if (field.type.name != typeName) continue
                try {
                    field.isAccessible = true
                    return field.get(target)
                } catch (t: Throwable) {
                    Diag.log("lyrics-reload: 读字段 ${field.name} 失败（${t.javaClass.simpleName}）")
                }
            }
            cls = cls.superclass
        }
        return null
    }

    /**
     * 让宿主切到指定曲目并开始播放。
     *
     * 照抄宿主自己的播放路径（`androidx/compose/ui/fc`）：
     *
     * ```
     * PlaybackController.INSTANCE.setPlaybackQueue(listOf(item), index)
     * PlaybackController.INSTANCE.prepare()
     * PlaybackController.INSTANCE.play()
     * ```
     *
     * 第 6 个参数是**完整路径**：宿主 `Track → PiscesMediaItem` 转换里
     * `Vri.fromPath(Track.getPath())` 保留的是完整路径字符串，
     * `getName` 只是从中取文件名用于显示，不参与播放。
     *
     * **必须主线程调用**，且设完不要立刻回读当前曲目（命令是异步投递的）。
     *
     * @param path 曲目完整路径
     * @return 是否已成功投递
     */
    fun playTrack(
        id: String,
        title: String,
        artist: String,
        album: String,
        albumArtist: String,
        path: String,
    ): Boolean {
        if (id.isEmpty() && path.isEmpty()) {
            Diag.log("play-track: 缺少 id 与 path，跳过")
            return false
        }
        val loader = HostBridge::class.java.classLoader
        val controller =
            try {
                Class.forName(PLAYBACK_CONTROLLER, false, loader).getField("INSTANCE").get(null)
            } catch (t: Throwable) {
                Diag.log("play-track: 取 PlaybackController.INSTANCE 失败（${t.javaClass.simpleName}）")
                return false
            }

        val item =
            try {
                val itemCls = Class.forName(MEDIA_ITEM, false, loader)
                // 只有这一个 6 参数构造器，没有单参数重载
                val ctor = itemCls.getConstructor(*Array(6) { String::class.java })
                ctor.newInstance(id, title, artist, album, albumArtist, path)
            } catch (t: Throwable) {
                val cause = t.cause ?: t
                Diag.log("play-track: 构造 PiscesMediaItem 失败 ${cause.javaClass.simpleName} ${cause.message.orEmpty().take(80)}")
                return false
            }

        return try {
            // 宿主序列：setPlaybackQueue(list, index) → prepare() → play()
            controller.javaClass
                .getMethod("setPlaybackQueue", java.util.List::class.java, Int::class.javaPrimitiveType)
                .invoke(controller, listOf(item), 0)
            Diag.log("play-track: 已设队列 id=$id path=$path")
            runCatching { controller.javaClass.getMethod("prepare").invoke(controller) }
                .onFailure { t -> Diag.log("play-track: prepare() 失败 ${t.javaClass.simpleName}") }
            runCatching { controller.javaClass.getMethod("play").invoke(controller) }
                .onFailure { t -> Diag.log("play-track: play() 失败 ${t.javaClass.simpleName}") }
            Diag.log("play-track: 已请求 prepare+play")
            true
        } catch (t: Throwable) {
            val cause = t.cause ?: t
            Diag.log("play-track: setPlaybackQueue 异常 ${cause.javaClass.simpleName} ${cause.message.orEmpty().take(80)}")
            false
        }
    }

    private fun normalize(path: String): String = path.replace('/', '\\').trim().lowercase()
}
