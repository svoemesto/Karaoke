package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.FakeKaraokeConnection
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicCatalogPathResolver
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/**
 * Тест выбора папки автора из каталога (спека 805).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicCatalogPathResolverTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `устаревший done1 не выбирается - файл песни лежит в done2`() {
        val done1Album = tmp.resolve("done1/Jane Air/2026 - Альбом")
        val done2Album = tmp.resolve("done2/Jane Air/2026 - Альбом")
        Files.createDirectories(done1Album.resolve("done_files"))
        Files.createDirectories(done2Album)
        Files.writeString(done2Album.resolve("2026 (01) [Jane Air] - Песня.flac"), "x")

        val resolver =
            YandexMusicCatalogPathResolver(
                database = FakeKaraokeConnection(),
                roots = listOf(tmp.resolve("work").toString(), tmp.resolve("done1").toString(), tmp.resolve("done2").toString()),
                songRowsLoader = { emptyList() },
            )
        val authorFolder =
            resolver.resolveAuthorFolderFromRows(
                listOf("/sm-karaoke/done1/Jane Air/2026 - Альбом" to "2026 (01) [Jane Air] - Песня"),
            )

        assertEquals(tmp.resolve("done2/Jane Air").normalize(), authorFolder)
    }

    @Test
    fun `выбирается папка большинства песен`() {
        val mainAlbum1 = tmp.resolve("done2/Юрий Шатунов/1990 - Один")
        val mainAlbum2 = tmp.resolve("done2/Юрий Шатунов/1991 - Два")
        val otherAlbum = tmp.resolve("done2/По заявкам/Юра Шатунов/2002 - Три")
        listOf(mainAlbum1, mainAlbum2, otherAlbum).forEach { Files.createDirectories(it) }
        Files.writeString(mainAlbum1.resolve("1990 (01) [Юрий Шатунов] - А.flac"), "x")
        Files.writeString(mainAlbum2.resolve("1991 (01) [Юрий Шатунов] - Б.flac"), "x")
        Files.writeString(otherAlbum.resolve("2002 (01) [Юрий Шатунов] - В.flac"), "x")

        val resolver =
            YandexMusicCatalogPathResolver(
                database = FakeKaraokeConnection(),
                roots = listOf(tmp.resolve("work").toString(), tmp.resolve("done1").toString(), tmp.resolve("done2").toString()),
                songRowsLoader = { emptyList() },
            )
        val authorFolder =
            resolver.resolveAuthorFolderFromRows(
                listOf(
                    "/sm-karaoke/done1/Юрий Шатунов/1990 - Один" to "1990 (01) [Юрий Шатунов] - А",
                    "/sm-karaoke/done1/Юрий Шатунов/1990 - Один" to "1990 (02) [Юрий Шатунов] - А2",
                    "/sm-karaoke/done2/Юрий Шатунов/1991 - Два" to "1991 (01) [Юрий Шатунов] - Б",
                    "/sm-karaoke/done1/По заявкам/Юра Шатунов/2002 - Три" to "2002 (01) [Юрий Шатунов] - В",
                ),
            )

        assertEquals(tmp.resolve("done2/Юрий Шатунов").normalize(), authorFolder)
    }

    @Test
    fun `нет песен - папка не выбирается, загрузка уходит в legacy`() {
        val resolver =
            YandexMusicCatalogPathResolver(
                database = FakeKaraokeConnection(),
                roots = listOf(tmp.toString()),
                songRowsLoader = { emptyList() },
            )
        assertNull(resolver.resolveAuthorFolder(42L))
    }
}
