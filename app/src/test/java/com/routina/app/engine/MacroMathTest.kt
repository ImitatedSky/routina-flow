package com.routina.app.engine

import com.routina.app.model.MacroStroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class MacroMathTest {

    private val tap = MacroStroke(delayMs = 1000, durationMs = 40, points = listOf(100f, 200f))
    private val hold = MacroStroke(delayMs = 0, durationMs = 900, points = listOf(100f, 200f, 102f, 201f))
    private val swipe = MacroStroke(delayMs = 500, durationMs = 300, points = listOf(100f, 200f, 400f, 200f))

    @Test
    fun kindTellsTapHoldAndSwipeApart() {
        assertEquals(StrokeKind.TAP, tap.kind(16f))
        assertEquals(StrokeKind.HOLD, hold.kind(16f))
        assertEquals(StrokeKind.SWIPE, swipe.kind(16f))
        assertEquals("長按 0.9 秒", hold.label(16f))
    }

    @Test
    fun fitKeepsOldOrSameSizeRecordingsUntouched() {
        val strokes = listOf(tap)
        assertSame(strokes, fitStrokes(strokes, 0, 0, 1080, 1920))
        assertSame(strokes, fitStrokes(strokes, 1080, 1920, 1080, 1920))
    }

    @Test
    fun fitScalesToAnotherResolution() {
        val fitted = fitStrokes(listOf(tap), 1080, 1920, 540, 960)!!
        assertEquals(listOf(50f, 100f), fitted.single().points)
    }

    @Test
    fun fitRefusesOtherOrientation() {
        assertNull(fitStrokes(listOf(tap), 1080, 1920, 1920, 1080))
    }

    @Test
    fun speedScalesWaitsAndSwipesButNotTaps() {
        assertEquals(tap.copy(delayMs = 500), tap.atSpeed(200))
        assertEquals(swipe.copy(delayMs = 250, durationMs = 150), swipe.atSpeed(200))
        assertEquals(swipe.copy(delayMs = 1000, durationMs = 600), swipe.atSpeed(50))
        assertSame(tap, tap.atSpeed(100))
    }

    @Test
    fun totalAddsWaitsAndDurations() {
        assertEquals(1840L, listOf(tap, swipe).totalMs())
    }

    @Test
    fun wheelWrapsAroundAndHidesTheFarSide() {
        // 6 顆的轉盤：往下數第 5 格其實是往上 1 格
        assertEquals(-1f, wheelOffset(5f, 6), 0.001f)
        assertEquals(2f, wheelOffset(2f, 6), 0.001f)
        // 不是轉盤就不繞
        assertEquals(5f, wheelOffset(5f, 0), 0.001f)
        // 中間 4 顆（離中心 1.5 格內）完整，外面一格剩一半，再外面看不到
        assertEquals(1f, wheelSize(1.5f, 1.5f), 0.001f)
        assertEquals(0.5f, wheelSize(-2.5f, 1.5f), 0.001f)
        assertEquals(0f, wheelSize(3f, 1.5f), 0.001f)
    }
}
