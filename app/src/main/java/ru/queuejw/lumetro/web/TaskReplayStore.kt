package ru.queuejw.lumetro.web

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * v4.8: 收藏任务（离线完整回放）本地存储。
 * 纯 SharedPreferences，零 token、不联网、不碰后端红线。
 * 每条收藏 = 一段完整对话（若干轮 role+text）+ 标题 + 时间戳。
 * v5.1: 增加 stepsJson（手机控制编排的确定性动作流程，可真实回放）+ 按标题去重。
 */
class TaskReplayStore(context: Context) {

    companion object {
        /** v5.2: 归档会话历史上限，超出删除最旧（FIFO）。 */
        const val MAX_ITEMS = 10

        @Volatile
        private var instance: TaskReplayStore? = null

        @JvmStatic
        fun getInstance(c: Context): TaskReplayStore =
            instance ?: synchronized(this) {
                instance ?: TaskReplayStore(c.applicationContext).also { instance = it }
            }
    }

    private val prefs = context.getSharedPreferences("task_replays", Context.MODE_PRIVATE)
    private val key = "items"

    data class TaskReplay(
        val id: String,
        val title: String,
        val turnsJson: String,
        val ts: Long,
        val stepsJson: String = "[]"      // v5.1: 动作流程 [{action,arg,label,type,wait_ms}]
    )

    private fun all(): JSONArray = try {
        JSONArray(prefs.getString(key, "[]"))
    } catch (e: Exception) {
        JSONArray()
    }

    private fun save(arr: JSONArray) {
        prefs.edit().putString(key, arr.toString()).apply()
    }

    /**
     * v5.1: 收藏。按 title（去空白后）去重——同指令不重复收藏；重复时返回 ""。
     * @return 新增条目 id；若已存在同标题则返回空串。
     */
    fun add(title: String, turnsJson: String, stepsJson: String = "[]"): String {
        val norm = title.trim()
        val arr = all()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("title", "").trim() == norm) return ""
        }
        val id = "tr_" + System.currentTimeMillis()
        val o = JSONObject()
        o.put("id", id)
        o.put("title", title)
        o.put("turns", turnsJson)
        o.put("steps", stepsJson)
        o.put("ts", System.currentTimeMillis())
        arr.put(o)
        trimToLimit(arr)
        save(arr)
        return id
    }

    /** v5.2: 上限 10 条，超出按 ts 升序删除最旧，保证归档历史不无限堆积。 */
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

    /** v5.2: 重命名归档/收藏任务（快捷栏长按「编辑标题」）。 */
    fun rename(id: String, newTitle: String) {
        val arr = all()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id", "") == id) {
                o.put("title", newTitle)
                break
            }
        }
        save(arr)
    }

    /** v5.2: 手动调整任务流程步骤（快捷栏长按「流程审查」保存）。 */
    fun updateSteps(id: String, stepsJson: String) {
        val arr = all()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id", "") == id) {
                o.put("steps", stepsJson)
                break
            }
        }
        save(arr)
    }

    /** v5.2: 供归档覆盖步骤+标题（保存审查结果后刷新用不到，预留）。 */
    fun update(id: String, title: String, stepsJson: String) {
        val arr = all()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id", "") == id) {
                o.put("title", title)
                o.put("steps", stepsJson)
                break
            }
        }
        save(arr)
    }

    fun list(): List<TaskReplay> {
        val arr = all()
        val out = ArrayList<TaskReplay>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                TaskReplay(
                    o.optString("id", ""),
                    o.optString("title", ""),
                    o.optString("turns", "[]"),
                    o.optLong("ts", 0),
                    o.optString("steps", "[]")
                )
            )
        }
        return out.sortedByDescending { it.ts }
    }

    fun get(id: String): TaskReplay? = list().firstOrNull { it.id == id }

    fun remove(id: String) {
        val arr = all()
        val keep = JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id", "") != id) keep.put(o)
        }
        save(keep)
    }
}
