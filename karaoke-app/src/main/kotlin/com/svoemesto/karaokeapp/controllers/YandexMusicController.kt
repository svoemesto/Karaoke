package com.svoemesto.karaokeapp.controllers

import com.svoemesto.karaokeapp.AppLog
import com.svoemesto.karaokeapp.KaraokeProperties
import com.svoemesto.karaokeapp.KaraokeProcessTypes
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicAlbumDto
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicCheckResponse
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicDownloadSummaryDto
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicKnownAlbumLinkDto
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicLinkAlbumRequest
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicLinkTrackRequest
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicLocalAlbumDto
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicLocalSongDto
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicResolveDownloadRequest
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicSettingsDto
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicSettingsRequest
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicTokenDto
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicTrackLinkDto
import com.svoemesto.karaokeapp.controllers.dto.YandexMusicWatchedAuthorDto
import com.svoemesto.karaokeapp.model.YandexMusicKnownAlbum
import com.svoemesto.karaokeapp.model.YandexMusicTrack
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicApiException
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicApiClient
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicDownloadScheduler
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicErrorKind
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicRuntime
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicTokenStatus
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * Админ-API подсистемы Яндекс.Музыки (`/api/yandex-music`, спека 800, FR-027/FR-028).
 *
 * Полные контракты — `specs/800-yandex-music-downloader/contracts/api-admin.md`.
 * Токен/секреты не возвращаются. `POST /authors/{id}/check` — синхронный metadata-запрос
 * с таймаутами (очередь не блокирует). Альбом без музыкальных треков задачу не создаёт
 * (`no_music_tracks`).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
@RestController
@RequestMapping("/api/yandex-music")
class YandexMusicController {
    private val albumService get() = YandexMusicRuntime.albumService
    private val apiClient: YandexMusicApiClient get() = YandexMusicRuntime.apiClient
    private val tokenProvider get() = YandexMusicRuntime.tokenProvider
    private val linkService get() = YandexMusicRuntime.catalogLinkService

