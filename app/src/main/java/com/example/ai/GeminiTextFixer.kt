package com.example.ai

import android.util.Log
import com.example.model.FixSettings
import com.example.model.GeminiModelInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

private const val TAG = "GeminiTextFixer"
private const val GEMINI_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
private const val DEFAULT_PRIMARY_MODEL = "gemini-3.5-flash-lite"
private const val DEFAULT_FALLBACK_MODEL = "gemini-3.8-flash"
private const val ATTEMPT_TIMEOUT_MS = 25_000L

sealed interface StreamEvent {
    data class Partial(val accumulatedText: String) : StreamEvent
    data class Completed(val finalText: String, val modelId: String) : StreamEvent
}

sealed interface KeyVerificationResult {
    data class Valid(val models: List<GeminiModelInfo>) : KeyVerificationResult
    data class Invalid(val message: String) : KeyVerificationResult
}

class MissingApiKeyException : IllegalStateException("Gemini API key is not configured.")

class GeminiApiException(
    val httpCode: Int,
    override val message: String,
    val shouldFallback: Boolean
) : IOException(message)

class GeminiTextFixer {

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    suspend fun verifyAndFetchModels(rawApiKey: String): KeyVerificationResult = withContext(Dispatchers.IO) {
        val apiKey = rawApiKey.trim()
        if (apiKey.isEmpty()) {
            return@withContext KeyVerificationResult.Invalid("Введите Gemini API key.")
        }

        val request = Request.Builder()
            .url("$GEMINI_BASE_URL?pageSize=100")
            .addHeader("x-goog-api-key", apiKey)
            .get()
            .build()

        try {
            withTimeout(15_000L) {
                client.newCall(request).execute().use { response ->
                    val bodyString = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        val apiMessage = extractApiErrorMessage(bodyString, response.code)
                        return@withTimeout KeyVerificationResult.Invalid(apiMessage)
                    }

                    val json = JSONObject(bodyString)
                    val modelsArray = json.optJSONArray("models") ?: JSONArray()
                    val discovered = parseAndSortTextModels(modelsArray)
                    KeyVerificationResult.Valid(discovered)
                }
            }
        } catch (e: TimeoutCancellationException) {
            KeyVerificationResult.Invalid("Превышено время ожидания при проверке ключа.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "API key verification failed", e)
            KeyVerificationResult.Invalid(
                e.localizedMessage ?: "Ошибка сети при проверке ключа."
            )
        }
    }

    fun fixTextStream(
        sourceText: String,
        apiKey: String,
        settings: FixSettings,
        availableModels: List<GeminiModelInfo>
    ): Flow<StreamEvent> = flow {
        val cleanedKey = apiKey.trim()
        if (cleanedKey.isEmpty()) {
            throw MissingApiKeyException()
        }

        val candidates = buildCandidateModelList(settings.selectedModelId, availableModels)
        val payload = buildRequestPayload(sourceText, settings)

        var usedModel = candidates.first()
        val finalText = runAcrossCandidates(candidates) { modelId ->
            usedModel = modelId
            streamFromModel(
                modelName = modelId,
                apiKey = cleanedKey,
                payload = payload,
                onPartial = { accumulated ->
                    emit(StreamEvent.Partial(accumulated))
                }
            )
        }

        val normalized = normalizeResult(sourceText, finalText)
        if (normalized.isBlank()) {
            throw IllegalStateException("Модель вернула пустой ответ.")
        }
        emit(StreamEvent.Completed(normalized, usedModel))
    }.flowOn(Dispatchers.IO)

    private fun buildCandidateModelList(
        selectedModelId: String,
        availableModels: List<GeminiModelInfo>
    ): List<String> {
        val ordered = linkedSetOf<String>()
        if (selectedModelId.isNotBlank()) {
            ordered.add(selectedModelId)
        }
        // Add up to 2 discovered fallback models (preferring flash/lite/hydrogen variants)
        availableModels
            .map { it.id }
            .filter { it != selectedModelId }
            .take(2)
            .forEach { ordered.add(it) }

        if (ordered.isEmpty()) {
            ordered.add(DEFAULT_PRIMARY_MODEL)
            ordered.add(DEFAULT_FALLBACK_MODEL)
        }
        return ordered.toList()
    }

