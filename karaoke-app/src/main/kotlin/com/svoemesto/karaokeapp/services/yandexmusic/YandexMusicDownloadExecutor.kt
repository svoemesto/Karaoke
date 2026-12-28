package com.svoemesto.karaokeapp.services.yandexmusic

import com.svoemesto.karaokeapp.AppLog
import com.svoemesto.karaokeapp.model.SseNotification
import com.svoemesto.karaokeapp.model.YandexMusicTrack
import com.svoemesto.karaokeapp.services.SNS

/**
 * Исполнение задачи `KaraokeProcessTypes.YANDEX_MUSIC_DOWNLOAD` (один альбом):
 * разбор параметров, обложка, последовательная загрузка музыкальных треков, прогресс,
 * SSE-событие завершения/ошибки.
 *
 * Сквозной прогресс 0–100 передаётся callback'ом (воркер пишет `process_percentage`).
 * Сбой одного трека не отменяет остальные; 401/фатальные ошибки завершают задачу
 * (`ERROR` в воркере) с понятной причиной.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicDownloadExecutor(
    private val albumService: YandexMusicAlbumService = YandexMusicRuntime.albumService,
    private val downloadService: YandexMusicDownloadService = YandexMusicRuntime.downloadService,
    private val apiClient: YandexMusicApiClient = YandexMusicRuntime.apiClient,
    private val pathResolver: YandexMusicCatalogPathResolver = YandexMusicRuntime.catalogPathResolver,
    private val catalogImportService: YandexMusicCatalogImportService = YandexMusicRuntime.catalogImportService,
) {
    /**
     * Точка входа шага очереди `["runFunctionWithArgs", "yandexMusicDownload", "albumId=…", "authorId=…"]`.
     *
     * @param processId id задачи-владельца (для track-level claim и SSE).
     * @param onDescription итоговое описание задачи (`downloaded/skipped/failed/total` + причина);
     *   вызывается даже при исключении, чтобы оператор видел причину и счётчики.
     * @param onProgress процент 0–100.
     * @return true — все музыкальные треки обработаны как `DOWNLOADED`/`SKIPPED` (`DONE`);
     *   false/исключение — есть `ERROR`-треки или фатальная ошибка (`ERROR`).
     */
    fun execute(
        params: Map<String, String>,
        processId: Long,
        onDescription: (String) -> Unit = {},
        onProgress: (Int) -> Unit = {},
    ): Boolean {
        val albumId = params["albumId"]?.toLongOrNull()
        val authorId = params["authorId"]?.toLongOrNull() ?: 0L
        if (albumId == null || albumId <= 0) {
            notifyDescription(onDescription, descriptionText(null, 0, 0, 0, 0, "некорректный albumId в параметрах задачи"))
            return false
        }
        var authorName = ""
        var albumTitle = ""
        var downloaded = 0
        var skipped = 0
        var failed = 0
        var total = 0
        var processed = 0
        var firstError: String? = null
        try {
            authorName = albumService.loadAuthorForDownload(authorId)?.author ?: ""
            val albumTracks = apiClient.fetchAlbumWithTracks(albumId)
            albumTitle = albumTracks.album.title
            val musicTracks = albumTracks.tracks.filter { it.isMusic }
            total = musicTracks.size
            if (!albumTracks.album.metaType.equals("music", ignoreCase = true) || musicTracks.isEmpty()) {
                val message =
                    if (!albumTracks.album.metaType.equals("music", ignoreCase = true)) {
                        "Альбом не является музыкальным"
                    } else {
                        "В альбоме нет музыкальных треков"
                    }
                AppLog.warn(
                    category = YandexMusicAlbumService.CATEGORY,
                    code = "YM-EXEC-001",
                    event = "yandex_music.exec.no_music_tracks",
                    fields = mapOf("albumId" to albumId),
                )
                notifyDescription(onDescription, descriptionText(albumId, downloaded, skipped, failed, total, message))
                sendSse(albumId, albumTitle, authorId, authorName, "ERROR", downloaded, skipped, failed, total, message)
                return false
            }
            val linkedLocalAlbumId = albumService.linkedLocalAlbumId(albumId)
            if (linkedLocalAlbumId != null) {
                val message = "Пропущено: альбом уже есть в базе (локальный альбом #$linkedLocalAlbumId)"
                notifyDescription(onDescription, descriptionText(albumId, downloaded, skipped, failed, total, message))
                sendSse(albumId, albumTitle, authorId, authorName, "DONE", downloaded, skipped, failed, total, message)
                return true
            }
            val target = pathResolver.targetForAlbum(authorId)
            val coverAuthor = downloadService.resolveAuthor(albumTracks.album, musicTracks.first(), authorName)
            val albumDirRelative =
                if (target.includeAuthorDir) {
                    YandexMusicNaming.albumDir(coverAuthor, albumTracks.album.year, albumTracks.album.title, albumTracks.album.type)
                } else {
                    YandexMusicNaming.albumDirOnly(albumTracks.album.year, albumTracks.album.title, albumTracks.album.type)
                }
            val albumDir = target.root.resolve(albumDirRelative).normalize()
            if (pathResolver.isCatalogAlbumFolder(albumDir, authorId)) {
                val message = "Целевая папка альбома уже используется каталогом, но альбом не привязан: $albumDir"
                notifyDescription(onDescription, descriptionText(albumId, downloaded, skipped, failed, total, message))
                sendSse(albumId, albumTitle, authorId, authorName, "ERROR", downloaded, skipped, failed, total, message)
                return false
            }
            try {
                downloadService.ensureCover(albumTracks.album, coverAuthor, target)
            } catch (e: Exception) {
                // Обложка не должна отменять аудио; событие завершения всё равно уйдёт ниже.
                AppLog.warn(
                    category = YandexMusicAlbumService.CATEGORY,
                    code = "YM-EXEC-002",
                    event = "yandex_music.exec.cover_failed",
                    fields = mapOf("albumId" to albumId),
                    error = e,
                )
            }
            onProgress(0)
            for (track in musicTracks) {
                try {
                    val outcome = downloadService.downloadTrack(processId, authorId, authorName, albumTracks, track, target)
                    when (outcome.status) {
                        YandexMusicTrack.DOWNLOADED -> downloaded++
                        YandexMusicTrack.SKIPPED -> skipped++
                        else -> {
                            failed++
                            if (firstError == null) firstError = outcome.reason ?: "ошибка обработки трека ${track.id}"
                        }
                    }
                } catch (e: YandexMusicApiException) {
                    if (e.kind == YandexMusicErrorKind.AUTH_REQUIRED) {
                        failed++
                        if (firstError == null) firstError = errorText(e)
                        throw e
                    }
                    failed++
                    if (firstError == null) firstError = trackErrorText(track.id, e)
                } catch (e: Exception) {
                    // Сбой одного трека не отменяет остальные, но итог задачи будет ERROR.
                    failed++
                    if (firstError == null) firstError = trackErrorText(track.id, e)
                }
                processed++
                onProgress(if (total == 0) 100 else processed * 100 / total)
            }
            var addMessage = ""
            var addFailed = false
            if (params["addToCatalog"] == "true" && failed == 0) {
                try {
                    val addResult = catalogImportService.addAlbumToCatalog(albumId, authorId)
                    when (addResult.status) {
                        "added", "already_in_catalog" -> addMessage = addResult.message
                        else -> {
                            addFailed = true
                            if (firstError == null) {
                                firstError = "не удалось добавить альбом в базу: ${addResult.message}"
                            }
                        }
                    }
                } catch (e: Exception) {
                    addFailed = true
                    if (firstError == null) {
                        firstError = "не удалось добавить альбом в базу: ${errorText(e)}"
                    }
                }
            }
            val message = firstError ?: addMessage
            val status = if (failed == 0 && !addFailed) "DONE" else "ERROR"
            notifyDescription(onDescription, descriptionText(albumId, downloaded, skipped, failed, total, message))
            sendSse(albumId, albumTitle, authorId, authorName, status, downloaded, skipped, failed, total, message)
            return failed == 0
        } catch (e: Exception) {
            val message = errorText(e).ifBlank { firstError ?: e.javaClass.simpleName }
            notifyDescription(onDescription, descriptionText(albumId, downloaded, skipped, failed, total, message))
            sendSse(albumId, albumTitle, authorId, authorName, "ERROR", downloaded, skipped, failed, total, message)
            throw e
        }
    }

    private fun descriptionText(
        albumId: Long?,
        downloaded: Int,
        skipped: Int,
        failed: Int,
        total: Int,
        message: String,
    ): String {
        val head =
            "Скачивание альбома ${albumId ?: "?"}: " +
                "downloaded=$downloaded, skipped=$skipped, failed=$failed, total=$total"
        return if (message.isBlank()) head else "$head; причина: ${message.take(500)}"
    }

    private fun notifyDescription(
        onDescription: (String) -> Unit,
        text: String,
    ) {
        runCatching { onDescription(text) }.onFailure { e ->
            AppLog.warn(
                category = YandexMusicAlbumService.CATEGORY,
                code = "YM-EXEC-003",
                event = "yandex_music.exec.description_failed",
                error = e,
            )
        }
    }

    private fun errorText(e: Exception): String =
        if (e is YandexMusicApiException && e.kind == YandexMusicErrorKind.AUTH_REQUIRED) {
            "требуется переавторизация"
        } else {
            e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        }

    private fun trackErrorText(
        trackId: Long,
        e: Exception,
    ): String = "трек $trackId: ${e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName}"

    private fun sendSse(
        albumId: Long,
        albumTitle: String,
        authorId: Long,
        authorName: String,
        status: String,
        downloaded: Int,
        skipped: Int,
        failed: Int,
        total: Int,
        message: String,
    ) {
        runCatching {
            SNS.send(
                SseNotification.yandexMusicAlbum(
                    albumId = albumId,
                    authorId = authorId,
                    authorName = authorName,
                    albumTitle = albumTitle,
                    status = status,
                    downloaded = downloaded,
                    skipped = skipped,
                    failed = failed,
                    total = total,
                    message = message,
                ),
            )
        }
    }
}

