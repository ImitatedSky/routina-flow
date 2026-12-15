package com.routina.app.engine

import com.routina.app.model.MacroStroke
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** 錄製操作的純計算：分類、座標換算、變速。不碰 Android，方便單元測試 */

enum class StrokeKind { TAP, HOLD, SWIPE }

private const val HOLD_MS = 400L

/** 變速時點擊最短保留這麼久，再短遊戲會不認 */
private const val TAP_MIN_MS = 50L

/** 手指離起點超過 [slopPx] 算滑動；沒動但按得久算長按 */
fun MacroStroke.kind(slopPx: Float): StrokeKind {
    val p = points
    for (i in 2 until p.size - 1 step 2) {
        if (abs(p[i] - p[0]) > slopPx || abs(p[i + 1] - p[1]) > slopPx) return StrokeKind.SWIPE
    }
    return if (durationMs >= HOLD_MS) StrokeKind.HOLD else StrokeKind.TAP
}

fun MacroStroke.label(slopPx: Float): String = when (kind(slopPx)) {
    StrokeKind.TAP -> "點擊"
    StrokeKind.HOLD -> "長按 ${seconds(durationMs)} 秒"
    StrokeKind.SWIPE -> "滑動"
}

/** 毫秒 → 「1.2」這種一位小數的秒數 */
fun seconds(ms: Long): String = String.format(Locale.US, "%.1f", ms / 1000.0)

fun List<MacroStroke>.totalMs(): Long = sumOf { it.delayMs + it.durationMs }

/**
 * 把錄製時的座標換到現在的螢幕。解析度不同就等比換算；
 * 直橫方向不同換算不了，回 null。[fromW] 為 0 是舊資料，原樣回傳。
 */
fun fitStrokes(strokes: List<MacroStroke>, fromW: Int, fromH: Int, toW: Int, toH: Int): List<MacroStroke>? {
    if (fromW <= 0 || fromH <= 0 || (fromW == toW && fromH == toH)) return strokes
    if ((fromW > fromH) != (toW > toH)) return null
    val sx = toW.toFloat() / fromW
    val sy = toH.toFloat() / fromH
    return strokes.map { stroke ->
        stroke.copy(points = stroke.points.mapIndexed { i, v -> if (i % 2 == 0) v * sx else v * sy })
    }
}

/** [percent] 是速度百分比，200 = 兩倍快。等待與滑動都跟著縮放，點擊本身不縮短 */
fun MacroStroke.atSpeed(percent: Int): MacroStroke {
    if (percent == 100) return this
    val duration = if (durationMs <= TAP_MIN_MS) durationMs else max(TAP_MIN_MS, durationMs * 100 / percent)
    return copy(delayMs = delayMs * 100 / percent, durationMs = duration)
}

/**
 * 轉盤上一顆離正中間幾格。[count] 是轉盤一圈有幾顆，會繞回 -count/2 到 count/2 之間；
 * 0 表示不是轉盤，不繞。
 */
internal fun wheelOffset(raw: Float, count: Int): Float {
    if (count <= 0) return raw
    val wrapped = (raw + count / 2f).mod(count.toFloat())
    return wrapped - count / 2f
}

/** 這一顆要畫多大：離中間 [middle] 格內是 1，往外一格剩一半（露出來提示還能轉），再往外就沒了 */
internal fun wheelSize(offset: Float, middle: Float): Float =
    (middle + 1.5f - kotlin.math.abs(offset)).coerceIn(0f, 1f)