    private suspend fun <T> runAcrossCandidates(
        candidates: List<String>,
        block: suspend (modelId: String) -> T
    ): T {
        var lastError: Exception? = null
        for ((index, modelId) in candidates.withIndex()) {
            val isLast = index == candidates.lastIndex
            try {
                return withTimeout(ATTEMPT_TIMEOUT_MS) { block(modelId) }
            } catch (e: TimeoutCancellationException) {
                currentCoroutineContext().ensureActive()
                Log.w(TAG, "Model $modelId timed out", e)
                lastError = e
                if (isLast) throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: GeminiApiException) {
                Log.w(TAG, "Model $modelId failed (http=${e.httpCode}, fallback=${e.shouldFallback})", e)
                lastError = e
                if (!e.shouldFallback || isLast) throw e
            }
        }
        throw lastError ?: IllegalStateException("Не удалось выполнить запрос к Gemini API.")
    }

    private suspend fun streamFromModel(
        modelName: String,
        apiKey: String,
        payload: String,
        onPartial: suspend (String) -> Unit
    ): String {
        val cleanModel = modelName.removePrefix("models/")
        val url = "$GEMINI_BASE_URL/$cleanModel:streamGenerateContent?alt=sse"
        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        val call = client.newCall(request)
        call.execute().use { response ->
            if (!response.isSuccessful) {
                val errorBody = response.body?.string().orEmpty()
                val message = extractApiErrorMessage(errorBody, response.code)
                val isAuthFailure = isInvalidApiKeyError(errorBody, response.code)
                val isModelUnavailable = response.code == 404 ||
                    errorBody.contains("no longer available", ignoreCase = true) ||
                    errorBody.contains("deprecated", ignoreCase = true) ||
                    errorBody.contains("not found", ignoreCase = true)
                val isTransient = response.code in setOf(429, 500, 502, 503, 504)
                val shouldFallback = !isAuthFailure && (isModelUnavailable || isTransient)
                throw GeminiApiException(response.code, message, shouldFallback)
            }

            val source = response.body?.source()
                ?: throw GeminiApiException(response.code, "Пустой ответ от сервера Gemini.", shouldFallback = true)

            val accumulated = StringBuilder()
            while (!source.exhausted()) {
                currentCoroutineContext().ensureActive()
                val line = source.readUtf8Line() ?: break
                if (line.startsWith("data:")) {
                    val dataJson = line.removePrefix("data:").trim()
                    if (dataJson.isNotEmpty() && dataJson != "[DONE]") {
                        val delta = extractChunkText(dataJson)
                        if (delta.isNotEmpty()) {
                            accumulated.append(delta)
                            onPartial(accumulated.toString())
                        }
                    }
                }
            }
            return accumulated.toString()
        }
    }

    private fun parseAndSortTextModels(modelsArray: JSONArray): List<GeminiModelInfo> {
        val excludedTokens = listOf(
            "embedding", "imagen", "veo", "tts", "audio",
            "robotics", "computer-use", "-image", "nano-banana", "aqa"
        )
        val parsed = mutableListOf<GeminiModelInfo>()
        for (i in 0 until modelsArray.length()) {
            val obj = modelsArray.optJSONObject(i) ?: continue
            val rawName = obj.optString("name", "")
            val id = rawName.removePrefix("models/").trim()
            if (id.isBlank() || !id.contains("gemini", ignoreCase = true)) continue

            val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
            var supportsGenerate = false
            for (j in 0 until methods.length()) {
                if (methods.optString(j) == "generateContent") {
                    supportsGenerate = true
                    break
                }
            }
            if (!supportsGenerate) continue
            if (excludedTokens.any { token -> id.contains(token, ignoreCase = true) }) continue

            val displayName = obj.optString("displayName", id).ifBlank { id }
            val description = obj.optString("description", "")
            parsed.add(
                GeminiModelInfo(
                    id = id,
                    displayName = displayName,
                    description = description
                )
            )
        }

        return parsed.sortedWith(
            compareBy<GeminiModelInfo> { modelPriorityRank(it.id) }
                .thenBy { it.id }
        )
    }

