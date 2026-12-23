package com.tk.quicksearch

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.os.Build
import android.os.Process
import android.provider.ContactsContract
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.tk.quicksearch.search.deviceSettings.DeviceSetting
import com.tk.quicksearch.search.deviceSettings.DeviceSettingsSearchAlgorithm
import com.tk.quicksearch.search.models.SecondaryRankingSignal
import com.tk.quicksearch.search.utils.FuzzyMatcher
import com.tk.quicksearch.search.utils.SearchQueryContext
import com.tk.quicksearch.search.utils.SearchTextNormalizer
import java.net.URLEncoder
import java.util.Locale

/**
 * Additional local data sources for Lumetro's "全局" tab, using Quick Search (MIT) algorithms.
 * All data stays on-device; no network calls except opening a web search URL on tap.
 */
object QuickSearchSources {

    private val settingCatalog: List<DeviceSetting> = buildSettingCatalog()
    private val preparedSettings = DeviceSettingsSearchAlgorithm.prepareCatalog(settingCatalog)

    @Volatile
    private var shortcutCache: Map<String, ShortcutInfo> = emptyMap()
    @Volatile
    private var shortcutAtMs = 0L

    /** v7.32: 上游 SearchEngine 30 个有 URL 引擎全量 alias + 本地百度，模板统一用 %s 占位。 */
    private val engines = listOf(
        Engine(listOf("g", "ggl", "google", "谷歌"), "Google", "https://www.google.com/search?q=%s", "google.com", true),
        Engine(listOf("cgpt", "chatgpt", "gpt"), "ChatGPT", "https://chatgpt.com/?prompt=%s", "chatgpt.com"),
        Engine(listOf("gmi", "gemini"), "Gemini", "https://gemini.google.com/app?text=%s", "gemini.google.com"),
        Engine(listOf("ppx", "perplexity"), "Perplexity", "https://www.perplexity.ai/search?q=%s", "perplexity.ai"),
        Engine(listOf("gpl", "play", "应用商店"), "Google Play", "https://play.google.com/store/search?q=%s&c=apps", "play.google.com"),
        Engine(listOf("fdr", "fdroid"), "F-Droid", "https://search.f-droid.org/?q=%s", "search.f-droid.org"),
        Engine(listOf("yt", "ytb", "youtube", "油管"), "YouTube", "https://www.youtube.com/results?search_query=%s", "youtube.com"),
        Engine(listOf("mps", "maps", "地图"), "Google Maps", "https://maps.google.com/?q=%s", "maps.google.com"),
        Engine(listOf("wze", "waze"), "Waze", "https://www.waze.com/ul?q=%s", "waze.com"),
        Engine(listOf("grk", "grok"), "Grok", "https://grok.com/?q=%s", "grok.com"),
        Engine(listOf("rdt", "reddit"), "Reddit", "https://www.reddit.com/search/?q=%s", "reddit.com"),
        Engine(listOf("amz", "amazon", "亚马逊"), "Amazon", "https://www.amazon.com/s?k=%s", "amazon.com"),
        Engine(listOf("twt", "x", "推特"), "X", "https://x.com/search?q=%s", "x.com"),
        Engine(listOf("ytm", "ytmusic"), "YouTube Music", "https://music.youtube.com/search?q=%s", "music.youtube.com"),
        Engine(listOf("sfy", "spotify"), "Spotify", "https://open.spotify.com/search/%s", "open.spotify.com"),
        Engine(listOf("cld", "claude"), "Claude", "https://claude.ai/search?q=%s", "claude.ai"),
        Engine(listOf("gdr", "drive", "云盘"), "Google Drive", "https://drive.google.com/drive/u/0/search?q=%s", "drive.google.com"),
        Engine(listOf("gph", "photos", "相册"), "Google Photos", "https://photos.google.com/search/%s", "photos.google.com"),
        Engine(listOf("gai", "aimode"), "AI Mode", "https://www.google.com/search?q=%s&udm=50", "google.com"),
        Engine(listOf("ddg", "duckduckgo", "鸭鸭"), "DuckDuckGo", "https://duckduckgo.com/?q=%s", "duckduckgo.com"),
        Engine(listOf("brv", "brave"), "Brave Search", "https://search.brave.com/search?q=%s", "search.brave.com"),
        Engine(listOf("fbm", "marketplace"), "Facebook Marketplace", "https://www.facebook.com/marketplace/search/?query=%s", "facebook.com"),
        Engine(listOf("yu", "youcom"), "You.com", "https://you.com/search?q=%s", "you.com"),
        Engine(listOf("wki", "wiki", "维基"), "Wikipedia", "https://en.wikipedia.org/w/index.php?search=%s&fulltext=1", "wikipedia.org"),
        Engine(listOf("b", "bng", "bing", "必应"), "Bing", "https://www.bing.com/search?q=%s", "bing.com", true),
        Engine(listOf("stp", "startpage"), "Startpage", "https://www.startpage.com/sp/search?query=%s", "startpage.com"),
        Engine(listOf("tr", "translate", "翻译"), "Google Translate", "https://translate.google.com/?sl=auto&tl=en&text=%s&op=translate", "translate.google.com"),
        Engine(listOf("kgi", "kagi"), "Kagi", "https://kagi.com/search?q=%s", "kagi.com"),
        Engine(listOf("kas", "kagiassistant"), "Kagi Assistant", "https://assistant.kagi.com/?q=%s", "assistant.kagi.com"),
        Engine(listOf("mse", "muse"), "Muse", "https://muse.ai/?q=%s", "muse.ai"),
        Engine(listOf("tcr", "truecaller"), "Truecaller", "https://www.truecaller.com/search/us/%s", "truecaller.com"),
        Engine(listOf("bd", "baidu", "百度"), "百度", "https://www.baidu.com/s?wd=%s", "baidu.com", true),
    )

