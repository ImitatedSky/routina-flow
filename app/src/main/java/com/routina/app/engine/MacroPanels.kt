package com.routina.app.engine

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.routina.app.data.RoutineRepository
import com.routina.app.model.MacroStroke
import com.routina.app.model.Routine

/** 小白點用的顏色，取自 Routina 圖示 */
internal object MacroUi {
    val SLATE = Color.rgb(0x57, 0x60, 0x65)
    val SLATE_LIGHT = Color.rgb(0x7D, 0x87, 0x8C)
    val SAGE = Color.rgb(0x8F, 0xA0, 0x8A)
    val TERRA = Color.rgb(0xDC, 0x90, 0x72)
    val CREAM = Color.rgb(0xFC, 0xF7, 0xF3)
    val SAND = Color.rgb(0xEF, 0xE8, 0xE0)
    val INK = Color.rgb(0x2B, 0x30, 0x33)
    val MUTED = Color.rgb(0x8A, 0x8F, 0x92)
}

internal fun roundedBg(color: Int, radius: Float) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
}

/**
 * 小白點的清單與設定面板：所有錄製的清單、執行設定、步驟編輯、改名。
 * 每個面板都用程序 id 重新讀一次資料，程序在 App 裡被改過也不會拿到舊的。
 */
internal class MacroPanels(private val host: MacroService) {

    // ---------- 清單 ----------

    fun showMacroList() {
        val macros = RoutineRepository.get(host).routines.value
            .filter { MacroService.macroOf(it) != null }
        val list = column()
        if (macros.isEmpty()) list.addView(caption("還沒有錄製的操作"))
        macros.forEach { routine ->
            val run = host.runSettings(routine.id)
            val times = if (run.times == 0) "循環" else "${run.times} 次"
            list.addView(summaryRow(routine.name.ifBlank { "未命名" }, "$times　›") { showRunPanel(routine.id) })
        }
        list.addView(row("怎麼用？", MacroUi.MUTED) { showGuide() })
        host.showCard(list)
    }

    // ---------- 說明 ----------

    /** 小白點的手勢看不出來，第一次打開時先講一遍；之後從清單最下面還找得到 */
    fun showGuide() {
        val list = column()
        list.addView(caption("小白點怎麼用"))
        list.addView(guideRow("點一下", "打開選單，再點要的選項"))
        list.addView(guideRow("按住再滑", "按住不放，滑到選項上放開，一步完成"))
        list.addView(guideRow("直接拖", "換位置"))
        list.addView(caption("選單裡"))
        list.addView(guideRow("● 錄製", "把接下來的點擊和滑動錄下來"))
        list.addView(guideRow("▶ 名字", "馬上重播這筆操作"))
        list.addView(guideRow("☰ 清單", "所有操作；設定次數、循環、速度，改步驟"))
        list.addView(caption("重播或錄製中，按音量下鍵隨時停止"))
        list.addView(block("知道了", MacroUi.SAGE) { host.openMenu() })
        host.showCard(list)
    }

    // ---------- 執行設定 ----------

    fun showRunPanel(routineId: String) {
        val routine = host.routine(routineId) ?: return host.closeMenu()
        val action = MacroService.macroOf(routine) ?: return host.closeMenu()
        var run = host.runSettings(routineId)
        // 循環時也記得原本的次數，取消循環可以回到它
        var count = run.times.coerceAtLeast(1)

        val countText = value()
        val gapText = value()
        val speedText = value()
        val loopRow = row("") {}
        fun refresh() {
            countText.text = if (run.times == 0) "∞" else "${run.times}"
            gapText.text = "${run.gapSec} 秒"
            speedText.text = (run.speed / 100.0).toString().removeSuffix(".0") + "×"
            loopRow.text = check(run.times == 0, "循環到按停止")
            host.saveRunSettings(routineId, run)
        }
        loopRow.setOnClickListener {
            run = run.copy(times = if (run.times == 0) count else 0)
            refresh()
        }
        refresh()

        val list = column()
        list.addView(row("✎  ${routine.name.ifBlank { "未命名" }}", MacroUi.MUTED) { showRename(routineId) })
        // 最常按的放最上面，面板太長要捲動時也看得到
        list.addView(block("▶  開始", MacroUi.SAGE) {
            host.closeMenu()
            host.startMacro(routine)
        })
        list.addView(stepper("次數", countText) { d ->
            count = (count + d).coerceIn(1, 999)
            run = run.copy(times = count)
            refresh()
        })
        list.addView(loopRow)
        list.addView(stepper("每輪間隔", gapText) { d ->
            run = run.copy(gapSec = (run.gapSec + d).coerceIn(0, 600))
            refresh()
        })
        // 速度一格 25%，長按一次跳到底沒有意義，所以長按也只走一格
        list.addView(stepper("速度", speedText) { d ->
            run = run.copy(speed = (run.speed + 25 * d.coerceIn(-1, 1)).coerceIn(50, 300))
            refresh()
        })
        val steps = action.strokes
        list.addView(row("步驟　${steps.size} 步・${seconds(steps.totalMs())} 秒　›") { showSteps(routineId) })
        list.addView(row(check(routine.inBubble, "釘在小白點")) { togglePin(routine) })
        list.addView(confirmRow("刪除", "再點一次確定刪除") {
            host.clearRunSettings(routineId)
            RoutineManager.delete(host, routineId)
            showMacroList()
        })
        host.showCard(list)
    }

