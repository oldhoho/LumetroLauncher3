package ru.queuejw.lumetro.components.freeform

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

class WorkbenchSettings(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences("workbench_settings", Context.MODE_PRIVATE)

    var height: Int
        get() = prefs.getInt("workbench_height", 46)
        set(value) {
            prefs.edit().putInt("workbench_height", value).apply()
        }

    var enabled: Boolean
        get() = prefs.getBoolean("workbench_enabled", true)
        set(value) {
            prefs.edit().putBoolean("workbench_enabled", value).apply()
        }

    var showAppsListOnStart: Boolean
        get() = prefs.getBoolean("workbench_show_apps_on_start", false)
        set(value) {
            prefs.edit().putBoolean("workbench_show_apps_on_start", value).apply()
        }

    var autoHideDelay: Int
        get() = prefs.getInt("workbench_auto_hide_delay", 0)
        set(value) {
            prefs.edit().putInt("workbench_auto_hide_delay", value).apply()
        }

    // ========== 应用列表面板设置 ==========
    var appListWidthRatio: Float
        get() = prefs.getFloat("app_list_width_ratio", 0.85f)
        set(value) {
            prefs.edit().putFloat("app_list_width_ratio", value.coerceIn(0.5f, 1.0f)).apply()
        }

    var appListHeightRatio: Float
        get() = prefs.getFloat("app_list_height_ratio", 0.9f)
        set(value) {
            prefs.edit().putFloat("app_list_height_ratio", value.coerceIn(0.1f, 2.0f)).apply()
        }

    var appListVerticalOffset: Int
        get() = prefs.getInt("app_list_vertical_offset", 0)
        set(value) {
            prefs.edit().putInt("app_list_vertical_offset", value.coerceIn(0, 400)).apply()
        }

    var appListCornerRadius: Int
        get() = prefs.getInt("app_list_corner_radius", 24)
        set(value) {
            prefs.edit().putInt("app_list_corner_radius", value.coerceIn(0, 50)).apply()
        }

    var appListDimAlpha: Float
        get() = prefs.getFloat("app_list_dim_alpha", 0.8f)
        set(value) {
            prefs.edit().putFloat("app_list_dim_alpha", value.coerceIn(0.0f, 0.9f)).apply()
        }

    // v6.88: AI 窗自身透明度（v7.08 起只作用于底板背景色，文字/图标保持不透明）
    var appListPanelAlpha: Float
        get() = prefs.getFloat("app_list_panel_alpha", 1.0f)
        set(value) {
            prefs.edit().putFloat("app_list_panel_alpha", value.coerceIn(0.3f, 1.0f)).apply()
        }

    // v7.11: 窗内次级菜单/弹窗图层透明度——独立于主底板，解决各图层透明度不可分别调
    var aiPanelMenuAlpha: Float
        get() = prefs.getFloat("ai_panel_menu_alpha", 1.0f)
        set(value) {
            prefs.edit().putFloat("ai_panel_menu_alpha", value.coerceIn(0.3f, 1.0f)).apply()
        }

    // v7.08: AI 窗底板背景虚化（Android 12+ 独立模糊窗口，仅虚化面板矩形）
    var aiPanelBackgroundBlur: Boolean
        get() = prefs.getBoolean("ai_panel_background_blur", false)
        set(value) {
            prefs.edit().putBoolean("ai_panel_background_blur", value).apply()
        }

    // v6.88: 点 AI 窗外部自动收起（回空白桌面）
    var consoleTapOutsideHide: Boolean
        get() = prefs.getBoolean("console_tap_outside_hide", true)
        set(value) {
            prefs.edit().putBoolean("console_tap_outside_hide", value).apply()
        }

    // ========== 手势条设置（持久化） ==========
    var gestureStripWidth: Int
        get() = prefs.getInt("gesture_strip_width", 6)
        set(value) {
            prefs.edit().putInt("gesture_strip_width", value.coerceIn(2, 32)).apply()
        }

    var gestureStripHeight: Int
        get() = prefs.getInt("gesture_strip_height", 0)
        set(value) {
            prefs.edit().putInt("gesture_strip_height", value.coerceAtLeast(0)).apply()
        }

    var gestureStripOffset: Int
        get() = prefs.getInt("gesture_strip_offset", 0)
        set(value) {
            prefs.edit().putInt("gesture_strip_offset", value.coerceIn(0, 800)).apply()
        }

    var gestureStripAlpha: Float
        get() = prefs.getFloat("gesture_strip_alpha", 0.3f)
        set(value) {
            prefs.edit().putFloat("gesture_strip_alpha", value.coerceIn(0.0f, 1.0f)).apply()
        }

    // ========== 磁贴面板和右侧手势条禁用开关 ==========
    var tilesPanelEnabled: Boolean
        get() = prefs.getBoolean("tiles_panel_enabled", true)
        set(value) {
            prefs.edit().putBoolean("tiles_panel_enabled", value).apply()
        }

    // ========== 工作台固定应用槽位 ==========
    var appSlots: List<Pair<String, String>>
        get() {
            val raw = prefs.getString("workbench_app_slots", null) ?: return emptyList()
            return try {
                val array = JSONArray(raw)
                (0 until array.length()).map { i ->
                    val obj = array.getJSONObject(i)
                    obj.getString("pkg") to obj.getString("name")
                }
            } catch (e: Exception) {
                emptyList()
            }
        }
        set(value) {
            val array = JSONArray()
            value.forEach { (pkg, name) ->
                array.put(JSONObject().apply {
                    put("pkg", pkg)
                    put("name", name)
                })
            }
            prefs.edit().putString("workbench_app_slots", array.toString()).apply()
        }

    // ========== 工作台列表图标左右间距（dp，0-30） ==========
    var iconSpacing: Int
        get() = prefs.getInt("workbench_icon_spacing", 0)
        set(value) {
            prefs.edit().putInt("workbench_icon_spacing", value.coerceIn(0, 30)).apply()
        }
}