/**
 * Общие ленивые синглтоны подсистемы Яндекс.Музыки (чтобы не пересоздавать HTTP-клиент на
 * каждый вызов из воркера/контроллера/планировщика).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
object YandexMusicRuntime {
    val tokenProvider: YandexMusicTokenProvider by lazy { YandexMusicTokenProvider() }
    val apiClient: YandexMusicApiClient by lazy { YandexMusicApiClient() }
    val catalogLinkService: YandexMusicCatalogLinkService by lazy { YandexMusicCatalogLinkService() }
    val catalogPathResolver: YandexMusicCatalogPathResolver by lazy { YandexMusicCatalogPathResolver() }
    val albumService: YandexMusicAlbumService by lazy {
        YandexMusicAlbumService(
            apiClient = apiClient,
            tokenProvider = tokenProvider,
            catalogLinkService = catalogLinkService,
        )
    }
    val downloadService: YandexMusicDownloadService by lazy {
        YandexMusicDownloadService(apiClient = apiClient, tokenProvider = tokenProvider)
    }
    val catalogImportService: YandexMusicCatalogImportService by lazy {
        YandexMusicCatalogImportService(
            linkService = catalogLinkService,
            downloadService = downloadService,
        )
    }
    val downloadExecutor: YandexMusicDownloadExecutor by lazy {
        YandexMusicDownloadExecutor(
            albumService = albumService,
            downloadService = downloadService,
            apiClient = apiClient,
            pathResolver = catalogPathResolver,
            catalogImportService = catalogImportService,
        )
    }
}

/**
 * Вызов executor'а из очереди (используется веткой воркера и `runFunctionWithArgs`).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
fun executeYandexMusicDownload(
    params: Map<String, String>,
    processId: Long,
    onDescription: (String) -> Unit = {},
    onProgress: (Int) -> Unit = {},
): Boolean = YandexMusicRuntime.downloadExecutor.execute(params, processId, onDescription, onProgress)
