package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.FakeKaraokeConnection
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicCatalogLinkService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Тест консервативного сопоставления названий (спека 805).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicCatalogLinkServiceTest {
    private val service = YandexMusicCatalogLinkService(FakeKaraokeConnection())

    @Test
    fun `полное совпадение после нормализации`() {
        assertEquals(
            10L,
            service.chooseUniqueLocalMatch("В цвете", listOf(10L to "В Цвете")),
        )
        assertEquals(
            11L,
            service.chooseUniqueLocalMatch("Чёрная река", listOf(11L to "Черная река")),
        )
    }

    @Test
    fun `базовое название без скобок - если полного совпадения нет`() {
        assertEquals(
            20L,
            service.chooseUniqueLocalMatch("Jingle Bells", listOf(20L to "Jingle Bells (сингл)")),
        )
        assertNull(service.chooseUniqueLocalMatch("Пуля (Strings Orchestra Studio Live)", listOf(21L to "Пуля (сингл)")))
    }

    @Test
    fun `версионные уточнения в скобках не дают автопривязки`() {
        assertNull(service.chooseUniqueLocalMatch("Greatest Hits", listOf(30L to "Greatest Hits (Live)")))
        assertNull(service.chooseUniqueLocalMatch("White Bambi", listOf(31L to "White Bambi (Remixed)")))
        assertNull(service.chooseUniqueLocalMatch("Jane Air", listOf(32L to "Jane Air (Reissue)")))
    }

    @Test
    fun `неоднозначное базовое название не привязывается автоматически`() {
        val candidates =
            listOf(
                1L to "Пуля (Remastered 2023)",
                2L to "Пуля (Sped Up)",
            )
        assertNull(service.chooseUniqueLocalMatch("Пуля", candidates))
    }

    @Test
    fun `разные полные названия без базового совпадения не привязываются`() {
        assertNull(service.chooseUniqueLocalMatch("Чёрная Река (Из шоу \"Доктор Звук\")", listOf(1L to "Другая песня")))
    }
}
