package ru.queuejw.lumetro.web

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * v6.0: 失败/未完成任务记录（手机控制槽，纯本地零 token）。
 *
 * 与 TaskReplayStore（成功归档、可回放、上限10）物理隔离：失败任务不能回放，
 * 只留「指令原文 + 对话轮次 + 已采集的闭环步骤 + 失败原因 + 时间戳」，供用户在
 * 失败面板回看、并随调试日志一并导出反馈。上限 20 条 FIFO，超出删最旧。
 */
class FailedTaskStore(context: Context) {

    companion object {
        const val MAX_ITEMS = 20

        @Volatile
        private var instance: FailedTaskStore? = null

        @JvmStatic
        fun getInstance(c: Context): FailedTaskStore =
            instance ?: synchronized(this) {
                instance ?: FailedTaskStore(c.applicationContext).also { instance = it }
            }
    }

    private val prefs = context.getSharedPreferences("failed_tasks", Context.MODE_PRIVATE)
    private val key = "items"

    data class FailedTask(
        val id: String,
        val title: String,
        val turnsJson: String,
        val stepsJson: String,
        val reason: String,
        val ts: Long
    )

    private fun all(): JSONArray = try {
        JSONArray(prefs.getString(key, "[]"))
    } catch (e: Exception) {
        JSONArray()
    }

    private fun save(arr: JSONArray) {
        prefs.edit().putString(key, arr.toString()).apply()
    }

    /** 追加一条失败记录，无去重（同一失败可多次记录，带时间戳区分）。 */
    fun add(title: String, turnsJson: String, stepsJson: String, reason: String): String {
        val arr = all()
        val id = "fail_" + System.currentTimeMillis() + "_" + (Math.random() * 100000).toInt()
        val o = JSONObject()
        o.put("id", id)
        o.put("title", title)
        o.put("turns", turnsJson)
        o.put("steps", stepsJson)
        o.put("reason", reason)
        o.put("ts", System.currentTimeMillis())
        arr.put(o)
        trimToLimit(arr)
        save(arr)
        return id
    }

    private fun trimToLimit(arr: JSONArray) {
        while (arr.length() > MAX_ITEMS) {
            var oldestIdx = 0
            var oldestTs = Long.MAX_VALUE
            for (i in 0 until arr.length()) {
                val ts = arr.optJSONObject(i)?.optLong("ts", 0) ?: 0
                if (ts < oldestTs) { oldestTs = ts; oldestIdx = i }
            }
            arr.remove(oldestIdx)
        }
    }

    fun list(): List<FailedTask> {
        val arr = all()
        val out = ArrayList<FailedTask>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                FailedTask(
                    o.optString("id", ""),
                    o.optString("title", ""),
                    o.optString("turns", "[]"),
                    o.optString("steps", "[]"),
                    o.optString("reason", ""),
                    o.optLong("ts", 0)
                )
            )
        }
        return out.sortedByDescending { it.ts }
    }

    fun remove(id: String) {
        val arr = all()
        val keep = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id", "") != id) keep.put(o)
        }
        save(keep)
    }

    fun clear() {
        save(JSONArray())
    }
}
