package com.routina.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** 外觀模式：跟隨系統或手動指定 */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Dot 的外框形狀 */
enum class BubbleShape { CIRCLE, ROUNDED, SQUARE }

/** Dot 裡面畫什麼：四象限、純白、圓環、自己選的圖片 */
enum class BubbleIcon { QUADRANT, PLAIN, RING, IMAGE }

/**
 * 使用者偏好的唯一來源。
 *
 * 之前偏好散在六個不同的 SharedPreferences 檔名裡，設定畫面若直接四處伸手會變成散彈；
 * 這裡只收「使用者會想調的東西」。
 *
 * 刻意不收進來的是內部狀態——離開時還原的快照、小工具綁定的程序、快速設定磚指定的程序。
 * 那些是程式自己記的帳，使用者不該看到，也不該能手動改。
 */
object AppSettings {

    private const val PREFS = "routina_settings"
    private const val KEY_THEME = "theme_mode"
    private const val KEY_RUN_TOAST = "run_toast"
    private const val KEY_LOG_LIMIT = "log_limit"
    private const val KEY_BUBBLE = "bubble"
    private const val KEY_BUBBLE_SHAPE = "bubble_shape"
    private const val KEY_BUBBLE_ICON = "bubble_icon"
    private const val KEY_BUBBLE_SIZE = "bubble_size"
    private const val KEY_BUBBLE_OPACITY = "bubble_opacity"
    private const val KEY_MACRO_STOP_ON_TOUCH = "macro_stop_on_touch"
    private const val KEY_MACRO_TEXT_LIST = "macro_text_list"
    private const val KEY_DOT_SHORTCUTS = "dot_shortcuts"
    private const val KEY_DOT_DOUBLE_TAP = "dot_double_tap"
    private const val KEY_DOT_MENU_FROM_BOTTOM = "dot_menu_from_bottom"

    /** Dot 的大小（dp）與不透明度（%）可選值 */
    val BUBBLE_SIZE_CHOICES = listOf(36, 44, 56, 68)
    val BUBBLE_OPACITY_CHOICES = listOf(30, 50, 70, 90)
    const val DEFAULT_BUBBLE_SIZE = 44
    private const val IMAGE_PX = 256
    const val DEFAULT_BUBBLE_OPACITY = 90

    /** 紀錄保留上限的可選值；上限有意不做成無限，紀錄只用來回頭查一兩件事 */
    val LOG_LIMIT_CHOICES = listOf(20, 50, 100, 200)
    const val DEFAULT_LOG_LIMIT = 50

    // Compose 讀得到的狀態：設定改動後畫面要立刻跟著變，不必重開 App
    var themeMode by mutableStateOf(ThemeMode.SYSTEM)
        private set
    var runToast by mutableStateOf(true)
        private set
    var logLimit by mutableStateOf(DEFAULT_LOG_LIMIT)
        private set
    /** 無障礙服務開著時要不要顯示懸浮 Dot */
    var bubbleEnabled by mutableStateOf(true)
        private set
    var bubbleShape by mutableStateOf(BubbleShape.CIRCLE)
        private set
    var bubbleIcon by mutableStateOf(BubbleIcon.QUADRANT)
        private set
    var bubbleSize by mutableStateOf(DEFAULT_BUBBLE_SIZE)
        private set
    var bubbleOpacity by mutableStateOf(DEFAULT_BUBBLE_OPACITY)
        private set

    /** 操作在跑的時候手碰到螢幕：true＝整支停下來，false＝被打斷的那一步重送、繼續跑 */
    var macroStopOnTouch by mutableStateOf(false)
        private set

    /** 使用者選來當 Dot 圖示的圖片（已裁成正方形縮小），沒選過是 null */
    var bubbleImage: Bitmap? = null
        private set

    /** Dot 的「操作」清單樣式：true＝文字條（名字看得完），false＝圓球 */
    var macroTextList by mutableStateOf(true)
        private set

    /** Dot 主選單放不下時先看到哪一頭：true＝下面（操作、Flow、…），false＝上面（+ 和快捷） */
    var dotMenuFromBottom by mutableStateOf(true)
        private set

    /** 點兩下 Dot 要做的事，寫法跟快捷一樣；空字串＝沒設定，點兩下沒有作用 */
    var dotDoubleTap by mutableStateOf("")
        private set

    /** Dot 主選單上的快捷，照加入的順序；一筆是 "r:程序id" 或 "g:系統動作編號" */
    var dotShortcuts: List<String> = emptyList()
        private set

    private var loaded = false

    /** App 啟動時載入一次；重複呼叫安全 */
    fun load(context: Context) {
        if (loaded) return
        val p = prefs(context)
        themeMode = runCatching { ThemeMode.valueOf(p.getString(KEY_THEME, null) ?: "") }
            .getOrDefault(ThemeMode.SYSTEM)
        runToast = p.getBoolean(KEY_RUN_TOAST, true)
        logLimit = p.getInt(KEY_LOG_LIMIT, DEFAULT_LOG_LIMIT).takeIf { it in LOG_LIMIT_CHOICES } ?: DEFAULT_LOG_LIMIT
        bubbleEnabled = p.getBoolean(KEY_BUBBLE, true)
        bubbleShape = runCatching { BubbleShape.valueOf(p.getString(KEY_BUBBLE_SHAPE, null) ?: "") }
            .getOrDefault(BubbleShape.CIRCLE)
        bubbleIcon = runCatching { BubbleIcon.valueOf(p.getString(KEY_BUBBLE_ICON, null) ?: "") }
            .getOrDefault(BubbleIcon.QUADRANT)
        bubbleImage = BitmapFactory.decodeFile(imageFile(context).path)
        bubbleSize = p.getInt(KEY_BUBBLE_SIZE, DEFAULT_BUBBLE_SIZE)
        bubbleOpacity = p.getInt(KEY_BUBBLE_OPACITY, DEFAULT_BUBBLE_OPACITY)
        macroStopOnTouch = p.getBoolean(KEY_MACRO_STOP_ON_TOUCH, false)
        macroTextList = p.getBoolean(KEY_MACRO_TEXT_LIST, true)
        dotMenuFromBottom = p.getBoolean(KEY_DOT_MENU_FROM_BOTTOM, true)
        dotDoubleTap = p.getString(KEY_DOT_DOUBLE_TAP, "").orEmpty()
        dotShortcuts = p.getString(KEY_DOT_SHORTCUTS, "").orEmpty().split('\n').filter { it.isNotBlank() }
        loaded = true
    }

