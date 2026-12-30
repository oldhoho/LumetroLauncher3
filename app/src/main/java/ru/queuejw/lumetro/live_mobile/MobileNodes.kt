package ru.queuejw.lumetro.live_mobile

import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo as Node
import org.json.JSONArray
import org.json.JSONObject

internal enum class NodeOutcome { ACCEPTED, REJECTED, TEXT_APPLIED }

internal class MobileNodes {
    private val nodes = mutableMapOf<String, Node>()
    private val tapTargets = mutableMapOf<Node, Node>()
    private var next = 0L
    private var batchNodes: Map<String, Node> = emptyMap()

    fun beginBatch() {
        // Keep the original Android handles, never match a replacement by label or position.
        batchNodes = nodes.toMap()
    }

    fun clear() {
        batchNodes = emptyMap()
        clearObservation()
    }

    fun clearObservation() {
        nodes.clear()
        tapTargets.clear()
    }

    private fun Node.bounds() = Rect().also { getBoundsInScreen(it) }

    fun snapshot(root: Node, pkg: String, frame: GestureFrame? = null): JSONObject {
        clearObservation()
        val list = JSONArray()
        var remaining = 240
        fun visit(node: Node, depth: Int, parentTap: Node?) {
            var tap = parentTap
            remaining--
            if (android.os.Build.VERSION.SDK_INT < 33 && !node.refresh()) return
            if (node.packageName != pkg || node.isPassword) return
            if (node.isVisibleToUser) {
                val id = (++next).toString()
                nodes[id] = node
                val actions = JSONArray()
                if (node.isEnabled) {
                    for (action in node.actionList) when (action.id) {
                        Node.ACTION_CLICK -> {
                            actions.put("tap")
                            tap = node
                        }
                        Node.ACTION_SCROLL_FORWARD -> actions.put("forward")
                        Node.ACTION_SCROLL_BACKWARD -> actions.put("backward")
                        Node.ACTION_SET_TEXT -> if (node.isEditable) actions.put("type")
                    }
                }
                if (tap != null && tap !== node) tapTargets[node] = tap
                val item = JSONObject().put("id", id).put("class", node.className?.toString()?.take(64))
                    .put("text", node.text?.toString()?.take(128))
                    .put("description", node.contentDescription?.toString()?.take(128))
                    .put("actions", actions)
                val bounds = node.bounds()
                if (frame == null) item.put("bounds", bounds.flattenToString())
                else {
                    if (bounds.intersect(frame.bounds)) {
                        item.put("x", frame.pixelX(bounds.centerX()))
                        item.put("y", frame.pixelY(bounds.centerY()))
                    }
                    if (node.isFocused) item.put("focused", true)
                    if (node.isSelected) item.put("selected", true)
                    if (node.isCheckable) item.put("checked", node.isChecked)
                }
                list.put(item)
            }
            if (depth < 24) for (index in 0 until node.childCount) {
                if (remaining <= 0 || nodes.size >= 80) break
                node.getChild(index)?.let { visit(it, depth + 1, tap) }
            }
        }
        visit(root, 0, null)
        return JSONObject().put("package", pkg).put("nodes", list)
    }

    fun label(args: JSONObject) = args.optString("node").takeIf {
        args.optBoolean("batch") && it.isNotBlank() && !it.all(Char::isDigit)
    }

    private fun Node.matches(reference: String) =
        text?.toString() == reference || contentDescription?.toString() == reference

    fun missingLabel(args: JSONObject): Boolean {
        val reference = label(args) ?: return false
        return nodes.values.none { it.matches(reference) }
    }

    fun perform(root: Node, method: String, args: JSONObject): NodeOutcome? {
        val action = when (method) {
            "tap" -> Node.ACTION_CLICK
            "type" -> Node.ACTION_SET_TEXT
            "swipe" -> when (args.optString("direction")) {
                "forward" -> Node.ACTION_SCROLL_FORWARD
                "backward" -> Node.ACTION_SCROLL_BACKWARD
                else -> return null
            }
            else -> return null
        }
        val reference = args.optString("node")
        val byLabel = label(args) != null
        fun actionable(node: Node) = node.isEnabled && node.actionList.any { it.id == action }
        // Some rows expose the visible label on a child of the clickable node.
        val focused = args.optBoolean("batch") && method == "type" && !args.has("node")
        val continuing = args.has("continuation") && !byLabel && !focused
        val source = if (focused) root.findFocus(Node.FOCUS_INPUT) else if (byLabel) nodes.values.singleOrNull {
            it.matches(reference) && (actionable(it) || (action == Node.ACTION_CLICK && it in tapTargets))
        } else if (continuing) batchNodes[reference] else nodes[reference]
        val target = if (source != null && byLabel && action == Node.ACTION_CLICK) tapTargets[source] ?: source else source
        clearObservation()
        if (source == null || target == null || root.windowId != target.windowId) return null
        val text = if (method == "type") args.optString("text").also {
            if (it.length > 120 || it.any { c -> c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt() }) return null
        } else null
        val label = target.text?.toString()
        val description = target.contentDescription?.toString()
        val hint = target.hintText?.toString()
        val viewId = target.viewIdResourceName
        val className = target.className?.toString()
        val pkg = root.packageName
        val uniqueId = if (android.os.Build.VERSION.SDK_INT >= 33) target.uniqueId else null
        // A keyboard can move a control. Only accept that move for an identifiable
        // original node in the same batch.
        val canMove = continuing && (uniqueId != null || viewId != null ||
            !label.isNullOrBlank() || !description.isNullOrBlank() || !hint.isNullOrBlank())
        fun valid(bounds: Rect?) = (source === target || (source.refresh() && source.isVisibleToUser && !source.isPassword &&
            source.windowId == target.windowId && source.packageName == pkg && source.matches(reference))) &&
            target.refresh() && (!focused || target.isFocused) && target.isVisibleToUser && !target.isPassword &&
            target.isEnabled && target.packageName == pkg && target.windowId == root.windowId &&
            (bounds == null || target.bounds() == bounds) &&
            (android.os.Build.VERSION.SDK_INT < 33 || target.uniqueId == uniqueId) &&
            target.text?.toString() == label && target.contentDescription?.toString() == description &&
            target.hintText?.toString() == hint && target.viewIdResourceName == viewId && target.className?.toString() == className &&
            (text == null || target.isEditable) && target.actionList.any { it.id == action }
        if (!valid(if (canMove) null else target.bounds())) return null
        val accepted = target.performAction(action, text?.let {
            Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, it) }
        })
        if (!accepted) return NodeOutcome.REJECTED
        // Some editors publish the new value synchronously without a text-change event.
        if (args.optBoolean("batch") && text != null && target.refresh() && target.isVisibleToUser &&
            !target.isPassword && target.packageName == pkg && target.text?.toString() == text) {
            return NodeOutcome.TEXT_APPLIED
        }
        return NodeOutcome.ACCEPTED
    }
}
