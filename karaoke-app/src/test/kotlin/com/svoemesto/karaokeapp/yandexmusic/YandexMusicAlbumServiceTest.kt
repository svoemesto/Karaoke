package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicAlbum
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicAlbumService
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicTrackInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Тест логики обнаружения/новизны (спека 800, FR-006/FR-007/FR-008/FR-009).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicAlbumServiceTest {
    private fun album(
        id: Long,
        year: Int,
        release: String? = null,
        title: String = "A$id",
    ) = YandexMusicAlbum(
        id = id,
        title = title,
        metaType = "music",
        year = year,
        releaseDate = release,
    )

    @Test
    fun `самый свежий альбом - по году, releaseDate и id`() {
        val albums = listOf(album(1, 2020), album(2, 2024, "2024-05-01T00:00:00+03:00"), album(3, 2024, "2024-12-01T00:00:00+03:00"), album(4, 2024, "2024-12-01T00:00:00+03:00"))
        val sorted = albums.sortedWith(YandexMusicAlbumService.LATEST_ALBUM_ORDER)
        assertEquals(4L, sorted.first().id)
        assertEquals(2024, sorted.first().year)
    }

    @Test
    fun `список найденных альбомов - год и id по убыванию`() {
        val albums = listOf(album(10, 2020), album(7, 2024), album(9, 2024), album(8, 2023))
        val sorted = albums.sortedWith(YandexMusicAlbumService.ALBUM_LIST_ORDER)
        assertEquals(listOf(9L, 7L, 8L, 10L), sorted.map { it.id })
    }

    @Test
    fun `точное извлечение albumId из process_args - 1 не равно 12`() {
        val args1 = """[["runFunctionWithArgs","yandexMusicDownload","albumId=1","authorId=5"]]"""
        val args12 = """[["runFunctionWithArgs","yandexMusicDownload","albumId=12","authorId=5"]]"""
        assertEquals(1L, YandexMusicAlbumService.extractAlbumIdFromArgsJson(args1))
        assertEquals(12L, YandexMusicAlbumService.extractAlbumIdFromArgsJson(args12))
        assertTrue(YandexMusicAlbumService.extractAlbumIdFromArgsJson(args1) != YandexMusicAlbumService.extractAlbumIdFromArgsJson(args12))
    }

    @Test
    fun `некорректный process_args не даёт albumId`() {
        assertNull(YandexMusicAlbumService.extractAlbumIdFromArgsJson(null))
        assertNull(YandexMusicAlbumService.extractAlbumIdFromArgsJson(""))
        assertNull(YandexMusicAlbumService.extractAlbumIdFromArgsJson("not-json"))
        assertNull(YandexMusicAlbumService.extractAlbumIdFromArgsJson("""[["foo","bar"]]"""))
        assertNull(YandexMusicAlbumService.extractAlbumIdFromArgsJson("""[["x","albumId=abc"]]"""))
        assertNull(YandexMusicAlbumService.extractAlbumIdFromArgsJson("""[["x","albumId=1x"]]"""))
    }

    @Test
    fun `releaseDate разбирается в timestamp`() {
        assertNotNull(YandexMusicAlbumService.parseReleaseDate("2024-12-01T00:00:00+03:00"))
        assertNotNull(YandexMusicAlbumService.parseReleaseDate("2024-12-01T00:00:00"))
        assertNotNull(YandexMusicAlbumService.parseReleaseDate("2024-12-01"))
        assertNull(YandexMusicAlbumService.parseReleaseDate(null))
        assertNull(YandexMusicAlbumService.parseReleaseDate(""))
        assertNull(YandexMusicAlbumService.parseReleaseDate("garbage"))
    }

    @Test
    fun `подкасты и аудиокниги отсекаются по типу трека`() {
        val music = YandexMusicTrackInfo(id = 1, title = "M", type = "music")
        val podcast = YandexMusicTrackInfo(id = 2, title = "P", type = "podcast-episode")
        val audiobook = YandexMusicTrackInfo(id = 3, title = "B", type = "audiobook")
        assertTrue(music.isMusic)
        assertFalse(podcast.isMusic)
        assertFalse(audiobook.isMusic)
    }

    @Test
    fun `legacyReason - 1 для нового названия и 0 для совпадающего`() {
        assertEquals(1, YandexMusicAlbumService.legacyReason("Старый", "Новый"))
        assertEquals(0, YandexMusicAlbumService.legacyReason("Тот же", "Тот же"))
    }
}
