package com.example.callscheduler.data.ai

import android.util.Base64
import com.example.callscheduler.data.local.datastore.AiSettingsDataStore
import com.example.callscheduler.data.parser.AudioPcmDecoder
import com.example.callscheduler.data.parser.CallMetadata
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDateTime

data class SttResult(
    val transcript: String,
    val confidence: Float,
    val engineName: String
)

data class ExtractedActionDto(
    val actionType: String = "APPOINTMENT",
    val title: String,
    val description: String,
    val startDateTimeIso: String? = null,
    val endDateTimeIso: String? = null,
    val location: String? = null
)

interface SttEngine {
    suspend fun transcribe(audioOrPcmFile: File): Result<SttResult>
}

interface ScheduleExtractor {
    suspend fun extractActions(metadata: CallMetadata, transcript: String): Result<List<ExtractedActionDto>>
}

class CloudGeminiEngine(private val settingsDataStore: AiSettingsDataStore) : SttEngine, ScheduleExtractor {

    companion object {
        // 특정 세대(예: 3.x 계열)의 무료 쿼터가 소진(HTTP 429)되더라도,
        // 별도 무료 쿼터 버킷을 가진 Lite / 2.0 / 2.5 / 1.5 세대로 즉시 우회하도록 세대별로 다변화합니다.
        private val CROSS_FAMILY_CANDIDATE_MODELS = listOf(
            "gemini-2.5-flash-lite",
            "gemini-2.0-flash",
            "gemini-2.0-flash-lite",
            "gemini-3.5-flash-lite",
            "gemini-3.1-flash-lite-preview",
            "gemini-2.5-flash",
            "gemini-1.5-flash",
            "gemini-3.8-flash",
            "gemini-3.6-flash"
        )
        private val USE_MODEL_REGEX = Regex("""use\s+models/([a-zA-Z0-9._-]+)""", RegexOption.IGNORE_CASE)
        private val SUGGESTED_MODEL_REGEX = Regex("""models/([a-zA-Z0-9._-]+)""")
    }

    private fun isAudioCapableModelName(name: String): Boolean {
        val lower = name.lowercase()
        if (!lower.contains("gemini") || !lower.contains("flash")) return false
        val unsupportedKeywords = listOf("tts", "image", "vision", "embedding", "aqa", "bisect", "thinking")
        return unsupportedKeywords.none { lower.contains(it) }
    }

    /**
     * 모델의 쿼터 버킷 패밀리(세대)를 판별합니다.
     * 예: gemini-3.6-flash에서 HTTP 429(쿼터 초과)가 발생하면, 같은 3.x 일반 Flash 버킷(3.8-flash, 3.5-flash)을
     * 중복 호출해 시간을 낭비하지 않고 즉시 다른 쿼터 버킷(2.5-flash-lite, 2.0-flash, 1.5-flash 등)으로 건너뜁니다!
     */
    private fun getQuotaBucketFamily(modelName: String): String {
        val m = modelName.lowercase()
        return when {
            m.startsWith("gemini-3") && m.contains("lite") -> "family_3_lite"
            m.startsWith("gemini-3") -> "family_3_std"
            m.startsWith("gemini-2.5") && m.contains("lite") -> "family_25_lite"
            m.startsWith("gemini-2.5") -> "family_25_std"
            m.startsWith("gemini-2.0") && m.contains("lite") -> "family_20_lite"
            m.startsWith("gemini-2.0") -> "family_20_std"
            m.startsWith("gemini-1.5") -> "family_15"
            else -> m
        }
    }

