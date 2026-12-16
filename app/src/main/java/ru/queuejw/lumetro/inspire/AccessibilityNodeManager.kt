package ru.queuejw.lumetro.inspire

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.accessibilityservice.AccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class ScreenContentNode(val bound: Rect, val content: String?)

internal class AccessibilityNodeSnapshot(val info: AccessibilityNodeInfo, val parentIndex: Int?) {
    val bounds = Rect()
    var text: String? = null
    var nativeText: CharSequence? = null
    var fromDescription = false
    var readable = false

    fun intersectsSelection(selection: Rect): Boolean {
        if (!Rect.intersects(selection, bounds)) return false
        if (!fromDescription) return true
        return hasSubstantialAccessibilityOverlap(selection.left, selection.right, bounds.left, bounds.right) &&
                hasSubstantialAccessibilityOverlap(selection.top, selection.bottom, bounds.top, bounds.bottom)
    }
}

@Suppress("DEPRECATION") // Accessibility node pooling is still used before Android 13.
internal suspend fun <T> withAccessibilityNodes(
    service: AccessibilityService,
    readText: Boolean = true,
    nodeLimit: Int = Int.MAX_VALUE,
    depthLimit: Int = Int.MAX_VALUE,
    block: (List<AccessibilityNodeSnapshot>) -> T,
): T = withContext(Dispatchers.Default) {
    val snapshots = mutableListOf<AccessibilityNodeSnapshot>()
    val pending = ArrayDeque<Triple<AccessibilityNodeInfo, Int?, Int>>()
    try {
        getWindowRoots(service).asReversed().forEach { pending.addLast(Triple(it, null, 0)) }
        while (pending.isNotEmpty() && snapshots.size < nodeLimit) {
            ensureActive()
            val (node, parentIndex, depth) = pending.removeLast()
            val snapshot = AccessibilityNodeSnapshot(node, parentIndex)
            val index = snapshots.size
            snapshots.add(snapshot)
            node.getBoundsInScreen(snapshot.bounds)
            snapshot.readable = node.isVisibleToUser && !snapshot.bounds.isEmpty
            if (readText && snapshot.readable) {
                snapshot.nativeText = node.text
                val nativeText = snapshot.nativeText?.toString()
                snapshot.fromDescription = nativeText.isNullOrEmpty()
                snapshot.text = node.readAccessibleText(nativeText)
            }
            // Do not prune by container visibility or selection: Flutter virtual
            // containers can have empty bounds while their descendants are visible.
            if (depth < depthLimit) for (childIndex in node.childCount - 1 downTo 0) {
                node.getChild(childIndex)?.let { pending.addLast(Triple(it, index, depth + 1)) }
            }
        }
        block(snapshots)
    } finally {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            snapshots.forEach { it.info.recycle() }
            pending.forEach { it.first.recycle() }
        }
    }
}

/** Shared text selection: hierarchy deduplication, character clipping and reading order. */
internal fun selectScreenContent(
    snapshots: List<AccessibilityNodeSnapshot>, rect: Rect, excluded: Set<Int>,
): List<ScreenContentNode> {
    val entries = snapshots.mapIndexed { index, snapshot ->
        AccessibilityTextEntry(snapshot.parentIndex, snapshot.text, snapshot.readable && index !in excluded)
    }
    val intersecting = mutableSetOf<Int>()
    val fullyContained = mutableSetOf<Int>()
    snapshots.forEachIndexed { index, snapshot ->
        if (snapshot.text != null) {
            if (snapshot.intersectsSelection(rect)) intersecting.add(index)
            if (rect.contains(snapshot.bounds)) fullyContained.add(index)
        }
    }
    return selectedAccessibilityTextIndices(entries, intersecting, fullyContained).mapNotNull { index ->
        val snapshot = snapshots[index]
        val content = ScreenContentNode(snapshot.bounds, snapshot.text)
        if (!snapshot.fromDescription) {
            getCharacterLocations(snapshot.info, content, rect)
        } else content
    }
}

/** Exclude passwords, their descendants and ancestor summaries from extracted text. */
internal fun protectedAccessibilityNodes(nodes: List<AccessibilityNodeSnapshot>): Set<Int> {
    val excluded = mutableSetOf<Int>()
    val inPassword = BooleanArray(nodes.size)
    nodes.forEachIndexed { index, node ->
        inPassword[index] = node.info.isPassword || (node.parentIndex?.let { inPassword[it] } == true)
        if (inPassword[index]) excluded += index
        if (node.info.isPassword) {
            var ancestor = node.parentIndex
            while (ancestor != null) { excluded += ancestor; ancestor = nodes[ancestor].parentIndex }
        }
    }
    return excluded
}

