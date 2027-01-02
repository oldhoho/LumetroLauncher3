package ru.queuejw.lumetro.web

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import ru.queuejw.lumetro.components.core.sidebar.KeyboardKeyBindings

/**
 * v7.18: 快捷栏「新增」页面——快捷键增删改统一管理。
 *  - 点按 / 长按双快捷（对齐老版九键）：每个键位可分别配置点按绑定与长按绑定。
 *  - 原键帽长按编辑菜单（重命名/编辑/删除/微调）全部迁移到本页的次级列表里。
 *  - 纯 Kotlin 自包含（Dialog + View），读写共用 KeyboardKeyBindings 单例，
 *    执行由 AppListPanel.executeBindingForShortcut 负责。零 token、不碰后端红线。
 */
class ShortcutBindingEditor(private val context: Context) {

    /** v7.20: 所有弹窗挂到 AI 浮层窗口 token 上（1003 attached dialog），
     *  既保证 z-order 高于 2038 浮层，又共享 IME token——点输入法不会让弹窗消失。 */
    private inner class MenuAlphaBuilder(ctx: Context) : AlertDialog.Builder(ctx) {
        override fun create(): AlertDialog {
            val d = super.create()
            d.setCanceledOnTouchOutside(false)
            WebConsoleActivity.prepareInputDialog(d)
            return d
        }

        override fun show(): AlertDialog {
            val d = create()
            d.show()
            WebConsoleActivity.applyMenuAlphaToDialog(d)
            return d
        }
    }

    /** 父 Dialog 点击列表项后自动 dismiss 是异步的；延迟一拍再弹二级弹窗。 */
    private fun afterParentDismiss(action: () -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(action, 90L)
    }

    private val kb = KeyboardKeyBindings.getInstance(context)

    private data class AppItem(val label: String, val pkg: String) {
        override fun toString(): String = "$label  ($pkg)"
    }

    /** 绑定目标：数字键 0-9 或自由快捷 id，点按 / 长按二选一。 */
    private data class Target(
        val digit: String? = null,
        val freeId: String? = null,
        val longPress: Boolean = false,
        val display: String = ""
    ) {
        val isFree: Boolean get() = freeId != null
    }

    private fun getBinding(t: Target): KeyboardKeyBindings.Binding {
        if (t.isFree) {
            val b = kb.listFree().firstOrNull { it.id == t.freeId }
            return if (t.longPress) b?.longBinding ?: KeyboardKeyBindings.Binding(KeyboardKeyBindings.BindingType.NONE, "", "")
            else b ?: KeyboardKeyBindings.Binding(KeyboardKeyBindings.BindingType.NONE, "", "")
        }
        val d = t.digit ?: return KeyboardKeyBindings.Binding(KeyboardKeyBindings.BindingType.NONE, "", "")
        return kb.getBinding(d, t.longPress)
    }

    private fun setBinding(t: Target, binding: KeyboardKeyBindings.Binding) {
        if (t.isFree) {
            val id = t.freeId ?: return
            if (t.longPress) {
                kb.setFreeLongBinding(id, binding)
            } else {
                val cur = kb.listFree().firstOrNull { it.id == id }
                    ?: KeyboardKeyBindings.Binding(KeyboardKeyBindings.BindingType.NONE, "", "", id)
                kb.updateFree(id, cur.copy(type = binding.type, value = binding.value, label = binding.label))
            }
        } else {
            val d = t.digit ?: return
            kb.setBinding(d, binding, t.longPress)
        }
    }

    private fun clearBinding(t: Target) {
        if (t.isFree) setBinding(t, KeyboardKeyBindings.Binding(KeyboardKeyBindings.BindingType.NONE, "", ""))
        else t.digit?.let { kb.clearBinding(it, t.longPress) }
    }

    private fun renameBinding(t: Target, newTitle: String) {
        if (t.isFree) {
            val id = t.freeId ?: return
            val cur = kb.listFree().firstOrNull { it.id == id } ?: return
            kb.updateFree(id, cur.copy(label = newTitle))
        } else {
            val d = t.digit ?: return
            val cur = kb.getBinding(d, false)
            kb.setBinding(d, cur.copy(label = newTitle), false)
        }
    }

    private fun bindingSummary(t: Target): String {
        val b = getBinding(t)
        return if (b.type == KeyboardKeyBindings.BindingType.NONE) "未设置"
        else (b.label.ifEmpty { b.type.name }) + " [${b.type.name}]"
    }