    private fun togglePin(routine: Routine) {
        val pinned = RoutineRepository.get(host).routines.value.count { it.inBubble }
        if (!routine.inBubble && pinned >= MacroService.MAX_PINNED) {
            host.toast("小白點最多釘 ${MacroService.MAX_PINNED} 個")
            return
        }
        RoutineManager.save(host, routine.copy(inBubble = !routine.inBubble))
        showRunPanel(routine.id)
    }

    // ---------- 步驟 ----------

    private fun showSteps(routineId: String) {
        val routine = host.routine(routineId) ?: return host.closeMenu()
        val action = MacroService.macroOf(routine) ?: return host.closeMenu()
        val list = column()
        list.addView(row("‹  ${routine.name.ifBlank { "未命名" }}", MacroUi.MUTED) { showRunPanel(routineId) })
        action.strokes.forEachIndexed { i, stroke ->
            val text = "${i + 1}　${stroke.label(host.touchSlop)}　等 ${seconds(stroke.delayMs)} 秒"
            list.addView(row(text) { showStepEdit(routineId, i) })
        }
        host.showCard(list)
    }

    /** 改一步的等待時間或刪掉它；畫面上會標出這一步點在哪裡 */
    private fun showStepEdit(routineId: String, index: Int) {
        val routine = host.routine(routineId) ?: return host.closeMenu()
        val action = MacroService.macroOf(routine) ?: return host.closeMenu()
        val stroke = action.strokes.getOrNull(index) ?: return showSteps(routineId)
        var tenths = (stroke.delayMs / 100).toInt()

        val waitText = value()
        fun refresh() {
            waitText.text = "${seconds(tenths * 100L)} 秒"
        }
        refresh()

        fun save(strokes: List<MacroStroke>) {
            RoutineManager.save(host, routine.copy(actions = listOf(action.copy(strokes = strokes))))
            showSteps(routineId)
        }

        val list = column()
        list.addView(caption("第 ${index + 1} 步・${stroke.label(host.touchSlop)}"))
        // 點一下 ±0.1 秒，長按 ±1 秒
        list.addView(stepper("之前等待", waitText) { d ->
            tenths = (tenths + d).coerceIn(0, 6000)
            refresh()
        })
        list.addView(block("完成", MacroUi.SAGE) {
            save(action.strokes.toMutableList().apply { this[index] = stroke.copy(delayMs = tenths * 100L) })
        })
        if (action.strokes.size > 1) {
            list.addView(confirmRow("刪除這一步", "再點一次確定刪除") {
                save(action.strokes.filterIndexed { i, _ -> i != index })
            })
        }
        val marker = stroke.points.takeIf { it.size >= 2 }?.let { it[0] to it[1] }
        host.showCard(list, marker = marker)
    }

    // ---------- 改名 ----------

