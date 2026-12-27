package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.KaraokeProcess
import com.svoemesto.karaokeapp.KaraokeProcessTypes
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicAlbumService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Тест атомарных предпосылок single-flight/lane (спека 800, FR-013/FR-018/SC-006).
 *
 * Проверяются вынесенные чистые части: точное сравнение `albumId` из `process_args`,
 * выделенные lane 3/4 не пересекаются с существующими, правила due-графика.
 * Полноценный параллельный тест с PostgreSQL выполняется в ручном quickstart (T070).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicConcurrencyTest {
    @Test
    fun `albumId в process_args сравнивается как число, а не подстрока`() {
        val args1 = """[["runFunctionWithArgs","yandexMusicDownload","albumId=1","authorId=5"]]"""
        val args12 = """[["runFunctionWithArgs","yandexMusicDownload","albumId=12","authorId=5"]]"""
        val args100 = """[["runFunctionWithArgs","yandexMusicDownload","albumId=100","authorId=5"]]"""
        val parsed = listOf(args1, args12, args100).map { YandexMusicAlbumService.extractAlbumIdFromArgsJson(it) }
        assertEquals(listOf(1L, 12L, 100L), parsed)
        assertEquals(3, parsed.toSet().size)
    }

    @Test
    fun `новые lane не пересекаются с существующими и дают лимит 2`() {
        val a = KaraokeProcess.THREAD_LANE_YANDEX_MUSIC_A
        val b = KaraokeProcess.THREAD_LANE_YANDEX_MUSIC_B
        assertEquals(3, a)
        assertEquals(4, b)
        assertNotEquals(a, b)
        val existing =
            setOf(
                KaraokeProcess.THREAD_LANE_HEAVY_RENDER,
                KaraokeProcess.THREAD_LANE_LIGHT_BACKGROUND,
                KaraokeProcess.THREAD_LANE_REMOTE_STORE_UPLOAD,
                KaraokeProcess.THREAD_LANE_HEALTH_REPORT,
                KaraokeProcess.THREAD_LANE_STEM_JOBS,
            )
        assertTrue(a !in existing && b !in existing)
        assertEquals(2, setOf(a, b).size)
    }

    @Test
    fun `тип задачи YANDEX_MUSIC_DOWNLOAD зарегистрирован`() {
        assertTrue(KaraokeProcessTypes.entries.any { it.name == "YANDEX_MUSIC_DOWNLOAD" })
    }

    @Test
    fun `due-график периодической проверки`() {
        assertTrue(
            com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicDownloadScheduler
                .isDue(0, 1_000, 60)
        )
        assertTrue(
            com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicDownloadScheduler
                .isDue(1_000, 1_000 + 60 * 60_000, 60)
        )
        assertTrue(
            !com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicDownloadScheduler
                .isDue(1_000, 2_000, 60)
        )
    }
}
