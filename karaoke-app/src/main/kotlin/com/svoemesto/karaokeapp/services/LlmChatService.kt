package com.svoemesto.karaokeapp.services

import com.svoemesto.karaokeapp.KaraokeProperties
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

// DTO-именование (решение лида 2026-12-26, tasks.md T012): ПЕРЕИСПОЛЬЗОВАТЬ существующие имена
// LmStudioMessageDto/LmStudioChatRequestDto/LmStudioChoiceMessageDto/LmStudioChoiceDto/
// LmStudioChatResponseDto — минимальный diff; переименован только сам клиент (LmStudioService →
// LlmChatService).
@Serializable
data class LmStudioMessageDto(
    val role: String,
    val content: String,
)

@Serializable
data class LmStudioChatRequestDto(
    val model: String,
    val messages: List<LmStudioMessageDto>,
    val temperature: Double = 0.1,
    val stream: Boolean = false,
)

@Serializable
data class LmStudioChoiceMessageDto(
    val content: String = "",
)

@Serializable
data class LmStudioChoiceDto(
    val message: LmStudioChoiceMessageDto = LmStudioChoiceMessageDto(),
)

@Serializable
data class LmStudioChatResponseDto(
    val choices: List<LmStudioChoiceDto> = emptyList(),
)

/**
 * Целевой вызов LLM — результат резолв-цепочки единого клиента (research.md § 2,
 * data-model.md § 7). Пресет DSH → [Facade]; lmStudio*-fallback → [Direct]; ничего не
 * настроено → null (ошибка задания в очереди, Pass 380).
 */
internal sealed class LlmTarget {
    abstract val url: String
    abstract val model: String
    abstract val timeoutMs: Long

    /** Хост-фасад DSH-провайдеров: URL фасада + X-Facade-Token/X-Facade-Provider (FR-005/FR-006). */
    data class Facade(
        override val url: String,
        val provider: String,
        val token: String,
        override val model: String,
        override val timeoutMs: Long,
    ) : LlmTarget()

    /** Прямой вызов OpenAI-compatible URL (LM Studio или ручной fallback, FR-007/FR-008). */
    data class Direct(
        override val url: String,
        override val model: String,
        val apiKey: String,
        override val timeoutMs: Long,
    ) : LlmTarget()
}

/** HTTP-запрос единого клиента — seam для офлайн-тестов (фейковый транспорт, без сети). */
data class LlmHttpRequest(
    val url: String,
    val headers: Map<String, String>,
    val body: String,
    val timeoutMs: Long,
)

/** Транспорт HTTP-вызова; production — [OkHttpLlmTransport], тесты — фейковый. */
internal fun interface LlmTransport {
    fun execute(request: LlmHttpRequest): String?
}

/**
 * Единый клиент LLM для всех потребителей («распарсивание» текста песни — [ScraperAgent],
 * AI-коррекция — [TextCorrectorAgent], AI-редактор SubsEdit — SongEditorController через
 * TextCorrectorAgent): одна настройка «Пресет DSH» (решение 3a владельца, FR-003).
 *
 * Резолв-цепочка на КАЖДЫЙ вызов (без кеша и перезапуска — US1/FR-013; BR-148-паттерн:
 * настройки читаются на границе использования, прецедент lyricsSearchEngine
 * KaraokeProperties.kt:550–554):
 * 1. [llmProvider]+[llmModel] непусты → фасад ([llmFacadeUrl] + /v1/chat/completions,
 *    заголовки X-Facade-Token из [llmFacadeToken] и X-Facade-Provider); пресет выбран, но
 *    llmFacadeUrl пуст → таргет null (ошибка, НЕ скрытый fallback — FR-009);
 * 2. иначе lmStudioUrl непустой → прямой вызов (существующая логика LM Studio; FR-008);
 * 3. иначе → null («LLM не настроен» → ошибка задания в очереди, Pass 380).
 *
 * Отказ настроенного пресета/провайдера → null + диагностика потребителя: БЕЗ авто-ретрая
 * и БЕЗ скрытого переключения на lmStudio*-путь или другого провайдера (FR-009; ручный fallback —
 * сценарий НЕОТСТРОЕННОГО пресета, решение analyze I1).
 *
 * @see knowledge/product/features/llm-provider-config.md (FR-006/Constitution VI)
 */
