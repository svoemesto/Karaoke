package com.svoemesto.karaokeapp.llm

import com.svoemesto.karaokeapp.karaokePropertiesMap
import com.svoemesto.karaokeapp.services.LlmChatService
import com.svoemesto.karaokeapp.services.LlmHttpRequest
import com.svoemesto.karaokeapp.services.LlmTarget
import com.svoemesto.karaokeapp.services.LlmTransport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Офлайн-проверка резолв-цепочки единого LLM-клиента (specs/796-llm-provider-config,
 * KARAOKE-467; research.md § 2, data-model.md § 7) — без сети/фасада, по образцу
 * VkPropertiesRefreshTest (карта свойств манипулируется напрямую, значения сохраняются
 * и восстанавливаются).
 *
 * TDD (tasks.md T004): тесты пишутся ДО реализации LlmChatService и сначала падают.
 */
internal class LlmChatServiceTest {
    private val saved = mutableMapOf<String, Any?>()
    private val keys = listOf("llmProvider", "llmModel", "llmFacadeUrl", "llmFacadeToken", "lmStudioUrl", "lmStudioModel", "lmStudioApiKey", "lmStudioTimeoutMs")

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
    }

    private fun setPreset(provider: String, model: String, facadeUrl: String, token: String = "test-token") {
        karaokePropertiesMap["llmProvider"] = provider
        karaokePropertiesMap["llmModel"] = model
        karaokePropertiesMap["llmFacadeUrl"] = facadeUrl
        karaokePropertiesMap["llmFacadeToken"] = token
    }

    private fun setLegacy(url: String, model: String, apiKey: String = "") {
        karaokePropertiesMap["lmStudioUrl"] = url
        karaokePropertiesMap["lmStudioModel"] = model
        karaokePropertiesMap["lmStudioApiKey"] = apiKey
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

    @Test
    fun `пресет задан - резолвится facade-таргет с URL, заголовками и моделью`() {
        setPreset(provider = "nafanya", model = "Qwen3.8-27B", facadeUrl = "http://172.18.0.1:8096")
        val target = LlmChatService.resolveLlmTarget()
        assertTrue(target is LlmTarget.Facade, "ожидался Facade-таргет")
        val facade = target as LlmTarget.Facade
        assertEquals("http://172.18.0.1:8096/v1/chat/completions", facade.url)
        assertEquals("nafanya", facade.provider)
        assertEquals("test-token", facade.token)
        assertEquals("Qwen3.8-27B", facade.model)
    }

    @Test
    fun `пресет пуст, lmStudioUrl задан - резолвится direct-таргет (fallback FR-008)`() {
        setLegacy(url = "http://192.168.1.50:1234/v1/chat/completions", model = "local-model", apiKey = "secret")
        val target = LlmChatService.resolveLlmTarget()
        assertTrue(target is LlmTarget.Direct, "ожидался Direct-таргет")
        val direct = target as LlmTarget.Direct
        assertEquals("http://192.168.1.50:1234/v1/chat/completions", direct.url)
        assertEquals("local-model", direct.model)
        assertEquals("secret", direct.apiKey)
    }

    @Test
    fun `ничего не настроено - таргет null, chat возвращает null`() {
        val target = LlmChatService.resolveLlmTarget()
        assertNull(target, "ничего не настроено - нет таргета")
        assertNull(LlmChatService.chat("sys", "user"), "chat без настройки возвращает null")
    }

    @Test
    fun `пресет задан, но llmFacadeUrl пуст - НЕ скрытый fallback на lmStudio (FR-009)`() {
        karaokePropertiesMap["llmProvider"] = "nafanya"
        karaokePropertiesMap["llmModel"] = "Qwen3.8-27B"
        karaokePropertiesMap["llmFacadeUrl"] = ""
        setLegacy(url = "http://192.168.1.50:1234/v1/chat/completions", model = "local-model")
        val target = LlmChatService.resolveLlmTarget()
        // Пресет выбран — lmStudio* НЕ используется как скрытый переключение.
        assertTrue(target == null || target is LlmTarget.Facade, "пресет не должен переключаться на lmStudio*")
        val transport = FakeTransport(null)
        val result = LlmChatService.chat("sys", "user", transport)
        assertNull(result, "настроенный пресет без facadeUrl - ошибка, не fallback")
        assertTrue(transport.calls.none { it.url.contains("192.168.1.50") }, "никакого вызова lmStudio* при выбранном пресете")
    }

    @Test
    fun `настроенный пресет + упавший фасад - ошибка БЕЗ авто-ретрая и переключения (FR-009)`() {
        setPreset(provider = "lmstudio", model = "strata-model", facadeUrl = "http://172.18.0.1:8096")
        setLegacy(url = "http://192.168.1.50:1234/v1/chat/completions", model = "local-model")
        val transport = FakeTransport(null) // фасад «упал»
        val result = LlmChatService.chat("sys", "user", transport)
        assertNull(result, "отказ провайдера - ошибка, не тихий fallback")
        assertEquals(1, transport.calls.size, "без авто-ретрая: ровно один вызов")
        assertEquals("http://172.18.0.1:8096/v1/chat/completions", transport.calls[0].url)
        assertEquals("lmstudio", transport.calls[0].headers["X-Facade-Provider"])
        assertEquals("test-token", transport.calls[0].headers["X-Facade-Token"])
        assertTrue(transport.calls.none { it.url.contains("192.168.1.50") }, "без скрытого переключения на lmStudio*")
    }

    @Test
    fun `успешный ответ фасада парсится в content (OpenAI-форма)`() {
        setPreset(provider = "ollama-cloud", model = "kimi-k2", facadeUrl = "http://172.18.0.1:8096/")
        val transport = FakeTransport("""{"choices":[{"message":{"content":"  ответ LLM  "}}]}""")
        val result = LlmChatService.chat("sys", "user", transport)
        assertEquals("ответ LLM", result, "content тримится")
        assertEquals("http://172.18.0.1:8096/v1/chat/completions", transport.calls[0].url, "trailing slash нормализуется")
        val body = transport.calls[0].body
        assertTrue(body.contains("\"model\":\"kimi-k2\""), "тело содержит выбранную модель")
        assertTrue(body.contains("\"role\":\"system\""), "тело содержит system-промпт")
    }

    @Test
    fun `direct-таргет шлёт Bearer-ключ, если задан (существующая логика lmStudio)`() {
        setLegacy(url = "http://192.168.1.50:1234/v1/chat/completions", model = "local-model", apiKey = "secret")
        val transport = FakeTransport("""{"choices":[{"message":{"content":"ok"}}]}""")
        val result = LlmChatService.chat("sys", "user", transport)
        assertEquals("ok", result)
        assertEquals("Bearer secret", transport.calls[0].headers["Authorization"])
    }

    @Test
    fun `таймаут наследует lmStudioTimeoutMs (дефолт 120000)`() {
        setPreset(provider = "nafanya", model = "m", facadeUrl = "http://172.18.0.1:8096")
        val transport = FakeTransport("""{"choices":[{"message":{"content":"ok"}}]}""")
        LlmChatService.chat("sys", "user", transport)
        assertEquals(120_000L, transport.calls[0].timeoutMs, "дефолтный таймаут")
        karaokePropertiesMap["lmStudioTimeoutMs"] = 5_000L
        LlmChatService.chat("sys", "user", transport)
        assertEquals(5_000L, transport.calls[1].timeoutMs, "таймаут читается на каждый вызов (BR-148-паттерн)")
    }
}
