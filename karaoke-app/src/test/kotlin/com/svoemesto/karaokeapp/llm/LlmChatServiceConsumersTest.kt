package com.svoemesto.karaokeapp.llm

import com.svoemesto.karaokeapp.karaokePropertiesMap
import com.svoemesto.karaokeapp.services.LlmChatService
import com.svoemesto.karaokeapp.services.LlmHttpRequest
import com.svoemesto.karaokeapp.services.LlmTransport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * T018 (tasks.md, US2): юнит-тест ЕДИНСТВА настройки — решение 3a владельца: все
 * LLM-потребители (парсинг [ScraperAgent], коррекция [TextCorrectorAgent], AI-редактор
 * SubsEdit через TextCorrectorAgent — путь SongEditorController:1179) используют ОДНУ
 * настройку «Пресет DSH» (FR-003). При смене llmProvider/llmModel все потребители
 * резолвятся в ОДИН и тот же фасад-таргет (фейковый транспорт, офлайн); per-consumer
 * настройки отсутствуют (вне scope — решение 3a).
 *
 * TDD (требование лида): тест написан ДО реализации seam'а
 * (LlmChatService.transportOverride) и сначала падает (compile error).
 */
internal class LlmChatServiceConsumersTest {
    private val saved = mutableMapOf<String, Any?>()
    private val keys =
        listOf(
            "llmProvider",
            "llmModel",
            "llmFacadeUrl",
            "llmFacadeToken",
            "lmStudioUrl",
            "lmStudioModel",
            "lmStudioApiKey",
            "lmStudioTimeoutMs",
        )

    @BeforeEach
    fun setUp() {
        keys.forEach { saved[it] = karaokePropertiesMap[it] }
    }

    @AfterEach
    fun tearDown() {
        keys.forEach {
            val value = saved[it]
            if (value == null) karaokePropertiesMap.remove(it) else karaokePropertiesMap[it] = value
        }
        LlmChatService.transportOverride = null
    }

    /** Фейковый транспорт: записывает вызовы, возвращает заданный ответ (без сети). */
    private class FakeTransport(
        val response: String?,
    ) : LlmTransport {
        val calls = mutableListOf<LlmHttpRequest>()

        override fun execute(request: LlmHttpRequest): String? {
            calls.add(request)
            return response
        }
    }

    private fun setPreset(
        provider: String,
        model: String,
    ) {
        karaokePropertiesMap["llmProvider"] = provider
        karaokePropertiesMap["llmModel"] = model
        karaokePropertiesMap["llmFacadeUrl"] = "http://172.18.0.1:8096"
        karaokePropertiesMap["llmFacadeToken"] = "test-token"
    }

    @Test
    fun `смена пресета - все потребители резолвятся в один и тот же фасад-таргет`() {
        setPreset(provider = "nafanya", model = "Qwen3.8-27B")
        val transport = FakeTransport("""{"choices":[{"message":{"content":"ok"}}]}""")
        LlmChatService.transportOverride = transport
        // Потребитель 1 — парсинг текста песни (ScraperAgent.extractLyrics).
        ScraperAgent().extractLyrics(pageContent = "текст страницы с песней", artist = "артист", songTitle = "песня")
        // Потребители 2/3 — коррекция (TextCorrectorAgent; тот же путь, что SongEditorController:1179).
        TextCorrectorAgent.fixSpelling("текст для коррекции")
        TextCorrectorAgent.fixPunctuation("текст для коррекции")

        assertEquals(3, transport.calls.size, "все три потребителя сделали вызовы")
        assertTrue(
            transport.calls.all { it.url == "http://172.18.0.1:8096/v1/chat/completions" },
            "все потребители — один и тот же фасад-URL",
        )
        assertTrue(
            transport.calls.all { it.headers["X-Facade-Provider"] == "nafanya" },
            "все потребители — один и тот же провайдер",
        )
        assertTrue(
            transport.calls.all { it.headers["X-Facade-Token"] == "test-token" },
            "все потребители — один и тот же токен фасада",
        )

        // Смена пресета — потребители сразу резолвятся в новый таргет (без перезапуска, US2/FR-003).
        setPreset(provider = "ollama-cloud", model = "kimi-k2")
        TextCorrectorAgent.fixSpelling("текст для коррекции")
        val last = transport.calls.last()
        assertEquals("http://172.18.0.1:8096/v1/chat/completions", last.url)
        assertEquals("ollama-cloud", last.headers["X-Facade-Provider"])
    }

    @Test
    fun `per-consumer настройки отсутствуют (решение 3a - вне scope)`() {
        // В карте свойств нет per-consumer LLM-ключей: только глобальные llmProvider/llmModel
        // (+ llmFacadeUrl/llmFacadeToken — инфраструктура фасада, не per-consumer).
        val perConsumerKeys =
            karaokePropertiesMap.keys.filter { key ->
                key.startsWith("llm") &&
                    key != "llmProvider" &&
                    key != "llmModel" &&
                    key != "llmFacadeUrl" &&
                    key != "llmFacadeToken"
            }
        assertTrue(perConsumerKeys.isEmpty(), "per-consumer LLM-настройки не существуют: $perConsumerKeys")
        val scraperKeys = karaokePropertiesMap.keys.filter { it.contains("scraper") && it.contains("llm") }
        assertTrue(scraperKeys.isEmpty(), "per-consumer настроек ScraperAgent нет: $scraperKeys")
    }

    /**
     * T021 (US3, FR-009 / решение analyze I1): manual-путь применяется ТОЛЬКО при пустых
     * llmProvider/llmModel. При НАСТРОЕННОМ пресете и упавшем фасаде — ошибка пайплайна
     * с диагностикой, БЕЗ переключения на lmStudio* (ручной fallback — сценарий
     * НЕОТСТРОЕННОГО пресета, не скрытое переключение).
     */
    @Test
    fun `пресет выбран и фасад упал - ошибка потребителя БЕЗ переключения на lmStudio (FR-009)`() {
        setPreset(provider = "nafanya", model = "Qwen3.8-27B")
        // lmStudio*-fallback настроен — но он НЕ должен использоваться при выбранном пресете.
        karaokePropertiesMap["lmStudioUrl"] = "http://192.168.1.50:1234/v1/chat/completions"
        val transport = FakeTransport(null) // фасад «упал»
        LlmChatService.transportOverride = transport

        val error =
            assertThrows(IllegalStateException::class.java) {
                ScraperAgent().extractLyrics("текст страницы", "артист", "песня")
            }
        assertTrue(error.message!!.contains("LLM недоступна"), "ошибка пайплайна с диагностикой")
        assertEquals(1, transport.calls.size, "без авто-ретрая: ровно один вызов фасада")
        assertTrue(
            transport.calls.none { it.url.contains("192.168.1.50") },
            "без скрытого переключения на lmStudio*",
        )
    }
}
