package ru.queuejw.lumetro.components.freeform

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import androidx.core.graphics.ColorUtils

/**
 * 九键面板与底部工作条的外观设置。默认值即原始外观，未改过任何项时视觉不变。
 */
class WorkbenchStyle(private val context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences("workbench_style", Context.MODE_PRIVATE)

    // ========== 九键面板 ==========
    var keyboardHeightDp: Int
        get() = prefs.getInt("keyboard_height", 200)
        set(value) = prefs.edit().putInt("keyboard_height", value.coerceIn(40, 320)).apply()

    var keyboardPanelColor: String
        get() = prefs.getString("keyboard_panel_color", "#141414") ?: "#141414"
        set(value) = prefs.edit().putString("keyboard_panel_color", value).apply()

    var keyboardPanelAlpha: Int
        get() = prefs.getInt("keyboard_panel_alpha", 100)
        set(value) = prefs.edit().putInt("keyboard_panel_alpha", value.coerceIn(0, 100)).apply()

    // ========== 键帽 ==========
    /** 键帽风格：见 KeycapDrawable.STYLE_NAMES / STYLE_COUNT */
    var keycapStyle: Int
        get() = prefs.getInt("keycap_style", 1)
        set(value) = prefs.edit().putInt(
            "keycap_style",
            value.coerceIn(0, ru.queuejw.lumetro.components.ui.keycap.KeycapDrawable.STYLE_COUNT - 1)
        ).apply()

    // ========== 工作台键帽（与九键面板独立） ==========
    var workbenchKeycapStyle: Int
        get() = prefs.getInt("wb_keycap_style", 1)
        set(value) = prefs.edit().putInt(
            "wb_keycap_style",
            value.coerceIn(0, ru.queuejw.lumetro.components.ui.keycap.KeycapDrawable.STYLE_COUNT - 1)
        ).apply()

    var workbenchKeycapCornerDp: Int
        get() = prefs.getInt("wb_keycap_corner", 12)
        set(value) = prefs.edit().putInt("wb_keycap_corner", value.coerceIn(0, 20)).apply()

    var workbenchKeycapDepthDp: Int
        get() = prefs.getInt("wb_keycap_depth", 3)
        set(value) = prefs.edit().putInt("wb_keycap_depth", value.coerceIn(0, 8)).apply()

    var workbenchKeyTopColor: String
        get() = prefs.getString("wb_key_top_color", "#2E2E2E") ?: "#2E2E2E"
        set(value) = prefs.edit().putString("wb_key_top_color", value).apply()

    var workbenchKeyBottomColor: String
        get() = prefs.getString("wb_key_bottom_color", "#1E1E1E") ?: "#1E1E1E"
        set(value) = prefs.edit().putString("wb_key_bottom_color", value).apply()

    var workbenchKeyPressedTopColor: String
        get() = prefs.getString("wb_key_pressed_top", "#1A1A1A") ?: "#1A1A1A"
        set(value) = prefs.edit().putString("wb_key_pressed_top", value).apply()

    var workbenchKeyPressedBottomColor: String
        get() = prefs.getString("wb_key_pressed_bottom", "#141414") ?: "#141414"
        set(value) = prefs.edit().putString("wb_key_pressed_bottom", value).apply()

    var workbenchKeycapFrameEnabled: Boolean
        get() = prefs.getBoolean("wb_keycap_frame", true)
        set(value) = prefs.edit().putBoolean("wb_keycap_frame", value).apply()

    var workbenchKeycapFrameAlpha: Int
        get() = prefs.getInt("wb_keycap_frame_alpha", 100)
        set(value) = prefs.edit().putInt("wb_keycap_frame_alpha", value.coerceIn(0, 100)).apply()

    // ========== v7.48: 工作台键帽四向间距（上下左右独立可调，dp） ==========
    // 未单独设置时：上/下 = 0，左/右沿用旧「图标间距」，保证默认值即原始外观。
    var workbenchKeycapGapTopDp: Int
        get() = prefs.getInt("wb_keycap_gap_top", 0).coerceIn(0, 30)
        set(value) = prefs.edit().putInt("wb_keycap_gap_top", value.coerceIn(0, 30)).apply()

    var workbenchKeycapGapBottomDp: Int
        get() = prefs.getInt("wb_keycap_gap_bottom", 0).coerceIn(0, 30)
        set(value) = prefs.edit().putInt("wb_keycap_gap_bottom", value.coerceIn(0, 30)).apply()

    var workbenchKeycapGapLeftDp: Int
        get() = prefs.getInt("wb_keycap_gap_left", -1)
            .let { if (it < 0) WorkbenchSettings(context).iconSpacing else it.coerceIn(0, 30) }
        set(value) = prefs.edit().putInt("wb_keycap_gap_left", value.coerceIn(0, 30)).apply()

    var workbenchKeycapGapRightDp: Int
        get() = prefs.getInt("wb_keycap_gap_right", -1)
            .let { if (it < 0) WorkbenchSettings(context).iconSpacing else it.coerceIn(0, 30) }
        set(value) = prefs.edit().putInt("wb_keycap_gap_right", value.coerceIn(0, 30)).apply()

    /** 图标裁切窗口风格：见 IconWindowDrawable.STYLE_NAMES（0 圆角方窗） */
    var workbenchIconCropStyle: Int
        get() = prefs.getInt("wb_icon_crop_style", 0)
        set(value) = prefs.edit().putInt("wb_icon_crop_style", value.coerceIn(0, 11)).apply()

    var keycapCornerDp: Int
        get() = prefs.getInt("keycap_corner", 8)
        set(value) = prefs.edit().putInt("keycap_corner", value.coerceIn(0, 20)).apply()

    var keycapDepthDp: Int
        get() = prefs.getInt("keycap_depth", 3)
        set(value) = prefs.edit().putInt("keycap_depth", value.coerceIn(0, 8)).apply()

    /** v7.16: 快捷栏键位尺寸（正方形边长 dp），保留供旧值兼容。 */
    var shortcutKeySizeDp: Int
        get() = prefs.getInt("shortcut_key_size", 48)
        set(value) = prefs.edit().putInt("shortcut_key_size", value.coerceIn(32, 120)).apply()

    /** v7.17: 快捷栏键位宽度（dp），与高度独立可调；首次读取沿用旧的正方形尺寸。 */
    var shortcutKeyWidthDp: Int
        get() = prefs.getInt("shortcut_key_width", shortcutKeySizeDp).coerceIn(32, 120)
        set(value) = prefs.edit().putInt("shortcut_key_width", value.coerceIn(32, 120)).apply()

    /** v7.17: 快捷栏键位高度（dp），与宽度独立可调。 */
    var shortcutKeyHeightDp: Int
        get() = prefs.getInt("shortcut_key_height", shortcutKeySizeDp).coerceIn(32, 120)
        set(value) = prefs.edit().putInt("shortcut_key_height", value.coerceIn(32, 120)).apply()

    var keyGapDp: Int
        get() = prefs.getInt("key_gap", 2)
        set(value) = prefs.edit().putInt("key_gap", value.coerceIn(0, 10)).apply()

    var keyTopColor: String
        get() = prefs.getString("key_top_color", "#2E2E2E") ?: "#2E2E2E"
        set(value) = prefs.edit().putString("key_top_color", value).apply()

    var keyBottomColor: String
        get() = prefs.getString("key_bottom_color", "#1E1E1E") ?: "#1E1E1E"
        set(value) = prefs.edit().putString("key_bottom_color", value).apply()

    var keyPressedTopColor: String
        get() = prefs.getString("key_pressed_top_color", "#1A1A1A") ?: "#1A1A1A"
        set(value) = prefs.edit().putString("key_pressed_top_color", value).apply()

    var keyPressedBottomColor: String
        get() = prefs.getString("key_pressed_bottom_color", "#141414") ?: "#141414"
        set(value) = prefs.edit().putString("key_pressed_bottom_color", value).apply()

    var keycapFrameEnabled: Boolean
        get() = prefs.getBoolean("keycap_frame", true)
        set(value) = prefs.edit().putBoolean("keycap_frame", value).apply()

    var keycapFrameAlpha: Int
        get() = prefs.getInt("keycap_frame_alpha", 100)
        set(value) = prefs.edit().putInt("keycap_frame_alpha", value.coerceIn(0, 100)).apply()

    /** 关闭面板阴影等视觉效果，换取呼出与滚动更流畅 */
    var reduceEffects: Boolean
        get() = prefs.getBoolean("reduce_effects", false)
        set(value) = prefs.edit().putBoolean("reduce_effects", value).apply()

    // ========== 文字 ==========
    var digitTextSizeSp: Int
        get() = prefs.getInt("digit_text_size", 14)
        set(value) = prefs.edit().putInt("digit_text_size", value.coerceIn(10, 24)).apply()

    var functionTextSizeSp: Int
        get() = prefs.getInt("function_text_size", 11)
        set(value) = prefs.edit().putInt("function_text_size", value.coerceIn(8, 20)).apply()

    var subTextSizeSp: Int
        get() = prefs.getInt("sub_text_size", 8)
        set(value) = prefs.edit().putInt("sub_text_size", value.coerceIn(6, 14)).apply()

    var primaryTextColor: String
        get() = prefs.getString("primary_text_color", "#FFE8E8E8") ?: "#FFE8E8E8"
        set(value) = prefs.edit().putString("primary_text_color", value).apply()

    var subTextColor: String
        get() = prefs.getString("sub_text_color", "#99E8E8E8") ?: "#99E8E8E8"
        set(value) = prefs.edit().putString("sub_text_color", value).apply()

    // ========== AI 栏 ==========
    var aiBarVisible: Boolean
        get() = prefs.getBoolean("ai_bar_visible", true)
        set(value) = prefs.edit().putBoolean("ai_bar_visible", value).apply()

    var aiBarColor: String
        get() = prefs.getString("ai_bar_color", "#0F0F0F") ?: "#0F0F0F"
        set(value) = prefs.edit().putString("ai_bar_color", value).apply()

    var aiBarTextColor: String
        get() = prefs.getString("ai_bar_text_color", "#CCE8E8E8") ?: "#CCE8E8E8"
        set(value) = prefs.edit().putString("ai_bar_text_color", value).apply()

    // ========== v7.18: AI 窗顶部标签栏（tabRow） ==========
    var topBarVisible: Boolean
        get() = prefs.getBoolean("ai_top_bar_visible", true)
        set(value) = prefs.edit().putBoolean("ai_top_bar_visible", value).apply()

    /** 0 = 自适应内容高度 */
    var topBarHeightDp: Int
        get() = prefs.getInt("ai_top_bar_height", 0)
        set(value) = prefs.edit().putInt("ai_top_bar_height", value.coerceIn(0, 64)).apply()

    var topBarColor: String
        get() = prefs.getString("ai_top_bar_color", "#17171A") ?: "#17171A"
        set(value) = prefs.edit().putString("ai_top_bar_color", value).apply()

    var topBarAlpha: Int
        get() = prefs.getInt("ai_top_bar_alpha", 100)
        set(value) = prefs.edit().putInt("ai_top_bar_alpha", value.coerceIn(0, 100)).apply()

    var topBarTextColor: String
        get() = prefs.getString("ai_top_bar_text_color", "#92929B") ?: "#92929B"
        set(value) = prefs.edit().putString("ai_top_bar_text_color", value).apply()

    var topBarActiveColor: String
        get() = prefs.getString("ai_top_bar_active_color", "#FFFFFF") ?: "#FFFFFF"
        set(value) = prefs.edit().putString("ai_top_bar_active_color", value).apply()

    var topBarActiveBgColor: String
        get() = prefs.getString("ai_top_bar_active_bg", "#5573E8") ?: "#5573E8"
        set(value) = prefs.edit().putString("ai_top_bar_active_bg", value).apply()

    var topBarTextSizeSp: Int
        get() = prefs.getInt("ai_top_bar_text_size", 12)
        set(value) = prefs.edit().putInt("ai_top_bar_text_size", value.coerceIn(8, 22)).apply()

    var topBarCornerDp: Int
        get() = prefs.getInt("ai_top_bar_corner", 0)
        set(value) = prefs.edit().putInt("ai_top_bar_corner", value.coerceIn(0, 24)).apply()

    // ========== v7.52: 顶部标签按钮键帽（专属 7 种风格，0=原生） ==========
    var topTabKeycapStyle: Int
        get() = prefs.getInt("ai_top_tab_keycap_style", 0)
            .coerceIn(0, ru.queuejw.lumetro.components.ui.keycap.UiKeycap.TAB_STYLE_COUNT - 1)
        set(value) = prefs.edit().putInt(
            "ai_top_tab_keycap_style",
            value.coerceIn(0, ru.queuejw.lumetro.components.ui.keycap.UiKeycap.TAB_STYLE_COUNT - 1)
        ).apply()

    var topTabKeycapCornerDp: Int
        get() = prefs.getInt("ai_top_tab_keycap_corner", 10)
        set(value) = prefs.edit().putInt("ai_top_tab_keycap_corner", value.coerceIn(0, 24)).apply()

    var topTabKeycapDepthDp: Int
        get() = prefs.getInt("ai_top_tab_keycap_depth", 3)
        set(value) = prefs.edit().putInt("ai_top_tab_keycap_depth", value.coerceIn(0, 8)).apply()

    var topTabKeycapTopColor: String
        get() = prefs.getString("ai_top_tab_keycap_top", "#5573E8") ?: "#5573E8"
        set(value) = prefs.edit().putString("ai_top_tab_keycap_top", value).apply()

    var topTabKeycapBottomColor: String
        get() = prefs.getString("ai_top_tab_keycap_bottom", "#3D57C0") ?: "#3D57C0"
        set(value) = prefs.edit().putString("ai_top_tab_keycap_bottom", value).apply()

    var topTabInactiveTopColor: String
        get() = prefs.getString("ai_top_tab_keycap_off_top", "#232329") ?: "#232329"
        set(value) = prefs.edit().putString("ai_top_tab_keycap_off_top", value).apply()

    var topTabInactiveBottomColor: String
        get() = prefs.getString("ai_top_tab_keycap_off_bottom", "#18181D") ?: "#18181D"
        set(value) = prefs.edit().putString("ai_top_tab_keycap_off_bottom", value).apply()

    // ========== v7.52: 底部标签按钮键帽（顶部槽切换栏，0=原生） ==========
    var slotTabKeycapStyle: Int
        get() = prefs.getInt("ai_slot_tab_keycap_style", 0)
            .coerceIn(0, ru.queuejw.lumetro.components.ui.keycap.UiKeycap.TAB_STYLE_COUNT - 1)
        set(value) = prefs.edit().putInt(
            "ai_slot_tab_keycap_style",
            value.coerceIn(0, ru.queuejw.lumetro.components.ui.keycap.UiKeycap.TAB_STYLE_COUNT - 1)
        ).apply()

    var slotTabKeycapCornerDp: Int
        get() = prefs.getInt("ai_slot_tab_keycap_corner", 10)
        set(value) = prefs.edit().putInt("ai_slot_tab_keycap_corner", value.coerceIn(0, 24)).apply()

    var slotTabKeycapDepthDp: Int
        get() = prefs.getInt("ai_slot_tab_keycap_depth", 3)
        set(value) = prefs.edit().putInt("ai_slot_tab_keycap_depth", value.coerceIn(0, 8)).apply()

    var slotTabKeycapTopColor: String
        get() = prefs.getString("ai_slot_tab_keycap_top", "#4A7DFF") ?: "#4A7DFF"
        set(value) = prefs.edit().putString("ai_slot_tab_keycap_top", value).apply()

    var slotTabKeycapBottomColor: String
        get() = prefs.getString("ai_slot_tab_keycap_bottom", "#345BC6") ?: "#345BC6"
        set(value) = prefs.edit().putString("ai_slot_tab_keycap_bottom", value).apply()

    var slotTabInactiveTopColor: String
        get() = prefs.getString("ai_slot_tab_keycap_off_top", "#2A2A2E") ?: "#2A2A2E"
        set(value) = prefs.edit().putString("ai_slot_tab_keycap_off_top", value).apply()

    var slotTabInactiveBottomColor: String
        get() = prefs.getString("ai_slot_tab_keycap_off_bottom", "#1E1E22") ?: "#1E1E22"
        set(value) = prefs.edit().putString("ai_slot_tab_keycap_off_bottom", value).apply()

    // ========== v7.52: AI 窗外框键帽（专属 5 种风格，0=原生圆角） ==========
    var aiWindowKeycapStyle: Int
        get() = prefs.getInt("ai_win_keycap_style", 0)
            .coerceIn(0, ru.queuejw.lumetro.components.ui.keycap.UiKeycap.WIN_STYLE_COUNT - 1)
        set(value) = prefs.edit().putInt(
            "ai_win_keycap_style",
            value.coerceIn(0, ru.queuejw.lumetro.components.ui.keycap.UiKeycap.WIN_STYLE_COUNT - 1)
        ).apply()

    var aiWindowKeycapCornerDp: Int
        get() = prefs.getInt("ai_win_keycap_corner", 24)
        set(value) = prefs.edit().putInt("ai_win_keycap_corner", value.coerceIn(0, 48)).apply()

    var aiWindowKeycapDepthDp: Int
        get() = prefs.getInt("ai_win_keycap_depth", 8)
        set(value) = prefs.edit().putInt("ai_win_keycap_depth", value.coerceIn(0, 20)).apply()

    var aiWindowKeycapTopColor: String
        get() = prefs.getString("ai_win_keycap_top", "#2B2B33") ?: "#2B2B33"
        set(value) = prefs.edit().putString("ai_win_keycap_top", value).apply()

    var aiWindowKeycapBottomColor: String
        get() = prefs.getString("ai_win_keycap_bottom", "#131318") ?: "#131318"
        set(value) = prefs.edit().putString("ai_win_keycap_bottom", value).apply()

    var aiWindowKeycapFrameAlpha: Int
        get() = prefs.getInt("ai_win_keycap_frame_alpha", 100)
        set(value) = prefs.edit().putInt("ai_win_keycap_frame_alpha", value.coerceIn(0, 100)).apply()

    // ========== v7.18: AI 窗顶部状态栏（chatHeader） ==========
    var chatHeaderVisible: Boolean
        get() = prefs.getBoolean("ai_chat_header_visible", true)
        set(value) = prefs.edit().putBoolean("ai_chat_header_visible", value).apply()

    var chatHeaderColor: String
        get() = prefs.getString("ai_chat_header_color", "#1E2023") ?: "#1E2023"
        set(value) = prefs.edit().putString("ai_chat_header_color", value).apply()

    var chatHeaderTextColor: String
        get() = prefs.getString("ai_chat_header_text_color", "#92929B") ?: "#92929B"
        set(value) = prefs.edit().putString("ai_chat_header_text_color", value).apply()

    var chatHeaderTextSizeSp: Int
        get() = prefs.getInt("ai_chat_header_text_size", 12)
        set(value) = prefs.edit().putInt("ai_chat_header_text_size", value.coerceIn(8, 20)).apply()

    // ========== v7.18: AI 窗底部输入栏与发送按钮 ==========
    var inputBarVisible: Boolean
        get() = prefs.getBoolean("ai_input_bar_visible", true)
        set(value) = prefs.edit().putBoolean("ai_input_bar_visible", value).apply()

    /** 0 = 自适应内容高度 */
    var inputBarHeightDp: Int
        get() = prefs.getInt("ai_input_bar_height", 0)
        set(value) = prefs.edit().putInt("ai_input_bar_height", value.coerceIn(0, 96)).apply()

    var inputBarColor: String
        get() = prefs.getString("ai_input_bar_color", "#1E2023") ?: "#1E2023"
        set(value) = prefs.edit().putString("ai_input_bar_color", value).apply()

    var inputBarAlpha: Int
        get() = prefs.getInt("ai_input_bar_alpha", 100)
        set(value) = prefs.edit().putInt("ai_input_bar_alpha", value.coerceIn(0, 100)).apply()

    var inputBarTextColor: String
        get() = prefs.getString("ai_input_bar_text_color", "#ECECF0") ?: "#ECECF0"
        set(value) = prefs.edit().putString("ai_input_bar_text_color", value).apply()

    var inputBarHintColor: String
        get() = prefs.getString("ai_input_bar_hint_color", "#92929B") ?: "#92929B"
        set(value) = prefs.edit().putString("ai_input_bar_hint_color", value).apply()

    var inputBarHint: String
        get() = prefs.getString("ai_input_bar_hint", "输入应用名 / 九键拼音…") ?: "输入应用名 / 九键拼音…"
        set(value) = prefs.edit().putString("ai_input_bar_hint", value).apply()

    var inputBarTextSizeSp: Int
        get() = prefs.getInt("ai_input_bar_text_size", 14)
        set(value) = prefs.edit().putInt("ai_input_bar_text_size", value.coerceIn(9, 24)).apply()

    var inputBarCornerDp: Int
        get() = prefs.getInt("ai_input_bar_corner", 0)
        set(value) = prefs.edit().putInt("ai_input_bar_corner", value.coerceIn(0, 24)).apply()

    var sendBtnVisible: Boolean
        get() = prefs.getBoolean("ai_send_btn_visible", true)
        set(value) = prefs.edit().putBoolean("ai_send_btn_visible", value).apply()

    var sendBtnColor: String
        get() = prefs.getString("ai_send_btn_color", "#5573E8") ?: "#5573E8"
        set(value) = prefs.edit().putString("ai_send_btn_color", value).apply()

    var sendBtnTextColor: String
        get() = prefs.getString("ai_send_btn_text_color", "#FFFFFF") ?: "#FFFFFF"
        set(value) = prefs.edit().putString("ai_send_btn_text_color", value).apply()

    var sendBtnText: String
        get() = prefs.getString("ai_send_btn_text", "➤") ?: "➤"
        set(value) = prefs.edit().putString("ai_send_btn_text", value).apply()

    var sendBtnTextSizeSp: Int
        get() = prefs.getInt("ai_send_btn_text_size", 18)
        set(value) = prefs.edit().putInt("ai_send_btn_text_size", value.coerceIn(9, 24)).apply()

    /** v7.19: 发送键形状 0=圆角方形 1=圆形 2=胶囊 3=菱形 4=无底板 */
    var sendBtnShape: Int
        get() = prefs.getInt("ai_send_btn_shape", 0)
        set(value) = prefs.edit().putInt("ai_send_btn_shape", value.coerceIn(0, 4)).apply()

    // ========== v7.19: 输入框下方的底部槽切换栏（slotBar） ==========
    var slotBarVisible: Boolean
        get() = prefs.getBoolean("ai_slot_bar_visible", true)
        set(value) = prefs.edit().putBoolean("ai_slot_bar_visible", value).apply()

    /** 0 = 自适应内容高度 */
    var slotBarHeightDp: Int
        get() = prefs.getInt("ai_slot_bar_height", 0)
        set(value) = prefs.edit().putInt("ai_slot_bar_height", value.coerceIn(0, 64)).apply()

    var slotBarColor: String
        get() = prefs.getString("ai_slot_bar_color", "#1E1E20") ?: "#1E1E20"
        set(value) = prefs.edit().putString("ai_slot_bar_color", value).apply()

    var slotBarAlpha: Int
        get() = prefs.getInt("ai_slot_bar_alpha", 100)
        set(value) = prefs.edit().putInt("ai_slot_bar_alpha", value.coerceIn(0, 100)).apply()

    var slotBarCornerDp: Int
        get() = prefs.getInt("ai_slot_bar_corner", 0)
        set(value) = prefs.edit().putInt("ai_slot_bar_corner", value.coerceIn(0, 24)).apply()

    var slotBarTextColor: String
        get() = prefs.getString("ai_slot_bar_text_color", "#B8B8BE") ?: "#B8B8BE"
        set(value) = prefs.edit().putString("ai_slot_bar_text_color", value).apply()

    var slotBarActiveColor: String
        get() = prefs.getString("ai_slot_bar_active_color", "#FFFFFF") ?: "#FFFFFF"
        set(value) = prefs.edit().putString("ai_slot_bar_active_color", value).apply()

    var slotBarActiveBgColor: String
        get() = prefs.getString("ai_slot_bar_active_bg", "#4A7DFF") ?: "#4A7DFF"
        set(value) = prefs.edit().putString("ai_slot_bar_active_bg", value).apply()

    var slotBarInactiveBgColor: String
        get() = prefs.getString("ai_slot_bar_inactive_bg", "#2A2A2E") ?: "#2A2A2E"
        set(value) = prefs.edit().putString("ai_slot_bar_inactive_bg", value).apply()

    var slotBarTextSizeSp: Int
        get() = prefs.getInt("ai_slot_bar_text_size", 12)
        set(value) = prefs.edit().putInt("ai_slot_bar_text_size", value.coerceIn(8, 20)).apply()

    // ========== 工作条 ==========
    var workbenchColor: String
        get() = prefs.getString("workbench_color", "#1A1A1A") ?: "#1A1A1A"
        set(value) = prefs.edit().putString("workbench_color", value).apply()

    var workbenchAlpha: Int
        get() = prefs.getInt("workbench_alpha", 100)
        set(value) = prefs.edit().putInt("workbench_alpha", value.coerceIn(0, 100)).apply()

    var workbenchCornerDp: Int
        get() = prefs.getInt("workbench_corner", 0)
        set(value) = prefs.edit().putInt("workbench_corner", value.coerceIn(0, 40)).apply()

    var workbenchLineVisible: Boolean
        get() = prefs.getBoolean("workbench_line_visible", true)
        set(value) = prefs.edit().putBoolean("workbench_line_visible", value).apply()

    var workbenchLineColor: String
        get() = prefs.getString("workbench_line_color", "#33FFFFFF") ?: "#33FFFFFF"
        set(value) = prefs.edit().putString("workbench_line_color", value).apply()

    var workbenchIconSizeDp: Int
        get() = prefs.getInt("workbench_icon_size", 28)
        set(value) = prefs.edit().putInt("workbench_icon_size", value.coerceIn(20, 48)).apply()

    var workbenchNameTextSizeSp: Int
        get() = prefs.getInt("workbench_name_text_size", 7)
        set(value) = prefs.edit().putInt("workbench_name_text_size", value.coerceIn(6, 12)).apply()

    var workbenchNameColor: String
        get() = prefs.getString("workbench_name_color", "#CCFFFFFF") ?: "#CCFFFFFF"
        set(value) = prefs.edit().putString("workbench_name_color", value).apply()

    var badgeColor: String
        get() = prefs.getString("badge_color", "#FF4488FF") ?: "#FF4488FF"
        set(value) = prefs.edit().putString("badge_color", value).apply()

    // ========== 派生颜色 ==========
    val keyboardPanel: Int get() = withAlpha(colorOf(keyboardPanelColor), keyboardPanelAlpha)

    val workbenchBackground: Int get() = withAlpha(colorOf(workbenchColor), workbenchAlpha)

    fun reset() {
        prefs.edit().clear().apply()
    }

    companion object {

        /** v7.19: 发送键可选图标（同时作为自定义文字的默认值） */
        val SEND_ICON_OPTIONS = arrayOf("➤", "➔", "➜", "↵", "↑", "⇧", "↗", "✈", "✓", "★", "⚡")

        /** v7.19: 发送键可选形状 */
        val SEND_SHAPE_OPTIONS = arrayOf("圆角方形", "圆形", "胶囊", "菱形", "无底板")

        fun colorOf(hex: String): Int = try {
            Color.parseColor(hex)
        } catch (e: Exception) {
            Color.BLACK
        }

        /** 按百分比覆盖颜色的透明度通道 */
        fun withAlpha(color: Int, percent: Int): Int =
            ColorUtils.setAlphaComponent(color, (percent.coerceIn(0, 100) * 255 / 100))

        /** 用新色替换 RGB，保留原色的透明度通道 */
        fun mergeColor(oldHex: String, newHex: String): String {
            val old = colorOf(oldHex)
            val new = colorOf(newHex)
            return String.format(
                "#%02X%02X%02X%02X",
                Color.alpha(old),
                Color.red(new),
                Color.green(new),
                Color.blue(new)
            )
        }
    }
}
