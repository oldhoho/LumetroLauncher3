package ru.queuejw.lumetro.components.core.sidebar

import android.accessibilityservice.AccessibilityService
import ru.queuejw.lumetro.components.freeform.util.LogBuffer
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.*
import net.sourceforge.pinyin4j.PinyinHelper
import net.sourceforge.pinyin4j.format.HanyuPinyinCaseType
import net.sourceforge.pinyin4j.format.HanyuPinyinOutputFormat
import net.sourceforge.pinyin4j.format.HanyuPinyinToneType
import net.sourceforge.pinyin4j.format.HanyuPinyinVCharType
import ru.queuejw.lumetro.ai.NativeAiChatWindow
import ru.queuejw.lumetro.web.WebAiChatWindow
import ru.queuejw.lumetro.ai.AiConsoleActivity
import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.ai.AiTaskBar
import ru.queuejw.lumetro.actions.ClipboardContentActivity
import ru.queuejw.lumetro.gesture.TriggerSide
import ru.queuejw.lumetro.pin.PinPoolFloating
import ru.queuejw.lumetro.components.core.icons.IconLoader
import ru.queuejw.lumetro.components.freeze.FreezeManager
import ru.queuejw.lumetro.components.freeze.ShizukuHelper
import ru.queuejw.lumetro.components.freeform.WorkbenchManager
import ru.queuejw.lumetro.components.freeform.WorkbenchSettingsActivity
import ru.queuejw.lumetro.components.freeform.WorkbenchStyle
import ru.queuejw.lumetro.components.freeform.StyleImageStore
import ru.queuejw.lumetro.components.freeform.util.ExternalLogger
import ru.queuejw.lumetro.model.App
import java.io.File
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class AppListPanel(
    private val context: Context,
    private val iconLoader: IconLoader,
    private val coroutineScope: CoroutineScope,
    private val onHidePanel: () -> Unit,
    private val onRefreshTiles: () -> Unit,
    private val onShowSettings: () -> Unit,
    private val onShowFreezeDialog: () -> Unit,
    private val onPinApp: (App) -> Unit,
    private val onRefreshApps: () -> Unit,
    private val onAppsChanged: (List<App>) -> Unit,
    private val onPageChangeRequested: ((Int) -> Unit)? = null,
    private val onOpenNotificationCenter: (() -> Unit)? = null,
    private val onOpenControlCenter: (() -> Unit)? = null,
    private val onLockRequested: (() -> Unit)? = null,
    private val onUnlockRequested: (() -> Unit)? = null,
    private val onKeyLongPress: ((String) -> Unit)? = null,
    private val overlayContext: Context? = null,
    private val onHideWorkbench: (() -> Unit)? = null,
    private val onPowerSaveRequested: (() -> Unit)? = null,
    // 横屏工作台不显示 AI 栏（竖屏默认 true 保持原样）
    private val showAiBar: Boolean = true,
    // v3.2.18: 竖屏用原生 AI 窗取代九键；横屏保持九键（false）
    private val useAiWindow: Boolean = false,
    // v3.2.18: AI 窗输入拼音回调，宿主负责把匹配应用送到工作台网格
    private val onAiAppQuery: ((String) -> Unit)? = null,
    // v3.2.18: AI 窗独立浮窗的尺寸/位置（沿用面板参数）
    private val aiWindowBounds: android.graphics.Rect? = null,
    // v3.2.21: show 时实时计算 AI 窗边界的回调（设置改后能立即生效），非空优先于 aiWindowBounds
    private val aiWindowBoundsProvider: (() -> android.graphics.Rect)? = null,
) {

    private val perfLogEnabled = false

    private val keyBindings = KeyboardKeyBindings.getInstance(context)

    private val workbenchStyle = WorkbenchStyle(context)

    private val keycapImage: Bitmap? by lazy {
        StyleImageStore.load(context, StyleImageStore.KEYCAP)
    }

    private val keycapFrameImage: Bitmap? by lazy {
        StyleImageStore.load(context, StyleImageStore.KEYCAP_FRAME)
    }

    private val keycapState: android.graphics.drawable.Drawable.ConstantState? by lazy {
        createMacKeyBackground().constantState
    }

    private val effectiveOverlayContext: Context = overlayContext ?: context

    private val windowManager: WindowManager =
        effectiveOverlayContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private fun perfLog(message: String) {
    if (!perfLogEnabled) return
    // 只写内存缓冲，不写磁盘
    LogBuffer.add("AppListPanel", message)
    Log.d("AppListPanel_Perf", message)
}

    private var searchEditTextRef: WeakReference<TextView>? = null
    private var lockOverlay: LockOverlay? = null

    private var bindingsDialogView: View? = null
    private var bindingsDialogParams: WindowManager.LayoutParams? = null
    private var bindingsContentHolder: FrameLayout? = null
    private var bindingsListSnapshot: Map<String, KeyboardKeyBindings.Binding> = emptyMap()

    private var keyboardContainerRef: WeakReference<ViewGroup>? = null
    private var keyboardRootRef: WeakReference<ViewGroup>? = null

    private var allApps = emptyList<App>()
    private val iconCache = mutableMapOf<String, Bitmap>()

    private var loadIconJob: Job? = null
    private var loadDataJob: Job? = null

    private val searchHandler = Handler(Looper.getMainLooper())
    private var searchRunnable: Runnable? = null

    private var t9Input = StringBuilder()
    private var aiTaskBar: AiTaskBar? = null
    private var aiChatOverlay: WebAiChatWindow? = null
    private var isT9Mode = false

    private val clearHandler = Handler(Looper.getMainLooper())
    private var clearRunnable: Runnable? = null

    private val t9ReverseMap = mapOf(
        'A' to '2', 'B' to '2', 'C' to '2',
        'D' to '3', 'E' to '3', 'F' to '3',
        'G' to '4', 'H' to '4', 'I' to '4',
        'J' to '5', 'K' to '5', 'L' to '5',
        'M' to '6', 'N' to '6', 'O' to '6',
        'P' to '7', 'Q' to '7', 'R' to '7', 'S' to '7',
        'T' to '8', 'U' to '8', 'V' to '8',
        'W' to '9', 'X' to '9', 'Y' to '9', 'Z' to '9',
        'a' to '2', 'b' to '2', 'c' to '2',
        'd' to '3', 'e' to '3', 'f' to '3',
        'g' to '4', 'h' to '4', 'i' to '4',
        'j' to '5', 'k' to '5', 'l' to '5',
        'm' to '6', 'n' to '6', 'o' to '6',
        'p' to '7', 'q' to '7', 'r' to '7', 's' to '7',
        't' to '8', 'u' to '8', 'v' to '8',
        'w' to '9', 'x' to '9', 'y' to '9', 'z' to '9'
    )

    private val polyphoneMap = mapOf(
        "行" to "hang", "重" to "chong", "长" to "chang",
        "朝" to "chao", "会" to "hui", "都" to "dou",
        "间" to "jian", "调" to "diao", "弹" to "dan",
        "藏" to "cang", "单" to "dan", "区" to "qu",
        "仇" to "chou", "查" to "cha", "解" to "jie",
        "朴" to "piao", "翟" to "zhai", "曾" to "zeng",
        "万" to "wan", "尉" to "wei", "华" to "hua",
        "燕" to "yan", "冼" to "xian", "乐" to "le",
        "校" to "xiao", "便" to "bian", "省" to "sheng",
        "传" to "chuan", "还" to "hai", "空" to "kong",
        "落" to "luo", "蔓" to "man", "蒙" to "meng",
        "难" to "nan", "宁" to "ning", "片" to "pian",
        "强" to "qiang", "悄" to "qiao", "曲" to "qu",
        "少" to "shao", "舍" to "she", "什" to "shen",
        "似" to "si", "为" to "wei", "系" to "xi",
        "兴" to "xing", "要" to "yao", "应" to "ying",
        "正" to "zheng", "种" to "zhong", "转" to "zhuan",
        "地" to "di", "得" to "de", "的" to "de",
        "了" to "le", "着" to "zhe", "中" to "zhong",
        "国" to "guo", "银" to "yin", "发" to "fa",
        "干" to "gan", "给" to "gei", "更" to "geng",
        "好" to "hao", "和" to "he", "将" to "jiang",
        "觉" to "jue", "看" to "kan", "可" to "ke",
        "没" to "mei", "那" to "na", "哪" to "na",
        "期" to "qi", "亲" to "qin", "去" to "qu",
        "上" to "shang", "说" to "shuo", "同" to "tong",
        "下" to "xia", "先" to "xian", "小" to "xiao",
        "些" to "xie", "心" to "xin", "新" to "xin",
        "样" to "yang", "一" to "yi", "已" to "yi",
        "以" to "yi", "意" to "yi", "用" to "yong",
        "有" to "you", "又" to "you", "在" to "zai",
        "再" to "zai", "早" to "zao", "怎" to "zen",
        "这" to "zhe", "只" to "zhi", "知" to "zhi",
        "走" to "zou"
    )

    data class SearchResult(
        val app: App,
        val score: Int,
        val matchType: String
    )

    private data class PinyinCache(
        val fullPinyin: String,
        val pinyinChars: List<String>,
        val firstLetters: String,
        val fullEncoded: String,
        val firstEncoded: String
    )

    private val MAX_CACHE_SIZE = 500
    private val pinyinCache = object : LinkedHashMap<String, PinyinCache>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PinyinCache>): Boolean {
            return size > MAX_CACHE_SIZE
        }
    }

    private val firstLetterIndex = mutableMapOf<String, MutableList<App>>()
    private val fullPinyinIndex = mutableMapOf<String, MutableList<App>>()
    private val namePrefixIndex = mutableMapOf<String, MutableList<App>>()

    private val MIN_SEARCH_PREFIX_LENGTH = 2

    private val clickHistory = mutableMapOf<String, Int>()
    private val clickPreferences by lazy {
        context.getSharedPreferences("app_click_history", Context.MODE_PRIVATE)
    }

    private data class KeyData(val label: String, val letters: String)

    private val keyData = listOf(
        listOf(
            KeyData("", ""),
            KeyData("2", "ABC"),
            KeyData("3", "DEF")
        ),
        listOf(
            KeyData("4", "GHI"),
            KeyData("5", "JKL"),
            KeyData("6", "MNO")
        ),
        listOf(
            KeyData("7", "PQRS"),
            KeyData("8", "TUV"),
            KeyData("9", "WXYZ")
        )
    )

    private val pinyinOutputFormat by lazy {
        HanyuPinyinOutputFormat().apply {
            caseType = HanyuPinyinCaseType.LOWERCASE
            toneType = HanyuPinyinToneType.WITHOUT_TONE
            vCharType = HanyuPinyinVCharType.WITH_V
        }
    }

    private fun getPinyinChars(text: String): List<String> {
        val result = mutableListOf<String>()
        for (char in text) {
            val charString = char.toString()
            val mappedPinyin = polyphoneMap[charString]
            if (mappedPinyin != null) {
                result.add(mappedPinyin)
                continue
            }
            val pinyinArray = PinyinHelper.toHanyuPinyinStringArray(char, pinyinOutputFormat)
            if (pinyinArray != null && pinyinArray.isNotEmpty()) {
                result.add(pinyinArray[0])
            } else {
                result.add(charString)
            }
        }
        return result
    }

    private fun encodeToT9(text: String): String {
        return text.map { char ->
            t9ReverseMap[char] ?: char
        }.joinToString("")
    }

    private fun extractEnglishParts(text: String): List<String> {
        val parts = mutableListOf<String>()
        var current = StringBuilder()
        for (char in text) {
            if (char.isLetter() && char.code <= 127) {
                current.append(char)
            } else {
                if (current.isNotEmpty()) {
                    parts.add(current.toString())
                    current.clear()
                }
            }
        }
        if (current.isNotEmpty()) parts.add(current.toString())
        return parts
    }

    private fun getPinyinCache(app: App): PinyinCache {
        val name = app.mName
        return pinyinCache[name] ?: run {
            val pinyinChars = getPinyinChars(name)
            val fullPinyin = pinyinChars.joinToString("")
            val firstLetters = pinyinChars.joinToString("") { charPinyin ->
                charPinyin.firstOrNull()?.toString() ?: ""
            }
            val fullEncoded = encodeToT9(fullPinyin)
            val firstEncoded = encodeToT9(firstLetters)
            val cache = PinyinCache(fullPinyin, pinyinChars, firstLetters, fullEncoded, firstEncoded)
            pinyinCache[name] = cache
            cache
        }
    }

    private fun buildSearchIndex(apps: List<App>) {
        firstLetterIndex.clear()
        fullPinyinIndex.clear()
        namePrefixIndex.clear()
        for (app in apps) {
            val cache = getPinyinCache(app)
            firstLetterIndex.getOrPut(cache.firstEncoded) { mutableListOf() }.add(app)
            fullPinyinIndex.getOrPut(cache.fullEncoded) { mutableListOf() }.add(app)
            val name = app.mName
            if (name.isNotEmpty()) {
                for (i in MIN_SEARCH_PREFIX_LENGTH..name.length) {
                    val prefix = name.substring(0, i)
                    namePrefixIndex.getOrPut(prefix) { mutableListOf() }.add(app)
                }
            }
        }
    }

    fun recordAppClick(packageName: String) {
    // 从 prefs 读真实值，避免 clickHistory 未加载时清零历史
    val current = clickPreferences.getInt(packageName, 0)
    val newCount = current + 1
    clickHistory[packageName] = newCount
    clickPreferences.edit().putInt(packageName, newCount).apply()
}

    private fun getClickCount(packageName: String): Int {
        return clickHistory[packageName] ?: clickPreferences.getInt(packageName, 0)
    }

    private fun loadClickHistory() {
        val visibleApps = getVisibleApps()
        visibleApps.forEach { app ->
            app.mPackage?.let {
                val count = clickPreferences.getInt(it, 0)
                if (count > 0) clickHistory[it] = count
            }
        }
    }

    private fun getVisibleApps(): List<App> {
        val hidden = FreezeManager.getHiddenList(context).toSet()
        return allApps.filter { it.mPackage !in hidden }
    }

    private fun filterAppsByT9(input: String) {
        if (input.isEmpty()) {
            val visibleApps = getVisibleApps()
            onAppsChanged(visibleApps.sortedBy { it.mName })
            return
        }

        val visibleApps = getVisibleApps()

        if (visibleApps.isEmpty()) {
            coroutineScope.launch(Dispatchers.IO) {
                try {
                    val manager = WorkbenchManager.getInstance()
                    val apps = manager?.getCachedApps() ?: emptyList()
                    withContext(Dispatchers.Main) {
                        if (apps.isNotEmpty()) {
                            allApps = apps
                            val visible = getVisibleApps()
                            pinyinCache.clear()
                            for (app in visible) getPinyinCache(app)
                            buildSearchIndex(visible)
                            filterAppsByT9(input)
                        } else {
                            ru.queuejw.lumetro.utils.FloatToast.show(context, "无法加载应用列表", Toast.LENGTH_SHORT)
                        }
                    }
                } catch (e: Exception) {
                }
            }
            return
        }

        if (firstLetterIndex.isEmpty() && visibleApps.isNotEmpty()) {
            pinyinCache.clear()
            for (app in visibleApps) getPinyinCache(app)
            buildSearchIndex(visibleApps)
        }

        if (clickHistory.isEmpty()) loadClickHistory()

        val candidates = mutableSetOf<App>()
        firstLetterIndex[input]?.let { candidates.addAll(it) }
        for (entry in fullPinyinIndex.entries) {
            if (entry.key.contains(input)) candidates.addAll(entry.value)
        }
        if (input.length >= MIN_SEARCH_PREFIX_LENGTH) {
            namePrefixIndex[input]?.let { candidates.addAll(it) }
        }
        for (app in visibleApps) {
            val englishParts = extractEnglishParts(app.mName)
            for (part in englishParts) {
                if (part.length >= 2) {
                    val encoded = encodeToT9(part.lowercase())
                    if (encoded.contains(input) || encoded == input) {
                        candidates.add(app)
                        break
                    }
                }
            }
        }
        for (app in visibleApps) {
            val cache = getPinyinCache(app)
            if (cache.fullEncoded.contains(input)) candidates.add(app)
        }
        if (candidates.size < 5) {
            for (app in visibleApps) {
                val cache = getPinyinCache(app)
                if (cache.firstEncoded.contains(input) ||
                    cache.fullEncoded.contains(input) ||
                    app.mName.contains(input)) {
                    candidates.add(app)
                }
            }
        }

        val results = candidates.mapNotNull { app ->
            val cache = getPinyinCache(app)
            val name = app.mName
            var score = 0

            if (cache.firstEncoded == input) {
                score = 1000
            } else if (cache.firstEncoded.contains(input)) {
                val index = cache.firstEncoded.indexOf(input)
                score = 800 + maxOf(50 - (index * 5), 0)
            } else {
                val englishParts = extractEnglishParts(name)
                var matchedEnglish = false
                for (part in englishParts) {
                    if (part.length >= 2) {
                        val encoded = encodeToT9(part.lowercase())
                        if (encoded == input) {
                            score = 700
                            matchedEnglish = true
                            break
                        } else if (encoded.contains(input)) {
                            score = 600 + (input.length * 5)
                            matchedEnglish = true
                            break
                        }
                    }
                }
                if (!matchedEnglish) {
                    if (cache.fullEncoded.startsWith(input)) score = 300
                    else if (cache.fullEncoded.contains(input)) score = 200
                    else if (name.contains(input)) score = 150
                }
            }

            if (score > 0) {
    val clickCount = getClickCount(app.mPackage ?: "")
    val clickBonus = when {
        clickCount >= 20 -> 1500
        clickCount >= 10 -> 1000
        clickCount >= 5 -> 500
        clickCount >= 3 -> 300
        clickCount >= 1 -> 100
        else -> 0
    }
    SearchResult(app, score + clickBonus, "")
} else null
        }

        val matchedApps = results.sortedByDescending { it.score }.take(50).map { it.app }

        if (matchedApps.isEmpty()) {
            onAppsChanged(visibleApps.sortedBy { it.mName })
        } else {
            onAppsChanged(matchedApps)
        }
    }

    fun createView(): View {
        // 外层 FrameLayout：内层键盘面板 + 覆盖其上的 AI 会话浮层
        val outer = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            isFocusable = true
        }

        val rootContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            background = StyleImageStore.background(
                context, StyleImageStore.KEYBOARD_PANEL, workbenchStyle.keyboardPanelAlpha
            ) ?: android.graphics.drawable.ColorDrawable(workbenchStyle.keyboardPanel)
            isClickable = true
            isFocusable = true
        }

        keyboardRootRef = WeakReference(rootContainer)

        aiTaskBar = AiTaskBar(
            context = context,
            style = workbenchStyle,
            onExpand = { expandAiChat() },
            onSendText = { sendAiText(it) },
        )
        if (showAiBar && workbenchStyle.aiBarVisible) {
            rootContainer.addView(
                aiTaskBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }

        // v3.2.18: 竖屏用原生 AI 窗取代九键——隐藏九键容器；横屏保留九键。
        val keyboardContainer = createKeyboardView()
        if (!useAiWindow) {
            rootContainer.addView(keyboardContainer)
        }
        outer.addView(rootContainer)

        // AI 对话浮层是独立 WindowManager 窗口（由 AiChatOverlay 自行 add/remove），
        // 竖屏按面板参数定位尺寸，并把输入框的拼音串回调给宿主匹配应用。
        try {
            // 用 service context（effectiveOverlayContext）而非 application context，
            // WebView 延迟到 show() 主线程创建，构造期只建轻量壳，绝不会因 WebView 失败。
            aiChatOverlay = WebAiChatWindow(
                ctx = effectiveOverlayContext,
                windowBounds = if (useAiWindow) aiWindowBounds else null,
                boundsProvider = if (useAiWindow) aiWindowBoundsProvider else null,
                onAppQuery = if (useAiWindow) { q -> onAiAppQuery?.invoke(q) } else null,
            )
            ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "AppListPanel", "AI window constructed OK (ctx=${effectiveOverlayContext.javaClass.simpleName})")
        } catch (t: Throwable) {
            ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "AppListPanel", "AI window construct FAILED: ${t.message}")
        }

        return outer
    }

    private fun createKeyboardView(): View {
    val container = GestureKeyboardContainer(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            workbenchStyle.keyboardHeightDp.dpToPx()
        )
        setBackgroundColor(Color.TRANSPARENT)
        setPadding(4.dpToPx(), 6.dpToPx(), 4.dpToPx(), 8.dpToPx())
        gravity = Gravity.CENTER

        onSwipeUp = { onPageChangeRequested?.invoke(1) }
        onSwipeDown = { onPageChangeRequested?.invoke(-1) }
    }

    // 第一行：搜索显示 | 1 | 2ABC | 3DEF | 退格
    val row1 = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        gravity = Gravity.CENTER
        setPadding(0, 2.dpToPx(), 0, 2.dpToPx())
    }
    row1.addView(createSearchDisplayKey())
    row1.addView(createDigitKey("1", ""))
    row1.addView(createDigitKey("2", "ABC"))
    row1.addView(createDigitKey("3", "DEF"))
    row1.addView(createSpecialKey("退格", isBackspace = true))
    container.addView(row1)

    // 第二行：设置 | 4GHI | 5JKL | 6MNO | 通知
    val row2 = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        gravity = Gravity.CENTER
        setPadding(0, 2.dpToPx(), 0, 2.dpToPx())
    }
    row2.addView(createSettingsKey())
    row2.addView(createDigitKey("4", "GHI"))
    row2.addView(createDigitKey("5", "JKL"))
    row2.addView(createDigitKey("6", "MNO"))
    row2.addView(createSpecialKey("通知", isNotificationCenter = true))
    container.addView(row2)

    // 第三行：隐藏 | 7PQRS | 8TUV | 9WXYZ | 控制
    val row3 = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        gravity = Gravity.CENTER
        setPadding(0, 2.dpToPx(), 0, 2.dpToPx())
    }
    row3.addView(createSpecialKey("隐藏", isHideKey = true))
    row3.addView(createDigitKey("7", "PQRS"))
    row3.addView(createDigitKey("8", "TUV"))
    row3.addView(createDigitKey("9", "WXYZ"))
    row3.addView(createSpecialKey("控制", isControlCenter = true, isPowerSaveKey = true))
    container.addView(row3)

    // 第四行：全部 | 未冻结 | 0 | 已冻结 | 清空
    val row4 = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        gravity = Gravity.CENTER
        setPadding(0, 4.dpToPx(), 0, 0)
    }
    row4.addView(createSpecialKey("全部", isShowAll = true))
    row4.addView(createSpecialKey("未冻结", showUnfrozenApps = true))
    row4.addView(createDigitKey("0", ""))
    row4.addView(createSpecialKey("已冻结", showFrozenApps = true))
    row4.addView(createSpecialKey("清空", isClearAll = true))
    container.addView(row4)

    keyboardContainerRef = WeakReference(container)
    // v7.21: 列表快捷已改由 WorkbenchOverlay.showAppsList(keepFloat=false, filterOverride)
    // 直接刷工作台图标，不再通过 pending_filter 触发旧九键全屏图层。
    return container
}

    private fun refreshKeyboardBindings() {
        try {
            t9Input.clear()
            isT9Mode = false

            val root = keyboardRootRef?.get() ?: return
            val oldKeyboard = keyboardContainerRef?.get()

            if (oldKeyboard != null) {
                (oldKeyboard.parent as? ViewGroup)?.removeView(oldKeyboard)
            }

            val newKeyboard = createKeyboardView()
            root.addView(newKeyboard)

        } catch (e: Exception) {
            Log.e("AppListPanel", "refreshKeyboardBindings failed", e)
        }
    }

    private fun createSearchDisplayKey(): View {
    return TextView(context).apply {
        text = ""
        textSize = workbenchStyle.functionTextSizeSp.toFloat()
        setTextColor(primaryTextColor())
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.9f).apply {
            setMargins(workbenchStyle.keyGapDp.dpToPx(), 0, workbenchStyle.keyGapDp.dpToPx(), 0)
        }
        // 搜索键：比键盘底更深的色，制造"内凹"感
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            cornerRadius = 6.dpToPx().toFloat()
            setColor(Color.parseColor("#FF0F0F0F"))
        }
        setOnLongClickListener { clearT9Input(); true }
        searchEditTextRef = WeakReference(this)
    }
}

    private fun createSettingsKey(): View {
        return TextView(context).apply {
            text = "⚙"
            textSize = workbenchStyle.functionTextSizeSp.toFloat()
            setTextColor(primaryTextColor())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.9f).apply {
                setMargins(workbenchStyle.keyGapDp.dpToPx(), 0, workbenchStyle.keyGapDp.dpToPx(), 0)
            }
            background = createKeycapBackground()

            setOnClickListener {
                try {
                    onShowSettings()
                } catch (e: Exception) {
                    try {
                        val intent = Intent(context, WorkbenchSettingsActivity::class.java)
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    } catch (e2: Exception) {
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "无法打开设置", Toast.LENGTH_SHORT)
                    }
                }
            }
            // v4.5: ⚙ 键长按绑定管理已移除（能力迁至本地搜索「快捷」栏）。
        }
    }

    // ============================================================
    // ========== 绑定管理浮层 ==========
    // ============================================================

    private fun showManageBindingsDialog() {
        try {
            dismissBindingsDialog()

            val bindings = keyBindings.getAllBindings()
            bindingsListSnapshot = bindings

            val density = context.resources.displayMetrics.density

            val rootLayout = FrameLayout(context).apply {
                setBackgroundColor(Color.parseColor("#CC000000"))
                isClickable = true
                setOnClickListener { dismissBindingsDialog() }
            }

            val contentHolder = FrameLayout(context).apply {
                val lp = FrameLayout.LayoutParams(
                    (320 * density).toInt(),
                    (480 * density).toInt()
                )
                lp.gravity = Gravity.CENTER
                layoutParams = lp
                isClickable = true
                setOnClickListener { }
            }
            bindingsContentHolder = contentHolder

            rootLayout.addView(contentHolder)

            showBindingsListView(contentHolder, bindings)

            val windowType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY
            }

            bindingsDialogParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                        WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
            }

            windowManager.addView(rootLayout, bindingsDialogParams)
            bindingsDialogView = rootLayout

        } catch (e: Exception) {
            Log.e("AppListPanel", "showManageBindingsDialog failed", e)
            ru.queuejw.lumetro.utils.FloatToast.show(context, "打开绑定管理失败: ${e.message}", Toast.LENGTH_SHORT)
        }
    }

    private fun showBindingsListView(
        holder: FrameLayout,
        bindings: Map<String, KeyboardKeyBindings.Binding>
    ) {
        holder.removeAllViews()

        val contentLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF1A1A1A"))
            setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val titleView = TextView(context).apply {
            text = "数字键绑定管理"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 8.dpToPx())
        }
        contentLayout.addView(titleView)

        val hintView = TextView(context).apply {
            text = if (bindings.isEmpty()) "还没有绑定，点击下方「添加」开始"
                   else "点击任意项可编辑或清除"
            textSize = 12f
            setTextColor(Color.parseColor("#99FFFFFF"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 12.dpToPx())
        }
        contentLayout.addView(hintView)

        val scrollView = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            isFillViewport = true
        }

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        if (bindings.isEmpty()) {
            val emptyView = TextView(context).apply {
                text = "（空）"
                textSize = 13f
                setTextColor(Color.parseColor("#66FFFFFF"))
                gravity = Gravity.CENTER
                setPadding(0, 24.dpToPx(), 0, 24.dpToPx())
            }
            listContainer.addView(emptyView)
        } else {
            val sorted = bindings.entries.sortedBy { it.key }
            for ((digit, binding) in sorted) {
                val typeLabel = when (binding.type) {
                    KeyboardKeyBindings.BindingType.APP -> "应用"
                    KeyboardKeyBindings.BindingType.SHORTCUT -> "快捷方式"
                    KeyboardKeyBindings.BindingType.CUSTOM -> "自定义"
                    KeyboardKeyBindings.BindingType.AI_TASK -> "AI 任务"
                    KeyboardKeyBindings.BindingType.BUILTIN -> "内置动作"
                    else -> ""
                }
                val displayText = "$digit  →  ${binding.label}    [$typeLabel]"

                val itemView = TextView(context).apply {
                    text = displayText
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setPadding(16.dpToPx(), 14.dpToPx(), 16.dpToPx(), 14.dpToPx())
                    setBackgroundColor(Color.parseColor("#FF2A2A2A"))
                    isClickable = true
                    isFocusable = true

                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.bottomMargin = 6.dpToPx()
                    layoutParams = lp

                    setOnClickListener {
                        showBindingActionMenu(holder, digit, binding)
                    }
                }
                listContainer.addView(itemView)
            }
        }

        scrollView.addView(listContainer)
        contentLayout.addView(scrollView)

        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = 12.dpToPx()
            layoutParams = lp
            gravity = Gravity.CENTER
        }

        val addCustomBtn = TextView(context).apply {
            text = "自定义"
            textSize = 13f
            setTextColor(Color.parseColor("#FF88CCFF"))
            gravity = Gravity.CENTER
            setPadding(8.dpToPx(), 12.dpToPx(), 8.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4.dpToPx(), 0, 4.dpToPx(), 0)
            }
            setOnClickListener {
                showDigitPickerForCustom(holder)
            }
        }
        buttonRow.addView(addCustomBtn)

        val clearAllBtn = TextView(context).apply {
            text = "清除全部"
            textSize = 13f
            setTextColor(Color.parseColor("#FFFF6666"))
            gravity = Gravity.CENTER
            setPadding(12.dpToPx(), 12.dpToPx(), 12.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4.dpToPx(), 0, 4.dpToPx(), 0)
            }
            setOnClickListener {
                showClearAllConfirmView(holder)
            }
        }
        buttonRow.addView(clearAllBtn)

        val closeBtn = TextView(context).apply {
            text = "关闭"
            textSize = 13f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(12.dpToPx(), 12.dpToPx(), 12.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4.dpToPx(), 0, 4.dpToPx(), 0)
            }
            setOnClickListener {
                dismissBindingsDialog()
            }
        }
        buttonRow.addView(closeBtn)

        val builtinActionBtn = TextView(context).apply {
            text = "取字动作（屏幕取字 / 剪贴板取字）"
            textSize = 13f
            setTextColor(Color.parseColor("#FF88FFCC"))
            gravity = Gravity.CENTER
            setPadding(12.dpToPx(), 12.dpToPx(), 12.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8.dpToPx() }
            setOnClickListener {
                showBuiltinActionPicker(holder)
            }
        }
        contentLayout.addView(builtinActionBtn)

        contentLayout.addView(buttonRow)

        holder.addView(contentLayout)
    }

    private fun showBindingActionMenu(
        holder: FrameLayout,
        digit: String,
        binding: KeyboardKeyBindings.Binding
    ) {
        holder.removeAllViews()

        val contentLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF1A1A1A"))
            setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val titleView = TextView(context).apply {
            text = "$digit 键绑定"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 8.dpToPx())
        }
        contentLayout.addView(titleView)

        val typeLabel = when (binding.type) {
            KeyboardKeyBindings.BindingType.APP -> "应用"
            KeyboardKeyBindings.BindingType.SHORTCUT -> "快捷方式"
            KeyboardKeyBindings.BindingType.CUSTOM -> "自定义"
            KeyboardKeyBindings.BindingType.AI_TASK -> "AI 任务"
            KeyboardKeyBindings.BindingType.BUILTIN -> "内置动作"
            else -> ""
        }

        val detailView = TextView(context).apply {
            text = "${binding.label}\n[$typeLabel]"
            textSize = 13f
            setTextColor(Color.parseColor("#CCFFFFFF"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 20.dpToPx())
        }
        contentLayout.addView(detailView)

        if (binding.type == KeyboardKeyBindings.BindingType.CUSTOM) {
            val editBtn = TextView(context).apply {
                text = "✏ 编辑"
                textSize = 14f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
                setBackgroundColor(Color.parseColor("#FF2A6A9A"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = 8.dpToPx()
                }
                setOnClickListener {
                    val custom = KeyboardKeyBindings.CustomIntent.fromJson(binding.value)
                    showCustomEditView(holder, digit, custom, binding.label)
                }
            }
            contentLayout.addView(editBtn)
        }

        val clearBtn = TextView(context).apply {
            text = "🗑 清除绑定"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FFCC3333"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = 8.dpToPx()
            }
            setOnClickListener {
                showClearConfirmView(holder, digit, binding)
            }
        }
        contentLayout.addView(clearBtn)

        val cancelBtn = TextView(context).apply {
            text = "取消"
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener {
                showBindingsListView(holder, bindingsListSnapshot)
            }
        }
        contentLayout.addView(cancelBtn)

        holder.addView(contentLayout)
    }

    private fun showDigitPickerForCustom(holder: FrameLayout) {
        holder.removeAllViews()

        val contentLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF1A1A1A"))
            setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val titleView = TextView(context).apply {
            text = "选择要绑定的数字键"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 16.dpToPx())
        }
        contentLayout.addView(titleView)

        val scrollView = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        for (d in 0..9) {
            val digitStr = d.toString()
            val existing = keyBindings.getBinding(digitStr)
            val statusText = if (existing.type != KeyboardKeyBindings.BindingType.NONE) {
                "（已绑定：${existing.label}）"
            } else ""

            val itemView = TextView(context).apply {
                text = "$digitStr 键  $statusText"
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(16.dpToPx(), 14.dpToPx(), 16.dpToPx(), 14.dpToPx())
                setBackgroundColor(Color.parseColor("#FF2A2A2A"))
                isClickable = true

                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 6.dpToPx()
                layoutParams = lp

                setOnClickListener {
                    showCustomEditView(holder, digitStr, KeyboardKeyBindings.CustomIntent(), "")
                }
            }
            listContainer.addView(itemView)
        }

        scrollView.addView(listContainer)
        contentLayout.addView(scrollView)

        val cancelBtn = TextView(context).apply {
            text = "取消"
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 12.dpToPx()
            }
            setOnClickListener {
                showBindingsListView(holder, bindingsListSnapshot)
            }
        }
        contentLayout.addView(cancelBtn)

        holder.addView(contentLayout)
    }

    private fun showBuiltinActionPicker(holder: FrameLayout) {
        holder.removeAllViews()

        val contentLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF1A1A1A"))
            setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val titleView = TextView(context).apply {
            text = "选择取字动作"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 16.dpToPx())
        }
        contentLayout.addView(titleView)

        // v7.15: 严格按 GitHub 历史中老版九键键盘的特殊键/长按动作
        val B = KeyboardKeyBindings.BuiltinAction
        val actions = listOf(
            B.SCREEN_CONTENT to "屏幕取字",
            B.CLIPBOARD_CONTENT to "剪贴板取字",
            B.PIN_POOL to "📌 Pin 池",
            B.FROZEN_LIST to "❄ 已冻结列表（「已冻结」键短按）",
            B.UNFROZEN_LIST to "✓ 未冻结列表（「未冻结」键短按）",
            B.ALL_LIST to "📋 全部列表（「全部」键短按）",
            B.ONE_KEY_FREEZE to "⚡ 一键冻结（「已冻结」键长按）",
            B.POWER_SAVE to "🌙 省电图层（「控制/省电」键长按）",
            B.LOCK_MODE to "🔒 隐藏并锁定（「隐藏/锁定」键长按）"
        )
        val listBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for ((action, label) in actions) {
            val itemView = TextView(context).apply {
                text = label
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(16.dpToPx(), 14.dpToPx(), 16.dpToPx(), 14.dpToPx())
                setBackgroundColor(Color.parseColor("#FF2A2A2A"))
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6.dpToPx() }
                setOnClickListener {
                    showDigitPickerForBuiltin(holder, action, label)
                }
            }
            listBox.addView(itemView)
        }
        contentLayout.addView(android.widget.ScrollView(context).apply { addView(listBox) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        val hintView = TextView(context).apply {
            text = "绑定后长按对应数字键触发"
            textSize = 12f
            setTextColor(Color.parseColor("#99FFFFFF"))
            gravity = Gravity.CENTER
            setPadding(0, 8.dpToPx(), 0, 0)
        }
        contentLayout.addView(hintView)

        val cancelBtn = TextView(context).apply {
            text = "取消"
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 12.dpToPx() }
            setOnClickListener {
                showBindingsListView(holder, bindingsListSnapshot)
            }
        }
        contentLayout.addView(cancelBtn)

        holder.addView(contentLayout)
    }

    private fun showDigitPickerForBuiltin(holder: FrameLayout, action: String, label: String) {
        holder.removeAllViews()

        val contentLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF1A1A1A"))
            setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val titleView = TextView(context).apply {
            text = "选择要绑定「$label」的数字键"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 16.dpToPx())
        }
        contentLayout.addView(titleView)

        val scrollView = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        for (d in 0..9) {
            val digitStr = d.toString()
            val existing = keyBindings.getBinding(digitStr)
            val statusText = if (existing.type != KeyboardKeyBindings.BindingType.NONE) {
                "（已绑定：${existing.label}）"
            } else ""

            val itemView = TextView(context).apply {
                text = "$digitStr 键  $statusText"
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(16.dpToPx(), 14.dpToPx(), 16.dpToPx(), 14.dpToPx())
                setBackgroundColor(Color.parseColor("#FF2A2A2A"))
                isClickable = true

                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.bottomMargin = 6.dpToPx()
                layoutParams = lp

                setOnClickListener {
                    keyBindings.setBinding(
                        digitStr,
                        KeyboardKeyBindings.Binding(
                            type = KeyboardKeyBindings.BindingType.BUILTIN,
                            value = action,
                            label = label
                        )
                    )
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "$digitStr 键已绑定：$label", Toast.LENGTH_SHORT)
                    bindingsListSnapshot = keyBindings.getAllBindings()
                    showBindingsListView(holder, bindingsListSnapshot)
                }
            }
            listContainer.addView(itemView)
        }

        scrollView.addView(listContainer)
        contentLayout.addView(scrollView)

        val cancelBtn = TextView(context).apply {
            text = "取消"
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 12.dpToPx() }
            setOnClickListener {
                showBindingsListView(holder, bindingsListSnapshot)
            }
        }
        contentLayout.addView(cancelBtn)

        holder.addView(contentLayout)
    }

    private fun showCustomEditView(
        holder: FrameLayout,
        digit: String,
        existing: KeyboardKeyBindings.CustomIntent,
        existingLabel: String
    ) {
        holder.removeAllViews()

        val contentLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF1A1A1A"))
            setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val titleView = TextView(context).apply {
            text = "编辑 $digit 键绑定"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 16.dpToPx())
        }
        contentLayout.addView(titleView)

        val scrollView = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            isFillViewport = true
        }

        val formContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        // 显示名称
        formContainer.addView(TextView(context).apply {
            text = "显示名称（必填）"
            textSize = 12f
            setTextColor(Color.parseColor("#AAFFFFFF"))
            setPadding(0, 8.dpToPx(), 0, 4.dpToPx())
        })

        val nameInput = EditText(context).apply {
            hint = "例如：打开网页"
            setText(existingLabel)
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#66FFFFFF"))
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            setPadding(12.dpToPx(), 10.dpToPx(), 12.dpToPx(), 10.dpToPx())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            isSingleLine = true
        }
        formContainer.addView(nameInput)

        // Action
        formContainer.addView(TextView(context).apply {
            text = "Intent Action（可选）"
            textSize = 12f
            setTextColor(Color.parseColor("#AAFFFFFF"))
            setPadding(0, 12.dpToPx(), 0, 4.dpToPx())
        })

        val actionInput = EditText(context).apply {
            hint = "android.intent.action.VIEW"
            setText(existing.action)
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#66FFFFFF"))
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            setPadding(12.dpToPx(), 10.dpToPx(), 12.dpToPx(), 10.dpToPx())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            isSingleLine = true
        }
        formContainer.addView(actionInput)

        // Data
        formContainer.addView(TextView(context).apply {
            text = "Data URI（可选）"
            textSize = 12f
            setTextColor(Color.parseColor("#AAFFFFFF"))
            setPadding(0, 12.dpToPx(), 0, 4.dpToPx())
        })

        val dataInput = EditText(context).apply {
            hint = "https://www.example.com"
            setText(existing.data)
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#66FFFFFF"))
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            setPadding(12.dpToPx(), 10.dpToPx(), 12.dpToPx(), 10.dpToPx())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            isSingleLine = true
        }
        formContainer.addView(dataInput)

        // Package
        formContainer.addView(TextView(context).apply {
            text = "Package（可选）"
            textSize = 12f
            setTextColor(Color.parseColor("#AAFFFFFF"))
            setPadding(0, 12.dpToPx(), 0, 4.dpToPx())
        })

        val pkgInput = EditText(context).apply {
            hint = "com.example.app"
            setText(existing.packageName)
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#66FFFFFF"))
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            setPadding(12.dpToPx(), 10.dpToPx(), 12.dpToPx(), 10.dpToPx())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            isSingleLine = true
        }
        formContainer.addView(pkgInput)

        // Category
        formContainer.addView(TextView(context).apply {
            text = "Category（可选）"
            textSize = 12f
            setTextColor(Color.parseColor("#AAFFFFFF"))
            setPadding(0, 12.dpToPx(), 0, 4.dpToPx())
        })

        val catInput = EditText(context).apply {
            hint = "android.intent.category.LAUNCHER"
            setText(existing.category)
            textSize = 14f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#66FFFFFF"))
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            setPadding(12.dpToPx(), 10.dpToPx(), 12.dpToPx(), 10.dpToPx())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            isSingleLine = true
        }
        formContainer.addView(catInput)

        // 快速模板标题
        formContainer.addView(TextView(context).apply {
            text = "快速模板"
            textSize = 12f
            setTextColor(Color.parseColor("#AAFFFFFF"))
            setPadding(0, 16.dpToPx(), 0, 4.dpToPx())
        })

        data class Template(
            val name: String,
            val action: String,
            val data: String,
            val category: String
        )

        val templates = listOf(
            Template("打开网页", "android.intent.action.VIEW", "https://www.baidu.com", ""),
            Template("拨打电话", "android.intent.action.DIAL", "tel:10086", ""),
            Template("发送短信", "android.intent.action.SENDTO", "smsto:10086", ""),
            Template("打开地图", "android.intent.action.VIEW", "geo:0,0?q=北京", ""),
            Template("打开相机", "android.media.action.IMAGE_CAPTURE", "", ""),
            Template("拍视频", "android.media.action.VIDEO_CAPTURE", "", ""),
            Template("打开录音机", "android.provider.MediaStore.RECORD_SOUND", "", ""),
            Template("打开拨号界面", "android.intent.action.DIAL", "", ""),
            Template("打开联系人", "android.intent.action.MAIN", "", "android.intent.category.APP_CONTACTS"),
            Template("打开邮件", "android.intent.action.MAIN", "", "android.intent.category.APP_EMAIL"),
            Template("导航到地点", "android.intent.action.VIEW", "geo:0,0?q=天安门", ""),
            Template("支付宝扫一扫", "android.intent.action.VIEW", "alipays://platformapi/startapp?appId=10000007", ""),
            Template("支付宝付款码", "android.intent.action.VIEW", "alipays://platformapi/startapp?appId=20000056", ""),
            Template("打开设置", "android.settings.SETTINGS", "", ""),
            Template("打开 WiFi", "android.settings.WIFI_SETTINGS", "", ""),
            Template("打开蓝牙", "android.settings.BLUETOOTH_SETTINGS", "", "")
        )

        val rowSize = (templates.size + 1) / 2

        for (rowIndex in 0 until 2) {
            val startIdx = rowIndex * rowSize
            val endIdx = minOf(startIdx + rowSize, templates.size)
            if (startIdx >= templates.size) break

            val hScroll = android.widget.HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = 4.dpToPx()
                }
            }

            val hRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            for (i in startIdx until endIdx) {
                val tpl = templates[i]
                val tBtn = TextView(context).apply {
                    text = tpl.name
                    textSize = 12f
                    setTextColor(Color.parseColor("#FF88CCFF"))
                    gravity = Gravity.CENTER
                    setPadding(14.dpToPx(), 10.dpToPx(), 14.dpToPx(), 10.dpToPx())
                    setBackgroundColor(Color.parseColor("#FF222222"))

                    val lp = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    lp.rightMargin = 6.dpToPx()
                    layoutParams = lp

                    setOnClickListener {
                        nameInput.setText(tpl.name)
                        actionInput.setText(tpl.action)
                        dataInput.setText(tpl.data)
                        catInput.setText(tpl.category)
                    }
                }
                hRow.addView(tBtn)
            }

            hScroll.addView(hRow)
            formContainer.addView(hScroll)
        }

        scrollView.addView(formContainer)
        contentLayout.addView(scrollView)

        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.topMargin = 12.dpToPx()
            layoutParams = lp
            gravity = Gravity.CENTER
        }

        val saveBtn = TextView(context).apply {
            text = "保存绑定"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A8A4A"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f).apply {
                setMargins(4.dpToPx(), 0, 4.dpToPx(), 0)
            }
            setOnClickListener {
                val name = nameInput.text.toString().trim()
                val action = actionInput.text.toString().trim()
                val data = dataInput.text.toString().trim()
                val pkg = pkgInput.text.toString().trim()
                val cat = catInput.text.toString().trim()

                if (name.isEmpty()) {
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "请填写显示名称", Toast.LENGTH_SHORT)
                    return@setOnClickListener
                }

                if (action.isEmpty() && data.isEmpty() && pkg.isEmpty()) {
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "至少填写 Action / Data / Package 之一", Toast.LENGTH_SHORT)
                    return@setOnClickListener
                }

                val custom = KeyboardKeyBindings.CustomIntent(
                    action = action,
                    data = data,
                    packageName = pkg,
                    category = cat
                )

                keyBindings.setBinding(
                    digit,
                    KeyboardKeyBindings.Binding(
                        type = KeyboardKeyBindings.BindingType.CUSTOM,
                        value = custom.toJson(),
                        label = name
                    )
                )

                ru.queuejw.lumetro.utils.FloatToast.show(context, "$digit 键已绑定：$name", Toast.LENGTH_SHORT)

                val updated = keyBindings.getAllBindings()
                bindingsListSnapshot = updated
                showBindingsListView(holder, updated)
            }
        }
        buttonRow.addView(saveBtn)

        val cancelBtn = TextView(context).apply {
            text = "取消"
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4.dpToPx(), 0, 4.dpToPx(), 0)
            }
            setOnClickListener {
                showBindingsListView(holder, bindingsListSnapshot)
            }
        }
        buttonRow.addView(cancelBtn)

        contentLayout.addView(buttonRow)

        holder.addView(contentLayout)
    }

    private fun showClearConfirmView(
        holder: FrameLayout,
        digit: String,
        binding: KeyboardKeyBindings.Binding
    ) {
        holder.removeAllViews()

        val contentLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF1A1A1A"))
            setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val titleView = TextView(context).apply {
            text = "清除绑定"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 12.dpToPx())
        }
        contentLayout.addView(titleView)

        val msgView = TextView(context).apply {
            text = "确定要清除 $digit 键的绑定\n（${binding.label}）吗？"
            textSize = 14f
            setTextColor(Color.parseColor("#CCFFFFFF"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 20.dpToPx())
        }
        contentLayout.addView(msgView)

        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val confirmBtn = TextView(context).apply {
            text = "清除"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FFCC3333"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4.dpToPx(), 0, 4.dpToPx(), 0)
            }
            setOnClickListener {
                try {
                    keyBindings.clearBinding(digit)
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "$digit 键绑定已清除", Toast.LENGTH_SHORT)

                    val remaining = keyBindings.getAllBindings()
                    bindingsListSnapshot = remaining
                    if (remaining.isEmpty()) {
                        dismissBindingsDialog()
                    } else {
                        showBindingsListView(holder, remaining)
                    }
                } catch (e: Exception) {
                    Log.e("AppListPanel", "clearBinding failed", e)
                }
            }
        }
        buttonRow.addView(confirmBtn)

        val cancelBtn = TextView(context).apply {
            text = "取消"
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4.dpToPx(), 0, 4.dpToPx(), 0)
            }
            setOnClickListener {
                showBindingActionMenu(holder, digit, binding)
            }
        }
        buttonRow.addView(cancelBtn)

        contentLayout.addView(buttonRow)

        holder.addView(contentLayout)
    }

    private fun showClearAllConfirmView(holder: FrameLayout) {
        holder.removeAllViews()

        val contentLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#FF1A1A1A"))
            setPadding(16.dpToPx(), 16.dpToPx(), 16.dpToPx(), 16.dpToPx())
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val titleView = TextView(context).apply {
            text = "清除全部绑定"
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 12.dpToPx())
        }
        contentLayout.addView(titleView)

        val msgView = TextView(context).apply {
            text = "确定要清除所有数字键的绑定吗？"
            textSize = 14f
            setTextColor(Color.parseColor("#CCFFFFFF"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 20.dpToPx())
        }
        contentLayout.addView(msgView)

        val buttonRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val confirmBtn = TextView(context).apply {
            text = "全部清除"
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FFCC3333"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4.dpToPx(), 0, 4.dpToPx(), 0)
            }
            setOnClickListener {
                try {
                    for (digit in 0..9) {
                        keyBindings.clearBinding(digit.toString())
                    }
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "已清除全部绑定", Toast.LENGTH_SHORT)
                    dismissBindingsDialog()
                } catch (e: Exception) {
                    Log.e("AppListPanel", "clearAll failed", e)
                }
            }
        }
        buttonRow.addView(confirmBtn)

        val cancelBtn = TextView(context).apply {
            text = "取消"
            textSize = 14f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
            setPadding(16.dpToPx(), 12.dpToPx(), 16.dpToPx(), 12.dpToPx())
            setBackgroundColor(Color.parseColor("#FF2A2A2A"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4.dpToPx(), 0, 4.dpToPx(), 0)
            }
            setOnClickListener {
                showBindingsListView(holder, bindingsListSnapshot)
            }
        }
        buttonRow.addView(cancelBtn)

        contentLayout.addView(buttonRow)

        holder.addView(contentLayout)
    }

    private fun dismissBindingsDialog() {
        try {
            bindingsDialogView?.let { view ->
                try { windowManager.removeView(view) } catch (e: Exception) { }
            }
        } catch (e: Exception) {
            Log.e("AppListPanel", "dismissBindingsDialog failed", e)
        }
        bindingsDialogView = null
        bindingsDialogParams = null
        bindingsContentHolder = null

        refreshKeyboardBindings()
    }

    // ============================================================

    private fun createSpecialKey(
    label: String,
    showUnfrozenApps: Boolean = false,
    showFrozenApps: Boolean = false,
    isBackspace: Boolean = false,
    isShowAll: Boolean = false,
    isClearAll: Boolean = false,
    isNotificationCenter: Boolean = false,
    isControlCenter: Boolean = false,
    isHideKey: Boolean = false,
    isPowerSaveKey: Boolean = false
): View {

    // ========== "隐藏"键：主文字"隐藏" + 下方小字"锁定" ==========
    if (isHideKey) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.9f).apply {
                setMargins(workbenchStyle.keyGapDp.dpToPx(), 0, workbenchStyle.keyGapDp.dpToPx(), 0)
            }
            background = createKeycapBackground()
            isClickable = true
            isLongClickable = true

            setOnClickListener {
                onHidePanel()
                onHideWorkbench?.invoke()
            }

            setOnLongClickListener {
                onHidePanel()
                onLockRequested?.invoke()
                ru.queuejw.lumetro.utils.FloatToast.show(context, "已隐藏并锁定", Toast.LENGTH_SHORT)
                true
            }
        }

        val mainText = TextView(context).apply {
            text = "隐藏"
            textSize = workbenchStyle.functionTextSizeSp.toFloat()
            setTextColor(primaryTextColor())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            maxLines = 1
            includeFontPadding = false
        }
        container.addView(mainText)

        val subText = TextView(context).apply {
            text = "锁定"
            textSize = workbenchStyle.subTextSizeSp.toFloat()
            setTextColor(subTextColor())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 1.dpToPx()
            }
            maxLines = 1
            includeFontPadding = false
        }
        container.addView(subText)

        return container
    }

    // ========== "控制"键：主文字"控制" + 下方小字"省电"，长按触发省电图层 ==========
    if (isPowerSaveKey) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.9f).apply {
                setMargins(workbenchStyle.keyGapDp.dpToPx(), 0, workbenchStyle.keyGapDp.dpToPx(), 0)
            }
            background = createKeycapBackground()
            isClickable = true
            isLongClickable = true

            // 短按：原行为（打开控制中心）
            setOnClickListener {
                onOpenControlCenter?.invoke()
            }

            // 长按：省电图层
            setOnLongClickListener {
                onHidePanel()
                onPowerSaveRequested?.invoke()
                ru.queuejw.lumetro.utils.FloatToast.show(context, "已进入省电图层", Toast.LENGTH_SHORT)
                true
            }
        }

        val mainText = TextView(context).apply {
            text = "控制"
            textSize = workbenchStyle.functionTextSizeSp.toFloat()
            setTextColor(primaryTextColor())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            maxLines = 1
            includeFontPadding = false
        }
        container.addView(mainText)

        val subText = TextView(context).apply {
            text = "省电"
            textSize = workbenchStyle.subTextSizeSp.toFloat()
            setTextColor(subTextColor())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 1.dpToPx()
            }
            maxLines = 1
            includeFontPadding = false
        }
        container.addView(subText)

        return container
    }

    // ========== 其他键（原有逻辑） ==========
    return TextView(context).apply {
        text = label
        textSize = workbenchStyle.functionTextSizeSp.toFloat()
        setTextColor(primaryTextColor())
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.9f).apply {
            setMargins(workbenchStyle.keyGapDp.dpToPx(), 0, workbenchStyle.keyGapDp.dpToPx(), 0)
        }
        background = createMacKeyBackground()

        setOnClickListener {
            when {
                showUnfrozenApps -> showUnfrozenApps()
                showFrozenApps -> showFrozenApps()
                isBackspace -> handleBackspace()
                isShowAll -> { clearT9Input() }
                isClearAll -> { clearT9Input() }
                isNotificationCenter -> onOpenNotificationCenter?.invoke()
                isControlCenter -> onOpenControlCenter?.invoke()
            }
        }

        if (showFrozenApps) {
            setOnLongClickListener { performOneKeyFreeze(); true }
        }

        if (isBackspace) {
            setOnLongClickListener { startContinuousClear(); true }
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { stopContinuousClear(); false }
                    else -> false
                }
            }
        }
    }
}

    

    fun unlockLockOverlay() {
        lockOverlay?.unlock()
        onUnlockRequested?.invoke()
    }

    private fun createDigitKey(digit: String, letters: String): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(workbenchStyle.keyGapDp.dpToPx(), 0, workbenchStyle.keyGapDp.dpToPx(), 0)
            }
            background = createKeycapBackground()
            isClickable = true
            // v4.5: 九键长按快捷功能整体移除（能力迁至本地搜索「快捷」栏），数字键回归纯 T9 输入。
            isLongClickable = false

            setOnClickListener {
                handleT9Input(digit)
            }
        }

        val mainText = TextView(context).apply {
            text = if (letters.isEmpty()) digit else "$digit $letters"
            textSize = workbenchStyle.digitTextSizeSp.toFloat()
            setTextColor(primaryTextColor())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            maxLines = 1
            includeFontPadding = false
        }
        container.addView(mainText)
        // v4.5: 键帽不再显示绑定 label（快捷已在本地搜索「快捷」栏统一管理）。
        return container
    }

    private fun launchBinding(binding: KeyboardKeyBindings.Binding) {
        // v7.39: 「已冻结 / 未冻结 / 全部列表」保持 AI 悬浮窗常驻，其余先收起（只收浮层、不动 task）
        val keepFloat = binding.type == KeyboardKeyBindings.BindingType.BUILTIN &&
            KeyboardKeyBindings.BuiltinAction.isListAction(binding.value)
        if (!keepFloat) {
            try { ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloat() } catch (e: Exception) {}
        }
        when (binding.type) {
            KeyboardKeyBindings.BindingType.APP -> {
                try {
                    // v6.0: 冻结应用先解冻再拉起（Shizuku），失败不阻断后续 startActivity
                    ru.queuejw.lumetro.components.freeze.FreezeManager.ensureUnfrozenForLaunch(context, binding.value)
                    val intent = context.packageManager.getLaunchIntentForPackage(binding.value)
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                        onHidePanel()
                    } else {
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "应用未安装", Toast.LENGTH_SHORT)
                    }
                } catch (e: Exception) {
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "启动失败: ${e.message}", Toast.LENGTH_SHORT)
                }
            }

            KeyboardKeyBindings.BindingType.SHORTCUT -> {
                try {
                    val parts = binding.value.split("|")
                    val action = parts[0]
                    val intent = Intent(action)

                    if (parts.size > 1) {
                        val extra = parts[1]
                        if (extra.startsWith("http")) {
                            intent.data = android.net.Uri.parse(extra)
                        } else {
                            intent.addCategory(extra)
                        }
                    }

                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    onHidePanel()
                } catch (e: Exception) {
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "启动快捷方式失败: ${e.message}", Toast.LENGTH_SHORT)
                }
            }

            KeyboardKeyBindings.BindingType.CUSTOM -> {
                try {
                    val custom = KeyboardKeyBindings.CustomIntent.fromJson(binding.value)
                    val intent = Intent()

                    if (custom.action.isNotEmpty()) {
                        intent.action = custom.action
                    }
                    if (custom.data.isNotEmpty()) {
                        intent.data = android.net.Uri.parse(custom.data)
                    }
                    if (custom.packageName.isNotEmpty()) {
                        intent.setPackage(custom.packageName)
                    }
                    if (custom.category.isNotEmpty()) {
                        intent.addCategory(custom.category)
                    }

                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

                    if (intent.action == null && intent.data == null && custom.packageName.isEmpty()) {
                        ru.queuejw.lumetro.utils.FloatToast.show(context, "自定义 Intent 缺少 action/data/package", Toast.LENGTH_SHORT)
                        return
                    }

                    context.startActivity(intent)
                    onHidePanel()
                } catch (e: Exception) {
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "启动自定义 Intent 失败: ${e.message}", Toast.LENGTH_SHORT)
                }
            }

            KeyboardKeyBindings.BindingType.AI_TASK -> {
                // 常用任务已下线，AI 改为会话输入
                ru.queuejw.lumetro.utils.FloatToast.show(context, "AI 任务已改为会话输入，请点上方输入条使用", Toast.LENGTH_SHORT)
            }

            KeyboardKeyBindings.BindingType.BUILTIN -> {
                onHidePanel()
                Handler(Looper.getMainLooper()).postDelayed({
                    executeBuiltin(context, binding.value)   // v7.14: 统一内置动作执行入口
                }, 200L)
            }

            else -> {}
        }
    }

    /**
     * 展开会话浮层前，把九键窗口里所有可能持有 IME 焦点的输入框释放掉。
     * 否则输入法仍绑定在九键面板上，新独立窗口拿不到 IME token（键盘不弹），
     * 而且点击 AI 窗会先被底层窗口当成外部点击，把整个工作台收起。
     */
    private fun prepareForAiChat() {
        aiTaskBar?.releaseFocus()
        searchEditTextRef?.get()?.let { search ->
            search.clearFocus()
            val imm = context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(search.windowToken, 0)
        }
        clearT9Input()
    }

    /**
     * 打开独立会话页（回退到 Activity 窗口）。
     * 悬浮窗方案在这台 ROM 上既拿不到 IME token，触摸又被更高层的工作台窗口
     * 拦截（表现为点窗内就整体消失），所以改由 Activity 承载对话。
     * 只收起九键面板（应用列表窗口）；工作台 dock 保持常驻，会话页底部
     * 按 dock 实际高度避让，不重叠也不留多余空白。
     */
    private fun openAiConsole(prefill: String? = null) {
        prepareForAiChat()
        // 九键面板（含 AI 栏本身）要收起；工作台 dock 保留在会话页上。
        onHidePanel?.invoke()
        val intent = Intent(context.applicationContext, AiConsoleActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!prefill.isNullOrEmpty()) putExtra(AiConsoleActivity.EXTRA_PREFILL, prefill)
        }
        runCatching { context.applicationContext.startActivity(intent) }
    }

    /** 展开会话页；若会话已建立则拉取权威历史 */
    private fun expandAiChat() {
        AiConsoleClient.init(context)
        openAiConsole()
        if (AiConsoleClient.messages.isEmpty()) {
            AiConsoleClient.refreshHistory()
        }
    }

    /** 从输入条直接发送一条消息，并打开会话页查看回复 */
    private fun sendAiText(text: String) {
        AiConsoleClient.init(context)
        openAiConsole(text)
    }

    private fun createKeyButton(key: KeyData): View {
        return TextView(context).apply {
            text = "${key.label} ${key.letters}"
            textSize = 14f
            setTextColor(Color.parseColor("#FFE8E8E8"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(workbenchStyle.keyGapDp.dpToPx(), 0, workbenchStyle.keyGapDp.dpToPx(), 0)
            }
            background = createKeycapBackground()
            setOnClickListener { handleT9Input(key.label) }
        }
    }

    private fun createKeycapBackground(): android.graphics.drawable.Drawable {
        return keycapState?.newDrawable()?.mutate() ?: createMacKeyBackground()
    }

    private fun createMacKeyBackground(): android.graphics.drawable.Drawable {
        return ru.queuejw.lumetro.components.ui.keycap.KeycapHelper.create(
            context = context,
            cornerDp = workbenchStyle.keycapCornerDp.toFloat(),
            depthDp = workbenchStyle.keycapDepthDp.toFloat(),
            baseColor = WorkbenchStyle.colorOf(workbenchStyle.keyPressedTopColor),
            topColor = WorkbenchStyle.colorOf(workbenchStyle.keyTopColor),
            bottomColor = WorkbenchStyle.colorOf(workbenchStyle.keyBottomColor),
            pressedTopColor = WorkbenchStyle.colorOf(workbenchStyle.keyPressedTopColor),
            pressedBottomColor = WorkbenchStyle.colorOf(workbenchStyle.keyPressedBottomColor),
            frameVisible = workbenchStyle.keycapFrameEnabled,
            frameImage = keycapFrameImage,
            frameAlpha = workbenchStyle.keycapFrameAlpha * 255 / 100,
            image = keycapImage,
            style = workbenchStyle.keycapStyle
        )
    }

    private fun primaryTextColor(): Int = WorkbenchStyle.colorOf(workbenchStyle.primaryTextColor)

    private fun subTextColor(): Int = WorkbenchStyle.colorOf(workbenchStyle.subTextColor)

    private fun handleT9Input(digit: String) {
        t9Input.append(digit)
        isT9Mode = true
        val input = t9Input.toString()
        searchEditTextRef?.get()?.text = input
        filterAppsByT9(input)
    }

    private fun handleBackspace() {
        if (t9Input.isNotEmpty()) {
            t9Input.deleteCharAt(t9Input.length - 1)
            val input = t9Input.toString()
            searchEditTextRef?.get()?.text = input
            if (input.isEmpty()) {
                isT9Mode = false
                val visibleApps = getVisibleApps()
                onAppsChanged(visibleApps.sortedBy { it.mName })
            } else {
                filterAppsByT9(input)
            }
        }
    }

    private fun startContinuousClear() {
        stopContinuousClear()
        val runnable = object : Runnable {
            override fun run() {
                if (t9Input.isNotEmpty()) {
                    t9Input.clear()
                    isT9Mode = false
                    searchEditTextRef?.get()?.text = ""
                    val visibleApps = getVisibleApps()
                    onAppsChanged(visibleApps.sortedBy { it.mName })
                }
                stopContinuousClear()
            }
        }
        clearRunnable = runnable
        clearHandler.postDelayed(runnable, 300)
    }

    private fun stopContinuousClear() {
        clearRunnable?.let { runnable ->
            clearHandler.removeCallbacks(runnable)
        }
        clearRunnable = null
    }

    fun clearT9Input() {
        t9Input.clear()
        isT9Mode = false
        searchEditTextRef?.get()?.text = ""
        val visibleApps = getVisibleApps()
        onAppsChanged(visibleApps.sortedBy { it.mName })
    }

    /** v7.56: 纯数字输入（如 "123"）与名称中的数字段（如 "交管12123"）匹配。
     *  原先只比 firstLetters / firstEncoded 的前缀，数字夹在中文后面时永远搜不到。
     *  数字段完全命中 > 前缀 > 包含 > 名称任意处包含；仅对纯数字 q 生效，避免字母输入噪音。 */
    private fun digitMatchBase(nameLow: String, q: String): Int {
        if (q.isEmpty() || !q.all { it in '0'..'9' }) return 0
        var best = 0
        var i = 0
        while (i < nameLow.length) {
            if (nameLow[i] in '0'..'9') {
                val start = i
                while (i < nameLow.length && nameLow[i] in '0'..'9') i++
                val seg = nameLow.substring(start, i)
                val s = when {
                    seg == q -> 50000
                    seg.startsWith(q) -> 30000
                    seg.contains(q) -> 20000
                    else -> 0
                }
                if (s > best) best = s
            } else i++
        }
        if (best == 0 && nameLow.contains(q)) best = 15000
        return best
    }

    /** v3.2.34: AI 窗严格两层匹配（用户定调）——
     *  层1「完全命中」：仅当输入与 App 英文名 / 中文名 / 数字名**完全相等**才算精确，
     *     给压倒性 tier，永远排在最前；不再认全拼前缀、包含、英文名前缀、应用名包含等
     *     模糊命中（这些是“输入一个字母跳出一堆应用”的噪音源）。
     *  层2「首字母 + 积分」：其余情况走首字母匹配 + T9 兜底 + 点击积分。T9 兜底保留，
     *     因为微信等输入法九键吐出的字母不稳定（wx/xz/xx/ww），但其 T9 码恒为 99，
     *     与微信首字母 wx 的码一致——这是“按 99 靠积分命中微信”的关键。
     *  横屏物理九键仍走 filterAppsByT9/handleT9Input，不受影响。 */
    fun matchAppsFromAiQuery(letters: String) {
        // v3.2.35: 微信输入法智能联想会自动插入空格（如 "w x" / "微 信"），
        // 匹配前去掉所有 Unicode 空白（含空格、全角空格 U+3000、不换行空格），
        // 让空格不干扰完全命中与首字母匹配。
        val raw = letters.lowercase().filter { c -> !c.isWhitespace() && c != '\u3000' && c != '\u00a0' }
        ExternalLogger.log("AppListPanel", "AI窗输入 q='$raw'(原始='${letters.trim()}')")
        if (raw.isEmpty()) {
            clearT9Input()
            return
        }
        // 拼音库用 v 表示 ü；把输入法吐出的 ü 归一成 v。
        val q = raw.replace('ü', 'v')
        // T9 兜底码：输入法联想吐的字母不稳定，但同一物理键的 T9 码恒定。
        val t9 = encodeToT9(q)

        val visible = getVisibleApps()
        if (visible.isEmpty()) {
            // 冷启动可能尚未加载应用列表：异步拉取后回到主线程重入。
            coroutineScope.launch(Dispatchers.IO) {
                try {
                    val manager = WorkbenchManager.getInstance()
                    val apps = manager?.getCachedApps() ?: emptyList()
                    withContext(Dispatchers.Main) {
                        if (apps.isNotEmpty()) {
                            allApps = apps
                            pinyinCache.clear()
                            matchAppsFromAiQuery(q)
                        } else {
                            onAppsChanged(emptyList())
                        }
                    }
                } catch (e: Exception) {
                    withContext(Dispatchers.Main) { onAppsChanged(emptyList()) }
                }
            }
            return
        }
        try {
            if (pinyinCache.isEmpty()) for (app in visible) getPinyinCache(app)
            if (clickHistory.isEmpty()) loadClickHistory()

            // v5.0: 匹配候选 = 真实应用 + 快捷(0-9 绑定) + 收藏任务，统一走同一套
        // 完全命中/首字母/T9 打分。虚拟项用特殊包名前缀标记，点击时由工作台分流执行。
        val candidates = mutableListOf<App>()
            candidates.addAll(visible)
            try {
                val binds = KeyboardKeyBindings.getInstance(context).getAllBindings()
                for ((digit, b) in binds) {
                    val label = b.label.ifEmpty { b.value }
                    if (label.isNotEmpty())
                        candidates.add(App("快捷·$label", "cxsc:$digit", 0))
                }
                val replays = ru.queuejw.lumetro.web.TaskReplayStore.getInstance(context).list()
                for (tr in replays) {
                    if (tr.title.isNotEmpty())
                        candidates.add(App("任务·${tr.title}", "cxtask:${tr.id}", 0))
                }
            } catch (e: Exception) {}
            ExternalLogger.log("AppListPanel", "  AI窗候选=${candidates.size}(应用=${visible.size}+快捷/任务=${candidates.size - visible.size})")

            val scored = mutableListOf<SearchResult>()
            var exactHits = 0
            var firstHits = 0
            var t9Hits = 0
            for (app in candidates) {
                val cache = getPinyinCache(app)
                val fl = cache.firstLetters          // 真实拼音首字母，如 weixin → wx
                val nameLow = app.mName.lowercase()

                val clickCount = getClickCount(app.mPackage ?: "")
                val clickBonus = when {
                    clickCount >= 20 -> 1500
                    clickCount >= 10 -> 1000
                    clickCount >= 5 -> 500
                    clickCount >= 3 -> 300
                    clickCount >= 1 -> 100
                    else -> 0
                }

                // —— 层1：完全命中（英文名 / 中文名 / 数字名 完全相等）——
                // tier 100000 保证任何完全命中都压过所有首字母层结果。
                val nameExactly = nameLow == q
                val englishExactly = extractEnglishParts(app.mName).any { it.lowercase() == q }
                if (nameExactly || englishExactly) {
                    exactHits++
                    scored.add(SearchResult(app, 100000 + clickBonus, "完全命中"))
                    continue
                }

                // —— 层2：首字母 + T9 兜底 + 积分 ——
                // tier 10000；真实首字母分高于 T9 兜底，二者取高，再叠加积分排序。
                val firstBase = when {
                    fl == q -> 900                            // 首字母精确：wx → 微信
                    fl.startsWith(q) -> 700 + (q.length * 10) // 首字母前缀
                    else -> 0
                }
                val t9Base = when {
                    cache.firstEncoded == t9 -> 600            // T9 首字母精确：xz→99→微信
                    cache.firstEncoded.startsWith(t9) -> 450  // T9 首字母前缀（短输入）
                    else -> 0
                }
                val digitBase = digitMatchBase(nameLow, q)     // v7.56: 纯数字 → 名称数字段
                val base = maxOf(firstBase, t9Base, digitBase)
                if (base > 0) {
                    if (digitBase >= firstBase && digitBase >= t9Base) t9Hits++
                    else if (firstBase >= t9Base) firstHits++ else t9Hits++
                    scored.add(SearchResult(app, 10000 + base + clickBonus, ""))
                }
            }

            val results = scored.sortedByDescending { it.score }.take(50).map { it.app }
            ExternalLogger.log("AppListPanel",
                "  → 命中=${results.size} q='$q' t9='$t9' 完全=$exactHits 首字母=$firstHits T9=$t9Hits")
            if (results.isEmpty()) {
                onAppsChanged(visible.sortedBy { it.mName })
            } else {
                onAppsChanged(results)
            }
        } catch (e: Exception) {
            ExternalLogger.log("AppListPanel", "  → 匹配异常 ${e.message}")
            clearT9Input()
        }
    }

    /** v3.2.18: 竖屏由宿主调用，弹出/收起取代九键的原生 AI 窗 */
    fun showAiWindow() { aiChatOverlay?.show() }
    fun hideAiWindow() { aiChatOverlay?.hide() }
    fun isAiWindowVisible(): Boolean = aiChatOverlay?.isVisible() == true

    fun clearSearch() {
        clearT9Input()
        searchEditTextRef?.get()?.text = ""
        // 面板收起时关闭 AI 对话独立窗口，避免浮层残留在桌面上
        if (aiChatOverlay?.isVisible() == true) aiChatOverlay?.hide()
    }

    private fun showFrozenApps() {
        val visibleApps = getVisibleApps()
        val frozenApps = visibleApps.filter { app ->
            app.mPackage?.let { FreezeManager.isFrozen(context, it) } ?: false
        }
        if (frozenApps.isEmpty()) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "没有已冻结的应用", Toast.LENGTH_SHORT)
            return
        }
        onAppsChanged(frozenApps.sortedBy { it.mName })
    }

    private fun showUnfrozenApps() {
        val visibleApps = getVisibleApps()
        val unfrozenApps = visibleApps.filter { app ->
            app.mPackage?.let { !FreezeManager.isFrozen(context, it) } ?: true
        }
        if (unfrozenApps.isEmpty()) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "没有未冻结的应用", Toast.LENGTH_SHORT)
            return
        }
        onAppsChanged(unfrozenApps.sortedBy { it.mName })
    }

    private fun performOneKeyFreeze() {
    val sh = ShizukuHelper.getInstance()
    ShizukuHelper.getInstance().checkStatus()
    if (!sh.isReady()) {
        ru.queuejw.lumetro.utils.FloatToast.show(context, "Shizuku 未就绪", Toast.LENGTH_SHORT)
        return
    }
    val list = FreezeManager.getList(context)
    if (list.isEmpty()) {
        ru.queuejw.lumetro.utils.FloatToast.show(context, "冻结列表为空", Toast.LENGTH_SHORT)
        return
    }

    // ========== 收起九键面板 + 回主页 ==========
    onHidePanel()
    try {
        val svc = overlayContext as? AccessibilityService
        svc?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    } catch (e: Exception) {
        // 忽略
    }
    // ==========================================

    coroutineScope.launch(Dispatchers.IO) {
        var count = 0
        for (pkg in list) {
            if (FreezeManager.isFrozen(context, pkg)) continue
            iconLoader.getIconForPackage(context, pkg)
            if (sh.freezeApp(pkg)) {
                FreezeManager.setFrozen(context, pkg, true)
                count++
                delay(50)
            }
        }
        withContext(Dispatchers.Main) {
            ru.queuejw.lumetro.utils.FloatToast.show(context, "已冻结 $count 个应用", Toast.LENGTH_SHORT)
            onRefreshTiles()
            onRefreshApps()
        }
    }
}

    fun loadApps(apps: List<App>) {
        allApps = apps
        pinyinCache.clear()
        val visibleApps = getVisibleApps()
        for (app in visibleApps) getPinyinCache(app)
        buildSearchIndex(visibleApps)
        loadClickHistory()
        onAppsChanged(visibleApps.sortedBy { it.mName })
    }

    fun refresh(apps: List<App>) {
        if (apps.isEmpty()) {
            if (allApps.isNotEmpty()) {
                val visibleApps = getVisibleApps()
                onAppsChanged(visibleApps.sortedBy { it.mName })
                return
            }
            coroutineScope.launch(Dispatchers.IO) {
                try {
                    val manager = WorkbenchManager.getInstance()
                    val cachedApps = manager?.getCachedApps() ?: emptyList()
                    if (cachedApps.isNotEmpty()) {
                        withContext(Dispatchers.Main) {
                            allApps = cachedApps
                            val visibleApps = getVisibleApps()
                            pinyinCache.clear()
                            for (app in visibleApps) getPinyinCache(app)
                            buildSearchIndex(visibleApps)
                            onAppsChanged(visibleApps.sortedBy { it.mName })
                            loadClickHistory()
                        }
                    }
                } catch (e: Exception) {
                }
            }
            return
        }

        allApps = apps
        pinyinCache.clear()
        val visibleApps = getVisibleApps()
        for (app in visibleApps) getPinyinCache(app)
        buildSearchIndex(visibleApps)

        if (!isT9Mode) {
            onAppsChanged(visibleApps.sortedBy { it.mName })
        }
    }

    fun clearResources() {
        aiChatOverlay?.hide()
        searchHandler.removeCallbacksAndMessages(null)
        searchRunnable = null
        loadIconJob?.cancel()
        loadDataJob?.cancel()
        stopContinuousClear()
        lockOverlay?.unlock()
        lockOverlay = null
        pinyinCache.clear()
        firstLetterIndex.clear()
        fullPinyinIndex.clear()
        namePrefixIndex.clear()
        iconCache.clear()
        clickHistory.clear()
        t9Input.clear()
        dismissBindingsDialog()
    }

    private fun Int.dpToPx(): Int {
        return (this * context.resources.displayMetrics.density).toInt()
    }

    companion object {
        /**
         * v4.4: 供「本机搜索槽快捷界面」点击九键长按绑定时复用——等价于实例方法
         * launchBinding 的各分支，但不依赖面板实例/onHidePanel。保持 Kotlin 侧实现，
         * 避开 BUILTIN 分支里 PinPoolFloating(默认参数)/TriggerSide(object) 的 Java 互操作坑。
         */
        @JvmStatic
        fun executeBindingForShortcut(ctx: android.content.Context, binding: KeyboardKeyBindings.Binding) {
            // v7.39: 「已冻结 / 未冻结 / 全部列表」保持 AI 悬浮窗常驻，其余快捷键先收起
            val keepFloat = binding.type == KeyboardKeyBindings.BindingType.BUILTIN &&
                KeyboardKeyBindings.BuiltinAction.isListAction(binding.value)
            if (!keepFloat) {
                try { ru.queuejw.lumetro.web.WebConsoleActivity.collapseFloat() } catch (e: Exception) {}
            }
            when (binding.type) {
                KeyboardKeyBindings.BindingType.APP -> {
                    try {
                        // v6.0: 冻结应用先解冻再拉起（Shizuku），失败不阻断后续 startActivity
                        ru.queuejw.lumetro.components.freeze.FreezeManager.ensureUnfrozenForLaunch(ctx, binding.value)
                        val intent = ctx.packageManager.getLaunchIntentForPackage(binding.value)
                        if (intent != null) {
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            ctx.startActivity(intent)
                        } else {
                            ru.queuejw.lumetro.utils.FloatToast.show(ctx, "应用未安装", Toast.LENGTH_SHORT)
                        }
                    } catch (e: Exception) {
                        ru.queuejw.lumetro.utils.FloatToast.show(ctx, "启动失败: ${e.message}", Toast.LENGTH_SHORT)
                    }
                }
                KeyboardKeyBindings.BindingType.SHORTCUT -> {
                    try {
                        val parts = binding.value.split("|")
                        val intent = Intent(parts[0])
                        if (parts.size > 1) {
                            val extra = parts[1]
                            if (extra.startsWith("http")) intent.data = android.net.Uri.parse(extra)
                            else intent.addCategory(extra)
                        }
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ctx.startActivity(intent)
                    } catch (e: Exception) {
                        ru.queuejw.lumetro.utils.FloatToast.show(ctx, "启动快捷方式失败: ${e.message}", Toast.LENGTH_SHORT)
                    }
                }
                KeyboardKeyBindings.BindingType.CUSTOM -> {
                    try {
                        val custom = KeyboardKeyBindings.CustomIntent.fromJson(binding.value)
                        val intent = Intent()
                        if (custom.action.isNotEmpty()) intent.action = custom.action
                        if (custom.data.isNotEmpty()) intent.data = android.net.Uri.parse(custom.data)
                        if (custom.packageName.isNotEmpty()) intent.setPackage(custom.packageName)
                        if (custom.category.isNotEmpty()) intent.addCategory(custom.category)
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        if (intent.action == null && intent.data == null && custom.packageName.isEmpty()) {
                            ru.queuejw.lumetro.utils.FloatToast.show(ctx, "自定义 Intent 缺少 action/data/package", Toast.LENGTH_SHORT)
                            return
                        }
                        ctx.startActivity(intent)
                    } catch (e: Exception) {
                        ru.queuejw.lumetro.utils.FloatToast.show(ctx, "启动自定义 Intent 失败: ${e.message}", Toast.LENGTH_SHORT)
                    }
                }
                KeyboardKeyBindings.BindingType.BUILTIN -> {
                    Handler(Looper.getMainLooper()).postDelayed({
                        executeBuiltin(ctx, binding.value)
                    }, 200L)
                }
                else -> {}
            }
        }

        /** v7.14: 内置动作 / 老版九键快捷项 / 常用系统快捷的统一执行入口。 */
        @JvmStatic
        fun executeBuiltin(ctx: android.content.Context, action: String) {
            val B = KeyboardKeyBindings.BuiltinAction
            when (action) {
                B.SCREEN_CONTENT -> {
                    if (!SidebarAccessibilityService.startScreenContent()) {
                        ru.queuejw.lumetro.utils.FloatToast.show(ctx, "请先开启 Lumetro 无障碍服务", Toast.LENGTH_SHORT)
                    }
                }
                B.CLIPBOARD_CONTENT -> {
                    try {
                        ctx.startActivity(
                            Intent(ctx, ClipboardContentActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        )
                    } catch (e: Exception) {
                        ru.queuejw.lumetro.utils.FloatToast.show(ctx, "启动失败: ${e.message}", Toast.LENGTH_SHORT)
                    }
                }
                B.PIN_POOL -> {
                    try {
                        ru.queuejw.lumetro.pin.PinPoolFloating.start(
                            ctx.applicationContext, side = ru.queuejw.lumetro.gesture.TriggerSide.peek()
                        )
                    } catch (e: Exception) {
                        ru.queuejw.lumetro.utils.FloatToast.show(ctx, "启动失败: ${e.message}", Toast.LENGTH_SHORT)
                    }
                }
                B.FROZEN_LIST, B.UNFROZEN_LIST, B.ALL_LIST -> {
                    val filter = when (action) {
                        B.FROZEN_LIST -> "frozen"
                        B.UNFROZEN_LIST -> "unfrozen"
                        else -> "all"
                    }
                    try {
                        // v7.39: 三个列表动作不收起浮层，直接传过滤参数刷工作台图标
                        ru.queuejw.lumetro.components.freeform.WorkbenchManager.getInstance()
                            ?.showAppsList(keepFloat = true, filterOverride = filter)
                    } catch (e: Exception) {
                        ru.queuejw.lumetro.utils.FloatToast.show(ctx, "请先打开工作台", Toast.LENGTH_SHORT)
                    }
                }
                B.ONE_KEY_FREEZE -> {
                    // 老版「已冻结」键长按：Shizuku 一键冻结冻结列表中的所有未冻结应用
                    ru.queuejw.lumetro.components.freeform.WorkbenchManager.getInstance()
                        ?.performOneKeyFreeze()
                        ?: ru.queuejw.lumetro.utils.FloatToast.show(ctx, "请先打开工作台", Toast.LENGTH_SHORT)
                }
                B.POWER_SAVE -> {
                    // 老版「控制」键（小字"省电"）长按：隐藏面板 + 显示省电暗幕图层
                    val mgr = ru.queuejw.lumetro.components.freeform.WorkbenchManager.getInstance()
                    if (mgr != null) {
                        mgr.hideAppsList()
                        mgr.triggerPowerSaveLayer()
                    } else {
                        ru.queuejw.lumetro.utils.FloatToast.show(ctx, "请先打开工作台", Toast.LENGTH_SHORT)
                    }
                }
                B.LOCK_MODE -> {
                    // 老版「隐藏」键（小字"锁定"）长按：隐藏面板 + 显示锁定图层
                    val mgr = ru.queuejw.lumetro.components.freeform.WorkbenchManager.getInstance()
                    if (mgr != null) {
                        mgr.hideAppsList()
                        mgr.triggerLockLayer()
                    } else {
                        ru.queuejw.lumetro.utils.FloatToast.show(ctx, "请先打开工作台", Toast.LENGTH_SHORT)
                    }
                }
            }
        }
    }
}