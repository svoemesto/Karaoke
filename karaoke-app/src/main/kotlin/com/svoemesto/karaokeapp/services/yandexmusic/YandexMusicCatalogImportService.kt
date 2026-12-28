package com.svoemesto.karaokeapp.services.yandexmusic

import com.svoemesto.karaokeapp.AppLog
import com.svoemesto.karaokeapp.HealthReport
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.WORKING_DATABASE
import com.svoemesto.karaokeapp.model.Album
import com.svoemesto.karaokeapp.model.AlbumType
import com.svoemesto.karaokeapp.model.Author
import com.svoemesto.karaokeapp.model.YandexMusicKnownAlbum
import com.svoemesto.karaokeapp.model.YandexMusicTrack
import com.svoemesto.karaokeapp.model.Song
import com.svoemesto.karaokeapp.sanitizeSongFileName
import com.svoemesto.karaokeapp.services.KSS_APP
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.SAC_APP
import com.svoemesto.karaokeapp.services.StorageApiClient
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap

/**
 * Добавление загруженного Яндекс-альбома в локальный каталог (спека 809).
 *
 * Переиспользует импорт из папки ([Song.createFromPath]) и существующую привязку
 * Яндекс → каталог: создаёт автора/альбом/песни, назначает обложку из `cover.jpg`
 * (400×400), читает тексты из sidecar-файлов `.songtext` и связывает записи реестра
 * с созданными песнями.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicCatalogImportService(
    private val database: KaraokeConnection = WORKING_DATABASE,
    private val storageService: KaraokeStorageService = KSS_APP,
    private val storageApiClient: StorageApiClient = SAC_APP,
    private val linkService: YandexMusicCatalogLinkService = YandexMusicCatalogLinkService(database),
    private val downloadService: YandexMusicDownloadService = YandexMusicDownloadService(database = database),
) {
    /**
     * Результат добавления альбома в каталог.
     *
     * @param status `added`, `already_in_catalog`, `not_downloaded` или `error`.
     */
    data class CatalogAddResult(
        val status: String,
        val localAlbumId: Long? = null,
        val message: String = "",
        val addedSongs: Int = 0,
        val linkedTracks: Int = 0,
        val lyricsAvailable: Int = 0,
        val coverAssigned: Boolean = false,
    )

    private data class KnownAlbumRow(
        val authorId: Long,
        val title: String,
        val year: Int,
        val releaseType: String,
        val version: String,
        val localAlbumId: Long?,
    )

    private data class RegistryTrackRow(
        val trackId: Long,
        val title: String,
        val filePath: String,
    )

    private val albumLocks = ConcurrentHashMap<Long, Any>()

    /**
     * Добавить загруженный альбом в каталог.
     *
     * @param yandexAlbumId id альбома Яндекс.Музыки.
     * @param authorId локальный автор (если не задан — берётся из реестра).
     */
    fun addAlbumToCatalog(
        yandexAlbumId: Long,
        authorId: Long? = null,
    ): CatalogAddResult {
        if (yandexAlbumId <= 0) return CatalogAddResult("error", message = "Некорректный albumId")
        val lock = albumLocks.computeIfAbsent(yandexAlbumId) { Any() }
        synchronized(lock) {
            return addAlbumToCatalogLocked(yandexAlbumId, authorId)
        }
    }

    private fun addAlbumToCatalogLocked(
        yandexAlbumId: Long,
        authorId: Long?,
    ): CatalogAddResult {
        val connection =
            database.getConnection()
                ?: return CatalogAddResult("error", message = "Нет соединения с БД")
        val known =
            readKnownAlbum(connection, yandexAlbumId, authorId)
                ?: return CatalogAddResult("error", message = "Альбом Яндекса не найден в реестре")
        if (known.localAlbumId != null) {
            ensureAlbumPictures(known.localAlbumId)
            applyAlbumTypeFromYandex(known.localAlbumId, known)
            return CatalogAddResult(
                status = "already_in_catalog",
                localAlbumId = known.localAlbumId,
                message = "Альбом уже есть в базе (локальный альбом #${known.localAlbumId})",
            )
        }
        Author.getAuthorById(
            id = known.authorId,
            database = database,
            storageService = storageService,
            storageApiClient = storageApiClient,
        ) ?: return CatalogAddResult("error", message = "Локальный автор не найден")

        val tracks = readDownloadedTracks(connection, yandexAlbumId, known.authorId)
        val existing =
            tracks.mapNotNull { track ->
                val path = downloadService.resolveAudioPath(track.filePath)
                if (path != null && Files.isRegularFile(path)) track to path else null
            }
        if (existing.isEmpty()) {
            return CatalogAddResult(
                status = "not_downloaded",
                message = "Нет загруженных файлов альбома",
            )
        }
        val group =
            existing
                .filter { it.second.parent != null }
                .groupBy { it.second.parent }
                .maxByOrNull { it.value.size }
                ?: return CatalogAddResult("error", message = "Не удалось определить папку альбома")
        val albumDir: Path = group.key
        val albumTracks = group.value

        var lyricsAvailable = 0
        for ((track, audioPath) in albumTracks) {
            if (downloadService.ensureLyricsSidecar(track.trackId, audioPath)) lyricsAvailable++
        }

        val importResult =
            try {
                Song.createFromPath(
                    albumDir.toString(),
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            } catch (e: Exception) {
                return CatalogAddResult(
                    status = "error",
                    message = "Ошибка импорта из папки: ${e.message ?: e.javaClass.simpleName}",
                )
            }
        val addedSongs = importResult.addedSongs
        val localAlbumId =
            addedSongs
                .mapNotNull { it.albumId }
                .groupingBy { it }
                .eachCount()
                .maxByOrNull { it.value }
                ?.key
                ?: findAlbumIdByFolder(albumDir.toString())
                ?: return CatalogAddResult(
                    status = "error",
                    message = "Не удалось определить локальный альбом после импорта",
                )
        applyAlbumTypeFromYandex(localAlbumId, known)

        val coverFile = File(albumDir.toFile(), YandexMusicConfig.COVER_FILE_NAME)
        val songForCover =
            addedSongs.firstOrNull { it.albumId == localAlbumId }
                ?: loadSongForAlbum(localAlbumId)
        val coverAssigned =
            if (coverFile.isFile && songForCover != null) {
                if (songForCover.pictureAlbum == null) {
                    Album.applyAlbumCoverFromFile(albumDir.toString(), coverFile, songForCover)
                } else {
                    true
                }
            } else {
                false
            }

        ensureAlbumPictures(localAlbumId)
        for (song in addedSongs) {
            try {
                HealthReport.startRepairAll(song, database, storageService, storageApiClient)
            } catch (e: Exception) {
                AppLog.warn(
                    category = YandexMusicAlbumService.CATEGORY,
                    code = "YM-CATALOG-004",
                    event = "yandex_music.catalog.repair_failed",
                    fields = mapOf("songId" to song.id, "albumId" to localAlbumId),
                    error = e,
                )
            }
        }

        val albumLinked = linkService.linkAlbum(known.authorId, yandexAlbumId, localAlbumId)
        if (!albumLinked) {
            return CatalogAddResult(
                status = "error",
                localAlbumId = localAlbumId,
                message = "Не удалось привязать альбом к каталогу",
            )
        }
        var linkedByFile = 0
        for ((track, audioPath) in albumTracks) {
            val baseName = audioPath.fileName.toString().substringBeforeLast('.')
            val matches =
                Song.findExistingByFileNameSpellings(
                    fileNameSpellings = listOf(baseName, baseName.sanitizeSongFileName()),
                    rootFolder = albumDir.toString(),
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            val localSong = matches.firstOrNull() ?: continue
            if (linkService.linkTrack(track.trackId, localSong.id)) linkedByFile++
            val actualAudio = Path.of(localSong.rootFolder, "${localSong.fileName}.flac")
            if (Files.isRegularFile(actualAudio)) {
                updateTrackFilePath(track.trackId, actualAudio.toString())
            } else {
                AppLog.warn(
                    category = YandexMusicAlbumService.CATEGORY,
                    code = "YM-CATALOG-001",
                    event = "yandex_music.catalog.actual_audio_missing",
                    fields =
                        mapOf(
                            "trackId" to track.trackId,
                            "rootFolder" to localSong.rootFolder,
                            "fileName" to localSong.fileName,
                        ),
                )
            }
        }
        val linkedTracks =
            linkService
                .listAlbumTracks(known.authorId, yandexAlbumId)
                .count { it.localSongId != null }
        val message =
            "Добавлено песен: ${addedSongs.size}, привязано треков: $linkedTracks " +
                "(по файлам: $linkedByFile), обложка: ${if (coverAssigned) "да" else "нет"}, " +
                "тексты: $lyricsAvailable"
        return CatalogAddResult(
            status = "added",
            localAlbumId = localAlbumId,
            message = message,
            addedSongs = addedSongs.size,
            linkedTracks = linkedTracks,
            lyricsAvailable = lyricsAvailable,
            coverAssigned = coverAssigned,
        )
    }

    /**
     * Досоздать картинки автора и альбома по всем песням локального альбома.
     *
     * Выполняется и для уже привязанного альбома: раньше при `already_in_catalog`
     * картинки не проверялись, и пропущенный `LogoAuthor.png` оставался без записи
     * в `tbl_pictures` навсегда. Ошибка одной песни не отменяет остальные.
     */
    private fun ensureAlbumPictures(localAlbumId: Long) {
        val songs =
            Song.loadListFromDb(
                args = mapOf("album_id" to localAlbumId.toString()),
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
                withoutMarkersAndText = true,
            )
        songs.forEach { song ->
            try {
                song.ensurePictureAuthor()
                song.ensurePictureAlbum()
            } catch (e: Exception) {
                AppLog.warn(
                    category = YandexMusicAlbumService.CATEGORY,
                    code = "YM-CATALOG-004",
                    event = "yandex_music.catalog.picture_ensure_failed",
                    fields = mapOf("songId" to song.id, "albumId" to localAlbumId),
                    error = e,
                )
            }
        }
    }

    private fun readKnownAlbum(
        connection: Connection,
        yandexAlbumId: Long,
        authorId: Long?,
    ): KnownAlbumRow? {
        val sql =
            "SELECT author_id, title, year, release_type, version, local_album_id FROM ${YandexMusicKnownAlbum.TABLE_NAME} " +
                "WHERE album_id = ?" + (if (authorId != null) " AND author_id = ?" else "") +
                " ORDER BY id LIMIT 1"
        return try {
            connection.prepareStatement(sql).use { ps ->
                ps.setLong(1, yandexAlbumId)
                if (authorId != null) ps.setLong(2, authorId)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    KnownAlbumRow(
                        authorId = rs.getLong("author_id"),
                        title = rs.getString("title") ?: "",
                        year = rs.getInt("year"),
                        releaseType = rs.getString("release_type") ?: "",
                        version = rs.getString("version") ?: "",
                        localAlbumId = rs.getObject("local_album_id")?.let { (it as Number).toLong() },
                    )
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readDownloadedTracks(
        connection: Connection,
        yandexAlbumId: Long,
        authorId: Long,
    ): List<RegistryTrackRow> {
        val sql =
            "SELECT track_id, title, file_path FROM ${YandexMusicTrack.TABLE_NAME} " +
                "WHERE album_id = ? AND author_id = ? AND status = ? AND file_path <> '' ORDER BY track_id"
        return try {
            connection.prepareStatement(sql).use { ps ->
                ps.setLong(1, yandexAlbumId)
                ps.setLong(2, authorId)
                ps.setString(3, YandexMusicTrack.DOWNLOADED)
                ps.executeQuery().use { rs ->
                    val result = mutableListOf<RegistryTrackRow>()
                    while (rs.next()) {
                        result.add(
                            RegistryTrackRow(
                                trackId = rs.getLong("track_id"),
                                title = rs.getString("title") ?: "",
                                filePath = rs.getString("file_path") ?: "",
                            ),
                        )
                    }
                    result
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun findAlbumIdByFolder(albumDir: String): Long? {
        val connection = database.getConnection() ?: return null
        val sql =
            "SELECT album_id FROM tbl_songs WHERE root_folder = ? AND album_id IS NOT NULL " +
                "GROUP BY album_id ORDER BY count(*) DESC, album_id LIMIT 1"
        return try {
            connection.prepareStatement(sql).use { ps ->
                ps.setString(1, albumDir)
                ps.executeQuery().use { rs -> if (rs.next()) rs.getLong("album_id") else null }
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Проставить типу альбома каталога признак из метаданных Яндекса.
     *
     * Значение по умолчанию `STUDIO` перезаписывается только на не-студийный тип;
     * уже выставленный оператором не-студийный тип сохраняется.
     *
     * @see knowledge/product/features/yandex-music-downloader.md
     */
    private fun applyAlbumTypeFromYandex(
        localAlbumId: Long,
        known: KnownAlbumRow,
    ) {
        val mapped = YandexMusicReleaseKind.albumType(known.releaseType, known.version, known.title)
        if (mapped == AlbumType.STUDIO) return
        try {
            val album =
                Album.getAlbumById(
                    id = localAlbumId,
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                ) ?: return
            if (album.albumTypeEnum == mapped) return
            if (album.albumTypeEnum != AlbumType.STUDIO) return
            album.albumTypeEnum = mapped
            album.save()
        } catch (e: Exception) {
            AppLog.warn(
                category = YandexMusicAlbumService.CATEGORY,
                code = "YM-CATALOG-003",
                event = "yandex_music.catalog.album_type_failed",
                fields = mapOf("localAlbumId" to localAlbumId, "type" to mapped.dbValue),
                error = e,
            )
        }
    }

    private fun loadSongForAlbum(localAlbumId: Long): Song? =
        try {
            val connection = database.getConnection() ?: return null
            val songId =
                connection.prepareStatement("SELECT id FROM tbl_songs WHERE album_id = ? ORDER BY id LIMIT 1").use { ps ->
                    ps.setLong(1, localAlbumId)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getLong("id") else null }
                } ?: return null
            Song.loadFromDbById(
                id = songId,
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        } catch (_: Exception) {
            null
        }

    private fun updateTrackFilePath(
        trackId: Long,
        filePath: String,
    ) {
        val connection = database.getConnection() ?: return
        var previousAutoCommit = true
        try {
            previousAutoCommit = connection.autoCommit
            val updated =
                connection
                    .prepareStatement("UPDATE ${YandexMusicTrack.TABLE_NAME} SET file_path = ? WHERE track_id = ?")
                    .use { ps ->
                        ps.setString(1, filePath)
                        ps.setLong(2, trackId)
                        ps.executeUpdate()
                    }
            if (!previousAutoCommit) connection.commit()
            if (updated == 0) {
                AppLog.warn(
                    category = YandexMusicAlbumService.CATEGORY,
                    code = "YM-CATALOG-002",
                    event = "yandex_music.catalog.file_path_not_updated",
                    fields = mapOf("trackId" to trackId),
                )
            }
        } catch (e: Exception) {
            runCatching { if (!previousAutoCommit) connection.rollback() }
            AppLog.warn(
                category = YandexMusicAlbumService.CATEGORY,
                code = "YM-CATALOG-002",
                event = "yandex_music.catalog.file_path_update_failed",
                fields = mapOf("trackId" to trackId),
                error = e,
            )
        } finally {
            runCatching { connection.autoCommit = previousAutoCommit }
        }
    }
}