    private data class Engine(
        val aliases: List<String>,
        val name: String,
        val url: String,
        val host: String,
        val defaultWeb: Boolean = false,
    )

    fun searchSettings(context: Context, query: String, limit: Int): List<QuickSearchBridge.Row> {
        val found = DeviceSettingsSearchAlgorithm.searchPrepared(
            preparedCatalog = preparedSettings,
            queryContext = SearchQueryContext.fromRawQuery(query),
            excludedIds = emptySet(),
            matchingNicknameIds = emptySet(),
            nicknameCache = emptyMap(),
            resultLimit = limit.coerceIn(1, 12),
            enableFuzzyMatching = true,
        )
        return found.map { s ->
            val uri = s.toIntent(context).toUri(Intent.URI_INTENT_SCHEME)
            QuickSearchBridge.Row("SETTING", s.title, s.description ?: "系统设置", "setting:$uri", 300)
        }
    }

    fun searchContacts(context: Context, query: String, limit: Int): List<QuickSearchBridge.Row> {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            return listOf(QuickSearchBridge.Row(
                "PERM", "授予联系人权限以搜索", "点击前往应用权限设置",
                "perm:contacts", 250
            ))
        }
        val qNorm = SearchTextNormalizer.normalizeForSearch(query)
        // v7.39: 中文姓名允许单字检索（如「张」「伟」），英文/数字仍保持 ≥2 字门槛
        val hasCjk = qNorm.any { it.code in 0x3400..0x9FFF || it.code in 0xF900..0xFAFF }
        if (qNorm.length < 2 && !hasCjk) return emptyList()
        val out = ArrayList<Pair<Int, QuickSearchBridge.Row>>(32)
        val proj = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
        )
        // v7.29: sortOrder 不能带 LIMIT（ContentResolver 抛 "Invalid token LIMIT"），上限在循环内控。
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            proj, null, null,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
        )?.use { cur ->
            val iName = cur.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val iNum = cur.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val iId = cur.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val seen = HashSet<Long>()
            var scanned = 0
            while (cur.moveToNext() && scanned++ < 3000) {
                val name = if (iName >= 0) cur.getString(iName) ?: "" else ""
                val num = if (iNum >= 0) cur.getString(iNum)?.trim().orEmpty() else ""
                val id = if (iId >= 0) cur.getLong(iId) else continue
                if (!seen.add(id)) continue
                if (name.isEmpty() && num.isEmpty()) continue
                // v7.39: 中文名走包含/前缀/子序列匹配，避免上游编辑距离对中文噪声过高；
                // 英文/数字保留上游 FuzzyMatcher 容错与号码匹配。
                val nameScore = if (hasCjk) scoreChineseContactName(qNorm, name)
                    else FuzzyMatcher.score(qNorm, SearchTextNormalizer.normalizeForSearch(name))
                val numScore = if (!hasCjk && num.isNotEmpty() && qNorm.any { it.isDigit() })
                    FuzzyMatcher.score(query, num.replace(Regex("[\\s\\-+()]"), "")) else 0
                val best = maxOf(nameScore, numScore)
                if (best < 45) continue
                val dial = "tel:" + num.replace(Regex("[\\s\\-+()]"), "")
                out.add(best to QuickSearchBridge.Row(
                    "CONTACT", name.ifEmpty { num }, num, "contact:$dial", 260 + best
                ))
            }
        }
        return out.sortedByDescending { it.first }.take(limit.coerceIn(1, 8)).map { it.second }
    }

    /** v7.39: 中文联系人名匹配——精确/前缀/包含/顺序子序列，避免编辑距离对中文的高噪声。 */
    @JvmStatic
    fun scoreChineseContactName(query: String, name: String): Int {
        val q = SearchTextNormalizer.compactForSearch(SearchTextNormalizer.normalizeForSearch(query))
        val n = SearchTextNormalizer.compactForSearch(SearchTextNormalizer.normalizeForSearch(name))
        if (q.isEmpty() || n.isEmpty()) return 0
        if (q == n) return 100
        if (n.startsWith(q)) return 96
        if (n.contains(q)) return if (q.length == 1) 86 else 88
        // 顺序子序列：如「张明」→「张小明」、「李雷」→「李雷雷」
        var qi = 0
        var hits = 0
        for (ch in n) {
            if (qi < q.length && ch == q[qi]) {
                qi++
                hits++
            }
        }
        if (qi == q.length) return 74 + (hits * 12) / (n.length + hits)
        // 多字乱序但全部命中（如「伟张」→「张伟」）
        if (q.length >= 2 && q.all { it in n }) return 60
        return 0
    }

    fun searchShortcuts(context: Context, query: String, limit: Int): List<QuickSearchBridge.Row> {
        if (Build.VERSION.SDK_INT < 25) return emptyList()
        val qNorm = SearchTextNormalizer.normalizeForSearch(query)
        if (qNorm.length < 2) return emptyList()
        val list = loadShortcuts(context)
        val out = ArrayList<Pair<Int, QuickSearchBridge.Row>>(16)
        for ((key, si) in list) {
            val label = si.shortLabel?.toString() ?: continue
            val pkg = si.`package` ?: continue
            val score = FuzzyMatcher.score(qNorm, SearchTextNormalizer.normalizeForSearch(label))
            if (score < 50) continue
            out.add(score to QuickSearchBridge.Row(
                "SHORTCUT", label, pkg, "shortcut:$key", 400 + score
            ))
        }
        return out.sortedByDescending { it.first }.take(limit.coerceIn(1, 8)).map { it.second }
    }

    /** v7.27: 快捷方式启动三级回退：
     *  1) 有默认启动器权限时用 LauncherApps.startShortcut(pkg, id, ...) 标准启动；
     *  2) 无默认启动器权限或调用失败时，直接执行 ShortcutInfo 内嵌 intent；
     *  3) 仍失败则打开宿主应用，并给出可读原因。 */
    fun startShortcut(context: Context, action: String): Boolean {
        if (Build.VERSION.SDK_INT < 25) return false
        val key = action.removePrefix("shortcut:")
        val entry = shortcutCache[key] ?: loadShortcuts(context)[key]
        if (entry == null) {
            QuickSearchBridge.setLastError("快捷方式已失效，请重新搜索")
            return false
        }
        val pkg = entry.`package`
        val id = entry.id
        val la = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
        if (la != null && la.hasShortcutHostPermission()) {
            val ok = runCatching {
                la.startShortcut(pkg, id, null, null, Process.myUserHandle())
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        val intents = runCatching { entry.intents }.getOrDefault(null)
        val direct = intents?.firstOrNull()
        if (direct != null) {
            val ok = runCatching {
                direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(direct)
                true
            }.getOrDefault(false)
            if (ok) return true
        }
        if (pkg != null) {
            val launch = context.packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                runCatching {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(launch)
                }
                QuickSearchBridge.setLastError("已打开宿主应用（快捷方式需默认启动器）")
                return true
            }
        }
        QuickSearchBridge.setLastError("快捷方式不可用（需设为默认启动器）")
        return false
    }

    private fun loadShortcuts(context: Context): Map<String, ShortcutInfo> {
        val now = System.currentTimeMillis()
        if (now - shortcutAtMs < 300_000L) return shortcutCache
        if (Build.VERSION.SDK_INT < 25) return emptyMap()
        return runCatching {
            val la = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
                ?: return emptyMap()
            val sq = LauncherApps.ShortcutQuery().setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED
            )
            val result = HashMap<String, ShortcutInfo>()
            for (si in la.getShortcuts(sq, Process.myUserHandle()).orEmpty()) {
                val pkg = si.`package` ?: continue
                result["$pkg/${si.id}"] = si
            }
            shortcutCache = result
            shortcutAtMs = now
            result
        }.getOrDefault(emptyMap())
    }

    fun searchEngines(query: String): List<QuickSearchBridge.Row> {
        val lower = query.lowercase(Locale.ROOT)
        val aliasPairs = engines.flatMap { e -> e.aliases.map { a -> a to e } }
            .sortedByDescending { it.first.length }
        val matched = aliasPairs.firstOrNull { (alias, _) ->
            if (lower == alias) true
            else if (lower.startsWith(alias + " ")) true
            else alias.any { it.code >= 0x4E00 } && lower.startsWith(alias)
        }
        val targetEngines: List<Engine>
        val terms: String
        val primaryScore: Int
        if (matched != null) {
            val (alias, engine) = matched
            terms = query.substring(alias.length).trim()
            if (terms.isEmpty()) return emptyList()
            targetEngines = listOf(engine)
            primaryScore = 9500
        } else {
            terms = query.trim()
            if (terms.isEmpty()) return emptyList()
            targetEngines = engines.filter { it.defaultWeb }
            primaryScore = 1
        }
        val enc = runCatching { URLEncoder.encode(terms, "UTF-8") }.getOrDefault(terms)
        return targetEngines.map { e ->
            QuickSearchBridge.Row(
                "WEB",
                "${e.name} 搜索「$terms」",
                e.host,
                "web:${e.url.replace("%s", enc)}",
                primaryScore,
            )
        }
    }

    /** v7.33: 自定义别名后缀/前缀定向到某个引擎。 */
    @JvmStatic
    fun engineAliasTarget(alias: String): String? {
        val lower = alias.lowercase(Locale.ROOT)
        val hit = engines.firstOrNull { e -> e.aliases.any { it.equals(lower, ignoreCase = true) } }
            ?: return null
        return "ENGINE:" + hit.name
    }

    /** v7.33: 别名定向到指定引擎（仅返回该引擎，不返回默认三引擎）。 */
    @JvmStatic
    fun searchEngineByName(name: String, query: String): List<QuickSearchBridge.Row> {
        val engine = engines.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return emptyList()
        val terms = query.trim()
        if (terms.isEmpty()) return emptyList()
        val enc = runCatching { URLEncoder.encode(terms, "UTF-8") }.getOrDefault(terms)
        return listOf(QuickSearchBridge.Row(
            "WEB", "${engine.name} 搜索「$terms」", engine.host,
            "web:${engine.url.replace("%s", enc)}", 9500,
        ))
    }

    /**
     * v7.33: 上游 ContactActionHandler / WhatsAppActions / TelegramActions / SignalActions /
     * GoogleMeetActions 的意图构造，仅列出本机已安装的通讯应用。
     * 返回 Pair(菜单标签, "contactapp:<kind>|<清洗后的号码>")。
     */
    @JvmStatic
    fun contactActions(context: Context, number: String): List<Pair<String, String>> {
        val clean = number.replace(Regex("[\\s\\-+()]"), "")
        if (clean.isEmpty()) return emptyList()
        val pm = context.packageManager
        fun installed(pkg: String) = runCatching { pm.getPackageInfo(pkg, 0) != null }.getOrDefault(false)
        val out = ArrayList<Pair<String, String>>()
        if (installed("com.whatsapp")) {
            out.add("WhatsApp 消息" to "contactapp:whatsapp_msg|$clean")
            out.add("WhatsApp 通话" to "contactapp:whatsapp_call|$clean")
        }
        if (installed("org.telegram.messenger")) {
            out.add("Telegram 消息" to "contactapp:telegram_msg|$clean")
            out.add("Telegram 通话" to "contactapp:telegram_call|$clean")
        }
        if (installed("org.signal")) {
            out.add("Signal 消息" to "contactapp:signal_msg|$clean")
        }
        if (installed("com.google.android.apps.tachyon")) {
            out.add("Google Meet 视频通话" to "contactapp:meet_call|$clean")
        }
        return out
    }

    private fun s(
        id: String, title: String, action: String,
        keywords: String = "", data: String? = null, minSdk: Int = Build.VERSION_CODES.BASE,
    ) = DeviceSetting(
        id = id, title = title, description = "系统设置",
        keywords = keywords.split(',').map { it.trim() }.filter { it.isNotEmpty() },
        action = action, data = data, minSdk = minSdk,
    )

    private fun buildSettingCatalog(): List<DeviceSetting> = listOf(
        s("wifi", "WLAN", Settings.ACTION_WIFI_SETTINGS, "wifi,无线网络,wi-fi,网络"),
        s("bluetooth", "蓝牙", Settings.ACTION_BLUETOOTH_SETTINGS, "bluetooth,蓝牙"),
        s("display", "显示", Settings.ACTION_DISPLAY_SETTINGS, "display,亮度,屏幕,显示"),
        s("sound", "声音与振动", Settings.ACTION_SOUND_SETTINGS, "sound,音量,铃声,振动,声音"),
        s("battery", "电池", "android.settings.POWER_USAGE_SUMMARY", "battery,电量,省电,电池"),
        s("apps", "应用管理", Settings.ACTION_APPLICATION_SETTINGS, "apps,应用,卸载,权限"),
        s("storage", "存储", Settings.ACTION_INTERNAL_STORAGE_SETTINGS, "storage,存储,空间,清理"),
        s("location", "位置信息", Settings.ACTION_LOCATION_SOURCE_SETTINGS, "location,gps,定位,位置"),
        s("security", "安全与锁屏", Settings.ACTION_SECURITY_SETTINGS, "security,锁屏,密码,安全"),
        s("accessibility", "无障碍", Settings.ACTION_ACCESSIBILITY_SETTINGS, "accessibility,无障碍"),
        s("date_time", "日期和时间", Settings.ACTION_DATE_SETTINGS, "date,time,时间,日期,时区"),
        s("developer", "开发者选项", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, "developer,开发者,adb,usb调试"),
        s("about", "关于手机", Settings.ACTION_DEVICE_INFO_SETTINGS, "about,关于,版本,型号"),
        s("wallpaper", "壁纸", Intent.ACTION_SET_WALLPAPER, "wallpaper,壁纸,背景"),
        s("input_method", "输入法管理", Settings.ACTION_INPUT_METHOD_SETTINGS, "input,ime,键盘,输入法"),
        s("airplane", "飞行模式", Settings.ACTION_AIRPLANE_MODE_SETTINGS, "airplane,飞行模式"),
        s("locale", "语言和输入法", Settings.ACTION_LOCALE_SETTINGS, "language,语言,地区"),
        s("accounts", "账号与同步", Settings.ACTION_SYNC_SETTINGS, "account,账号,同步"),
        s("usage", "屏幕使用时间", Settings.ACTION_USAGE_ACCESS_SETTINGS, "usage,屏幕时间,使用统计"),
        s("overlay", "悬浮窗权限", Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            "overlay,悬浮窗,权限", "package:{packageName}", Build.VERSION_CODES.M),
        s("notification_listener", "通知使用权", Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS,
            "notification,通知读取,权限", null, Build.VERSION_CODES.JELLY_BEAN_MR2),
        s("unknown_apps", "安装未知应用", Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            "install,安装,未知来源", "package:{packageName}", Build.VERSION_CODES.O),
        s("all_files", "所有文件访问", Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
            "files,所有文件,存储权限", "package:{packageName}", Build.VERSION_CODES.R),
        s("app_details", "Lumetro 应用详情", Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "app,应用详情,权限,清除缓存", "package:{packageName}"),
        s("mobile", "移动网络", Settings.ACTION_WIRELESS_SETTINGS, "mobile,sim,流量,移动网络"),
        s("nfc", "NFC", Settings.ACTION_NFC_SETTINGS, "nfc,近场通信", null, Build.VERSION_CODES.JELLY_BEAN_MR2),
        s("vpn", "VPN", Settings.ACTION_VPN_SETTINGS, "vpn,代理", null, Build.VERSION_CODES.N),
        s("tethering", "热点与网络共享", "android.settings.TETHER_SETTINGS", "hotspot,热点,共享"),
        s("privacy", "隐私", "android.settings.PRIVACY_SETTINGS", "privacy,隐私", null, Build.VERSION_CODES.O),
        s("notifications", "通知管理", "android.settings.NOTIFICATION_SETTINGS", "notification,通知", null, Build.VERSION_CODES.O),
        s("biometric", "生物识别", Settings.ACTION_BIOMETRIC_ENROLL, "fingerprint,指纹,人脸,生物", null, Build.VERSION_CODES.R),
        s("data_usage", "流量管理", "android.settings.DATA_USAGE_SETTINGS", "data,流量", null, Build.VERSION_CODES.O),
        s("system_update", "系统更新", "android.settings.SYSTEM_UPDATE_SETTINGS", "update,系统更新"),
        s("development", "USB 调试", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, "usb,调试"),
        s("sound_effects", "触控声音", Settings.ACTION_SOUND_SETTINGS, "touch,tone,音效"),
        s("battery_saver", "省电模式", "android.settings.POWER_USAGE_SUMMARY", "power,saver,省电"),
    )
}
