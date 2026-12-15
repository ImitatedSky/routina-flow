package com.routina.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import com.routina.app.data.OpenTarget
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.routina.app.data.AppSettings
import com.routina.app.data.BubbleIcon
import com.routina.app.data.BubbleShape
import com.routina.app.data.RoutineBackup
import com.routina.app.data.BackupSettings
import com.routina.app.data.RoutineBackupIo
import com.routina.app.data.RoutineRepository
import com.routina.app.data.ThemeMode
import com.routina.app.engine.MacroService
import com.routina.app.engine.NfcDispatch
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * 設定畫面：使用者「調一次就不用再管」的東西都收在這裡。
 *
 * 只放真的會被調整的偏好；程式自己記的帳（小工具綁哪支程序、離開時要還原的快照）
 * 不出現在這裡——那些不是使用者該手動改的東西。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: RoutineViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    // 選好圖先進裁切畫面，挑要用圖片的哪一塊
    var cropSource by remember { mutableStateOf<Bitmap?>(null) }
    val pickDotImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) cropSource = AppSettings.loadImage(context, uri)
    }
    cropSource?.let { source ->
        ImageCropDialog(
            source = source,
            shape = when (AppSettings.bubbleShape) {
                BubbleShape.CIRCLE -> CircleShape
                BubbleShape.ROUNDED -> RoundedCornerShape(28)
                BubbleShape.SQUARE -> RoundedCornerShape(8)
            },
            onDismiss = { cropSource = null },
            onConfirm = { left, top, side ->
                if (AppSettings.setBubbleImage(context, source, left, top, side)) MacroService.instance?.restyleBubble()
                cropSource = null
            }
        )
    }
    val routines by viewModel.routines.collectAsState()
    // 從 Dot 的「…」進來時，直接捲到 Dot 那一段
    val scrollState = rememberScrollState()
    var dotSectionY by remember { mutableStateOf(0) }
    LaunchedEffect(OpenTarget.page, dotSectionY) {
        if (OpenTarget.page == OpenTarget.Page.DOT_SETTINGS && dotSectionY > 0) {
            scrollState.scrollTo(dotSectionY)
            OpenTarget.page = null
        }
    }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notify: (String) -> Unit = { message ->
        scope.launch { snackbarHostState.showSnackbar(message) }
    }

    // 匯出／匯入：檔案位置一律交給系統檔案選擇器（SAF），App 不碰共用儲存空間、不需要儲存權限
    var pendingImport by remember { mutableStateOf<RoutineBackup?>(null) }
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val repository = RoutineRepository.get(context)
        RoutineBackupIo.write(
            context = context,
            uri = uri,
            routines = routines,
            nfcTags = repository.nfcTags.value,
            globals = repository.globals.value,
            settings = BackupSettings(
                themeMode = AppSettings.themeMode,
                runToast = AppSettings.runToast,
                logLimit = AppSettings.logLimit
            )
        ).fold(
            onSuccess = { notify(exportedSummary(it)) },
            onFailure = { notify(it.message ?: "匯出失敗") }
        )
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        RoutineBackupIo.read(context, uri).fold(
            onSuccess = { pendingImport = it },
            onFailure = { notify(it.message ?: "匯入失敗") }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("設定") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .verticalScroll(scrollState)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            SettingsSection("外觀") {
                SettingRow(
                    title = "深色模式",
                    description = "「跟隨系統」會照系統的深色設定切換。"
                ) {
                    val modes = listOf(
                        ThemeMode.SYSTEM to "跟隨系統",
                        ThemeMode.LIGHT to "淺色",
                        ThemeMode.DARK to "深色"
                    )
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        modes.forEachIndexed { index, (mode, label) ->
                            SegmentedButton(
                                selected = AppSettings.themeMode == mode,
                                onClick = { AppSettings.setThemeMode(context, mode) },
                                shape = SegmentedButtonDefaults.itemShape(index, modes.size)
                            ) {
                                Text(label, maxLines = 1)
                            }
                        }
                    }
                }
            }

            SettingsSection("執行") {
                SwitchRow(
                    title = "執行後顯示提示",
                    description = "從桌面小工具、桌面捷徑或快速設定磚執行時，跳出一則「執行：程序名稱」。" +
                        "關掉之後執行照舊，只是不再跳提示；找不到程序等錯誤仍然會提示。",
                    checked = AppSettings.runToast,
                    onCheckedChange = { AppSettings.setRunToast(context, it) }
                )
            }

            Spacer(Modifier.onGloballyPositioned { dotSectionY = it.positionInParent().y.toInt() })
            SettingsSection("Dot 與錄製操作") {
                if (MacroService.instance == null) {
                    ActionRow(
                        icon = Icons.Filled.TouchApp,
                        title = "開啟無障礙服務",
                        description = "Dot 與重播操作都靠它。在清單裡找「Routina Flow Dot 與錄製操作」打開；" +
                            "灰色點不了時，先到 App 資訊 → ⋮ →「允許受限制的設定」。",
                        onClick = {
                            context.startActivity(
                                android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    )
                    RowDivider()
                }
                SwitchRow(
                    title = "顯示 Dot",
                    description = "點一下開選單，拖曳可以換位置。",
                    checked = AppSettings.bubbleEnabled,
                    onCheckedChange = {
                        AppSettings.setBubbleEnabled(context, it)
                        MacroService.instance?.refreshBubble()
                    }
                )
                RowDivider()
                BubbleChoiceRow(
                    "形狀",
                    listOf(BubbleShape.CIRCLE to "圓形", BubbleShape.ROUNDED to "圓角", BubbleShape.SQUARE to "方形"),
                    AppSettings.bubbleShape
                ) { AppSettings.setBubbleShape(context, it) }
                BubbleChoiceRow(
                    "圖示",
                    listOf(
                        BubbleIcon.QUADRANT to "四象限", BubbleIcon.RING to "圓環",
                        BubbleIcon.PLAIN to "純白", BubbleIcon.IMAGE to "圖片"
                    ),
                    AppSettings.bubbleIcon
                ) {
                    // 選「圖片」先去挑圖，挑好才切過去；已經是圖片時再點一次＝換一張
                    if (it == BubbleIcon.IMAGE) pickDotImage.launch("image/*") else AppSettings.setBubbleIcon(context, it)
                }
                BubbleChoiceRow(
                    "大小",
                    AppSettings.BUBBLE_SIZE_CHOICES.zip(listOf("小", "中", "大", "特大")),
                    AppSettings.bubbleSize
                ) { AppSettings.setBubbleSize(context, it) }
                BubbleChoiceRow(
                    "不透明度",
                    AppSettings.BUBBLE_OPACITY_CHOICES.map { it to "$it%" },
                    AppSettings.bubbleOpacity
                ) { AppSettings.setBubbleOpacity(context, it) }
                RowDivider()
                BubbleChoiceRow(
                    "清單樣式",
                    listOf(true to "文字條", false to "圓球"),
                    AppSettings.macroTextList
                ) { AppSettings.setMacroTextList(context, it) }
                BubbleChoiceRow(
                    "選單開頭",
                    listOf(true to "下面", false to "上面"),
                    AppSettings.dotMenuFromBottom
                ) { AppSettings.setDotMenuFromBottom(context, it) }
                // 點兩下可以選的：手機功能、操作、程序，跟 Dot 上的快捷是同一批
                val doubleTapChoices = listOf("" to "不使用") +
                    MacroService.GLOBAL_SHORTCUTS.map { it.key to it.value.first } +
                    routines.map { "r:${it.id}" to it.name.ifBlank { "未命名" } }
                var pickDoubleTap by remember { mutableStateOf(false) }
                ActionRow(
                    icon = Icons.Filled.TouchApp,
                    title = "點兩下 Dot",
                    description = doubleTapChoices.firstOrNull { it.first == AppSettings.dotDoubleTap }?.second ?: "不使用",
                    onClick = { pickDoubleTap = true }
                )
                if (pickDoubleTap) {
                    AlertDialog(
                        onDismissRequest = { pickDoubleTap = false },
                        title = { Text("點兩下 Dot") },
                        text = {
                            Column(Modifier.verticalScroll(rememberScrollState())) {
                                doubleTapChoices.forEach { (key, name) ->
                                    Text(
                                        name,
                                        fontWeight = if (key == AppSettings.dotDoubleTap) FontWeight.Bold else null,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                AppSettings.setDotDoubleTap(context, key)
                                                pickDoubleTap = false
                                            }
                                            .padding(vertical = 12.dp)
                                    )
                                }
                            }
                        },
                        confirmButton = { TextButton(onClick = { pickDoubleTap = false }) { Text("取消") } }
                    )
                }
                BubbleChoiceRow(
                    "操作執行中碰到螢幕",
                    listOf(false to "繼續", true to "停下來"),
                    AppSettings.macroStopOnTouch
                ) { AppSettings.setMacroStopOnTouch(context, it) }
                RowDivider()
                InfoRow(
                    title = "怎麼錄製？",
                    body = "Dot →「操作」→「錄製」，照平常點、滑手機，按「完成」或音量下鍵結束，取個名字就存好了。" +
                        "之後從 Dot 的「操作」點那一顆（多了可以上下滑），設定次數、間隔、速度再開始。" +
                        "只錄單指；螢幕方向要和錄的時候一樣。"
                )
            }

            SettingsSection("NFC") {
                SwitchRow(
                    title = "回應 NFC 標籤",
                    description = "關掉之後，碰到標籤 Routina 不會被叫起來、NFC 觸發的程序也不會執行，" +
                        "也不再出現在「用哪個 App 開啟」的選擇器裡。" +
                        "系統的 NFC 開關不動，其他 App 照用；標籤庫的掃描與寫入標籤也照舊" +
                        "（那是畫面在前景時自己讀的）。",
                    checked = NfcDispatch.enabled,
                    onCheckedChange = { NfcDispatch.setEnabled(context, it) }
                )
            }

            SettingsSection("執行紀錄") {
                SettingRow(
                    title = "保留筆數",
                    description = "超過的舊紀錄會被丟掉。調小會立刻生效。"
                ) {
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        AppSettings.LOG_LIMIT_CHOICES.forEachIndexed { index, limit ->
                            SegmentedButton(
                                selected = AppSettings.logLimit == limit,
                                onClick = {
                                    AppSettings.setLogLimit(context, limit)
                                    RoutineRepository.get(context).trimLogs()
                                },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index,
                                    AppSettings.LOG_LIMIT_CHOICES.size
                                )
                            ) {
                                Text("$limit", maxLines = 1)
                            }
                        }
                    }
                }
            }

            SettingsSection("備份") {
                ActionRow(
                    icon = Icons.Filled.FileUpload,
                    title = "匯出備份",
                    description = if (routines.isEmpty()) {
                        "目前沒有例行程序可以匯出。"
                    } else {
                        "把 ${routines.size} 支例行程序寫成一個 JSON 檔，位置由你在系統檔案選擇器裡決定。"
                    },
                    enabled = routines.isNotEmpty(),
                    onClick = { exportLauncher.launch(RoutineBackupIo.suggestedFileName()) }
                )
                RowDivider()
                ActionRow(
                    icon = Icons.Filled.FileDownload,
                    title = "匯入備份",
                    description = "可以挑要加回來哪幾支。匯入只會新增，不會覆蓋或刪掉現有的程序。",
                    // 備份檔的 MIME 由各家檔案 App 自行決定（json/octet-stream/text 都有），
                    // 收窄反而會讓使用者在選擇器裡看不到自己的檔案，因此不過濾
                    onClick = { importLauncher.launch(arrayOf("*/*")) }
                )
            }

            SettingsSection("說明") {
                InfoRow(
                    title = "那則關不掉的通知是什麼？",
                    body = "有些觸發（電量、Wi-Fi、App 使用情況等）必須有一個前景服務在跑，" +
                        "Android 規定前景服務一定要顯示通知。這則通知是最低重要度，不會響也不會跳出來。" +
                        "沒有用到這類觸發時就不會出現。"
                )
                RowDivider()
                InfoRow(
                    title = "NFC 需要常駐開啟掃描嗎？",
                    body = "不需要，也做不到。Routina 的 NFC 觸發是靠系統的標籤派送：" +
                        "手機碰到已登錄的標籤時，系統直接叫起對應的程序，" +
                        "Routina 平常不必在背景跑任何東西。" +
                        "（App 自己主動讀取標籤的「讀取模式」必須有畫面在前景，那才需要常駐。）" +
                        "不想讓 Routina 回應標籤時，用上面的「回應 NFC 標籤」關掉就好。"
                )
                RowDivider()
                InfoRow(
                    title = "版本",
                    body = appVersion(context)
                )
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    pendingImport?.let { backup ->
        ImportPickerDialog(
            backup = backup,
            onDismiss = { pendingImport = null },
            onConfirm = { picked, withExtras ->
                pendingImport = null
                applyImport(context, picked, backup.takeIf { withExtras })
                notify(importedSummary(picked.size, backup.takeIf { withExtras }))
            }
        )
    }
}