    @GetMapping("/state")
    fun state(): Map<String, Any?> {
        val token = tokenProvider.currentState()
        return mapOf(
            "token" to tokenDto(token.status, token.message, token.instruction),
            "settings" to currentSettings(),
            "activeDownloads" to countActiveDownloads(),
            "knownAlbums" to countRows("SELECT count(*) FROM ${YandexMusicKnownAlbum.TABLE_NAME}"),
            "downloadedTracks" to
                countRows(
                    "SELECT count(*) FROM ${YandexMusicTrack.TABLE_NAME} WHERE status = 'DOWNLOADED'",
                ),
            "lastPeriodicCheckAt" to
                YandexMusicDownloadScheduler.lastRunAtMs.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).toString() },
        )
    }

    @PostMapping("/settings")
    fun settings(
        @RequestBody req: YandexMusicSettingsRequest,
    ): ResponseEntity<Any> {
        val interval = req.intervalMinutes
        if (interval != null && (interval < 1 || interval > 10080)) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Интервал должен быть от 1 до 10080 минут")
        }
        try {
            req.autoDownload?.let { if (!KaraokeProperties.set("yandexMusicAutoDownload", it)) return settingsSaveFailed() }
            req.periodicCheck?.let { if (!KaraokeProperties.set("yandexMusicPeriodicCheck", it)) return settingsSaveFailed() }
            req.intervalMinutes?.let {
                if (!KaraokeProperties.set("yandexMusicPeriodicCheckIntervalMinutes", it)) return settingsSaveFailed()
            }
        } catch (e: Exception) {
            return settingsSaveFailed()
        }
        return ok(mapOf("settings" to currentSettings()))
    }

    @GetMapping("/authors")
    fun authors(): Map<String, Any?> =
        mapOf(
            "authors" to
                albumService
                    .listWatchedAuthors()
                    .map { YandexMusicWatchedAuthorDto(it.id, it.author, it.ymId) }
                    .sortedBy { it.author },
        )

    @PostMapping("/authors/{id}/check")
    fun checkAuthor(
        @PathVariable id: Long,
    ): ResponseEntity<Any> {
        val author =
            albumService.loadAuthorById(id)
                ?: return error(HttpStatus.NOT_FOUND, "NOT_FOUND", "Автор не найден или не является наблюдаемым с ymId")
        return try {
            val outcome = albumService.checkAuthor(author, enqueue = true)
            val response =
                YandexMusicCheckResponse(
                    authorId = outcome.authorId,
                    author = outcome.author,
                    baselineInitialized = outcome.baselineInitialized,
                    newAlbumIds = outcome.newAlbumIds,
                    enqueuedProcessIds = outcome.enqueuedProcessIds,
                    albums =
                        outcome.albums.map {
                            YandexMusicAlbumDto(
                                albumId = it.albumId,
                                title = it.title,
                                year = it.year,
                                type = it.type,
                                version = it.version,
                                typeLabel = it.typeLabel,
                                releaseDate = it.releaseDate,
                                metaType = it.metaType,
                                trackCount = it.trackCount,
                                known = it.known,
                                baseline = it.baseline,
                                downloadState = it.downloadState,
                                processId = it.processId,
                                localAlbumId = it.localAlbumId,
                                message = it.message,
                            )
                        },
                )
            ok(response)
        } catch (e: YandexMusicApiException) {
            error(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_UNAVAILABLE", e.message ?: "Metadata API недоступен")
        } catch (e: Exception) {
            error(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_UNAVAILABLE", "Ошибка проверки автора: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    @PostMapping("/albums/{albumId}/download")
    fun downloadAlbum(
        @PathVariable albumId: Long,
        @RequestParam(required = false) authorId: Long?,
        @RequestParam(required = false) addToCatalog: Boolean?,
    ): ResponseEntity<Any> {
        if (albumId <= 0) return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Некорректный albumId")
        val tokenError =
            checkTokenForDownload() ?: return error(
                HttpStatus.CONFLICT,
                "TOKEN_REQUIRED",
                tokenProvider.currentState().let { "${it.message}. ${it.instruction}" },
            )
        return downloadByAlbumId(albumId, authorId, addToCatalog == true)
    }

    @PostMapping("/albums/resolve-download")
    fun resolveDownload(
        @RequestBody req: YandexMusicResolveDownloadRequest,
    ): ResponseEntity<Any> {
        val albumId =
            parseAlbumIdRef(req.ref)
                ?: return error(HttpStatus.BAD_REQUEST, "INVALID_ALBUM_REF", "Укажите id альбома или ссылку вида /album/<id>")
        val tokenError =
            checkTokenForDownload() ?: return error(
                HttpStatus.CONFLICT,
                "TOKEN_REQUIRED",
                tokenProvider.currentState().let { "${it.message}. ${it.instruction}" },
            )
        return downloadByAlbumId(albumId, req.authorId, req.addToCatalog)
    }

    /** Добавить загруженный альбом в каталог (создать альбом/песни и привязать). */
    @PostMapping("/albums/{albumId}/add-to-catalog")
    fun addAlbumToCatalog(
        @PathVariable albumId: Long,
        @RequestParam(required = false) authorId: Long?,
    ): ResponseEntity<Any> =
        try {
            val result = YandexMusicRuntime.catalogImportService.addAlbumToCatalog(albumId, authorId)
            when (result.status) {
                "added", "already_in_catalog" ->
                    ok(
                        mapOf(
                            "status" to result.status,
                            "albumId" to albumId,
                            "localAlbumId" to result.localAlbumId,
                            "message" to result.message,
                            "addedSongs" to result.addedSongs,
                            "linkedTracks" to result.linkedTracks,
                            "lyricsAvailable" to result.lyricsAvailable,
                            "coverAssigned" to result.coverAssigned,
                        ),
                    )
                "not_downloaded" -> error(HttpStatus.CONFLICT, "NOT_DOWNLOADED", result.message)
                else -> error(HttpStatus.CONFLICT, "ADD_TO_CATALOG_FAILED", result.message)
            }
        } catch (e: Exception) {
            AppLog.error(
                category = "YandexMusicController",
                code = "YM-API-001",
                event = "yandex_music.add_to_catalog.failed",
                fields = mapOf("albumId" to albumId, "authorId" to authorId),
                error = e,
            )
            error(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "ADD_TO_CATALOG_FAILED",
                "Не удалось добавить альбом в базу: ${e.message ?: e.javaClass.simpleName}",
            )
        }

    @GetMapping("/downloads")
    fun downloads(
        @RequestParam(required = false) authorId: Long?,
    ): Map<String, Any?> {
        val items =
            albumService.downloadSummary().filter { authorId == null || it.authorId == authorId }.map {
                YandexMusicDownloadSummaryDto(
                    albumId = it.albumId,
                    title = it.title,
                    authorId = it.authorId,
                    authorName = it.authorName,
                    year = it.year,
                    type = it.type,
                    version = it.version,
                    typeLabel = it.typeLabel,
                    status = it.status,
                    processId = it.processId,
                    percentage = it.percentage,
                    downloaded = it.downloaded,
                    skipped = it.skipped,
                    failed = it.failed,
                    total = it.total,
                    lastError = it.lastError,
                    updatedAt = it.updatedAt,
                    localAlbumId = it.localAlbumId,
                    localAlbumName = it.localAlbumName,
                    linkedTracks = it.linkedTracks,
                )
            }
        return mapOf("albums" to items)
    }

    /** Все известные Яндекс-альбомы с состоянием привязки к каталогу (спека 805). */
    @GetMapping("/albums")
    fun albums(
        @RequestParam(required = false) authorId: Long?,
    ): Map<String, Any?> =
        mapOf(
            "albums" to
                linkService.listKnownAlbums(authorId).map {
                    YandexMusicKnownAlbumLinkDto(
                        authorId = it.authorId,
                        albumId = it.yandexAlbumId,
                        title = it.title,
                        year = it.year,
                        type = it.type,
                        version = it.version,
                        typeLabel = it.typeLabel,
                        baseline = it.baseline,
                        localAlbumId = it.localAlbumId,
                        localAlbumName = it.localAlbumName,
                        localAuthorName = it.localAuthorName,
                        downloadedTracks = it.downloadedTracks,
                        linkedTracks = it.linkedTracks,
                    )
                },
        )

    /** Ручная привязка Яндекс-альбома к локальному альбому. */
    @PostMapping("/albums/{albumId}/link")
    fun linkAlbum(
        @PathVariable albumId: Long,
        @RequestBody req: YandexMusicLinkAlbumRequest,
    ): ResponseEntity<Any> {
        val authorId = req.authorId
        val localAlbumId = req.localAlbumId
        if (albumId <= 0 || authorId == null || localAlbumId == null || localAlbumId <= 0) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Нужны authorId и localAlbumId")
        }
        return if (linkService.linkAlbum(authorId, albumId, localAlbumId)) {
            ok(mapOf("linked" to true))
        } else {
            error(HttpStatus.NOT_FOUND, "NOT_FOUND", "Альбом Яндекса или локальный альбом не найден")
        }
    }

    /** Ручная отвязка Яндекс-альбома (треки этого альбома также отвязываются). */
    @PostMapping("/albums/{albumId}/unlink")
    fun unlinkAlbum(
        @PathVariable albumId: Long,
        @RequestBody req: YandexMusicLinkAlbumRequest,
    ): ResponseEntity<Any> {
        val authorId = req.authorId ?: return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Нужен authorId")
        return if (linkService.unlinkAlbum(authorId, albumId)) {
            ok(mapOf("unlinked" to true))
        } else {
            error(HttpStatus.NOT_FOUND, "NOT_FOUND", "Альбом Яндекса не найден")
        }
    }

    /** Зарегистрированные треки Яндекс-альбома (для ручной привязки). */
    @GetMapping("/albums/{albumId}/tracks")
    fun albumTracks(
        @PathVariable albumId: Long,
        @RequestParam authorId: Long,
    ): Map<String, Any?> =
        mapOf(
            "tracks" to
                linkService.listAlbumTracks(authorId, albumId).map {
                    YandexMusicTrackLinkDto(
                        trackId = it.yandexTrackId,
                        title = it.title,
                        status = it.status,
                        localSongId = it.localSongId,
                        localSongName = it.localSongName,
                    )
                },
        )

    /** Ручная привязка Яндекс-трека к песне каталога. */
    @PostMapping("/tracks/{trackId}/link")
    fun linkTrack(
        @PathVariable trackId: Long,
        @RequestBody req: YandexMusicLinkTrackRequest,
    ): ResponseEntity<Any> {
        val localSongId = req.localSongId
        if (trackId <= 0 || localSongId == null || localSongId <= 0) {
            return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Нужны trackId и localSongId")
        }
        return if (linkService.linkTrack(trackId, localSongId)) {
            ok(mapOf("linked" to true))
        } else {
            error(HttpStatus.NOT_FOUND, "NOT_FOUND", "Трек Яндекса или локальная песня не найдена")
        }
    }

    /** Ручная отвязка Яндекс-трека. */
    @PostMapping("/tracks/{trackId}/unlink")
    fun unlinkTrack(
        @PathVariable trackId: Long,
    ): ResponseEntity<Any> =
        if (linkService.unlinkTrack(trackId)) {
            ok(mapOf("unlinked" to true))
        } else {
            error(HttpStatus.NOT_FOUND, "NOT_FOUND", "Трек Яндекса не найден")
        }

    /** Поиск локальных альбомов для ручной привязки. */
    @GetMapping("/local-albums")
    fun localAlbums(
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) authorId: Long?,
    ): Map<String, Any?> =
        mapOf(
            "albums" to
                linkService.searchLocalAlbums(q.orEmpty(), authorId).map {
                    YandexMusicLocalAlbumDto(
                        id = it.id,
                        name = it.name,
                        year = it.year,
                        authorId = it.authorId,
                        authorName = it.authorName,
                    )
                },
        )

    /** Песни локального альбома для ручной привязки трека. */
    @GetMapping("/local-albums/{localAlbumId}/songs")
    fun localAlbumSongs(
        @PathVariable localAlbumId: Long,
    ): Map<String, Any?> =
        mapOf(
            "songs" to
                linkService.listLocalAlbumSongs(localAlbumId).map {
                    YandexMusicLocalSongDto(id = it.id, name = it.name, trackNumber = it.trackNumber)
                },
        )

    // ------------------------------------------------------------------ helpers

    private fun downloadByAlbumId(
        albumId: Long,
        requestedAuthorId: Long?,
        addToCatalog: Boolean = false,
    ): ResponseEntity<Any> {
        val albumTracks =
            try {
                apiClient.fetchAlbumWithTracks(albumId)
            } catch (e: YandexMusicApiException) {
                val status = if (e.kind == YandexMusicErrorKind.NOT_FOUND) HttpStatus.NOT_FOUND else HttpStatus.SERVICE_UNAVAILABLE
                return error(status, if (status == HttpStatus.NOT_FOUND) "NOT_FOUND" else "UPSTREAM_UNAVAILABLE", e.message ?: "Metadata API недоступен")
            } catch (e: Exception) {
                return error(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_UNAVAILABLE", "Metadata API недоступен")
            }
        val album = albumTracks.album
        if (!album.metaType.equals("music", ignoreCase = true)) {
            return error(HttpStatus.BAD_REQUEST, "NOT_MUSIC_ALBUM", "Альбом не является музыкальным")
        }
        val musicCount = albumTracks.tracks.count { it.isMusic }
        if (musicCount == 0) {
            return ok(
                mapOf(
                    "albumId" to albumId,
                    "processId" to null,
                    "status" to "no_music_tracks",
                    "message" to "В альбоме нет музыкальных треков",
                ),
            )
        }
        val author =
            when {
                requestedAuthorId != null && requestedAuthorId > 0L ->
                    albumService.loadAuthorForDownload(requestedAuthorId)
                        ?: return error(HttpStatus.NOT_FOUND, "NOT_FOUND", "Автор не найден")
                else ->
                    album.artists
                        .firstOrNull()
                        ?.id
                        ?.takeIf { it > 0 }
                        ?.let { albumService.findAuthorByYmId(it.toString()) }
            }
        val authorId = author?.id ?: 0L
        val authorName = author?.author ?: album.artists.firstOrNull()?.name ?: ""
        return try {
            val result = albumService.enqueueManual(album, authorId, authorName, addToCatalog)
            if (result.processId == null) {
                if (result.status == "already_in_catalog") {
                    error(HttpStatus.CONFLICT, "ALREADY_IN_CATALOG", result.message)
                } else {
                    error(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_UNAVAILABLE", result.message.ifBlank { "Не удалось поставить задачу" })
                }
            } else {
                ok(
                    mapOf(
                        "albumId" to result.albumId,
                        "processId" to result.processId,
                        "status" to result.status,
                        "message" to result.message,
                    ),
                )
            }
        } catch (e: Exception) {
            error(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_UNAVAILABLE", "Не удалось поставить задачу: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun checkTokenForDownload(): Boolean? =
        if (tokenProvider.currentState().status == YandexMusicTokenStatus.OK) true else null

    private fun currentSettings(): YandexMusicSettingsDto =
        YandexMusicSettingsDto(
            autoDownload = KaraokeProperties.getBoolean("yandexMusicAutoDownload"),
            periodicCheck = KaraokeProperties.getBoolean("yandexMusicPeriodicCheck"),
            intervalMinutes = KaraokeProperties.getInt("yandexMusicPeriodicCheckIntervalMinutes"),
        )

    private fun tokenDto(
        status: YandexMusicTokenStatus,
        message: String,
        instruction: String,
    ): YandexMusicTokenDto = YandexMusicTokenDto(status.name, message, instruction)

    private fun settingsSaveFailed(): ResponseEntity<Any> =
        error(HttpStatus.SERVICE_UNAVAILABLE, "UPSTREAM_UNAVAILABLE", "Не удалось сохранить настройки")

    private fun ok(body: Any): ResponseEntity<Any> = ResponseEntity.ok(body)

    private fun error(
        status: HttpStatus,
        code: String,
        message: String,
    ): ResponseEntity<Any> = ResponseEntity.status(status).body(mapOf("error" to message, "code" to code))

    private fun countRows(sql: String): Int {
        val connection =
            com.svoemesto.karaokeapp.WORKING_DATABASE
                .getConnection() ?: return 0
        return try {
            connection.createStatement().use { st ->
                st.executeQuery(sql).use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun countActiveDownloads(): Int {
        val connection =
            com.svoemesto.karaokeapp.WORKING_DATABASE
                .getConnection() ?: return 0
        return try {
            connection
                .prepareStatement(
                    "SELECT count(*) FROM tbl_processes WHERE process_type = ? " +
                        "AND process_status IN ('CREATING','WAITING','WORKING') AND process_deleted_at IS NULL",
                ).use { ps ->
                    ps.setString(1, KaraokeProcessTypes.YANDEX_MUSIC_DOWNLOAD.name)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
                }
        } catch (_: Exception) {
            0
        }
    }

    companion object {
        /** Разобрать `ref` (id или ссылка `/album/<id>`) в id альбома. */
        fun parseAlbumIdRef(ref: String?): Long? {
            val text = ref?.trim().orEmpty()
            if (text.isEmpty()) return null
            text.toLongOrNull()?.let { return if (it > 0) it else null }
            val match = Regex("/album/(\\d+)").find(text) ?: Regex("album/(\\d+)").find(text) ?: return null
            return match.groupValues[1].toLongOrNull()?.takeIf { it > 0 }
        }
    }
}
