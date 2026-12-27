package com.novelreader.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import com.novelreader.app.data.local.ChapterEntity

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(
    novelId: String,
    initialChapterIndex: Int,
    repository: com.novelreader.app.data.repository.NovelRepository,
    autoReadAloud: Boolean = false,
    onBack: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember { context.getSharedPreferences("reader_prefs", android.content.Context.MODE_PRIVATE) }
    val coroutineScope = rememberCoroutineScope()

    var chapterIndex by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(initialChapterIndex) }
    // 頁面被系統回收後重建時為 true。此時存下的章節可能比較舊（鎖屏朗讀期間自動換過章），改用資料庫裡的閱讀進度
    var wasRestored by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    // 還原完成前不載入章節，避免用舊章節覆蓋資料庫裡的閱讀進度
    var isRestoring by remember { mutableStateOf(wasRestored) }
    LaunchedEffect(Unit) {
        if (isRestoring) {
            val last = repository.getNovelById(novelId)?.lastReadChapterIndex ?: -1
            if (last >= 0 && last != chapterIndex) chapterIndex = last
            isRestoring = false
        }
        wasRestored = true
    }
    // 從小工具進來要自動朗讀：只觸發一次，頁面被系統回收後還原時不再自動開始
    var autoReadPending by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(autoReadAloud) }

    // 目錄不含內文；內文只讀目前這一章，避免整本書載入記憶體
    val chapters by remember(novelId) { repository.getChapterListFlow(novelId) }.collectAsState(initial = emptyList())
    val loadedChapter by remember(novelId, chapterIndex) { repository.getChapterFlow(novelId, chapterIndex) }
        .collectAsState(initial = null)
    // 剛換章時 loadedChapter 可能還是上一章，等新的讀進來再顯示
    val chapter = loadedChapter?.takeIf { it.chapterIndex == chapterIndex }
    val chapterTitle = chapter?.title ?: chapters.find { it.chapterIndex == chapterIndex }?.title

    val hasPrevious = chapterIndex > 0
    val hasNext = chapters.isNotEmpty() && chapterIndex < chapters.size - 1

    var isLoadingChapter by remember { mutableStateOf(false) }
    var chapterError by remember { mutableStateOf<String?>(null) }
    var retryTrigger by remember { mutableStateOf(0) }

    var isFirstLaunch by remember { mutableStateOf(true) }
    var isReadyToRecord by remember { mutableStateOf(false) }
    val lazyListState = androidx.compose.foundation.lazy.rememberLazyListState()

    // UI 相關狀態
    var showBars by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }

    val ttsManagerRef = remember { arrayOfNulls<com.novelreader.app.tts.TtsManager>(1) }
    // 朗讀中的章節（用來記錄朗讀進度）
    val ttsChapterRef = remember { intArrayOf(-1) }
    // 畫面已經捲到的朗讀段落；鎖屏時畫面不動，會落後於實際朗讀的段落
    val shownTtsIdxRef = remember { intArrayOf(-1) }

    val saveCurrentPosition = { targetChapterIndex: Int ->
        // 畫面還沒跟上朗讀時，捲動位置是舊的，不可蓋掉朗讀已記下的位置
        val ttsIdx = ttsManagerRef[0]?.currentParagraphIndex ?: -1
        val behindTts = ttsChapterRef[0] == targetChapterIndex && ttsIdx >= 0 && shownTtsIdxRef[0] != ttsIdx
        if (isReadyToRecord && !behindTts) {
            val idx = lazyListState.firstVisibleItemIndex
            val offset = lazyListState.firstVisibleItemScrollOffset
            prefs.edit()
                .putInt("pos_${novelId}_${targetChapterIndex}", idx)
                .putInt("offset_${novelId}_${targetChapterIndex}", offset)
                .apply()
        }
    }

    fun switchChapter(newIndex: Int) {
        if (newIndex >= 0 && (chapters.isEmpty() || newIndex < chapters.size)) {
            saveCurrentPosition(chapterIndex)
            isReadyToRecord = false
            coroutineScope.launch {
                chapterIndex = newIndex
            }
        }
    }

    // TTS 讀完本章時呼叫（實際內容在下方 ttsManager 建立後設定，避免互相參照）
    val autoNextRef = remember { arrayOf<() -> Unit>({}) }
    val ttsJobRef = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    // 通知列朗讀控制：書名與目前朗讀的章節名稱
    val novelTitleRef = remember { arrayOf("") }
    val readAloudChapterTitleRef = remember { arrayOf("") }
    LaunchedEffect(novelId) {
        val novel = repository.getNovelById(novelId)
        novelTitleRef[0] = novel?.title.orEmpty()
        if (novel != null) {
            com.novelreader.app.widget.NowPlayingWidget.setCurrentNovel(
                context, novelId, novel.title, novel.lastReadChapterTitle
            )
        }
    }
    // 朗讀進行中（含換章下載的空檔，避免空檔時螢幕立刻熄滅）
    var readAloudActive by remember { mutableStateOf(false) }
    fun notifyReadAloud(playing: Boolean, chapterTitle: String? = null) {
        readAloudActive = playing
        if (chapterTitle != null) readAloudChapterTitleRef[0] = chapterTitle
        com.novelreader.app.tts.ReadAloudService.update(
            context, novelTitleRef[0].ifBlank { "小說閱讀器" }, readAloudChapterTitleRef[0], playing
        )
    }

    // 閱讀中同步目錄可能重新編號：記住這一頁是哪一章，編號變了就跟過去，不要突然顯示成別章
    val shownChapterIdRef = remember(novelId, chapterIndex) { arrayOfNulls<String>(1) }
    if (shownChapterIdRef[0] == null) shownChapterIdRef[0] = chapter?.chapterId
    LaunchedEffect(chapters) {
        val id = shownChapterIdRef[0] ?: return@LaunchedEffect
        val newIndex = chapters.find { it.chapterId == id }?.chapterIndex ?: return@LaunchedEffect
        if (newIndex != chapterIndex) {
            if (ttsChapterRef[0] == chapterIndex) ttsChapterRef[0] = newIndex
            isReadyToRecord = false
            chapterIndex = newIndex
        }
    }

    // 處理當前章節載入、即時下載、閱讀進度更新與背景預載後續 2 章
    LaunchedEffect(novelId, chapterIndex, retryTrigger, isRestoring) {
        if (isRestoring) return@LaunchedEffect
        val targetIndex = chapterIndex
        val currentChapter = repository.getChapter(novelId, targetIndex)
        if (currentChapter != null) {
            if (currentChapter.isDownloaded && !currentChapter.content.isNullOrBlank()) {
                isLoadingChapter = false
                chapterError = null
                if (chapterIndex == targetIndex) {
                    repository.updateReadingProgress(novelId, currentChapter.chapterId, currentChapter.title, targetIndex)
                }
                prefetchNextChapters(repository, novelId, targetIndex)
            } else {
                isLoadingChapter = true
                chapterError = null

                val result = repository.downloadSingleChapter(novelId, targetIndex)
                if (result.isSuccess) {
                    isLoadingChapter = false
                    chapterError = null
                    val updated = repository.getChapter(novelId, targetIndex)
                    if (updated != null && chapterIndex == targetIndex) {
                        repository.updateReadingProgress(novelId, updated.chapterId, updated.title, targetIndex)
                    }
                    prefetchNextChapters(repository, novelId, targetIndex)
                } else {
                    isLoadingChapter = false
                    chapterError = result.exceptionOrNull()?.message ?: "章節下載失敗，請檢查網路連線"
                    // 下載失敗時，絕不覆蓋原有閱讀進度
                }
            }
        }
    }

    var fontSize by remember {
        mutableStateOf(prefs.getInt("font_size", 18))
    }
    var isNightMode by remember {
        mutableStateOf(prefs.getBoolean("is_night_mode", false))
    }

    // 當數值改變時儲存偏好
    fun updateFontSize(newSize: Int) {
        fontSize = newSize
        prefs.edit().putInt("font_size", newSize).apply()
    }

    fun updateNightMode(night: Boolean) {
        isNightMode = night
        prefs.edit().putBoolean("is_night_mode", night).apply()
    }

    // TTS 管理器
    var speechRate by remember {
        mutableStateOf(prefs.getFloat("tts_speech_rate", 1.0f))
    }

    var useTraditional by remember {
        mutableStateOf(prefs.getBoolean("simp_to_trad", true))
    }

    var lineHeightMult by remember {
        mutableStateOf(prefs.getFloat("line_height", 1.8f))
    }

    // 將章節內容按行切分成段落（段落 0 為標題）
    val paragraphs = remember(chapter?.title, chapter?.content, useTraditional) {
        buildReaderParagraphs(chapter, useTraditional)
    }

    val ttsManager = remember {
        com.novelreader.app.tts.TtsManager(
            context = context,
            onChapterFinished = {
                autoNextRef[0]()
            },
            onParagraphStarted = { idx ->
                // 畫面滾動由下面的 LaunchedEffect(ttsManager.currentParagraphIndex) 處理；
                // 鎖屏時畫面不會更新，所以每唸一段就直接記下位置，解鎖或重開時才會停在正確的段落
                val ttsChapter = ttsChapterRef[0]
                if (ttsChapter >= 0) {
                    prefs.edit()
                        .putInt("pos_${novelId}_${ttsChapter}", idx)
                        .putInt("offset_${novelId}_${ttsChapter}", 0)
                        .apply()
                }
            },
            onError = { errMsg ->
                notifyReadAloud(false)
                android.widget.Toast.makeText(context, errMsg, android.widget.Toast.LENGTH_LONG).show()
            }
        ).apply {
            updateSpeechRate(speechRate)
            ttsManagerRef[0] = this
        }
    }

    // 當離開頁面時停止 TTS 並釋放
    DisposableEffect(Unit) {
        onDispose {
            com.novelreader.app.tts.ReadAloudService.listener = null
            com.novelreader.app.tts.ReadAloudService.dismiss(context)
            ttsManager.release()
        }
    }

    /**
     * 朗讀指定章節（從頭）：未下載的章節先下載完成再唸，避免唸到「尚未下載」提示就跳過。
     * 不依賴畫面重組，鎖屏時也能接續下一章。
     */
    fun readChapterAloud(index: Int, startParagraph: Int = 0, keepRetrying: Boolean = false) {
        ttsJobRef[0]?.cancel()
        ttsJobRef[0] = coroutineScope.launch {
            var ch = repository.getChapter(novelId, index) ?: return@launch
            notifyReadAloud(true, ch.title)
            if (!ch.isDownloaded || ch.content.isNullOrBlank()) {
                var result = repository.downloadSingleChapter(novelId, index)
                if (keepRetrying) {
                    // 自動接下一章時多半鎖著螢幕：短暫斷網就等一下再試，不要直接停止
                    for (waitSeconds in listOf(5, 10, 20, 30, 60)) {
                        if (!isTemporaryDownloadError(result.exceptionOrNull())) break
                        delay(waitSeconds * 1000L)
                        result = repository.downloadSingleChapter(novelId, index)
                    }
                }
                if (result.isFailure) {
                    notifyReadAloud(false)
                    android.widget.Toast.makeText(context, "第 ${index + 1} 章下載失敗，已停止朗讀", android.widget.Toast.LENGTH_LONG).show()
                    return@launch
                }
                ch = repository.getChapter(novelId, index) ?: return@launch
            }
            if (chapterIndex != index) return@launch
            // 重試成功後，畫面不要停在「章節下載失敗」
            chapterError = null
            ttsChapterRef[0] = index
            // 鎖屏時載入章節的流程不會跑，這裡直接記錄閱讀進度
            repository.updateReadingProgress(novelId, ch.chapterId, ch.title, index)
            val list = buildReaderParagraphs(ch, useTraditional)
            ttsManager.speakParagraphs(list, startParagraph.coerceIn(0, (list.size - 1).coerceAtLeast(0)))
            // 鎖屏時畫面的預先下載不會執行，這裡先抓後兩章，換章才不用等。
            // 另開工作：暫停或換章不必中斷下載，也不會讓「朗讀準備中」的判斷一直成立
            coroutineScope.launch { prefetchNextChapters(repository, novelId, index) }
        }
    }

    // 讀完一章後自動切到下一章並繼續朗讀
    autoNextRef[0] = {
        val next = chapterIndex + 1
        if (chapters.isNotEmpty() && next < chapters.size) {
            switchChapter(next)
            readChapterAloud(next, keepRetrying = true)
        } else {
            notifyReadAloud(false)
            android.widget.Toast.makeText(context, "已讀完最後一章", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    val isReadingAloud = ttsManager.isSpeaking

    /** 換章；若正在朗讀，新章節從頭接著唸 */
    fun goToChapter(index: Int) {
        val reading = ttsManager.isSpeaking || ttsJobRef[0]?.isActive == true
        switchChapter(index)
        if (reading) {
            ttsManager.stop()
            readChapterAloud(index)
        } else {
            // 暫停中換章：通知上的章節名稱跟著更新
            chapters.find { it.chapterIndex == index }?.let { notifyReadAloud(false, it.title) }
        }
    }

    fun pauseReadAloud() {
        ttsJobRef[0]?.cancel()
        ttsManager.stop()
        notifyReadAloud(false)
    }

    fun toggleReadAloud() {
        if (ttsManager.isSpeaking || ttsJobRef[0]?.isActive == true) {
            pauseReadAloud()
        } else if (chapter != null && chapter.isDownloaded && !chapter.content.isNullOrBlank()) {
            val currentVisibleIdx = lazyListState.firstVisibleItemIndex.coerceIn(0, (paragraphs.size - 1).coerceAtLeast(0))
            ttsChapterRef[0] = chapterIndex
            // 先更新通知再開始唸：若語音引擎立刻回報錯誤，通知才會停在「已暫停」
            notifyReadAloud(true, chapter.title)
            ttsManager.speakParagraphs(paragraphs, currentVisibleIdx)
        } else {
            readChapterAloud(chapterIndex)
        }
    }

    // 通知列 / 鎖定畫面的朗讀按鈕。鎖屏時畫面不會重組，所以只用即時狀態（chapterIndex、ttsManager）
    val readAloudListener = remember {
        object : com.novelreader.app.tts.ReadAloudService.Listener {
            override fun onPlay() {
                if (ttsManager.isSpeaking || ttsJobRef[0]?.isActive == true) return
                // 暫停期間換過章節就改唸目前這一章，不接續舊章節
                if (ttsChapterRef[0] == chapterIndex && ttsManager.resume()) notifyReadAloud(ttsManager.isSpeaking) else readChapterAloud(chapterIndex)
            }
            override fun onPause() = pauseReadAloud()
            override fun onNext() {
                if (chapters.isNotEmpty() && chapterIndex < chapters.size - 1) goToChapter(chapterIndex + 1)
            }
            override fun onPrevious() {
                if (chapterIndex > 0) goToChapter(chapterIndex - 1)
            }
            override fun onClose() {
                readAloudActive = false
                ttsJobRef[0]?.cancel()
                ttsManager.stop()
            }
        }
    }
    LaunchedEffect(Unit) {
        com.novelreader.app.tts.ReadAloudService.listener = readAloudListener
        // 閱讀頁開著時，桌面小工具的按鈕改為直接控制朗讀
        com.novelreader.app.widget.NowPlayingWidget.refresh(context)
        // 從桌面小工具按播放進來：從上次閱讀的位置開始朗讀
        if (autoReadPending) {
            autoReadPending = false
            readChapterAloud(chapterIndex, prefs.getInt("pos_${novelId}_${chapterIndex}", 0))
        }
    }

    // 朗讀時螢幕保持開啟；暫停、停止或離開閱讀頁後恢復系統的自動熄滅
    val readerView = androidx.compose.ui.platform.LocalView.current
    var keepScreenOnSetting by remember { mutableStateOf(prefs.getBoolean("tts_keep_screen_on", true)) }
    val keepScreenOn = readAloudActive && keepScreenOnSetting
    DisposableEffect(readerView, keepScreenOn) {
        readerView.keepScreenOn = keepScreenOn
        onDispose { readerView.keepScreenOn = false }
    }

    // 當 TTS 唸到某一行時，自動滾動到該行
    LaunchedEffect(ttsManager.currentParagraphIndex) {
        val curIdx = ttsManager.currentParagraphIndex
        try {
            if (curIdx >= 0 && curIdx < paragraphs.size) {
                lazyListState.animateScrollToItem(curIdx)
            }
        } finally {
            shownTtsIdxRef[0] = curIdx
        }
    }

    // 根據主題設定背景色（羊皮紙/米白/深黑）
    val bgTheme = prefs.getString("bg_theme", "white")
    val backgroundColor = if (isNightMode) MaterialTheme.colorScheme.background else if (bgTheme == "beige") Color(0xFFF9F6ED) else Color.White
    val barColor = MaterialTheme.colorScheme.surface
    val contentColor = if (isNightMode) MaterialTheme.colorScheme.onBackground else Color(0xFF2C2C2C)
    val iconTint = if (isNightMode) Color(0xFFCCCCCC) else Color(0xFF444444)

    val interactionSource = remember { MutableInteractionSource() }

    Scaffold(
        containerColor = backgroundColor,
        topBar = {
            AnimatedVisibility(
                visible = showBars,
                enter = slideInVertically(initialOffsetY = { -it }),
                exit = slideOutVertically(targetOffsetY = { -it })
            ) {
            TopAppBar(
                title = {
                    Text(
                        text = chapterTitle?.let { if (useTraditional) com.novelreader.app.utils.ChineseConverter.toTraditional(it) else it } ?: "閱讀器",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = contentColor,
                        maxLines = 1
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回目錄", tint = iconTint)
                    }
                },
                actions = {
                    // 單章下載／重試按鈕（若本章未下載）
                    if (chapter != null && !chapter.isDownloaded) {
                        IconButton(
                            onClick = { retryTrigger++ }
                        ) {
                            if (isLoadingChapter) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = iconTint)
                            } else {
                                Icon(Icons.Default.Download, contentDescription = "下載本章", tint = iconTint)
                            }
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = barColor,
                    titleContentColor = contentColor,
                    navigationIconContentColor = iconTint,
                    actionIconContentColor = iconTint
                )
            )
            }
        },
        bottomBar = {
            AnimatedVisibility(
                visible = showBars,
                enter = slideInVertically(initialOffsetY = { it }),
                exit = slideOutVertically(targetOffsetY = { it })
            ) {
            BottomAppBar(
                containerColor = barColor,
                contentColor = contentColor
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = { if (hasPrevious) goToChapter(chapterIndex - 1) },
                        enabled = hasPrevious,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = if (isNightMode) Color(0xFF90CAF9) else MaterialTheme.colorScheme.primary,
                            disabledContentColor = if (isNightMode) Color(0xFF555555) else Color.LightGray
                        )
                    ) {
                        Icon(Icons.AutoMirrored.Filled.NavigateBefore, contentDescription = null)
                        Text("上一章")
                    }

                    IconButton(onClick = { onBack() }) {
                        Icon(Icons.Default.MenuBook, contentDescription = "目錄")
                    }

                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "設定")
                    }

                    IconButton(onClick = { toggleReadAloud() }) {
                        Icon(
                            if (isReadingAloud) Icons.Default.StopCircle else Icons.Default.RecordVoiceOver,
                            contentDescription = if (isReadingAloud) "停止朗讀" else "朗讀",
                            tint = if (isReadingAloud) MaterialTheme.colorScheme.primary else LocalContentColor.current
                        )
                    }

                    IconButton(onClick = { updateNightMode(!isNightMode) }) {
                        Icon(if (isNightMode) Icons.Default.LightMode else Icons.Default.DarkMode, contentDescription = "切換夜間模式")
                    }

                    TextButton(
                        onClick = { if (hasNext) goToChapter(chapterIndex + 1) },
                        enabled = hasNext,
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = if (isNightMode) Color(0xFF90CAF9) else MaterialTheme.colorScheme.primary,
                            disabledContentColor = if (isNightMode) Color(0xFF555555) else Color.LightGray
                        )
                    ) {
                        Text("下一章")
                        Icon(Icons.AutoMirrored.Filled.NavigateNext, contentDescription = null)
                    }
                }
            }
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(backgroundColor)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null
                ) { showBars = !showBars }
        ) {
            if (isLoadingChapter) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "正在即時下載「${chapterTitle ?: "目前章節"}」...",
                        style = MaterialTheme.typography.bodyLarge,
                        color = contentColor
                    )
                }
            } else if (chapterError != null) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(48.dp)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "章節下載失敗",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = contentColor
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = chapterError ?: "未知錯誤",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(20.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = { retryTrigger++ }) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("重試下載")
                        }
                        if (hasPrevious) {
                            OutlinedButton(onClick = { goToChapter(chapterIndex - 1) }) {
                                Text("返回上一章")
                            }
                        }
                    }
                }
            } else {
                // 進入或切換章節時的滾動控制：
                // 還原當前章節的歷史閱讀段落與 offset
                LaunchedEffect(chapter?.chapterIndex, paragraphs) {
                    if (paragraphs.isNotEmpty()) {
                        val savedIdx = prefs.getInt("pos_${novelId}_${chapterIndex}", 0)
                        val savedOffset = prefs.getInt("offset_${novelId}_${chapterIndex}", 0)
                        if (savedIdx in 0 until paragraphs.size) {
                            lazyListState.scrollToItem(savedIdx, savedOffset)
                        } else {
                            lazyListState.scrollToItem(0, 0)
                        }
                        isFirstLaunch = false
                        // 朗讀位置就是剛還原的位置，畫面已經跟上
                        if (ttsChapterRef[0] == chapterIndex) shownTtsIdxRef[0] = ttsManager.currentParagraphIndex
                        delay(50)
                        isReadyToRecord = true
                    }
                }

                val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current

                // 當手動滑動或 TTS 滾動時，即時記憶當前閱讀段落 (debounce以避免頻繁寫入)
                LaunchedEffect(chapterIndex) {
                    @OptIn(kotlinx.coroutines.FlowPreview::class)
                    snapshotFlow { Pair(lazyListState.firstVisibleItemIndex, lazyListState.firstVisibleItemScrollOffset) }
                        .debounce(500L)
                        .collect {
                            saveCurrentPosition(chapterIndex)
                        }
                }

                DisposableEffect(lifecycleOwner, novelId, chapterIndex) {
                    val currentChapterForDispose = chapterIndex
                    val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                        if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP || event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                            saveCurrentPosition(currentChapterForDispose)
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)

                    onDispose {
                        saveCurrentPosition(currentChapterForDispose)
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                val highlightBg = if (isNightMode) Color(0xFF3E2723) else Color(0xFFFFF9C4) // 高亮行背景 (夜間微暗琥珀 / 日間淡黃)
                val highlightColor = if (isNightMode) Color(0xFFFFD54F) else Color(0xFFE65100) // 高亮文字加強

                val textFontSize = fontSize.sp
                val textLineHeight = (fontSize * lineHeightMult).sp
                val titleFontSize = (fontSize + 4).sp
                val titleLineHeight = ((fontSize + 4) * lineHeightMult).sp

                val currentPlayingIdx = ttsManager.currentParagraphIndex

                androidx.compose.foundation.lazy.LazyColumn(
                    state = lazyListState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 20.dp),
                    contentPadding = PaddingValues(top = 16.dp, bottom = 80.dp)
                ) {
                    items(
                        count = paragraphs.size,
                        key = { idx -> idx },
                        contentType = { idx -> if (idx == 0) "title" else "paragraph" }
                    ) { idx ->
                        val isHighlighted = (currentPlayingIdx == idx)
                        val text = paragraphs[idx]

                        ParagraphItem(
                            text = text,
                            isTitle = idx == 0,
                            isHighlighted = isHighlighted,
                            fontSize = if (idx == 0) titleFontSize else textFontSize,
                            lineHeight = if (idx == 0) titleLineHeight else textLineHeight,
                            contentColor = contentColor,
                            highlightColor = highlightColor,
                            highlightBg = highlightBg
                        )
                    }

                    // 底部章節結束提示與下一章按鈕
                    if (paragraphs.isNotEmpty()) item(key = "chapter_footer") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (hasNext) {
                                Button(
                                    onClick = { goToChapter(chapterIndex + 1) },
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                                ) {
                                    Text("進入下一章")
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Icon(Icons.AutoMirrored.Filled.NavigateNext, contentDescription = null)
                                }
                            } else {
                                Text(
                                    text = "— 全書完結 / 已是最後一章 —",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.outline
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showSettings) {
            ModalBottomSheet(
                onDismissRequest = { showSettings = false },
                containerColor = MaterialTheme.colorScheme.surface,
                modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp)
                        .padding(bottom = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Text("外觀與排版", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                    // 背景主題選擇
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { updateNightMode(false); prefs.edit().putString("bg_theme", "white").apply() },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (!isNightMode && prefs.getString("bg_theme", "white") == "white") MaterialTheme.colorScheme.primaryContainer else Color.Transparent
                            )
                        ) {
                            Text("白色")
                        }
                        OutlinedButton(
                            onClick = { updateNightMode(false); prefs.edit().putString("bg_theme", "beige").apply() },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (!isNightMode && prefs.getString("bg_theme", "white") == "beige") MaterialTheme.colorScheme.primaryContainer else Color.Transparent
                            )
                        ) {
                            Text("米色")
                        }
                        OutlinedButton(
                            onClick = { updateNightMode(true) },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (isNightMode) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
                            )
                        ) {
                            Text("深色")
                        }
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    // 簡轉繁
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("簡體轉繁體", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = useTraditional,
                            onCheckedChange = {
                                useTraditional = it
                                prefs.edit().putBoolean("simp_to_trad", it).apply()
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    // 字體大小
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("字體大小", style = MaterialTheme.typography.bodyMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = { if (fontSize > 12) updateFontSize(fontSize - 2) }) {
                                Icon(Icons.Default.TextDecrease, contentDescription = "縮小")
                            }
                            Text("$fontSize", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 8.dp))
                            IconButton(onClick = { if (fontSize < 36) updateFontSize(fontSize + 2) }) {
                                Icon(Icons.Default.TextIncrease, contentDescription = "放大")
                            }
                        }
                    }

                    // 行距
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("行距", style = MaterialTheme.typography.bodyMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = {
                                if (lineHeightMult > 1.2f) {
                                    val newVal = lineHeightMult - 0.2f
                                    lineHeightMult = newVal
                                    prefs.edit().putFloat("line_height", newVal).apply()
                                }
                            }) {
                                Icon(Icons.Default.Remove, contentDescription = "縮小")
                            }
                            Text(String.format("%.1f", lineHeightMult), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 8.dp))
                            IconButton(onClick = {
                                if (lineHeightMult < 3.0f) {
                                    val newVal = lineHeightMult + 0.2f
                                    lineHeightMult = newVal
                                    prefs.edit().putFloat("line_height", newVal).apply()
                                }
                            }) {
                                Icon(Icons.Default.Add, contentDescription = "放大")
                            }
                        }
                    }

                    HorizontalDivider()

                    Text("語音朗讀設定", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedButton(
                            onClick = {
                                val nextRate = when {
                                    speechRate < 0.95f -> 1.0f
                                    speechRate < 1.15f -> 1.25f
                                    speechRate < 1.45f -> 1.5f
                                    else -> 0.8f
                                }
                                speechRate = nextRate
                                prefs.edit().putFloat("tts_speech_rate", nextRate).apply()
                                ttsManager.updateSpeechRate(nextRate)
                            }
                        ) {
                            Text("語速: ${speechRate}x")
                        }
                    }

                    // 朗讀時螢幕常亮
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("朗讀時螢幕常亮", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = keepScreenOnSetting,
                            onCheckedChange = {
                                keepScreenOnSetting = it
                                prefs.edit().putBoolean("tts_keep_screen_on", it).apply()
                            }
                        )
                    }
                }
            }
        }
    }
}

