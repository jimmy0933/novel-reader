package com.novelreader.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.foundation.background
import kotlin.math.roundToInt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.novelreader.app.utils.AppLog
import com.novelreader.app.utils.DiagnosticLogger

/** 設定頁：診斷記錄（可一鍵複製，貼給開發者排查問題） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var report by remember { mutableStateOf(AppLog.buildReport(context)) }
    var confirmClear by remember { mutableStateOf(false) }

    fun copyReport() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("novel-reader-log", report))
        Toast.makeText(context, "已複製診斷記錄，可直接貼給開發者", Toast.LENGTH_SHORT).show()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("設定", maxLines = 1) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { report = AppLog.buildReport(context) }) {
                        Icon(Icons.Default.Refresh, contentDescription = "重新整理記錄")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            WidgetOpacitySetting()
            HorizontalDivider(Modifier.padding(vertical = 12.dp))

            Text("診斷記錄", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                "遇到匯入失敗、下載中斷等問題時，按「複製記錄」後貼給開發者即可。記錄只存在手機上，不含閱讀內容。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { copyReport() }) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("複製記錄")
                }
                OutlinedButton(onClick = { confirmClear = true }) {
                    Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("清除")
                }
            }
            Spacer(Modifier.height(8.dp))
            Surface(
                modifier = Modifier.fillMaxSize(),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                SelectionContainer {
                    Text(
                        text = report,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp)
                    )
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清除診斷記錄？") },
            text = { Text("清除後無法復原。") },
            confirmButton = {
                TextButton(onClick = {
                    AppLog.clear(context)
                    DiagnosticLogger.clearLogs(context)
                    report = AppLog.buildReport(context)
                    confirmClear = false
                }) { Text("清除") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } }
        )
    }
}

/** 桌面小工具背景透明度：拖動時即時套用到桌面上的小工具 */
@Composable
private fun WidgetOpacitySetting() {
    val context = LocalContext.current
    var opacity by remember {
        mutableStateOf(com.novelreader.app.widget.NowPlayingWidget.getBackgroundOpacity(context).toFloat())
    }
    Text("桌面小工具", style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(4.dp))
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text("背景不透明度", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Text("${opacity.toInt()}%", style = MaterialTheme.typography.bodyMedium)
    }
    Slider(
        value = opacity,
        onValueChange = { opacity = (it / 5f).roundToInt() * 5f },
        onValueChangeFinished = {
            com.novelreader.app.widget.NowPlayingWidget.setBackgroundOpacity(context, opacity.toInt())
        },
        valueRange = 0f..100f
    )
    // 預覽：模擬放在桌布上的樣子
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .background(
                androidx.compose.ui.graphics.Brush.horizontalGradient(
                    listOf(androidx.compose.ui.graphics.Color(0xFF8EC5FC), androidx.compose.ui.graphics.Color(0xFFE0C3FC))
                ),
                MaterialTheme.shapes.medium
            )
            .padding(8.dp),
        contentAlignment = androidx.compose.ui.Alignment.CenterStart
    ) {
        Row(
            modifier = Modifier
                .width(180.dp)
                .fillMaxHeight()
                .background(
                    androidx.compose.ui.graphics.Color(0xFF263238).copy(alpha = opacity / 100f),
                    androidx.compose.foundation.shape.RoundedCornerShape(20.dp)
                )
                .padding(start = 14.dp, end = 6.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
        ) {
            Text(
                "小說書名",
                color = androidx.compose.ui.graphics.Color.White,
                fontSize = 13.sp,
                modifier = Modifier.weight(1f)
            )
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .background(androidx.compose.ui.graphics.Color(0xFF4A6572), androidx.compose.foundation.shape.CircleShape),
                contentAlignment = androidx.compose.ui.Alignment.Center
            ) {
                Icon(
                    Icons.Default.PlayArrow,
                    contentDescription = null,
                    tint = androidx.compose.ui.graphics.Color.White,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}
