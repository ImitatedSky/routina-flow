package com.routina.app.engine

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import com.routina.app.data.AppSettings
import com.routina.app.data.BubbleIcon
import com.routina.app.data.BubbleShape
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Dot 的圖案，照設定頁選的形狀與圖示畫：
 * 四象限＝十字軸切成四塊、各上一層淡淡的 Routina 顏色；純白＝什麼都不畫；圓環＝中間一圈。
 */
class BubbleDrawable(private val lineWidth: Float) : Drawable() {
    private val shape = AppSettings.bubbleShape
    private val icon = AppSettings.bubbleIcon
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()
    private val outline = Path()
    private val colors = intArrayOf(MacroUi.SAGE, MacroUi.YELLOW, MacroUi.TERRA, MacroUi.SLATE)

    override fun draw(canvas: Canvas) {
        box.set(bounds)
        box.inset(lineWidth / 2, lineWidth / 2)
        val corner = when (shape) {
            BubbleShape.CIRCLE -> box.width() / 2
            BubbleShape.ROUNDED -> box.width() * 0.28f
            BubbleShape.SQUARE -> box.width() * 0.08f
        }
        outline.rewind()
        outline.addRoundRect(box, corner, corner, Path.Direction.CW)

        paint.style = Paint.Style.FILL
        paint.color = Color.WHITE
        canvas.drawPath(outline, paint)
        when (icon) {
            BubbleIcon.QUADRANT -> {
                canvas.save()
                canvas.clipPath(outline)
                // 四塊各佔一個象限，從右上開始順時針
                val cx = box.centerX()
                val cy = box.centerY()
                val quads = arrayOf(
                    floatArrayOf(cx, box.top, box.right, cy), floatArrayOf(cx, cy, box.right, box.bottom),
                    floatArrayOf(box.left, cy, cx, box.bottom), floatArrayOf(box.left, box.top, cx, cy)
                )
                quads.forEachIndexed { i, q ->
                    paint.color = colors[i]
                    paint.alpha = 110
                    canvas.drawRect(q[0], q[1], q[2], q[3], paint)
                }
                paint.alpha = 255
                paint.color = Color.WHITE
                paint.strokeWidth = lineWidth * 1.5f
                canvas.drawLine(box.left, cy, box.right, cy, paint)
                canvas.drawLine(cx, box.top, cx, box.bottom, paint)
                canvas.restore()
            }
            BubbleIcon.RING -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = box.width() * 0.09f
                paint.color = MacroUi.SLATE
                paint.alpha = 150
                canvas.drawCircle(box.centerX(), box.centerY(), box.width() * 0.24f, paint)
                paint.alpha = 255
            }
            BubbleIcon.PLAIN -> Unit
        }
        paint.style = Paint.Style.STROKE
        paint.color = Color.argb(70, 0, 0, 0)
        paint.strokeWidth = lineWidth
        canvas.drawPath(outline, paint)
    }

    override fun setAlpha(alpha: Int) = Unit
    override fun setColorFilter(colorFilter: ColorFilter?) = Unit
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/**
 * Dot 的放射選單：點 Dot 後，選項繞著它彈出來，再點一顆就選它，點別處關掉。
 *
 * [anchorX]／[anchorY] 是 Dot 中心的螢幕座標。
 */