    suspend fun diagnoseApiConnection(apiKeyOverride: String? = null): Result<String> = withContext(Dispatchers.IO) {
        try {
            val apiKey = (apiKeyOverride ?: settingsDataStore.getCurrentApiKey()).trim()
            if (apiKey.isBlank()) {
                return@withContext Result.success("❌ Gemini API 키가 비어 있습니다. 먼저 API 키를 입력하고 저장해 주세요.")
            }

            val testPayload = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", "연결 테스트입니다. OK 라고만 답하세요."))
                        )
                    )
                )
            }.toString()

            return@withContext try {
                val (reply, winningModel) = postGeminiJsonWithFallback(apiKey, testPayload, maxAttempts = 6)
                settingsDataStore.setPreferredModelSync(winningModel)
                Result.success(
                    "✅ Gemini API 쿼터 정상 모델 탐색 및 고정 완료!\n" +
                        "• 현재 무료 할당량이 살아있는 모델: ${winningModel}\n" +
                        "• 테스트 응답: ${reply.trim().take(40)}\n" +
                        "• 이제 429 쿼터 오류 없이 [${winningModel}] 모델로 즉시 분석합니다."
                )
            } catch (t: Throwable) {
                Result.success(
                    "❌ Gemini API 모든 모델 호출 실패\n• ${t.message}\n\n" +
                        "💡 [해결 팁] Google AI Studio에서 해당 프로젝트의 무료 일일 할당량(Quota)이 모두 소진된 상태입니다. " +
                        "Google AI Studio에서 현재 키와 할당량을 확인한 뒤 다시 시도해 주세요."
                )
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    override suspend fun transcribe(audioOrPcmFile: File): Result<SttResult> = withContext(Dispatchers.IO) {
        try {
            val apiKey = settingsDataStore.getCurrentApiKey()
            require(apiKey.isNotBlank()) { "Gemini API 키가 설정되지 않았습니다." }
            require(audioOrPcmFile.exists() && audioOrPcmFile.length() > 0L) {
                "오디오 파일이 존재하지 않거나 비어 있습니다: ${audioOrPcmFile.absolutePath}"
            }
            require(audioOrPcmFile.length() <= 18L * 1024L * 1024L) {
                "녹음 파일 크기가 너무 큽니다 (${audioOrPcmFile.length() / 1024}KB)."
            }

            val mimeType = resolveAudioMimeType(audioOrPcmFile.extension)
            val audioBytes = audioOrPcmFile.readBytes()
            val base64Audio = Base64.encodeToString(audioBytes, Base64.NO_WRAP)

            val firstAttempt = runCatching {
                requestAudioTranscription(apiKey, mimeType, base64Audio)
            }

            val (responseText, usedModel) = if (firstAttempt.isSuccess) {
                firstAttempt.getOrThrow()
            } else {
                val firstErr = firstAttempt.exceptionOrNull()
                val errMsg = firstErr?.message ?: ""
                if ((errMsg.contains("HTTP 400") || errMsg.contains("INVALID_ARGUMENT")) && audioOrPcmFile.length() <= 1_500_000L) {
                    val wavAttempt = runCatching { AudioPcmDecoder.transcodeToWavBytes(audioOrPcmFile).getOrThrow() }
                    if (wavAttempt.isSuccess) {
                        val wavBase64 = Base64.encodeToString(wavAttempt.getOrThrow(), Base64.NO_WRAP)
                        requestAudioTranscription(apiKey, "audio/wav", wavBase64)
                    } else {
                        throw firstErr ?: IllegalStateException("Gemini 오디오 STT 호출 실패")
                    }
                } else {
                    throw firstErr ?: IllegalStateException("Gemini 오디오 STT 호출 실패")
                }
            }

            val parsedTranscript = unwrapTranscriptJson(responseText)
            require(parsedTranscript.isNotBlank()) { "Gemini API(${usedModel})가 빈 텍스트를 반환했습니다." }

            Result.success(
                SttResult(
                    transcript = parsedTranscript,
                    confidence = 0.97f,
                    engineName = "CLOUD_GEMINI (${usedModel})"
                )
            )
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(t.message ?: "Gemini 오디오 STT 오류 (${t.javaClass.simpleName})"))
        }
    }

    private suspend fun requestAudioTranscription(
        apiKey: String,
        mimeType: String,
        base64Audio: String
    ): Pair<String, String> {
        val parts = JSONArray().apply {
            put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", mimeType)
                        .put("data", base64Audio)
                )
            )
            put(
                JSONObject().put(
                    "text",
                    "이 통화 녹음 오디오의 대화 내용을 한국어로 빠짐없이 받아쓰기(STT)해 주세요. 부연 설명 없이 실제 통화 대화 내용 텍스트만 그대로 출력하세요."
                )
            )
        }

        val requestJson = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
        }.toString()

        return postGeminiJsonWithFallback(apiKey, requestJson, maxAttempts = 5)
    }

    private fun unwrapTranscriptJson(raw: String): String {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        return runCatching {
            when {
                cleaned.startsWith("[") -> {
                    val arr = JSONArray(cleaned)
                    val sb = StringBuilder()
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i)
                        val t = item?.optString("transcript") ?: arr.optString(i)
                        if (!t.isNullOrBlank()) {
                            if (sb.isNotEmpty()) sb.append(" ")
                            sb.append(t.trim())
                        }
                    }
                    sb.toString().ifBlank { cleaned }
                }
                cleaned.startsWith("{") -> {
                    JSONObject(cleaned).optString("transcript", cleaned).trim()
                }
                else -> cleaned
            }
        }.getOrDefault(cleaned).trim()
    }

    override suspend fun extractActions(
        metadata: CallMetadata,
        transcript: String
    ): Result<List<ExtractedActionDto>> = withContext(Dispatchers.IO) {
        try {
            val apiKey = settingsDataStore.getCurrentApiKey()
            require(apiKey.isNotBlank()) { "Gemini API 키가 설정되지 않았습니다." }

            val prompt = buildExtractionPrompt(metadata, transcript)
            val plainRequest = JSONObject().apply {
                put("contents", JSONArray().put(
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                ))
            }.toString()

            val (textContent, _) = postGeminiJsonWithFallback(apiKey, plainRequest, maxAttempts = 3)
            Result.success(parseExtractedActionsJson(textContent))
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(t.message ?: "일정 추출 오류"))
        }
    }

    private suspend fun postGeminiJsonWithFallback(
        apiKey: String,
        requestJson: String,
        maxAttempts: Int = 5
    ): Pair<String, String> {
        val preferred = settingsDataStore.getPreferredModel().ifBlank { "gemini-2.5-flash-lite" }

        val initialPool = LinkedHashSet<String>().apply {
            add(preferred)
            addAll(CROSS_FAMILY_CANDIDATE_MODELS)
        }

        val triedModels = mutableSetOf<String>()
        val exhaustedFamilies = mutableSetOf<String>()
        val errorTraces = mutableListOf<String>()
        val queue = ArrayDeque<String>(initialPool)

        while (queue.isNotEmpty() && triedModels.size < maxAttempts) {
            val modelName = queue.removeFirst().removePrefix("models/")
            val family = getQuotaBucketFamily(modelName)
            // 이미 HTTP 429(쿼터 초과)가 발생한 세대(예: family_3_std)의 다른 모델들은 즉시 건너뛰어 다른 세대 모델을 시도합니다!
            if (family in exhaustedFamilies) continue
            if (!triedModels.add(modelName)) continue

            try {
                val responseText = callSingleModel(apiKey, modelName, requestJson)
                settingsDataStore.setPreferredModelSync(modelName)
                return Pair(responseText, modelName)
            } catch (e: GeminiRetryableHttpException) {
                errorTraces.add("${modelName}(HTTP ${e.statusCode}: ${e.cleanReason.take(75)})")

                if (e.statusCode == 401 || e.statusCode == 403 || e.cleanReason.contains("API_KEY_INVALID")) {
                    break
                }

                if (e.statusCode == 429 || e.cleanReason.contains("RESOURCE_EXHAUSTED")) {
                    // 해당 모델 패밀리의 쿼터가 소진되었으므로 같은 패밀리는 모두 스킵!
                    exhaustedFamilies.add(family)
                    continue
                }

                val explicitRecommended = USE_MODEL_REGEX.find(e.errorBody)?.groupValues?.getOrNull(1)
                    ?: SUGGESTED_MODEL_REGEX.findAll(e.errorBody)
                        .map { it.groupValues[1] }
                        .firstOrNull { it != modelName && isAudioCapableModelName(it) }

                if (!explicitRecommended.isNullOrBlank() && explicitRecommended !in triedModels) {
                    queue.addFirst(explicitRecommended)
                    continue
                }
            } catch (t: Throwable) {
                errorTraces.add("${modelName}(${t.message?.take(75) ?: t.javaClass.simpleName})")
            }
        }

        // 서버의 활성 모델 목록에서 아직 시도하지 않은 세대의 모델이 있다면 1회 추가 탐색
        val discovered = discoverAvailableFlashModels(apiKey).firstOrNull {
            it !in triedModels && getQuotaBucketFamily(it) !in exhaustedFamilies
        }
        if (discovered != null) {
            try {
                val responseText = callSingleModel(apiKey, discovered, requestJson)
                settingsDataStore.setPreferredModelSync(discovered)
                return Pair(responseText, discovered)
            } catch (t: Throwable) {
                errorTraces.add("${discovered}(${t.message?.take(75)})")
            }
        }

        val allQuotaExhausted = errorTraces.isNotEmpty() && errorTraces.all { it.contains("429") || it.contains("RESOURCE_EXHAUSTED") }
        val traceSummary = if (errorTraces.isNotEmpty()) {
            errorTraces.take(3).joinToString(" / ")
        } else {
            "알 수 없는 네트워크 또는 API 오류"
        }

        val quotaHint = if (allQuotaExhausted) {
            "\n💡 현재 입력된 API 키의 Google 무료 할당량(Quota)이 초과되었습니다. 할당량이 다시 사용 가능할 때 재시도하세요."
        } else {
            ""
        }
        throw IllegalStateException("Gemini API 호출 실패 — ${traceSummary}${quotaHint}")
    }

    private fun extractCleanGoogleErrorMessage(rawErrorBody: String): String {
        if (rawErrorBody.isBlank()) return "응답 본문 없음"
        return runCatching {
            val errObj = JSONObject(rawErrorBody).optJSONObject("error")
            if (errObj != null) {
                val status = errObj.optString("status", "")
                val msg = errObj.optString("message", rawErrorBody)
                if (status.isNotBlank()) "[${status}] ${msg}" else msg
            } else {
                rawErrorBody.replace(Regex("\\s+"), " ").take(180)
            }
        }.getOrDefault(rawErrorBody.replace(Regex("\\s+"), " ").take(180))
    }

    private inner class GeminiRetryableHttpException(
        val statusCode: Int,
        val modelName: String,
        val errorBody: String
    ) : IllegalStateException("HTTP ${statusCode} (${modelName}): ${extractCleanGoogleErrorMessage(errorBody)}") {
        val cleanReason: String = extractCleanGoogleErrorMessage(errorBody)
    }

    private fun callSingleModel(apiKey: String, modelName: String, requestJson: String): String {
        val cleanModel = modelName.removePrefix("models/")
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/${cleanModel}:generateContent")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            setRequestProperty("x-goog-api-key", apiKey)
            connectTimeout = 7_000
            readTimeout = 16_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }

        conn.outputStream.use { os ->
            os.write(requestJson.toByteArray(Charsets.UTF_8))
        }

        val responseCode = conn.responseCode
        if (responseCode !in 200..299) {
            val errBody = runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }.getOrNull() ?: ""
            throw GeminiRetryableHttpException(responseCode, cleanModel, errBody)
        }
        val responseStr = conn.inputStream.bufferedReader().use { it.readText() }

        val root = JSONObject(responseStr)
        val candidates = root.optJSONArray("candidates")
            ?: throw IllegalStateException("응답에 candidates가 없습니다 (${cleanModel})")
        if (candidates.length() == 0) {
            val blockReason = root.optJSONObject("promptFeedback")?.optString("blockReason", "UNKNOWN")
            throw IllegalStateException("응답이 차단되었거나 비어 있습니다 (사유: ${blockReason})")
        }

        val parts = candidates.getJSONObject(0)
            .optJSONObject("content")
            ?.optJSONArray("parts")
            ?: throw IllegalStateException("응답에 content.parts가 없습니다 (${cleanModel})")

        var fallbackText = ""
        for (i in 0 until parts.length()) {
            val partObj = parts.optJSONObject(i) ?: continue
            val text = partObj.optString("text", "")
            val isThought = partObj.optBoolean("thought", false)
            if (text.isNotBlank()) {
                if (!isThought) {
                    return text
                }
                fallbackText = text
            }
        }
        if (fallbackText.isNotBlank()) return fallbackText
        throw IllegalStateException("모델(${cleanModel}) 응답 파트에서 텍스트를 찾을 수 없습니다.")
    }

    private fun discoverAvailableFlashModels(apiKey: String): List<String> = runCatching {
        val url = URL("https://generativelanguage.googleapis.com/v1beta/models")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("x-goog-api-key", apiKey)
            connectTimeout = 6_000
            readTimeout = 6_000
        }
        if (conn.responseCode !in 200..299) return@runCatching emptyList()
        val body = conn.inputStream.bufferedReader().use { it.readText() }
        val models = JSONObject(body).optJSONArray("models") ?: return@runCatching emptyList()
        val found = mutableListOf<String>()
        for (i in 0 until models.length()) {
            val m = models.getJSONObject(i)
            val name = m.optString("name", "").removePrefix("models/")
            val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
            if (isAudioCapableModelName(name) && methods.contains("generateContent")) {
                found.add(name)
            }
        }
        // 무료 쿼터가 가장 넉넉한 lite 모델을 우선 배치
        found.sortedWith(compareByDescending<String> { it.contains("lite") }.thenByDescending { it })
    }.getOrDefault(emptyList())

    private fun parseExtractedActionsJson(rawJson: String): List<ExtractedActionDto> {
        var cleaned = rawJson.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()

        val firstBracket = cleaned.indexOf('[')
        val lastBracket = cleaned.lastIndexOf(']')
        if (firstBracket >= 0 && lastBracket > firstBracket) {
            cleaned = cleaned.substring(firstBracket, lastBracket + 1)
        } else {
            val firstBrace = cleaned.indexOf('{')
            val lastBrace = cleaned.lastIndexOf('}')
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                cleaned = cleaned.substring(firstBrace, lastBrace + 1)
            }
        }

        val array = if (cleaned.startsWith("{")) {
            JSONObject(cleaned).optJSONArray("actions") ?: JSONArray()
        } else {
            JSONArray(cleaned)
        }
        val list = mutableListOf<ExtractedActionDto>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            list.add(
                ExtractedActionDto(
                    actionType = obj.optString("actionType", "APPOINTMENT"),
                    title = obj.optString("title", "통화 일정"),
                    description = obj.optString("description", ""),
                    startDateTimeIso = obj.optString("startDateTimeIso").takeIf { it.isNotBlank() && it != "null" },
                    endDateTimeIso = obj.optString("endDateTimeIso").takeIf { it.isNotBlank() && it != "null" },
                    location = obj.optString("location").takeIf { it.isNotBlank() && it != "null" }
                )
            )
        }
        return list
    }

    private fun resolveAudioMimeType(ext: String): String = when (ext.lowercase()) {
        "m4u", "m4a", "mp4", "aac" -> "audio/mp4"
        "mp3" -> "audio/mp3"
        "wav" -> "audio/wav"
        "amr", "3gp" -> "audio/amr"
        "ogg", "opus" -> "audio/ogg"
        "flac" -> "audio/flac"
        else -> "audio/mp4"
    }
}

