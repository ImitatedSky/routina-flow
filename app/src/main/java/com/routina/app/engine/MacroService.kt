package com.routina.app.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.routina.app.R
import com.routina.app.data.AppSettings
import com.routina.app.data.RoutineRepository
import com.routina.app.model.Action
import com.routina.app.model.MacroStroke
import com.routina.app.model.Routine
import com.routina.app.model.Trigger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.abs

/**
 * 懸浮小白點＋錄製／重播觸控操作。
 *
 * 兩件事都放在無障礙服務裡：重播要 dispatchGesture（只有無障礙服務能送），
 * 而 TYPE_ACCESSIBILITY_OVERLAY 視窗不必另外要「顯示在上層」權限、也不必掛前景服務，
 * 服務開著小白點就在。
 *
 * 錄製的作法：蓋一層全螢幕透明視窗把手指軌跡記下來，每放開一指就讓視窗暫時不吃觸控、
 * 把同一筆手勢送回去，底下的 App 才會真的反應——錄的同時照常操作手機。
 */
class MacroService : AccessibilityService() {

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())

    private var bubble: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var menu: View? = null
    private var recorder: View? = null
    private var replaying = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loopJob: Job? = null
    private var stopChip: TextView? = null

    override fun onServiceConnected() {
        wm = getSystemService(WindowManager::class.java)
        instance = this
        refreshBubble()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        scope.cancel()
        removeView(stopChip).also { stopChip = null }
        removeView(menu).also { menu = null }
        removeView(recorder).also { recorder = null }
        removeView(bubble).also { bubble = null }
        instance = null
        super.onDestroy()
    }

    // ---------- 小白點 ----------

    /** 依設定顯示或收起小白點；錄製或重播中一律收起，免得擋到手勢 */
    fun refreshBubble() {
        val want = AppSettings.bubbleEnabled && recorder == null && !replaying && loopJob == null
        if (want && bubble == null) showBubble()
        if (!want && bubble != null) {
            removeView(bubble)
            bubble = null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        val size = dp(BUBBLE_DP)
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val params = overlayParams(size, size).apply {
            x = prefs.getInt(KEY_X, 0)
            y = prefs.getInt(KEY_Y, resources.displayMetrics.heightPixels / 3)
        }
        val view = ImageView(this).apply {
            setImageResource(R.drawable.bubble_icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(1), Color.argb(60, 0, 0, 0))
            }
            elevation = dp(4).toFloat()
            alpha = 0.9f
            contentDescription = "Routina 小白點"
        }

        val slop = ViewConfiguration.get(this).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragging = false
        view.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = params.x; startY = params.y
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        wm.updateViewLayout(view, params)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        // 放開就吸到最近的左右邊
                        val width = resources.displayMetrics.widthPixels
                        params.x = if (params.x + size / 2 < width / 2) 0 else width - size
                        params.y = params.y.coerceAtLeast(0)
                        wm.updateViewLayout(view, params)
                        prefs.edit().putInt(KEY_X, params.x).putInt(KEY_Y, params.y).apply()
                    } else {
                        showMenu()
                    }
                }
            }
            true
        }
        if (addView(view, params)) {
            bubble = view
            bubbleParams = params
        }
    }

    // ---------- 選單 ----------

    private fun showMenu() {
        if (menu != null) return
        // 錄製的操作收在「執行操作」裡，這層只列其他放進小白點的程序
        val routines = RoutineRepository.get(this).routines.value.filter { it.inBubble && macroOf(it) == null }

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        routines.forEach { routine ->
            list.addView(menuText(routine.name.ifBlank { "未命名" }, Color.BLACK) {
                closeMenu()
                RunFromOutside.run(this, routine.id)
            })
        }
        list.addView(menuText("▶  執行操作", Color.rgb(0x2E, 0x7D, 0x32)) {
            closeMenu()
            showMacroMenu()
        })
        list.addView(menuText("●  錄製操作", Color.rgb(0xD3, 0x2F, 0x2F)) {
            closeMenu()
            startRecording()
        })
        showCard(list)
    }

    /** 只有一個「重播操作」動作的程序才算錄製的操作 */
    private fun macroOf(routine: Routine): List<MacroStroke>? =
        (routine.actions.singleOrNull() as? Action.ReplayGestures)?.strokes?.takeIf { it.isNotEmpty() }

    private fun showMacroMenu() {
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val macros = RoutineRepository.get(this).routines.value.mapNotNull { r -> macroOf(r)?.let { r to it } }
        if (macros.isEmpty()) list.addView(menuText("還沒有錄製的操作", Color.GRAY, clickable = false))
        macros.forEach { (routine, strokes) ->
            list.addView(menuText(routine.name.ifBlank { "未命名" }, Color.BLACK) {
                closeMenu()
                showRunPanel(routine, strokes)
            })
        }
        showCard(list)
    }

    /** 執行前的設定：跑幾次（或一直循環）、每輪間隔；上次的設定會記住 */
    private fun showRunPanel(routine: Routine, strokes: List<MacroStroke>) {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedTimes = prefs.getInt(KEY_TIMES + routine.id, 1)
        var forever = savedTimes == 0
        var count = savedTimes.coerceAtLeast(1)
        var gapSec = prefs.getInt(KEY_GAP + routine.id, 0)

        val countText = stepValue()
        val gapText = stepValue()
        val foreverRow = menuText("", Color.BLACK)
        fun refresh() {
            countText.text = if (forever) "∞" else "$count"
            gapText.text = "$gapSec 秒"
            foreverRow.text = if (forever) "✓  循環到按停止" else "　  循環到按停止"
        }
        foreverRow.setOnClickListener { forever = !forever; refresh() }
        refresh()

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(menuText("✎  " + routine.name.ifBlank { "未命名" }, Color.GRAY) {
            closeMenu()
            showRenamePanel(routine)
        })
        list.addView(stepper("次數", countText) { d ->
            forever = false
            count = (count + d).coerceIn(1, 999)
            refresh()
        })
        list.addView(foreverRow)
        list.addView(stepper("每輪間隔", gapText) { d ->
            gapSec = (gapSec + d).coerceIn(0, 600)
            refresh()
        })
        list.addView(menuText("▶  開始", Color.rgb(0x2E, 0x7D, 0x32)) {
            val times = if (forever) 0 else count
            prefs.edit().putInt(KEY_TIMES + routine.id, times).putInt(KEY_GAP + routine.id, gapSec).apply()
            closeMenu()
            startLoop(strokes, times, gapSec * 1000L)
        })
        val delete = menuText("刪除", Color.rgb(0xD3, 0x2F, 0x2F))
        var confirming = false
        delete.setOnClickListener {
            if (!confirming) {
                confirming = true
                delete.text = "再點一次確定刪除"
            } else {
                prefs.edit().remove(KEY_TIMES + routine.id).remove(KEY_GAP + routine.id).apply()
                RoutineManager.delete(this, routine.id)
                closeMenu()
            }
        }
        list.addView(delete)
        showCard(list)
    }

    /** 改名；存好回到執行面板。點卡片外面就是不改 */
    private fun showRenamePanel(routine: Routine) {
        val input = EditText(this).apply {
            setText(routine.name)
            setTextColor(Color.BLACK)
            textSize = 16f
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_DONE
            selectAll()
        }
        val save = {
            val name = input.text.toString().trim()
            // 程序可能在 App 裡改過，拿最新的那份來改名
            val latest = RoutineRepository.get(this).routines.value.find { it.id == routine.id } ?: routine
            val renamed = if (name.isEmpty()) latest else latest.copy(name = name)
            if (renamed != latest) RoutineManager.save(this, renamed)
            closeMenu()
            macroOf(renamed)?.let { showRunPanel(renamed, it) }
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) save()
            true
        }
        // 這個視窗拿得到焦點，返回鍵會送進來
        input.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) closeMenu()
            keyCode == KeyEvent.KEYCODE_BACK
        }

        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        list.addView(menuText("名稱", Color.GRAY, clickable = false))
        list.addView(
            input,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(16)
                rightMargin = dp(16)
            }
        )
        list.addView(menuText("儲存", Color.rgb(0x2E, 0x7D, 0x32)) { save() })
        showCard(list, withKeyboard = true)
        input.requestFocus()
    }

    /** 一列「標籤　−　值　+」；點一下 ±1，長按 ±10 */
    private fun stepper(label: String, value: TextView, onStep: (Int) -> Unit) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(20), dp(4), dp(8), dp(4))
        addView(
            TextView(context).apply {
                text = label
                setTextColor(Color.BLACK)
                textSize = 16f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        addView(stepButton("−") { onStep(-it) })
        addView(value, LinearLayout.LayoutParams(dp(60), LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(stepButton("+") { onStep(it) })
    }

    private fun stepValue() = TextView(this).apply {
        setTextColor(Color.BLACK)
        textSize = 16f
        gravity = Gravity.CENTER
    }

    private fun stepButton(text: String, onStep: (Int) -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(Color.BLACK)
        textSize = 22f
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        setOnClickListener { onStep(1) }
        setOnLongClickListener { onStep(10); true }
    }

    private fun showCard(list: LinearLayout, withKeyboard: Boolean = false) {
        val card = ScrollView(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(16).toFloat()
            }
            elevation = dp(8).toFloat()
            // 點到卡片空白處不要關掉選單
            isClickable = true
            addView(list)
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(60, 0, 0, 0))
            setOnClickListener { closeMenu() }
            val maxHeight = resources.displayMetrics.heightPixels * 2 / 3
            // 要打字時卡片靠上放，才不會被鍵盤蓋住
            val cardParams = FrameLayout.LayoutParams(
                dp(260),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                if (withKeyboard) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
            )
            if (withKeyboard) cardParams.topMargin = resources.displayMetrics.heightPixels / 6
            addView(card, cardParams)
            card.post {
                if (card.height > maxHeight) {
                    card.layoutParams = (card.layoutParams as FrameLayout.LayoutParams).apply { height = maxHeight }
                }
            }
        }
        val params = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        if (withKeyboard) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        }
        if (addView(root, params)) menu = root
    }

    private fun closeMenu() {
        removeView(menu)
        menu = null
    }

    private fun menuText(text: String, color: Int, clickable: Boolean = true, onClick: () -> Unit = {}) =
        TextView(this).apply {
            this.text = text
            setTextColor(color)
            textSize = if (clickable) 16f else 13f
            setPadding(dp(20), dp(14), dp(20), dp(14))
            if (clickable) setOnClickListener { onClick() }
        }

    // ---------- 錄製 ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun startRecording() {
        if (recorder != null) return
        val strokes = mutableListOf<MacroStroke>()
        val points = ArrayList<Float>()
        var downAt = 0L
        var lastUpAt = SystemClock.uptimeMillis()
        val params = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)

        val root = FrameLayout(this).apply { setBackgroundColor(Color.argb(28, 0xD3, 0x2F, 0x2F)) }
        val stop = TextView(this).apply {
            text = "■  停止錄製"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(0xD3, 0x2F, 0x2F))
                cornerRadius = dp(20).toFloat()
            }
            setOnClickListener { finishRecording(strokes) }
        }
        root.addView(
            stop,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(56) }
        )

        // 只錄第一根手指；其餘手指與被取消的手勢都不算
        root.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = e.eventTime
                    points.clear()
                    points += e.rawX; points += e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    points += e.rawX; points += e.rawY
                }
                MotionEvent.ACTION_UP -> {
                    val stroke = MacroStroke(
                        // 第一筆的等待是「按下錄製到開始操作」，重播時不必照等
                        delayMs = if (strokes.isEmpty()) FIRST_DELAY_MS else downAt - lastUpAt,
                        durationMs = (e.eventTime - downAt).coerceAtLeast(1),
                        points = points.toList()
                    )
                    strokes += stroke
                    lastUpAt = e.eventTime
                    passThrough(root, params, stroke)
                }
            }
            true
        }

        if (addView(root, params)) {
            recorder = root
            refreshBubble()
        }
    }

    /** 讓錄製層暫時不吃觸控，把剛錄的手勢送給底下的 App，送完再恢復 */
    private fun passThrough(root: View, params: WindowManager.LayoutParams, stroke: MacroStroke) {
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { wm.updateViewLayout(root, params) }
        val restore = {
            if (recorder === root) {
                params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                runCatching { wm.updateViewLayout(root, params) }
            }
        }
        // 視窗旗標是非同步生效的，稍等一下再送，手勢才不會又打回錄製層
        handler.postDelayed({
            val sent = runCatching {
                dispatchGesture(buildGesture(stroke), object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) = restore()
                    override fun onCancelled(gestureDescription: GestureDescription?) = restore()
                }, null)
            }.getOrDefault(false)
            if (!sent) restore()
        }, PASS_THROUGH_DELAY_MS)
    }

    private fun finishRecording(strokes: List<MacroStroke>) {
        removeView(recorder)
        recorder = null
        refreshBubble()
        if (strokes.isEmpty()) {
            Toast.makeText(this, "沒有錄到任何操作", Toast.LENGTH_SHORT).show()
            return
        }
        val routine = Routine(
            name = "錄製操作 " + SimpleDateFormat("MM/dd HH:mm", Locale.TAIWAN).format(Date()),
            trigger = Trigger.Manual,
            actions = listOf(Action.ReplayGestures(strokes)),
            inBubble = true
        )
        RoutineManager.save(this, routine)
        // 已經存好了；接著讓使用者取名，不取就用預設名
        showRenamePanel(routine)
    }

    // ---------- 重播 ----------

    private fun startLoop(strokes: List<MacroStroke>, times: Int, gapMs: Long) {
        if (loopJob != null) return
        loopJob = scope.launch {
            try {
                var round = 0
                while (times == 0 || round < times) {
                    round++
                    showStopChip(if (times == 0) "■  停止（第 $round 輪）" else "■  停止（$round/$times）")
                    // 切畫面時系統偶爾會取消手勢；循環時跳過這輪繼續，不整個停掉
                    try {
                        play(strokes)
                    } catch (e: IllegalStateException) {
                        delay(FIRST_DELAY_MS)
                    }
                    if (times == 0 || round < times) delay(gapMs)
                }
            } finally {
                removeView(stopChip)
                stopChip = null
                loopJob = null
                refreshBubble()
            }
        }
    }

    /** 停止鈕放在小白點原本的位置——那是使用者自己挑的、不擋操作的地方 */
    private fun showStopChip(text: String) {
        stopChip?.let { it.text = text; return }
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val onRight = prefs.getInt(KEY_X, 0) > resources.displayMetrics.widthPixels / 2
        val params = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or (if (onRight) Gravity.END else Gravity.START)
            y = prefs.getInt(KEY_Y, resources.displayMetrics.heightPixels / 3)
        }
        val chip = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(0xD3, 0x2F, 0x2F))
                cornerRadius = dp(20).toFloat()
            }
            setOnClickListener { loopJob?.cancel() }
        }
        if (addView(chip, params)) stopChip = chip
    }

    /** 依序送出每一筆手勢；送不出或被系統取消就丟例外，由執行器記成失敗 */
    suspend fun play(strokes: List<MacroStroke>) {
        withContext(Dispatchers.Main) {
            closeMenu()
            replaying = true
            refreshBubble()
        }
        try {
            strokes.forEachIndexed { i, stroke ->
                delay(stroke.delayMs.coerceAtLeast(0))
                check(dispatch(stroke)) { "第 ${i + 1} 筆手勢被系統取消" }
            }
        } finally {
            // 被取消時也要把小白點放回來；沒有 NonCancellable 這段根本不會跑
            withContext(NonCancellable + Dispatchers.Main) {
                replaying = false
                refreshBubble()
            }
        }
    }

    private suspend fun dispatch(stroke: MacroStroke): Boolean = suspendCancellableCoroutine { cont ->
        val sent = dispatchGesture(buildGesture(stroke), object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                if (cont.isActive) cont.resume(false)
            }
        }, null)
        if (!sent && cont.isActive) cont.resume(false)
    }

    // ---------- 共用 ----------

    private fun overlayParams(width: Int, height: Int) = WindowManager.LayoutParams(
        width,
        height,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun addView(view: View, params: WindowManager.LayoutParams): Boolean =
        runCatching { wm.addView(view, params) }.isSuccess

    private fun removeView(view: View?) {
        view?.let { runCatching { wm.removeView(it) } }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        /** 服務連線中才有值；Compose 讀得到，設定頁會跟著開關狀態變 */
        var instance by mutableStateOf<MacroService?>(null)
            private set

        private const val PREFS = "routina_bubble"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"
        private const val KEY_TIMES = "times_"
        private const val KEY_GAP = "gap_"
        private const val BUBBLE_DP = 44
        private const val FIRST_DELAY_MS = 300L
        private const val PASS_THROUGH_DELAY_MS = 40L

        /** 錄到的軌跡 → 系統手勢。座標不可為負，時間不可超過系統上限 */
        fun buildGesture(stroke: MacroStroke): GestureDescription {
            val p = stroke.points.map { it.coerceAtLeast(0f) }
            val path = Path().apply {
                moveTo(p.getOrElse(0) { 0f }, p.getOrElse(1) { 0f })
                for (i in 2 until p.size - 1 step 2) lineTo(p[i], p[i + 1])
            }
            val duration = stroke.durationMs.coerceIn(1, GestureDescription.getMaxGestureDuration())
            return GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
                .build()
        }
    }
}
