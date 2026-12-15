package com.routina.app.engine

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ComposeShader
import android.graphics.Matrix
import android.graphics.PorterDuff
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.OvershootInterpolator
import androidx.core.graphics.ColorUtils
import com.routina.app.data.AppSettings
import com.routina.app.data.BubbleIcon
import com.routina.app.data.BubbleShape
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Dot 的圖案，照設定頁選的形狀與圖示畫：
 * 四象限＝十字軸切成四塊、各上一層淡淡的 Routina 顏色；純白＝什麼都不畫；圓環＝中間一圈；
 * 圖片＝使用者自己選的圖，照外框形狀裁。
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
            BubbleIcon.IMAGE -> AppSettings.bubbleImage?.let { image ->
                canvas.save()
                canvas.clipPath(outline)
                paint.isFilterBitmap = true
                canvas.drawBitmap(image, null, box, paint)
                canvas.restore()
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
 * 上下滑可以把任何一個拉到正中間；選項比一次看得到的多時，離中間遠的先不顯示。清單有頭有尾，不循環。
 *
 * [anchorX]／[anchorY] 是 Dot 中心的螢幕座標。[startAtEnd]＝圓球放不下時先顯示最後面那幾顆。[bars] 是文字條樣式：
 * 選項畫成一條一條的長條上下疊著，正中間那條亮色凸出來，名字長也看得完。
 */
@SuppressLint("ViewConstructor")
class BubbleMenuView(
    context: Context,
    private val anchorX: Float,
    private val anchorY: Float,
    private val items: List<Item>,
    private val bars: Boolean = false,
    private val onPick: (Int) -> Unit,
    private val onLongPick: ((Int) -> Unit)? = null,
    startAtEnd: Boolean = false,
    private val onDismiss: () -> Unit
) : View(context) {

    /** [NONE]＝只有名字；[ADD]＝小一號的「+」 */
    enum class Icon { RECORD, PLAY, APP, MORE, ADD, NONE }

    /** 一顆選項：上面是圖示（這顆是做什麼的），下面是名字 */
    /** [image] 有給就拿它當底圖，蓋過 [color] */
    class Item(val label: String, val color: Int, val icon: Icon, val image: Bitmap? = null)

    // 不叫 density：TextPaint 自己有同名欄位，在 apply 裡會被它蓋掉
    private val scale = resources.displayMetrics.density
    private val bubbleR = AppSettings.bubbleSize * scale / 2
    private val itemR = 32 * scale
    private val ringR = 148 * scale
    private val edge = itemR + 8 * scale
    private val barW = min(250 * scale, resources.displayMetrics.widthPixels * 0.68f)
    private val barH = 46 * scale
    private val rowH = barH + 10 * scale
    private val barRect = RectF()
    // 一次完整看得到幾個；文字條取單數，正中間剛好有一條
    private val visible = 5

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val imageShaders = items.map { item ->
        item.image?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
    }
    private val imageMatrix = Matrix()
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * scale
        color = Color.WHITE
    }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = (if (bars) 15 else 11) * scale
        isFakeBoldText = true
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val iconPath = Path()
    private val iconRect = RectF()
    private val bubble = BubbleDrawable(scale)
    private val labels = items.map { item ->
        val width = (if (bars) barW - 36 * scale else itemR * 2 - 10 * scale).toInt()
        StaticLayout.Builder.obtain(item.label, 0, item.label.length, text, width)
            .setAlignment(if (bars) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_CENTER)
            .setMaxLines(1)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
    }

    private val wheel = items.size > visible
    // 正中間是第幾個位置
    private val middle = (min(items.size, visible) - 1) / 2f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    // 弧線上相鄰兩顆的距離：手指滑這麼遠，清單就走一格
    private val itemGap = if (bars) rowH else ringR * Math.toRadians(STEP_DEGREES.toDouble()).toFloat()

    /** 畫面上的一顆：第幾個選項、圓心、大小比例（轉到弧線兩端時縮小淡出） */
    private class Spot(val index: Int, val x: Float, val y: Float, val size: Float, val offset: Float = 0f)

    private var progress = 0f
    private var pressed = -1
    // 按著不動一段時間算長按；手指一移開那顆或開始拖就取消
    private val longPress = Runnable {
        if (pressed >= 0 && !dragging) onLongPick?.invoke(pressed)
    }
    // 文字條一打開，第一條就在正中間；圓球放不下時照 startAtEnd 先看到最前面或最後面那幾顆
    private var scroll = when {
        bars -> -middle
        startAtEnd -> (items.size - visible).coerceAtLeast(0).toFloat()
        else -> 0f
    }
    private var downY = 0f
    private var downScroll = 0f
    private var dragging = false
    private var snap: ValueAnimator? = null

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

    /** 現在看得到的每一顆在哪裡 */
    private fun spots(): List<Spot> {
        val w = width.toFloat()
        val h = height.toFloat()
        // 扇形朝螢幕內側開；Dot 太靠上下時把扇形的圓心往中間挪，選項才不會跑出螢幕
        val onRight = anchorX > w / 2f
        val centerY = if (h > 2 * (ringR + edge)) anchorY.coerceIn(ringR + edge, h - ringR - edge) else h / 2f
        return items.indices.mapNotNull { i ->
            // 離正中間幾格
            val offset = i - scroll - middle
            val size = when {
                // 圓球：弧線只有半圈，轉到上下兩端（離中間 3 格＝90 度）前就要縮到沒有，不然會繞到 Dot 後面疊在一起
                !bars -> wheelSize(offset, BALL_REACH)
                wheel -> wheelSize(offset, middle)
                // 文字條不多時全部都在畫面上，拉動也不縮小
                else -> 1f
            }
            if (size <= 0f) return@mapNotNull null
            if (bars) {
                // 一條一條上下疊，左右位置畫的時候才算（見 barBounds）
                val reach = (middle + 1.6f) * rowH
                val stackY = if (h > 2 * reach) anchorY.coerceIn(reach, h - reach) else h / 2f
                return@mapNotNull Spot(i, 0f, stackY + offset * rowH, size, offset)
            }
            val degrees = offset * STEP_DEGREES
            val angle = Math.toRadians((if (onRight) 180 - degrees else degrees).toDouble())
            val x = anchorX + ringR * cos(angle).toFloat()
            val y = centerY + ringR * sin(angle).toFloat()
            Spot(i, x.coerceIn(edge, w - edge), y.coerceIn(edge, h - edge), size)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                snap?.cancel()
                downY = event.y
                downScroll = scroll
                dragging = false
                pressed = hit(event)
                if (pressed >= 0 && onLongPick != null) {
                    postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(event.y - downY) > touchSlop) dragging = true
                if (dragging) {
                    pressed = -1
                    val moved = -(event.y - downY) / itemGap
                    // 最前面和最後面的都可以拉到正中間，再過去就停住
                    scroll = (downScroll + moved).coerceIn(-middle, items.size - 1 - middle)
                } else {
                    val now = hit(event)
                    if (now != pressed) removeCallbacks(longPress)
                    pressed = now
                }
                if (dragging) removeCallbacks(longPress)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPress)
                when {
                    dragging -> snapToItem()
                    pressed >= 0 -> onPick(pressed)
                    else -> onDismiss()
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                onDismiss()
            }
        }
        return true
    }

    private fun hit(event: MotionEvent): Int =
        spots().firstOrNull {
            it.size > 0.8f && if (bars) {
                barBounds(it, it.y)
                event.x in barRect.left..barRect.right && abs(it.y - event.y) < rowH / 2
            } else {
                hypot(it.x - event.x, it.y - event.y) < itemR * 1.2f
            }
        }?.index ?: -1

    // 文字條停在「某一條剛好在正中間」的位置；圓球拉多少就停在那裡
    private fun snapTarget(): Float = if (bars) Math.round(scroll + middle) - middle else scroll

    override fun onDetachedFromWindow() {
        // 選單被別的事關掉時手指可能還按著，長按不能在那之後才跳出來
        removeCallbacks(longPress)
        snap?.cancel()
        super.onDetachedFromWindow()
    }

    /** 放開後轉到最近的整格 */
    private fun snapToItem() {
        snap = ValueAnimator.ofFloat(scroll, snapTarget()).apply {
            duration = 150
            addUpdateListener {
                scroll = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.argb((90 * progress.coerceIn(0f, 1f)).toInt(), 0, 0, 0))
        bubble.setBounds(
            (anchorX - bubbleR).toInt(), (anchorY - bubbleR).toInt(),
            (anchorX + bubbleR).toInt(), (anchorY + bubbleR).toInt()
        )
        bubble.draw(canvas)
        spots().forEach { spot ->
            val i = spot.index
            val x = anchorX + (spot.x - anchorX) * progress
            val y = anchorY + (spot.y - anchorY) * progress
            if (bars) {
                drawBar(canvas, spot, x, y)
                return@forEach
            }
            val small = if (items[i].icon == Icon.ADD) 0.55f else 1f
            val r = itemR * (if (i == pressed) 1.12f else 1f) * progress.coerceIn(0f, 1f) * spot.size * small
            fill.color = items[i].color
            fill.shader = imageShader(i, x - r, y - r, 2 * r, 2 * r)
            canvas.drawCircle(x, y, r, fill)
            if (fill.shader != null) {
                // 底圖上蓋一層暗的，白色的圖示和名字才看得到
                fill.shader = null
                fill.color = ColorUtils.setAlphaComponent(MacroUi.INK, 110)
                canvas.drawCircle(x, y, r, fill)
            }
            if (i == pressed) canvas.drawCircle(x, y, r, ring)
            if (progress > 0.6f && spot.size > 0.8f) {
                // 沒有名字的那顆，圖示放正中間；沒有圖示的，名字放正中間
                drawIcon(canvas, items[i].icon, x, if (items[i].label.isEmpty()) y else y - 9 * scale)
                val label = labels[i]
                canvas.save()
                canvas.translate(
                    x - label.width / 2f,
                    if (items[i].icon == Icon.NONE) y - label.height / 2f else y + 4 * scale
                )
                label.draw(canvas)
                canvas.restore()
            }
        }
    }

    /** 這一條有多靠近正中間：1＝正中間（選曲的那一條），往外一格就是 0 */
    private fun focus(spot: Spot) = (1 - abs(spot.offset)).coerceIn(0f, 1f)

    /**
     * 算出一條文字條的範圍放進 [barRect]。朝螢幕內側那一端排成弧線，正中間最凸出來；
     * 靠 Dot 那一端，跟 Dot 同高的停在 Dot 前面，其他的直接延伸出螢幕邊。
     */
    private fun barBounds(spot: Spot, y: Float) {
        val grow = progress.coerceIn(0f, 1f)
        val halfH = barH / 2 * spot.size * (1 + 0.12f * focus(spot))
        val gap = bubbleR + 10 * scale
        // 0＝會撞到 Dot，要停在它前面；1＝上下錯開了，可以伸出螢幕
        val pass = ((abs(y - anchorY) - bubbleR - barH / 2) / (16 * scale)).coerceIn(0f, 1f)
        val near = (gap + (-(bubbleR + barH) - gap) * pass) * grow
        val far = (gap + barW - 14 * scale * spot.offset * spot.offset) * grow
        if (anchorX > width / 2f) {
            barRect.set(anchorX - far, y - halfH, anchorX - near, y + halfH)
        } else {
            barRect.set(anchorX + near, y - halfH, anchorX + far, y + halfH)
        }
    }

    private fun drawBar(canvas: Canvas, spot: Spot, x: Float, y: Float) {
        barBounds(spot, y)
        if (barRect.width() <= 0f) return
        val focus = focus(spot)
        val corner = 14 * scale * spot.size
        // 正中間那條是原本的顏色／圖片，外面加一圈亮框；越往外越暗
        val dim = (0.25f + 0.2f * abs(spot.offset)).coerceAtMost(0.8f) * (1 - focus)
        val color = ColorUtils.blendARGB(items[spot.index].color, MacroUi.INK, dim)
        val image = imageShader(spot.index, barRect.left, barRect.top, barRect.width(), barRect.height())
        if (image != null) {
            fill.shader = ComposeShader(image, fade(Color.WHITE), PorterDuff.Mode.DST_IN)
            canvas.drawRoundRect(barRect, corner, corner, fill)
            // 底圖上蓋一層暗的，字才看得到
            fill.shader = fade(ColorUtils.setAlphaComponent(MacroUi.INK, (120 + 135 * dim).toInt()))
        } else {
            fill.shader = fade(color)
        }
        canvas.drawRoundRect(barRect, corner, corner, fill)
        fill.shader = null
        if (spot.index == pressed) {
            ring.color = MacroUi.TERRA
            canvas.drawRoundRect(barRect, corner, corner, ring)
        } else if (focus > 0f) {
            ring.shader = fade(ColorUtils.setAlphaComponent(MacroUi.CREAM, (255 * focus).toInt()))
            canvas.drawRoundRect(barRect, corner, corner, ring)
            ring.shader = null
        }
        if (progress > 0.6f && spot.size > 0.8f) {
            val label = labels[spot.index]
            // 底色很淺的時候白字看不到
            text.color = if (image == null && ColorUtils.calculateLuminance(color) > 0.55) MacroUi.INK else Color.WHITE
            canvas.save()
            canvas.clipRect(barRect)
            canvas.translate(barRect.left.coerceAtLeast(0f) + 18 * scale, y - label.height / 2f)
            label.draw(canvas)
            canvas.restore()
        }
    }

    /** 放字的那一端是實的，往 Dot／螢幕邊那一端漸漸變透明 */
    private fun fade(color: Int): Shader {
        val onRight = anchorX > width / 2f
        return LinearGradient(
            if (onRight) barRect.left else barRect.right, 0f,
            if (onRight) barRect.right else barRect.left, 0f,
            intArrayOf(color, color, ColorUtils.setAlphaComponent(color, Color.alpha(color) * 40 / 255)),
            floatArrayOf(0f, 0.4f, 1f), Shader.TileMode.CLAMP
        )
    }

    /** 第 [index] 個選項的底圖，縮放成剛好鋪滿這個範圍；沒有底圖回 null */
    private fun imageShader(index: Int, left: Float, top: Float, w: Float, h: Float): Shader? {
        val shader = imageShaders[index] ?: return null
        val image = items[index].image ?: return null
        val s = maxOf(w / image.width, h / image.height)
        imageMatrix.setScale(s, s)
        imageMatrix.postTranslate(left + (w - image.width * s) / 2, top + (h - image.height * s) / 2)
        shader.setLocalMatrix(imageMatrix)
        return shader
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
            Icon.ADD -> {
                iconPaint.strokeWidth = 2.5f * scale
                canvas.drawLine(cx - s * 0.8f, cy, cx + s * 0.8f, cy, iconPaint)
                canvas.drawLine(cx, cy - s * 0.8f, cx, cy + s * 0.8f, iconPaint)
            }
            Icon.NONE -> Unit
            Icon.MORE -> for (dot in -1..1) canvas.drawCircle(cx + dot * s, cy, s * 0.28f, iconPaint)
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

    companion object {
        private const val STEP_DEGREES = 30f
        // 圓球離中間 2 格內是完整大小，再往外縮小，到 3 格剛好沒有
        private const val BALL_REACH = 1.5f
    }
}
