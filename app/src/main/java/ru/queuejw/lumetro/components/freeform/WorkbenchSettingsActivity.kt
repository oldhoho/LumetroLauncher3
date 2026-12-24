package ru.queuejw.lumetro.components.freeform

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import ru.queuejw.lumetro.ai.CodexUi
import ru.queuejw.lumetro.ai.CodexUi.actionCard
import ru.queuejw.lumetro.ai.CodexUi.button
import ru.queuejw.lumetro.ai.CodexUi.hint
import ru.queuejw.lumetro.ai.CodexUi.row
import ru.queuejw.lumetro.ai.CodexUi.section
import ru.queuejw.lumetro.ai.CodexUi.title
import ru.queuejw.lumetro.ai.settingsActionCard
import ru.queuejw.lumetro.ai.settingsSlider
import ru.queuejw.lumetro.ai.settingsSwitch
import ru.queuejw.lumetro.components.core.sidebar.SidebarAccessibilityService
import ru.queuejw.lumetro.components.freeform.gesture.LeftGestureStripManager
import ru.queuejw.lumetro.gesture.TriggerSide
import ru.queuejw.lumetro.pin.PinPoolFloating
import ru.queuejw.lumetro.settings.AppearanceSettingsActivity
import ru.queuejw.lumetro.settings.CodexConsoleSettingsActivity
import ru.queuejw.lumetro.settings.InspireSettingsActivity
import ru.queuejw.lumetro.settings.SearchEngineSettingsActivity

/** 启动器总设置。视觉统一到 AI 窗的 CodexUi 卡片风格。 */
class WorkbenchSettingsActivity : AppCompatActivity() {

    private lateinit var settings: WorkbenchSettings
    private lateinit var gestureManager: LeftGestureStripManager
    private var workbenchManager: WorkbenchManager? = null

    private var gestureWidth = 4
    private var gestureHeight = 180
    private var gestureOffset = 0
    private var gestureAlpha = 100

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ru.queuejw.lumetro.web.WebConsoleActivity.applyFloatCompat(this)
        settings = WorkbenchSettings(this)

        val service = SidebarAccessibilityService.getInstance()
        if (service == null) {
            ru.queuejw.lumetro.utils.FloatToast.show(this, "无障碍服务未启动，无法调整手势条", Toast.LENGTH_LONG)
            finish()
            return
        }
        gestureManager = LeftGestureStripManager.getInstance(this, service)
        workbenchManager = WorkbenchManager.getInstance()

        gestureWidth = settings.gestureStripWidth
        gestureHeight = settings.gestureStripHeight
        gestureOffset = settings.gestureStripOffset
        gestureAlpha = (settings.gestureStripAlpha * 100).toInt()