/** 一個分組：小標題 + 一張卡片，卡片裡放這組的項目 */
@Composable
private fun SettingsSection(
    title: String,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(start = 4.dp)
        )
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
        ) {
            Column(modifier = Modifier.padding(vertical = 4.dp)) { content() }
        }
    }
}

/** 標題 + 說明 + 下方一排選項（分段按鈕）；選項橫排太擠，所以放在說明底下 */
@Composable
private fun SettingRow(
    title: String,
    description: String,
    control: @Composable () -> Unit
) {
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        RowText(title, description)
        control()
    }
}

/** Dot 外觀的一列：標題下面一排分段按鈕；選了就存，螢幕上那顆馬上跟著變 */
@Composable
private fun <T> BubbleChoiceRow(title: String, choices: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit) {
    Column(
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            choices.forEachIndexed { index, (value, label) ->
                SegmentedButton(
                    selected = selected == value,
                    onClick = {
                        onPick(value)
                        MacroService.instance?.restyleBubble()
                    },
                    shape = SegmentedButtonDefaults.itemShape(index, choices.size)
                ) {
                    Text(label, maxLines = 1)
                }
            }
        }
    }
}

/** 標題 + 說明 + 右側開關 */
@Composable
private fun SwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        RowText(title, description, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

/** 點下去會做一件事的項目（匯出／匯入）；停用時整列變淡且不可點 */
@Composable
private fun ActionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    val tint = if (enabled) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
        RowText(
            title = title,
            description = description,
            modifier = Modifier.weight(1f),
            titleColor = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

/** 純說明：不能點、只是把「為什麼會這樣」寫清楚，省得使用者以為是壞掉 */
@Composable
private fun InfoRow(title: String, body: String) {
    RowText(
        title = title,
        description = body,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
    )
}

/** 標題 + 說明兩行；自己包成一個 Column，外層的間距才不會把這兩行也撐開 */
@Composable
private fun RowText(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    titleColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface
) {
    Column(modifier = modifier) {
        Text(
            title,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            color = titleColor
        )
        Spacer(Modifier.height(2.dp))
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun RowDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 16.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    )
}

/** 側載安裝看不到商店版本號，設定裡給一個，回報問題時才講得清楚是哪一版 */
private fun appVersion(context: android.content.Context): String = runCatching {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    "Routina ${info.versionName}"
}.getOrDefault("Routina")

/** 匯出完成的回饋：把實際寫進去的東西講清楚，而不是只報例行程序的支數 */
private fun exportedSummary(backup: RoutineBackup): String = buildList {
    add("${backup.routines.size} 支例行程序")
    if (backup.nfcTags.isNotEmpty()) add("NFC 標籤 ${backup.nfcTags.size}")
    if (backup.globals.isNotEmpty()) add("全域變數 ${backup.globals.size}")
    if (backup.settings != null) add("偏好設定")
}.joinToString("、", prefix = "已匯出 ")

private fun importedSummary(routineCount: Int, extras: RoutineBackup?): String = buildList {
    if (routineCount > 0) add("$routineCount 支例行程序")
    extras?.let {
        if (it.nfcTags.isNotEmpty()) add("NFC 標籤 ${it.nfcTags.size}")
        if (it.globals.isNotEmpty()) add("全域變數 ${it.globals.size}")
        if (it.settings != null) add("偏好設定")
    }
}.joinToString("、", prefix = "已匯入 ")

/** 裁切畫面：框框是 [shape] 的形狀，拖曳移動圖片、兩指縮放，框裡看到的就是之後會顯示的 */
@Composable
internal fun ImageCropDialog(
    source: Bitmap,
    shape: androidx.compose.ui.graphics.Shape,
    onDismiss: () -> Unit,
    onConfirm: (left: Int, top: Int, side: Int) -> Unit
) {
    val image = remember(source) { source.asImageBitmap() }
    var frame by remember { mutableStateOf(0f) }
    var zoom by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    // 圖片鋪滿框時的倍率；再乘上使用者放大的倍率
    val scale = if (frame > 0f) frame / minOf(source.width, source.height) * zoom else 1f

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = {
                val side = frame / scale
                onConfirm(
                    ((source.width * scale - frame) / 2 - offset.x).div(scale).roundToInt(),
                    ((source.height * scale - frame) / 2 - offset.y).div(scale).roundToInt(),
                    side.roundToInt()
                )
            }) { Text("使用") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        text = {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(shape)
                    .pointerInput(source) {
                        detectTransformGestures { _, pan, gestureZoom, _ ->
                            zoom = (zoom * gestureZoom).coerceIn(1f, 6f)
                            val s = size.width.toFloat() / minOf(source.width, source.height) * zoom
                            // 圖片邊緣不能拖進框裡，框裡永遠是滿的
                            val maxX = (source.width * s - size.width) / 2
                            val maxY = (source.height * s - size.height) / 2
                            offset = Offset(
                                (offset.x + pan.x).coerceIn(-maxX, maxX),
                                (offset.y + pan.y).coerceIn(-maxY, maxY)
                            )
                        }
                    }
            ) {
                frame = size.width
                val w = source.width * scale
                val h = source.height * scale
                drawImage(
                    image,
                    dstOffset = IntOffset(((size.width - w) / 2 + offset.x).roundToInt(), ((size.height - h) / 2 + offset.y).roundToInt()),
                    dstSize = IntSize(w.roundToInt(), h.roundToInt())
                )
            }
        }
    )
}
