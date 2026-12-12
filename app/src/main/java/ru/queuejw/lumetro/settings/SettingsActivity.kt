package ru.queuejw.lumetro.settings

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import android.content.Intent
import ru.queuejw.lumetro.ai.CodexUi
import ru.queuejw.lumetro.ai.CodexUi.section
import ru.queuejw.lumetro.ai.CodexUi.title
import ru.queuejw.lumetro.ai.settingsActionCard
import ru.queuejw.lumetro.ai.settingsSlider
import ru.queuejw.lumetro.ai.settingsSwitch
import ru.queuejw.lumetro.components.prefs.Prefs

class SettingsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = Prefs(this)
        setContentView(CodexUi.root(this) {
            title("基础设置", "磁贴外观与锁定")
            section("磁贴") {
                settingsSlider("圆角半径", 0, 24, prefs.tileCornerRadius, "dp") {
                    prefs.tileCornerRadius = it
                }
                settingsSwitch("锁定磁贴", prefs.tilesLocked) { prefs.tilesLocked = it }
            }
            section("CodexWeb") {
                settingsActionCard("CodexWeb 控制台", "重启/停止服务、进入手机或远程 Web 前端、查看运行状态与日志",
                    "打开") { startActivity(Intent(this@SettingsActivity,
                        ru.queuejw.lumetro.web.WebConsoleActivity::class.java)
                        .putExtra(ru.queuejw.lumetro.web.WebConsoleActivity.EXTRA_OPEN_CONSOLE, true)) }
                settingsActionCard("CodexWeb 设置", "模型 / API / 能力 / 模式 / 提示词 / 助手 / 诊断，全部原生设置，与网页端共享配置",
                    "打开") { startActivity(Intent(this@SettingsActivity, CodexConsoleSettingsActivity::class.java)) }
            }
        })
    }
}
