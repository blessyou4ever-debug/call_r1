package com.example.callscheduler.service

import android.content.Context
import android.os.PowerManager
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.callscheduler.data.ai.CloudGeminiEngine
import com.example.callscheduler.data.local.datastore.AiSettingsDataStore
import com.example.callscheduler.data.local.db.ActionItemEntity
import com.example.callscheduler.data.local.db.AppDatabase
import com.example.callscheduler.data.local.db.CallRecordEntity
import com.example.callscheduler.data.parser.CallFilenameParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 수동 분석은 즉시 실행하고, 자동 감지는 네트워크가 연결될 때 WorkManager에서 이 엔진을 호출합니다.
 */
object CallAnalysisRunner {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activePaths = ConcurrentHashMap.newKeySet<String>()
    private val runnerMutex = Mutex()
    fun activeFilePaths(): Set<String> = activePaths.toSet()

    fun triggerAnalysisNow(
        context: Context,
        filePath: String,
        simulatedTranscript: String? = null,
        forceReprocess: Boolean = false,
        existingRecordId: Long? = null
    ) {
        val appCtx = context.applicationContext
        scope.launch {
            executeAnalysisSuspend(
                appContext = appCtx,
                filePath = filePath,
                simulatedTranscript = simulatedTranscript,
                forceReprocess = forceReprocess,
                existingRecordId = existingRecordId
            )
        }
    }

    suspend fun executeAnalysisSuspend(
        appContext: Context,
        filePath: String,
        simulatedTranscript: String? = null,
        forceReprocess: Boolean = false,
        existingRecordId: Long? = null
    ): Boolean {
        val addedToActive = activePaths.add(filePath)
        if (!addedToActive) {
            // 자동 감시에서 이미 동일한 파일이 분석 진행 중이면 중복 실행 방지 (단, 사용자의 수동 재시도 클릭은 대기열에서 정상 실행)
            return true
        }

        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val analysisWakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CallScheduler:AnalysisWakeLock")?.apply {
            setReferenceCounted(false)
            runCatching { acquire(35_000L) }
        }
        try {
            val targetFile = File(filePath)
            val db = AppDatabase.getInstance(appContext)
            val dao = db.dao()

            if (!forceReprocess && simulatedTranscript.isNullOrBlank() && dao.hasProcessedFile(filePath)) {
                return true
            }

            val metadata = CallFilenameParser.parse(targetFile)
            val callEpochMillis = metadata.callDateTime
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val nowTimeStr = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())

            val existingRecord = existingRecordId?.let { dao.getCallRecordById(it) }
                ?: dao.findRecordIdByFilePath(filePath)?.let { dao.getCallRecordById(it) }

            val previousTranscriptBackup = existingRecord?.transcript?.takeIf {
                !it.startsWith("⏳") && !it.startsWith("[분석")
            }?.substringBefore("\n\n[Gemini 분석 실패]")
            var newTranscript: String? = null

            // 1) 즉시 DB에 '⏳ 분석 진행 중...' 레코드를 먼저 생성/갱신하여 화면에 즉각 반응 표시!
            val liveRecordId = dao.upsertCallRecord(
                existingId = existingRecord?.id ?: existingRecordId,
                record = CallRecordEntity(
                    filePath = metadata.filePath,
                    contactName = metadata.contactName,
                    phoneNumber = metadata.phoneNumber,
                    callTimestampEpochMillis = callEpochMillis,
                    transcript = "⏳ [분석 시작 (${nowTimeStr})] 녹음 파일(${targetFile.name}, ${targetFile.length() / 1024}KB)을 확인했습니다. AI 음성 인식을 준비 중입니다...",
                    engineUsed = "⏳ 분석 진행 중..."
                ),
                clearPendingActionsOnUpdate = false
            )

