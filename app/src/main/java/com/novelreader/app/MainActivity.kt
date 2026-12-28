package com.novelreader.app

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.navArgument
import com.novelreader.app.data.local.ChapterEntity
import com.novelreader.app.data.local.NovelEntity
import com.novelreader.app.ui.*
import com.novelreader.app.ui.theme.NovelReaderTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    companion object {
        /** 離開 App 時正在閱讀的小說；從閱讀頁返回時清除 */
        private const val KEY_LAST_READER_NOVEL = "last_reader_novel"
    }

    /** 桌面小工具要求開啟的小說（novelId 與是否自動朗讀） */
    private var widgetRequest by mutableStateOf<Pair<String, Boolean>?>(null)

    private fun handleWidgetIntent(intent: android.content.Intent?) {
        val id = intent?.getStringExtra(com.novelreader.app.widget.NowPlayingWidget.EXTRA_NOVEL_ID) ?: return
        widgetRequest = id to intent.getBooleanExtra(com.novelreader.app.widget.NowPlayingWidget.EXTRA_AUTO_READ, false)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleWidgetIntent(intent)
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    @android.annotation.SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        try {
            startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$packageName")
                )
            )
        } catch (e: Exception) {
            try {
                startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) { }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            handleWidgetIntent(intent)
            // 按 Home 離開後 App 被系統回收，重新開啟時回到原本在讀的書（章節與段落由閱讀頁自己還原）
            if (widgetRequest == null) {
                getSharedPreferences("app_prefs", MODE_PRIVATE).getString(KEY_LAST_READER_NOVEL, null)?.let {
                    widgetRequest = it to false
                }
            }
        }

        // Android 13+ 需要通知權限才能顯示背景下載通知
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val app = application as NovelApplication
        val repository = app.repository
        lifecycleScope.launch {
            repository.migrateXszjPagedChapters()
            // 連載中的小說：進入 App 時在背景自動更新最新章節
            val newCount = try { repository.autoSyncOngoingNovels() } catch (e: Exception) { 0 }
            if (newCount > 0) {
                Toast.makeText(this@MainActivity, "連載小說已自動更新 $newCount 個新章節", Toast.LENGTH_LONG).show()
            }
        }

        setContent {
            NovelReaderTheme {
                val navController = rememberNavController()
                val novels by repository.getAllNovels().collectAsState(initial = emptyList())

                var showAddDialog by remember { mutableStateOf(false) }
                var inputUrl by remember { mutableStateOf("") }
                var isImporting by remember { mutableStateOf(false) }
                var showBatteryDialog by remember { mutableStateOf(false) }
                val appPrefs = remember { getSharedPreferences("app_prefs", MODE_PRIVATE) }

                // 只有該頁仍在最上層才返回：避免連按返回、或匯入完成時使用者早已離開，多退一頁變成空白畫面
                fun goBack(from: androidx.navigation.NavBackStackEntry) {
                    if (navController.currentBackStackEntry?.id == from.id) navController.popBackStack()
                }

                fun showImported(imported: com.novelreader.app.data.repository.ImportedNovel) {
                    if (imported.isPartial) {
                        Toast.makeText(
                            this@MainActivity,
                            "已加入書架，但目錄沒抓完整，只有 ${imported.chapterCount} 章。請稍後到作品頁按同步補齊",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        Toast.makeText(this@MainActivity, "成功加入書架！", Toast.LENGTH_SHORT).show()
                    }
                }

                fun startDownload(novelId: String) {
                    repository.startDownloadAllChapters(novelId)
                    Toast.makeText(this@MainActivity, "已在背景開始整部下載，可鎖屏或離開 App", Toast.LENGTH_SHORT).show()
                    // 首次下載時提示關閉電池最佳化，讓鎖屏後下載不被系統中斷
                    if (!isIgnoringBatteryOptimizations() && !appPrefs.getBoolean("battery_prompted", false)) {
                        showBatteryDialog = true
                    }
                }

                // 用 snapshotFlow 而不是以 widgetRequest 當 key：清空 widgetRequest 時才不會取消進行中的跳轉
                LaunchedEffect(Unit) {
                    snapshotFlow { widgetRequest }.filterNotNull().collect { (id, autoRead) ->
                        widgetRequest = null
                        withContext(Dispatchers.Main) {
                            // 書可能已被刪除
                            if (repository.getNovelById(id) == null) {
                                appPrefs.edit().remove(KEY_LAST_READER_NOVEL).apply()
                                return@withContext
                            }
                            val current = navController.currentBackStackEntry
                            val sameReaderOpen = current?.destination?.route?.startsWith("reader/") == true &&
                                current.arguments?.getString("novelId") == id
                            // 已在同一本書的閱讀頁（可能正在朗讀）：只要回到前景即可，不重開
                            if (!sameReaderOpen) {
                                navController.navigate("reader/$id/-1?autoRead=$autoRead") {
                                    popUpTo("bookshelf")
                                }
                            }
                        }
                    }
                }

                NavHost(navController = navController, startDestination = "bookshelf") {
                    // 1. 書架主頁
                    composable("bookshelf") {
                        BookshelfScreen(
                            novels = novels,
                            onNovelClick = { novelId ->
                                navController.navigate("novel_detail/$novelId")
                            },
                            onReadNovel = { novelId, chapterIndex ->
                                navController.navigate("reader/$novelId/$chapterIndex")
                            },
                            onAddClick = { showAddDialog = true },
                            onOpenWebClick = { navController.navigate("web_browser") },
                            onOpenSettings = { navController.navigate("settings") },
                            onDownloadAll = { novelId -> startDownload(novelId) },
                            onDeleteNovel = { novel ->
                                lifecycleScope.launch {
                                    repository.deleteNovel(novel)
                                }
                            }
                        )
                    }

                    // 2. 書籍詳情與章節目錄
                    composable(
                        "novel_detail/{novelId}",
                        arguments = listOf(navArgument("novelId") { type = NavType.StringType })
                    ) { backStackEntry ->
                        val novelId = backStackEntry.arguments?.getString("novelId") ?: return@composable
                        val novel by repository.getNovelFlow(novelId).collectAsState(initial = null)
                        val chapters by repository.getChapterListFlow(novelId).collectAsState(initial = emptyList())

                        NovelDetailScreen(
                            novel = novel,
                            chapters = chapters,
                            onBack = { goBack(backStackEntry) },
                            onChapterClick = { index ->
                                navController.navigate("reader/$novelId/$index")
                            },
                            onDownloadAll = { startDownload(novelId) },
                            onSyncLatestChapters = { callback ->
                                lifecycleScope.launch {
                                    Toast.makeText(this@MainActivity, "正在檢查並同步最新章節...", Toast.LENGTH_SHORT).show()
                                    try {
                                        val result = repository.syncLatestChapters(novelId)
                                        if (result.isSuccess) {
                                            val newCount = result.getOrNull() ?: 0
                                            if (newCount > 0) {
                                                Toast.makeText(this@MainActivity, "同步成功！新增了 $newCount 個最新章節", Toast.LENGTH_LONG).show()
                                            } else {
                                                Toast.makeText(this@MainActivity, "目前已是最新章節，無新內容", Toast.LENGTH_SHORT).show()
                                            }
                                        } else {
                                            Toast.makeText(this@MainActivity, "同步失敗：${result.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                                        }
                                    } finally {
                                        callback()
                                    }
                                }
                            },
                            onDownloadSingleChapter = { chapterIndex, callback ->
                                lifecycleScope.launch {
                                    try {
                                        val result = repository.downloadSingleChapter(novelId, chapterIndex)
                                        if (result.isSuccess) {
                                            Toast.makeText(this@MainActivity, "該章節下載完成！", Toast.LENGTH_SHORT).show()
                                        } else {
                                            Toast.makeText(this@MainActivity, "下載失敗：${result.exceptionOrNull()?.message}", Toast.LENGTH_SHORT).show()
                                        }
                                    } finally {
                                        callback()
                                    }
                                }
                            }
                        )
                    }

                    // 3. 離線閱讀器
                    composable(
                        "reader/{novelId}/{chapterIndex}?autoRead={autoRead}",
                        arguments = listOf(
                            navArgument("novelId") { type = NavType.StringType },
                            navArgument("chapterIndex") { type = NavType.IntType },
                            navArgument("autoRead") { type = NavType.BoolType; defaultValue = false }
                        )
                    ) { backStackEntry ->
                        val novelId = backStackEntry.arguments?.getString("novelId") ?: return@composable
                        val requestedChapterIndex = backStackEntry.arguments?.getInt("chapterIndex") ?: 0

                        var resolvedChapterIndex by remember { mutableStateOf<Int?>(null) }

                        LaunchedEffect(novelId, requestedChapterIndex) {
                            val novel = repository.getNovelById(novelId)
                            if (novel != null) {
                                resolvedChapterIndex = if (requestedChapterIndex == -1) novel.lastReadChapterIndex else requestedChapterIndex
                            } else {
                                resolvedChapterIndex = requestedChapterIndex
                            }
                        }

                        if (resolvedChapterIndex != null) {
                            DisposableEffect(novelId) {
                                appPrefs.edit().putString(KEY_LAST_READER_NOVEL, novelId).apply()
                                onDispose {
                                    // 只有在 App 還在前景時離開閱讀頁（按返回）才清除；
                                    // 系統回收畫面時保留，下次開 App 直接回到這本書
                                    val stillReading = navController.currentBackStackEntry?.destination?.route?.startsWith("reader/") == true
                                    if (!stillReading && this@MainActivity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                                        appPrefs.edit().remove(KEY_LAST_READER_NOVEL).apply()
                                    }
                                }
                            }
                            ReaderScreen(
                                novelId = novelId,
                                initialChapterIndex = resolvedChapterIndex!!,
                                repository = repository,
                                autoReadAloud = backStackEntry.arguments?.getBoolean("autoRead") ?: false,
                                onBack = { goBack(backStackEntry) }
                            )
                        }
                    }

                    // 設定與診斷記錄
                    composable("settings") { backStackEntry ->
                        SettingsScreen(onBack = { goBack(backStackEntry) })
                    }

                    // 4. 內建瀏覽器
                    composable("web_browser") { backStackEntry ->
                        WebBrowserScreen(
                            onBack = { goBack(backStackEntry) },
                            onImportHtml = { url, html ->
                                lifecycleScope.launch {
                                    Toast.makeText(this@MainActivity, "正在解析並加入書架...", Toast.LENGTH_SHORT).show()
                                    val result = repository.importNovelFromUrl(url, html)
                                    if (result.isSuccess) {
                                        showImported(result.getOrThrow())
                                        goBack(backStackEntry)
                                    } else {
                                        Toast.makeText(this@MainActivity, "匯入失敗：${result.exceptionOrNull()?.message}", Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        )
                    }
                }

                if (showBatteryDialog) {
                    AlertDialog(
                        onDismissRequest = {
                            showBatteryDialog = false
                            appPrefs.edit().putBoolean("battery_prompted", true).apply()
                        },
                        title = { Text("允許鎖屏時持續下載") },
                        text = { Text("為避免鎖屏或長時間下載時被系統省電機制中斷，請在接下來的畫面選擇「允許」忽略電池最佳化。") },
                        confirmButton = {
                            Button(onClick = {
                                showBatteryDialog = false
                                appPrefs.edit().putBoolean("battery_prompted", true).apply()
                                requestIgnoreBatteryOptimizations()
                            }) { Text("前往設定") }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                showBatteryDialog = false
                                appPrefs.edit().putBoolean("battery_prompted", true).apply()
                            }) { Text("稍後") }
                        }
                    )
                }

                // 貼網址匯入對話框
                if (showAddDialog) {
                    AlertDialog(
                        onDismissRequest = { if (!isImporting) showAddDialog = false },
                        title = { Text("貼上小說網址") },
                        text = {
                            Column {
                                Text("支援 czbooks、小說之家 (xszj.org)、愛下電子書 (ixdzs.tw)、稷下書院 (novel543.com) 或一般小說網站首頁 / 目錄頁網址：", style = MaterialTheme.typography.bodySmall)
                                Spacer(modifier = Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = inputUrl,
                                    onValueChange = { inputUrl = it },
                                    label = { Text("小說網址 (https://...)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                if (isImporting) {
                                    Spacer(modifier = Modifier.height(8.dp))
                                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                }
                            }
                        },
                        confirmButton = {
                            Button(
                                enabled = inputUrl.isNotBlank() && !isImporting,
                                onClick = {
                                    isImporting = true
                                    lifecycleScope.launch {
                                        val result = repository.importNovelFromUrl(inputUrl.trim())
                                        isImporting = false
                                        if (result.isSuccess) {
                                            showImported(result.getOrThrow())
                                            showAddDialog = false
                                            inputUrl = ""
                                        } else {
                                            Toast.makeText(
                                                this@MainActivity,
                                                "直接連線被擋或解析失敗。建議使用右上角「地球」圖示內建瀏覽器打開並加入書架！",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                }
                            ) {
                                Text("匯入")
                            }
                        },
                        dismissButton = {
                            TextButton(
                                enabled = !isImporting,
                                onClick = { showAddDialog = false }
                            ) {
                                Text("取消")
                            }
                        }
                    )
                }
            }
        }
    }
}
