package com.svoemesto.karaokeapp.services.yandexmusic

import com.svoemesto.karaokeapp.AppLog
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.KaraokeProcess
import com.svoemesto.karaokeapp.KaraokeProcessStatuses
import com.svoemesto.karaokeapp.KaraokeProcessTypes
import com.svoemesto.karaokeapp.KaraokeProperties
import com.svoemesto.karaokeapp.WORKING_DATABASE
import com.svoemesto.karaokeapp.model.Message
import com.svoemesto.karaokeapp.model.SseNotification
import com.svoemesto.karaokeapp.model.YandexMusicKnownAlbum
import com.svoemesto.karaokeapp.model.YandexMusicTrack
import com.svoemesto.karaokeapp.services.KSS_APP
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.SAC_APP
import com.svoemesto.karaokeapp.services.SNS
import com.svoemesto.karaokeapp.services.StorageApiClient
import java.sql.Connection
import java.sql.Timestamp
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/**
 * Обнаружение новых альбомов Яндекс.Музыки через anonymous API `direct-albums`
 * (FR-005…FR-010) и атомарное ведение known-альбомов/baseline + постановка задач.
 *
 * Все три триггера сходятся сюда: `checkLastAlbum` (API-путь, без Playwright),
 * отдельная периодическая проверка и ручная команда админки.
 *
 * Ключевые инварианты (plan/research/data-model):
 * - в круг входят `Author.watched && ymId != ""` (без фильтра `skip`);
 * - внешние metadata-вызовы (`direct-albums`, `with-tracks`) выполняются ДО транзакции;
 * - известные/baseline и вставка цепочек задач — одна транзакция под
 *   `pg_advisory_xact_lock` по `author_id` и по `albumId` новых альбомов (по возрастанию);
 * - single-flight по альбому — точное сравнение числового `albumId` из `process_args`;
 * - первый обход автора = baseline (ничего не скачивается автоматически);
 * - альбом без музыкальных треков задачу не создаёт (`no_music_tracks`);
 * - авто-постановка только при `yandexMusicAutoDownload=true` и рабочем токене.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicAlbumService(
    private val apiClient: YandexMusicApiClient = YandexMusicApiClient(),
    private val tokenProvider: YandexMusicTokenProvider = YandexMusicTokenProvider(),
    private val database: KaraokeConnection = WORKING_DATABASE,
    private val storageService: KaraokeStorageService = KSS_APP,
    private val storageApiClient: StorageApiClient = SAC_APP,
    private val autoDownloadEnabled: () -> Boolean = { KaraokeProperties.getBoolean("yandexMusicAutoDownload") },
    private val catalogLinkService: YandexMusicCatalogLinkService = YandexMusicCatalogLinkService(database),
) {
    /**
     * Результат проверки одного автора (для ручного API и внутренних триггеров).
     *
     * @see knowledge/product/features/yandex-music-downloader.md
     */
    data class CheckOutcome(
        val authorId: Long,
        val author: String,
        val baselineInitialized: Boolean,
        val newAlbumIds: List<Long>,
        val enqueuedProcessIds: List<Long>,
        val albums: List<YandexMusicAlbumItem>,
        val noMusicAlbumIds: List<Long>,
    )

    /**
     * Параметры `checkLastAlbum` (совместимость с прежним Triple: автор, альбом, код).
     *
     * @see knowledge/product/features/yandex-music-downloader.md
     */
    data class LegacyTriggerResult(
        val author: String,
        val albumTitle: String,
        val reason: Int,
    ) {
        fun asTriple(): Triple<String, String, Int> = Triple(author, albumTitle, reason)
    }

    /**
     * Круг авторов (FR-004): все `watched` с непустым `ymId`. Фильтр `Author.skip` НЕ
     * применяется — тот же круг, что у существующего `checkLastAlbum`.
     */
    fun listWatchedAuthors(): List<com.svoemesto.karaokeapp.model.Author> =
        try {
            com.svoemesto.karaokeapp.model.Author
                .loadList(
                    whereArgs = mapOf("watched" to "+"),
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    ignoreUseInList = true,
                ).filter { author -> author.ymId.isNotBlank() }
        } catch (e: Exception) {
            AppLog.error(
                category = CATEGORY,
                code = "YM-AUTHORS-001",
                event = "yandex_music.authors.load_failed",
                error = e,
            )
            emptyList()
        }

    fun loadAuthorById(authorId: Long): com.svoemesto.karaokeapp.model.Author? =
        com.svoemesto.karaokeapp.model.Author
            .getAuthorById(
                id = authorId,
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.takeIf { it.watched && it.ymId.isNotBlank() }

    /** Загрузить автора для задачи скачивания (без ограничений круга watched/ymId). */
    fun loadAuthorForDownload(authorId: Long): com.svoemesto.karaokeapp.model.Author? =
        com.svoemesto.karaokeapp.model.Author
            .getAuthorById(
                id = authorId,
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )

    /** Локальный альбом, уже привязанный к Яндекс-альбому (спека 805). */
    fun linkedLocalAlbumId(yandexAlbumId: Long): Long? {
        val connection = database.getConnection() ?: return null
        return try {
            readLinkedAlbumId(connection, yandexAlbumId)
        } catch (_: Exception) {
            null
        }
    }

    /** Найти локального автора по `ym_id` (для resolve-download по альбому). */
    fun findAuthorByYmId(ymId: String): com.svoemesto.karaokeapp.model.Author? {
        if (ymId.isBlank()) return null
        val connection = database.getConnection() ?: return null
        return try {
            val id =
                connection.prepareStatement("SELECT id FROM tbl_authors WHERE ym_id = ? LIMIT 1").use { ps ->
                    ps.setString(1, ymId)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getLong("id") else null }
                } ?: return null
            loadAuthorForDownload(id)
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Ручная постановка скачивания альбома (кнопка/ссылка) — атомарно под author-lock →
     * album-lock: upsert известного альбома (baseline не перетирает) и single-flight
     * постановка задачи. Задача не создаётся, если активная уже есть (возвращается её id).
     *
     * @param album альбом из metadata API (`with-tracks`).
     * @param authorId локальный автор или 0.
     * @param authorName имя для имени задачи/путей.
     */
    fun enqueueManual(
        album: YandexMusicAlbum,
        authorId: Long,
        authorName: String,
        addToCatalog: Boolean = false,
    ): ManualEnqueueResult {
        val connection =
            database.getConnection()
                ?: throw YandexMusicApiException(YandexMusicErrorKind.UNAVAILABLE, "Нет соединения с БД")
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            advisoryLock(connection, "yandex_music:author:$authorId")
            advisoryLock(connection, "yandex_music:album:${album.id}")
            YandexMusicKnownAlbum.upsert(
                connection = connection,
                authorId = authorId,
                albumId = album.id,
                title = album.title,
                year = album.year,
                releaseDate = parseReleaseDate(album.releaseDate),
                metaType = album.metaType,
                releaseType = album.type.orEmpty(),
                version = album.version.orEmpty(),
                baseline = false,
                database = database,
            )
            catalogLinkService.autoLinkAuthorInTransaction(connection, authorId)
            val linkedAlbumId = readLinkedAlbumId(connection, album.id)
            if (linkedAlbumId != null) {
                connection.commit()
                return ManualEnqueueResult(
                    albumId = album.id,
                    processId = null,
                    status = "already_in_catalog",
                    message = "Альбом уже есть в базе (локальный альбом #$linkedAlbumId)",
                )
            }
            val activeId = findActiveProcessIdForAlbum(connection, album.id)
            val (status, processId) =
                if (activeId != null) {
                    "active" to activeId
                } else {
                    val id =
                        enqueueAlbum(
                            connection = connection,
                            album = album,
                            authorId = authorId,
                            authorName = authorName.ifBlank { album.artists.firstOrNull()?.name ?: "Unknown" },
                            addToCatalog = addToCatalog,
                        )
                    if (id != null) "queued" to id else "error" to null
                }
            connection.commit()
            return ManualEnqueueResult(
                albumId = album.id,
                processId = processId,
                status = status,
                message = if (processId == null) "Не удалось поставить задачу" else "",
            )
        } catch (e: Exception) {
            runCatching { connection.rollback() }
            throw e
        } finally {
            runCatching { connection.autoCommit = previousAutoCommit }
        }
    }

    /**
     * Сводка по альбомам/трекам для админки (`GET /api/yandex-music/downloads`).
     */
    fun downloadSummary(): List<YandexMusicDownloadSummaryItem> {
        val connection = database.getConnection() ?: return emptyList()

        data class Agg(
            var albumId: Long,
            var title: String = "",
            var releaseType: String = "",
            var version: String = "",
            var authorId: Long = 0,
            var year: Int = 0,
            var localAlbumId: Long? = null,
            var localAlbumName: String = "",
            var linkedTracks: Int = 0,
            var status: String = "IDLE",
            var processId: Long? = null,
            var percentage: Double? = null,
            var downloaded: Int = 0,
            var skipped: Int = 0,
            var failed: Int = 0,
            var total: Int = 0,
            var lastError: String = "",
            var updatedAt: String = "",
        )

        data class ProcessInfo(
            val id: Long,
            val albumId: Long,
            val authorId: Long,
            val status: String,
            val percentage: Double,
            val description: String,
        )
        val map = linkedMapOf<Long, Agg>()
        val activeByAlbum = mutableMapOf<Long, ProcessInfo>()
        val lastTerminalByAlbum = mutableMapOf<Long, ProcessInfo>()
        try {
            connection
                .prepareStatement(
                    "SELECT album_id, status, count(*) AS cnt, max(updated_at) AS upd FROM ${YandexMusicTrack.TABLE_NAME} GROUP BY album_id, status",
                ).use { ps ->
                    ps.executeQuery().use { rs ->
                        while (rs.next()) {
                            val albumId = rs.getLong("album_id")
                            val agg = map.getOrPut(albumId) { Agg(albumId = albumId) }
                            val cnt = rs.getInt("cnt")
                            agg.total += cnt
                            when (rs.getString("status")) {
                                YandexMusicTrack.DOWNLOADED -> agg.downloaded = cnt
                                YandexMusicTrack.SKIPPED -> agg.skipped = cnt
                                YandexMusicTrack.ERROR -> agg.failed = cnt
                            }
                            rs.getTimestamp("upd")?.let { agg.updatedAt = it.toString() }
                        }
                    }
                }
            connection
                .prepareStatement(
                    "SELECT k.album_id, k.title, k.release_type, k.version, k.author_id, k.year, k.local_album_id, " +
                        "al.name AS local_album_name, " +
                        "(SELECT count(*) FROM ${YandexMusicTrack.TABLE_NAME} t WHERE t.album_id = k.album_id " +
                        "AND t.local_song_id IS NOT NULL) AS linked_tracks " +
                        "FROM ${YandexMusicKnownAlbum.TABLE_NAME} k " +
                        "LEFT JOIN tbl_albums al ON al.id = k.local_album_id ORDER BY k.id",
                ).use { ps ->
                    ps.executeQuery().use { rs ->
                        while (rs.next()) {
                            val albumId = rs.getLong("album_id")
                            val agg = map.getOrPut(albumId) { Agg(albumId = albumId) }
                            agg.title = rs.getString("title") ?: ""
                            agg.releaseType = rs.getString("release_type") ?: ""
                            agg.version = rs.getString("version") ?: ""
                            agg.authorId = rs.getLong("author_id")
                            agg.year = rs.getInt("year")
                            agg.localAlbumId = rs.getObject("local_album_id")?.let { (it as Number).toLong() }
                            agg.localAlbumName = rs.getString("local_album_name") ?: ""
                            agg.linkedTracks = rs.getInt("linked_tracks")
                        }
                    }
                }
            connection
                .prepareStatement(
                    "SELECT id, process_args, process_status, process_percentage, process_description " +
                        "FROM tbl_processes WHERE process_type = ? AND process_deleted_at IS NULL",
                ).use { ps ->
                    ps.setString(1, KaraokeProcessTypes.YANDEX_MUSIC_DOWNLOAD.name)
                    ps.executeQuery().use { rs ->
                        while (rs.next()) {
                            val albumId = extractAlbumIdFromArgsJson(rs.getString("process_args")) ?: continue
                            val status = rs.getString("process_status") ?: ""
                            val info =
                                ProcessInfo(
                                    id = rs.getLong("id"),
                                    albumId = albumId,
                                    authorId = extractAuthorIdFromArgsJson(rs.getString("process_args")) ?: 0L,
                                    status = status,
                                    percentage = rs.getDouble("process_percentage"),
                                    description = rs.getString("process_description") ?: "",
                                )
                            val agg = map.getOrPut(albumId) { Agg(albumId = albumId) }
                            if (agg.authorId == 0L && info.authorId > 0) agg.authorId = info.authorId
                            if (status in ACTIVE_PROCESS_STATUSES) {
                                val current = activeByAlbum[albumId]
                                if (current == null || info.id < current.id) activeByAlbum[albumId] = info
                            } else if (status == "DONE" || status == "ERROR") {
                                val current = lastTerminalByAlbum[albumId]
                                if (current == null || info.id > current.id) lastTerminalByAlbum[albumId] = info
                            }
                        }
                    }
                }
            // lastError из последних записей реестра
            connection
                .prepareStatement(
                    "SELECT DISTINCT ON (album_id) album_id, reason FROM ${YandexMusicTrack.TABLE_NAME} " +
                        "WHERE reason IS NOT NULL AND reason <> '' ORDER BY album_id, updated_at DESC",
                ).use { ps ->
                    ps.executeQuery().use { rs ->
                        while (rs.next()) {
                            map[rs.getLong("album_id")]?.lastError = rs.getString("reason") ?: ""
                        }
                    }
                }
        } catch (e: Exception) {
            AppLog.warn(
                category = CATEGORY,
                code = "YM-SUMMARY-001",
                event = "yandex_music.summary.failed",
                error = e,
            )
        }
        val authorNames =
            try {
                com.svoemesto.karaokeapp.model.Author
                    .loadList(
                        whereArgs = emptyMap(),
                        database = database,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                        ignoreUseInList = true,
                    ).associate { it.id to it.author }
            } catch (_: Exception) {
                emptyMap()
            }
        return map.values.map { agg ->
            val active = activeByAlbum[agg.albumId]
            if (active != null) {
                agg.processId = active.id
                agg.percentage = active.percentage
                agg.status = if (active.status == "WAITING") "QUEUED" else "WORKING"
            }
            val terminal = lastTerminalByAlbum[agg.albumId]
            if (agg.lastError.isBlank()) {
                val fallback =
                    terminal?.let { extractProcessError(it.status, it.description) }
                        ?: active?.let { extractProcessError(it.status, it.description) }
                if (!fallback.isNullOrBlank()) agg.lastError = fallback
            }
            val status =
                when {
                    agg.status == "WORKING" || agg.status == "QUEUED" -> agg.status
                    agg.failed > 0 && agg.downloaded > 0 -> "PARTIAL"
                    agg.failed > 0 -> "ERROR"
                    agg.downloaded > 0 || agg.skipped > 0 -> "DONE"
                    terminal != null && terminal.status == "DONE" -> {
                        agg.processId = agg.processId ?: terminal.id
                        "DONE"
                    }
                    terminal != null && terminal.status == "ERROR" -> {
                        agg.processId = agg.processId ?: terminal.id
                        "ERROR"
                    }
                    else -> "IDLE"
                }
            YandexMusicDownloadSummaryItem(
                albumId = agg.albumId,
                title = agg.title,
                authorId = agg.authorId,
                authorName = authorNames[agg.authorId] ?: "",
                year = agg.year,
                type = agg.releaseType,
                version = agg.version,
                typeLabel = YandexMusicReleaseKind.label(agg.releaseType, agg.version, agg.title),
                status = status,
                processId = agg.processId,
                percentage = agg.percentage,
                downloaded = agg.downloaded,
                skipped = agg.skipped,
                failed = agg.failed,
                total = agg.total,
                lastError = agg.lastError,
                updatedAt = agg.updatedAt,
                localAlbumId = agg.localAlbumId,
                localAlbumName = agg.localAlbumName,
                linkedTracks = agg.linkedTracks,
            )
        }
    }

    /**
     * Ручная/периодическая проверка автора: API `direct-albums`, baseline/known,
     * постановка задач новым альбомам (если `enqueue` и включено авто-скачивание).
     *
     * @throws YandexMusicApiException при ошибке metadata API (контроллер — 503).
     */
    fun checkAuthor(
        author: com.svoemesto.karaokeapp.model.Author,
        enqueue: Boolean = true,
    ): CheckOutcome {
        val allAlbums = apiClient.fetchDirectAlbums(author.ymId)
        return applyDetection(author, allAlbums, enqueue)
    }

    fun checkAuthorById(
        authorId: Long,
        enqueue: Boolean = true,
    ): CheckOutcome? {
        val author = loadAuthorById(authorId) ?: return null
        return checkAuthor(author, enqueue)
    }

    /**
     * `checkLastAlbum` как отдельный триггер (FR-010/478 Q6): тумблер/бэкофф/`lastAlbumYm`/
     * `lastAlbumProcessed`/SSE «Новый альбом» сохраняются в воркере, а обнаружение нового
     * альбома (для загрузки и для legacy-признака) идёт через HTTP `direct-albums`, без
     * Playwright/HTML. Коды: `1` новый, `0` нет, `-1` ошибка API, `-2` нет автора.
     */
    fun checkLegacyTrigger(): Triple<String, String, Int> {
        val author =
            try {
                com.svoemesto.karaokeapp.getAuthorForRequest()
            } catch (e: Exception) {
                AppLog.error(
                    category = CATEGORY,
                    code = "YM-LEGACY-001",
                    event = "yandex_music.legacy.author_failed",
                    error = e,
                )
                return Triple("", "", -1)
            } ?: return Triple("", "", -2)

        val authorName = author.author
        try {
            val allAlbums = apiClient.fetchDirectAlbums(author.ymId)
            val music = allAlbums.filter { it.metaType.equals("music", ignoreCase = true) }
            val latest = music.sortedWith(LATEST_ALBUM_ORDER).firstOrNull()
            if (latest == null) {
                try {
                    applyDetection(author, allAlbums, enqueue = true)
                } catch (e: Exception) {
                    logDetectionFailure(authorName, e, "legacy")
                }
                return Triple(authorName, "", 0)
            }
            val previousProcessed = author.lastAlbumProcessed
            author.lastAlbumYm = latest.title
            author.save()
            // Обновление known/baseline и постановка задач новым альбомам.
            try {
                applyDetection(author, allAlbums, enqueue = true)
            } catch (e: Exception) {
                logDetectionFailure(authorName, e, "legacy")
            }
            val reason = legacyReason(previousProcessed, latest.title)
            return Triple(authorName, latest.title, reason)
        } catch (e: YandexMusicApiException) {
            AppLog.error(
                category = CATEGORY,
                code = "YM-LEGACY-002",
                event = "yandex_music.legacy.detection_failed",
                fields = mapOf("author" to authorName, "kind" to e.kind.name),
                error = e,
            )
            return Triple(authorName, "", -1)
        } catch (e: Exception) {
            logDetectionFailure(authorName, e, "legacy")
            return Triple(authorName, "", -1)
        }
    }

    /**
     * Основная операция обнаружения для уже полученного списка `direct-albums`.
     * Внешние `with-tracks` — до транзакции; known/baseline + enqueue — одна транзакция.
     */
    private fun applyDetection(
        author: com.svoemesto.karaokeapp.model.Author,
        allAlbums: List<YandexMusicAlbum>,
        enqueue: Boolean,
    ): CheckOutcome {
        val music =
            allAlbums
                .filter { it.metaType.equals("music", ignoreCase = true) }
                .sortedBy { it.id }

        val knownBefore = YandexMusicKnownAlbum.listByAuthor(author.id, database, storageService, storageApiClient)
        val knownIdsBefore = knownBefore.map { it.albumId }.toSet()
        val baselinePreview = knownIdsBefore.isEmpty()

        // Внешний вызов with-tracks для кандидатов в новые альбомы (до транзакции).
        val willConsiderEnqueue =
            enqueue && !baselinePreview && autoDownloadEnabled() && tokenProvider.tokenForRequest() != null
        val musicTrackCounts = mutableMapOf<Long, Int>()
        if (willConsiderEnqueue) {
            for (album in music.filter { it.id !in knownIdsBefore }) {
                try {
                    val withTracks = apiClient.fetchAlbumWithTracks(album.id)
                    musicTrackCounts[album.id] = withTracks.tracks.count { it.isMusic }
                } catch (e: Exception) {
                    // Ошибка по одному альбому не должна ломать обход остальных: просто не
                    // ставим его задачу (known обновится).
                    AppLog.warn(
                        category = CATEGORY,
                        code = "YM-ALBUM-TRACKS-001",
                        event = "yandex_music.with_tracks.failed",
                        fields = mapOf("albumId" to album.id),
                        error = e,
                    )
                }
            }
        }

        val connection =
            database.getConnection()
                ?: throw YandexMusicApiException(YandexMusicErrorKind.UNAVAILABLE, "Нет соединения с БД для известных альбомов")

        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        var baseline = false
        var newIds: List<Long> = emptyList()
        val enqueued = mutableListOf<Long>()
        val noMusic = mutableListOf<Long>()
        val processIdsByAlbum = mutableMapOf<Long, Long>()
        try {
            advisoryLock(connection, "yandex_music:author:${author.id}")
            val knownIds = readKnownIds(connection, author.id)
            baseline = knownIds.isEmpty()
            newIds = music.filter { it.id !in knownIds }.map { it.id }
            for (album in music) {
                val isNew = album.id !in knownIds
                YandexMusicKnownAlbum.upsert(
                    connection = connection,
                    authorId = author.id,
                    albumId = album.id,
                    title = album.title,
                    year = album.year,
                    releaseDate = parseReleaseDate(album.releaseDate),
                    metaType = album.metaType,
                    releaseType = album.type.orEmpty(),
                    version = album.version.orEmpty(),
                    baseline = baseline && isNew,
                    database = database,
                )
            }
            catalogLinkService.autoLinkAuthorInTransaction(connection, author.id)
            val linkedAlbumIds = readLinkedAlbumIds(connection, author.id)
            val shouldEnqueue = enqueue && !baseline && autoDownloadEnabled() && tokenProvider.tokenForRequest() != null
            if (shouldEnqueue) {
                for (album in music.filter { it.id in newIds }.sortedBy { it.id }) {
                    if (linkedAlbumIds.contains(album.id)) continue
                    val count = musicTrackCounts[album.id]
                    if (count == 0) {
                        noMusic.add(album.id)
                        continue
                    }
                    if (count == null || count < 0) {
                        // Состав не проверен (ошибка with-tracks) — задачу не ставим.
                        continue
                    }
                    advisoryLock(connection, "yandex_music:album:${album.id}")
                    val activeId = findActiveProcessIdForAlbum(connection, album.id)
                    val pid = activeId ?: enqueueAlbum(connection, album, author.id, author.author)
                    if (pid != null) {
                        enqueued.add(pid)
                        processIdsByAlbum[album.id] = pid
                    }
                }
            }
            connection.commit()
        } catch (e: Exception) {
            try {
                connection.rollback()
            } catch (_: Exception) {
            }
            throw e
        } finally {
            try {
                connection.autoCommit = previousAutoCommit
            } catch (_: Exception) {
            }
        }

        val knownNow = YandexMusicKnownAlbum.listByAuthor(author.id, database, storageService, storageApiClient).associateBy { it.albumId }
        val activeByAlbum = findActiveProcessIdsByAlbum(music.map { it.id })
        val items =
            music.sortedWith(ALBUM_LIST_ORDER).map { album ->
                val known = knownNow[album.id]
                val counts = YandexMusicTrack.countByAlbum(album.id, database)
                val activeId = activeByAlbum[album.id] ?: processIdsByAlbum[album.id]
                val state =
                    when {
                        activeId != null -> "active"
                        (counts[YandexMusicTrack.DOWNLOADED] ?: 0) > 0 -> "downloaded"
                        (counts[YandexMusicTrack.ERROR] ?: 0) > 0 -> "error"
                        else -> "idle"
                    }
                YandexMusicAlbumItem(
                    albumId = album.id,
                    title = album.title,
                    year = album.year,
                    type = album.type.orEmpty(),
                    version = album.version.orEmpty(),
                    typeLabel = YandexMusicReleaseKind.label(album.type, album.version, album.title),
                    releaseDate = album.releaseDate,
                    metaType = album.metaType,
                    trackCount = album.trackCount,
                    known = known != null,
                    baseline = known?.baseline ?: false,
                    downloadState = state,
                    processId = activeId,
                    localAlbumId = known?.localAlbumId,
                    message =
                        when {
                            known?.localAlbumId != null -> "Альбом уже есть в базе (локальный альбом #${known.localAlbumId})"
                            album.id in noMusic -> "В альбоме нет музыкальных треков"
                            else -> ""
                        },
                )
            }
        return CheckOutcome(
            authorId = author.id,
            author = author.author,
            baselineInitialized = baseline,
            newAlbumIds = newIds,
            enqueuedProcessIds = enqueued,
            albums = items,
            noMusicAlbumIds = noMusic,
        )
    }

    /**
     * Постановка задачи-альбома в общей очереди `KaraokeProcess` (внутри уже открытой
     * транзакции, под album-lock). Single-flight по точному `albumId` из `process_args`.
     *
     * @return id созданной (или найденной активной) цепочки.
     */
    private fun enqueueAlbum(
        connection: Connection,
        album: YandexMusicAlbum,
        authorId: Long,
        authorName: String,
        addToCatalog: Boolean = false,
    ): Long? {
        val lane = selectLane(connection)
        val process = KaraokeProcess(database)
        process.name = "[YM] $authorName — ${album.title}"
        process.status = KaraokeProcessStatuses.WAITING.name
        process.priority = 1
        process.command = ""
        process.type = KaraokeProcessTypes.YANDEX_MUSIC_DOWNLOAD.name
        process.songId = 0
        process.threadId = lane
        process.prioritet = 1
        process.description = "Скачивание альбома ${album.id}"
        val args = mutableListOf<String>()
        args.add("runFunctionWithArgs")
        args.add("yandexMusicDownload")
        args.add("albumId=${album.id}")
        args.add("authorId=$authorId")
        if (addToCatalog) args.add("addToCatalog=true")
        process.args = listOf(args)
        return try {
            KaraokeProcess.createChain(listOf(process))
        } catch (e: Exception) {
            AppLog.error(
                category = CATEGORY,
                code = "YM-ENQUEUE-001",
                event = "yandex_music.enqueue.failed",
                fields = mapOf("albumId" to album.id, "authorId" to authorId),
                error = e,
            )
            null
        }
    }

    /** Выбрать lane 3/4 с меньшим числом активных задач Яндекса; при равенстве — 3. */
    private fun selectLane(connection: Connection): Int {
        val counts = mutableMapOf<Int, Int>()
        val sql =
            "SELECT thread_id, count(*) AS cnt FROM tbl_processes " +
                "WHERE process_type = ? AND process_status IN ('CREATING','WAITING','WORKING') " +
                "AND process_deleted_at IS NULL AND thread_id IN (?, ?) GROUP BY thread_id"
        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, KaraokeProcessTypes.YANDEX_MUSIC_DOWNLOAD.name)
            ps.setInt(2, KaraokeProcess.THREAD_LANE_YANDEX_MUSIC_A)
            ps.setInt(3, KaraokeProcess.THREAD_LANE_YANDEX_MUSIC_B)
            ps.executeQuery().use { rs ->
                while (rs.next()) counts[rs.getInt("thread_id")] = rs.getInt("cnt")
            }
        }
        val a = counts[KaraokeProcess.THREAD_LANE_YANDEX_MUSIC_A] ?: 0
        val b = counts[KaraokeProcess.THREAD_LANE_YANDEX_MUSIC_B] ?: 0
        return if (a <= b) KaraokeProcess.THREAD_LANE_YANDEX_MUSIC_A else KaraokeProcess.THREAD_LANE_YANDEX_MUSIC_B
    }

    private fun advisoryLock(
        connection: Connection,
        key: String,
    ) {
        connection.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))").use { ps ->
            ps.setString(1, key)
            ps.execute()
        }
    }

    private fun readKnownIds(
        connection: Connection,
        authorId: Long,
    ): Set<Long> {
        val result = mutableSetOf<Long>()
        connection.prepareStatement("SELECT album_id FROM ${YandexMusicKnownAlbum.TABLE_NAME} WHERE author_id = ?").use { ps ->
            ps.setLong(1, authorId)
            ps.executeQuery().use { rs ->
                while (rs.next()) result.add(rs.getLong("album_id"))
            }
        }
        return result
    }

    /** Локальный альбом, уже привязанный к Яндекс-альбому (по любому автору). */
    private fun readLinkedAlbumId(
        connection: Connection,
        albumId: Long,
    ): Long? =
        connection
            .prepareStatement(
                "SELECT local_album_id FROM ${YandexMusicKnownAlbum.TABLE_NAME} " +
                    "WHERE album_id = ? AND local_album_id IS NOT NULL ORDER BY id LIMIT 1",
            ).use { ps ->
                ps.setLong(1, albumId)
                ps.executeQuery().use { rs ->
                    if (rs.next()) (rs.getObject(1) as? Number)?.toLong() else null
                }
            }

    /** Привязанные локальные альбомы автора по `album.id` Яндекса. */
    private fun readLinkedAlbumIds(
        connection: Connection,
        authorId: Long,
    ): Set<Long> {
        val result = mutableSetOf<Long>()
        connection
            .prepareStatement(
                "SELECT album_id, local_album_id FROM ${YandexMusicKnownAlbum.TABLE_NAME} " +
                    "WHERE author_id = ? AND local_album_id IS NOT NULL",
            ).use { ps ->
                ps.setLong(1, authorId)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        result.add(rs.getLong("album_id"))
                    }
                }
            }
        return result
    }

    /**
     * Активные задачи `YANDEX_MUSIC_DOWNLOAD` по точному `albumId` из `process_args`.
     * Возвращает id первой активной цепочки или null.
     */
    private fun findActiveProcessIdForAlbum(
        connection: Connection,
        albumId: Long,
    ): Long? {
        val sql =
            "SELECT id, process_args FROM tbl_processes WHERE process_type = ? " +
                "AND process_status IN ('CREATING','WAITING','WORKING') AND process_deleted_at IS NULL"
        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, KaraokeProcessTypes.YANDEX_MUSIC_DOWNLOAD.name)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    if (extractAlbumIdFromArgsJson(rs.getString("process_args")) == albumId) {
                        return rs.getLong("id")
                    }
                }
            }
        }
        return null
    }

    private fun findActiveProcessIdsByAlbum(albumIds: List<Long>): Map<Long, Long> {
        if (albumIds.isEmpty()) return emptyMap()
        val connection = database.getConnection() ?: return emptyMap()
        val wanted = albumIds.toSet()
        val result = mutableMapOf<Long, Long>()
        val sql =
            "SELECT id, process_args FROM tbl_processes WHERE process_type = ? " +
                "AND process_status IN ('CREATING','WAITING','WORKING') AND process_deleted_at IS NULL"
        return try {
            connection.prepareStatement(sql).use { ps ->
                ps.setString(1, KaraokeProcessTypes.YANDEX_MUSIC_DOWNLOAD.name)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val albumId = extractAlbumIdFromArgsJson(rs.getString("process_args"))
                        if (albumId != null && albumId in wanted && !result.containsKey(albumId)) {
                            result[albumId] = rs.getLong("id")
                        }
                    }
                }
            }
            result
        } catch (e: Exception) {
            emptyMap()
        }
    }

    private fun logDetectionFailure(
        authorName: String,
        e: Exception,
        source: String,
    ) {
        AppLog.error(
            category = CATEGORY,
            code = "YM-DETECT-001",
            event = "yandex_music.detection.failed",
            fields = mapOf("author" to authorName, "source" to source),
            error = e,
        )
        runCatching {
            SNS.send(SseNotification.error(Message(type = "error", head = "Яндекс.Музыка", body = "Ошибка обнаружения альбомов: ${e.message ?: e.javaClass.simpleName}")))
        }
    }

    /** Извлечь понятную причину из `process_description` (итог/ERROR-маркер), без секретов. */
    private fun extractProcessError(
        status: String,
        description: String?,
    ): String {
        val text = description?.trim().orEmpty()
        if (text.isEmpty()) return ""
        val errorMarker = " | ERROR: "
        if (text.contains(errorMarker)) return text.substringAfter(errorMarker).trim().take(500)
        val reasonMarker = "; причина: "
        if (text.contains(reasonMarker)) return text.substringAfter(reasonMarker).trim().take(500)
        if (status == "ERROR") return text.take(500)
        return ""
    }

    companion object {
        const val CATEGORY = "com.svoemesto.karaokeapp.services.yandexmusic"

        private val ACTIVE_PROCESS_STATUSES = setOf("CREATING", "WAITING", "WORKING")

        /** Порядок «самый свежий альбом»: год, затем releaseDate, затем id. */
        val LATEST_ALBUM_ORDER: Comparator<YandexMusicAlbum> =
            compareBy<YandexMusicAlbum> { it.year }
                .thenBy { it.releaseDate ?: "" }
                .thenBy { it.id }
                .reversed()

        /** Порядок списка найденных альбомов: год по убыванию, внутри года — id по убыванию. */
        val ALBUM_LIST_ORDER: Comparator<YandexMusicAlbum> =
            compareByDescending<YandexMusicAlbum> { it.year }
                .thenByDescending { it.id }

        /**
         * Извлечь точный числовой `albumId` из JSON `process_args`.
         *
         * `process_args` — `[["runFunctionWithArgs","yandexMusicDownload","albumId=123","authorId=5"]]`.
         * Сравнение точное (не подстрока): `albumId=1` не совпадёт с `albumId=12`.
         */
        fun extractAlbumIdFromArgsJson(argsJson: String?): Long? {
            if (argsJson.isNullOrBlank()) return null
            val args = KaraokeProcess.convertJsonToArgs(argsJson)
            for (step in args) {
                for (value in step) {
                    if (value.startsWith("albumId=")) {
                        val raw = value.removePrefix("albumId=").trim()
                        if (raw.isNotEmpty() && raw.all { it.isDigit() }) return raw.toLongOrNull()
                    }
                }
            }
            return null
        }

        /**
         * Извлечь точный числовой `authorId` из JSON `process_args` (для сводки/фильтра).
         *
         * @see knowledge/product/features/yandex-music-downloader.md
         */
        fun extractAuthorIdFromArgsJson(argsJson: String?): Long? {
            if (argsJson.isNullOrBlank()) return null
            val args = KaraokeProcess.convertJsonToArgs(argsJson)
            for (step in args) {
                for (value in step) {
                    if (value.startsWith("authorId=")) {
                        val raw = value.removePrefix("authorId=").trim()
                        if (raw.isNotEmpty() && raw.all { it.isDigit() }) return raw.toLongOrNull()
                    }
                }
            }
            return null
        }

        /** Разобрать `releaseDate` (ISO с зоной/без) в Timestamp; при ошибке — null. */
        fun parseReleaseDate(raw: String?): Timestamp? {
            if (raw.isNullOrBlank()) return null
            return try {
                Timestamp.valueOf(OffsetDateTime.parse(raw).toLocalDateTime())
            } catch (_: DateTimeParseException) {
                try {
                    Timestamp.valueOf(LocalDateTime.parse(raw))
                } catch (_: DateTimeParseException) {
                    try {
                        Timestamp.valueOf(LocalDate.parse(raw.take(10)).atStartOfDay())
                    } catch (_: DateTimeParseException) {
                        null
                    }
                }
            }
        }

        /**
         * Код результата `checkLastAlbum` по прежнему названию обработанного альбома
         * (`1` — новый, `0` — тот же). Сравнение названий сохранено для совместимости.
         */
        fun legacyReason(
            previousProcessed: String,
            latestTitle: String,
        ): Int = if (latestTitle == previousProcessed) 0 else 1
    }
}

