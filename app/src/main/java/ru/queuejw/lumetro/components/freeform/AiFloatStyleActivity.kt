package ru.queuejw.lumetro.components.freeform

import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.os.bundleOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.queuejw.lumetro.ai.CodexUi
import ru.queuejw.lumetro.ai.CodexUi.button
import ru.queuejw.lumetro.ai.CodexUi.hint
import ru.queuejw.lumetro.ai.CodexUi.row
import ru.queuejw.lumetro.ai.CodexUi.section
import ru.queuejw.lumetro.ai.CodexUi.title
import ru.queuejw.lumetro.ai.settingsColorRow
import ru.queuejw.lumetro.ai.settingsGroup
import ru.queuejw.lumetro.ai.settingsImageRow
import ru.queuejw.lumetro.ai.settingsSlider
import ru.queuejw.lumetro.ai.settingsSwitch
import ru.queuejw.lumetro.ai.settingsValueRow
import ru.queuejw.lumetro.components.ui.dialog.ColorDialog
import ru.queuejw.lumetro.components.ui.keycap.KeycapDrawable
import ru.queuejw.lumetro.components.ui.keycap.UiKeycap
import ru.queuejw.lumetro.web.WebConsoleActivity

/** v7.52: 标签/窗框专属键帽风格名（0=原生）。 */
private object RuUiKeycapNames {
    val TAB_LIST = UiKeycap.TAB_STYLE_NAMES.toList()
    val WIN_LIST = UiKeycap.WIN_STYLE_NAMES.toList()
    fun tabName(i: Int): String = UiKeycap.TAB_STYLE_NAMES.getOrNull(i) ?: ""
    fun winName(i: Int): String = UiKeycap.WIN_STYLE_NAMES.getOrNull(i) ?: ""
}

/**
 * v7.17: AI悬浮窗外观设置（由 AI 窗汉堡侧边栏进入）。
 * 原启动器「键盘与工作台外观」中的「九键面板 / AI 栏」已迁出并按 AI 窗部件重新映射：
 *   - 九键面板 → 快捷栏（底板、键帽、文字）
 *   - AI 栏   → 上方对话框（显示与配色）
 * 工作台与全局设置仍留在 [KeyboardStyleActivity]。
 */
class AiFloatStyleActivity : AppCompatActivity() {

    private lateinit var style: WorkbenchStyle
    private lateinit var content: LinearLayout
    private var rootScroll: ScrollView? = null
    private var pendingColorTarget: ((String) -> Unit)? = null
    private var pendingImageKey: String? = null
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebConsoleActivity.applyFloatCompat(this)
        style = WorkbenchStyle(this)

        supportFragmentManager.setFragmentResultListener("color", this) { _, bundle ->
            val value = bundle.getString("color_value") ?: return@setFragmentResultListener
            pendingColorTarget?.invoke(value)
        }