    fun setThemeMode(context: Context, mode: ThemeMode) {
        themeMode = mode
        edit(context) { putString(KEY_THEME, mode.name) }
    }

    fun setRunToast(context: Context, on: Boolean) {
        runToast = on
        edit(context) { putBoolean(KEY_RUN_TOAST, on) }
    }

    fun setLogLimit(context: Context, limit: Int) {
        // 備份檔裡的值可能被改過；不在選項裡的（例如負數）會讓寫紀錄時出錯
        if (limit !in LOG_LIMIT_CHOICES) return
        logLimit = limit
        edit(context) { putInt(KEY_LOG_LIMIT, limit) }
    }

    fun setBubbleEnabled(context: Context, on: Boolean) {
        bubbleEnabled = on
        edit(context) { putBoolean(KEY_BUBBLE, on) }
    }

    fun setBubbleShape(context: Context, shape: BubbleShape) {
        bubbleShape = shape
        edit(context) { putString(KEY_BUBBLE_SHAPE, shape.name) }
    }

    fun setBubbleIcon(context: Context, icon: BubbleIcon) {
        bubbleIcon = icon
        edit(context) { putString(KEY_BUBBLE_ICON, icon.name) }
    }

    /** 讀使用者選的圖片給裁切畫面用；讀不了回 null */
    fun loadImage(context: Context, uri: Uri): Bitmap? {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) } }
        // 先粗略縮小再讀，大照片才不會吃光記憶體；留一點解析度給放大裁切
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= IMAGE_PX * 3) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return runCatching {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        }.getOrNull()
    }

    /**
     * 從 [source] 裁出左上角在 ([left], [top])、邊長 [side] 的正方形，縮小存進 App 自己的資料夾，
     * 並切到圖片圖示；存不了回 false
     */
    fun setBubbleImage(context: Context, source: Bitmap, left: Int, top: Int, side: Int): Boolean {
        val image = cropSquare(source, left, top, side)
        val saved = runCatching {
            imageFile(context).outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.getOrDefault(false)
        if (!saved) return false
        bubbleImage = image
        setBubbleIcon(context, BubbleIcon.IMAGE)
        return true
    }

    /** 裁出左上角在 ([left], [top])、邊長 [side] 的正方形，縮成存檔用的大小 */
    fun cropSquare(source: Bitmap, left: Int, top: Int, side: Int): Bitmap {
        val size = side.coerceIn(1, minOf(source.width, source.height))
        val x = left.coerceIn(0, source.width - size)
        val y = top.coerceIn(0, source.height - size)
        val square = Bitmap.createBitmap(source, x, y, size, size)
        return Bitmap.createScaledBitmap(square, IMAGE_PX, IMAGE_PX, true)
    }

    private fun imageFile(context: Context) = File(context.applicationContext.filesDir, "dot_icon.png")

    fun setBubbleSize(context: Context, dp: Int) {
        bubbleSize = dp
        edit(context) { putInt(KEY_BUBBLE_SIZE, dp) }
    }

    fun setBubbleOpacity(context: Context, percent: Int) {
        bubbleOpacity = percent
        edit(context) { putInt(KEY_BUBBLE_OPACITY, percent) }
    }

    fun setMacroStopOnTouch(context: Context, stop: Boolean) {
        macroStopOnTouch = stop
        edit(context) { putBoolean(KEY_MACRO_STOP_ON_TOUCH, stop) }
    }

    fun setMacroTextList(context: Context, text: Boolean) {
        macroTextList = text
        edit(context) { putBoolean(KEY_MACRO_TEXT_LIST, text) }
    }

    fun setDotMenuFromBottom(context: Context, bottom: Boolean) {
        dotMenuFromBottom = bottom
        edit(context) { putBoolean(KEY_DOT_MENU_FROM_BOTTOM, bottom) }
    }

    fun setDotDoubleTap(context: Context, key: String) {
        dotDoubleTap = key
        edit(context) { putString(KEY_DOT_DOUBLE_TAP, key) }
    }

    fun setDotShortcuts(context: Context, shortcuts: List<String>) {
        dotShortcuts = shortcuts
        edit(context) { putString(KEY_DOT_SHORTCUTS, shortcuts.joinToString("\n")) }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // 用 commit() 同步寫，不用 apply()：偏好是使用者點一下就改一項，改完可能馬上切走、
    // 被系統收掉或裝新版（apply 的非同步寫入曾經就這樣掉過一次）。檔案只有三個鍵，
    // 主執行緒同步寫的代價可以忽略。寫入失敗不該讓 App 掛掉——頂多是回到預設值。
    private inline fun edit(
        context: Context,
        crossinline block: android.content.SharedPreferences.Editor.() -> Unit
    ) {
        runCatching {
            val editor = prefs(context).edit()
            editor.block()
            editor.commit()
        }
    }
}
