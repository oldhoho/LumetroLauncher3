package ru.queuejw.lumetro.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import ru.queuejw.lumetro.ai.AiConsoleClient
import ru.queuejw.lumetro.ai.CodexUi
import ru.queuejw.lumetro.ai.CodexUi.actionCard
import ru.queuejw.lumetro.ai.CodexUi.button
import ru.queuejw.lumetro.ai.CodexUi.checkRow
import ru.queuejw.lumetro.ai.CodexUi.edit
import ru.queuejw.lumetro.ai.CodexUi.hint
import ru.queuejw.lumetro.ai.CodexUi.row
import ru.queuejw.lumetro.ai.CodexUi.section
import ru.queuejw.lumetro.ai.CodexUi.status
import ru.queuejw.lumetro.ai.CodexUi.title
import ru.queuejw.lumetro.web.CodexCliExtension
import ru.queuejw.lumetro.web.PayloadUpdater
import ru.queuejw.lumetro.web.WebConsoleActivity

/**
 * AI 栏设置：只保留 AI 栏启动链路真正需要的原生设置。
 *
 * AI 栏点击 → AiConsoleActivity(纯转发) → WebConsoleActivity → 启动内置 proot
 * 后端 → 加载 127.0.0.1:8123。它真正读取的启动器侧设置只有两项：
 * - use_local_backend：是否在本机启动内置后端（默认开）
 * - server_url：关闭内置后端后回退打开的外部地址（带 cxkey 凭证）
 *
 * 模型 / 能力 / 模式 / 提示词 / 秘书 / 诊断等全部由 Web 界面承载，
 * 这里不再重复造轮子；服务管理统一入口指向 [WebConsoleActivity] 的原生控制台。
 *
 * 另含「增量更新」：用 update.zip 替换 codexd.py / index.html / launch.sh，
 * 不重装整包。见 [PayloadUpdater]。
 */
class CodexConsoleSettingsActivity : AppCompatActivity() {

    private fun toast(msg: String) = ru.queuejw.lumetro.utils.FloatToast.show(this, msg, Toast.LENGTH_SHORT)

    private var prepared: PayloadUpdater.Prepared? = null
    private var updateMsg = ""
    private var updateGood = true
    private var preparedExt: CodexCliExtension.Prepared? = null
    private var extMsg = ""
    private var extGood = true

    companion object {
        private const val REQ_PICK_UPDATE = 2331
        private const val REQ_PICK_CODEX_EXT = 2332
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AiConsoleClient.init(this)
        render()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        if (requestCode == REQ_PICK_CODEX_EXT) {
            toast("正在复制并校验 Codex CLI 扩展包（约 145 MB）…")
            Thread {
                val msg = try {
                    val zip = CodexCliExtension.importUri(this, uri)
                    val p = CodexCliExtension.prepare(this, zip)
                    preparedExt = p
                    extMsg = "已校验：${p.entries.size} 个二进制（%.1f MB）".format(zip.length() / 1048576.0)
                    extGood = true
                    "扩展包校验通过，点「应用并重启」生效"
                } catch (e: Throwable) {
                    preparedExt = null
                    extMsg = "扩展包无效：${e.message}"
                    extGood = false
                    extMsg
                }
                runOnUiThread { toast(msg); render() }
            }.start()
            return
        }
        if (requestCode != REQ_PICK_UPDATE) return
        try {
            val zip = PayloadUpdater.importUri(this, uri)
            val p = PayloadUpdater.prepare(this, zip)
            prepared = p
            val list = p.entries.joinToString("、") { "${it.name}(${it.size / 1024}KB)" }
            updateMsg = "更新包 v${p.version}：${list}${if (p.note.isNotBlank()) " · ${p.note}" else ""}"
            updateGood = true
            toast("更新包校验通过")
        } catch (e: Throwable) {
            prepared = null
            updateMsg = "更新包无效：${e.message}"
            updateGood = false
            toast("更新包无效：${e.message}")
        }
        render()
    }

