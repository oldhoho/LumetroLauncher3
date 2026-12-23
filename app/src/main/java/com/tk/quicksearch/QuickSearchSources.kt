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

    private val engines = listOf(
        Engine("g", "Google", "https://www.google.com/search?q=", "google.com"),
        Engine("ddg", "DuckDuckGo", "https://duckduckgo.com/?q=", "duckduckgo.com"),
        Engine("bing", "Bing", "https://www.bing.com/search?q=", "bing.com"),
        Engine("bd", "百度", "https://www.baidu.com/s?wd=", "baidu.com"),
        Engine("yt", "YouTube", "https://www.youtube.com/results?search_query=", "youtube.com"),
    )

    private data class Engine(val alias: String, val name: String, val url: String, val host: String)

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
        if (qNorm.length < 2) return emptyList()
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
                val nameScore = FuzzyMatcher.score(qNorm, SearchTextNormalizer.normalizeForSearch(name))
                val numScore = if (num.isNotEmpty() && qNorm.any { it.isDigit() })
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
        val aliasMatch = engines.firstOrNull { lower.startsWith(it.alias + " ") || lower == it.alias }
        val terms = if (aliasMatch != null && lower != aliasMatch.alias)
            query.substring(aliasMatch.alias.length).trim() else query
        if (terms.isEmpty()) return emptyList()
        val enc = runCatching { URLEncoder.encode(terms, "UTF-8") }.getOrDefault(terms)
        return engines.map { e ->
            val primary = aliasMatch == e
            QuickSearchBridge.Row(
                "WEB",
                "${e.name} 搜索「$terms」",
                e.host,
                "web:${e.url}$enc",
                if (primary) 9500 else 1,
            )
        }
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
