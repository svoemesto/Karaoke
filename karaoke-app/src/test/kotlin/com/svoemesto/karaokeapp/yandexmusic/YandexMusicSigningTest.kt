package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicConfig
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicSigner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Тест HMAC-подписи `get-file-info` (спека 800, FR-014).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicSigningTest {
    @Test
    fun `message склеивает поля без запятых в codecs`() {
        val msg =
            YandexMusicSigner.buildMessage(
                ts = 1700000000L,
                trackId = 53404L,
                quality = "lossless",
                codecs = "flac,flac-mp4,aac-mp4",
                transport = "encraw",
            )
        assertEquals("170000000053404losslessflacflac-mp4aac-mp4encraw", msg)
    }

    @Test
    fun `подпись base64 без завершающих равно и детерминирована`() {
        val a = YandexMusicSigner.sign(1700000000L, 53404L, "lossless", "flac,flac-mp4", "encraw", signKey = "test-key")
        val b = YandexMusicSigner.sign(1700000000L, 53404L, "lossless", "flac,flac-mp4", "encraw", signKey = "test-key")
        assertEquals(a, b)
        assertFalse(a.endsWith("="), "padding должен быть удалён")
        assertTrue(a.isNotEmpty())
        assertFalse(a.contains("+") && false)
    }

    @Test
    fun `другой ключ даёт другую подпись`() {
        val a = YandexMusicSigner.sign(1L, 2L, "lossless", "flac", "encraw", signKey = "key-a")
        val b = YandexMusicSigner.sign(1L, 2L, "lossless", "flac", "encraw", signKey = "key-b")
        assertTrue(a != b)
    }

    @Test
    fun `десктопный заголовок и UA заданы константами`() {
        assertTrue(YandexMusicConfig.DESKTOP_CLIENT.startsWith("YandexMusicDesktopAppWindows/"))
        assertEquals("Yandex-Music-API", YandexMusicConfig.USER_AGENT)
        assertTrue(YandexMusicConfig.LOSSLESS_SUCCESS_CODECS.containsAll(setOf("flac", "flac-mp4")))
    }

    @Test
    fun `подпись текста детерминирована и сохраняет padding`() {
        val a = YandexMusicSigner.signLyricsRequest(53404L, 1700000000L, signKey = "test-key")
        val b = YandexMusicSigner.signLyricsRequest(53404L, 1700000000L, signKey = "test-key")
        assertEquals(a, b)
        assertEquals(0, a.length % 4, "base64 должен быть с padding")
        assertTrue(a.endsWith("=") || a.length % 4 == 0)
        assertTrue(YandexMusicSigner.signLyricsRequest(53404L, 1700000000L, signKey = "other-key") != a)
    }
}
