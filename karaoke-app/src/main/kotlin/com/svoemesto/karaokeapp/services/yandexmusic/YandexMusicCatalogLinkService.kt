package com.svoemesto.karaokeapp.services.yandexmusic

import com.svoemesto.karaokeapp.WORKING_DATABASE
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.model.AlbumType
import com.svoemesto.karaokeapp.model.YandexMusicKnownAlbum
import com.svoemesto.karaokeapp.model.YandexMusicTrack
import java.sql.Connection

/**
 * Привязка записей Яндекс.Музыки к каталогу Karaoke (спека 805).
 *
 * Связь односторонняя: `tbl_yandex_music_known_albums.local_album_id` →
 * `tbl_albums.id`, `tbl_yandex_music_tracks.local_song_id` → `tbl_songs.id`.
 * В локальном каталоге Яндекс-полей нет: каталог первичен, а Яндекс — лишь один из
 * источников музыки; отсутствие пары — нормальное состояние.
 *
 * Автопривязка консервативна и срабатывает только при однозначном совпадении.
 * Неоднозначные случаи (в т.ч. разные версии одного названия) остаются ручными.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicCatalogLinkService(
    private val database: KaraokeConnection = WORKING_DATABASE,
) {
    /**
     * Нормализация названия для сравнения: нижний регистр, `ё` → `е`, только буквы/цифры/пробелы.
     *
     * @param stripParentheses убрать содержимое `(...)`/`[...]` (базовое название без версии).
     */
    fun normalizeTitle(
        raw: String,
        stripParentheses: Boolean,
    ): String {
        var value = raw
        if (stripParentheses) {
            value = value.replace(Regex("""\([^()]*\)"""), " ")
            value = value.replace(Regex("""\[[^\[\]]*]"""), " ")
        }
        return value
            .lowercase()
            .replace('ё', 'е')
            .replace(Regex("""[^\p{L}\p{Nd}\s]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    /**
     * Выбрать единственное локальное совпадение.
     *
     * Сначала сравниваются полные нормализованные названия; если полного совпадения нет,
     * сравниваются базовые (без скобок). Несколько кандидатов на любом уровне — `null`
     * (не привязываем автоматически).
     */
    fun chooseUniqueLocalMatch(
        yandexTitle: String,
        candidates: List<Pair<Long, String>>,
    ): Long? {
        if (candidates.isEmpty()) return null
        val fullYandex = normalizeTitle(yandexTitle, stripParentheses = false)
        if (fullYandex.isNotEmpty()) {
            val full = candidates.filter { normalizeTitle(it.second, stripParentheses = false) == fullYandex }
            if (full.isNotEmpty()) return full.singleOrNull()?.first
        }
        val baseYandex = normalizeTitle(yandexTitle, stripParentheses = true)
        if (baseYandex.isEmpty()) return null
        val base =
            candidates.filter {
                normalizeTitle(it.second, stripParentheses = true) == baseYandex &&
                    qualifiersCompatible(yandexTitle, it.second)
            }
        return base.singleOrNull()?.first
    }

    /**
     * Совместимы ли уточнения в скобках/квадратных скобках.
     *
     * Различия допустимы только в типе релиза (`сингл`, `single`, `EP`, `OST` и т.п.).
     * Любые версионные уточнения (`Live`, `Remixed`, `Reissue`, `Remastered`, «из шоу»)
     * должны присутствовать с обеих сторон — иначе автопривязки нет.
     */
    private fun qualifiersCompatible(
        yandexTitle: String,
        localTitle: String,
    ): Boolean {
        val yandex = extractQualifierTokens(yandexTitle).filterNot { isReleaseType(it) }.toSet()
        val local = extractQualifierTokens(localTitle).filterNot { isReleaseType(it) }.toSet()
        return yandex == local
    }

    private fun extractQualifierTokens(title: String): List<String> {
        val result = mutableListOf<String>()
        val parts = Regex("""\(([^()]*)\)|\[([^\[\]]*)]""").findAll(title)
        for (part in parts) {
            val content = part.groupValues[1].ifBlank { part.groupValues[2] }
            content.split(',').forEach { raw ->
                val token = normalizeTitle(raw, stripParentheses = false)
                if (token.isNotEmpty()) result.add(token)
            }
        }
        return result
    }

    private fun isReleaseType(token: String): Boolean {
        val types =
            setOf(
                "сингл",
                "single",
                "ep",
                "мини альбом",
                "mini album",
                "альбом",
                "album",
                "ost",
            )
        return token in types || token.startsWith("саундтрек")
    }

    /**
     * Автопривязка всех известных альбомов автора и их зарегистрированных треков
     * в уже открытой транзакции обнаружения.
     */
    fun autoLinkAuthorInTransaction(
        connection: Connection,
        authorId: Long,
    ) {
        if (authorId <= 0L) return
        val localAlbums = queryLocalAlbums(connection, authorId)
        if (localAlbums.isEmpty()) return
        val known =
            connection
                .prepareStatement(
                    "SELECT album_id, title, year, release_type, version, local_album_id FROM ${YandexMusicKnownAlbum.TABLE_NAME} WHERE author_id = ?",
                ).use { ps ->
                    ps.setLong(1, authorId)
                    ps.executeQuery().use { rs ->
                        val result = mutableListOf<KnownAlbumRow>()
                        while (rs.next()) {
                            result.add(
                                KnownAlbumRow(
                                    albumId = rs.getLong("album_id"),
                                    title = rs.getString("title") ?: "",
                                    year = rs.getInt("year"),
                                    releaseType = rs.getString("release_type") ?: "",
                                    version = rs.getString("version") ?: "",
                                    localAlbumId = rs.getObject("local_album_id")?.let { (it as Number).toLong() },
                                ),
                            )
                        }
                        result
                    }
                }
        for (row in known) {
            val localAlbumId =
                row.localAlbumId ?: chooseUniqueLocalMatch(
                    yandexTitle = row.title,
                    candidates = localAlbums.filter { it.year == row.year }.map { it.id to it.name },
                )
            if (localAlbumId != null && row.localAlbumId == null) {
                connection
                    .prepareStatement(
                        "UPDATE ${YandexMusicKnownAlbum.TABLE_NAME} SET local_album_id = ? " +
                            "WHERE author_id = ? AND album_id = ? AND local_album_id IS NULL",
                    ).use { ps ->
                        ps.setLong(1, localAlbumId)
                        ps.setLong(2, authorId)
                        ps.setLong(3, row.albumId)
                        ps.executeUpdate()
                    }
            }
            if (localAlbumId != null) {
                applyAlbumTypeInTransaction(connection, localAlbumId, row.title, row.releaseType, row.version)
                autoLinkTracksForAlbum(connection, row.albumId, localAlbumId)
            }
        }
    }

    /**
     * Проставить типу связанного локального альбома признак из метаданных Яндекса
     * (только значение по умолчанию `studio`; выставленный оператором тип сохраняется).
     */
    private fun applyAlbumTypeInTransaction(
        connection: Connection,
        localAlbumId: Long,
        title: String,
        releaseType: String,
        version: String,
    ) {
        val mapped = YandexMusicReleaseKind.albumType(releaseType, version, title)
        if (mapped == AlbumType.STUDIO) return
        connection
            .prepareStatement(
                "UPDATE tbl_albums SET album_type = ? WHERE id = ? AND album_type = ?",
            ).use { ps ->
                ps.setString(1, mapped.dbValue)
                ps.setLong(2, localAlbumId)
                ps.setString(3, AlbumType.STUDIO.dbValue)
                ps.executeUpdate()
            }
    }

    /**
     * Автопривязка зарегистрированных треков альбома к песням связанного локального альбома.
     * Уже привязанные треки не меняются.
     */
    fun autoLinkTracksForAlbum(
        connection: Connection,
        yandexAlbumId: Long,
        localAlbumId: Long,
    ) {
        val localSongs =
            connection
                .prepareStatement("SELECT id, song_name FROM tbl_songs WHERE album_id = ? ORDER BY id")
                .use { ps ->
                    ps.setLong(1, localAlbumId)
                    ps.executeQuery().use { rs ->
                        val result = mutableListOf<Pair<Long, String>>()
                        while (rs.next()) result.add(rs.getLong("id") to (rs.getString("song_name") ?: ""))
                        result
                    }
                }
        if (localSongs.isEmpty()) return
        val tracks =
            connection
                .prepareStatement(
                    "SELECT track_id, title FROM ${YandexMusicTrack.TABLE_NAME} " +
                        "WHERE album_id = ? AND local_song_id IS NULL ORDER BY track_id",
                ).use { ps ->
                    ps.setLong(1, yandexAlbumId)
                    ps.executeQuery().use { rs ->
                        val result = mutableListOf<Pair<Long, String>>()
                        while (rs.next()) result.add(rs.getLong("track_id") to (rs.getString("title") ?: ""))
                        result
                    }
                }
        for ((trackId, title) in tracks) {
            val songId = chooseUniqueLocalMatch(title, localSongs) ?: continue
            connection
                .prepareStatement(
                    "UPDATE ${YandexMusicTrack.TABLE_NAME} SET local_song_id = ? " +
                        "WHERE track_id = ? AND local_song_id IS NULL",
                ).use { ps ->
                    ps.setLong(1, songId)
                    ps.setLong(2, trackId)
                    ps.executeUpdate()
                }
        }
    }

    /** Ручная привязка альбома (или замена существующей). */
    fun linkAlbum(
        authorId: Long,
        yandexAlbumId: Long,
        localAlbumId: Long,
    ): Boolean {
        val connection = database.getConnection() ?: return false
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            if (!localAlbumExists(connection, localAlbumId)) {
                connection.rollback()
                return false
            }
            val previousLocalAlbumId =
                connection
                    .prepareStatement(
                        "SELECT local_album_id FROM ${YandexMusicKnownAlbum.TABLE_NAME} " +
                            "WHERE author_id = ? AND album_id = ?",
                    ).use { ps ->
                        ps.setLong(1, authorId)
                        ps.setLong(2, yandexAlbumId)
                        ps.executeQuery().use { rs ->
                            if (rs.next()) rs.getObject(1)?.let { (it as Number).toLong() } else null
                        }
                    }
            val updated =
                connection
                    .prepareStatement(
                        "UPDATE ${YandexMusicKnownAlbum.TABLE_NAME} SET local_album_id = ? " +
                            "WHERE author_id = ? AND album_id = ?",
                    ).use { ps ->
                        ps.setLong(1, localAlbumId)
                        ps.setLong(2, authorId)
                        ps.setLong(3, yandexAlbumId)
                        ps.executeUpdate()
                    }
            if (updated == 0) {
                connection.rollback()
                return false
            }
            if (previousLocalAlbumId != null && previousLocalAlbumId != localAlbumId) {
                connection
                    .prepareStatement(
                        "UPDATE ${YandexMusicTrack.TABLE_NAME} SET local_song_id = NULL WHERE album_id = ?",
                    ).use { ps ->
                        ps.setLong(1, yandexAlbumId)
                        ps.executeUpdate()
                    }
            }
            autoLinkTracksForAlbum(connection, yandexAlbumId, localAlbumId)
            connection.commit()
            return true
        } catch (e: Exception) {
            runCatching { connection.rollback() }
            throw e
        } finally {
            runCatching { connection.autoCommit = previousAutoCommit }
        }
    }

    /** Ручная отвязка альбома; треки этого Яндекс-альбома также отвязываются. */
    fun unlinkAlbum(
        authorId: Long,
        yandexAlbumId: Long,
    ): Boolean {
        val connection = database.getConnection() ?: return false
        val previousAutoCommit = connection.autoCommit
        connection.autoCommit = false
        try {
            val updated =
                connection
                    .prepareStatement(
                        "UPDATE ${YandexMusicKnownAlbum.TABLE_NAME} SET local_album_id = NULL " +
                            "WHERE author_id = ? AND album_id = ?",
                    ).use { ps ->
                        ps.setLong(1, authorId)
                        ps.setLong(2, yandexAlbumId)
                        ps.executeUpdate()
                    }
            connection
                .prepareStatement(
                    "UPDATE ${YandexMusicTrack.TABLE_NAME} SET local_song_id = NULL WHERE album_id = ?",
                ).use { ps ->
                    ps.setLong(1, yandexAlbumId)
                    ps.executeUpdate()
                }
            connection.commit()
            return updated > 0
        } catch (e: Exception) {
            runCatching { connection.rollback() }
            throw e
        } finally {
            runCatching { connection.autoCommit = previousAutoCommit }
        }
    }

    /** Ручная привязка трека к песне каталога. */
    fun linkTrack(
        yandexTrackId: Long,
        localSongId: Long,
    ): Boolean {
        val connection = database.getConnection() ?: return false
        return try {
            val songExists =
                connection
                    .prepareStatement("SELECT 1 FROM tbl_songs WHERE id = ? LIMIT 1")
                    .use { ps ->
                        ps.setLong(1, localSongId)
                        ps.executeQuery().use { rs -> rs.next() }
                    }
            if (!songExists) return false
            connection
                .prepareStatement(
                    "UPDATE ${YandexMusicTrack.TABLE_NAME} SET local_song_id = ? WHERE track_id = ?",
                ).use { ps ->
                    ps.setLong(1, localSongId)
                    ps.setLong(2, yandexTrackId)
                    ps.executeUpdate() > 0
                }
        } catch (_: Exception) {
            false
        }
    }

    /** Ручная отвязка трека. */
    fun unlinkTrack(yandexTrackId: Long): Boolean {
        val connection = database.getConnection() ?: return false
        return try {
            connection
                .prepareStatement(
                    "UPDATE ${YandexMusicTrack.TABLE_NAME} SET local_song_id = NULL WHERE track_id = ?",
                ).use { ps ->
                    ps.setLong(1, yandexTrackId)
                    ps.executeUpdate() > 0
                }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Известные альбомы с состоянием привязки (для админки).
     */
    fun listKnownAlbums(authorId: Long?): List<YandexMusicKnownAlbumLinkRow> {
        val connection = database.getConnection() ?: return emptyList()
        val sql =
            "SELECT k.author_id, k.album_id, k.title, k.year, k.release_type, k.version, k.baseline, k.local_album_id, " +
                "a.author AS local_author, al.name AS local_album_name, " +
                "(SELECT count(*) FROM ${YandexMusicTrack.TABLE_NAME} t WHERE t.album_id = k.album_id " +
                "AND t.author_id = k.author_id AND t.status = 'DOWNLOADED') AS downloaded, " +
                "(SELECT count(*) FROM ${YandexMusicTrack.TABLE_NAME} t WHERE t.album_id = k.album_id " +
                "AND t.author_id = k.author_id AND t.local_song_id IS NOT NULL) AS linked_tracks " +
                "FROM ${YandexMusicKnownAlbum.TABLE_NAME} k " +
                "LEFT JOIN tbl_authors a ON a.id = k.author_id " +
                "LEFT JOIN tbl_albums al ON al.id = k.local_album_id " +
                (if (authorId != null) "WHERE k.author_id = ? " else "") +
                "ORDER BY k.year DESC, k.album_id DESC"
        return try {
            connection.prepareStatement(sql).use { ps ->
                if (authorId != null) ps.setLong(1, authorId)
                ps.executeQuery().use { rs ->
                    val result = mutableListOf<YandexMusicKnownAlbumLinkRow>()
                    while (rs.next()) {
                        result.add(
                            YandexMusicKnownAlbumLinkRow(
                                authorId = rs.getLong("author_id"),
                                yandexAlbumId = rs.getLong("album_id"),
                                title = rs.getString("title") ?: "",
                                year = rs.getInt("year"),
                                type = rs.getString("release_type") ?: "",
                                version = rs.getString("version") ?: "",
                                typeLabel =
                                    YandexMusicReleaseKind.label(
                                        rs.getString("release_type"),
                                        rs.getString("version"),
                                        rs.getString("title"),
                                    ),
                                baseline = rs.getBoolean("baseline"),
                                localAlbumId = rs.getObject("local_album_id")?.let { (it as Number).toLong() },
                                localAuthorName = rs.getString("local_author") ?: "",
                                localAlbumName = rs.getString("local_album_name") ?: "",
                                downloadedTracks = rs.getInt("downloaded"),
                                linkedTracks = rs.getInt("linked_tracks"),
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

    /** Зарегистрированные треки Яндекс-альбома с информацией о привязке. */
    fun listAlbumTracks(
        authorId: Long,
        yandexAlbumId: Long,
    ): List<YandexMusicTrackLinkRow> {
        val connection = database.getConnection() ?: return emptyList()
        val sql =
            "SELECT t.track_id, t.title, t.status, t.local_song_id, s.song_name AS local_song_name " +
                "FROM ${YandexMusicTrack.TABLE_NAME} t LEFT JOIN tbl_songs s ON s.id = t.local_song_id " +
                "WHERE t.album_id = ? AND t.author_id = ? ORDER BY t.track_id"
        return try {
            connection.prepareStatement(sql).use { ps ->
                ps.setLong(1, yandexAlbumId)
                ps.setLong(2, authorId)
                ps.executeQuery().use { rs ->
                    val result = mutableListOf<YandexMusicTrackLinkRow>()
                    while (rs.next()) {
                        result.add(
                            YandexMusicTrackLinkRow(
                                yandexTrackId = rs.getLong("track_id"),
                                title = rs.getString("title") ?: "",
                                status = rs.getString("status") ?: "",
                                localSongId = rs.getObject("local_song_id")?.let { (it as Number).toLong() },
                                localSongName = rs.getString("local_song_name") ?: "",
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

    /** Поиск локальных альбомов для ручной привязки. */
    fun searchLocalAlbums(
        query: String,
        authorId: Long?,
        limit: Int = 50,
    ): List<LocalAlbumOption> {
        val connection = database.getConnection() ?: return emptyList()
        val sql =
            "SELECT al.id, al.name, al.year, al.author_id, a.author AS author_name " +
                "FROM tbl_albums al LEFT JOIN tbl_authors a ON a.id = al.author_id " +
                "WHERE 1=1 " +
                (if (authorId != null) "AND al.author_id = ? " else "") +
                (if (query.isNotBlank()) "AND LOWER(al.name) LIKE ? " else "") +
                "ORDER BY al.year DESC, al.name LIMIT ?"
        return try {
            connection.prepareStatement(sql).use { ps ->
                var idx = 1
                if (authorId != null) ps.setLong(idx++, authorId)
                if (query.isNotBlank()) ps.setString(idx++, "%${query.lowercase()}%")
                ps.setInt(idx, limit.coerceIn(1, 200))
                ps.executeQuery().use { rs ->
                    val result = mutableListOf<LocalAlbumOption>()
                    while (rs.next()) {
                        result.add(
                            LocalAlbumOption(
                                id = rs.getLong("id"),
                                name = rs.getString("name") ?: "",
                                year = rs.getInt("year"),
                                authorId = rs.getLong("author_id"),
                                authorName = rs.getString("author_name") ?: "",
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

    /** Песни локального альбома для ручной привязки трека. */
    fun listLocalAlbumSongs(localAlbumId: Long): List<LocalSongOption> {
        val connection = database.getConnection() ?: return emptyList()
        return try {
            connection
                .prepareStatement("SELECT id, song_name, song_track FROM tbl_songs WHERE album_id = ? ORDER BY song_track NULLS LAST, id")
                .use { ps ->
                    ps.setLong(1, localAlbumId)
                    ps.executeQuery().use { rs ->
                        val result = mutableListOf<LocalSongOption>()
                        while (rs.next()) {
                            result.add(
                                LocalSongOption(
                                    id = rs.getLong("id"),
                                    name = rs.getString("song_name") ?: "",
                                    trackNumber = rs.getObject("song_track")?.let { (it as Number).toInt() } ?: 0,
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

    private fun queryLocalAlbums(
        connection: Connection,
        authorId: Long,
    ): List<LocalAlbumRow> =
        connection
            .prepareStatement("SELECT id, name, year FROM tbl_albums WHERE author_id = ? ORDER BY year, id")
            .use { ps ->
                ps.setLong(1, authorId)
                ps.executeQuery().use { rs ->
                    val result = mutableListOf<LocalAlbumRow>()
                    while (rs.next()) {
                        result.add(
                            LocalAlbumRow(
                                id = rs.getLong("id"),
                                name = rs.getString("name") ?: "",
                                year = rs.getInt("year"),
                            ),
                        )
                    }
                    result
                }
            }

    private fun localAlbumExists(
        connection: Connection,
        localAlbumId: Long,
    ): Boolean =
        connection
            .prepareStatement("SELECT 1 FROM tbl_albums WHERE id = ? LIMIT 1")
            .use { ps ->
                ps.setLong(1, localAlbumId)
                ps.executeQuery().use { rs -> rs.next() }
            }

    private data class KnownAlbumRow(
        val albumId: Long,
        val title: String,
        val year: Int,
        val releaseType: String,
        val version: String,
        val localAlbumId: Long?,
    )

    private data class LocalAlbumRow(
        val id: Long,
        val name: String,
        val year: Int,
    )
}

/** Строка known-альбома с состоянием привязки к каталогу. */
data class YandexMusicKnownAlbumLinkRow(
    val authorId: Long,
    val yandexAlbumId: Long,
    val title: String,
    val year: Int,
    val type: String = "",
    val version: String = "",
    val typeLabel: String = "",
    val baseline: Boolean,
    val localAlbumId: Long?,
    val localAuthorName: String,
    val localAlbumName: String,
    val downloadedTracks: Int,
    val linkedTracks: Int,
)

/** Строка зарегистрированного Яндекс-трека с состоянием привязки. */
data class YandexMusicTrackLinkRow(
    val yandexTrackId: Long,
    val title: String,
    val status: String,
    val localSongId: Long?,
    val localSongName: String,
)

/** Вариант локального альбома для ручной привязки. */
data class LocalAlbumOption(
    val id: Long,
    val name: String,
    val year: Int,
    val authorId: Long,
    val authorName: String,
)

/** Вариант локальной песни для ручной привязки трека. */
data class LocalSongOption(
    val id: Long,
    val name: String,
    val trackNumber: Int,
)