object LlmChatService {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Seam для офлайн-тестов (T004/T018 tasks.md): если задан, [chat] использует
     * фейковый транспорт вместо [OkHttpLlmTransport]. В production — null.
     */
    internal var transportOverride: LlmTransport? = null

    /** Публичный API потребителей — сохранён как у прежнего LmStudioService (null = отказ). */
    fun chat(
        systemPrompt: String,
        userText: String,
    ): String? = chat(systemPrompt, userText, transportOverride ?: OkHttpLlmTransport)

    /** Overload с инъекцией транспорта — офлайн-тесты (T004 tasks.md), без сети. */
    internal fun chat(
        systemPrompt: String,
        userText: String,
        transport: LlmTransport,
    ): String? {
        val target = resolveLlmTarget() ?: return null
        val request = buildRequest(target, systemPrompt, userText)
        val body = transport.execute(request) ?: return null
        return try {
            val parsed = json.decodeFromString(LmStudioChatResponseDto.serializer(), body)
            parsed.choices
                .firstOrNull()
                ?.message
                ?.content
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Резолв-цепочка единого клиента. Пустой результат = «ничего не настроено» (или пресет
     * без llmFacadeUrl) — потребитель превращает это в ошибку пайплайна (FR-009).
     */
    internal fun resolveLlmTarget(): LlmTarget? {
        val timeoutMs = KaraokeProperties.getLong("lmStudioTimeoutMs").takeIf { it > 0 } ?: 120_000L

        val provider = KaraokeProperties.getString("llmProvider").trim()
        val model = KaraokeProperties.getString("llmModel").trim()
        if (provider.isNotEmpty() && model.isNotEmpty()) {
            val facadeUrl = KaraokeProperties.getString("llmFacadeUrl").trim()
            if (facadeUrl.isEmpty()) return null // пресет выбран, но URL фасада не задан — FR-009: без скрытого fallback
            return LlmTarget.Facade(
                url = facadeUrl.trimEnd('/') + "/v1/chat/completions",
                provider = provider,
                token = KaraokeProperties.getString("llmFacadeToken"),
                model = model,
                timeoutMs = timeoutMs,
            )
        }

        val lmUrl = KaraokeProperties.getString("lmStudioUrl").trim()
        if (lmUrl.isEmpty()) return null
        return LlmTarget.Direct(
            url = lmUrl,
            model = KaraokeProperties.getString("lmStudioModel"),
            apiKey = KaraokeProperties.getString("lmStudioApiKey"),
            timeoutMs = timeoutMs,
        )
    }

    private fun buildRequest(
        target: LlmTarget,
        systemPrompt: String,
        userText: String,
    ): LlmHttpRequest {
        val requestDto =
            LmStudioChatRequestDto(
                model = target.model,
                messages =
                    listOf(
                        LmStudioMessageDto(role = "system", content = systemPrompt),
                        LmStudioMessageDto(role = "user", content = userText),
                    ),
            )
        val body = json.encodeToString(LmStudioChatRequestDto.serializer(), requestDto)
        val headers =
            when (target) {
                is LlmTarget.Facade ->
                    mapOf(
                        "Content-Type" to "application/json",
                        "X-Facade-Token" to target.token,
                        "X-Facade-Provider" to target.provider,
                    )
                is LlmTarget.Direct ->
                    if (target.apiKey.isNotBlank()) {
                        mapOf(
                            "Content-Type" to "application/json",
                            "Authorization" to "Bearer ${target.apiKey}",
                        )
                    } else {
                        mapOf("Content-Type" to "application/json")
                    }
            }
        return LlmHttpRequest(url = target.url, headers = headers, body = body, timeoutMs = target.timeoutMs)
    }
}

/**
 * Production-транспорт: тонкий OkHttp-клиент (паттерн прежнего LmStudioService — тот же
 * тонкий клиент, что WhisperAsrService/AlignmentServiceClient, с JSON-body). Отказ
 * (сеть/нестандартный ответ) → null; диагностика пайплайна — на стороне потребителя.
 */
object OkHttpLlmTransport : LlmTransport {
    override fun execute(request: LlmHttpRequest): String? {
        val client =
            OkHttpClient
                .Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(request.timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(request.timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(request.timeoutMs, TimeUnit.MILLISECONDS)
                .build()

        val requestBuilder =
            Request
                .Builder()
                .url(request.url)
                .post(request.body.toRequestBody("application/json".toMediaType()))
        request.headers.forEach { (name, value) -> requestBuilder.addHeader(name, value) }

        return try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }
}
