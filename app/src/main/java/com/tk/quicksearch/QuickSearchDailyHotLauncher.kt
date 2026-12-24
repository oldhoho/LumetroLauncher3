package com.tk.quicksearch

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * v7.41: 移植 DailyHot 的跳转与外链分发逻辑：
 * - ExternalVideoLauncher（六平台官方 App 深链，失败回退内嵌 WebView 阅读器）
 * - DoubaoLauncher / AskDoubaoDialog 的数据构造（问豆包，失败回退剪贴板）
 * - ArticleReaderScreen.resolveAppLink（Web 页内非 http scheme 回映射为 https 页面）
 * 纯原生 Intent，零新依赖、零模型 token。
 */
object QuickSearchDailyHotLauncher {

    private const val WEIBO_PACKAGE = "com.sina.weibo"
    private const val BAIDU_PACKAGE = "com.baidu.searchbox"
    private const val DOUYIN_PACKAGE = "com.ss.android.ugc.aweme"
    private const val TOUTIAO_PACKAGE = "com.ss.android.article.news"
    private const val BILIBILI_PACKAGE = "tv.danmaku.bili"
    private const val THEPAPER_PACKAGE = "com.wondertek.paper"
    private const val DOUBAO_PACKAGE = "com.larus.nova"

    data class ExternalTarget(val packageName: String, val uri: String)

    @JvmStatic
    fun buildExternalTarget(url: String, title: String? = null): ExternalTarget? {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return null
        val host = parsed.host?.lowercase() ?: return null
        return when {
            hostMatches(host, "weibo.com") -> ExternalTarget(
                WEIBO_PACKAGE, "sinaweibo://browser?url=${encode(url)}"
            )
            hostMatches(host, "baidu.com") -> ExternalTarget(
                BAIDU_PACKAGE, "bdbox://url?u=${encode(url)}&t=main"
            )
            hostMatches(host, "douyin.com") -> title?.takeIf { it.isNotBlank() }?.let { kw ->
                ExternalTarget(DOUYIN_PACKAGE, "snssdk1128://search?keyword=${encode(kw)}")
            }
            hostMatches(host, "toutiao.com") -> url.takeIf { isHttpUrl(it) }
                ?.let { ExternalTarget(TOUTIAO_PACKAGE, it) }
            hostMatches(host, "bilibili.com") -> bilibiliTarget(parsed, url)
            hostMatches(host, "thepaper.cn") -> thePaperTarget(parsed)
            else -> null
        }
    }

    /** 对应 DailyHotNavHost.openArticle：先官方 App，失败返回 false 由调用方打开内嵌 WebView。 */
    @JvmStatic
    fun openExternalApp(context: Context, url: String, title: String? = null): Boolean {
        val target = buildExternalTarget(url, title) ?: return false
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(target.uri)).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
                setPackage(target.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (t: ActivityNotFoundException) {
            false
        } catch (t: SecurityException) {
            false
        } catch (t: Exception) {
            false
        }
    }

    /** 通用系统浏览器打开（长按「用浏览器打开」使用）。 */
    @JvmStatic
    fun openBrowser(context: Context, url: String): Boolean {
        if (!isHttpUrl(url)) return false
        return try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(i)
            true
        } catch (t: Exception) {
            false
        }
    }

    private fun bilibiliTarget(uri: URI, originalUrl: String): ExternalTarget? {
        val videoId = Regex("/video/([^/?#]+)").find(uri.path.orEmpty())?.groupValues?.getOrNull(1)
        return when {
            !videoId.isNullOrBlank() -> ExternalTarget(BILIBILI_PACKAGE, "bilibili://video/$videoId")
            isHttpUrl(originalUrl) -> ExternalTarget(BILIBILI_PACKAGE, originalUrl)
            else -> null
        }
    }

    private fun thePaperTarget(uri: URI): ExternalTarget? {
        val path = uri.path.orEmpty()
        val contId = Regex("newsDetail_forward_(\\d+)")
            .find(path)?.groupValues?.getOrNull(1)
            ?: path.split('/').lastOrNull { it.isNotBlank() && it.all(Char::isDigit) }
            ?: return null
        return ExternalTarget(
            THEPAPER_PACKAGE,
            "thepapercn://native.app?version=2&contType=0&contId=$contId"
        )
    }

    private fun hostMatches(host: String?, domain: String): Boolean =
        host == domain || host?.endsWith(".$domain") == true

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /** 问豆包文本，对应 DoubaoLauncher.buildShareText。 */
    @JvmStatic
    fun buildDoubaoShareText(item: QuickSearchDailyHot.HotItem, question: String): String {
        return buildString {
            appendLine("请阅读下面的新闻，并结合全网资料回答我的问题。")
            appendLine("我的问题：${question.trim()}")
            appendLine()
            appendLine("新闻标题：${item.title}")
            appendLine("来源：${item.sourceName}")
            appendLine("榜单热度：${item.heat}")
            append("链接：${item.url}")
        }
    }

    /** 对应 DoubaoLauncher.open：发给豆包，失败回退复制到剪贴板。 */
    @JvmStatic
    fun askDoubao(context: Context, item: QuickSearchDailyHot.HotItem, question: String): Boolean {
        val text = buildDoubaoShareText(item, question)
        return try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, item.title)
                putExtra(Intent.EXTRA_TEXT, text)
                setPackage(DOUBAO_PACKAGE)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (t: Exception) {
            try {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("DailyHot 新闻", text))
            } catch (ignored: Exception) {}
            false
        }
    }

    /** 对应 ArticleReaderScreen.resolveAppLink：把 App scheme 映射回 https 页面供 WebView 加载。 */
    @JvmStatic
    fun resolveAppLink(uri: Uri): String? {
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme == "intent") {
            val fallback = Regex("S\\.browser_fallback_url=([^;]+)")
                .find(uri.toString())?.groupValues?.getOrNull(1)
                ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            if (fallback?.startsWith("http") == true) return fallback
        }
        val segments = uri.pathSegments.orEmpty()
        val id = segments.lastOrNull().orEmpty()
        return when (scheme) {
            "bilibili" -> when {
                uri.host == "video" && id.startsWith("BV", ignoreCase = true) -> "https://www.bilibili.com/video/$id"
                uri.host == "video" && id.all(Char::isDigit) -> "https://www.bilibili.com/video/av$id"
                uri.host == "live" && id.all(Char::isDigit) -> "https://live.bilibili.com/$id"
                uri.host == "space" && id.all(Char::isDigit) -> "https://space.bilibili.com/$id"
                segments.contains("bangumi") && id.all(Char::isDigit) -> "https://www.bilibili.com/bangumi/play/ss$id"
                uri.host == "search" -> "https://search.bilibili.com/all?keyword=${Uri.encode(uri.getQueryParameter("keyword").orEmpty())}"
                else -> null
            }
            "snssdk1128", "aweme", "douyin" -> {
                val videoId = uri.getQueryParameter("aweme_id")
                    ?: uri.getQueryParameter("video_id")
                    ?: segments.firstOrNull { it.all(Char::isDigit) }
                val keyword = uri.getQueryParameter("keyword")
                when {
                    keyword != null -> "https://www.douyin.com/search/${Uri.encode(keyword)}"
                    uri.getQueryParameter("url")?.startsWith("http") == true -> uri.getQueryParameter("url")
                    videoId != null -> "https://www.douyin.com/video/$videoId"
                    uri.host == "user" && id.isNotBlank() -> "https://www.douyin.com/user/$id"
                    else -> null
                }
            }
            else -> null
        }
    }
}
