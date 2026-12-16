package com.routina.app.engine

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.Point
import android.os.Build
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
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.compose.ui.graphics.toArgb
import com.routina.app.data.AppSettings
import com.routina.app.data.OpenTarget
import com.routina.app.data.RoutineImages
import com.routina.app.ui.theme.routineAccent
import com.routina.app.data.RoutineRepository
import com.routina.app.model.Action
import com.routina.app.model.MacroStroke
import com.routina.app.model.Routine
import com.routina.app.model.Trigger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.abs

/** 一支錄製操作的執行設定。[times] 為 0 代表循環到按停止；[speed] 是百分比 */
data class MacroRun(val times: Int = 1, val gapSec: Int = 0, val speed: Int = 100)

/**
 * 懸浮 Dot＋錄製／重播觸控操作。
 *
 * 兩件事都放在無障礙服務裡：重播要 dispatchGesture（只有無障礙服務能送），
 * 而 TYPE_ACCESSIBILITY_OVERLAY 視窗不必另外要「顯示在上層」權限、也不必掛前景服務，
 * 服務開著 Dot 就在。
 *
 * 錄製的作法：蓋一層全螢幕透明視窗把手指軌跡記下來，每放開一指就讓視窗暫時不吃觸控、
 * 把同一筆手勢送回去，底下的 App 才會真的反應——錄的同時照常操作手機。
 *
 * 畫面分工：放射選單在 [BubbleMenuView]，清單與設定面板在 [MacroPanels]，這裡管視窗、錄製與重播。
 */
class MacroService : AccessibilityService() {

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val panels by lazy { MacroPanels(this) }

    private var bubble: View? = null
    private var menu: View? = null
    private var recorder: RecorderView? = null
    private var pill: View? = null
    private var pillStatus: TextView? = null
    private var pauseButton: TextView? = null
    private var countdown: TextView? = null