/**
 * Элемент списка `direct-albums` для админки (контракт `contracts/api-admin.md`).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicAlbumItem(
    val albumId: Long,
    val title: String,
    val year: Int,
    val type: String = "",
    val version: String = "",
    val typeLabel: String = "",
    val releaseDate: String?,
    val metaType: String,
    val trackCount: Int,
    val known: Boolean,
    val baseline: Boolean,
    val downloadState: String,
    val processId: Long? = null,
    val localAlbumId: Long? = null,
    val message: String = "",
)

/**
 * Результат ручной постановки скачивания альбома.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class ManualEnqueueResult(
    val albumId: Long,
    val processId: Long?,
    val status: String,
    val message: String = "",
)

/**
 * Строка сводки загрузок для админки.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicDownloadSummaryItem(
    val albumId: Long,
    val title: String,
    val authorId: Long,
    val authorName: String,
    val year: Int,
    val type: String = "",
    val version: String = "",
    val typeLabel: String = "",
    val status: String,
    val processId: Long?,
    val percentage: Double?,
    val downloaded: Int,
    val skipped: Int,
    val failed: Int,
    val total: Int,
    val lastError: String,
    val updatedAt: String,
    val localAlbumId: Long? = null,
    val localAlbumName: String = "",
    val linkedTracks: Int = 0,
)
