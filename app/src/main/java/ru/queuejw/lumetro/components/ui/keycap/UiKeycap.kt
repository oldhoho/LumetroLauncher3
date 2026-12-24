package ru.queuejw.lumetro.components.ui.keycap

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * v7.52: AI 悬浮窗专用键帽体系（与九键/工作台键帽 [KeycapDrawable] 独立）。
 *
 * 针对「宽而扁」的顶部/底部标签按钮与「大圆角」的 AI 窗外框重新设计，不复用实体方键的
 * 高厚度方案，避免在标签栏里显得笨重：
 *   - 标签键帽 [TAB_STYLE_NAMES]：柔和浮雕 / 立体键帽 / 胶囊软键 / 下划线条 / 描边标签 / 玻璃标签
 *   - 窗框键帽 [WIN_STYLE_NAMES]：立体大键帽 / 双层窗框 / 玻璃窗 / 描边窗
 * 0 均为「原生」，保持旧视觉不变，默认值 0。
 */
object UiKeycap {
    // 标签按钮（顶部 tabRow / 底部 slotBar）
    const val TAB_NONE = 0
    const val TAB_SOFT = 1
    const val TAB_CAP = 2
    const val TAB_PILL = 3
    const val TAB_UNDERLINE = 4
    const val TAB_OUTLINE = 5
    const val TAB_GLASS = 6
    const val TAB_STYLE_COUNT = 7

    // AI 窗外框
    const val WIN_NONE = 0
    const val WIN_CAP = 1
    const val WIN_FRAME = 2
    const val WIN_GLASS = 3
    const val WIN_OUTLINE = 4
    const val WIN_STYLE_COUNT = 5

    @JvmField
    val TAB_STYLE_NAMES = arrayOf(
        "原生标签（关闭键帽）", "柔和浮雕", "立体键帽", "胶囊软键", "下划线条", "描边标签", "玻璃标签"
    )

    @JvmField
    val WIN_STYLE_NAMES = arrayOf(
        "原生圆角（关闭键帽）", "立体大键帽", "双层窗框", "玻璃窗", "描边窗"
    )

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt()

    @JvmStatic
    fun tabDrawable(
        ctx: Context,
        style: Int,
        radiusDp: Int,
        depthDp: Int,
        topColor: Int,
        bottomColor: Int,
        frameAlpha: Int
    ): Drawable? {
        if (style <= TAB_NONE || style >= TAB_STYLE_COUNT) return null
        return UiKeycapDrawable(
            UiKeycapDrawable.MODE_TAB, style, dp(ctx, radiusDp), dp(ctx, depthDp),
            topColor, bottomColor, frameAlpha, ctx.resources.displayMetrics.density
        )
    }

    /** 标签文字底部额外内边距（px），让文字在「键面」内居中、不压到底唇上。 */
    @JvmStatic
    fun tabBottomInsetPx(ctx: Context, style: Int, depthDp: Int): Int {
        if (style <= TAB_NONE) return 0
        if (style == TAB_UNDERLINE || style == TAB_OUTLINE || style == TAB_GLASS) return 0
        return dp(ctx, depthDp.coerceIn(0, 8))
    }

    @JvmStatic
    fun windowDrawable(
        ctx: Context,
        style: Int,
        cornerDp: Int,
        depthDp: Int,
        topColor: Int,
        bottomColor: Int,
        frameAlpha: Int
    ): Drawable? {
        if (style <= WIN_NONE || style >= WIN_STYLE_COUNT) return null
        return UiKeycapDrawable(
            UiKeycapDrawable.MODE_WINDOW, style, dp(ctx, cornerDp), dp(ctx, depthDp),
            topColor, bottomColor, frameAlpha, ctx.resources.displayMetrics.density
        )
    }