    private var playJob: Job? = null
    private val paused = MutableStateFlow(false)
    // 手指正按著控制條拖：這時送手勢會把拖曳取消掉，先等放開
    private val draggingPill = MutableStateFlow(false)
    private var stoppedByUser = false
    private var stoppedByTouch = false
    // 這個時間點之前螢幕上的觸碰是我們自己重播的手勢（或還在倒數），不算使用者碰螢幕
    private var ownTouchUntil = 0L
    private var progress = ""
    private var lastSize = 0 to 0

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = stopPlay()
    }

    internal val touchSlop: Float by lazy { ViewConfiguration.get(this).scaledTouchSlop.toFloat() }

    override fun onServiceConnected() {
        wm = getSystemService(WindowManager::class.java)
        lastSize = screenSize()
        ContextCompat.registerReceiver(
            this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED
        )
        instance = this
        refreshBubble()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    /** 音量下鍵＝停止：重播或錄製中才攔，平常照舊調音量 */
    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) return false
        val busy = playJob != null || recorder != null
        if (busy && event.action == KeyEvent.ACTION_DOWN) {
            if (playJob != null) stopPlay() else finishRecording()
        }
        return busy
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val size = screenSize()
        if (size == lastSize) return
        lastSize = size
        // 螢幕轉向後座標全變了：進行中的事都收掉，Dot 重新吸邊
        closeMenu()
        finishRecording()
        stopPlay()
        removeView(bubble)
        bubble = null
        refreshBubble()
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { unregisterReceiver(screenOff) }
        listOf(pill, countdown, menu, recorder, bubble).forEach { removeView(it) }
        instance = null
        super.onDestroy()
    }

    // ---------- Dot ----------

    /** 依設定顯示或收起 Dot；錄製或重播中一律收起，位置讓給控制條 */
    fun refreshBubble() {
        val want = AppSettings.bubbleEnabled && recorder == null && playJob == null
        if (want && bubble == null) showBubble()
        if (!want && bubble != null) {
            removeView(bubble)
            bubble = null
        }
    }

    /** 設定頁改了形狀、大小、透明度或圖示：整顆重畫 */
    fun restyleBubble() {
        closeMenu()
        removeView(bubble)
        bubble = null
        refreshBubble()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        val size = dp(AppSettings.bubbleSize)
        val metrics = resources.displayMetrics
        val params = overlayParams(size, size).apply {
            x = if (bubbleOnRight()) metrics.widthPixels - size else 0
            y = bubbleY().coerceIn(0, (metrics.heightPixels - size).coerceAtLeast(0))
        }
        val view = ImageView(this).apply {
            setImageDrawable(BubbleDrawable(dp(1).toFloat()))
            alpha = AppSettings.bubbleOpacity / 100f
            contentDescription = "Routina Dot"
        }

        // 拖＝搬位置；點一下＝開選單；有設定的話，點兩下＝做設定的那件事
        var waitingSecondTap = false
        val singleTap = Runnable {
            waitingSecondTap = false
            openRadial()
        }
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
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) dragging = true
                    if (dragging) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        runCatching { wm.updateViewLayout(view, params) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        // 放開就吸到最近的左右邊
                        val width = resources.displayMetrics.widthPixels
                        params.x = if (params.x + size / 2 < width / 2) 0 else width - size
                        params.y = params.y.coerceIn(0, (resources.displayMetrics.heightPixels - size).coerceAtLeast(0))
                        runCatching { wm.updateViewLayout(view, params) }
                        prefs.edit().putInt(KEY_X, params.x).putInt(KEY_Y, params.y).apply()
                    } else if (e.actionMasked == MotionEvent.ACTION_UP) {
                        val doubleTap = AppSettings.dotDoubleTap
                        when {
                            // 沒設定點兩下就不用等，點了馬上開
                            !isLiveShortcut(doubleTap) -> openRadial()
                            waitingSecondTap -> {
                                handler.removeCallbacks(singleTap)
                                waitingSecondTap = false
                                runShortcut(doubleTap)
                            }
                            else -> {
                                waitingSecondTap = true
                                handler.postDelayed(singleTap, ViewConfiguration.getDoubleTapTimeout().toLong())
                            }
                        }
                    }
                }
            }
            true
        }
        if (addView(view, params)) {
            bubble = view
        }
    }

    private fun bubbleOnRight() = prefs.getInt(KEY_X, 0) > 0

    private fun bubbleY() = prefs.getInt(KEY_Y, resources.displayMetrics.heightPixels / 3)

    // ---------- 選單 ----------

    /** 放射選單：最上面一顆小「+」加快捷，接著是加進來的快捷，最後固定是操作、Flow、… */
    private fun openRadial() {
        if (menu != null || bubble == null) return
        // 第一次先講怎麼用，看完才開選單
        if (!prefs.getBoolean(KEY_GUIDE_SEEN, false)) {
            prefs.edit().putBoolean(KEY_GUIDE_SEEN, true).apply()
            panels.showGuide()
            return
        }
        val shortcuts = liveShortcuts()
        val items = listOf(BubbleMenuView.Item("", MacroUi.MUTED, BubbleMenuView.Icon.ADD)) +
            shortcuts.map { shortcutItem(it) } + listOf(
            BubbleMenuView.Item("操作", MacroUi.SLATE, BubbleMenuView.Icon.PLAY),
            BubbleMenuView.Item("Flow", MacroUi.YELLOW_DEEP, BubbleMenuView.Icon.APP),
            BubbleMenuView.Item("", MacroUi.MUTED, BubbleMenuView.Icon.MORE)
        )
        // 第 1 顆是「+」，後面接快捷，所以快捷是第 1 ～ shortcuts.size 顆
        val shortcutAt = { index: Int -> shortcuts.getOrNull(index - 1) }
        // 長按快捷是整理它（移除、換位置）；長按「操作」「Flow」是到 App 裡管理它們的那一頁
        val onLongPick: (Int) -> Unit = { index ->
            val shortcut = shortcutAt(index)
            if (shortcut != null) {
                openShortcutOptions(shortcut)
            } else when (items[index].icon) {
                BubbleMenuView.Icon.PLAY -> {
                    closeMenu()
                    openApp(OpenTarget.Page.MACROS)
                }
                BubbleMenuView.Icon.APP -> {
                    closeMenu()
                    openApp(OpenTarget.Page.PROGRAMS)
                }
                // 其他幾顆沒有長按的功能：選單留著，放開時照點一下處理
                else -> Unit
            }
        }
        showFan(items, onLongPick = onLongPick, startAtEnd = AppSettings.dotMenuFromBottom) { index ->
            val shortcut = shortcutAt(index)
            if (shortcut != null) runShortcut(shortcut) else when (items[index].icon) {
                BubbleMenuView.Icon.ADD -> openShortcutPicker()
                BubbleMenuView.Icon.PLAY -> openMacroWheel()
                BubbleMenuView.Icon.APP -> openRoutineWheel()
                BubbleMenuView.Icon.MORE -> openApp(OpenTarget.Page.DOT_SETTINGS)
                else -> Unit
            }
        }
    }

    // ---------- 快捷 ----------

    /** 還有效的快捷；指到的程序被刪掉的不算 */
    private fun liveShortcuts() = AppSettings.dotShortcuts.filter { isLiveShortcut(it) }

    private fun isLiveShortcut(key: String) =
        if (key.startsWith("r:")) routine(key.drop(2)) != null else key in GLOBAL_SHORTCUTS

    private fun shortcutItem(key: String): BubbleMenuView.Item {
        val target = routine(key.drop(2))
        return when {
            target == null -> BubbleMenuView.Item(GLOBAL_SHORTCUTS.getValue(key).first, MacroUi.SAGE, BubbleMenuView.Icon.NONE)
            macroOf(target) != null -> blockItem(target, BubbleMenuView.Icon.PLAY)
            else -> blockItem(target, BubbleMenuView.Icon.NONE)
        }
    }

    /** 快捷點了就做，不再多問一層 */
    private fun runShortcut(key: String) {
        val global = GLOBAL_SHORTCUTS[key]
        if (global != null) {
            // 等選單收掉再做，不然截圖會把選單拍進去
            handler.postDelayed({ performGlobalAction(global.second) }, 250)
            return
        }
        val target = routine(key.drop(2)) ?: return
        if (macroOf(target) != null) startMacro(target) else RunFromOutside.run(this, target.id)
    }

    /** 「+」：先選哪一類（手機功能、操作、程序），再從那一類還沒加的裡面點一個加到主選單 */
    private fun openShortcutPicker() {
        val added = AppSettings.dotShortcuts
        val (macros, programs) = RoutineRepository.get(this).routines.value.partition { macroOf(it) != null }
        val groups = listOf(
            BubbleMenuView.Item("手機功能", MacroUi.SAGE, BubbleMenuView.Icon.NONE) to GLOBAL_SHORTCUTS.keys.toList(),
            BubbleMenuView.Item("操作", MacroUi.SLATE, BubbleMenuView.Icon.PLAY) to macros.map { "r:${it.id}" },
            BubbleMenuView.Item("程序", MacroUi.YELLOW_DEEP, BubbleMenuView.Icon.NONE) to programs.map { "r:${it.id}" }
        ).map { (item, keys) -> item to keys.filter { it !in added } }.filter { it.second.isNotEmpty() }
        if (groups.isEmpty()) return toast("沒有可以加的了")
        showFan(groups.map { it.first }, bars = true) { group ->
            val keys = groups[group].second
            showFan(keys.map { shortcutItem(it) }, bars = true) { index ->
                AppSettings.setDotShortcuts(this, added + keys[index])
                openMenu()
            }
        }
    }

    /** 長按一顆快捷：移除，或跟前後那顆換位置 */
    private fun openShortcutOptions(key: String) {
        closeMenu()
        val all = AppSettings.dotShortcuts
        val at = all.indexOf(key)
        val options = buildList {
            add("移除" to (all - key))
            if (at > 0) add("往上移" to all.toMutableList().apply { add(at - 1, removeAt(at)) })
            if (at < all.lastIndex) add("往下移" to all.toMutableList().apply { add(at + 1, removeAt(at)) })
        }
        val items = options.mapIndexed { i, option ->
            BubbleMenuView.Item(option.first, if (i == 0) MacroUi.TERRA else MacroUi.SLATE, BubbleMenuView.Icon.NONE)
        }
        showFan(items, bars = true) { index ->
            AppSettings.setDotShortcuts(this, options[index].second)
            openMenu()
        }
    }

    /** 第一條是「錄製」，接著是錄好的操作；多了就上下滑。點一個操作進執行設定 */
    internal fun openMacroWheel() {
        closeMenu()
        val macros = RoutineRepository.get(this).routines.value.filter { macroOf(it) != null }
        val items = listOf(BubbleMenuView.Item("錄製", MacroUi.TERRA, BubbleMenuView.Icon.RECORD)) +
            macros.map { blockItem(it, BubbleMenuView.Icon.NONE) }
        showFan(items, bars = AppSettings.macroTextList) { index ->
            if (index == 0) startRecording() else panels.showRunPanel(macros[index - 1].id)
        }
    }

    private fun openRoutineWheel() {
        closeMenu()
        val routines = RoutineRepository.get(this).routines.value.filter { macroOf(it) == null }
        if (routines.isEmpty()) return toast("Flow 裡還沒有例行程序")
        // 清單裡每一顆都是同一種東西，不用每顆都畫一樣的圖示，只放名字
        val items = routines.map { blockItem(it, BubbleMenuView.Icon.NONE) }
        showFan(items, bars = AppSettings.macroTextList) { index -> RunFromOutside.run(this, routines[index].id) }
    }

    /** 清單裡的一顆／一條，底色或底圖跟 Flow 首頁那個程序的方塊一樣 */
    private fun blockItem(routine: Routine, icon: BubbleMenuView.Icon) = BubbleMenuView.Item(
        routine.name.ifBlank { "未命名" }, routineAccent(routine).toArgb(), icon, RoutineImages.get(routine.id)
    )

    private fun showFan(
        items: List<BubbleMenuView.Item>,
        bars: Boolean = false,
        onLongPick: ((Int) -> Unit)? = null,
        startAtEnd: Boolean = false,
        onPick: (Int) -> Unit
    ) {
        // 用 Dot 實際畫在螢幕上的位置，不靠存下來的座標
        val at = IntArray(2)
        (bubble ?: return).getLocationOnScreen(at)
        val half = dp(AppSettings.bubbleSize) / 2f
        val view = BubbleMenuView(
            this, at[0] + half, at[1] + half, items, bars,
            onPick = { index ->
                closeMenu()
                onPick(index)
            },
            onLongPick = onLongPick,
            startAtEnd = startAtEnd,
            onDismiss = { closeMenu() }
        )
        val window = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        if (addView(view, window)) menu = view
    }

    private fun openApp(page: OpenTarget.Page) {
        val intent = packageManager.getLaunchIntentForPackage(packageName) ?: return
        OpenTarget.page = page
        // 沒開成功就不要留著，不然下次自己開 App 會被帶到那一頁
        runCatching { startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { OpenTarget.page = null }
    }

    /** 給說明卡的「知道了」用：關掉說明，直接把選單打開 */
    internal fun openMenu() {
        closeMenu()
        openRadial()
    }

    /** 用一張置中的卡片當選單；[marker] 是要在螢幕上標出來的位置，卡片會避開它 */
    internal fun showCard(content: View, withKeyboard: Boolean = false, marker: Pair<Float, Float>? = null) {
        closeMenu()
        val height = resources.displayMetrics.heightPixels
        val card = ScrollView(this).apply {
            background = roundedBg(MacroUi.CREAM, dp(20).toFloat())
            elevation = dp(8).toFloat()
            // 點到卡片空白處不要關掉選單
            isClickable = true
            setPadding(0, dp(8), 0, dp(8))
            addView(content)
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(70, 0, 0, 0))
            setOnClickListener { closeMenu() }
            // 要打字時靠上放才不會被鍵盤蓋住；要標位置時放到另一半邊
            val gravity = when {
                withKeyboard -> Gravity.TOP
                marker == null -> Gravity.CENTER_VERTICAL
                marker.second < height / 2 -> Gravity.BOTTOM
                else -> Gravity.TOP
            }
            val cardParams = FrameLayout.LayoutParams(
                dp(CARD_DP), FrameLayout.LayoutParams.WRAP_CONTENT, gravity or Gravity.CENTER_HORIZONTAL
            )
            if (withKeyboard) cardParams.topMargin = height / 6
            if (marker != null) {
                cardParams.topMargin = dp(48)
                cardParams.bottomMargin = dp(48)
                val r = dp(18)
                val dot = View(context).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.argb(120, 0xDC, 0x90, 0x72))
                        setStroke(dp(3), Color.WHITE)
                    }
                }
                addView(dot, FrameLayout.LayoutParams(r * 2, r * 2).apply {
                    leftMargin = marker.first.toInt() - r
                    topMargin = marker.second.toInt() - r
                })
            }
            addView(card, cardParams)
            val maxHeight = height * 2 / 3
            card.post {
                if (card.height > maxHeight) {
                    card.layoutParams = (card.layoutParams as FrameLayout.LayoutParams).apply { this.height = maxHeight }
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

    internal fun closeMenu() {
        removeView(menu)
        menu = null
    }

    // ---------- 給面板用的資料 ----------

    internal fun routine(id: String): Routine? = RoutineRepository.get(this).routines.value.find { it.id == id }

    internal fun runSettings(id: String) = MacroRun(
        times = prefs.getInt(KEY_TIMES + id, 1),
        gapSec = prefs.getInt(KEY_GAP + id, 0),
        speed = prefs.getInt(KEY_SPEED + id, 100)
    )

    internal fun saveRunSettings(id: String, run: MacroRun) {
        prefs.edit()
            .putInt(KEY_TIMES + id, run.times)
            .putInt(KEY_GAP + id, run.gapSec)
            .putInt(KEY_SPEED + id, run.speed)
            .apply()
    }

    internal fun clearRunSettings(id: String) {
        prefs.edit().remove(KEY_TIMES + id).remove(KEY_GAP + id).remove(KEY_SPEED + id).apply()
    }

    internal fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    // ---------- 錄製 ----------

    /** 錄製層：吃下所有觸控，並把最近幾筆的落點畫出來，看得到錄了什麼 */
    private inner class RecorderView : FrameLayout(this@MacroService) {
        val strokes = mutableListOf<MacroStroke>()
        var size = 0 to 0
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val trail = Path()

        init {
            setWillNotDraw(false)
            setBackgroundColor(Color.argb(22, 0xDC, 0x90, 0x72))
        }

        override fun onDraw(canvas: Canvas) {
            val from = (strokes.size - SHOWN_MARKS).coerceAtLeast(0)
            for (i in from until strokes.size) {
                val p = strokes[i].points
                if (p.size < 2) continue
                paint.color = Color.argb(170, 0xDC, 0x90, 0x72)
                if (p.size > 2) {
                    trail.rewind()
                    trail.moveTo(p[0], p[1])
                    for (j in 2 until p.size - 1 step 2) trail.lineTo(p[j], p[j + 1])
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = dp(4).toFloat()
                    canvas.drawPath(trail, paint)
                    paint.style = Paint.Style.FILL
                }
                canvas.drawCircle(p[0], p[1], dp(14).toFloat(), paint)
                paint.color = Color.WHITE
                paint.textSize = dp(13).toFloat()
                paint.textAlign = Paint.Align.CENTER
                canvas.drawText("${i + 1}", p[0], p[1] + dp(5), paint)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun startRecording() {
        if (recorder != null || playJob != null) return
        val points = ArrayList<Float>()
        var downAt = 0L
        var lastUpAt = SystemClock.uptimeMillis()
        val params = overlayParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)

        val root = RecorderView()
        val status = TextView(this).apply { text = "●  錄製中" }
        val recordPill = controlPill(status, pillButton("完成", MacroUi.TERRA) { finishRecording() })
        var pillX = 0f
        var pillY = 0f
        dragBy(status, onStart = { pillX = recordPill.x; pillY = recordPill.y }) { dx, dy ->
            recordPill.x = (pillX + dx).coerceIn(0f, (root.width - recordPill.width).toFloat())
            recordPill.y = (pillY + dy).coerceIn(0f, (root.height - recordPill.height).toFloat())
        }
        root.addView(
            recordPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or (if (bubbleOnRight()) Gravity.END else Gravity.START)
            ).apply { topMargin = bubbleY() }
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
                        delayMs = if (root.strokes.isEmpty()) FIRST_DELAY_MS else downAt - lastUpAt,
                        durationMs = (e.eventTime - downAt).coerceAtLeast(1),
                        points = points.toList()
                    )
                    root.strokes += stroke
                    lastUpAt = e.eventTime
                    status.text = "●  錄製中　${root.strokes.size}"
                    root.invalidate()
                    passThrough(root, params, stroke)
                }
            }
            true
        }

        if (addView(root, params)) {
            root.size = screenSize()
            recorder = root
            refreshBubble()
            // 頭幾次錄製才提示，之後就不囉嗦
            val shown = prefs.getInt(KEY_RECORD_HINTS, 0)
            if (shown < 3) {
                prefs.edit().putInt(KEY_RECORD_HINTS, shown + 1).apply()
                showHint("照平常操作就會錄下來，按「完成」或音量下鍵結束")
            }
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

    /** 存成一支手動程序，接著讓使用者取名；不取就用預設名 */
    private fun finishRecording() {
        val root = recorder ?: return
        removeView(root)
        recorder = null
        refreshBubble()
        if (root.strokes.isEmpty()) {
            toast("沒有錄到任何操作")
            return
        }
        val routine = Routine(
            name = nextMacroName(),
            trigger = Trigger.Manual,
            actions = listOf(Action.ReplayGestures(root.strokes.toList(), root.size.first, root.size.second))
        )
        RoutineManager.save(this, routine)
        panels.showRename(routine.id)
    }

    /** 預設名「操作 1、操作 2…」：短，放射選單的圓圈裡放得下 */
    private fun nextMacroName(): String {
        val names = RoutineRepository.get(this).routines.value.map { it.name }
        var n = 1
        while ("操作 $n" in names) n++
        return "操作 $n"
    }

    // ---------- 重播 ----------

    private class MacroStopped : IllegalStateException("已手動停止")

    /** 從 Dot 執行：用這支操作存好的次數、間隔、速度，先倒數再開始 */
    internal fun startMacro(routine: Routine) {
        val action = macroOf(routine) ?: return
        scope.launch {
            try {
                play(action, runSettings(routine.id), countdown = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: MacroStopped) {
                // 自己按的停止，不必再提示
            } catch (e: IllegalStateException) {
                toast(e.message ?: "重播失敗")
            }
        }
    }

    /**
     * 重播一段操作，跑完才返回。使用者按停止、螢幕方向不對、或被打斷到停下來時丟例外，
     * 由執行器記成失敗。重播期間 Dot 的位置會換成「暫停｜停止」控制條，音量下鍵也能停。
     */
    suspend fun play(action: Action.ReplayGestures, run: MacroRun = MacroRun(), countdown: Boolean = false) {
        withContext(Dispatchers.Main) {
            check(playJob == null && recorder == null) { "已經有操作在錄製或重播" }
            val (width, height) = screenSize()
            val fitted = checkNotNull(fitStrokes(action.strokes, action.screenW, action.screenH, width, height)) {
                "錄的時候螢幕方向不一樣，把螢幕轉回去再執行"
            }
            val strokes = fitted.map { it.atSpeed(run.speed) }

            stoppedByUser = false
            stoppedByTouch = false
            ownTouchUntil = Long.MAX_VALUE
            paused.value = false
            draggingPill.value = false
            progress = ""
            val job = launch { playRounds(strokes, run, countdown) }
            playJob = job
            closeMenu()
            refreshBubble()
            showPlayPill()
            try {
                job.join()
            } finally {
                // 被取消時也要把畫面收乾淨；沒有 NonCancellable 這段根本不會跑
                withContext(NonCancellable) {
                    job.cancel()
                    playJob = null
                    listOf(pill, this@MacroService.countdown).forEach { removeView(it) }
                    pill = null
                    pillStatus = null
                    pauseButton = null
                    this@MacroService.countdown = null
                    refreshBubble()
                }
            }
            check(!stoppedByTouch) { "碰到螢幕，操作已停止" }
            if (stoppedByUser) throw MacroStopped()
        }
    }

    private fun stopPlay() {
        val job = playJob ?: return
        stoppedByUser = true
        job.cancel()
    }

    private suspend fun playRounds(strokes: List<MacroStroke>, run: MacroRun, countdown: Boolean) {
        if (countdown) {
            for (n in 3 downTo 1) {
                showCountdown(n)
                delay(COUNTDOWN_STEP_MS)
            }
            removeView(this.countdown)
            this.countdown = null
        }
        ownTouchUntil = 0
        val loop = run.times != 1
        var done = 0
        while (run.times == 0 || done < run.times) {
            progress = when {
                !loop -> ""
                run.times == 0 -> "第 ${done + 1} 輪"
                else -> "${done + 1}/${run.times}"
            }
            updatePill()
            playOnce(strokes)
            done++
            if (run.times == 0 || done < run.times) delay(run.gapSec * 1000L)
        }
    }

    /**
     * 跑一遍。手一碰螢幕，系統就會取消正在送的手勢：
     * 設定成「停下來」就整支停；「繼續」就把這一步重送，連續被打斷太多次才停。
     */
    private suspend fun playOnce(strokes: List<MacroStroke>) {
        for (stroke in strokes) {
            delay(stroke.delayMs.coerceAtLeast(0))
            var failures = 0
            while (true) {
                paused.first { !it }
                draggingPill.first { !it }
                if (dispatch(stroke)) break
                // 按暫停或拖控制條的那一下也會取消手勢：等觸控事件進來，是的話之後重送這一筆
                delay(PAUSE_SETTLE_MS)
                if (paused.value || draggingPill.value) continue
                check(!AppSettings.macroStopOnTouch) { "碰到螢幕，操作已停止" }
                check(++failures < MAX_FAILURES) { "操作一直被打斷，已停止" }
                delay(FIRST_DELAY_MS)
            }
        }
    }

    private suspend fun dispatch(stroke: MacroStroke): Boolean = suspendCancellableCoroutine { cont ->
        // 自己送的手勢也會被當成「螢幕被碰了」，送的期間和剛送完的一小段時間不算
        ownTouchUntil = Long.MAX_VALUE
        val finish = { ok: Boolean ->
            ownTouchUntil = SystemClock.uptimeMillis() + OWN_TOUCH_SETTLE_MS
            if (cont.isActive) cont.resume(ok)
        }
        val sent = dispatchGesture(buildGesture(stroke), object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = finish(true)
            override fun onCancelled(gestureDescription: GestureDescription?) = finish(false)
        }, null)
        if (!sent) finish(false)
    }

    // ---------- 控制條與倒數 ----------

    /** 放在 Dot 位置的控制條：左邊是狀態（按住可以拖走），右邊是寫了字的按鈕 */
    private fun controlPill(status: TextView, vararg buttons: View) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = roundedBg(MacroUi.SLATE, dp(22).toFloat())
        setPadding(0, dp(4), dp(4), dp(4))
        status.setTextColor(Color.WHITE)
        status.textSize = 14f
        status.setPadding(dp(16), dp(7), dp(10), dp(7))
        addView(status)
        buttons.forEach { addView(it) }
    }

    /** [onDown]：手指一按下就動作，不等放開 */
    @SuppressLint("ClickableViewAccessibility")
    private fun pillButton(text: String, color: Int, onDown: Boolean = false, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 14f
        gravity = Gravity.CENTER
        background = roundedBg(color, dp(18).toFloat())
        setPadding(dp(14), dp(8), dp(14), dp(8))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(4) }
        if (onDown) {
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) onClick()
                true
            }
        } else {
            setOnClickListener { onClick() }
        }
    }

    /** 只放一個符號的圓形按鈕 */
    private fun signButton(sign: String, color: Int, onClick: () -> Unit) =
        pillButton(sign, color, onDown = true, onClick = onClick).apply {
            setPadding(0, 0, 0, 0)
            layoutParams.width = dp(36)
            layoutParams.height = dp(36)
        }

    /** 按住 [handle] 拖：[onStart] 在按下時呼叫，[onMove] 拿到從按下算起的位移 */
    @SuppressLint("ClickableViewAccessibility")
    private fun dragBy(handle: View, onStart: () -> Unit, onEnd: () -> Unit = {}, onMove: (Float, Float) -> Unit) {
        var downX = 0f
        var downY = 0f
        handle.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    onStart()
                }
                MotionEvent.ACTION_MOVE -> onMove(e.rawX - downX, e.rawY - downY)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onEnd()
            }
            true
        }
    }

    private fun showPlayPill() {
        val status = TextView(this)
        // 手指一碰到螢幕，重播中的手勢就被系統取消了；等放開才暫停的話，
        // 按久一點會被當成「碰到螢幕」而整個停掉，所以這兩顆按下去就動作
        val pause = signButton(PAUSE_SIGN, MacroUi.SLATE_LIGHT) {
            paused.value = !paused.value
            updatePill()
        }
        val view = controlPill(status, pause, signButton("■", MacroUi.TERRA) { stopPlay() }.apply { contentDescription = "停止" })
        val params = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or (if (bubbleOnRight()) Gravity.END else Gravity.START)
            y = bubbleY()
            // 控制條以外的地方被碰到時也通知一聲（ACTION_OUTSIDE）
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }
        // 「碰到螢幕就停」：兩筆手勢中間的等待時間碰螢幕，系統不會取消任何東西，只能靠這裡發現
        view.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE && AppSettings.macroStopOnTouch &&
                !paused.value && SystemClock.uptimeMillis() > ownTouchUntil
            ) {
                stoppedByTouch = true
                playJob?.cancel()
            }
            false
        }
        var startX = 0
        var startY = 0
        dragBy(status, onStart = {
            // 靠右時 x 是從右邊算的，先換成從左上角算再拖
            val at = IntArray(2)
            view.getLocationOnScreen(at)
            params.gravity = Gravity.TOP or Gravity.START
            startX = at[0]; startY = at[1]
            draggingPill.value = true
        }, onEnd = { draggingPill.value = false }) { dx, dy ->
            val (width, height) = screenSize()
            params.x = (startX + dx.toInt()).coerceIn(0, (width - view.width).coerceAtLeast(0))
            params.y = (startY + dy.toInt()).coerceIn(0, (height - view.height).coerceAtLeast(0))
            runCatching { wm.updateViewLayout(view, params) }
        }
        if (addView(view, params)) {
            pill = view
            pillStatus = status
            pauseButton = pause
            updatePill()
        }
    }

    private fun updatePill() {
        pillStatus?.text = when {
            paused.value -> "已暫停"
            progress.isEmpty() -> "執行中"
            else -> progress
        }
        pauseButton?.text = if (paused.value) "▶" else PAUSE_SIGN
        pauseButton?.contentDescription = if (paused.value) "繼續" else "暫停"
        (pauseButton?.background as? GradientDrawable)
            ?.setColor(if (paused.value) MacroUi.SAGE else MacroUi.SLATE_LIGHT)
    }

    /** 螢幕上方的一行提示，幾秒後自己消失；不吃觸控，不會擋到操作 */
    private fun showHint(text: String) {
        val view = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 14f
            background = roundedBg(MacroUi.SLATE, dp(18).toFloat())
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val params = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(72)
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (addView(view, params)) handler.postDelayed({ removeView(view) }, HINT_MS)
    }

    private fun showCountdown(n: Int) {
        countdown?.let { it.text = "$n"; return }
        val view = TextView(this).apply {
            text = "$n"
            setTextColor(Color.WHITE)
            textSize = 96f
            setShadowLayer(dp(8).toFloat(), 0f, 0f, Color.argb(160, 0, 0, 0))
        }
        val params = overlayParams(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        if (addView(view, params)) countdown = view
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
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        // 有瀏海／挖孔的螢幕預設會把視窗推離瀏海，座標就跟 rawX／rawY 對不上
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun addView(view: View, params: WindowManager.LayoutParams): Boolean =
        runCatching { wm.addView(view, params) }.isSuccess

    private fun removeView(view: View?) {
        view?.let { runCatching { wm.removeView(it) } }
    }

    /** 整個螢幕的像素大小（含系統列），跟觸控的 rawX／rawY 同一套座標 */
    private fun screenSize(): Pair<Int, Int> {
        val size = Point()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealSize(size)
        return size.x to size.y
    }

    internal fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        /** 服務連線中才有值；Compose 讀得到，設定頁會跟著開關狀態變 */
        var instance by mutableStateOf<MacroService?>(null)
            private set

        /** 可以放到 Dot 上的手機功能：快捷的 key → 名字、系統動作 */
        internal val GLOBAL_SHORTCUTS: Map<String, Pair<String, Int>> = buildMap {
            put("g:back", "返回" to GLOBAL_ACTION_BACK)
            put("g:home", "主畫面" to GLOBAL_ACTION_HOME)
            put("g:recents", "最近使用" to GLOBAL_ACTION_RECENTS)
            put("g:notifications", "通知" to GLOBAL_ACTION_NOTIFICATIONS)
            put("g:quick_settings", "快速設定" to GLOBAL_ACTION_QUICK_SETTINGS)
            put("g:power", "電源選單" to GLOBAL_ACTION_POWER_DIALOG)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                put("g:screenshot", "截圖" to GLOBAL_ACTION_TAKE_SCREENSHOT)
                put("g:lock", "鎖定螢幕" to GLOBAL_ACTION_LOCK_SCREEN)
            }
        }

        private const val PREFS = "routina_bubble"
        private const val KEY_X = "x"
        private const val KEY_Y = "y"
        private const val KEY_TIMES = "times_"
        private const val KEY_GAP = "gap_"
        private const val KEY_SPEED = "speed_"
        private const val KEY_GUIDE_SEEN = "guide_seen"
        private const val KEY_RECORD_HINTS = "record_hints"
        private const val HINT_MS = 3500L
        private const val CARD_DP = 280
        private const val SHOWN_MARKS = 8
        private const val FIRST_DELAY_MS = 300L
        private const val PASS_THROUGH_DELAY_MS = 40L
        private const val COUNTDOWN_STEP_MS = 600L
        private const val PAUSE_SETTLE_MS = 200L
        private const val OWN_TOUCH_SETTLE_MS = 150L
        private const val PAUSE_SIGN = "❚❚"
        private const val MAX_FAILURES = 5

        /** 只有一個「重播操作」動作的程序才算錄製的操作 */
        fun macroOf(routine: Routine): Action.ReplayGestures? =
            (routine.actions.singleOrNull() as? Action.ReplayGestures)?.takeIf { it.strokes.isNotEmpty() }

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
