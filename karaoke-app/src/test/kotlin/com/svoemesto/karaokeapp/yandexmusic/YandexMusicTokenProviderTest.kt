package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicTokenProvider
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicTokenStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Тест парсинга/статусов токен-файла (спека 800, FR-001/FR-002/FR-020).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicTokenProviderTest {
    @TempDir
    lateinit var tempDir: Path

    private fun provider(file: Path): YandexMusicTokenProvider = YandexMusicTokenProvider(file)

    @Test
    fun `parseToken принимает токен одной строкой`() {
        assertEquals("abc_DEF-123", YandexMusicTokenProvider.parseToken("abc_DEF-123\n"))
        assertEquals("abc_DEF-123", YandexMusicTokenProvider.parseToken("  abc_DEF-123  "))
    }

    @Test
    fun `parseToken принимает redirect-фрагмент и часть до амперсанда`() {
        assertEquals(
            "tok123",
            YandexMusicTokenProvider.parseToken("access_token=tok123&token_type=bearer&expires_in=123"),
        )
        assertEquals("tok123", YandexMusicTokenProvider.parseToken("tok123&token_type=bearer"))
    }

    @Test
    fun `parseToken отклоняет пустоту несколько строк и мусор`() {
        assertNull(YandexMusicTokenProvider.parseToken(""))
        assertNull(YandexMusicTokenProvider.parseToken("   \n  "))
        assertNull(YandexMusicTokenProvider.parseToken("line1\nline2"))
        assertNull(YandexMusicTokenProvider.parseToken("access_token="))
        assertNull(YandexMusicTokenProvider.parseToken("token_type=bearer"))
        assertNull(YandexMusicTokenProvider.parseToken("a b"))
    }

    @Test
    fun `нет файла - MISSING`() {
        val state = provider(tempDir.resolve("absent.txt")).currentState()
        assertEquals(YandexMusicTokenStatus.MISSING, state.status)
        assertNull(state.token)
        assertTrue(state.instruction.isNotBlank())
    }

    @Test
    fun `невалидный файл - INVALID`() {
        val file = tempDir.resolve("token.txt")
        Files.writeString(file, "line1\nline2")
        val state = provider(file).currentState()
        assertEquals(YandexMusicTokenStatus.INVALID, state.status)
        assertNull(state.token)
    }

    @Test
    fun `валидный файл - OK и токен доступен`() {
        val file = tempDir.resolve("token.txt")
        Files.writeString(file, "secret-value-for-test\n")
        val state = provider(file).currentState()
        assertEquals(YandexMusicTokenStatus.OK, state.status)
        assertEquals("secret-value-for-test", state.token)
    }

    @Test
    fun `401 помечает токен UNAUTHORIZED до изменения файла и сбрасывается обновлением`() {
        val file = tempDir.resolve("token.txt")
        Files.writeString(file, "old-token")
        val p = provider(file)
        assertEquals(YandexMusicTokenStatus.OK, p.currentState().status)
        p.markUnauthorized()
        assertEquals(YandexMusicTokenStatus.UNAUTHORIZED, p.currentState().status)
        assertNull(p.tokenForRequest())
        // Обновление файла — работа возобновляется без перезапуска.
        Files.writeString(file, "new-token")
        assertEquals(YandexMusicTokenStatus.OK, p.currentState().status)
        assertEquals("new-token", p.tokenForRequest())
    }

    @Test
    fun `перечитывание файла при каждом обращении`() {
        val file = tempDir.resolve("token.txt")
        Files.writeString(file, "first")
        val p = provider(file)
        assertEquals("first", p.tokenForRequest())
        Files.writeString(file, "second")
        assertEquals("second", p.tokenForRequest())
    }

    @Test
    fun `сообщение об ошибке не содержит значения токена`() {
        val file = tempDir.resolve("token.txt")
        Files.writeString(file, "super-secret-token-value")
        val p = provider(file)
        p.markUnauthorized()
        val state = p.currentState()
        assertNotNull(state.message)
        assertFalse(state.message.contains("super-secret-token-value"))
        assertFalse(state.instruction.contains("super-secret-token-value"))
    }
}
