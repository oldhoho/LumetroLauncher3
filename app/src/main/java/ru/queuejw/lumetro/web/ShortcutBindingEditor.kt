package ru.queuejw.lumetro.web

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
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
 * v4.5: 快捷编辑器——从九键长按迁移而来的快捷设置能力，现由本地搜索「快捷」栏承载。
 * 纯 Kotlin 自包含（Dialog + View），读写共用 KeyboardKeyBindings 单例，执行仍由
 * AppListPanel.executeBindingForShortcut 负责。零 token、不碰 Web/后端红线。
 */
class ShortcutBindingEditor(private val context: Context) {

    private val kb = KeyboardKeyBindings.getInstance(context)
    private val rows = arrayOfNulls<TextView>(10)

    private data class AppItem(val label: String, val pkg: String) {
        override fun toString(): String = "$label  ($pkg)"
    }

    /** 打开主界面：0-9 槽位列表，点击任意键配置。onChanged 在每次写操作后回调以刷新快捷栏。 */
    fun show(onChanged: Runnable) {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
        }
        root.addView(TextView(context).apply {
            text = "快捷设置 · 点击数字键配置"
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 6)
        })
        root.addView(TextView(context).apply {
            text = "设置后在本地搜索「快捷」栏点击触发；九键不再显示快捷"
            textSize = 12f
            setTextColor(Color.parseColor("#9A9AA2"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 10)
        })

        // v5.1: 新增无限自由快捷入口（不占数字键）
        root.addView(TextView(context).apply {
            text = "＋ 新增快捷（不限数量）"
            textSize = 15f
            setTextColor(Color.parseColor("#4A7DFF"))
            gravity = Gravity.CENTER
            setPadding(20, 16, 20, 16)
            setBackgroundColor(Color.parseColor("#26304A"))
            setOnClickListener { showFreeTypeMenu(null, onChanged) }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 10 }
        })

        root.addView(TextView(context).apply {
            text = "— 固定数字键 0-9 —"
            textSize = 12f
            setTextColor(Color.parseColor("#9A9AA2"))
            gravity = Gravity.CENTER
            setPadding(0, 2, 0, 6)
        })
        for (d in 0..9) {
            val tv = TextView(context).apply {
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(20, 18, 20, 18)
                setBackgroundColor(Color.parseColor("#1E1E20"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 6 }
            }
            rows[d] = tv
            val digit = d.toString()
            tv.setOnClickListener { showTypeMenu(digit, onChanged) }
            root.addView(tv)
            refreshRow(d)
        }

        // v5.1: 自由快捷列表（无限）
        val free = kb.listFree()
        if (free.isNotEmpty()) {
            root.addView(TextView(context).apply {
                text = "— 自由快捷（${free.size}）· 点击编辑 —"
                textSize = 12f
                setTextColor(Color.parseColor("#9A9AA2"))
                gravity = Gravity.CENTER
                setPadding(0, 12, 0, 6)
            })
            for (b in free) {
                val tv = TextView(context).apply {
                    val nm = if (b.label.isEmpty()) b.type.name else b.label
                    text = "⚡ $nm  ·  ${b.type.name}"
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setPadding(20, 16, 20, 16)
                    setBackgroundColor(Color.parseColor("#1E1E20"))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = 6 }
                    setOnClickListener { showFreeTypeMenu(b, onChanged) }
                }
                root.addView(tv)
            }
        }

        AlertDialog.Builder(context)
            .setTitle("本地搜索 · 快捷")
            .setView(root)
            .setPositiveButton("完成", null)
            .show()
    }

    /** v5.1: 自由快捷类型菜单——id 为 null 表示新增，否则编辑已有自由快捷。 */
    private fun showFreeTypeMenu(existing: KeyboardKeyBindings.Binding?, onChanged: Runnable) {
        val items = mutableListOf("📱 绑定应用", "⚡ 绑定快捷方式", "🛠 内置动作（取字/Pin池）", "✏ 自定义 Intent")
        if (existing != null) items.add("❌ 删除此快捷")
        AlertDialog.Builder(context)
            .setTitle(if (existing == null) "新增快捷" else "编辑快捷：${existing.label}")
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> pickApp(null, onChanged, true)
                    1 -> inputShortcut(null, onChanged, true)
                    2 -> pickBuiltin(null, onChanged, true)
                    3 -> inputCustom(null, onChanged, true)
                    4 -> {
                        if (existing != null) {
                            kb.removeFree(existing.id)
                            Toast.makeText(context, "已删除快捷", Toast.LENGTH_SHORT).show()
                            onChanged.run()
                        }
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun refreshRow(d: Int) {
        val b = kb.getBinding(d.toString())
        val typeLabel = when (b.type) {
            KeyboardKeyBindings.BindingType.APP -> "应用"
            KeyboardKeyBindings.BindingType.SHORTCUT -> "快捷方式"
            KeyboardKeyBindings.BindingType.CUSTOM -> "自定义"
            KeyboardKeyBindings.BindingType.AI_TASK -> "AI任务"
            KeyboardKeyBindings.BindingType.BUILTIN -> "内置动作"
            else -> "未设置"
        }
        rows[d]?.text = if (b.type == KeyboardKeyBindings.BindingType.NONE) {
            "$d  →  未设置"
        } else {
            val name = if (b.label.isEmpty()) typeLabel else b.label
            "$d  →  $name  [$typeLabel]"
        }
    }

    private fun showTypeMenu(digit: String, onChanged: Runnable) {
        val items = arrayOf("📱 绑定应用", "⚡ 绑定快捷方式", "🛠 内置动作（取字/Pin池）", "✏ 自定义 Intent", "❌ 清除绑定")
        AlertDialog.Builder(context)
            .setTitle("设置 $digit 键快捷")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> pickApp(digit, onChanged)
                    1 -> inputShortcut(digit, onChanged)
                    2 -> pickBuiltin(digit, onChanged)
                    3 -> inputCustom(digit, onChanged)
                    4 -> clearBinding(digit, onChanged)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun queryApps(): List<AppItem> {
        // v6.0: 列全部已安装应用（含被冻结/无启动器图标的应用），不再用 LAUNCHER 过滤。
        // getInstalledPackages 返回系统中所有包；冻结只是组件禁用状态，包仍在列表里。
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

    private fun pickApp(digit: String?, onChanged: Runnable, free: Boolean = false) {
        val apps = queryApps()
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 8, 16, 8)
        }
        val search = EditText(context).apply { hint = "搜索应用名 / 包名" }
        val lv = ListView(context)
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
        container.addView(search)
        container.addView(lv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        val dialog = AlertDialog.Builder(context)
            .setTitle(if (free) "新增应用快捷" else "绑定应用到 $digit 键")
            .setView(container)
            .setNegativeButton("取消", null)
            .create()
        lv.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ ->
            val app = adapter.getItem(pos) ?: return@OnItemClickListener
            val binding = KeyboardKeyBindings.Binding(
                type = KeyboardKeyBindings.BindingType.APP,
                value = app.pkg,
                label = app.label
            )
            if (free) kb.addFree(binding)
            else digit?.let { kb.setBinding(it, binding) }
            Toast.makeText(context, "已添加：${app.label}", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
            if (!free && digit != null) refreshRow(digit[0] - '0')
            onChanged.run()
        }
        dialog.show()
    }

    private fun pickBuiltin(digit: String?, onChanged: Runnable, free: Boolean = false) {
        val items = arrayOf("屏幕取字", "剪贴板取字", "📌 Pin 池")
        val vals = arrayOf(
            KeyboardKeyBindings.BuiltinAction.SCREEN_CONTENT,
            KeyboardKeyBindings.BuiltinAction.CLIPBOARD_CONTENT,
            KeyboardKeyBindings.BuiltinAction.PIN_POOL
        )
        AlertDialog.Builder(context)
            .setTitle(if (free) "新增内置动作" else "内置动作 → $digit 键")
            .setItems(items) { _, which ->
                val binding = KeyboardKeyBindings.Binding(
                    type = KeyboardKeyBindings.BindingType.BUILTIN,
                    value = vals[which],
                    label = items[which]
                )
                if (free) kb.addFree(binding) else digit?.let { kb.setBinding(it, binding) }
                Toast.makeText(context, "已添加：${items[which]}", Toast.LENGTH_SHORT).show()
                if (!free && digit != null) refreshRow(digit[0] - '0')
                onChanged.run()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun inputShortcut(digit: String?, onChanged: Runnable, free: Boolean = false) {
        val action = EditText(context).apply { hint = "Intent action（如 android.intent.action.CAMERA_BUTTON）" }
        val extra = EditText(context).apply { hint = "附加：http 链接 或 category（可留空）" }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 12, 24, 8)
            addView(action)
            addView(extra)
        }
        AlertDialog.Builder(context)
            .setTitle(if (free) "新增快捷方式" else "快捷方式 → $digit 键")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val a = action.text.toString().trim()
                if (a.isEmpty()) {
                    Toast.makeText(context, "action 不能为空", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val e = extra.text.toString().trim()
                val binding = KeyboardKeyBindings.Binding(
                    type = KeyboardKeyBindings.BindingType.SHORTCUT,
                    value = if (e.isEmpty()) a else "$a|$e",
                    label = "快捷:$a"
                )
                if (free) kb.addFree(binding) else digit?.let { kb.setBinding(it, binding) }
                Toast.makeText(context, "已添加快捷方式", Toast.LENGTH_SHORT).show()
                if (!free && digit != null) refreshRow(digit[0] - '0')
                onChanged.run()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun inputCustom(digit: String?, onChanged: Runnable, free: Boolean = false) {
        val action = EditText(context).apply { hint = "action" }
        val data = EditText(context).apply { hint = "data（URI，可留空）" }
        val pkg = EditText(context).apply { hint = "package（可留空）" }
        val cat = EditText(context).apply { hint = "category（可留空）" }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 12, 24, 8)
            addView(action); addView(data); addView(pkg); addView(cat)
        }
        AlertDialog.Builder(context)
            .setTitle(if (free) "新增自定义 Intent" else "自定义 Intent → $digit 键")
            .setView(box)
            .setPositiveButton("保存") { _, _ ->
                val custom = KeyboardKeyBindings.CustomIntent(
                    action = action.text.toString().trim(),
                    data = data.text.toString().trim(),
                    packageName = pkg.text.toString().trim(),
                    category = cat.text.toString().trim()
                )
                if (custom.action.isEmpty() && custom.data.isEmpty() && custom.packageName.isEmpty()) {
                    Toast.makeText(context, "action/data/package 至少填一项", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val binding = KeyboardKeyBindings.Binding(
                    type = KeyboardKeyBindings.BindingType.CUSTOM,
                    value = custom.toJson(),
                    label = "自定义:${custom.action.ifEmpty { custom.packageName }}"
                )
                if (free) kb.addFree(binding) else digit?.let { kb.setBinding(it, binding) }
                Toast.makeText(context, "已添加自定义 Intent", Toast.LENGTH_SHORT).show()
                if (!free && digit != null) refreshRow(digit[0] - '0')
                onChanged.run()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun clearBinding(digit: String, onChanged: Runnable) {
        kb.clearBinding(digit)
        Toast.makeText(context, "$digit 键绑定已清除", Toast.LENGTH_SHORT).show()
        refreshRow(digit[0] - '0')
        onChanged.run()
    }
}
