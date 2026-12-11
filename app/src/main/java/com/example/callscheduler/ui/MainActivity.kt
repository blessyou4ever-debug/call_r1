package com.example.callscheduler.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.callscheduler.data.ai.CloudGeminiEngine
import com.example.callscheduler.data.calendar.CalendarSyncResult
import com.example.callscheduler.data.calendar.GoogleCalendarSyncManager
import com.example.callscheduler.data.local.datastore.AiSettingsDataStore
import com.example.callscheduler.data.local.db.ActionItemEntity
import com.example.callscheduler.data.local.db.AppDatabase
import com.example.callscheduler.data.local.db.CallRecordEntity
import com.example.callscheduler.service.CallAnalysisRunner
import com.example.callscheduler.service.CallMonitoringForegroundService
import com.example.callscheduler.service.ConfirmationNotificationHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        autoStartMonitoringServiceIfPermitted()

        val settingsDataStore = AiSettingsDataStore(this)
        val cloudDiagnosticEngine = CloudGeminiEngine(settingsDataStore)
        val dao = AppDatabase.getInstance(this).dao()
        val calendarManager = GoogleCalendarSyncManager(this)

        setContent {
            MaterialTheme {
                val scope = rememberCoroutineScope()

                var monitoringEnabled by remember { mutableStateOf(settingsDataStore.isMonitoringEnabled()) }
                val apiKey by settingsDataStore.apiKeyFlow.collectAsState(initial = "")
                val customCallDir by settingsDataStore.customCallDirFlow.collectAsState(initial = "")
                val preferredModel by settingsDataStore.preferredModelFlow.collectAsState(initial = "gemini-2.5-flash-lite")
                val actionItems by dao.observeAllActionItems().collectAsState(initial = emptyList())
                val callRecords by dao.observeAllCallRecords().collectAsState(initial = emptyList())

                var apiKeyInput by remember(apiKey) { mutableStateOf(apiKey) }
                var customDirInput by remember(customCallDir) { mutableStateOf(customCallDir) }
                var apiDiagnosticReport by remember { mutableStateOf<String?>(null) }
                var isDiagnosingApi by remember { mutableStateOf(false) }
                var customTestText by remember {
                    mutableStateOf("김대리님, 모레 오전 10시 반에 판교역 스타벅스에서 프로젝트 미팅 진행하시죠. 요청하신 견적서 자료도 검토해서 오늘 저녁에 다시 연락드리겠습니다.")
                }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) { _ ->
                    val readPermission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                        Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
                    if (ContextCompat.checkSelfPermission(this, readPermission) != android.content.pm.PackageManager.PERMISSION_GRANTED &&
                        settingsDataStore.getCustomTreeUri().isBlank()) {
                        Toast.makeText(this, "녹음 접근 권한을 허용하거나 녹음 폴더를 선택해 주세요.", Toast.LENGTH_LONG).show()
                    } else {
                        settingsDataStore.setMonitoringEnabled(true)
                        monitoringEnabled = true
                        val started = runCatching {
                            ContextCompat.startForegroundService(this, Intent(this, CallMonitoringForegroundService::class.java)
                                .setAction(CallMonitoringForegroundService.ACTION_RESET_BASELINE))
                        }.isSuccess
                        if (!started) {
                            settingsDataStore.setMonitoringEnabled(false)
                            monitoringEnabled = false
                        }
                        Toast.makeText(this, if (started) "새 녹음의 Gemini 자동 분석을 켰습니다."
                            else "감시를 시작하지 못했습니다.", Toast.LENGTH_LONG).show()
                    }
                }

                val folderPickerLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocumentTree()
                ) { treeUri: Uri? ->
                    if (treeUri != null) {
                        runCatching {
                            contentResolver.takePersistableUriPermission(
                                treeUri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        }
                        val resolvedPath = resolveTreeUriToFilePath(treeUri) ?: customDirInput
                        customDirInput = resolvedPath
                        scope.launch {
                            settingsDataStore.setCustomCallDir(resolvedPath, treeUri.toString())
                            reloadMonitoringDirectories(this@MainActivity)
                            Toast.makeText(
                                this@MainActivity,
                                "통화 녹음 폴더가 설정되었습니다 (기존 과거 파일은 자동 분석에서 제외됨): ${resolvedPath}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }

                val audioPickerLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument()
                ) { uri: Uri? ->
                    if (uri != null) {
                        scope.launch {
                            Toast.makeText(
                                this@MainActivity,
                                "선택한 오디오 파일을 불러오는 중입니다...",
                                Toast.LENGTH_SHORT
                            ).show()
                            val copiedFile = copyUriToCacheFile(this@MainActivity, uri)
                            if (copiedFile != null && copiedFile.length() > 0L) {
                                CallAnalysisRunner.triggerAnalysisNow(
                                    context = this@MainActivity,
                                    filePath = copiedFile.absolutePath,
                                    forceReprocess = true
                                )
                                Toast.makeText(
                                    this@MainActivity,
                                    "하단 [5. 최근 통화 분석 로그]에서 실시간 분석 진행 상태를 확인하세요!",
                                    Toast.LENGTH_LONG
                                ).show()
                            } else {
                                Toast.makeText(this@MainActivity, "오디오 파일을 읽을 수 없거나 비어 있습니다.", Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                }

                // 앱 실행 시 혹시 이전에 멈춰 있던 '⏳ 분석 진행 중...' 레코드가 있다면 1초 내에 자동 정상 복구!
                LaunchedEffect(Unit) {
                    if (settingsDataStore.isMonitoringEnabled() && settingsDataStore.getCurrentApiKey().isNotBlank()) {
                        runCatching { ContextCompat.startForegroundService(this@MainActivity,
                            Intent(this@MainActivity, CallMonitoringForegroundService::class.java)) }
                    }
                    scope.launch {
                        val cleaned = dao.cleanupStaleAnalyzingRecords(CallAnalysisRunner.activeFilePaths())
                        if (cleaned > 0) {
                            Toast.makeText(
                                this@MainActivity,
                                "이전에 멈춰 있던 분석 기록 ${cleaned}건을 정상 복구했습니다.",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }

                Scaffold(
                    topBar = {
                        Surface(tonalElevation = 3.dp, modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text("통화 녹음 자동 일정·할 일 관리 (v3.5)", style = MaterialTheme.typography.titleLarge)
                                Text(
                                    "과거 통화 녹음 자동 불러오기 완벽 차단 + 통화 종료 직후 새 녹음만 실시간 감지",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        }
                    }
                ) { innerPadding ->
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        item {
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("1. 권한 승인 · 수동 파일 선택 · 테스트", style = MaterialTheme.typography.titleMedium)
                                    Button(
                                        onClick = {
                                            val perms = mutableListOf(
                                                Manifest.permission.READ_CALENDAR,
                                                Manifest.permission.WRITE_CALENDAR
                                            )
                                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                                perms.add(Manifest.permission.READ_MEDIA_AUDIO)
                                                perms.add(Manifest.permission.POST_NOTIFICATIONS)
                                            } else {
                                                perms.add(Manifest.permission.READ_EXTERNAL_STORAGE)
                                            }
                                            if (apiKey.isBlank()) {
                                                Toast.makeText(this@MainActivity, "먼저 아래 Gemini API 키를 등록해 주세요.", Toast.LENGTH_LONG).show()
                                            } else permissionLauncher.launch(perms.toTypedArray())
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("권한 허용 및 Gemini 자동 감시 시작")
                                    }
                                    Text("감시를 켜면 새 녹음을 Gemini로 보내 분석합니다. 켜 둔 경우 재부팅 후 감시를 복구합니다.",
                                        style = MaterialTheme.typography.bodySmall)
                                    if (monitoringEnabled) {
                                        OutlinedButton(onClick = {
                                            settingsDataStore.setMonitoringEnabled(false)
                                            monitoringEnabled = false
                                            stopService(Intent(this@MainActivity, CallMonitoringForegroundService::class.java))
                                            androidx.work.WorkManager.getInstance(this@MainActivity).cancelAllWorkByTag("gemini-auto-monitor")
                                        }) { Text("자동 감시 중지") }
                                    }

                                    OutlinedButton(
                                        onClick = {
                                            runCatching {
                                                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                                                if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                                                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                                        data = Uri.parse("package:$packageName")
                                                    }
                                                    startActivity(intent)
                                                } else {
                                                    Toast.makeText(
                                                        this@MainActivity,
                                                        "이미 배터리 '제한 없음(최적화 제외)' 상태입니다!",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            }.onFailure {
                                                runCatching {
                                                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                                }
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("⚡ 배터리 '제한 없음' 1초 설정 (절전 모드 자동감지 누락 방지)")
                                    }

                                    FilledTonalButton(
                                        onClick = {
                                            audioPickerLauncher.launch(arrayOf("audio/*", "application/octet-stream", "*/*"))
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("내 폰의 통화 녹음 파일(.m4u/.m4a 등) 직접 선택하여 즉시 분석")
                                    }

                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                val foundName = withContext(Dispatchers.IO) {
                                                    CallMonitoringForegroundService.forceAnalyzeLatestRecordingInFolders(this@MainActivity)
                                                }
                                                if (foundName != null) {
                                                    Toast.makeText(
                                                        this@MainActivity,
                                                        "최신 통화 녹음(${foundName}) 1건을 수동으로 찾아 분석을 시작했습니다!",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                } else {
                                                    Toast.makeText(
                                                        this@MainActivity,
                                                        "감시 폴더에서 녹음 파일을 찾지 못했습니다. [2. 통화 녹음 폴더 경로 설정]에서 폴더를 지정해 주세요.",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                }
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("(수동 실행) 폴더 내 가장 최근 녹음 1건 지금 바로 분석하기")
                                    }

                                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                    Text("통화 문장 시뮬레이션 테스트", style = MaterialTheme.typography.labelLarge)
                                    OutlinedTextField(
                                        value = customTestText,
                                        onValueChange = { customTestText = it },
                                        label = { Text("테스트할 통화 대화 내용") },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            val samplePath = "/storage/emulated/0/Recordings/TPhoneCallRecords/김대리_01012345678_20261019143022.m4u"
                                            CallAnalysisRunner.triggerAnalysisNow(
                                                context = this@MainActivity,
                                                filePath = samplePath,
                                                simulatedTranscript = customTestText,
                                                forceReprocess = true
                                            )
                                            Toast.makeText(this@MainActivity, "시뮬레이션 분석을 즉시 실행했습니다.", Toast.LENGTH_SHORT).show()
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("위 대화 내용으로 일정 추출 및 푸시 알림 실행")
                                    }
                                }
                            }
                        }

                        item {
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("2. 통화 녹음 폴더 경로 설정 (기기·전화 앱별 맞춤)", style = MaterialTheme.typography.titleMedium)
                                    val statusDesc = if (customCallDir.isBlank()) {
                                        "현재: 통합 자동 감시 (삼성 Recordings/Call + T전화 TPhoneCallRecords 새 파일만 감시)"
                                    } else {
                                        val exists = File(customCallDir).exists()
                                        "현재 지정 경로: ${customCallDir} (${if (exists) "폴더 확인됨" else "SAF/폴더 감시 중"})"
                                    }
                                    Text(statusDesc, style = MaterialTheme.typography.bodySmall)

                                    FilledTonalButton(
                                        onClick = { folderPickerLauncher.launch(null) },
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text("스마트폰 폴더 탐색기로 통화 녹음 폴더 직접 선택 (권장)")
                                    }

                                    Text("또는 사용하는 전화 앱 기본 경로 빠른 선택:", style = MaterialTheme.typography.labelMedium)
                                    AiSettingsDataStore.DEFAULT_CALL_DIR_PRESETS.forEach { preset ->
                                        OutlinedButton(
                                            onClick = {
                                                customDirInput = preset.path
                                                scope.launch {
                                                    settingsDataStore.setCustomCallDir(preset.path)
                                                    reloadMonitoringDirectories(this@MainActivity)
                                                    Toast.makeText(
                                                        this@MainActivity,
                                                        "[${preset.label}] 경로로 설정되었습니다 (기존 파일 제외).",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text("${preset.label}: ${preset.path}", style = MaterialTheme.typography.bodySmall)
                                        }
                                    }

                                    OutlinedTextField(
                                        value = customDirInput,
                                        onValueChange = { customDirInput = it },
                                        label = { Text("직접 폴더 경로 입력 (비워두면 모든 경로 통합 감시)") },
                                        placeholder = { Text("/storage/emulated/0/Recordings/TPhoneCallRecords") },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true
                                    )

                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            onClick = {
                                                scope.launch {
                                                    settingsDataStore.setCustomCallDir(customDirInput)
                                                    reloadMonitoringDirectories(this@MainActivity)
                                                    Toast.makeText(
                                                        this@MainActivity,
                                                        "통화 녹음 폴더 경로가 저장되었습니다 (과거 녹음 제외).",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("경로 저장 및 감시 적용")
                                        }
                                        OutlinedButton(
                                            onClick = {
                                                customDirInput = ""
                                                scope.launch {
                                                    settingsDataStore.setCustomCallDir("", "")
                                                    reloadMonitoringDirectories(this@MainActivity)
                                                    Toast.makeText(
                                                        this@MainActivity,
                                                        "모든 통화 녹음 경로 통합 감시 모드로 초기화했습니다.",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            }
                                        ) {
                                            Text("통합 감시 초기화")
                                        }
                                    }
                                }
                            }
                        }

                        item {
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("3. AI 음성 인식(STT) 및 일정 추출 모드", style = MaterialTheme.typography.titleMedium)
                                    Text("Gemini API 전용 · 분석 시 녹음과 전사문을 Google Gemini로 보냅니다. 내장 음성 인식은 사용하지 않습니다.")
                                    if (true) {
                                        Text(
                                            "현재 우선 호출 모델: ${preferredModel} (429 쿼터 초과 시 타 세대 모델로 0.1초 즉시 우회)",
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                        OutlinedTextField(
                                            value = apiKeyInput,
                                            onValueChange = { apiKeyInput = it },
                                            label = { Text("Gemini API 키") },
                                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                                            modifier = Modifier.fillMaxWidth(),
                                            singleLine = true
                                        )
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Button(
                                                onClick = {
                                                    scope.launch {
                                                        val saved = settingsDataStore.setGeminiApiKey(apiKeyInput)
                                                        Toast.makeText(this@MainActivity, if (saved) "API 키 설정을 저장했습니다." else "API 키를 안전하게 저장하지 못했습니다.", Toast.LENGTH_SHORT).show()
                                                    }
                                                },
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Text("API 키 저장")
                                            }
                                            FilledTonalButton(
                                                onClick = {
                                                    scope.launch {
                                                        if (!settingsDataStore.setGeminiApiKey(apiKeyInput) || apiKeyInput.isBlank()) return@launch
                                                        isDiagnosingApi = true
                                                        apiDiagnosticReport = "세대별 모델(2.5-lite / 2.0-flash / 3.x / 1.5) 중 할당량이 남은 모델을 찾는 중입니다..."
                                                        val res = cloudDiagnosticEngine.diagnoseApiConnection(apiKeyInput)
                                                        apiDiagnosticReport = res.getOrElse { "❌ 진단 중 예외 발생: ${it.message}" }
                                                        isDiagnosingApi = false
                                                    }
                                                },
                                                enabled = !isDiagnosingApi,
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Text(if (isDiagnosingApi) "탐색 중..." else "쿼터 여유 모델 자동 진단")
                                            }
                                        }

                                        apiDiagnosticReport?.let { report ->
                                            Surface(
                                                tonalElevation = 2.dp,
                                                shape = MaterialTheme.shapes.medium,
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Text(
                                                    text = report,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    modifier = Modifier.padding(12.dp)
                                                )
                                            }
                                        }
                                    }

                                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                    Text("환경설정 백업 및 복원 (API 키 제외)", style = MaterialTheme.typography.labelLarge)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(
                                            onClick = {
                                                val json = settingsDataStore.exportSettingsJson()
                                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                cm.setPrimaryClip(ClipData.newPlainText("CallSchedulerSettings", json))
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    "현재 환경설정이 복사되었습니다. API 키는 포함되지 않았습니다.",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("설정 클립보드 백업")
                                        }
                                        Button(
                                            onClick = {
                                                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                                val clipText = cm.primaryClip?.getItemAt(0)?.text?.toString() ?: ""
                                                scope.launch {
                                                    if (settingsDataStore.importSettingsJson(clipText)) {
                                                        reloadMonitoringDirectories(this@MainActivity)
                                                        Toast.makeText(
                                                            this@MainActivity,
                                                            "환경설정을 복원했습니다. API 키는 변경되지 않았습니다.",
                                                            Toast.LENGTH_LONG
                                                        ).show()
                                                    } else {
                                                        Toast.makeText(
                                                            this@MainActivity,
                                                            "클립보드에 백업된 환경설정 데이터가 없습니다.",
                                                            Toast.LENGTH_SHORT
                                                        ).show()
                                                    }
                                                }
                                            },
                                            modifier = Modifier.weight(1f)
                                        ) {
                                            Text("클립보드 설정 복원")
                                        }
                                    }
                                }
                            }
                        }

                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("4. 감지된 약속·할 일·콜백 (${actionItems.size}건)", style = MaterialTheme.typography.titleMedium)
                                if (actionItems.isNotEmpty() || callRecords.isNotEmpty()) {
                                    TextButton(
                                        onClick = {
                                            scope.launch {
                                                CallMonitoringForegroundService.initializeOrResetBaseline(this@MainActivity, forceResetToNow = true)
                                                dao.clearAllHistory()
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    "기존 목록과 로그를 모두 비우고 현재 시각으로 기준선을 재설정했습니다.",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        }
                                    ) {
                                        Text("목록·로그 전체 비우기")
                                    }
                                }
                            }
                        }

                        items(actionItems) { item ->
                            ActionItemCard(
                                item = item,
                                onConfirm = {
                                    scope.launch {
                                        when (val res = calendarManager.insertEventOrLaunchFallback(item)) {
                                            is CalendarSyncResult.InsertedDirectly -> {
                                                dao.updateActionStatus(item.id, "CONFIRMED", res.eventId)
                                                Toast.makeText(this@MainActivity, "구글 캘린더에 즉시 등록되었습니다.", Toast.LENGTH_SHORT).show()
                                            }
                                            is CalendarSyncResult.LaunchedCalendarIntent -> {
                                                Toast.makeText(this@MainActivity, "캘린더 앱에서 저장 버튼을 눌러 완료해 주세요.", Toast.LENGTH_SHORT).show()
                                            }
                                            is CalendarSyncResult.Failed -> {
                                                Toast.makeText(this@MainActivity, "등록 실패: ${res.reason}", Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                },
                                onEdit = {
                                    val editIntent = Intent(this@MainActivity, ActionEditBottomSheetActivity::class.java).apply {
                                        putExtra(ConfirmationNotificationHelper.EXTRA_ACTION_ID, item.id)
                                    }
                                    startActivity(editIntent)
                                },
                                onDismiss = {
                                    scope.launch {
                                        dao.updateActionStatus(item.id, "DISMISSED", null)
                                    }
                                }
                            )
                        }

                        if (callRecords.isNotEmpty()) {
                            item {
                                val retryableRecords = callRecords.filter {
                                    it.engineUsed.startsWith("ERROR") || it.engineUsed.contains("FALLBACK")
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "5. 최근 통화 분석 로그 및 고속 재시도 (${callRecords.size}건)",
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                        if (retryableRecords.isNotEmpty()) {
                                            FilledTonalButton(
                                                onClick = {
                                                    var count = 0
                                                    retryableRecords.forEach { rec ->
                                                        if (File(rec.filePath).exists()) {
                                                            count++
                                                            enqueueReprocessCallRecord(
                                                                context = this@MainActivity,
                                                                filePath = rec.filePath,
                                                                existingRecordId = rec.id
                                                            )
                                                        }
                                                    }
                                                    Toast.makeText(
                                                        this@MainActivity,
                                                        "실패 항목 ${count}건을 Gemini API로 다시 분석합니다.",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            ) {
                                                Text("Gemini 일괄 재시도 (${retryableRecords.size}건)")
                                            }
                                        }
                                    }
                                    Text(
                                        "이제 과거 녹음 파일은 자동으로 불러오지 않으며, 새 통화와 수동 선택한 녹음을 Gemini로 분석합니다.",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                            }
                            items(callRecords) { rec ->
                                CallRecordLogCard(
                                    record = rec,
                                    onRetryGeminiApi = {
                                        if (File(rec.filePath).exists()) {
                                            enqueueReprocessCallRecord(
                                                context = this@MainActivity,
                                                filePath = rec.filePath,
                                                existingRecordId = rec.id
                                            )
                                            Toast.makeText(
                                                this@MainActivity,
                                                "${rec.contactName} 통화 녹음을 여유 쿼터 Gemini 모델로 즉시 재시도합니다...",
                                                Toast.LENGTH_SHORT
                                            ).show()
                                        } else {
                                            Toast.makeText(
                                                this@MainActivity,
                                                "원본 녹음 파일을 찾을 수 없습니다: ${rec.filePath}",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 앱 화면을 열었을 때 방금 끝난 새 통화 녹음이 있다면 수동 버튼을 누르지 않아도 즉시 자동 감지
        CallMonitoringForegroundService.scheduleEventDrivenScan(this, delayMillis = 300L, isCallEndBurst = false)
    }

    private fun autoStartMonitoringServiceIfPermitted() {
        val hasAudioPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }
        if (hasAudioPerm) {
            // 최초 실행 시에만 기준선을 현재로 잡으며, 이미 감시 중일 때 앱을 열면 기존 기준선을 유지해 통화 직후 새 녹음이 누락되지 않도록 보호
            CallMonitoringForegroundService.initializeOrResetBaseline(this, forceResetToNow = false)
            runCatching {
                val serviceIntent = Intent(this, CallMonitoringForegroundService::class.java)
                ContextCompat.startForegroundService(this, serviceIntent)
            }
        }
    }

    private fun enqueueReprocessCallRecord(
        context: Context,
        filePath: String,
        existingRecordId: Long?
    ) {
        CallAnalysisRunner.triggerAnalysisNow(
            context = context.applicationContext,
            filePath = filePath,
            forceReprocess = true,
            existingRecordId = existingRecordId
        )
    }

    private fun reloadMonitoringDirectories(context: Context) {
        if (!AiSettingsDataStore(context).isMonitoringEnabled()) return
        val serviceIntent = Intent(context, CallMonitoringForegroundService::class.java).apply {
            action = CallMonitoringForegroundService.ACTION_RELOAD_DIRS
        }
        runCatching {
            ContextCompat.startForegroundService(this, serviceIntent)
        }
    }

    private fun resolveTreeUriToFilePath(treeUri: Uri): String? = runCatching {
        val docId = DocumentsContract.getTreeDocumentId(treeUri) ?: return@runCatching null
        val decoded = URLDecoder.decode(docId, "UTF-8")
        when {
            decoded.startsWith("primary:") -> {
                val subPath = decoded.removePrefix("primary:").trim('/')
                if (subPath.isEmpty()) "/storage/emulated/0" else "/storage/emulated/0/${subPath}"
            }
            decoded.contains(":") -> {
                val parts = decoded.split(":", limit = 2)
                val volumeId = parts[0]
                val subPath = parts.getOrElse(1) { "" }.trim('/')
                if (subPath.isEmpty()) "/storage/${volumeId}" else "/storage/${volumeId}/${subPath}"
            }
            else -> "/storage/emulated/0/${decoded.trim('/')}"
        }
    }.getOrNull()

    private suspend fun copyUriToCacheFile(context: Context, uri: Uri): File? = withContext(Dispatchers.IO) {
        runCatching {
            var displayName = "통화 선택파일_${System.currentTimeMillis()}.m4u"
            var originalLastModified = 0L
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0) {
                        val rawName = cursor.getString(nameIndex)
                        if (!rawName.isNullOrBlank()) {
                            displayName = rawName
                        }
                    }
                    val modIndex = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (modIndex >= 0 && !cursor.isNull(modIndex)) {
                        originalLastModified = cursor.getLong(modIndex)
                    }
                }
            }
            if (!displayName.contains('.')) {
                displayName = "${displayName}.m4a"
            }
            val safeFileName = displayName.replace(Regex("""[\\/:*?"<>|]"""), "_")
            val targetFile = File(context.cacheDir, safeFileName)
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(targetFile).use { output ->
                    input.copyTo(output)
                }
            }
            // 파일명에 날짜가 없는 녹음이라도 원본 파일의 수정 일시(통화 종료 시각)를 그대로 보존하여 '내일/모레' 계산 오차를 방지
            if (originalLastModified > 0L) {
                runCatching { targetFile.setLastModified(originalLastModified) }
            }
            targetFile.takeIf { it.exists() && it.length() > 0L }
        }.getOrNull()
    }
}

@Composable
fun ActionItemCard(
    item: ActionItemEntity,
    onConfirm: () -> Unit,
    onEdit: () -> Unit,
    onDismiss: () -> Unit
) {
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA) }
    val timeText = item.startEpochMillis?.let { dateFormat.format(Date(it)) } ?: "시간 미지정"

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("[${item.actionType}] ${item.title}", style = MaterialTheme.typography.titleMedium)
            Text("통화 상대: ${item.contactName}", style = MaterialTheme.typography.bodySmall)
            Text("예정 시각: ${timeText} | 장소: ${item.location ?: "없음"}", style = MaterialTheme.typography.bodySmall)
            Text(item.description, style = MaterialTheme.typography.bodyMedium)
            Text("상태: ${item.status}", style = MaterialTheme.typography.labelMedium)

            if (item.status == "PENDING") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onConfirm) {
                        Text("캘린더 등록")
                    }
                    OutlinedButton(onClick = onEdit) {
                        Text("일시·내용 수정")
                    }
                    TextButton(onClick = onDismiss) {
                        Text("무시")
                    }
                }
            }
        }
    }
}

@Composable
fun CallRecordLogCard(
    record: CallRecordEntity,
    onRetryGeminiApi: () -> Unit
) {
    val dateFormat = remember { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.KOREA) }
    val isAnalyzing = record.engineUsed.startsWith("⏳")
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "${record.contactName} · 엔진: ${record.engineUsed}",
                style = MaterialTheme.typography.labelLarge
            )
            Text(
                "기준 일시: ${dateFormat.format(Date(record.callTimestampEpochMillis))}",
                style = MaterialTheme.typography.bodySmall
            )
            if (isAnalyzing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
            Text(record.transcript, style = MaterialTheme.typography.bodySmall)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onRetryGeminiApi,
                    enabled = !isAnalyzing,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (isAnalyzing) "분석 진행 중" else "Gemini API로 재시도")
                }
            }
        }
    }
}
