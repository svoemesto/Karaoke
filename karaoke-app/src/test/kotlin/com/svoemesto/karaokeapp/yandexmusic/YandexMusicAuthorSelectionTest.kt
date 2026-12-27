package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.FakeKaraokeConnection
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicAlbum
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicArtist
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicDownloadService
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicTrackInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Тест выбора автора для имён файлов/каталога обложки (спека 800, FR-023):
 * для альбома с несколькими исполнителями берётся автор, для которого запрошена
 * загрузка, а не первый исполнитель из ответа API.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicAuthorSelectionTest {
    private val service = YandexMusicDownloadService(database = FakeKaraokeConnection())

    private val takNado = YandexMusicArtist(id = 9046418, name = "Так Надо")
    private val janeAir = YandexMusicArtist(id = 425612, name = "Jane Air")

    private val album =
        YandexMusicAlbum(
            id = 42312955,
            title = "Чёрная Река (Из шоу \"Доктор Звук\")",
            metaType = "music",
            year = 2026,
            artists = listOf(takNado, janeAir),
        )

    @Test
    fun `автор альбома - запрошенный автор, а не первый исполнитель`() {
        val track =
            YandexMusicTrackInfo(
                id = 151917174,
                title = "Чёрная Река (Из шоу \"Доктор Звук\")",
                artists = listOf(takNado, janeAir),
            )
        assertEquals("Jane Air", service.resolveAuthor(album, track, "Jane Air"))
    }

    @Test
    fun `без запрошенного автора - первый исполнитель трека`() {
        val track =
            YandexMusicTrackInfo(
                id = 151917174,
                title = "Чёрная Река",
                artists = listOf(takNado, janeAir),
            )
        assertEquals("Так Надо", service.resolveAuthor(album, track, ""))
    }

    @Test
    fun `без запрошенного автора и артистов трека - первый исполнитель альбома`() {
        val track = YandexMusicTrackInfo(id = 151917174, title = "Чёрная Река")
        assertEquals("Так Надо", service.resolveAuthor(album, track, ""))
    }
}
