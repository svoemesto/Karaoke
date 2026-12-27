package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicDownloadScheduler
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Тест гейтинга периодической проверки (спека 800, FR-011/US3).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicSchedulerTest {
    @Test
    fun `выключенная проверка - no-op`() {
        val scheduler = YandexMusicDownloadScheduler()
        assertFalse(scheduler.runIfDue(null, enabled = false, intervalMinutes = 60, nowMs = 1_000_000))
    }

    @Test
    fun `due-логика уважает интервал в минутах`() {
        assertTrue(YandexMusicDownloadScheduler.isDue(0, 1000, 60))
        assertTrue(YandexMusicDownloadScheduler.isDue(1000, 1000 + 60 * 60_000, 60))
        assertFalse(YandexMusicDownloadScheduler.isDue(1000, 1000 + 60 * 60_000 - 1, 60))
        // Интервал < 1 трактуется как 1 минута.
        assertTrue(YandexMusicDownloadScheduler.isDue(1000, 1000 + 60_000, 0))
        assertFalse(YandexMusicDownloadScheduler.isDue(1000, 1000 + 59_999, 0))
    }

    @Test
    fun `повторный тик раньше интервала не проходит`() {
        // Проверяем только чистое правило: второй вызов с тем же временем не due.
        val t = 10_000_000L
        assertFalse(YandexMusicDownloadScheduler.isDue(t, t, 60))
    }
}
