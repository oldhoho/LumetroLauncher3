package ru.queuejw.lumetro.components.core.sidebar

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

class KeyboardKeyBindings(context: Context) {

    companion object {
        @Volatile
        private var instance: KeyboardKeyBindings? = null

        fun getInstance(context: Context): KeyboardKeyBindings {
            return instance ?: synchronized(this) {
                instance ?: KeyboardKeyBindings(context.applicationContext).also { instance = it }
            }
        }
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences("keyboard_bindings", Context.MODE_PRIVATE)

    enum class BindingType {
        NONE,
        APP,
        SHORTCUT,
        CUSTOM,
        AI_TASK,
        BUILTIN
    }

    object BuiltinAction {
        const val SCREEN_CONTENT = "screen_content"
        const val CLIPBOARD_CONTENT = "clipboard_content"
        const val PIN_POOL = "pin_pool"

        // v7.15: 严格对齐 GitHub 历史中老版九键键盘的特殊键/长按动作语义
        const val FROZEN_LIST = "frozen_list"          // 「已冻结」键短按：只看已冻结应用
        const val UNFROZEN_LIST = "unfrozen_list"      // 「未冻结」键短按：只看未冻结应用
        const val ALL_LIST = "all_list"                // 「全部」键短按：清空 T9、显示全部应用
        const val ONE_KEY_FREEZE = "one_key_freeze"    // 「已冻结」键长按：一键冻结冻结列表应用
        const val POWER_SAVE = "power_save"            // 「控制/省电」键长按：省电暗幕图层
        const val LOCK_MODE = "lock_mode"              // 「隐藏/锁定」键长按：隐藏并锁定图层
        const val DRIVE_MODE = "drive_mode"            // v8.87: 「快捷」tab 驾驶模式开关（自动朗读 + 自动语音）

        /** v7.39: 这三个列表动作只刷新悬浮窗内的应用列表，不收起 AI 悬浮窗。 */
        @JvmStatic
        fun isListAction(action: String): Boolean =
            action == FROZEN_LIST || action == UNFROZEN_LIST || action == ALL_LIST

        /** v8.87: 列表动作与驾驶模式切换都要求 AI 悬浮窗常驻。 */
        @JvmStatic
        fun isKeepFloatAction(action: String): Boolean = isListAction(action) || action == DRIVE_MODE
    }

    data class Binding @JvmOverloads constructor(
        val type: BindingType,
        val value: String,       // 应用：包名 / 快捷方式：action|extra / 自定义：JSON
        val label: String,       // 显示名称
        val id: String = "",     // v5.1: 自由快捷的稳定 id（数字绑定为空，用 key_0..9）
        val longBinding: Binding? = null  // v7.18: 自由快捷的长按绑定（数字键长按存独立 preference）
    )

    fun getBinding(digit: String): Binding = getBinding(digit, false)

    /** v7.18: 老版九键的点击 / 长按双快捷——slot=false 点按，slot=true 长按。 */
    fun getBinding(digit: String, longPress: Boolean): Binding {
        val p = if (longPress) "key_${digit}_long" else "key_${digit}"
        val typeStr = prefs.getString("${p}_type", "NONE") ?: "NONE"
        val value = prefs.getString("${p}_value", "") ?: ""
        val label = prefs.getString("${p}_label", "") ?: ""

        return Binding(
            type = try { BindingType.valueOf(typeStr) } catch (e: Exception) { BindingType.NONE },
            value = value,
            label = label
        )
    }

    fun setBinding(digit: String, binding: Binding) = setBinding(digit, binding, false)

    fun setBinding(digit: String, binding: Binding, longPress: Boolean) {
        val p = if (longPress) "key_${digit}_long" else "key_${digit}"
        prefs.edit()
            .putString("${p}_type", binding.type.name)
            .putString("${p}_value", binding.value)
            .putString("${p}_label", binding.label)
            .apply()
    }

    fun clearBinding(digit: String) = clearBinding(digit, false)

    fun clearBinding(digit: String, longPress: Boolean) {
        val p = if (longPress) "key_${digit}_long" else "key_${digit}"
        prefs.edit()
            .remove("${p}_type")
            .remove("${p}_value")
            .remove("${p}_label")
            .apply()
    }

    fun getAllBindings(): Map<String, Binding> {
        val result = mutableMapOf<String, Binding>()
        for (i in 0..9) {
            val binding = getBinding(i.toString())
            if (binding.type != BindingType.NONE) {
                result[i.toString()] = binding
            }
        }
        return result
    }

    // ============================================================
    // ========== v5.1: 自由快捷（无限新增，不占数字键） ==========
    // ============================================================
    private val freeKey = "free_bindings"

    /** 新增一个自由快捷，返回其稳定 id。 */
    fun addFree(binding: Binding): String {
        val id = "f_" + System.currentTimeMillis() + "_" + (Math.random() * 100000).toInt()
        val arr = allFree()
        val o = JSONObject()
        o.put("id", id)
        o.put("type", binding.type.name)
        o.put("value", binding.value)
        o.put("label", binding.label)
        putLongFields(o, binding.longBinding)
        arr.put(o)
        saveFree(arr)
        return id
    }

    fun updateFree(id: String, binding: Binding) {
        val arr = allFree()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id", "") == id) {
                o.put("type", binding.type.name)
                o.put("value", binding.value)
                o.put("label", binding.label)
                putLongFields(o, binding.longBinding)
                break
            }
        }
        saveFree(arr)
    }

    /** v7.18: 只更新自由快捷的长按绑定，保留点按绑定与 id。 */
    fun setFreeLongBinding(id: String, longBinding: Binding?) {
        val arr = allFree()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id", "") == id) {
                putLongFields(o, longBinding)
                break
            }
        }
        saveFree(arr)
    }

    private fun putLongFields(o: JSONObject, longBinding: Binding?) {
        if (longBinding == null || longBinding.type == BindingType.NONE) {
            o.remove("long_type"); o.remove("long_value"); o.remove("long_label")
        } else {
            o.put("long_type", longBinding.type.name)
            o.put("long_value", longBinding.value)
            o.put("long_label", longBinding.label)
        }
    }

    private fun readLongFields(o: JSONObject): Binding? {
        val t = try { BindingType.valueOf(o.optString("long_type", "NONE")) }
                catch (e: Exception) { BindingType.NONE }
        return if (t == BindingType.NONE) null
        else Binding(t, o.optString("long_value", ""), o.optString("long_label", ""))
    }

    fun removeFree(id: String) {
        val arr = allFree()
        val keep = org.json.JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("id", "") != id) keep.put(o)
        }
        saveFree(keep)
    }

    private fun allFree(): org.json.JSONArray = try {
        org.json.JSONArray(prefs.getString(freeKey, "[]") ?: "[]")
    } catch (e: Exception) {
        org.json.JSONArray()
    }

    private fun saveFree(arr: org.json.JSONArray) {
        prefs.edit().putString(freeKey, arr.toString()).apply()
    }

    /** 所有自由快捷（含稳定 id）。 */
    fun listFree(): List<Binding> {
        val arr = allFree()
        val out = ArrayList<Binding>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                Binding(
                    type = try { BindingType.valueOf(o.optString("type", "NONE")) }
                           catch (e: Exception) { BindingType.NONE },
                    value = o.optString("value", ""),
                    label = o.optString("label", ""),
                    id = o.optString("id", ""),
                    longBinding = readLongFields(o)
                )
            )
        }
        return out
    }

    // ============================================================
    // ========== 自定义 Intent 数据模型 ==========
    // ============================================================
    data class CustomIntent(
        val action: String = "",
        val data: String = "",
        val packageName: String = "",
        val category: String = ""
    ) {
        fun toJson(): String {
            val json = JSONObject()
            json.put("action", action)
            json.put("data", data)
            json.put("packageName", packageName)
            json.put("category", category)
            return json.toString()
        }

        companion object {
            fun fromJson(jsonStr: String): CustomIntent {
                return try {
                    val json = JSONObject(jsonStr)
                    CustomIntent(
                        action = json.optString("action", ""),
                        data = json.optString("data", ""),
                        packageName = json.optString("packageName", ""),
                        category = json.optString("category", "")
                    )
                } catch (e: Exception) {
                    CustomIntent()
                }
            }
        }
    }
}