/** The whole-screen counterpart to selectScreenContent, with identical text protection. */
internal fun preferredScreenTextIndices(
    nodes: List<AccessibilityNodeSnapshot>, protected: Set<Int> = protectedAccessibilityNodes(nodes),
): List<Int> {
    return preferredAccessibilityTextIndices(nodes.mapIndexed { index, node ->
        AccessibilityTextEntry(node.parentIndex, node.text, node.readable && index !in protected)
    })
}

internal fun screenContentText(nodes: List<ScreenContentNode>): String =
    joinAccessibilityTextInReadingOrder(nodes.mapNotNull { node ->
        node.content?.let { AccessibilityTextFragment(it, node.bound.top, node.bound.bottom) }
    })

@Suppress("DEPRECATION")
private fun getWindowRoots(service: AccessibilityService): List<AccessibilityNodeInfo> {
    val windows = service.windows
    return try {
        buildList {
            for (window in windows) {
                if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                window.root?.let(::add)
            }
        }
    } finally { windows.forEach { it.recycle() } }
}

private fun getCharacterLocations(
    node: AccessibilityNodeInfo,
    fallback: ScreenContentNode,
    selection: Rect,
): ScreenContentNode? {
    val text = fallback.content ?: return fallback
    val data = readAccessibilityCharacterLocations(node, text)
    if (data.textChanged) return null
    val locations = data.bounds ?: return fallback
    val selectionBounds = android.graphics.RectF(selection)
    val selectedText = selectAccessibilityCharacters(text, locations) {
        android.graphics.RectF.intersects(selectionBounds, it)
    } ?: return fallback
    return ScreenContentNode(fallback.bound, selectedText)
}

private fun AccessibilityNodeInfo.readAccessibleText(nativeText: String?): String? {
    if (!nativeText.isNullOrEmpty()) return nativeText
    val textGranularities = AccessibilityNodeInfo.MOVEMENT_GRANULARITY_CHARACTER or
            AccessibilityNodeInfo.MOVEMENT_GRANULARITY_WORD
    val supportsTextSelection = isEditable || (movementGranularities and textGranularities) != 0 ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && isTextSelectable)
    return accessibilityNodeText(
        text = nativeText,
        description = contentDescription,
        className = className,
        isClickable = isClickable,
        isLongClickable = isLongClickable,
        isCheckable = isCheckable,
        isScrollable = isScrollable,
        hasTextSelection = supportsTextSelection,
    )
}