@SuppressLint("ViewConstructor")
class BubbleMenuView(
    context: Context,
    private val anchorX: Float,
    private val anchorY: Float,
    private val items: List<Item>,
    private val onPick: (Int) -> Unit,
    private val onDismiss: () -> Unit
) : View(context) {

    enum class Icon { RECORD, PLAY, LIST, APP }

    /** 一顆選項：上面是圖示（這顆是做什麼的），下面是名字 */
    class Item(val label: String, val color: Int, val icon: Icon)

    // 不叫 density：TextPaint 自己有同名欄位，在 apply 裡會被它蓋掉
    private val scale = resources.displayMetrics.density
    private val bubbleR = AppSettings.bubbleSize * scale / 2
    private val itemR = 32 * scale
    private val ringR = 122 * scale
    private val edge = itemR + 8 * scale

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * scale
        color = Color.WHITE
    }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11 * scale
        isFakeBoldText = true
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val iconPath = Path()
    private val iconRect = RectF()
    private val bubble = BubbleDrawable(scale)
    private val labels = items.map { item ->
        val width = (itemR * 2 - 10 * scale).toInt()
        StaticLayout.Builder.obtain(item.label, 0, item.label.length, text, width)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(1)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
    }

    private var targets: List<Pair<Float, Float>> = emptyList()
    private var progress = 0f
    private var pressed = -1

    init {
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = OvershootInterpolator(1.6f)
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        // 扇形朝螢幕內側開；Dot 太靠上下時把扇形的圓心往中間挪，選項才不會跑出螢幕
        val onRight = anchorX > w / 2f
        val centerY = if (h > 2 * (ringR + edge)) anchorY.coerceIn(ringR + edge, h - ringR - edge) else h / 2f
        val step = min(38f, 160f / (items.size - 1).coerceAtLeast(1))
        val first = -step * (items.size - 1) / 2
        targets = items.indices.map { i ->
            val degrees = first + step * i
            val angle = Math.toRadians((if (onRight) 180 - degrees else degrees).toDouble())
            val x = anchorX + ringR * cos(angle).toFloat()
            val y = centerY + ringR * sin(angle).toFloat()
            x.coerceIn(edge, w - edge) to y.coerceIn(edge, h - edge)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                pressed = targets.indexOfFirst { hypot(it.first - event.x, it.second - event.y) < itemR * 1.2f }
                invalidate()
            }
            MotionEvent.ACTION_UP -> if (pressed >= 0) onPick(pressed) else onDismiss()
            MotionEvent.ACTION_CANCEL -> onDismiss()
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.argb((90 * progress.coerceIn(0f, 1f)).toInt(), 0, 0, 0))
        bubble.setBounds(
            (anchorX - bubbleR).toInt(), (anchorY - bubbleR).toInt(),
            (anchorX + bubbleR).toInt(), (anchorY + bubbleR).toInt()
        )
        bubble.draw(canvas)
        targets.forEachIndexed { i, (tx, ty) ->
            val x = anchorX + (tx - anchorX) * progress
            val y = anchorY + (ty - anchorY) * progress
            val r = itemR * (if (i == pressed) 1.12f else 1f) * progress.coerceIn(0f, 1f)
            fill.color = items[i].color
            canvas.drawCircle(x, y, r, fill)
            if (i == pressed) canvas.drawCircle(x, y, r, ring)
            if (progress > 0.6f) {
                drawIcon(canvas, items[i].icon, x, y - 9 * scale)
                val label = labels[i]
                canvas.save()
                canvas.translate(x - label.width / 2f, y + 4 * scale)
                label.draw(canvas)
                canvas.restore()
            }
        }
    }

    private fun drawIcon(canvas: Canvas, icon: Icon, cx: Float, cy: Float) {
        val s = 8 * scale
        iconPaint.style = Paint.Style.FILL
        when (icon) {
            Icon.PLAY -> {
                iconPath.rewind()
                iconPath.moveTo(cx - s * 0.7f, cy - s)
                iconPath.lineTo(cx - s * 0.7f, cy + s)
                iconPath.lineTo(cx + s, cy)
                iconPath.close()
                canvas.drawPath(iconPath, iconPaint)
            }
            Icon.RECORD -> {
                canvas.drawCircle(cx, cy, s * 0.55f, iconPaint)
                iconPaint.style = Paint.Style.STROKE
                iconPaint.strokeWidth = 2 * scale
                canvas.drawCircle(cx, cy, s, iconPaint)
            }
            Icon.LIST -> {
                iconPaint.style = Paint.Style.STROKE
                iconPaint.strokeWidth = 2.5f * scale
                for (row in -1..1) {
                    val y = cy + row * s * 0.7f
                    canvas.drawLine(cx - s, y, cx + s, y, iconPaint)
                }
            }
            Icon.APP -> {
                iconPaint.style = Paint.Style.STROKE
                iconPaint.strokeWidth = 2 * scale
                iconRect.set(cx - s, cy - s, cx + s, cy + s)
                canvas.drawRoundRect(iconRect, 3 * scale, 3 * scale, iconPaint)
                iconPaint.style = Paint.Style.FILL
                canvas.drawCircle(cx, cy, s * 0.3f, iconPaint)
            }
        }
    }
}