    /** 改名；存好回到執行設定。點卡片外面就是不改 */
    fun showRename(routineId: String) {
        val routine = host.routine(routineId) ?: return host.closeMenu()
        val input = EditText(host).apply {
            setText(routine.name)
            setTextColor(MacroUi.INK)
            textSize = 16f
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_DONE
            selectAll()
        }
        val save = {
            val name = input.text.toString().trim()
            val latest = host.routine(routineId)
            if (latest != null && name.isNotEmpty() && name != latest.name) {
                RoutineManager.save(host, latest.copy(name = name))
            }
            showRunPanel(routineId)
        }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) save()
            true
        }
        // 這個視窗拿得到焦點，返回鍵會送進來
        input.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) host.closeMenu()
            keyCode == KeyEvent.KEYCODE_BACK
        }

        val list = column()
        list.addView(caption("名稱"))
        list.addView(
            input,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = host.dp(16)
                rightMargin = host.dp(16)
            }
        )
        list.addView(block("儲存", MacroUi.SAGE) { save() })
        host.showCard(list, withKeyboard = true)
        input.requestFocus()
    }

    // ---------- 元件 ----------

    private fun column() = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }

    private fun check(on: Boolean, text: String) = (if (on) "✓  " else "　  ") + text

    private fun caption(text: String) = TextView(host).apply {
        this.text = text
        setTextColor(MacroUi.MUTED)
        textSize = 13f
        setPadding(host.dp(20), host.dp(10), host.dp(20), host.dp(6))
    }

    private fun row(text: String, color: Int = MacroUi.INK, onClick: () -> Unit) = TextView(host).apply {
        this.text = text
        setTextColor(color)
        textSize = 16f
        setPadding(host.dp(20), host.dp(13), host.dp(20), host.dp(13))
        setOnClickListener { onClick() }
    }

    /** 左邊名字、右邊一小段摘要的列 */
    private fun summaryRow(text: String, summary: String, onClick: () -> Unit) = LinearLayout(host).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(host.dp(20), host.dp(13), host.dp(20), host.dp(13))
        addView(
            TextView(context).apply {
                this.text = text
                setTextColor(MacroUi.INK)
                textSize = 16f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        addView(TextView(context).apply {
            this.text = summary
            setTextColor(MacroUi.MUTED)
            textSize = 14f
        })
        setOnClickListener { onClick() }
    }

    /** 說明卡的一列：左邊是動作，右邊是它會怎樣 */
    private fun guideRow(action: String, result: String) = LinearLayout(host).apply {
        setPadding(host.dp(20), host.dp(7), host.dp(20), host.dp(7))
        addView(
            TextView(context).apply {
                text = action
                setTextColor(MacroUi.INK)
                textSize = 15f
                paint.isFakeBoldText = true
            },
            LinearLayout.LayoutParams(host.dp(84), LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        addView(
            TextView(context).apply {
                text = result
                setTextColor(MacroUi.INK)
                textSize = 15f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
    }

    /** 整條的圓角色塊按鈕 */
    private fun block(text: String, color: Int, onClick: () -> Unit) = TextView(host).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 16f
        gravity = Gravity.CENTER
        background = roundedBg(color, host.dp(14).toFloat())
        setPadding(0, host.dp(12), 0, host.dp(12))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { setMargins(host.dp(16), host.dp(8), host.dp(16), host.dp(4)) }
        setOnClickListener { onClick() }
    }

    /** 危險動作：第一下只換文字，第二下才真的做 */
    private fun confirmRow(text: String, confirmText: String, onConfirm: () -> Unit): TextView {
        var confirming = false
        val view = row(text, MacroUi.TERRA) {}
        view.setOnClickListener {
            if (confirming) onConfirm()
            confirming = true
            view.text = confirmText
        }
        return view
    }

    /** 一列「標籤　−　值　+」；點一下 ±1，長按 ±10 */
    private fun stepper(label: String, value: TextView, onStep: (Int) -> Unit) = LinearLayout(host).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(host.dp(20), host.dp(5), host.dp(14), host.dp(5))
        addView(
            TextView(context).apply {
                text = label
                setTextColor(MacroUi.INK)
                textSize = 16f
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        addView(stepButton("−") { onStep(-it) })
        addView(value, LinearLayout.LayoutParams(host.dp(64), LinearLayout.LayoutParams.WRAP_CONTENT))
        addView(stepButton("+") { onStep(it) })
    }

    private fun value() = TextView(host).apply {
        setTextColor(MacroUi.INK)
        textSize = 16f
        gravity = Gravity.CENTER
    }

    private fun stepButton(text: String, onStep: (Int) -> Unit): View = TextView(host).apply {
        this.text = text
        setTextColor(MacroUi.SLATE)
        textSize = 20f
        gravity = Gravity.CENTER
        background = roundedBg(MacroUi.SAND, host.dp(19).toFloat())
        layoutParams = LinearLayout.LayoutParams(host.dp(38), host.dp(38))
        setOnClickListener { onStep(1) }
        setOnLongClickListener { onStep(10); true }
    }
}
