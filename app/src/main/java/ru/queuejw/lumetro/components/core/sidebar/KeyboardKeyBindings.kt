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
    }

    data class Binding(
        val type: BindingType,
        val value: String,       // 应用：包名 / 快捷方式：action|extra / 自定义：JSON
        val label: String,       // 显示名称
        val id: String = ""      // v5.1: 自由快捷的稳定 id（数字绑定为空，用 key_0..9）
    )

    fun getBinding(digit: String): Binding {
        val typeStr = prefs.getString("key_${digit}_type", "NONE") ?: "NONE"
        val value = prefs.getString("key_${digit}_value", "") ?: ""
        val label = prefs.getString("key_${digit}_label", "") ?: ""

        return Binding(
            type = try { BindingType.valueOf(typeStr) } catch (e: Exception) { BindingType.NONE },
            value = value,
            label = label
        )
    }

    fun setBinding(digit: String, binding: Binding) {
        prefs.edit()
            .putString("key_${digit}_type", binding.type.name)
            .putString("key_${digit}_value", binding.value)
            .putString("key_${digit}_label", binding.label)
            .apply()
    }

    fun clearBinding(digit: String) {
        prefs.edit()
            .remove("key_${digit}_type")
            .remove("key_${digit}_value")
            .remove("key_${digit}_label")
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
                break
            }
        }
        saveFree(arr)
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
                    id = o.optString("id", "")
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