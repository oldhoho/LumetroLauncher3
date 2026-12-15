package ru.queuejw.lumetro.components.freeze

import android.content.Context
import android.content.pm.ApplicationInfo
import org.json.JSONArray
import org.json.JSONObject

object FreezeManager {
    fun getList(context: Context): List<String> {
        val prefs = context.getSharedPreferences("freeze", Context.MODE_PRIVATE)
        val json = prefs.getString("freeze_list", "[]") ?: "[]"
        val arr = JSONArray(json)
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) list.add(arr.getString(i))
        return list
    }

    fun addToList(context: Context, pkg: String) {
        val list = getList(context).toMutableList()
        if (!list.contains(pkg)) { list.add(pkg); saveList(context, list) }
    }

    fun removeFromList(context: Context, pkg: String) {
        val list = getList(context).toMutableList()
        list.remove(pkg); saveList(context, list)
    }

    private fun saveList(context: Context, list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        context.getSharedPreferences("freeze", Context.MODE_PRIVATE).edit().putString("freeze_list", arr.toString()).apply()
    }

    fun setFrozen(context: Context, pkg: String, frozen: Boolean) {
        val prefs = context.getSharedPreferences("freeze", Context.MODE_PRIVATE)
        val json = prefs.getString("frozen_states", "{}") ?: "{}"
        val obj = JSONObject(json)
        obj.put(pkg, frozen)
        prefs.edit().putString("frozen_states", obj.toString()).apply()
    }

    fun isFrozen(context: Context, pkg: String): Boolean {
        val prefs = context.getSharedPreferences("freeze", Context.MODE_PRIVATE)
        val json = prefs.getString("frozen_states", "{}") ?: "{}"
        val obj = JSONObject(json)
        return obj.optBoolean(pkg, false)
    }

    /**
     * 查询系统真实冻结状态（组件被禁用或被挂起），查询失败时回退本地缓存。
     * 本地 frozen_states 只是意图缓存，可能因外部改动或写入失败而与实际不一致。
     */
    fun isActuallyFrozen(context: Context, pkg: String): Boolean {
        return try {
            val info = context.packageManager.getApplicationInfo(pkg, 0)
            !info.enabled || (info.flags and ApplicationInfo.FLAG_SUSPENDED) != 0
        } catch (e: Exception) {
            isFrozen(context, pkg)
        }
    }

    /**
     * v6.0: 快捷启动应用前先解冻（若被冻结）。用系统真实状态判断，只解冻真正被冻的。
     * Shizuku 未就绪或解冻失败不抛异常——调用方仍继续尝试拉起（可能本就没冻结，
     * 或 intent 仍可取）。与 PhoneControl.ensureUnfrozen 语义一致，供快捷栏复用。
     * @return 是否解冻成功或本就不需要解冻；false 仅表示"仍需尝试，但解冻这一步没成功"。
     */
    fun ensureUnfrozenForLaunch(context: Context, pkg: String): Boolean {
        return try {
            if (!isActuallyFrozen(context, pkg)) return true
            val sh = ShizukuHelper.getInstance()
            if (!sh.isReady()) return false
            val ok = sh.unfreezeApp(pkg)
            if (ok) setFrozen(context, pkg, false)
            ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "FreezeManager", "shortcut unfreeze $pkg -> $ok")
            ok
        } catch (t: Throwable) {
            ru.queuejw.lumetro.components.freeform.util.ExternalLogger.log(
                "FreezeManager", "shortcut unfreeze $pkg skip: ${t.message}")
            false
        }
    }

    fun getHiddenList(context: Context): List<String> {
        val prefs = context.getSharedPreferences("freeze", Context.MODE_PRIVATE)
        val json = prefs.getString("hidden_apps", "[]") ?: "[]"
        val arr = JSONArray(json)
        val list = mutableListOf<String>()
        for (i in 0 until arr.length()) list.add(arr.getString(i))
        return list
    }

    fun isHidden(context: Context, pkg: String): Boolean {
        return getHiddenList(context).contains(pkg)
    }

    fun toggleHidden(context: Context, pkg: String) {
        val list = getHiddenList(context).toMutableList()
        if (list.contains(pkg)) list.remove(pkg) else list.add(pkg)
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        context.getSharedPreferences("freeze", Context.MODE_PRIVATE).edit().putString("hidden_apps", arr.toString()).apply()
    }
}