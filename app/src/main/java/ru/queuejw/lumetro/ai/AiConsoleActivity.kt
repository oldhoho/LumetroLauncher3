package ru.queuejw.lumetro.ai

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import ru.queuejw.lumetro.web.WebConsoleActivity

/**
 * AI 会话入口（WebView 版）。
 *
 * 历史上这里是一套 2600 行的原生 Kotlin 会话 UI（AiChatOverlay + AiConsoleClient），
 * 与 CodexWeb 的 Web 前端形成"双端"，两套都要维护。WebView 版改为单一真相：
 * 所有 AI 对话 / 设置 / 工具箱页面统一由内置 CodexWeb WebView 承载。
 *
 * 本 Activity 保留原有 extra 契约，作为纯转发器，让工作台 / 九键 / 工具箱等
 * 入口无需改动；真正的界面在 [WebConsoleActivity]（内置 proot 后端 + WebView）。
 */
class AiConsoleActivity : Activity() {

    companion object {
        const val EXTRA_PREFILL = "ai_prefill"
        /** 工具箱里点「填入对话」时只填文字、不自动发送，与 Web 端一致 */
        const val EXTRA_PREFILL_ONLY = "ai_prefill_only"
        /** 全局搜索命中：WebView 前端有自己的会话/搜索机制，这里透传为 prefill 提示 */
        const val EXTRA_JUMP_TERMS = "ai_jump_terms"
        const val EXTRA_JUMP_ROLE = "ai_jump_role"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val intent = Intent(this, WebConsoleActivity::class.java).apply {
            savedInstanceState?.getString(EXTRA_PREFILL)?.let { putExtra(EXTRA_PREFILL, it) }
            intent.getStringExtra(EXTRA_PREFILL)?.let { putExtra(EXTRA_PREFILL, it) }
            putExtra(EXTRA_PREFILL_ONLY,
                intent.getBooleanExtra(EXTRA_PREFILL_ONLY, false))
            // 全局搜索命中词：WebView 版以填入输入框的方式呈现，用户可自行搜索。
            val terms = intent.getStringExtra(EXTRA_JUMP_TERMS)
            if (!terms.isNullOrBlank() && !intent.hasExtra(EXTRA_PREFILL)) {
                putExtra(EXTRA_PREFILL, terms)
                putExtra(EXTRA_PREFILL_ONLY, true)
            }
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(intent)
        finish()
    }
}