fun buildExtractionPrompt(metadata: CallMetadata, transcript: String): String = """
당신은 통화 녹음 텍스트에서 일정(APPOINTMENT), 할 일(TODO), 다시 연락하기(CALLBACK)를 추출하는 비서입니다.
- 통화 상대방 이름: ${metadata.contactName}
- 통화 종료 일시(기준 시각): ${metadata.callDateTime}
중요 규칙:
1. 제목(title), 요약(description), 장소(location) 어디에도 전화번호(010-xxxx-xxxx 등 숫자 번호)나 파일명 정보를 절대 포함하지 마세요. 오직 통화 상대방 이름(${metadata.contactName})만 사용하세요.
2. 반드시 기준 시각을 바탕으로 '오늘', '내일', '모레', '다음 주', '21일' 등의 날짜를 해석하되, 날짜나 시간이 확정되지 않았으면 startDateTimeIso를 null로 반환하세요. 종료 시간이 명시되지 않으면 endDateTimeIso는 null입니다. 취소·변경이 있는 경우 마지막으로 합의한 일정만 포함하세요. 시각은 ISO-8601(yyyy-MM-dd'T'HH:mm:ss)로 반환하세요.
JSON 배열 스키마로만 응답하세요:
[{"actionType":"APPOINTMENT|TODO|CALLBACK","title":"제목","description":"요약","startDateTimeIso":"2026-10-19T15:00:00","endDateTimeIso":"2026-10-19T16:00:00","location":"장소"}]

[통화 텍스트]
${transcript}
""".trimIndent()
