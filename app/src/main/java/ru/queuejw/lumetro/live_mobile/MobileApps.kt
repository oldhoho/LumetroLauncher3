package ru.queuejw.lumetro.live_mobile

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import org.json.JSONArray
import org.json.JSONObject

internal data class MobileApp(val label: String, val info: ActivityInfo)

internal fun Context.launchableApps(): List<MobileApp> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return packageManager.queryIntentActivities(intent, 0).asSequence()
        .map { it.activityInfo }
        .filter { it.exported && it.packageName != packageName }
        .map { MobileApp(it.loadLabel(packageManager).toString().trim(), it) }
        .distinctBy { it.label to it.info.packageName }
        .sortedWith(compareBy({ it.label.lowercase() }, { it.info.packageName }))
        .toList()
}

private fun List<MobileApp>.entries() = JSONArray().also { array ->
    for (app in this) {
        array.put(JSONObject().put("label", app.label.take(128)).put("package", app.info.packageName))
    }
}

internal fun List<MobileApp>.appPage(query: String, offset: Int): JSONObject {
    val compact = query.filterNot(Char::isWhitespace)
    val matches = filter {
        it.label.filterNot(Char::isWhitespace).contains(compact, true) || it.info.packageName.contains(query, true)
    }
    val page = matches.drop(offset).take(50)
    val result = JSONObject().put("apps", page.entries())
    if (offset + page.size < matches.size) result.put("next_offset", offset + page.size)
    return result
}

internal fun List<MobileApp>.matchName(name: String): List<MobileApp> {
    val exact = filter { it.label.equals(name, true) }
    return exact.ifEmpty { filter { it.label.contains(name, true) } }
}

internal fun List<MobileApp>.lookupError(name: String, matches: List<MobileApp>): JSONObject {
    val candidates = matches.ifEmpty {
        filter { it.info.packageName.contains(name, true) || (it.label.isNotEmpty() && name.contains(it.label, true)) }
    }
    val reason = if (matches.isEmpty()) "No matching app name. Check candidates or search with mobile_list_apps."
        else "Multiple matching apps. Choose an exact package only if the target is clear."
    return JSONObject().put("error", reason).put("candidates", candidates.take(10).entries())
}