    /** v7.20: 移除 0-9 键位设置项，只保留「新增快捷」与自由快捷条目；
     *  界面固定在屏幕上部且高度受限，键盘弹出时不被遮挡、也不遮挡键盘。 */
    fun show(onChanged: Runnable) {
        val dm = context.resources.displayMetrics
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 10, 20, 10)
        }
        root.addView(TextView(context).apply {
            text = "每个快捷支持点按 / 长按双绑定；重命名与删除在此管理"
            textSize = 12f
            setTextColor(Color.parseColor("#9A9AA2"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 8)
        })

        // 新增无限自由快捷入口（不占数字键，键位数不受限制）
        root.addView(TextView(context).apply {
            text = "＋ 新增快捷（不限数量）"
            textSize = 15f
            setTextColor(Color.parseColor("#4A7DFF"))
            gravity = Gravity.CENTER
            setPadding(20, 12, 20, 12)
            setBackgroundColor(Color.parseColor("#26304A"))
            setOnClickListener { showEntryMenu(Target(display = "新快捷"), onChanged, newEntry = true) }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 8 }
        })

        val free = kb.listFree()
        if (free.isNotEmpty()) {
            root.addView(TextView(context).apply {
                text = "— 自由快捷（${free.size}）· 点按管理 —"
                textSize = 12f
                setTextColor(Color.parseColor("#9A9AA2"))
                gravity = Gravity.CENTER
                setPadding(0, 6, 0, 4)
            })
            for (b in free) {
                val nm = if (b.label.isEmpty()) b.type.name else b.label
                val lng = b.longBinding?.let { " · 长按:${it.label.ifEmpty { it.type.name }}" } ?: ""
                root.addView(TextView(context).apply {
                    text = "⚡ $nm$lng"
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setPadding(20, 12, 20, 12)
                    setBackgroundColor(Color.parseColor("#1E1E20"))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 5 }
                    setOnClickListener {
                        showEntryMenu(Target(freeId = b.id, display = nm), onChanged)
                    }
                })
            }
        }

        val scroll = android.widget.ScrollView(context).apply {
            addView(root)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (dm.heightPixels * 0.30f).toInt()
            )
        }
        MenuAlphaBuilder(context)
            .setTitle("快捷栏 · 新增与管理")
            .setView(scroll)
            .setPositiveButton("完成", null)
            .show().apply {
                window?.let { w ->
                    w.setLayout(
                        (dm.widthPixels * 0.94f).toInt(),
                        (dm.heightPixels * 0.36f).toInt()
                    )
                    w.attributes = w.attributes.apply {
                        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                        y = (dm.heightPixels * 0.05f).toInt()
                        softInputMode = android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                    }
                }
            }
    }

    /**
     * v7.18: 次级列表——原键帽长按编辑菜单全部迁至此处。
     * newEntry=true 时直接展示绑定类型菜单（新增自由快捷）；否则展示该键位管理列表。
     */
    private fun showEntryMenu(target: Target, onChanged: Runnable, newEntry: Boolean = false) {
        if (newEntry) {
            afterParentDismiss { showBindingTypeMenu(target, onChanged, addNewFree = true) }
            return
        }
        val clickSum = bindingSummary(target.copy(longPress = false))
        val longSum = bindingSummary(target.copy(longPress = true))
        val items = mutableListOf(
            "点按绑定：$clickSum",
            "长按绑定：$longSum",
            "重命名"
        )
        if (target.isFree) items.add("删除此快捷")
        else {
            items.add("清除点按绑定")
            items.add("清除长按绑定")
        }
        MenuAlphaBuilder(context)
            .setTitle(target.display)
            .setItems(items.toTypedArray()) { _, which ->
                afterParentDismiss {
                    when (which) {
                        0 -> showBindingTypeMenu(target.copy(longPress = false), onChanged)
                        1 -> showBindingTypeMenu(target.copy(longPress = true), onChanged)
                        2 -> showRenameDialog(target, onChanged)
                        3 -> if (target.isFree) {
                            kb.removeFree(target.freeId ?: return@afterParentDismiss)
                            ru.queuejw.lumetro.utils.FloatToast.show(context, "已删除快捷", Toast.LENGTH_SHORT)
                            onChanged.run()
                        } else {
                            kb.clearBinding(target.digit ?: return@afterParentDismiss, false)
                            onChanged.run()
                        }
                        4 -> {
                            kb.clearBinding(target.digit ?: return@afterParentDismiss, true)
                            onChanged.run()
                        }
                    }
                }
            }
            .setNegativeButton("返回", null)
            .show()
    }

    private fun showRenameDialog(target: Target, onChanged: Runnable) {
        val cur = if (target.longPress) "" else getBinding(target.copy(longPress = false)).label
        val et = EditText(context).apply {
            hint = "显示名称"
            setText(cur)
            setSelection(text.length)
            setTextColor(Color.WHITE)
            setSingleLine(true)
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 12, 24, 8)
            addView(et)
        }
        MenuAlphaBuilder(context)
            .setTitle("重命名：${target.display}")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val v = et.text.toString().trim()
                if (v.isEmpty()) {
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "名称不能为空", Toast.LENGTH_SHORT)
                    return@setPositiveButton
                }
                renameBinding(target, v)
                ru.queuejw.lumetro.utils.FloatToast.show(context, "已重命名：$v", Toast.LENGTH_SHORT)
                onChanged.run()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 绑定类型菜单：新增自由快捷时 addNewFree=true，选定类型后先创建自由条目再写入对应 slot。 */
    private fun showBindingTypeMenu(target: Target, onChanged: Runnable, addNewFree: Boolean = false) {
        val slotName = if (target.longPress) "长按" else "点按"
        val items = arrayOf("📱 绑定应用", "⚡ 绑定快捷方式（老版九键预设）", "🛠 九键长按动作", "✏ 自定义 Intent", "❌ 清除绑定")
        MenuAlphaBuilder(context)
            .setTitle("${slotName}绑定 → ${target.display}")
            .setItems(items) { _, which ->
                afterParentDismiss {
                    val cb: (KeyboardKeyBindings.Binding) -> Unit = { b ->
                        if (addNewFree) {
                            val id = kb.addFree(if (target.longPress)
                                KeyboardKeyBindings.Binding(KeyboardKeyBindings.BindingType.NONE, "", "", longBinding = b)
                            else b)
                            if (target.longPress) kb.setFreeLongBinding(id, b)
                            ru.queuejw.lumetro.utils.FloatToast.show(context, "已新增快捷（长按：$slotName）", Toast.LENGTH_SHORT)
                        } else {
                            setBinding(target, b)
                            ru.queuejw.lumetro.utils.FloatToast.show(context, "$slotName 已设置：${b.label.ifEmpty { b.type.name }}", Toast.LENGTH_SHORT)
                        }
                        onChanged.run()
                    }
                    when (which) {
                        0 -> pickApp(target, onChanged, cb)
                        1 -> inputShortcut(cb)
                        2 -> pickBuiltin(cb)
                        3 -> inputCustom(cb)
                        4 -> {
                            if (addNewFree) return@afterParentDismiss
                            clearBinding(target)
                            ru.queuejw.lumetro.utils.FloatToast.show(context, "$slotName 绑定已清除", Toast.LENGTH_SHORT)
                            onChanged.run()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun queryApps(): List<AppItem> {
        return try {
            val pm = context.packageManager
            val self = context.packageName
            pm.getInstalledPackages(0).mapNotNull { pi ->
                val pkg = pi.packageName ?: return@mapNotNull null
                if (pkg == self) return@mapNotNull null
                val label = try { pi.applicationInfo?.loadLabel(pm)?.toString() } catch (e: Throwable) { null }
                    ?: pkg.substringAfterLast('.')
                if (label.isBlank()) return@mapNotNull null
                val frozen = ru.queuejw.lumetro.components.freeze.FreezeManager.isActuallyFrozen(context, pkg)
                AppItem(if (frozen) "$label ❄" else label, pkg)
            }.distinctBy { it.pkg }.sortedBy { it.label }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun pickApp(target: Target, onChanged: Runnable, onPick: (KeyboardKeyBindings.Binding) -> Unit) {
        val apps = queryApps()
        val dm = context.resources.displayMetrics
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 8, 16, 8)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (dm.heightPixels * 0.7f).toInt()
            )
        }
        val search = EditText(context).apply { hint = "搜索应用名 / 包名"; setTextColor(Color.WHITE) }
        val lv = ListView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (dm.heightPixels * 0.55f).toInt()
            )
        }
        val adapter = object : ArrayAdapter<AppItem>(context, android.R.layout.simple_list_item_1, ArrayList(apps)) {
            override fun getView(position: Int, convertView: android.view.View?, parent: ViewGroup): android.view.View {
                val v = super.getView(position, convertView, parent)
                if (v is TextView) v.setTextColor(Color.WHITE)
                return v
            }
        }
        lv.adapter = adapter
        search.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = (s?.toString() ?: "").trim().lowercase()
                adapter.clear()
                apps.filter { it.label.lowercase().contains(q) || it.pkg.lowercase().contains(q) }
                    .forEach { adapter.add(it) }
                adapter.notifyDataSetChanged()
            }
        })
        container.addView(search, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        container.addView(lv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, (dm.heightPixels * 0.55f).toInt()
        ))
        val dialog = MenuAlphaBuilder(context)
            .setTitle("绑定应用 → ${target.display}")
            .setView(container)
            .setNegativeButton("取消", null)
            .create()
        dialog.window?.setLayout(
            (dm.widthPixels * 0.94f).toInt(),
            (dm.heightPixels * 0.82f).toInt()
        )
        lv.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ ->
            val app = adapter.getItem(pos) ?: return@OnItemClickListener
            onPick(KeyboardKeyBindings.Binding(
                type = KeyboardKeyBindings.BindingType.APP,
                value = app.pkg,
                label = app.label
            ))
            dialog.dismiss()
        }
        dialog.show()
    }

    private fun pickBuiltin(onPick: (KeyboardKeyBindings.Binding) -> Unit) {
        val B = KeyboardKeyBindings.BuiltinAction
        val items = arrayOf(
            "❄ 已冻结列表（「已冻结」键短按）",
            "✓ 未冻结列表（「未冻结」键短按）",
            "📋 全部列表（「全部」键短按）",
            "⚡ 一键冻结（「已冻结」键长按）",
            "🌙 省电图层（「控制/省电」键长按）",
            "🔒 隐藏并锁定（「隐藏/锁定」键长按）",
            "屏幕取字",
            "剪贴板取字",
            "📌 Pin 池",
            "🚗 驾驶模式开关"
        )
        val vals = arrayOf(
            B.FROZEN_LIST, B.UNFROZEN_LIST, B.ALL_LIST,
            B.ONE_KEY_FREEZE, B.POWER_SAVE, B.LOCK_MODE,
            B.SCREEN_CONTENT, B.CLIPBOARD_CONTENT, B.PIN_POOL,
            B.DRIVE_MODE
        )
        MenuAlphaBuilder(context)
            .setTitle("九键长按动作")
            .setItems(items) { _, which ->
                onPick(KeyboardKeyBindings.Binding(
                    type = KeyboardKeyBindings.BindingType.BUILTIN,
                    value = vals[which],
                    label = items[which]
                ))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun inputShortcut(onPick: (KeyboardKeyBindings.Binding) -> Unit) {
        val items = arrayOf(
            "🌐 打开浏览器", "📷 打开相机", "📞 打开拨号", "💬 打开短信",
            "⚙️ 打开设置", "📶 打开 WiFi 设置", "🔵 打开蓝牙设置",
            "🔋 打开电池设置（节能）", "📱 打开应用设置", "🎵 打开音乐"
        )
        val values = arrayOf(
            "android.intent.action.VIEW|https://www.google.com",
            "android.media.action.IMAGE_CAPTURE",
            "android.intent.action.DIAL",
            "android.intent.action.MAIN|android.intent.category.APP_MESSAGING",
            "android.settings.SETTINGS",
            "android.settings.WIFI_SETTINGS",
            "android.settings.BLUETOOTH_SETTINGS",
            "android.settings.BATTERY_SAVER_SETTINGS",
            "android.settings.APPLICATION_SETTINGS",
            "android.intent.action.MUSIC_PLAYER"
        )
        val labels = arrayOf(
            "打开浏览器", "打开相机", "打开拨号", "打开短信",
            "打开设置", "WiFi设置", "蓝牙设置", "电池设置", "应用设置", "打开音乐"
        )
        MenuAlphaBuilder(context)
            .setTitle("选择快捷方式绑定")
            .setItems(items) { _, which ->
                onPick(KeyboardKeyBindings.Binding(
                    type = KeyboardKeyBindings.BindingType.SHORTCUT,
                    value = values[which],
                    label = labels[which]
                ))
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun inputCustom(onPick: (KeyboardKeyBindings.Binding) -> Unit) {
        val action = EditText(context).apply { hint = "action"; setTextColor(Color.WHITE) }
        val data = EditText(context).apply { hint = "data（URI，可留空）"; setTextColor(Color.WHITE) }
        val pkg = EditText(context).apply { hint = "package（可留空）"; setTextColor(Color.WHITE) }
        val cat = EditText(context).apply { hint = "category（可留空）"; setTextColor(Color.WHITE) }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 12, 24, 8)
            addView(action); addView(data); addView(pkg); addView(cat)
        }
        MenuAlphaBuilder(context)
            .setTitle("新增自定义 Intent")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val custom = KeyboardKeyBindings.CustomIntent(
                    action = action.text.toString().trim(),
                    data = data.text.toString().trim(),
                    packageName = pkg.text.toString().trim(),
                    category = cat.text.toString().trim()
                )
                if (custom.action.isEmpty() && custom.data.isEmpty() && custom.packageName.isEmpty()) {
                    ru.queuejw.lumetro.utils.FloatToast.show(context, "action/data/package 至少填一项", Toast.LENGTH_SHORT)
                    return@setPositiveButton
                }
                onPick(KeyboardKeyBindings.Binding(
                    type = KeyboardKeyBindings.BindingType.CUSTOM,
                    value = custom.toJson(),
                    label = "自定义:${custom.action.ifEmpty { custom.packageName }}"
                ))
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