    private fun render() {
        val prefs = getSharedPreferences("ai_console", Context.MODE_PRIVATE)
        setContentView(CodexUi.root(this) {
            title("AI 栏设置", "只保留 AI 栏所需设置；模型 / 能力 / 模式 / 提示词 / 助手 / 诊断都在网页对话界面里")

            section("内置后端") {
                hint("开启后，点 AI 栏会在本机直接启动 CodexWeb 服务，并打开 127.0.0.1:8123 的网页对话。首次启动需几秒。")
                checkRow("使用内置后端", "关闭后改为打开下方「外部后端地址」",
                    prefs.getBoolean("use_local_backend", true)) { on ->
                    prefs.edit().putBoolean("use_local_backend", on).apply()
                    toast(if (on) "已开启内置后端" else "已关闭内置后端，将改用外部地址")
                }
            }

            section("外部后端地址") {
                hint("关闭内置后端后 AI 栏打开此地址。带凭证的完整地址：http://<IP>:8123/?cxkey=<凭证>")
                val urlEdit = edit("http://<IP>:8123/?cxkey=...", AiConsoleClient.currentInputUrl())
                row {
                    button("保存") {
                        val raw = urlEdit.text.toString().trim()
                        if (AiConsoleClient.setServer(this@CodexConsoleSettingsActivity, raw) == null) toast("地址无效")
                        else toast("已保存")
                    }
                    button("测试连接") { AiConsoleClient.checkServer { _, msg -> toast(msg) } }
                }
                status("当前：" + try {
                    AiConsoleClient.serverLabel()
                } catch (e: Exception) {
                    "地址解析失败：${e.message}"
                })
            }

            section("服务管理") {
                hint("重启 / 停止内置服务、进入手机或远程 Web 前端、查看运行状态与日志。网页对话侧边栏「退出到控制台」也进入这里。")
                actionCard("CodexWeb 控制台", "重启 / 停止服务、手机或远程 Web 前端、运行状态与日志", "打开") {
                    startActivity(Intent(this@CodexConsoleSettingsActivity, WebConsoleActivity::class.java)
                        .putExtra(WebConsoleActivity.EXTRA_OPEN_CONSOLE, true))
                }
            }

            section("增量更新（不重装整包）") {
                hint("只替换 codexd.py / index.html / launch.sh。选包后校验 md5，应用并重启后端即生效；rootfs 与版本标记不动。")
                status("当前 payload 版本：" + PayloadUpdater.currentVersion(this@CodexConsoleSettingsActivity))
                status(if (updateMsg.isBlank()) "尚未选择更新包" else updateMsg, updateGood)
                row {
                    button("选择更新包") {
                        val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "*/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                        startActivityForResult(pick, REQ_PICK_UPDATE)
                    }
                    button("应用并重启") {
                        val p = prepared
                        if (p == null) {
                            toast("请先选择并校验更新包")
                            return@button
                        }
                        try {
                            val n = PayloadUpdater.apply(this@CodexConsoleSettingsActivity, p)
                            PayloadUpdater.restartBackend(this@CodexConsoleSettingsActivity)
                            updateMsg = "已应用 $n 个文件，后端重启中；改动将在下次启动生效"
                            updateGood = true
                            prepared = null
                            toast("已应用 $n 个文件并重启后端")
                            render()
                        } catch (e: Throwable) {
                            toast("应用失败：${e.message}")
                        }
                    }
                }
            }

            section("可选 Codex CLI 扩展包（不占安装包体积）") {
                hint("APK 内只集成精简 rootfs；非直连 codex exec 模式所需的两个二进制单独放在 codex-cli-ext.zip（约 145 MB），可直接拷到手机 /sdcard/Android/data/ru.queuejw.lumetro/files/ 下，或在此选包导入。DeepSeek 直连与米粒朗读无需此包。")
                status(CodexCliExtension.status(this@CodexConsoleSettingsActivity))
                status(if (extMsg.isBlank()) "尚未选择扩展包" else extMsg, extGood)
                row {
                    button("选择扩展包") {
                        val pick = Intent(Intent.ACTION_GET_CONTENT).apply {
                            type = "*/*"
                            addCategory(Intent.CATEGORY_OPENABLE)
                        }
                        startActivityForResult(pick, REQ_PICK_CODEX_EXT)
                    }
                    button("应用并重启") {
                        val p = try {
                            preparedExt ?: CodexCliExtension.prepare(this@CodexConsoleSettingsActivity)
                        } catch (e: Throwable) {
                            toast(e.message ?: "扩展包无效")
                            return@button
                        }
                        try {
                            val n = CodexCliExtension.apply(this@CodexConsoleSettingsActivity, p)
                            PayloadUpdater.restartBackend(this@CodexConsoleSettingsActivity)
                            extMsg = "已注入 $n 个二进制，后端重启中"
                            extGood = true
                            toast("已注入 $n 个二进制并重启后端")
                            render()
                        } catch (e: Throwable) {
                            toast("注入失败：${e.message}")
                        }
                    }
                }
            }
        })
    }
}
