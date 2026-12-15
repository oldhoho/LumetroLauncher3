package ru.queuejw.lumetro.web

import android.content.Context
import android.util.Base64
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

        /** v6.7.9: 自包含收藏快捷——把标题/步骤/对话数据烘焙进 value，
         *  使快捷不再依赖归档库（归档 FIFO 挤出或手动删除后仍可执行）。
         *  格式："SC1:" + Base64(JSON{id,t,s,u})。纯本地，零 token。 */
        private const val SC_PREFIX = "SC1:"

        @JvmStatic
        fun packForShortcut(tr: TaskReplay): String {
            val o = JSONObject()
            o.put("id", tr.id)
            o.put("t", tr.title)
            o.put("s", tr.stepsJson)
            o.put("u", tr.turnsJson)
            val raw = o.toString().toByteArray(Charsets.UTF_8)
            return SC_PREFIX + Base64.encodeToString(raw, Base64.NO_WRAP)
        }

        /** 从快捷 value 解出自包含数据；非 SC1 格式（旧纯 id）返回 null，调用方回退按 id 查库。 */
        @JvmStatic
        fun unpackShortcut(value: String?): TaskReplay? {
            if (value == null || !value.startsWith(SC_PREFIX)) return null
            return try {
                val json = String(Base64.decode(value.substring(SC_PREFIX.length), Base64.NO_WRAP), Charsets.UTF_8)
                val o = JSONObject(json)
                TaskReplay(
                    o.optString("id", ""),
                    o.optString("t", ""),
                    o.optString("u", "[]"),
                    0L,
                    o.optString("s", "[]")
                )
            } catch (e: Exception) {
                null
            }
        }

        /** 取快捷 value 里烘焙的任务 id（自包含或旧纯 id），供去重比较。 */
        @JvmStatic
        fun shortcutId(value: String?): String? {
            if (value == null) return null
            val unpacked = unpackShortcut(value)
            return unpacked?.id?.takeIf { it.isNotEmpty() } ?: value
        }

        /** v6.8: 用微调后的步骤重新烘焙自包含快捷 value（保留 id/title/turns）。
         *  解不出（旧纯 id）返回 null，调用方回退按 id 查库。纯本地、零 token。 */
        @JvmStatic
        fun repackSteps(value: String?, newStepsJson: String): String? {
            val tr = unpackShortcut(value) ?: return null
            return packForShortcut(tr.copy(stepsJson = newStepsJson))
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