        setContentView(CodexUi.root(this) {
            title("启动器设置", "工作台 · 手势 · AI悬浮窗，全部与悬浮层实时同步")

            section("工作台") {
                settingsSwitch("启用工作台", settings.enabled) {
                    settings.enabled = it
                    if (it) WorkbenchManager.showWorkbench() else WorkbenchManager.hideWorkbench()
                }
                settingsSlider("工作台高度", 5, 300, settings.height, "dp") {
                    settings.height = it
                    if (settings.enabled) WorkbenchManager.showWorkbench()
                }
            }

            section("左侧手势条") {
                settingsSlider("宽度", 2, 32, gestureWidth, "dp") { gestureWidth = it }
                settingsSlider("高度（0 为全屏）", 0, 820, gestureHeight, "dp") { gestureHeight = it }
                settingsSlider("垂直偏移", 0, 800, gestureOffset, "dp") { gestureOffset = it }
                settingsSlider("不透明度", 0, 100, gestureAlpha, "%") { gestureAlpha = it }
                hint("手势条设置需点下方按钮应用并持久化")
                row { button("应用手势设置") { applyGesture() } }
            }

            section("AI悬浮窗") {
                // v6.95: 移除「主界面悬浮模式」开关。v6.93 起 UI 已搬进系统浮层，关闭开关
                // 会 removeView 掉全部 UI（含设置入口），导致「关闭后进不去设置」。浮层恒挂载。
                // v7.17: 主页「九键面板」更名为「AI悬浮窗」；其底板/键帽/文字与上方对话框
                // 外观已迁至 AI 悬浮窗汉堡侧边栏，按「快捷栏 / 上方对话框」分区调整。
                hint("快捷栏与上方对话框的外观在 AI悬浮窗左侧汉堡栏内调整，改动实时生效")
                settingsSlider("面板宽度", 50, 100, (settings.appListWidthRatio * 100).toInt(), "%") {
                    settings.appListWidthRatio = it / 100f
                    workbenchManager?.hideAppsList()
                }
                settingsSlider("面板高度", 10, 100, (settings.appListHeightRatio * 100).toInt().coerceIn(10, 100), "%") {
                    settings.appListHeightRatio = it / 100f
                    workbenchManager?.hideAppsList()
                }
                hint("v7.48: 面板顶边最高只到状态栏下沿，100% 时汉堡按钮不会被状态栏遮住")
                settingsSlider("垂直偏移", 0, 400, settings.appListVerticalOffset, "dp") {
                    settings.appListVerticalOffset = it
                    workbenchManager?.hideAppsList()
                }
                settingsSlider("面板圆角", 0, 50, settings.appListCornerRadius, "dp") {
                    settings.appListCornerRadius = it
                    workbenchManager?.hideAppsList()
                }
                settingsSlider("背景暗度", 0, 90, (settings.appListDimAlpha / 0.9f * 100).toInt(), "%") {
                    settings.appListDimAlpha = it / 100f * 0.9f
                    workbenchManager?.hideAppsList()
                }
                // v6.88 / v7.08: 只调底板与 WebView 背景透明度，文字/图标始终保持不透明
                settingsSlider("窗口透明度", 30, 100, (settings.appListPanelAlpha * 100).toInt(), "%") {
                    settings.appListPanelAlpha = it / 100f
                    workbenchManager?.hideAppsList()
                }
                // v7.11: 次级菜单/弹窗图层独立透明度，与主底板解耦
                settingsSlider("窗内次级菜单透明度", 30, 100, (settings.aiPanelMenuAlpha * 100).toInt(), "%") {
                    settings.aiPanelMenuAlpha = it / 100f
                    workbenchManager?.hideAppsList()
                }
                // v7.08: 面板矩形背景虚化（Android 12+，独立不可触摸模糊窗口，不影响键盘避让）
                settingsSwitch("AI悬浮窗背景虚化", settings.aiPanelBackgroundBlur) {
                    settings.aiPanelBackgroundBlur = it
                    workbenchManager?.hideAppsList()
                }
                // v6.98: 「点窗外自动收起」开关已移除——收起改为恒定行为：
                // 除浮层面板本身与键盘外，任何触摸/按键都收起浮层，不再提供开关。
                settingsSlider("图标间距", 0, 30, settings.iconSpacing, "dp") {
                    settings.iconSpacing = it
                    if (settings.enabled) WorkbenchManager.showWorkbench()
                }
            }

            section("子设置") {
                settingsActionCard("工作台外观", "工作条、应用图标与工作台独立键帽（快捷栏/对话框外观见 AI悬浮窗汉堡栏）",
                    "打开") { open(KeyboardStyleActivity::class.java) }
                settingsActionCard("屏幕取字与 Pin 池", "OCR 优先级、取字确认、显示模式与自动保存策略",
                    "打开") { open(InspireSettingsActivity::class.java) }
                settingsActionCard("搜索引擎", "管理搜索链接与默认引擎",
                    "打开") { open(SearchEngineSettingsActivity::class.java) }
                settingsActionCard("外观", "屏幕内容与 Pin 池的窗口模糊",
                    "打开") { open(AppearanceSettingsActivity::class.java) }
                // v6.73: 移除「CodexWeb 控制台」——它与汉堡栏「▤ 控制台」是同一入口
                // （都进 WebConsoleActivity.showConsole），属重复项。控制台从本地搜索页
                // 汉堡栏进入即可，无需在设置页再放一份。
                settingsActionCard("CodexWeb 设置", "模型 / API / 能力 / 模式 / 提示词 / 助手 / 诊断，全部原生设置，与网页端共享配置",
                    "打开") { open(CodexConsoleSettingsActivity::class.java) }
                // v6.74: 移除「AI 会话」——AI 对话已由本地搜索页右侧「➤ AI」按钮直达，
                // 且汉堡栏/工作台九键均已有入口，设置页无需再放一份重复项。
            }

            section("应用管理") {
                row {
                    button("图标包") { workbenchManager?.showIconPackPicker(this@WorkbenchSettingsActivity) }
                    button("刷新应用") { workbenchManager?.refreshApps() }
                }
                row {
                    button("冻结应用") { workbenchManager?.showFreezeManagementDialog(this@WorkbenchSettingsActivity) }
                    button("隐藏应用") { workbenchManager?.showHiddenManagementDialog(this@WorkbenchSettingsActivity) }
                }
                row {
                    button("Pin 池") {
                        PinPoolFloating.start(applicationContext, side = TriggerSide.peek())
                    }
                    button("完成") { finish() }
                }
            }
        })
        applyGesture()
    }

    private fun open(cls: Class<*>) {
        startActivity(Intent(this, cls))
    }

    private fun applyGesture() {
        gestureManager.updateConfig(gestureWidth, gestureHeight, gestureOffset, gestureAlpha / 100f)
        settings.gestureStripWidth = gestureWidth
        settings.gestureStripHeight = gestureHeight
        settings.gestureStripOffset = gestureOffset
        settings.gestureStripAlpha = gestureAlpha / 100f
        ru.queuejw.lumetro.utils.FloatToast.show(this, "手势设置已应用", Toast.LENGTH_SHORT)
    }

    override fun onDestroy() {
        super.onDestroy()
        // 从浮层跳进来前工作台被挂起，返回时恢复，避免"进设置工作台消失"
        runCatching { WorkbenchManager.restoreWorkbenchAfterActivity() }
    }
}
