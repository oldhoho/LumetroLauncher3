package ru.queuejw.lumetro.live_mobile

import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PointF

// One absolute SVG contour maps to one pointer down/move/up sequence.
private val coordinate = Regex("""(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)""")

internal fun GestureFrame.drawingPath(data: String): Path? {
    var index = 0
    fun whitespace() {
        while (index < data.length && data[index].isWhitespace()) index++
    }
    fun number(first: Boolean): Float? {
        val start = index
        whitespace()
        if (!first) {
            if (data.getOrNull(index) == ',') {
                index++
                whitespace()
            } else if (start == index) return null
        }
        val match = coordinate.matchAt(data, index) ?: return null
        index = match.range.last + 1
        return match.value.toFloatOrNull()
    }
    fun point(first: Boolean = false): PointF? {
        val x = number(first) ?: return null
        val y = number(false) ?: return null
        return displayPoint(x, y)
    }

    whitespace()
    if (data.getOrNull(index++) != 'M') return null
    val start = point(true) ?: return null
    val path = Path().apply { moveTo(start.x, start.y) }
    whitespace()
    while (index < data.length) {
        when (data[index++]) {
            'L' -> {
                val end = point(true) ?: return null
                path.lineTo(end.x, end.y)
            }
            'Q' -> {
                val control = point(true) ?: return null
                val end = point() ?: return null
                path.quadTo(control.x, control.y, end.x, end.y)
            }
            'C' -> {
                val a = point(true) ?: return null
                val b = point() ?: return null
                val end = point() ?: return null
                path.cubicTo(a.x, a.y, b.x, b.y, end.x, end.y)
            }
            'Z' -> {
                path.close()
                whitespace()
                if (index != data.length) return null
            }
            else -> return null
        }
        whitespace()
    }
    return path.takeIf { PathMeasure(it, false).length > 0f }
}
