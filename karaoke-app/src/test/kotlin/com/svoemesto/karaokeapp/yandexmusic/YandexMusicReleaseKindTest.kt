package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicNaming
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicReleaseKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Классификация релиза Яндекс-Музыки: сингл/концертная запись, суффикс папки (спека 815).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicReleaseKindTest {
    @Test
    fun `сингл по type и без повтора суффикса`() {
        assertTrue(YandexMusicReleaseKind.isSingle("single"))
        assertTrue(YandexMusicReleaseKind.isSingle("SINGLE"))
        assertFalse(YandexMusicReleaseKind.isSingle(null))
        assertEquals("Молодые ветра (сингл)", YandexMusicReleaseKind.albumFolderTitle("Молодые ветра", "single"))
        assertEquals("Молодые ветра (сингл)", YandexMusicReleaseKind.albumFolderTitle("Молодые ветра (сингл)", "single"))
        assertEquals("The Best", YandexMusicReleaseKind.albumFolderTitle("The Best", null))
    }

    @Test
    fun `концертная запись по type, version и названию`() {
        assertTrue(YandexMusicReleaseKind.isConcert("live", null, "Альбом"))
        assertTrue(YandexMusicReleaseKind.isConcert(null, "Live Цми Белгород, 07.10.2011", "Юбилейный концерт"))
        assertTrue(YandexMusicReleaseKind.isConcert(null, "Live", "Live"))
        assertTrue(YandexMusicReleaseKind.isConcert(null, null, "Концерт в Рок-Сити"))
        assertFalse(YandexMusicReleaseKind.isConcert(null, "Remix", "Песня"))
        assertTrue(YandexMusicReleaseKind.isConcert(null, "Live in Studio", "Песня"))
        assertFalse(YandexMusicReleaseKind.isConcert(null, "Remix А.Б.", "Олимпия"))
    }

    @Test
    fun `подпись типа релиза для таблицы`() {
        assertEquals("сингл", YandexMusicReleaseKind.label("single", null, "Песня"))
        assertEquals("концертная запись", YandexMusicReleaseKind.label(null, "Live", "Альбом"))
        assertEquals("концертная запись", YandexMusicReleaseKind.label("live", null, "Альбом"))
        assertEquals("сборник", YandexMusicReleaseKind.label("compilation", null, "Альбом"))
        assertEquals("", YandexMusicReleaseKind.label(null, null, "Альбом"))
    }

    @Test
    fun `папка сингла получает суффикс, папка обычного альбома нет`() {
        assertEquals("7Б/2025 - Песня (сингл)", YandexMusicNaming.albumDir("7Б", 2025, "Песня", "single"))
        assertEquals("2025 - Песня (сингл)", YandexMusicNaming.albumDirOnly(2025, "Песня", "single"))
        assertEquals("7Б/2008 - 7 лет. Юбилейный", YandexMusicNaming.albumDir("7Б", 2008, "7 лет. Юбилейный", null))
    }
}
