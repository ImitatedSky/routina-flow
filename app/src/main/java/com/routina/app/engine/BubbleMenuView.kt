package com.routina.app.engine

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.OvershootInterpolator
import com.routina.app.R
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * 小白點的放射選單：選項繞著小白點彈出來，手指往哪邊拉，白點就像果凍一樣被拉過去，
 * 放開在哪一顆上就選哪一顆。
 *
 * 兩種用法共用這個畫面：按住小白點直接滑（觸控事件還在小白點那個視窗，由外面呼叫
 * [drag]／[release] 餵進來），或點一下小白點讓選單停著、再點選項（這個畫面自己收觸控）。
 *
 * [anchorX]／[anchorY] 是小白點中心的螢幕座標。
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

    enum class Icon { PLAY, RECORD, LIST }

    /** 一顆選項：上面是圖示（這顆是做什麼的），下面是名字 */
    class Item(val label: String, val color: Int, val icon: Icon)

    // 不叫 density：TextPaint 自己有同名欄位，在 apply 裡會被它蓋掉
    private val scale = resources.displayMetrics.density
    private val bubbleR = 22 * scale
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
    private val logo = BitmapFactory.decodeResource(resources, R.drawable.bubble_icon)
    private val logoRect = RectF()
    private val jelly = Path()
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
    private var finger: Pair<Float, Float>? = null
    private var hover = -1
    private val origin = IntArray(2)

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
        // 扇形朝螢幕內側開；小白點太靠上下時把扇形的圓心往中間挪，選項才不會跑出螢幕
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

    /** 螢幕座標的手指位置（按住小白點滑動時由外面餵） */
    fun drag(rawX: Float, rawY: Float) {
        getLocationOnScreen(origin)
        moveFinger(rawX - origin[0], rawY - origin[1])
    }

    /** 手指放開：在選項上就選它；拉到別處放開＝取消；幾乎沒動＝讓選單停著等點選 */
    fun release() {
        val f = finger
        val picked = hover
        finger = null
        hover = -1
        invalidate()
        when {
            picked >= 0 -> onPick(picked)
            f != null && hypot(f.first - anchorX, f.second - anchorY) > bubbleR * 1.5f -> onDismiss()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> moveFinger(event.x, event.y)
            MotionEvent.ACTION_UP -> {
                val picked = hover
                finger = null
                hover = -1
                if (picked >= 0) onPick(picked) else onDismiss()
            }
            MotionEvent.ACTION_CANCEL -> onDismiss()
        }
        return true
    }

    private fun moveFinger(x: Float, y: Float) {
        finger = x to y
        val now = targets.indexOfFirst { hypot(it.first - x, it.second - y) < itemR * 1.3f }
        if (now != hover) {
            hover = now
            if (now >= 0) performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.argb((90 * progress.coerceIn(0f, 1f)).toInt(), 0, 0, 0))
        drawJelly(canvas)
        targets.forEachIndexed { i, (tx, ty) ->
            val x = anchorX + (tx - anchorX) * progress
            val y = anchorY + (ty - anchorY) * progress
            val r = itemR * (if (i == hover) 1.18f else 1f) * progress.coerceIn(0f, 1f)
            fill.color = items[i].color
            canvas.drawCircle(x, y, r, fill)
            if (i == hover) canvas.drawCircle(x, y, r, ring)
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
        }
    }

    /** 白點本體＋被手指拉出去的那一坨：兩個圓，中間用往內收的曲線接起來 */
    private fun drawJelly(canvas: Canvas) {
        fill.color = Color.WHITE
        val f = finger
        val dx = (f?.first ?: anchorX) - anchorX
        val dy = (f?.second ?: anchorY) - anchorY
        val distance = hypot(dx, dy)
        val reach = ringR + itemR
        val t = (distance / reach).coerceIn(0f, 1f)
        val baseR = bubbleR * (1f - 0.35f * t)

        if (distance > bubbleR * 0.5f) {
            val ux = dx / distance
            val uy = dy / distance
            val tipDistance = min(distance, reach)
            val tipX = anchorX + ux * tipDistance
            val tipY = anchorY + uy * tipDistance
            val tipR = bubbleR * (0.75f - 0.25f * t)
            val waist = (baseR + tipR) / 2 * (1f - 0.55f * t)
            val midX = (anchorX + tipX) / 2
            val midY = (anchorY + tipY) / 2
            // (-uy, ux) 是垂直於拉伸方向的單位向量
            jelly.rewind()
            jelly.moveTo(anchorX - uy * baseR, anchorY + ux * baseR)
            jelly.quadTo(midX - uy * waist, midY + ux * waist, tipX - uy * tipR, tipY + ux * tipR)
            jelly.lineTo(tipX + uy * tipR, tipY - ux * tipR)
            jelly.quadTo(midX + uy * waist, midY - ux * waist, anchorX + uy * baseR, anchorY - ux * baseR)
            jelly.close()
            canvas.drawPath(jelly, fill)
            canvas.drawCircle(tipX, tipY, tipR, fill)
        }

        canvas.drawCircle(anchorX, anchorY, baseR, fill)
        val half = baseR * 0.68f
        logoRect.set(anchorX - half, anchorY - half, anchorX + half, anchorY + half)
        canvas.drawBitmap(logo, null, logoRect, null)
    }
}