        rootScroll = CodexUi.root(this) {
            content = this
            title("AI悬浮窗外观", "快捷栏与上方对话框，改动实时同步")
            buildRows()
        }
        setContentView(rootScroll)
        // 从汉堡栏指定入口进入时，自动滚动到对应分组
        val targetIndex = if (intent?.getStringExtra(EXTRA_SECTION) == SECTION_CHAT) {
            chatGroupIndex
        } else {
            shortcutGroupIndex
        }
        rootScroll?.post {
            val y = content.getChildAt(targetIndex)?.top ?: 0
            rootScroll?.scrollTo(0, y.coerceAtLeast(0))
        }
    }

    override fun onPause() {
        super.onPause()
        applyToFloat()
    }

    override fun onDestroy() {
        ioScope.cancel()
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_IMAGE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val key = pendingImageKey ?: return
        val maxEdge = when (key) {
            StyleImageStore.SEND_ICON -> StyleImageStore.MAX_EDGE_ICON
            StyleImageStore.KEYCAP, StyleImageStore.KEYCAP_FRAME -> StyleImageStore.MAX_EDGE_KEYCAP
            else -> StyleImageStore.MAX_EDGE_BACKGROUND
        }
        ioScope.launch {
            val ok = StyleImageStore.import(this@AiFloatStyleActivity, key, uri, maxEdge)
            withContext(Dispatchers.Main) {
                ru.queuejw.lumetro.utils.FloatToast.show(
                    this@AiFloatStyleActivity,
                    if (ok) (if (key == StyleImageStore.SEND_ICON) "发送按钮图标已压缩并应用" else "图片已应用")
                    else "图片导入失败（尺寸过大或格式不支持）",
                    Toast.LENGTH_SHORT
                )
                if (ok) { buildRows(); applyToFloat() }
            }
        }
    }

    private fun resetAll() {
        style.reset()
        listOf(
            StyleImageStore.KEYBOARD_PANEL, StyleImageStore.AI_BAR,
            StyleImageStore.KEYCAP, StyleImageStore.KEYCAP_FRAME,
            StyleImageStore.TOP_BAR, StyleImageStore.CHAT_HEADER,
            StyleImageStore.INPUT_BAR, StyleImageStore.SLOT_BAR, StyleImageStore.SEND_ICON
        ).forEach { StyleImageStore.clear(this, it) }
        buildRows()
        applyToFloat()
    }

    private fun applyToFloat() {
        try { WebConsoleActivity.refreshFloatAppearance() } catch (_: Throwable) {}
        try { WorkbenchManager.getInstance()?.rebuildAppList() } catch (_: Throwable) {}
    }

    private var shortcutGroupIndex = 0
    private var chatGroupIndex = 0

    private fun buildRows() {
        content.removeAllViews()

        // ===== 快捷栏（原「九键面板」）=====
        shortcutGroupIndex = content.childCount
        content.settingsGroup("快捷栏", "原九键面板 · 底板、键帽与文字")
        content.section("快捷栏底板") {
            settingsSlider("快捷栏高度", 40, 320, style.keyboardHeightDp, "dp") {
                style.keyboardHeightDp = it; applyToFloat()
            }
            colorRow("快捷栏底色", { style.keyboardPanelColor }) {
                style.keyboardPanelColor = it; applyToFloat()
            }
            settingsSlider("快捷栏不透明度", 0, 100, style.keyboardPanelAlpha, "%") {
                style.keyboardPanelAlpha = it; applyToFloat()
            }
            imageRow("快捷栏背景图片", StyleImageStore.KEYBOARD_PANEL)
        }
        content.section("快捷栏键帽") {
            valueRow(
                "键帽风格", KeycapDrawable.STYLE_NAMES.getOrNull(style.keycapStyle).orEmpty(),
                KeycapDrawable.STYLE_NAMES.toList()
            ) { style.keycapStyle = it; applyToFloat() }
            settingsSlider("键帽圆角", 0, 20, style.keycapCornerDp, "dp") {
                style.keycapCornerDp = it; applyToFloat()
            }
            settingsSlider("键帽厚度", 0, 8, style.keycapDepthDp, "dp") {
                style.keycapDepthDp = it; applyToFloat()
            }
            settingsSlider("键间距", 0, 10, style.keyGapDp, "dp") {
                style.keyGapDp = it; applyToFloat()
            }
            // v7.17: 快捷栏键位宽高独立设置
            settingsSlider("键位宽度", 32, 120, style.shortcutKeyWidthDp, "dp") {
                style.shortcutKeyWidthDp = it; applyToFloat()
            }
            settingsSlider("键位高度", 32, 120, style.shortcutKeyHeightDp, "dp") {
                style.shortcutKeyHeightDp = it; applyToFloat()
            }
            colorRow("按键顶部色", { style.keyTopColor }) {
                style.keyTopColor = it; applyToFloat()
            }
            colorRow("按键底部色", { style.keyBottomColor }) {
                style.keyBottomColor = it; applyToFloat()
            }
            colorRow("按下顶部色", { style.keyPressedTopColor }) {
                style.keyPressedTopColor = it; applyToFloat()
            }
            colorRow("按下底部色", { style.keyPressedBottomColor }) {
                style.keyPressedBottomColor = it; applyToFloat()
            }
            settingsSwitch("金属边框贴图", style.keycapFrameEnabled) {
                style.keycapFrameEnabled = it; applyToFloat()
            }
            settingsSlider("边框不透明度", 0, 100, style.keycapFrameAlpha, "%") {
                style.keycapFrameAlpha = it; applyToFloat()
            }
            imageRow("边框图片", StyleImageStore.KEYCAP_FRAME)
            imageRow("键帽贴图", StyleImageStore.KEYCAP)
        }
        content.section("快捷栏文字") {
            settingsSlider("数字键字号", 10, 24, style.digitTextSizeSp, "sp") {
                style.digitTextSizeSp = it; applyToFloat()
            }
            settingsSlider("功能键字号", 8, 20, style.functionTextSizeSp, "sp") {
                style.functionTextSizeSp = it; applyToFloat()
            }
            settingsSlider("副文字字号", 6, 14, style.subTextSizeSp, "sp") {
                style.subTextSizeSp = it; applyToFloat()
            }
            colorRow("主文字颜色", { style.primaryTextColor }) {
                style.primaryTextColor = it; applyToFloat()
            }
            colorRow("副文字颜色", { style.subTextColor }) {
                style.subTextColor = it; applyToFloat()
            }
        }

        // ===== 上方对话框（原「AI 栏」）=====
        chatGroupIndex = content.childCount
        content.settingsGroup("上方对话框", "原 AI 栏 · 对话区显示与配色")
        content.section("显示与配色") {
            settingsSwitch("显示上方对话框", style.aiBarVisible) {
                style.aiBarVisible = it; applyToFloat()
            }
            colorRow("上方对话框底色", { style.aiBarColor }) {
                style.aiBarColor = it; applyToFloat()
            }
            colorRow("上方对话框文字色", { style.aiBarTextColor }) {
                style.aiBarTextColor = it; applyToFloat()
            }
            imageRow("上方对话框背景图片", StyleImageStore.AI_BAR)
        }

        // ===== v7.19: 发送按钮图标/形状 + 输入框下方的底部槽切换栏 =====
        content.section("发送按钮") {
            valueRow(
                "发送按钮图标",
                style.sendBtnText,
                WorkbenchStyle.SEND_ICON_OPTIONS.toList()
            ) { style.sendBtnText = WorkbenchStyle.SEND_ICON_OPTIONS[it]; applyToFloat() }
            imageRow("发送按钮自定义图标（自动压缩）", StyleImageStore.SEND_ICON)
            valueRow(
                "发送按钮形状",
                WorkbenchStyle.SEND_SHAPE_OPTIONS.getOrNull(style.sendBtnShape).orEmpty(),
                WorkbenchStyle.SEND_SHAPE_OPTIONS.toList()
            ) { style.sendBtnShape = it; applyToFloat() }
            settingsSwitch("显示发送按钮", style.sendBtnVisible) {
                style.sendBtnVisible = it; applyToFloat()
            }
            settingsSlider("发送按钮字号", 9, 24, style.sendBtnTextSizeSp, "sp") {
                style.sendBtnTextSizeSp = it; applyToFloat()
            }
            colorRow("发送按钮底色", { style.sendBtnColor }) {
                style.sendBtnColor = it; applyToFloat()
            }
            colorRow("发送按钮文字色", { style.sendBtnTextColor }) {
                style.sendBtnTextColor = it; applyToFloat()
            }
        }
        // ===== v7.52: AI 窗外框键帽（专属风格）=====
        content.section("AI 窗口键帽") {
            hint("把整个 AI 悬浮窗外框做成大号键帽：可选专属窗框风格，原生=沿用快捷栏底板")
            valueRow(
                "窗框键帽风格",
                RuUiKeycapNames.winName(style.aiWindowKeycapStyle),
                RuUiKeycapNames.WIN_LIST
            ) { style.aiWindowKeycapStyle = it; applyToFloat() }
            settingsSlider("窗框圆角", 0, 48, style.aiWindowKeycapCornerDp, "dp") {
                style.aiWindowKeycapCornerDp = it; applyToFloat()
            }
            settingsSlider("键帽厚度", 0, 20, style.aiWindowKeycapDepthDp, "dp") {
                style.aiWindowKeycapDepthDp = it; applyToFloat()
            }
            colorRow("键面顶部色", { style.aiWindowKeycapTopColor }) {
                style.aiWindowKeycapTopColor = it; applyToFloat()
            }
            colorRow("底座/底唇色", { style.aiWindowKeycapBottomColor }) {
                style.aiWindowKeycapBottomColor = it; applyToFloat()
            }
            settingsSlider("边框不透明度", 0, 100, style.aiWindowKeycapFrameAlpha, "%") {
                style.aiWindowKeycapFrameAlpha = it; applyToFloat()
            }
        }

        // ===== v7.52: 顶部标签按钮键帽 =====
        content.section("顶部标签按钮键帽") {
            hint("作用于「快捷 / 全局 / 文件 / 新闻」四个标签按钮，风格为标签专属设计")
            valueRow(
                "标签键帽风格",
                RuUiKeycapNames.tabName(style.topTabKeycapStyle),
                RuUiKeycapNames.TAB_LIST
            ) { style.topTabKeycapStyle = it; applyToFloat() }
            settingsSlider("键帽圆角", 0, 24, style.topTabKeycapCornerDp, "dp") {
                style.topTabKeycapCornerDp = it; applyToFloat()
            }
            settingsSlider("键帽厚度", 0, 8, style.topTabKeycapDepthDp, "dp") {
                style.topTabKeycapDepthDp = it; applyToFloat()
            }
            colorRow("选中键面顶部色", { style.topTabKeycapTopColor }) {
                style.topTabKeycapTopColor = it; applyToFloat()
            }
            colorRow("选中底座/下划线色", { style.topTabKeycapBottomColor }) {
                style.topTabKeycapBottomColor = it; applyToFloat()
            }
            colorRow("未选中顶部色", { style.topTabInactiveTopColor }) {
                style.topTabInactiveTopColor = it; applyToFloat()
            }
            colorRow("未选中底座色", { style.topTabInactiveBottomColor }) {
                style.topTabInactiveBottomColor = it; applyToFloat()
            }
        }

        // ===== 底部槽切换栏 =====
        content.section("底部槽切换栏") {
            settingsSwitch("显示底部槽切换栏", style.slotBarVisible) {
                style.slotBarVisible = it; applyToFloat()
            }
            settingsSlider("底部栏高度(0自适应)", 0, 64, style.slotBarHeightDp, "dp") {
                style.slotBarHeightDp = it; applyToFloat()
            }
            colorRow("底部栏底色", { style.slotBarColor }) {
                style.slotBarColor = it; applyToFloat()
            }
            settingsSlider("底部栏不透明度", 0, 100, style.slotBarAlpha, "%") {
                style.slotBarAlpha = it; applyToFloat()
            }
            settingsSlider("底部栏圆角", 0, 24, style.slotBarCornerDp, "dp") {
                style.slotBarCornerDp = it; applyToFloat()
            }
            settingsSlider("底部栏字号", 8, 20, style.slotBarTextSizeSp, "sp") {
                style.slotBarTextSizeSp = it; applyToFloat()
            }
            colorRow("未选中文字色", { style.slotBarTextColor }) {
                style.slotBarTextColor = it; applyToFloat()
            }
            colorRow("选中文字色", { style.slotBarActiveColor }) {
                style.slotBarActiveColor = it; applyToFloat()
            }
            colorRow("选中底色", { style.slotBarActiveBgColor }) {
                style.slotBarActiveBgColor = it; applyToFloat()
            }
            colorRow("未选中底色", { style.slotBarInactiveBgColor }) {
                style.slotBarInactiveBgColor = it; applyToFloat()
            }
            imageRow("底部栏背景图片", StyleImageStore.SLOT_BAR)
        }

        // ===== v7.52: 底部标签按钮键帽 =====
        content.section("底部标签按钮键帽") {
            hint("作用于「本机搜索 / AI对话 / 自定义模式」底部标签，开启后覆盖上方的选中/未选中底色")
            valueRow(
                "标签键帽风格",
                RuUiKeycapNames.tabName(style.slotTabKeycapStyle),
                RuUiKeycapNames.TAB_LIST
            ) { style.slotTabKeycapStyle = it; applyToFloat() }
            settingsSlider("键帽圆角", 0, 24, style.slotTabKeycapCornerDp, "dp") {
                style.slotTabKeycapCornerDp = it; applyToFloat()
            }
            settingsSlider("键帽厚度", 0, 8, style.slotTabKeycapDepthDp, "dp") {
                style.slotTabKeycapDepthDp = it; applyToFloat()
            }
            colorRow("选中键面顶部色", { style.slotTabKeycapTopColor }) {
                style.slotTabKeycapTopColor = it; applyToFloat()
            }
            colorRow("选中底座/下划线色", { style.slotTabKeycapBottomColor }) {
                style.slotTabKeycapBottomColor = it; applyToFloat()
            }
            colorRow("未选中顶部色", { style.slotTabInactiveTopColor }) {
                style.slotTabInactiveTopColor = it; applyToFloat()
            }
            colorRow("未选中底座色", { style.slotTabInactiveBottomColor }) {
                style.slotTabInactiveBottomColor = it; applyToFloat()
            }
        }

        content.section("操作") {
            hint("恢复默认会清空全部外观设置与导入的图片")
            row {
                button("恢复默认") { resetAll() }
                button("完成") { finish() }
            }
        }
    }

    private fun LinearLayout.valueRow(title: String, value: String, options: List<String>, onSelect: (Int) -> Unit) {
        settingsValueRow(title, value) {
            WebConsoleActivity.showFloatingDialog(
                AlertDialog.Builder(this@AiFloatStyleActivity)
                    .setTitle(title)
                    .setSingleChoiceItems(options.toTypedArray(), options.indexOf(value).coerceAtLeast(0)) { d, which ->
                        onSelect(which)
                        d.dismiss()
                        buildRows()
                    }
                    .setNegativeButton("取消", null)
            )
        }
    }

    private fun LinearLayout.colorRow(title: String, get: () -> String, set: (String) -> Unit) {
        var swatch: View? = null
        swatch = settingsColorRow(title, WorkbenchStyle.colorOf(get())) {
            pendingColorTarget = { hex ->
                set(WorkbenchStyle.mergeColor(get(), hex))
                swatch?.background = GradientDrawable().apply {
                    cornerRadius = CodexUi.dp(this@AiFloatStyleActivity, 5).toFloat()
                    setColor(WorkbenchStyle.colorOf(get()))
                    setStroke(CodexUi.dp(this@AiFloatStyleActivity, 1), 0x66FFFFFF)
                }
            }
            ColorDialog(this@AiFloatStyleActivity)
                .apply {
                    arguments = bundleOf(ColorDialog.ARG_INITIAL_COLOR to WorkbenchStyle.colorOf(get()))
                }
                .show(supportFragmentManager, "color")
        }
    }

    private fun LinearLayout.imageRow(title: String, key: String) {
        settingsImageRow(
            title,
            StyleImageStore.has(this@AiFloatStyleActivity, key),
            {
                pendingImageKey = key
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "image/*"
                    },
                    REQ_IMAGE
                )
            },
            {
                StyleImageStore.clear(this@AiFloatStyleActivity, key)
                buildRows()
                applyToFloat()
            }
        )
    }

    companion object {
        private const val REQ_IMAGE = 4002
        const val EXTRA_SECTION = "ai_float_style_section"
        const val SECTION_SHORTCUT = "shortcut"
        const val SECTION_CHAT = "chat"
    }
}
