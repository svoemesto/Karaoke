package com.svoemesto.karaokeapp.services.yandexmusic

import com.svoemesto.karaokeapp.AppLog
import com.svoemesto.karaokeapp.WORKING_DATABASE
import com.svoemesto.karaokeapp.model.YandexMusicTrack
import com.svoemesto.karaokeapp.runCommand
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.charset.StandardCharsets
import java.sql.Connection
import java.sql.Timestamp
import java.util.UUID

/**
 * Решение по claim трека (FR-013, track-level single-flight).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
enum class TrackClaimDecision {
    /** Новая запись/строка отсутствует — ставим claim и качаем. */
    PROCEED,

    /** Перезахват (SKIPPED/ERROR/DOWNLOADED без файла/claim умершего или свой после рестарта). */
    PROCEED_RECLAIM,

    /** Уже скачан и файл есть — skip (глобальный дедуп по track.id). */
    SKIP_DOWNLOADED,

    /** Активный claim чужого процесса — skip без дубля. */
    SKIP_ACTIVE_FOREIGN,
}

/**
 * Итог обработки одного трека.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicTrackOutcome(
    val trackId: Long,
    val status: String,
    val reason: String? = null,
    val filePath: String? = null,
)

/**
 * Загрузка треков Яндекс.Музыки в максимальном качестве (lossless, при его отсутствии —
 * полный mp3 с конвертацией в FLAC; FR-013…FR-021/FR-025).
 *
 * Конвейер трека: claim(DOWNLOADING, process_id) → `get-file-info` (проверка фактических
 * `quality`/`codec`) → скачивание `urls[]` → AES-128-CTR (encraw) → проверка контейнера +
 * `ffprobe` → конвертация в нативный FLAC (как при импорте из папки) → атомарный перенос
 * из `.tmp` под итоговое имя схемы коллекции → фиксация
 * `DOWNLOADED`/`SKIPPED`/`ERROR` со снятием claim. Сетевые вызовы — вне транзакций.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicDownloadService(
    private val apiClient: YandexMusicApiClient = YandexMusicApiClient(),
    private val tokenProvider: YandexMusicTokenProvider = YandexMusicTokenProvider(),
    private val database: com.svoemesto.karaokeapp.KaraokeConnection = WORKING_DATABASE,
    private val legacyRootPath: Path = Paths.get(YandexMusicConfig.ROOT_FOLDER),
    private val ffprobeCheck: (Path, String) -> Boolean = { path, codec -> defaultFfprobeCheck(path, codec) },
    private val convertToFlac: (Path, Path) -> Unit = { source, target -> defaultConvertToFlac(source, target) },
    private val sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) },
) {
    /**
     * Чистое правило claim (тестируемо без БД).
     *
     * @param existing текущая строка реестра.
     * @param fileExists существует ли итоговый файл по `existing.filePath`.
     * @param currentProcessId id текущей задачи-владельца.
     * @param ownerActive активен ли процесс `existing.processId` (CREATING/WAITING/WORKING).
     */
    fun decideClaim(
        existing: YandexMusicTrack?,
        fileExists: Boolean,
        currentProcessId: Long,
        ownerActive: Boolean,
    ): TrackClaimDecision {
        if (existing == null) return TrackClaimDecision.PROCEED
        return when (existing.status) {
            YandexMusicTrack.DOWNLOADED ->
                if (fileExists && existing.filePath.isNotBlank()) {
                    TrackClaimDecision.SKIP_DOWNLOADED
                } else {
                    TrackClaimDecision.PROCEED_RECLAIM
                }
            YandexMusicTrack.DOWNLOADING -> {
                if (existing.processId == currentProcessId && currentProcessId > 0) {
                    // Тот же процесс продолжает после рестарта: claim свой — перезахват/продолжение.
                    TrackClaimDecision.PROCEED_RECLAIM
                } else if (ownerActive) {
                    TrackClaimDecision.SKIP_ACTIVE_FOREIGN
                } else {
                    TrackClaimDecision.PROCEED_RECLAIM
                }
            }
            YandexMusicTrack.SKIPPED, YandexMusicTrack.ERROR -> TrackClaimDecision.PROCEED_RECLAIM
            else -> TrackClaimDecision.PROCEED
        }
    }

    /**
     * Атомарный claim трека: короткая транзакция под `pg_advisory_xact_lock` по `track_id`.
     *
     * @return решение и (при PROCEED/PROCEED_RECLAIM) зафиксированный claim.
     */
    fun claimTrack(
        track: YandexMusicTrackInfo,
        albumId: Long,
        authorId: Long,
        processId: Long,
    ): TrackClaimDecision {
        val connection =
            database.getConnection()
                ?: throw YandexMusicApiException(YandexMusicErrorKind.UNAVAILABLE, "Нет соединения с БД для claim трека")
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            lockTrack(connection, track.id)
            val existing = readTrackRow(connection, track.id)
            val existingPath = resolveRegistryPath(existing?.filePath)
            val fileExists = existingPath != null && Files.isRegularFile(existingPath)
            val ownerActive = existing?.processId?.takeIf { it > 0 }?.let { isProcessActive(connection, it) } ?: false
            val decision = decideClaim(existing, fileExists, processId, ownerActive)
            if (decision == TrackClaimDecision.PROCEED || decision == TrackClaimDecision.PROCEED_RECLAIM) {
                upsertClaim(connection, track, albumId, authorId, processId)
            }
            connection.commit()
            return decision
        } catch (e: Exception) {
            runCatching { connection.rollback() }
            throw e
        } finally {
            runCatching { connection.autoCommit = previousAutoCommit }
        }
    }

    /**
     * Скачать один музыкальный трек (внутри задачи-альбома).
     *
     * @throws YandexMusicApiException AUTH_REQUIRED (задача должна остановиться) и
     *   RETRYABLE при фатальных сбоях; NO_LOSSLESS/UNAVAILABLE дают SKIPPED, а не исключение.
     */
    fun downloadTrack(
        processId: Long,
        authorId: Long,
        authorName: String,
        album: YandexMusicAlbumTracks,
        track: YandexMusicTrackInfo,
        target: YandexMusicDownloadTarget,
    ): YandexMusicTrackOutcome {
        if (!track.isMusic) {
            return YandexMusicTrackOutcome(track.id, YandexMusicTrack.SKIPPED, "не музыкальный трек")
        }
        val decision = claimTrack(track, album.album.id, authorId, processId)
        when (decision) {
            TrackClaimDecision.SKIP_DOWNLOADED -> {
                resolveAudioPath(registryFilePath(track.id))?.let { ensureLyricsSidecar(track.id, it) }
                return YandexMusicTrackOutcome(track.id, YandexMusicTrack.SKIPPED, "уже скачан (глобальный дедуп по track.id)")
            }
            TrackClaimDecision.SKIP_ACTIVE_FOREIGN ->
                return YandexMusicTrackOutcome(track.id, YandexMusicTrack.SKIPPED, "уже загружается другим процессом")
            else -> {
            }
        }
        if (track.available == false) {
            return finishAndReturn(track.id, processId, YandexMusicTrack.SKIPPED, "трек недоступен")
        }
        val token =
            tokenProvider.tokenForRequest()
                ?: run {
                    tokenProvider.markUnauthorized()
                    finishAndReturn(
                        track.id,
                        processId,
                        YandexMusicTrack.ERROR,
                        "требуется переавторизация (нет/невалиден токен)",
                    )
                    throw YandexMusicApiException(YandexMusicErrorKind.AUTH_REQUIRED, "Нет валидного токена для скачивания")
                }

        try {
            var info: YandexMusicFileInfo? = null
            var media: ByteArray? = null
            var linkAttempt = 0
            var lastDownloadError: YandexMusicApiException? = null
            while (media == null) {
                val currentInfo =
                    info ?: apiClient.getFileInfo(token, track.id).also {
                        // Проверяем фактическое качество/кодек ещё раз (клиент уже бросает NO_LOSSLESS).
                        if (!YandexMusicConfig.isAcceptedDownload(it.quality, it.codec)) {
                            throw YandexMusicApiException(
                                YandexMusicErrorKind.NO_LOSSLESS,
                                "Трек ${track.id}: нет пригодного полного аудиоформата (quality=${it.quality}, codec=${it.codec})",
                            )
                        }
                        info = it
                    }
                for (url in currentInfo.urls) {
                    try {
                        media = apiClient.downloadBytes(url)
                        break
                    } catch (e: YandexMusicApiException) {
                        if (
                            e.kind == YandexMusicErrorKind.EXPIRED_LINK ||
                            e.kind == YandexMusicErrorKind.RETRYABLE ||
                            e.kind == YandexMusicErrorKind.UNAVAILABLE
                        ) {
                            lastDownloadError = e
                            continue // другое зеркало
                        }
                        throw e
                    }
                }
                if (media == null) {
                    if (linkAttempt < 1) {
                        linkAttempt++
                        info = null // повторный get-file-info, затем снова перебор зеркал
                        continue
                    }
                    throw lastDownloadError
                        ?: YandexMusicApiException(
                            YandexMusicErrorKind.RETRYABLE,
                            "Не удалось скачать трек ${track.id} ни с одного зеркала",
                        )
                }
            }
            val fileInfo = info!!
            val plain =
                if (fileInfo.transport == YandexMusicConfig.TRANSPORT_ENCRAW && !fileInfo.key.isNullOrBlank()) {
                    YandexMusicCrypto.decryptAes128Ctr(media, fileInfo.key)
                } else {
                    media
                }
            if (!YandexMusicCrypto.isSupportedContainer(fileInfo.codec, plain)) {
                return finishAndReturn(track.id, processId, YandexMusicTrack.ERROR, "файл не соответствует кодеку ${fileInfo.codec}")
            }

            val naming = namingInput(album, track, authorName)
            val albumDir =
                targetAlbumDir(naming, target)
                    ?: return finishAndReturn(track.id, processId, YandexMusicTrack.ERROR, "недопустимый каталог альбома")
            Files.createDirectories(albumDir)
            val tmpFile = albumDir.resolve(".${track.id}.${UUID.randomUUID()}.part")
            val flacTmpFile = albumDir.resolve(".${track.id}.${UUID.randomUUID()}.flac")
            try {
                Files.write(tmpFile, plain)
                if (!ffprobeCheck(tmpFile, fileInfo.codec)) {
                    return finishAndReturn(track.id, processId, YandexMusicTrack.ERROR, "ffprobe не подтвердил воспроизводимый аудиофайл")
                }
                val readyFile: Path
                if (needsFlacConversion(fileInfo.codec)) {
                    try {
                        convertToFlac(tmpFile, flacTmpFile)
                    } catch (e: Exception) {
                        AppLog.warn(
                            category = YandexMusicAlbumService.CATEGORY,
                            code = "YM-TRACK-002",
                            event = "yandex_music.track.convert_failed",
                            fields = mapOf("trackId" to track.id),
                            error = e,
                        )
                        return finishAndReturn(
                            track.id,
                            processId,
                            YandexMusicTrack.ERROR,
                            "не удалось сконвертировать в FLAC: ${e.message ?: e.javaClass.simpleName}",
                        )
                    }
                    if (!Files.isRegularFile(flacTmpFile) ||
                        Files.size(flacTmpFile) <= 0L ||
                        !isNativeFlacFile(flacTmpFile) ||
                        !ffprobeCheck(flacTmpFile, YandexMusicConfig.FINAL_AUDIO_CODEC)
                    ) {
                        return finishAndReturn(track.id, processId, YandexMusicTrack.ERROR, "ffprobe не подтвердил FLAC после конвертации")
                    }
                    runCatching { Files.deleteIfExists(tmpFile) }
                    readyFile = flacTmpFile
                } else {
                    readyFile = tmpFile
                }
                val moved = moveIntoPlace(readyFile, naming, track.id, target)
                if (moved == null) {
                    return finishAndReturn(
                        track.id,
                        processId,
                        YandexMusicTrack.ERROR,
                        "не удалось разместить файл: недопустимый путь или имя занято чужим файлом",
                    )
                }
                val size = Files.size(moved.path)
                val recorded =
                    finishTrack(
                        track.id,
                        processId,
                        YandexMusicTrack.DOWNLOADED,
                        null,
                        moved.path.toString(),
                        YandexMusicConfig.FINAL_AUDIO_CODEC,
                        size,
                    )
                if (!recorded) {
                    val reason = "не удалось зафиксировать DOWNLOADED в реестре"
                    removeUnrecordedTarget(moved.path)
                    finishTrack(track.id, processId, YandexMusicTrack.ERROR, reason)
                    return YandexMusicTrackOutcome(track.id, YandexMusicTrack.ERROR, reason, null)
                }
                ensureLyricsSidecar(track.id, moved.path, token)
                return YandexMusicTrackOutcome(track.id, YandexMusicTrack.DOWNLOADED, null, moved.rel)
            } finally {
                runCatching { Files.deleteIfExists(tmpFile) }
                runCatching { Files.deleteIfExists(flacTmpFile) }
            }
        } catch (e: YandexMusicApiException) {
            when (e.kind) {
                YandexMusicErrorKind.AUTH_REQUIRED -> {
                    tokenProvider.markUnauthorized()
                    finishAndReturn(track.id, processId, YandexMusicTrack.ERROR, "требуется переавторизация")
                    throw e
                }
                YandexMusicErrorKind.NO_LOSSLESS, YandexMusicErrorKind.UNAVAILABLE ->
                    return finishAndReturn(track.id, processId, YandexMusicTrack.SKIPPED, e.message ?: e.kind.name)
                else ->
                    return finishAndReturn(track.id, processId, YandexMusicTrack.ERROR, e.message ?: e.kind.name)
            }
        } catch (e: Exception) {
            AppLog.error(
                category = YandexMusicAlbumService.CATEGORY,
                code = "YM-TRACK-001",
                event = "yandex_music.track.failed",
                fields = mapOf("trackId" to track.id),
                error = e,
            )
            return finishAndReturn(track.id, processId, YandexMusicTrack.ERROR, e.message ?: e.javaClass.simpleName)
        }
    }

    /**
     * Сохранить обложку `cover.jpg` в папку альбома (идемпотентно; ошибка — предупреждение,
     * не отмена аудио).
     */
    fun ensureCover(
        album: YandexMusicAlbum,
        authorName: String,
        target: YandexMusicDownloadTarget,
    ): Boolean {
        try {
            val coverUri = album.coverUri?.takeIf { it.isNotBlank() } ?: return false
            val relativeDir =
                if (target.includeAuthorDir) {
                    YandexMusicNaming.albumDir(authorName, album.year, album.title, album.type)
                } else {
                    YandexMusicNaming.albumDirOnly(album.year, album.title, album.type)
                }
            val root = target.root.normalize()
            val dir = root.resolve(relativeDir).normalize()
            if (!dir.startsWith(root)) return false
            val coverTarget = dir.resolve(YandexMusicConfig.COVER_FILE_NAME)
            if (Files.isRegularFile(coverTarget)) return true
            val bytes = apiClient.downloadBytes(coverUrl(coverUri))
            if (bytes.isEmpty()) return false
            Files.createDirectories(dir)
            val tmp = dir.resolve(".cover-${album.id}-${UUID.randomUUID()}.part")
            try {
                Files.write(tmp, bytes)
                Files.move(tmp, coverTarget, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                runCatching { Files.deleteIfExists(tmp) }
            }
            return true
        } catch (e: Exception) {
            AppLog.warn(
                category = YandexMusicAlbumService.CATEGORY,
                code = "YM-COVER-001",
                event = "yandex_music.cover.failed",
                fields = mapOf("albumId" to album.id),
                error = e,
            )
            return false
        }
    }

    /** Построить URL обложки из `coverUri` (`%%` → размер, префикс `https://`). */
    fun coverUrl(coverUri: String): String {
        val withSize = coverUri.replace("%%", YandexMusicConfig.COVER_SIZE)
        return when {
            withSize.startsWith("//") -> "https:$withSize"
            withSize.startsWith("http://") || withSize.startsWith("https://") -> withSize
            else -> "https://$withSize"
        }
    }

    /**
     * Гарантировать наличие файла текста `<аудио>.songtext` рядом с аудиофайлом.
     *
     * Если файл уже есть и не пуст — ничего не делает. Текст берётся из API
     * Яндекс.Музыки по `trackId`; отсутствие текста или сбой не считаются ошибкой
     * загрузки трека.
     *
     * @return `true` если файл текста существует после вызова.
     */
    fun ensureLyricsSidecar(
        trackId: Long,
        audioPath: Path,
        token: String? = null,
    ): Boolean {
        if (!Files.isRegularFile(audioPath)) return false
        val sidecar = songtextPathFor(audioPath)
        if (Files.isRegularFile(sidecar) && Files.size(sidecar) > 0L) return true
        val currentToken = token ?: tokenProvider.tokenForRequest() ?: return false
        val lyrics =
            try {
                apiClient.fetchTrackLyrics(currentToken, trackId)
            } catch (e: YandexMusicApiException) {
                if (e.kind == YandexMusicErrorKind.AUTH_REQUIRED) tokenProvider.markUnauthorized()
                AppLog.warn(
                    category = YandexMusicAlbumService.CATEGORY,
                    code = "YM-LYRICS-001",
                    event = "yandex_music.lyrics.failed",
                    fields = mapOf("trackId" to trackId),
                    error = e,
                )
                null
            } catch (e: Exception) {
                AppLog.warn(
                    category = YandexMusicAlbumService.CATEGORY,
                    code = "YM-LYRICS-001",
                    event = "yandex_music.lyrics.failed",
                    fields = mapOf("trackId" to trackId),
                    error = e,
                )
                null
            }
        if (lyrics.isNullOrBlank()) return false
        return try {
            Files.writeString(sidecar, lyrics, StandardCharsets.UTF_8)
            true
        } catch (e: Exception) {
            AppLog.warn(
                category = YandexMusicAlbumService.CATEGORY,
                code = "YM-LYRICS-002",
                event = "yandex_music.lyrics.write_failed",
                fields = mapOf("trackId" to trackId),
                error = e,
            )
            false
        }
    }

    /** Абсолютный путь аудиофайла по значению `file_path` реестра (или `null`). */
    fun resolveAudioPath(stored: String?): Path? = resolveRegistryPath(stored)

    private fun namingInput(
        album: YandexMusicAlbumTracks,
        track: YandexMusicTrackInfo,
        authorName: String,
    ): YandexMusicNamingInput =
        YandexMusicNamingInput(
            author = resolveAuthor(album.album, track, authorName),
            albumTitle = album.album.title,
            year = track.albumYear.takeIf { it > 0 } ?: album.album.year,
            trackNumber = track.trackNumber,
            trackTitle = track.title,
            version = track.version,
            extension = YandexMusicConfig.FINAL_AUDIO_CODEC,
            releaseType = album.album.type,
        )

    /**
     * Единое правило автора для имён файлов и каталога обложки (`contracts/file-layout.md` §2):
     * автор, для которого запрошена загрузка (наблюдаемый/выбранный автор), независимо от
     * порядка исполнителей в альбоме; при пустом имени — `track.artists[0]` → `album.artists[0]`.
     *
     * @see knowledge/product/features/yandex-music-downloader.md
     */
    fun resolveAuthor(
        album: YandexMusicAlbum,
        track: YandexMusicTrackInfo?,
        authorName: String,
    ): String =
        authorName.takeIf { it.isNotBlank() }
            ?: track
                ?.artists
                ?.firstOrNull()
                ?.name
                ?.takeIf { it.isNotBlank() }
            ?: album.artists
                .firstOrNull()
                ?.name
                ?.takeIf { it.isNotBlank() }
            ?: authorName

    /**
     * Относительный путь с разрешением коллизий: если базовое имя уже занято чужим файлом
     * (не этим track.id по реестру) — детерминированный суффикс ` [track <id>]` без
     * перезаписи чужого. Файл, записанный в реестре за этим же track.id, переиспользуется.
     *
     * @see knowledge/product/features/yandex-music-downloader.md
     */
    fun resolveRelativePath(
        input: YandexMusicNamingInput,
        trackId: Long,
        target: YandexMusicDownloadTarget,
    ): String {
        val base = YandexMusicNaming.relativePath(input, includeAuthorDir = target.includeAuthorDir)
        val root = target.root.normalize()
        val baseTarget = root.resolve(base).normalize()
        if (!baseTarget.startsWith(root)) return YandexMusicNaming.relativePath(input, trackId, target.includeAuthorDir)
        if (!Files.exists(baseTarget)) return base
        if (registryAbsolutePath(trackId) == baseTarget) return base
        return YandexMusicNaming.relativePath(input, trackId, target.includeAuthorDir)
    }

    private data class MoveResult(
        val rel: String,
        val path: Path,
    )

    /**
     * Перенести готовый `.part` под итоговое имя. Чужой файл не перезаписывается:
     * для нового имени используется атомарная публикация без замены (hard link +
     * удаление `.part`; JDK `ATOMIC_MOVE` на Linux молча заменяет существующий target),
     * при гонке за имя — детерминированный суффикс ` [track <id>]`. Замена допустима
     * только для файла, который реестр уже закрепил за этим же track.id.
     */
    private fun moveIntoPlace(
        tmpFile: Path,
        input: YandexMusicNamingInput,
        trackId: Long,
        target: YandexMusicDownloadTarget,
    ): MoveResult? {
        val rel = resolveRelativePath(input, trackId, target)
        val root = target.root.normalize()
        val targetPath = root.resolve(rel).normalize()
        if (!targetPath.startsWith(root)) return null
        Files.createDirectories(targetPath.parent)
        val own = registryAbsolutePath(trackId) == targetPath && Files.exists(targetPath)
        try {
            publish(tmpFile, targetPath, replace = own)
            return MoveResult(rel, targetPath)
        } catch (_: FileAlreadyExistsException) {
            // Гонка двух разных треков за одно имя: детерминированно уходим на суффикс.
        }
        val suffixRel = YandexMusicNaming.relativePath(input, trackId, target.includeAuthorDir)
        val suffixTarget = root.resolve(suffixRel).normalize()
        if (!suffixTarget.startsWith(root)) return null
        Files.createDirectories(suffixTarget.parent)
        val suffixOwn = registryAbsolutePath(trackId) == suffixTarget && Files.exists(suffixTarget)
        return try {
            publish(tmpFile, suffixTarget, replace = suffixOwn)
            MoveResult(suffixRel, suffixTarget)
        } catch (_: FileAlreadyExistsException) {
            null
        }
    }

    private fun targetAlbumDir(
        input: YandexMusicNamingInput,
        target: YandexMusicDownloadTarget,
    ): Path? {
        val root = target.root.normalize()
        val rel = YandexMusicNaming.relativeAlbumDir(input, target.includeAuthorDir)
        val dir = root.resolve(rel).normalize()
        return dir.takeIf { it.startsWith(root) }
    }

    /**
     * Абсолютный путь файла по значению `file_path` реестра.
     *
     * Новые записи хранят абсолютный путь; старые относительные (спека 800) разрешаются
     * от прежнего корня `/sm-karaoke/work/yandex-music`.
     */
    private fun resolveRegistryPath(stored: String?): Path? {
        if (stored.isNullOrBlank()) return null
        return try {
            val path = Paths.get(stored)
            (if (path.isAbsolute) path else legacyRootPath.resolve(path)).normalize()
        } catch (_: Exception) {
            null
        }
    }

    private fun registryAbsolutePath(trackId: Long): Path? = resolveRegistryPath(registryFilePath(trackId))

    private fun publish(
        source: Path,
        target: Path,
        replace: Boolean,
    ) {
        if (replace) {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return
        }
        // createLink атомарно создаёт target и не заменяет существующий файл.
        Files.createLink(target, source)
        runCatching { Files.deleteIfExists(source) }
    }

    private fun removeUnrecordedTarget(target: Path) {
        try {
            Files.deleteIfExists(target)
        } catch (e: Exception) {
            AppLog.warn(
                category = YandexMusicAlbumService.CATEGORY,
                code = "YM-REGISTRY-002",
                event = "yandex_music.registry.cleanup_target_failed",
                fields = mapOf("target" to target.fileName?.toString().orEmpty()),
                error = e,
            )
        }
    }

    private fun registryFilePath(trackId: Long): String? {
        val connection = database.getConnection() ?: return null
        return try {
            connection
                .prepareStatement("SELECT file_path FROM ${YandexMusicTrack.TABLE_NAME} WHERE track_id = ? LIMIT 1")
                .use { ps ->
                    ps.setLong(1, trackId)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getString("file_path") else null }
                }
        } catch (e: Exception) {
            AppLog.warn(
                category = YandexMusicAlbumService.CATEGORY,
                code = "YM-REGISTRY-003",
                event = "yandex_music.registry.file_path_read_failed",
                fields = mapOf("trackId" to trackId),
                error = e,
            )
            null
        }
    }

    // ------------------------------------------------------------------ DB helpers

    private fun finishAndReturn(
        trackId: Long,
        processId: Long,
        status: String,
        reason: String?,
    ): YandexMusicTrackOutcome {
        val recorded = finishTrack(trackId, processId, status, reason)
        if (recorded) return YandexMusicTrackOutcome(trackId, status, reason, null)
        val failReason =
            if (status == YandexMusicTrack.ERROR) {
                listOfNotNull(reason, "не удалось записать статус ERROR в реестр").joinToString("; ")
            } else {
                "не удалось зафиксировать статус $status в реестре" + (reason?.let { ": $it" } ?: "")
            }
        if (status != YandexMusicTrack.ERROR) {
            // Попытка снять claim и не оставить трек в DOWNLOADING.
            finishTrack(trackId, processId, YandexMusicTrack.ERROR, failReason)
        }
        return YandexMusicTrackOutcome(trackId, YandexMusicTrack.ERROR, failReason, null)
    }

    private fun finishTrack(
        trackId: Long,
        processId: Long,
        status: String,
        reason: String?,
        filePath: String? = null,
        codec: String? = null,
        fileSize: Long = 0,
    ): Boolean {
        val connection =
            database.getConnection()
                ?: run {
                    AppLog.error(
                        category = YandexMusicAlbumService.CATEGORY,
                        code = "YM-REGISTRY-001",
                        event = "yandex_music.registry.finish_failed",
                        fields = mapOf("trackId" to trackId, "status" to status),
                    )
                    return false
                }
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            lockTrack(connection, trackId)
            val sql =
                "UPDATE ${YandexMusicTrack.TABLE_NAME} SET status = ?, reason = ?, " +
                    "file_path = COALESCE(?, file_path), codec = COALESCE(?, codec), file_size = ?, " +
                    "downloaded_at = CASE WHEN ? = 'DOWNLOADED' THEN now() ELSE downloaded_at END, " +
                    "updated_at = now(), process_id = 0, claimed_at = NULL " +
                    "WHERE track_id = ? AND process_id = ?"
            val updated =
                connection.prepareStatement(sql).use { ps ->
                    ps.setString(1, status)
                    if (reason != null) ps.setString(2, reason) else ps.setNull(2, java.sql.Types.VARCHAR)
                    if (filePath != null) ps.setString(3, filePath) else ps.setNull(3, java.sql.Types.VARCHAR)
                    if (codec != null) ps.setString(4, codec) else ps.setNull(4, java.sql.Types.VARCHAR)
                    ps.setLong(5, fileSize)
                    ps.setString(6, status)
                    ps.setLong(7, trackId)
                    ps.setLong(8, processId)
                    ps.executeUpdate()
                }
            if (updated != 1) {
                connection.rollback()
                AppLog.error(
                    category = YandexMusicAlbumService.CATEGORY,
                    code = "YM-REGISTRY-004",
                    event = "yandex_music.registry.finish_failed",
                    fields = mapOf("trackId" to trackId, "status" to status, "updated" to updated),
                )
                return false
            }
            connection.commit()
            return true
        } catch (e: Exception) {
            runCatching { connection.rollback() }
            AppLog.error(
                category = YandexMusicAlbumService.CATEGORY,
                code = "YM-REGISTRY-001",
                event = "yandex_music.registry.finish_failed",
                fields = mapOf("trackId" to trackId, "status" to status),
                error = e,
            )
            return false
        } finally {
            runCatching { connection.autoCommit = previousAutoCommit }
        }
    }

    private fun upsertClaim(
        connection: Connection,
        track: YandexMusicTrackInfo,
        albumId: Long,
        authorId: Long,
        processId: Long,
    ) {
        val sql =
            "INSERT INTO ${YandexMusicTrack.TABLE_NAME} " +
                "(track_id, album_id, author_id, title, file_path, status, reason, codec, file_size, " +
                "downloaded_at, updated_at, process_id, claimed_at) " +
                "VALUES (?, ?, ?, ?, '', ?, NULL, '', 0, NULL, now(), ?, now()) " +
                "ON CONFLICT (track_id) DO UPDATE SET album_id = EXCLUDED.album_id, author_id = EXCLUDED.author_id, " +
                "title = EXCLUDED.title, file_path = '', status = EXCLUDED.status, reason = NULL, codec = '', " +
                "file_size = 0, downloaded_at = NULL, updated_at = now(), process_id = EXCLUDED.process_id, " +
                "claimed_at = now()"
        connection.prepareStatement(sql).use { ps ->
            ps.setLong(1, track.id)
            ps.setLong(2, albumId)
            ps.setLong(3, authorId)
            ps.setString(4, track.title)
            ps.setString(5, YandexMusicTrack.DOWNLOADING)
            ps.setLong(6, processId)
            ps.executeUpdate()
        }
    }

    private fun readTrackRow(
        connection: Connection,
        trackId: Long,
    ): YandexMusicTrack? {
        connection
            .prepareStatement("SELECT * FROM ${YandexMusicTrack.TABLE_NAME} WHERE track_id = ? LIMIT 1")
            .use { ps ->
                ps.setLong(1, trackId)
                ps.executeQuery().use { rs ->
                    if (!rs.next()) return null
                    val e = YandexMusicTrack(database)
                    e.id = rs.getLong("id")
                    e.trackId = rs.getLong("track_id")
                    e.albumId = rs.getLong("album_id")
                    e.authorId = rs.getLong("author_id")
                    e.title = rs.getString("title") ?: ""
                    e.filePath = rs.getString("file_path") ?: ""
                    e.status = rs.getString("status") ?: YandexMusicTrack.DOWNLOADING
                    e.reason = rs.getString("reason")
                    e.codec = rs.getString("codec") ?: ""
                    e.fileSize = rs.getLong("file_size")
                    e.downloadedAt = rs.getTimestamp("downloaded_at")
                    e.updatedAt = rs.getTimestamp("updated_at") ?: Timestamp(System.currentTimeMillis())
                    e.processId = rs.getLong("process_id")
                    e.claimedAt = rs.getTimestamp("claimed_at")
                    e.localSongId = rs.getObject("local_song_id")?.let { (it as Number).toLong() }
                    return e
                }
            }
    }

    private fun isProcessActive(
        connection: Connection,
        processId: Long,
    ): Boolean =
        try {
            connection
                .prepareStatement(
                    "SELECT 1 FROM tbl_processes WHERE id = ? " +
                        "AND process_status IN ('CREATING','WAITING','WORKING') AND process_deleted_at IS NULL LIMIT 1",
                ).use { ps ->
                    ps.setLong(1, processId)
                    ps.executeQuery().use { rs -> rs.next() }
                }
        } catch (_: Exception) {
            false
        }

    private fun lockTrack(
        connection: Connection,
        trackId: Long,
    ) {
        connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))").use { ps ->
            ps.setString(1, "yandex_music:track:$trackId")
            ps.execute()
        }
    }

    companion object {
        /** Путь файла текста для аудиофайла: `<имя без расширения>.songtext`. */
        fun songtextPathFor(audioPath: Path): Path {
            val name = audioPath.fileName.toString()
            val base = if (name.contains('.')) name.substringBeforeLast('.') else name
            return audioPath.resolveSibling("$base.${YandexMusicConfig.SONGTEXT_EXTENSION}")
        }

        /** Нужна ли конвертация lossless-контейнера в нативный FLAC. */
        fun needsFlacConversion(codec: String): Boolean = !codec.equals(YandexMusicConfig.FINAL_AUDIO_CODEC, ignoreCase = true)

        /** Проверить сигнатуру нативного FLAC-контейнера без чтения файла целиком. */
        fun isNativeFlacFile(path: Path): Boolean =
            try {
                Files.newInputStream(path).use { input ->
                    YandexMusicCrypto.detectContainer(input.readNBytes(12)) == AudioContainer.FLAC
                }
            } catch (_: Exception) {
                false
            }

        /**
         * Команда конвертации — та же, что при импорте треков из папки
         * (`Song.createFromPath`): `ffmpeg -i <src> -compression_level 8 <dst>.flac -y`.
         */
        fun convertToFlacArgs(
            source: Path,
            target: Path,
        ): List<String> =
            listOf(
                "ffmpeg",
                "-i",
                source.toString(),
                "-compression_level",
                "8",
                target.toString(),
                "-y",
            )

        /** Конвертировать lossless-контейнер в нативный FLAC. */
        fun defaultConvertToFlac(
            source: Path,
            target: Path,
        ) {
            runCommand(convertToFlacArgs(source, target))
            if (!Files.isRegularFile(target) || Files.size(target) <= 0L) {
                throw RuntimeException("ffmpeg не создал FLAC-файл")
            }
        }

        /** Ожидаемое имя кодека в выводе ffprobe для кодека загрузки. */
        private fun expectedFfprobeCodec(codec: String): String? {
            val lower = codec.lowercase()
            return when {
                lower == "flac" || lower.startsWith("flac-") -> "flac"
                lower.contains("aac") -> "aac"
                lower == "mp3" -> "mp3"
                else -> null
            }
        }

        /**
         * Проверка фактического аудиофайла через `ffprobe` (вызов через `runCommand`,
         * который выставляет `redirectErrorStream(true)`). FLAC/FLAC-MP4 → `codec_name=flac`,
         * MP3 → `codec_name=mp3`; длительность > 0.
         */
        fun defaultFfprobeCheck(
            path: Path,
            codec: String,
        ): Boolean {
            val expectedCodec = expectedFfprobeCodec(codec)
            return try {
                val out =
                    runCommand(
                        listOf(
                            "ffprobe",
                            "-v",
                            "error",
                            "-select_streams",
                            "a:0",
                            "-show_entries",
                            "format=format_name,duration:stream=codec_name",
                            "-of",
                            "default=noprint_wrappers=1",
                            path.toString(),
                        ),
                    )
                val hasExpectedCodec =
                    if (expectedCodec != null) {
                        out.lineSequence().any { it.trim() == "codec_name=$expectedCodec" }
                    } else {
                        out.lineSequence().any { it.trim().startsWith("codec_name=") }
                    }
                val duration =
                    out
                        .lineSequence()
                        .map { it.trim() }
                        .firstOrNull { it.startsWith("duration=") }
                        ?.substringAfter("=")
                        ?.toDoubleOrNull() ?: 0.0
                hasExpectedCodec && duration > 0.0
            } catch (_: Exception) {
                false
            }
        }
    }
}
