package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicAlbum
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicAlbumService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Тест API-ветки `checkLastAlbum` (спека 800, FR-005/FR-010, research R-010).
 *
 * Наблюдаемые контракты: код `1` (новое название) / `0` (прежнее), самый свежий
 * музыкальный альбом берётся из `direct-albums`; сам мониторинг идёт через
 * `YandexMusicAlbumService.checkLegacyTrigger()` (HTTP API), а не Playwright.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicLegacyTriggerTest {
    @Test
    fun `код результата сохраняет сравнение с lastAlbumProcessed`() {
        assertEquals(1, YandexMusicAlbumService.legacyReason("Старый альбом", "Новый альбом"))
        assertEquals(0, YandexMusicAlbumService.legacyReason("Тот же альбом", "Тот же альбом"))
    }

    @Test
    fun `свежий музыкальный альбом выбирается из direct-albums по году`() {
        val albums =
            listOf(
                YandexMusicAlbum(id = 1, title = "Старый", metaType = "music", year = 2020),
                YandexMusicAlbum(id = 2, title = "Новый", metaType = "music", year = 2026),
                YandexMusicAlbum(id = 3, title = "Подкаст", metaType = "podcast", year = 2026),
            )
        val music = albums.filter { it.metaType.equals("music", ignoreCase = true) }
        val latest = music.sortedWith(YandexMusicAlbumService.LATEST_ALBUM_ORDER).first()
        assertEquals("Новый", latest.title)
        assertEquals(2026, latest.year)
    }

    @Test
    fun `legacy-триггер делегирован в API-сервис без вызова Playwright-поиска`() {
        assertTrue(
            YandexMusicAlbumService::class.java.methods.any { it.name == "checkLegacyTrigger" },
            "YandexMusicAlbumService.checkLegacyTrigger должен существовать",
        )
        val source = java.io.File("src/main/kotlin/com/svoemesto/karaokeapp/KaraokeProcessWorker.kt")
        if (source.isFile) {
            val text = source.readText(Charsets.UTF_8)
            val branchStart = text.indexOf("if (Karaoke.checkLastAlbum)")
            if (branchStart >= 0) {
                val branch = text.substring(branchStart, minOf(text.length, branchStart + 2500))
                assertFalse(branch.contains("checkLastAlbumYm()"), "ветка checkLastAlbum не должна вызывать Playwright-поиск")
                assertTrue(branch.contains("checkLegacyTrigger"), "ветка checkLastAlbum должна идти через API-сервис")
            }
        }
    }
}
