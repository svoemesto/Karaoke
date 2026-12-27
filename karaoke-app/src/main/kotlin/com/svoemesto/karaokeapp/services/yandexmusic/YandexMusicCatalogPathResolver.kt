package com.svoemesto.karaokeapp.services.yandexmusic

import com.svoemesto.karaokeapp.PROJECT_ROOT_FOLDERS
import com.svoemesto.karaokeapp.WORKING_DATABASE
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.model.Song
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Куда кладётся аудио Яндекс.Музыки (спека 805).
 *
 * @property root базовый каталог: папка автора из каталога либо прежний
 *   `/sm-karaoke/work/yandex-music` для автора вне каталога;
 * @property includeAuthorDir добавлять ли сегмент `<автор>` в путь (только legacy-режим).
 */
data class YandexMusicDownloadTarget(
    val root: Path,
    val includeAuthorDir: Boolean,
)

/**
 * Выбор папки автора для новой загрузки (спека 805).
 *
 * Папка автора берётся из каталога, а не из имени артиста Яндекса: у песен автора
 * в БД `root_folder` может устареть (например, после переноса `done1` → `done2`).
 * Для каждого сохранённого `root_folder` применяется тот же перебор кандидатов и
 * проверка фактического файла песни, что в [Song.repairRootFolder], после чего
 * берётся родитель реального каталога альбома. Если у автора несколько таких
 * родительских каталогов, выбирается тот, где больше песен; при равенстве —
 * fail-closed (legacy-путь), чтобы не положить альбом в чужую папку.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicCatalogPathResolver(
    private val database: KaraokeConnection = WORKING_DATABASE,
    private val roots: List<String> = PROJECT_ROOT_FOLDERS,
    private val songRowsLoader: (Long) -> List<Pair<String, String>> = { authorId ->
        YandexMusicCatalogPathResolver.loadSongRowsFromDb(database, authorId)
    },
) {
    /**
     * Папка автора по фактическому расположению его песен.
     *
     * @return нормализованный путь или `null`, если у автора нет песен/папки в каталоге
     *   либо выбор неоднозначен.
     */
    fun resolveAuthorFolder(authorId: Long): Path? {
        if (authorId <= 0L) return null
        val rows = runCatching { songRowsLoader(authorId) }.getOrElse { emptyList() }
        return resolveAuthorFolderFromRows(rows)
    }

    internal fun resolveAuthorFolderFromRows(rows: List<Pair<String, String>>): Path? {
        if (rows.isEmpty()) return null
        val byStored = rows.filter { it.first.isNotBlank() && it.second.isNotBlank() }.groupBy({ it.first }, { it.second })
        val counts = linkedMapOf<Path, Int>()
        for ((storedRoot, fileNames) in byStored) {
            val actual =
                fileNames
                    .asSequence()
                    .mapNotNull { fileName -> Song.resolveRootFolderBySongFile(storedRoot, fileName, roots) }
                    .firstOrNull()
                    ?: continue
            val parent =
                runCatching { Paths.get(actual).parent?.normalize() }
                    .getOrNull()
                    ?: continue
            if (!Files.isDirectory(parent)) continue
            counts[parent] = (counts[parent] ?: 0) + fileNames.size
        }
        val max = counts.values.maxOrNull() ?: return null
        val winners = counts.filterValues { it == max }.keys
        return winners.singleOrNull()
    }

    /**
     * Целевой корень для нового альбома: папка автора из каталога, иначе legacy-корень.
     */
    fun targetForAlbum(
        authorId: Long,
    ): YandexMusicDownloadTarget {
        val authorFolder = resolveAuthorFolder(authorId)
        return if (authorFolder != null) {
            YandexMusicDownloadTarget(root = authorFolder, includeAuthorDir = false)
        } else {
            YandexMusicDownloadTarget(
                root = Paths.get(YandexMusicConfig.ROOT_FOLDER),
                includeAuthorDir = true,
            )
        }
    }

    /**
     * Занят ли каталог уже заведённой песней каталога (`tbl_songs.root_folder`)?
     *
     * Защита от молчаливого подмешивания файлов в папку существующего локального
     * альбома, который не привязан к загружаемому альбому Яндекса.
     */
    fun isCatalogAlbumFolder(
        dir: Path,
        authorId: Long,
    ): Boolean {
        if (authorId <= 0L) return false
        val target = dir.normalize().toString()
        val rows = runCatching { songRowsLoader(authorId) }.getOrElse { return false }
        val targetName = dir.normalize().fileName?.toString()
        return rows.any { (stored, _) ->
            if (stored == target) {
                true
            } else {
                targetName != null && runCatching { Paths.get(stored).fileName?.toString() == targetName }.getOrDefault(false)
            }
        }
    }

    companion object {
        private fun loadSongRowsFromDb(
            database: KaraokeConnection,
            authorId: Long,
        ): List<Pair<String, String>> {
            val connection = database.getConnection() ?: return emptyList()
            return try {
                connection
                    .prepareStatement(
                        "SELECT s.root_folder, s.file_name FROM tbl_songs s " +
                            "JOIN tbl_authors a ON a.author = s.song_author WHERE a.id = ?",
                    ).use { ps ->
                        ps.setLong(1, authorId)
                        ps.executeQuery().use { rs ->
                            val result = mutableListOf<Pair<String, String>>()
                            while (rs.next()) {
                                result.add((rs.getString(1) ?: "") to (rs.getString(2) ?: ""))
                            }
                            result
                        }
                    }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }
}
