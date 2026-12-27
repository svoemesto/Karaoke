package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.controllers.YandexMusicController
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicSettingsDto
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicSettingsRequest
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicTokenDto
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping

/**
 * Контрактный тест админ-API Яндекс.Музыки (спека 800, `contracts/api-admin.md`).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicApiContractTest {
    private val clazz = YandexMusicController::class.java

    private fun hasGet(path: String): Boolean =
        clazz.declaredMethods.any { m -> m.getAnnotation(GetMapping::class.java)?.value?.any { it == path } == true }

    private fun hasPost(path: String): Boolean =
        clazz.declaredMethods.any { m -> m.getAnnotation(PostMapping::class.java)?.value?.any { it == path } == true }

    @Test
    fun `базовый путь контроллера и все эндпоинты объявлены`() {
        val base =
            clazz
                .getAnnotation(RequestMapping::class.java)
                ?.value
                ?.toList()
                .orEmpty()
        assertEquals(listOf("/api/yandex-music"), base)
        assertTrue(hasGet("/state"))
        assertTrue(hasPost("/settings"))
        assertTrue(hasGet("/authors"))
        assertTrue(hasPost("/authors/{id}/check"))
        assertTrue(hasPost("/albums/{albumId}/download"))
        assertTrue(hasPost("/albums/resolve-download"))
        assertTrue(hasGet("/downloads"))
    }

    @Test
    fun `parseAlbumIdRef принимает id и ссылки на альбом`() {
        assertEquals(123L, YandexMusicController.parseAlbumIdRef("123"))
        assertEquals(123L, YandexMusicController.parseAlbumIdRef("https://music.yandex.ru/album/123"))
        assertEquals(123L, YandexMusicController.parseAlbumIdRef("https://music.yandex.ru/album/123/track/456"))
        assertEquals(123L, YandexMusicController.parseAlbumIdRef("https://music.yandex.ru/artist/42/album/123"))
        assertEquals(123L, YandexMusicController.parseAlbumIdRef("album/123"))
        assertNull(YandexMusicController.parseAlbumIdRef(null))
        assertNull(YandexMusicController.parseAlbumIdRef(""))
        assertNull(YandexMusicController.parseAlbumIdRef("https://music.yandex.ru/artist/42"))
        assertNull(YandexMusicController.parseAlbumIdRef("0"))
        assertNull(YandexMusicController.parseAlbumIdRef("-5"))
    }

    @Test
    fun `настройки по умолчанию - выкл, выкл, 60 минут`() {
        val defaults = YandexMusicSettingsDto()
        assertEquals(false, defaults.autoDownload)
        assertEquals(false, defaults.periodicCheck)
        assertEquals(60, defaults.intervalMinutes)
        val req = YandexMusicSettingsRequest()
        assertNull(req.autoDownload)
        assertNull(req.periodicCheck)
        assertNull(req.intervalMinutes)
    }

    @Test
    fun `статусы токена - четыре значения`() {
        val names =
            com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicTokenStatus.entries
                .map { it.name }
        assertEquals(listOf("OK", "MISSING", "INVALID", "UNAUTHORIZED"), names)
        val dto = YandexMusicTokenDto("OK")
        assertEquals("OK", dto.status)
    }
}