    private fun modelPriorityRank(id: String): Int {
        val lower = id.lowercase()
        return when {
            lower == "gemini-3.5-flash-lite" -> 0
            lower.startsWith("gemini-4") && !lower.contains("argon") -> 1
            lower.startsWith("gemini-3.8") -> 2
            lower.startsWith("gemini-3.5") -> 3
            lower.startsWith("gemini-3") -> 4
            lower.startsWith("gemini-2.5-flash") && !lower.contains("lite") -> 5
            lower.startsWith("gemini-2.5-pro") -> 6
            lower.startsWith("gemini-2.5-flash-lite") -> 7
            lower.startsWith("gemini-2.0") -> 8
            lower.startsWith("gemini-1.") -> 20
            else -> 10
        }
    }

    private fun extractChunkText(jsonString: String): String {
        return try {
            val obj = JSONObject(jsonString)
            val candidates = obj.optJSONArray("candidates") ?: return ""
            val firstCandidate = candidates.optJSONObject(0) ?: return ""
            val content = firstCandidate.optJSONObject("content") ?: return ""
            val parts = content.optJSONArray("parts") ?: return ""
            buildString {
                for (i in 0 until parts.length()) {
                    val text = parts.optJSONObject(i)?.optString("text").orEmpty()
                    append(text)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse SSE chunk", e)
            ""
        }
    }

    private fun isInvalidApiKeyError(body: String, httpCode: Int): Boolean {
        if (httpCode !in listOf(400, 401, 403)) return false
        return body.contains("API key", ignoreCase = true) ||
            body.contains("API_KEY_INVALID", ignoreCase = true) ||
            body.contains("PERMISSION_DENIED", ignoreCase = true)
    }

    private fun extractApiErrorMessage(body: String, httpCode: Int): String {
        val parsed = try {
            JSONObject(body).optJSONObject("error")?.optString("message").orEmpty()
        } catch (_: Exception) {
            ""
        }
        return when {
            isInvalidApiKeyError(body, httpCode) ->
                "Неверный или неактивный Gemini API key. Проверьте ключ в настройках."
            parsed.isNotBlank() -> parsed
            else -> "Ошибка Gemini API (HTTP $httpCode)"
        }
    }

    private fun buildRequestPayload(sourceText: String, settings: FixSettings): String {
        val systemText = """
            Ты — встроенный системный корректор текста Fix AI для Android.
            Твоя единственная задача — вернуть исправленный текст для прямой вставки вместо исходного выделения.
            Строгие правила:
            1. Возвращай ТОЛЬКО готовый исправленный текст — без пояснений, без вступлений, без кавычек вокруг всего текста и без Markdown-разметки.
            2. Сохраняй исходные переносы строк, эмодзи, числа, имена собственные и ссылки, если они не содержат явных опечаток.
            3. Если исходный текст уже абсолютно грамотный, верни его без изменений.
        """.trimIndent()

        val languageDirective = if (settings.preserveLanguage) {
            "Сохраняй язык исходного текста (не переводи на другой язык)."
        } else {
            "При необходимости приведи язык текста к естественному литературному виду."
        }
        val customDirective = settings.customRule
            .takeIf { it.isNotBlank() }
            ?.let { "\nДополнительное правило пользователя: $it" }
            .orEmpty()

        val userPrompt = buildString {
            append("Режим: ")
            append(settings.mode.promptInstruction)
            append("\n")
            append(languageDirective)
            append(customDirective)
            append("\n\nИсходный текст:\n")
            append(sourceText)
        }

        val root = JSONObject().apply {
            put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemText))
                )
            )
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", userPrompt))
                        )
                )
            )
            put(
                "generationConfig",
                JSONObject().put("temperature", 0.2)
            )
        }
        return root.toString()
    }

    private fun normalizeResult(original: String, rawResult: String): String {
        val trimmed = rawResult.trim()
        val leadingSpace = original.takeWhile { it == ' ' || it == '\t' }
        val trailingSpace = original.takeLastWhile { it == ' ' || it == '\t' }
        return if (original.isNotBlank() && (leadingSpace.isNotEmpty() || trailingSpace.isNotEmpty())) {
            "$leadingSpace$trimmed$trailingSpace"
        } else {
            trimmed
        }
    }
}
