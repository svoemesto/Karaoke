package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicDownloadService
import com.svoemesto.karaokeapp.model.Song
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Файл текста рядом с аудиофайлом (sidecar `.songtext`).
 */
class YandexMusicSidecarTest {
    @Test
    fun `имя файла текста совпадает с именем аудио`() {
        val audio = Path.of("/tmp/Album/2006 (01) [7Б] - Песня.flac")
        assertEquals(
            Path.of("/tmp/Album/2006 (01) [7Б] - Песня.songtext"),
            YandexMusicDownloadService.songtextPathFor(audio),
        )
    }

    @Test
    fun `readSongtextSidecar читает сырое и санитизированное имя`(
        @TempDir dir: Path,
    ) {
        val raw = "2006 (01) [7Б] - Появись!"
        val sanitized = "2006 (01) [7Б] - Появись_"
        Files.writeString(dir.resolve("$raw.songtext"), "\uFEFFТекст из Яндекса")
        assertEquals("Текст из Яндекса", Song.readSongtextSidecar(dir.toString(), raw, sanitized))

        Files.delete(dir.resolve("$raw.songtext"))
        Files.writeString(dir.resolve("$sanitized.songtext"), "Текст после переименования")
        assertEquals("Текст после переименования", Song.readSongtextSidecar(dir.toString(), raw, sanitized))
    }

    @Test
    fun `readSongtextSidecar возвращает null если файла нет`(
        @TempDir dir: Path,
    ) {
        assertNull(Song.readSongtextSidecar(dir.toString(), "нет", "нет"))
    }

    @Test
    fun `renameSongtextSidecar переносит файл вслед за аудио`(
        @TempDir dir: Path,
    ) {
        val raw = "2006 (01) [7Б] - Появись!"
        val sanitized = "2006 (01) [7Б] - Появись_"
        Files.writeString(dir.resolve("$raw.songtext"), "Текст")
        Song.renameSongtextSidecar(dir.toString(), raw, sanitized)
        assertFalse(Files.exists(dir.resolve("$raw.songtext")))
        assertTrue(Files.exists(dir.resolve("$sanitized.songtext")))
    }
}
