package ru.queuejw.lumetro.ai

import android.app.Notification
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject
import ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 系统感知模块（sense）：把可直接向系统读取的状态聚合给 AI，作为"眼睛(OCR)"之外的
 * 第二路感知。核心用途是让 AI 判断"是否真的在播放"——媒体播放态必须读系统真实
 * PlaybackState，绝不能靠通知栏文字里有没有"暂停"两字来猜（v166 的误判根因）。
 *
 * 数据分两类：
 * - 媒体态：无障碍服务监听通知栏，从通知 extras 取 MediaSession.TOKEN，构造
 *   MediaController 读真实 playbackState；注册 callback 让播放/暂停变化实时更新。
 * - 即时态：时间/亮度/电量/Wi-Fi/音量/前台应用，读时现取系统 API，零缓存。
 *
 * 全部在默认进程内完成，不调用模型、零 token 成本。
 */
object SystemSense {

    @Volatile
    private var media: MediaState? = null
    @Volatile
    private var controller: MediaController? = null

    /** 播放态/暂停态变化时由系统回调，实时刷新缓存，不依赖通知文字刷新频率。 */
    private val mediaCb = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            val st = state ?: return
            val cur = media ?: return
            media = cur.copy(playing = activeState(st.state), ts = System.currentTimeMillis())
        }
    }

    data class MediaState(
        val pkg: String,
        val title: String,
        val playing: Boolean,
        val narration: String,
        val ts: Long,
    ) {
        // 播放中通知常驻且 callback 持续刷新 ts；2 分钟无更新才视为会话失效。
        fun stale(now: Long = System.currentTimeMillis()) = now - ts > 120_000L
    }

    private fun activeState(s: Int): Boolean = when (s) {
        PlaybackState.STATE_PLAYING,
        PlaybackState.STATE_BUFFERING,
        PlaybackState.STATE_FAST_FORWARDING,
        PlaybackState.STATE_REWINDING,
        PlaybackState.STATE_SKIPPING_TO_NEXT,
        PlaybackState.STATE_SKIPPING_TO_PREVIOUS -> true
        else -> false
    }

    /**
     * 由无障碍服务在 TYPE_NOTIFICATION_STATE_CHANGED 时调用。
     * 优先用 MediaSession token 读真实播放态；读不到才退回通知文字兜底。
     */
    fun onNotification(event: AccessibilityEvent, pkg: String?) {
        try {
            // parcelableData 是 API 33 的 getter；低版本走反射读 mParcelableData。
            val n: Notification? = if (Build.VERSION.SDK_INT >= 33) {
                event.parcelableData as? Notification
            } else {
                runCatching {
                    val f = AccessibilityEvent::class.java.getDeclaredField("mParcelableData")
                    f.isAccessible = true
                    f.get(event) as? Notification
                }.getOrNull()
            }
            if (n == null) return
            val extras = n.extras ?: return

            // v167: 正确的 key 是 Notification.EXTRA_MEDIA_SESSION = "android.mediaSession"，
            // 值是 MediaSession.Token。旧代码用 "android.media.session.MediaSession.TOKEN"
            // 是错的，导致永远拿不到 token、只能退回文字猜测——这是误判的根因。
            var token: MediaSession.Token? = if (Build.VERSION.SDK_INT >= 33) {
                extras.getParcelable(Notification.EXTRA_MEDIA_SESSION, MediaSession.Token::class.java)
            } else {
                @Suppress("DEPRECATION")
                extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
            }
            if (token == null) {
                // 兼容个别 ROM 的私有 key。
                token = if (Build.VERSION.SDK_INT >= 33) {
                    extras.getParcelable("android.media.session.MediaSession.TOKEN", MediaSession.Token::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    extras.getParcelable<MediaSession.Token>("android.media.session.MediaSession.TOKEN")
                }
            }
            val isTransport = n.category == Notification.CATEGORY_TRANSPORT
            val texts = mutableListOf<String>()
            event.text?.forEach { texts.add(it?.toString().orEmpty()) }
            val blob = texts.joinToString(" ")
            val hasTransport = blob.contains("暂停") || blob.contains("播放") ||
                blob.contains("上一") || blob.contains("下一") ||
                blob.contains("pause", true) || blob.contains("play", true)
            // 既无 token 又不是媒体类通知，忽略（避免把普通推送缓存进来）。
            if (token == null && !isTransport && !hasTransport) return

            var rTitle = textOf(extras, arrayOf("android.title", "android.title.big")) ?: ""
            var rNarr = textOf(extras, arrayOf(Notification.EXTRA_TEXT, "android.text")) ?: ""
            var playing = false
            var stateRead = false

            val ctx = SidebarAccessibilityService.getInstance()?.applicationContext
            if (token != null && ctx != null) {
                try {
                    var c = controller
                    if (c == null || c.sessionToken != token) {
                        c?.unregisterCallback(mediaCb)
                        c = MediaController(ctx, token)
                        c.registerCallback(mediaCb)
                        controller = c
                    }
                    c.playbackState?.let { st ->
                        stateRead = true
                        playing = activeState(st.state)
                    }
                    // metadata 在 controller 上，不在 PlaybackState。
                    c.metadata?.let { md ->
                        val t = md.getString(MediaMetadata.METADATA_KEY_TITLE)
                        val a = md.getString(MediaMetadata.METADATA_KEY_ARTIST)
                        if (!t.isNullOrBlank()) rTitle = t
                        if (!a.isNullOrBlank()) {
                            rNarr = if (rNarr.isNotBlank()) "$rNarr · $a" else a
                        }
                    }
                } catch (_: Throwable) {
                }
            }

            if (!stateRead) {
                // 兜底（仅当拿不到 PlaybackState）：从通知 action 文案判断。
                // 有"暂停"按钮=正在播放（点它才暂停）；这是次优信号，非首选。
                val actions = (n.actions ?: emptyArray()).joinToString(" ") { a ->
                    a.title?.toString().orEmpty()
                }
                val all = "$blob $actions"
                playing = all.contains("暂停") || all.contains("pause", true) ||
                    ((isTransport || token != null) && !all.contains("播放", true))
            }

            media = MediaState(pkg.orEmpty(), rTitle, playing, rNarr, System.currentTimeMillis())
        } catch (_: Throwable) {
        }
    }

    /** sense 查询时实时复读一次 controller，避免缓存滞后。 */
    private fun refreshFromController() {
        val st = controller?.playbackState ?: return
        val cur = media ?: return
        media = cur.copy(playing = activeState(st.state), ts = System.currentTimeMillis())
    }

    private fun textOf(extras: android.os.Bundle, keys: Array<String>): String? {
        for (k in keys) {
            val v = extras.get(k) ?: continue
            val s = v.toString().trim()
            if (s.isNotBlank()) return s
        }
        return null
    }

    fun clearMedia() {
        media = null
        controller?.unregisterCallback(mediaCb)
        controller = null
    }

    /** 当前媒体态的可读摘要；无媒体或已过期返回空串。 */
    fun mediaSummary(): String {
        refreshFromController()
        val m = media ?: return ""
        if (m.stale()) return ""
        val state = if (m.playing) "正在播放" else "已暂停/未播放"
        val pkgPart = if (m.pkg.isNotBlank()) "（包名 ${m.pkg}）" else ""
        val titlePart = if (m.title.isNotBlank()) "《${m.title}》" else ""
        val narrPart = if (m.narration.isNotBlank()) " · ${m.narration}" else ""
        return "系统媒体状态：$state$pkgPart $titlePart$narrPart"
    }

    /** 供后端 screen_has_playback 复用的强信号：媒体态显示"正在播放"。 */
    fun isPlayingNow(): Boolean {
        refreshFromController()
        val m = media ?: return false
        return !m.stale() && m.playing
    }

    /**
     * 按请求返回系统参数快照。arg 支持逗号分隔的键，或 "all"。
     * 返回与 PhoneControl 一致的结构：ok/cmd/exit/out。
     */
    fun snapshot(arg: String): JSONObject {
        val o = JSONObject()
        try {
            val svc = SidebarAccessibilityService.getInstance()
            val ctx: Context = svc?.applicationContext ?: run {
                o.put("ok", false)
                o.put("error", "无障碍服务未开启，无法读取系统状态")
                return o
            }
            val lines = mutableListOf<String>()
            for (k in parseKeys(arg)) {
                when (k) {
                    "media" -> {
                        val s = mediaSummary()
                        lines.add(if (s.isNotBlank()) s else "系统媒体状态：无活跃媒体会话（未检测到正在播放的应用）")
                    }
                    "time" -> {
                        lines.add("当前时间：" +
                            SimpleDateFormat("yyyy-MM-dd HH:mm:ss E", Locale.CHINA).format(Date()))
                    }
                    "brightness" -> {
                        val b = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
                        val mode = Settings.System.getInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
                        lines.add("屏幕亮度：$b/255${if (mode == 1) "（自动亮度）" else ""}")
                    }
                    "battery" -> {
                        val pct = readBatteryPct(ctx)
                        val plugged = isPlugged(ctx)
                        lines.add("电量：$pct%${if (plugged) "（充电中）" else ""}")
                    }
                    "volume" -> {
                        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                        val cur = am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1
                        val max = am?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: -1
                        val muted = am?.isStreamMute(AudioManager.STREAM_MUSIC) ?: false
                        lines.add("媒体音量：$cur/$max${if (muted) "（静音）" else ""}")
                    }
                    "wifi" -> {
                        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                        val on = wm?.isWifiEnabled ?: false
                        val ssid = try { wm?.connectionInfo?.ssid?.trim('"') ?: "" } catch (_: Throwable) { "" }
                        lines.add("Wi-Fi：${if (on) "开启" else "关闭"}${if (ssid.isNotBlank() && ssid != "0x") " · $ssid" else ""}")
                    }
                    "foreground" -> {
                        val pkg = svc.currentForegroundPackage()
                        lines.add("当前前台应用：${if (pkg.isNotBlank()) pkg else "未知"}")
                    }
                    // v8.30 机制1：点击前二次重定位所需的实时节点清单（零 OCR、毫秒级）。
                    // 直接复用无障碍最近一次【可交互控件·节点清单】注册表，格式与 appendOcrHints
                    // 逐行一致，Python 侧 _flow_nodes 可直接解析；陈旧(>20s)/切包即判不可用。
                    "nodes" -> {
                        val reg = ru.queuejw.lumetro.inspire.lastNodeRegistry
                        val age = System.currentTimeMillis() - ru.queuejw.lumetro.inspire.lastNodeRegistryAt
                        val fg = svc.currentForegroundPackage()
                        val regPkg = ru.queuejw.lumetro.inspire.lastNodeRegistryPkg
                        val stale = age > 20_000L ||
                            (fg.isNotBlank() && regPkg.isNotBlank() && fg != regPkg)
                        if (stale || reg.isEmpty()) {
                            lines.add("【节点清单·实时】无有效节点（陈旧或不可用）")
                        } else {
                            lines.add("【节点清单·实时】rev=$age pkg=$regPkg count=${reg.size}")
                            for (e in reg.take(60)) {
                                val flags = ArrayList<String>(3)
                                if (e.editable) flags.add("editable")
                                if (e.focused) flags.add("focused")
                                if (e.checked) flags.add("checked")
                                val kind = if (flags.isEmpty()) e.cls else e.cls + "," + flags.joinToString(",")
                                val actTag = if (e.actions.isNotEmpty()) ",actions=${e.actions}" else ""
                                lines.add("- N${e.id} ${e.label} @${e.bounds.centerX()},${e.bounds.centerY()} ($kind$actTag)")
                            }
                        }
                    }
                }
            }
            val keys = parseKeys(arg)
            o.put("ok", true)
            o.put("cmd", "sense")
            o.put("exit", 0)
            o.put("out", lines.joinToString("\n").take(if ("nodes" in keys) 6000 else 2000))
        } catch (t: Throwable) {
            o.put("ok", false)
            o.put("error", "系统感知失败：${t.javaClass.simpleName}: ${t.message}")
        }
        return o
    }

    private fun readBatteryPct(ctx: Context): Int = try {
        val intent = ctx.registerReceiver(null,
            android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        if (level >= 0 && scale > 0) level * 100 / scale else -1
    } catch (_: Throwable) { -1 }

    private fun isPlugged(ctx: Context): Boolean = try {
        val intent = ctx.registerReceiver(null,
            android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    } catch (_: Throwable) { false }

    private fun parseKeys(arg: String): List<String> {
        val raw = arg.trim()
        if (raw.isEmpty() || raw.equals("all", true)) {
            return listOf("media", "time", "brightness", "battery", "volume", "wifi", "foreground")
        }
        val known = setOf("media", "time", "brightness", "battery", "volume", "wifi", "foreground", "nodes")
        return raw.split(Regex("[,\\s]+")).map { it.lowercase() }.filter { it in known }
            .ifEmpty { listOf("media") }
    }
}