            // 동시 다발적인 오디오 디코딩/네트워크 충돌 방지를 위해 순차 락 안에서 본 분석 수행
            return runnerMutex.withLock {
                val settings = AiSettingsDataStore(appContext)
                val timedOutcome = withTimeoutOrNull(35_000L) {
                val cloudEngine = CloudGeminiEngine(settings)
                val processOutcome = runCatching {
                    if (settings.getCurrentApiKey().isBlank()) {
                        error("먼저 Gemini API 키를 등록해 주세요.")
                    }
                    val transcript = simulatedTranscript?.takeIf { it.isNotBlank() }
                        ?: cloudEngine.transcribe(targetFile).getOrThrow().transcript
                    newTranscript = transcript
                    val actions = cloudEngine.extractActions(metadata, transcript).getOrThrow()
                    Triple(transcript, "CLOUD_GEMINI", actions)
                }

                if (processOutcome.isFailure) {
                    val cause = processOutcome.exceptionOrNull()
                    if (cause is kotlinx.coroutines.CancellationException) throw cause
                    val key = settings.getCurrentApiKey()
                    val message = (processOutcome.exceptionOrNull()?.message ?: "알 수 없는 분석 오류")
                        .let { if (key.isNotBlank()) it.replace(key, "[비공개]") else it }
                    val prior = newTranscript ?: previousTranscriptBackup
                    val errorText = "[Gemini 분석 실패]\n$message\nGemini API로 다시 시도할 수 있습니다."
                    dao.upsertCallRecord(
                        liveRecordId,
                        CallRecordEntity(liveRecordId, metadata.filePath, metadata.contactName, metadata.phoneNumber,
                            callEpochMillis, if (prior.isNullOrBlank()) errorText else "$prior\n\n$errorText",
                            "ERROR (Gemini 분석 실패)"),
                        clearPendingActionsOnUpdate = false
                    )
                    return@withTimeoutOrNull false
                }

                val (transcript, engineUsed, extractedDtos) = processOutcome.getOrThrow()

                val finalRecordId = dao.upsertCallRecord(
                    existingId = liveRecordId,
                    record = CallRecordEntity(
                        id = liveRecordId,
                        filePath = metadata.filePath,
                        contactName = metadata.contactName,
                        phoneNumber = metadata.phoneNumber,
                        callTimestampEpochMillis = callEpochMillis,
                        transcript = transcript,
                        engineUsed = engineUsed
                    ),
                    clearPendingActionsOnUpdate = true
                )

                val notificationHelper = ConfirmationNotificationHelper(appContext)

                for (dto in extractedDtos) {
                    val startMillis = dto.startDateTimeIso?.let {
                        runCatching {
                            LocalDateTime.parse(it).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                        }.getOrNull()
                    }
                    val endMillis = dto.endDateTimeIso?.let {
                        runCatching {
                            LocalDateTime.parse(it).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                        }.getOrNull()
                    }

                    val entity = ActionItemEntity(
                        callRecordId = finalRecordId,
                        contactName = metadata.contactName,
                        phoneNumber = "",
                        actionType = dto.actionType,
                        title = CallFilenameParser.stripPhoneNumbers(dto.title).ifBlank { "${metadata.contactName}님과 일정" },
                        description = CallFilenameParser.stripPhoneNumbers(dto.description),
                        startEpochMillis = startMillis,
                        endEpochMillis = endMillis,
                        location = dto.location?.let { CallFilenameParser.stripPhoneNumbers(it) }?.ifBlank { null },
                        status = "PENDING"
                    )
                    val insertedId = dao.insertActionItem(entity)
                    notificationHelper.showActionConfirmationNotification(entity.copy(id = insertedId))
                }

                true
                } // withTimeoutOrNull end

                if (timedOutcome == null) {
                    val timeoutTimeStr = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())
                    dao.upsertCallRecord(
                        existingId = liveRecordId,
                        record = CallRecordEntity(
                            id = liveRecordId,
                            filePath = metadata.filePath,
                            contactName = metadata.contactName,
                            phoneNumber = metadata.phoneNumber,
                            callTimestampEpochMillis = callEpochMillis,
                            transcript = listOfNotNull(newTranscript ?: previousTranscriptBackup,
                                "[Gemini 분석 시간 초과 (${timeoutTimeStr})] 다시 시도할 수 있습니다.").joinToString("\n\n"),
                            engineUsed = "ERROR (시간 초과)"
                        ),
                        clearPendingActionsOnUpdate = false
                    )
                    false
                } else {
                    timedOutcome
                }
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            val errStr = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date())
            runCatching {
                val db = AppDatabase.getInstance(appContext)
                val liveId = db.dao().findRecordIdByFilePath(filePath)
                if (liveId != null) {
                    val meta = CallFilenameParser.parse(File(filePath))
                    db.dao().upsertCallRecord(
                        existingId = liveId,
                        record = CallRecordEntity(
                            id = liveId,
                            filePath = filePath,
                            contactName = meta.contactName,
                            phoneNumber = meta.phoneNumber,
                            callTimestampEpochMillis = meta.callDateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                            transcript = "[분석 중단 (${errStr})]\n${t.message ?: "작업 취소 또는 단말기 리소스 부족"}\n아래 [Gemini API로 재시도]를 눌러 다시 시도할 수 있습니다.",
                            engineUsed = "ERROR (중단됨)"
                        ),
                        clearPendingActionsOnUpdate = false
                    )
                }
            }
            return false
        } finally {
            activePaths.remove(filePath)
            runCatching {
                if (analysisWakeLock?.isHeld == true) {
                    analysisWakeLock.release()
                }
            }
        }
    }
}

class CallProcessWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val filePath = inputData.getString("KEY_FILE_PATH") ?: return Result.failure()
        if (inputData.getBoolean("KEY_AUTO_MONITOR", false)) {
            val settings = AiSettingsDataStore(applicationContext)
            if (!settings.isMonitoringEnabled() || settings.getCurrentApiKey().isBlank()) return Result.failure()
        }
        val simulatedTranscript = inputData.getString("KEY_SIMULATED_TRANSCRIPT")
        val forceReprocess = inputData.getBoolean("KEY_FORCE_REPROCESS", false)
        val existingRecordId = inputData.getLong("KEY_EXISTING_RECORD_ID", -1L).takeIf { it > 0L }

        val ok = CallAnalysisRunner.executeAnalysisSuspend(
            appContext = applicationContext,
            filePath = filePath,
            simulatedTranscript = simulatedTranscript,
            forceReprocess = forceReprocess,
            existingRecordId = existingRecordId
        )
        return if (ok) Result.success() else Result.failure()
    }
}