    /** 返回 {侧边/顶部内边距, 底部内边距}（px）：内容避开键帽边框与底唇，键帽轮廓可见。 */
    @JvmStatic
    fun windowInsetsPx(ctx: Context, style: Int, depthDp: Int): IntArray {
        val d = ctx.resources.displayMetrics.density
        val depth = (depthDp * d).toInt()
        val two = (2 * d).toInt().coerceAtLeast(1)
        return when (style) {
            WIN_CAP -> {
                val side = Math.max(two, depth / 2)
                intArrayOf(side, side + depth)
            }
            WIN_FRAME -> {
                val side = Math.max(two, (depth * 0.6f).toInt())
                intArrayOf(side, side + Math.max(two, (depth * 0.8f).toInt()))
            }
            WIN_GLASS, WIN_OUTLINE -> intArrayOf(two, two)
            else -> intArrayOf(0, 0)
        }
    }
}

/**
 * 轻量 Canvas 键帽：全部在 bounds 内绘制（不外扩、不依赖 clipToOutline），
 * 构造后只在 bounds 变化/绘制时创建渐变，无位图。
 */
class UiKeycapDrawable(
    private val mode: Int,
    private val style: Int,
    private val radiusPx: Int,
    private val depthPx: Int,
    private val topColor: Int,
    private val bottomColor: Int,
    frameAlphaPercent: Int,
    private val density: Float
) : Drawable() {

    companion object {
        const val MODE_TAB = 0
        const val MODE_WINDOW = 1
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val faceRect = RectF()
    private val path = Path()
    private val frameAlpha = frameAlphaPercent.coerceIn(0, 100) / 100f
    private var drawAlpha = 255
    private var filter: ColorFilter? = null

    private fun mix(a: Int, b: Int, t: Float): Int {
        val tt = t.coerceIn(0f, 1f)
        val aa = Color.alpha(a).toFloat()
        val ab = Color.alpha(b).toFloat()
        val al = (aa + (ab - aa) * tt).toInt().coerceIn(0, 255)
        val rr = (Color.red(a) + (Color.red(b) - Color.red(a)) * tt).toInt().coerceIn(0, 255)
        val gg = (Color.green(a) + (Color.green(b) - Color.green(a)) * tt).toInt().coerceIn(0, 255)
        val bb = (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * tt).toInt().coerceIn(0, 255)
        return Color.argb(al, rr, gg, bb)
    }

    private fun whiteOver(c: Int, f: Float): Int {
        val a = (255 * f.coerceIn(0f, 1f)).toInt()
        return Color.argb(a, 255, 255, 255)
    }

    private fun blackOver(c: Int, f: Float): Int {
        val a = (255 * f.coerceIn(0f, 1f)).toInt()
        return Color.argb(a, 0, 0, 0)
    }

    private fun vGrad(y0: Float, y1: Float, c0: Int, c1: Int) =
        LinearGradient(0f, y0, 0f, y1, c0, c1, Shader.TileMode.CLAMP)

    override fun draw(canvas: Canvas) {
        val b = bounds
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        if (w <= 2f || h <= 2f) return
        paint.alpha = drawAlpha
        paint.colorFilter = filter
        paint.style = Paint.Style.FILL
        paint.pathEffect = null
        if (mode == MODE_WINDOW) drawWindow(canvas, w, h) else drawTab(canvas, w, h)
        paint.shader = null
    }

    // ==================== 标签按钮键帽 ====================

    private fun drawTab(canvas: Canvas, w: Float, h: Float) {
        val pill = style == UiKeycap.TAB_PILL
        val underline = style == UiKeycap.TAB_UNDERLINE
        val outline = style == UiKeycap.TAB_OUTLINE
        val glass = style == UiKeycap.TAB_GLASS
        val depth = when {
            underline -> 0f
            pill -> depthPx.toFloat().coerceAtMost(h * 0.18f)
            else -> depthPx.toFloat().coerceAtMost(h * 0.32f)
        }
        val r = if (pill) h / 2f else radiusPx.toFloat().coerceAtMost(minOf(w, h) / 2f)
        val faceBottom = h - depth
        val faceR = if (pill) minOf(r, faceBottom / 2f) else minOf(r, faceBottom / 2f)
        val unit = density

        // 1) 键帽底座 / 底唇（立体类）
        if (!underline && depth > 0f) {
            paint.shader = vGrad(0f, h, mix(bottomColor, topColor, 0.22f), bottomColor)
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, r, r, paint)
        }

        // 2) 键面
        faceRect.set(0f, 0f, w, faceBottom)
        if (underline) {
            paint.shader = null
            paint.color = mix(bottomColor, topColor, 0.42f)
            canvas.drawRoundRect(faceRect, faceR, faceR, paint)
            // 选中下划线：用 topColor 做强调色，未选中态颜色本身很暗，自然只剩细线
            val barH = Math.max(2f * unit, depthPx * 0.9f).coerceAtMost(h * 0.22f)
            val inset = Math.min(w * 0.16f, 10f * unit)
            rect.set(inset, h - barH, w - inset, h)
            paint.shader = null
            paint.color = topColor
            canvas.drawRoundRect(rect, barH / 2f, barH / 2f, paint)
        } else if (glass) {
            paint.shader = vGrad(0f, faceBottom, topColor, mix(topColor, bottomColor, 0.62f))
            canvas.drawRoundRect(faceRect, faceR, faceR, paint)
            // 顶部玻璃折射亮带
            canvas.save()
            path.reset()
            path.addRoundRect(faceRect, faceR, faceR, Path.Direction.CW)
            canvas.clipPath(path)
            paint.shader = vGrad(0f, faceBottom * 0.55f, whiteOver(topColor, 0.30f), whiteOver(topColor, 0f))
            canvas.drawRect(0f, 0f, w, faceBottom * 0.55f, paint)
            canvas.restore()
            // 玻璃亮边
            paint.shader = null
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * unit
            paint.color = whiteOver(topColor, 0.38f)
            rect.set(0.5f * unit, 0.5f * unit, w - 0.5f * unit, faceBottom - 0.5f * unit)
            canvas.drawRoundRect(rect, faceR, faceR, paint)
            paint.style = Paint.Style.FILL
        } else {
            paint.shader = vGrad(0f, faceBottom, topColor, mix(topColor, bottomColor, 0.40f))
            canvas.drawRoundRect(faceRect, faceR, faceR, paint)

            when (style) {
                UiKeycap.TAB_SOFT -> {
                    // 柔和浮雕：顶部受光 + 底部内阴影
                    canvas.save()
                    path.reset()
                    path.addRoundRect(faceRect, faceR, faceR, Path.Direction.CW)
                    canvas.clipPath(path)
                    paint.shader = vGrad(0f, faceBottom * 0.42f, whiteOver(topColor, 0.26f), whiteOver(topColor, 0f))
                    canvas.drawRect(0f, 0f, w, faceBottom * 0.42f, paint)
                    paint.shader = vGrad(faceBottom * 0.68f, faceBottom, blackOver(bottomColor, 0f), blackOver(bottomColor, 0.24f))
                    canvas.drawRect(0f, faceBottom * 0.68f, w, faceBottom, paint)
                    canvas.restore()
                }
                UiKeycap.TAB_CAP -> {
                    // 立体键帽：硬朗顶高光 + 侧倒角 + 底边压暗
                    canvas.save()
                    path.reset()
                    path.addRoundRect(faceRect, faceR, faceR, Path.Direction.CW)
                    canvas.clipPath(path)
                    paint.shader = null
                    paint.color = whiteOver(topColor, 0.30f)
                    canvas.drawRect(0f, 0f, w, 1f * unit, paint)
                    paint.color = whiteOver(topColor, 0.10f)
                    canvas.drawRect(0f, 0f, 1f * unit, faceBottom, paint)
                    canvas.drawRect(w - 1f * unit, 0f, w, faceBottom, paint)
                    paint.color = blackOver(bottomColor, 0.28f)
                    canvas.drawRect(0f, faceBottom - 1f * unit, w, faceBottom, paint)
                    canvas.restore()
                }
                UiKeycap.TAB_PILL -> {
                    // 胶囊软键：上半段柔光
                    canvas.save()
                    path.reset()
                    path.addRoundRect(faceRect, faceR, faceR, Path.Direction.CW)
                    canvas.clipPath(path)
                    paint.shader = vGrad(0f, faceBottom * 0.5f, whiteOver(topColor, 0.30f), whiteOver(topColor, 0f))
                    canvas.drawRect(0f, 0f, w, faceBottom * 0.5f, paint)
                    canvas.restore()
                }
            }
        }

        if (outline) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.2f * unit
            paint.shader = null
            paint.color = mix(bottomColor, topColor, 0.35f)
            val ins = 0.6f * unit
            rect.set(ins, ins, w - ins, faceBottom - ins)
            canvas.drawRoundRect(rect, faceR, faceR, paint)
            paint.style = Paint.Style.FILL
        }

        // 3) 边框
        if (frameAlpha > 0f && !glass && !outline) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 0.8f * unit
            paint.shader = null
            paint.color = Color.argb((255 * 0.22f * frameAlpha).toInt().coerceIn(0, 255), 255, 255, 255)
            val ins = 0.4f * unit
            rect.set(ins, ins, w - ins, h - ins)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.FILL
        }
    }

    // ==================== AI 窗外框键帽 ====================

    private fun drawWindow(canvas: Canvas, w: Float, h: Float) {
        val r = radiusPx.toFloat().coerceAtMost(minOf(w, h) / 2f)
        val unit = density
        val depth = depthPx.toFloat().coerceAtMost(h * 0.22f)

        when (style) {
            UiKeycap.WIN_CAP -> {
                // 底座（键帽侧壁/底唇）
                paint.shader = vGrad(0f, h, mix(bottomColor, topColor, 0.16f), bottomColor)
                rect.set(0f, 0f, w, h)
                canvas.drawRoundRect(rect, r, r, paint)

                val faceBottom = h - depth
                val faceR = minOf(r, faceBottom / 2f)
                faceRect.set(0f, 0f, w, faceBottom)
                paint.shader = vGrad(0f, faceBottom, topColor, mix(topColor, bottomColor, 0.46f))
                canvas.drawRoundRect(faceRect, faceR, faceR, paint)

                canvas.save()
                path.reset()
                path.addRoundRect(faceRect, faceR, faceR, Path.Direction.CW)
                canvas.clipPath(path)
                // 顶部高光
                paint.shader = vGrad(0f, Math.min(faceBottom * 0.30f, 48f * unit), whiteOver(topColor, 0.22f), whiteOver(topColor, 0f))
                canvas.drawRect(0f, 0f, w, Math.min(faceBottom * 0.30f, 48f * unit), paint)
                // 底部内阴影
                paint.shader = vGrad(faceBottom - 18f * unit, faceBottom, blackOver(bottomColor, 0f), blackOver(bottomColor, 0.20f))
                canvas.drawRect(0f, faceBottom - 18f * unit, w, faceBottom, paint)
                canvas.restore()

                // 键面边缘高光
                paint.shader = null
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1f * unit
                paint.color = whiteOver(topColor, 0.18f)
                rect.set(0.5f * unit, 0.5f * unit, w - 0.5f * unit, faceBottom - 0.5f * unit)
                canvas.drawRoundRect(rect, faceR, faceR, paint)
                paint.style = Paint.Style.FILL
            }

            UiKeycap.WIN_FRAME -> {
                // 外框底座
                paint.shader = vGrad(0f, h, mix(bottomColor, topColor, 0.20f), bottomColor)
                rect.set(0f, 0f, w, h)
                canvas.drawRoundRect(rect, r, r, paint)

                val frameT = Math.max(2f * unit, depth * 0.45f)
                val lip = Math.max(2f * unit, depth * 0.70f)
                val inL = frameT
                val inT = frameT
                val inR = w - frameT
                val inB = h - lip
                if (inR - inL > 4f && inB - inT > 4f) {
                    val inR2 = Math.max(2f, r - frameT * 0.65f)
                    faceRect.set(inL, inT, inR, inB)
                    paint.shader = vGrad(inT, inB, topColor, mix(topColor, bottomColor, 0.55f))
                    canvas.drawRoundRect(faceRect, inR2, inR2, paint)

                    canvas.save()
                    path.reset()
                    path.addRoundRect(faceRect, inR2, inR2, Path.Direction.CW)
                    canvas.clipPath(path)
                    // 外框投到内面的上沿阴影（内凹感）
                    paint.shader = vGrad(inT, inT + Math.min(16f * unit, (inB - inT) * 0.22f),
                        blackOver(bottomColor, 0.34f), blackOver(bottomColor, 0f))
                    canvas.drawRect(inL, inT, inR, inT + Math.min(16f * unit, (inB - inT) * 0.22f), paint)
                    canvas.restore()

                    // 内面描边
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 1f * unit
                    paint.shader = null
                    paint.color = whiteOver(topColor, 0.16f)
                    faceRect.set(inL + 0.5f * unit, inT + 0.5f * unit, inR - 0.5f * unit, inB - 0.5f * unit)
                    canvas.drawRoundRect(faceRect, inR2, inR2, paint)
                    paint.style = Paint.Style.FILL
                }
                // 外框上沿高光
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1f * unit
                paint.shader = null
                paint.color = whiteOver(topColor, 0.22f)
                rect.set(0.5f * unit, 0.5f * unit, w - 0.5f * unit, h - 0.5f * unit)
                canvas.drawRoundRect(rect, r, r, paint)
                paint.style = Paint.Style.FILL
            }

            UiKeycap.WIN_GLASS -> {
                // 整窗半透明玻璃
                paint.shader = vGrad(0f, h, topColor, mix(topColor, bottomColor, 0.72f))
                rect.set(0f, 0f, w, h)
                canvas.drawRoundRect(rect, r, r, paint)
                canvas.save()
                path.reset()
                path.addRoundRect(rect, r, r, Path.Direction.CW)
                canvas.clipPath(path)
                val glossH = Math.min(h * 0.34f, 160f * unit)
                paint.shader = vGrad(0f, glossH, whiteOver(topColor, 0.26f), whiteOver(topColor, 0f))
                canvas.drawRect(0f, 0f, w, glossH, paint)
                canvas.restore()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1.4f * unit
                paint.shader = null
                paint.color = whiteOver(topColor, 0.36f)
                rect.set(0.7f * unit, 0.7f * unit, w - 0.7f * unit, h - 0.7f * unit)
                canvas.drawRoundRect(rect, r, r, paint)
                paint.style = Paint.Style.FILL
            }

            UiKeycap.WIN_OUTLINE -> {
                // 细描边窗：淡面 + 实边
                rect.set(0f, 0f, w, h)
                paint.shader = null
                paint.color = mix(topColor, bottomColor, 0.25f)
                canvas.drawRoundRect(rect, r, r, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2f * unit
                paint.color = mix(bottomColor, topColor, 0.30f)
                val ins = 1f * unit
                rect.set(ins, ins, w - ins, h - ins)
                canvas.drawRoundRect(rect, Math.max(0f, r - ins), Math.max(0f, r - ins), paint)
                paint.strokeWidth = 1f * unit
                paint.color = whiteOver(topColor, 0.14f)
                val ins2 = 4f * unit
                if (w > ins2 * 2 && h > ins2 * 2) {
                    rect.set(ins2, ins2, w - ins2, h - ins2)
                    canvas.drawRoundRect(rect, Math.max(0f, r - ins2), Math.max(0f, r - ins2), paint)
                }
                paint.style = Paint.Style.FILL
            }
        }

        // 通用极细外描边
        if (frameAlpha > 0f && style != UiKeycap.WIN_GLASS && style != UiKeycap.WIN_OUTLINE) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1f * unit
            paint.shader = null
            paint.color = Color.argb((255 * 0.16f * frameAlpha).toInt().coerceIn(0, 255), 255, 255, 255)
            rect.set(0.5f * unit, 0.5f * unit, w - 0.5f * unit, h - 0.5f * unit)
            canvas.drawRoundRect(rect, r, r, paint)
            paint.style = Paint.Style.FILL
        }
    }

    override fun setAlpha(alpha: Int) {
        drawAlpha = alpha.coerceIn(0, 255)
        invalidateSelf()
    }

    override fun getAlpha(): Int = drawAlpha

    override fun setColorFilter(colorFilter: ColorFilter?) {
        filter = colorFilter
        invalidateSelf()
    }

    @Suppress("OVERRIDE_DEPRECATION", "deprecation")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