fun Bitmap.cropByRect(rect: Rect): Bitmap? {
    // Ensure crop bounds stay within bitmap dimensions
    val safeRect = Rect(
        rect.left.coerceIn(0, width),
        rect.top.coerceIn(0, height),
        rect.right.coerceIn(0, width),
        rect.bottom.coerceIn(0, height)
    )

    // Ensure crop bounds are valid
    return if (safeRect.width() > 0 && safeRect.height() > 0) {
        try {
            val cropped = Bitmap.createBitmap(
                this, safeRect.left, safeRect.top, safeRect.width(), safeRect.height()
            )
            // A full-image crop can return its immutable input; callers own the returned bitmap.
            if (cropped === this) copy(Bitmap.Config.ARGB_8888, false) else cropped
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    } else {
        null
    }
}

fun ManagedBitmap.cropByRect(rect: Rect): ManagedBitmap? =
    acquire()?.use { handle ->
        handle.requireBitmap().cropByRect(rect)?.let(ManagedBitmap::from)
    }

/**
 * v6.1.0 通用能力·看+点增强：采集当前界面【可交互控件】的精简语义，供 AI 在 OCR
 * 文字之外"看清"哪些按钮/开关/输入框可以点，避免面对时钟滚轮/自定义控件时只看到
 * 一堆散字而空转。可点击/可勾选取带可读标签的节点；可滚动容器（多无标签）合成标签
 * 一并给出，让 AI 知道哪里能 swipe。限量去重，纯环境信息不夹带任何"该怎么做"的
 * 指令——AI 自己拿主意。
 *
 * 返回形如：
 *   【可交互控件】（可点击/可勾选/可滚动）
 *   - 闹钟 @120,340 (Button)
 *   - 确定 @640,1200 (Button)
 *   - 可滚动区域(NumberPicker) @600,900 (Scrollable)
 * 无控件返回空串。带标签控件优先占位，滚动容器用剩余名额补齐。
 */
suspend fun collectClickableHints(service: AccessibilityService, limit: Int = 24): String =
    withAccessibilityNodes(service, readText = true, nodeLimit = 600, depthLimit = 32) { nodes ->
        // v6.6.2: 分两个桶——带标签的可交互控件优先，合成标签的可滚动容器次之。
        // 旧逻辑 `label ?: continue` 把无标签的 scrollable 容器（RecyclerView/ScrollView/
        // NumberPicker/各 ROM 自定义滚轮）整批丢弃，导致 AGENT_DECIDE_PROMPT 里"参考标
        // Scrollable 的坐标"永远落空：AI 只看得见一堆可点文字，面对长列表/滚轮只能反复
        // tap_text 原地打转。分桶还能避免嵌套滚动容器吃满 limit 把真正的按钮挤出去。
        // v6.10.8: 新增第三桶 iconLines——无文字标签的【图标按钮】（发送/语音/加号等）。
        // AccessibilityTextPolicy 把 ImageView/ImageButton 的文字一律判空，这类按钮若又无
        // contentDescription（国产 App 常见，如 vivo 蓝心小V 的发送键）就对 AI 完全不可见，
        // AI 只能反复 key ENTER 或把输入法键盘字母键当发送键点（反馈包实证 16 步耗尽）。
        // 这里给它们合成中性占位标签+坐标，让 AI "看见"可点的图标，自己判断是不是发送键。
        // 精准约束：①排除输入法窗口（否则 Gboard 几十个按键刷屏）；②仅明确按钮/图片类控件；
        // ③独立小配额(4)且排在滚动容器前，不挤掉带标签的真按钮；④去重。
        val imeBounds: List<android.graphics.Rect> = runCatching {
            val region = android.graphics.Region()
            service.windows?.filter {
                it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            }?.mapNotNull { win ->
                runCatching {
                    win.getRegionInScreen(region)
                    region.bounds
                }.getOrNull()?.takeIf { !it.isEmpty }
            } ?: emptyList()
        }.getOrDefault(emptyList())
        fun inIme(r: android.graphics.Rect): Boolean =
            imeBounds.any { it.contains(r.centerX(), r.centerY()) }

        // v6.15: 预扫描输入控件几何。无文字图标若与输入框同一水平行、位于其右侧，
        // 高概率是"发送键"——国产 App 的发送图标常无 contentDescription，OCR 也读不到，
        // 这是蓝心小V 发送任务反复 key ENTER / 误点键盘字母键的根因（反馈包实证）。
        // 纯本地几何推断、零 token、不碰 system 前缀/缓存前缀字节。
        val inputBounds = ArrayList<android.graphics.Rect>()
        for (n in nodes) {
            if (!n.readable) continue
            val cls = n.info.className?.toString()?.substringAfterLast('.') ?: ""
            if (cls.contains("EditText", true) || n.info.isEditable) inputBounds.add(n.bounds)
        }
        fun inputRowRight(b: android.graphics.Rect): Boolean {
            if (inputBounds.isEmpty()) return false
            for (ib in inputBounds) {
                // 同一水平带：垂直中心差在一行高度内；且在输入框右边缘之外。
                val band = maxOf(ib.height(), b.height()).coerceAtLeast(120)
                if (kotlin.math.abs(b.centerY() - ib.centerY()) <= band &&
                        b.centerX() > ib.right - 4) return true
            }
            return false
        }

        val clickableLines = LinkedHashSet<String>()
        // v6.15: key=中心坐标去重, value=(bounds, 是否处于输入行右侧)。
        val iconItems = LinkedHashMap<String, Pair<android.graphics.Rect, Boolean>>()
        val scrollLines = LinkedHashSet<String>()
        for (n in nodes) {
            if (!n.readable) continue
            val info = n.info
            val cls = info.className?.toString()?.substringAfterLast('.') ?: "View"
            // 类名兜底：部分 ROM 的滚轮/列表不置 isScrollable 标志，靠类名补判。
            val isScroll = info.isScrollable || listOf(
                "NumberPicker", "RecyclerView", "ScrollView", "ListView",
                "ViewPager", "Wheel", "Picker"
            ).any { cls.contains(it, true) }
            val interactive = info.isClickable || info.isLongClickable || info.isCheckable ||
                    isScroll || (android.os.Build.VERSION.SDK_INT >= 30 && info.isContextClickable)
            if (!interactive) continue
            val explicitLabel = n.text?.toString()?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: info.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val kind = when {
                isScroll -> "Scrollable"
                info.isCheckable -> "Checkable"
                cls.contains("Button", true) -> "Button"
                cls.contains("EditText", true) -> "Input"
                cls.contains("Switch", true) -> "Switch"
                else -> cls
            }
            if (explicitLabel != null && explicitLabel.length <= 40) {
                if (clickableLines.size < limit) {
                    clickableLines.add("- ${explicitLabel.replace('\n', ' ')} " +
                            "@${n.bounds.centerX()},${n.bounds.centerY()} ($kind)")
                }
            } else if (isScroll) {
                // 无标签但可滚动：合成标签，让 (Scrollable) 真正进入 AI 视野。
                // 类名+中心坐标去重，避免同一区域多个嵌套容器刷屏。
                scrollLines.add("- 可滚动区域($cls) " +
                        "@${n.bounds.centerX()},${n.bounds.centerY()} (Scrollable)")
            } else if (info.isClickable && !inIme(n.bounds) &&
                    (accessibilityImageClass(info.className) || cls.contains("Button", true))) {
                // v6.15: 无文字图标按钮——记录几何 + 输入行右侧标志，稍后统一赋角色。
                val b = n.bounds
                iconItems["${b.centerX()},${b.centerY()}"] = Pair(b, inputRowRight(b))
            }
            // 其余无标签且不可交互/非图标 → 对 AI 无意义，跳过。
        }
        val result = ArrayList<String>(limit)
        result.addAll(clickableLines)
        // 输入行右侧图标按 x 降序：最靠右者通常是发送键，给出明确角色标签。
        val rowIcons = iconItems.values.filter { it.second }.sortedByDescending { it.first.centerX() }
        val sendKeyKey = rowIcons.firstOrNull()?.let { "${it.first.centerX()},${it.first.centerY()}" }
        var iconAdded = 0
        // 疑似发送键优先展示（最关键的角色），随后其它图标，配额仍为 4、排在滚动容器前。
        if (sendKeyKey != null && result.size < limit && iconAdded < 4) {
            val send = iconItems.getValue(sendKeyKey).first
            result.add("- （疑似发送键·输入行最右，发消息优先 tap 它）" +
                    "@${send.centerX()},${send.centerY()} (IconButton)")
            iconAdded++
        }
        for ((key, pair) in iconItems) {
            if (result.size >= limit || iconAdded >= 4) break
            if (key == sendKeyKey) continue
            val b = pair.first
            val tag = if (pair.second) "输入区右侧图标（发送/附件/表情等）" else "无文字图标按钮"
            result.add("- （$tag）@${b.centerX()},${b.centerY()} (IconButton)")
            iconAdded++
        }
        for (line in scrollLines) {
            if (result.size >= limit) break
            result.add(line)
        }
        if (result.isEmpty()) "" else
            buildString {
                append("【可交互控件】（可点击/可勾选/可滚动）\n")
                result.forEach { append(it).append('\n') }
            }.trim()
    }

/**
 * v6.6: 按标签精确/包含匹配找【可点击】无障碍节点，返回其屏幕坐标(x,y)。
 * 供系统闹钟 SET_ALARM 直达后自动点"完成/保存/确定"收尾——vivo 不接受 SKIP_UI
 * 静默写入，只能打开预填界面后点保存。纯本地无障碍读屏，零 token。
 * 依次按 labels 顺序匹配（前面的优先级高）；同标签取第一个可见可点击节点。
 * 找不到返回 null，调用方据此判断是否真的点到了。
 */
suspend fun findClickableNodeByLabel(
    service: AccessibilityService,
    labels: List<String>,
): Pair<Int, Int>? = withContext(Dispatchers.Default) {
    var result: Pair<Int, Int>? = null
    withAccessibilityNodes(service, readText = true, nodeLimit = 600, depthLimit = 32) { nodes ->
        outer@ for (want in labels) {
            if (want.isBlank()) continue
            for (n in nodes) {
                if (!n.readable) continue
                val info = n.info
                val clickable = info.isClickable || info.isLongClickable || info.isCheckable
                if (!clickable) continue
                val label = (n.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                    ?: info.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() })
                    ?: continue
                if (label.length > 12) continue
                if (label == want || label.contains(want)) {
                    result = Pair(n.bounds.centerX(), n.bounds.centerY())
                    break@outer
                }
            }
        }
    }
    result
}
