package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicNaming
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicNamingInput
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Тест схемы имён/санитайзинга (спека 800, FR-023, `contracts/file-layout.md`).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicNamingTest {
    private fun input(
        author: String = "Сегодня в Мире",
        album: String = "2025 - Та, что лучше (сингл)",
        year: Int = 2025,
        number: Int = 1,
        title: String = "Та, что лучше",
        version: String? = null,
        ext: String = "flac",
    ) = YandexMusicNamingInput(
        author = author,
        albumTitle = album.removePrefix("$year - "),
        year = year,
        trackNumber = number,
        trackTitle = title,
        version = version,
        extension = ext,
    )

    @Test
    fun `путь совпадает со схемой коллекции`() {
        val rel = YandexMusicNaming.relativePath(input())
        assertEquals(
            "Сегодня в Мире/2025 - Та, что лучше (сингл)/2025 (01) [Сегодня в Мире] - Та, что лучше.flac",
            rel,
        )
    }

    @Test
    fun `двузначный номер трека и расширение по кодеку`() {
        val rel = YandexMusicNaming.relativePath(input(number = 7, ext = "m4a"))
        assertTrue(rel.contains("2025 (07) [Сегодня в Мире] - Та, что лучше.m4a"), rel)
    }

    @Test
    fun `сохраняет пробелы и амперсанд и вертикальную черту как коллекция`() {
        val rel =
            YandexMusicNaming.relativePath(
                input(
                    author = "Глеб Самойлоff & The MatriXX",
                    album = "Алло | שָׁלוֹם",
                    title = "Песня & | тест",
                ),
            )
        assertTrue(rel.startsWith("Глеб Самойлоff & The MatriXX/2025 - Алло | שָׁלוֹם/"), rel)
        assertTrue(rel.endsWith(" - Песня & | тест.flac"), rel)
    }

    @Test
    fun `заменяет запрещённые символы по карте SanitizePath`() {
        assertEquals("a-b", YandexMusicNaming.sanitizeSegment("a:b"))
        assertEquals("asx", YandexMusicNaming.sanitizeSegment("a\$*"))
        assertEquals("a_b", YandexMusicNaming.sanitizeSegment("a?b"))
        assertEquals("a`b", YandexMusicNaming.sanitizeSegment("a'b"))
        assertEquals("a_b", YandexMusicNaming.sanitizeSegment("a/b"))
        assertEquals("a_b", YandexMusicNaming.sanitizeSegment("a;b"))
    }

    @Test
    fun `совместимость с regex импорта вокруг дефиса и скобок`() {
        val rel = YandexMusicNaming.relativePath(input())
        val fileName = rel.substringAfterLast('/').removeSuffix(".flac")
        val regex = Regex("(\\d+)\\s+\\((\\d+)\\)\\s+\\[([\\S|\\s]+)]\\s+-\\s+([\\S|\\s]+)")
        val m = regex.find(fileName)
        assertTrue(m != null, "имя должно разбираться импортом: $fileName")
        assertEquals("2025", m!!.groupValues[1])
        assertEquals("01", m.groupValues[2])
        assertEquals("Сегодня в Мире", m.groupValues[3])
        assertEquals("Та, что лучше", m.groupValues[4])
    }

    @Test
    fun `коллизия добавляет суффикс track id перед расширением`() {
        val rel = YandexMusicNaming.relativePath(input(), collisionTrackId = 123456789L)
        assertTrue(rel.endsWith("Та, что лучше [track 123456789].flac"), rel)
    }

    @Test
    fun `имя файла не длиннее 255 байт utf8 и не оканчивается точкой`() {
        val longTitle = "я".repeat(400)
        val rel = YandexMusicNaming.relativePath(input(title = longTitle, album = "а".repeat(300), author = "Ю".repeat(300)))
        val name = rel.substringAfterLast('/')
        assertTrue(name.toByteArray(Charsets.UTF_8).size <= 255, "bytes=${name.toByteArray(Charsets.UTF_8).size}")
        assertFalse(name.trimEnd('.').isEmpty())
        assertFalse(name.contains("\u0000"))
    }

    @Test
    fun `каталог альбома и обложка`() {
        val i = input()
        assertEquals("Сегодня в Мире/2025 - Та, что лучше (сингл)", YandexMusicNaming.relativeAlbumDir(i))
        assertEquals("Сегодня в Мире/2025 - Та, что лучше (сингл)/cover.jpg", YandexMusicNaming.coverRelativePath(i))
    }

    @Test
    fun `пустой сегмент становится подчёркиванием`() {
        assertEquals("_", YandexMusicNaming.sanitizeSegment(""))
        assertEquals("_", YandexMusicNaming.sanitizeSegment("   "))
    }
}
