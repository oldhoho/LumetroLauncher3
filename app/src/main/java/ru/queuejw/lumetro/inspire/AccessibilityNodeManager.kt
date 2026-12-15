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
        val clickableLines = LinkedHashSet<String>()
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
            }
            // 无标签且不可滚动 → 对 AI 无意义，跳过。
        }
        val result = ArrayList<String>(limit)
        result.addAll(clickableLines)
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