/** 斷網、逾時或網站限流這類過一會可能恢復的錯誤 */
internal fun isTemporaryDownloadError(error: Throwable?): Boolean {
    if (error is java.io.IOException) return true
    val message = error?.message ?: return false
    return listOf("HTTP 429", "HTTP 502", "HTTP 503", "HTTP 504").any { message.startsWith(it) }
}

private suspend fun prefetchNextChapters(
    repository: com.novelreader.app.data.repository.NovelRepository,
    novelId: String,
    currentChapterIndex: Int
) {
    for (i in 1..2) {
        val targetIndex = currentChapterIndex + i
        val nextChapter = repository.getChapter(novelId, targetIndex)
        if (nextChapter != null && (!nextChapter.isDownloaded || nextChapter.content.isNullOrBlank())) {
            repository.downloadSingleChapter(novelId, targetIndex)
        }
    }
}

@Composable
private fun ParagraphItem(
    text: String,
    isTitle: Boolean,
    isHighlighted: Boolean,
    fontSize: androidx.compose.ui.unit.TextUnit,
    lineHeight: androidx.compose.ui.unit.TextUnit,
    contentColor: Color,
    highlightColor: Color,
    highlightBg: Color
) {
    Text(
        text = text,
        fontSize = fontSize,
        lineHeight = lineHeight,
        color = if (isHighlighted) highlightColor else contentColor,
        fontWeight = if (isTitle) FontWeight.Bold else if (isHighlighted) FontWeight.SemiBold else FontWeight.Normal,
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (isHighlighted) Modifier.background(highlightBg) else Modifier
            )
            .padding(
                vertical = if (isTitle) 8.dp else 6.dp,
                horizontal = 4.dp
            )
    )
}

/** 將章節內容按行切成段落（段落 0 為標題），畫面顯示與語音朗讀共用 */
private fun buildReaderParagraphs(chapter: ChapterEntity?, useTraditional: Boolean): List<String> {
    val list = mutableListOf<String>()
    if (chapter != null) {
        val conv: (String) -> String = if (useTraditional) com.novelreader.app.utils.ChineseConverter::toTraditional else { t -> t }
        list.add(conv(chapter.title))
        val raw = conv(chapter.content ?: "")
        val lines = raw.lines().map { it.trim() }.filter { it.isNotBlank() }
        if (lines.isNotEmpty()) {
            list.addAll(lines)
        } else if (chapter.isDownloaded) {
            list.add("（本章內容為空）")
        } else {
            list.add("（尚未下載本章內容，請確認連線或整部下載）")
        }
    }
    return list
}
