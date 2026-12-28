package com.svoemesto.karaokeapp.model

import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.WORKING_DATABASE
import com.svoemesto.karaokeapp.services.KSS_APP
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.SAC_APP
import com.svoemesto.karaokeapp.services.StorageApiClient
import java.io.Serializable
import java.sql.Timestamp

/**
 * Известный альбом исполнителя Яндекс.Музыки (спека 800, KARAOKE-480, FR-006/FR-008).
 *
 * Таблица `tbl_yandex_music_known_albums` (миграция `deploy/karaoke-db/62_yandex_music.sql`).
 * Хранит множество `album.id` по авторам: основа определения новизны и baseline (FR-007).
 * Локальная таблица админ-машины, в `SyncRegistry` не входит.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicKnownAlbum(
    override val database: KaraokeConnection = WORKING_DATABASE,
    override val storageService: KaraokeStorageService = KSS_APP,
    override val storageApiClient: StorageApiClient = SAC_APP,
) : Serializable,
    Comparable<YandexMusicKnownAlbum>,
    KaraokeDbTable {
    override fun getTableName() = TABLE_NAME

    @KaraokeDbTableField(name = "id", isId = true)
    override var id: Long = 0

    @KaraokeDbTableField(name = "author_id")
    var authorId: Long = 0

    @KaraokeDbTableField(name = "album_id")
    var albumId: Long = 0

    @KaraokeDbTableField(name = "title")
    var title: String = ""

    @KaraokeDbTableField(name = "year")
    var year: Int = 0

    @KaraokeDbTableField(name = "release_date")
    var releaseDate: Timestamp? = null

    @KaraokeDbTableField(name = "meta_type")
    var metaType: String = "music"

    /** Тип релиза из metadata API (`single`, `compilation`, `live` и т.п.). */
    @KaraokeDbTableField(name = "release_type")
    var releaseType: String = ""

    /** Подзаголовок/версия альбома из metadata API (например, `Live`, `Remix`). */
    @KaraokeDbTableField(name = "version")
    var version: String = ""

    @KaraokeDbTableField(name = "baseline")
    var baseline: Boolean = false

    @KaraokeDbTableField(name = "discovered_at")
    var discoveredAt: Timestamp = Timestamp(System.currentTimeMillis())

    @KaraokeDbTableField(name = "last_seen_at")
    var lastSeenAt: Timestamp = Timestamp(System.currentTimeMillis())

    /**
     * Локальный альбом каталога, соответствующий этому `album.id` Яндекса.
     *
     * `null` — нормальное состояние: альбома нет в базе или связь ещё не установлена.
     * Связь односторонняя (Яндекс → каталог), в `tbl_albums` Яндекс-полей нет.
     */
    @KaraokeDbTableField(name = "local_album_id")
    var localAlbumId: Long? = null

    override fun compareTo(other: YandexMusicKnownAlbum): Int = compareValuesBy(this, other, { it.authorId }, { it.albumId })

    override fun toDTO(): KaraokeDbTableDto =
        YandexMusicKnownAlbumDto(
            id = id,
            authorId = authorId,
            albumId = albumId,
            title = title,
            year = year,
            releaseDate = releaseDate?.toString(),
            metaType = metaType,
            type = releaseType,
            version = version,
            baseline = baseline,
            discoveredAt = discoveredAt.toString(),
            lastSeenAt = lastSeenAt.toString(),
            localAlbumId = localAlbumId,
        )

    companion object {
        const val TABLE_NAME = "tbl_yandex_music_known_albums"

        /**
         * Известные альбомы автора.
         *
         * @return список (пустой при отсутствии БД/таблицы — вызывающий отличает baseline по пустому списку).
         */
        fun listByAuthor(
            authorId: Long,
            database: KaraokeConnection = WORKING_DATABASE,
            storageService: KaraokeStorageService = KSS_APP,
            storageApiClient: StorageApiClient = SAC_APP,
        ): List<YandexMusicKnownAlbum> {
            val connection = database.getConnection() ?: return emptyList()
            return try {
                connection
                    .prepareStatement("SELECT * FROM $TABLE_NAME WHERE author_id = ? ORDER BY album_id")
                    .use { ps ->
                        ps.setLong(1, authorId)
                        ps.executeQuery().use { rs ->
                            val result = mutableListOf<YandexMusicKnownAlbum>()
                            while (rs.next()) {
                                result.add(fromResultSet(rs, database, storageService, storageApiClient))
                            }
                            result
                        }
                    }
            } catch (e: Exception) {
                emptyList()
            }
        }

        fun findByAuthorAndAlbum(
            authorId: Long,
            albumId: Long,
            database: KaraokeConnection = WORKING_DATABASE,
        ): YandexMusicKnownAlbum? {
            val connection = database.getConnection() ?: return null
            return try {
                connection
                    .prepareStatement("SELECT * FROM $TABLE_NAME WHERE author_id = ? AND album_id = ? LIMIT 1")
                    .use { ps ->
                        ps.setLong(1, authorId)
                        ps.setLong(2, albumId)
                        ps.executeQuery().use { rs ->
                            if (rs.next()) fromResultSet(rs, database) else null
                        }
                    }
            } catch (e: Exception) {
                null
            }
        }

        /**
         * Найти запись known-альбома по `album.id` Яндекса (без привязки к локальному автору).
         *
         * @return запись или `null`, если альбом ещё не встречался.
         */
        fun findByAlbumId(
            albumId: Long,
            database: KaraokeConnection = WORKING_DATABASE,
            storageService: KaraokeStorageService = KSS_APP,
            storageApiClient: StorageApiClient = SAC_APP,
        ): YandexMusicKnownAlbum? {
            val connection = database.getConnection() ?: return null
            return try {
                connection
                    .prepareStatement("SELECT * FROM $TABLE_NAME WHERE album_id = ? ORDER BY id LIMIT 1")
                    .use { ps ->
                        ps.setLong(1, albumId)
                        ps.executeQuery().use { rs ->
                            if (rs.next()) fromResultSet(rs, database, storageService, storageApiClient) else null
                        }
                    }
            } catch (e: Exception) {
                null
            }
        }

        /**
         * Upsert известного альбома (используется внутри транзакции обнаружения под author/album lock).
         * Конфликт по `(author_id, album_id)` обновляет title/year/last_seen_at.
         */
        fun upsert(
            connection: java.sql.Connection,
            authorId: Long,
            albumId: Long,
            title: String,
            year: Int,
            releaseDate: Timestamp?,
            metaType: String,
            releaseType: String = "",
            version: String = "",
            baseline: Boolean,
            database: KaraokeConnection = WORKING_DATABASE,
        ) {
            val sql =
                "INSERT INTO $TABLE_NAME (author_id, album_id, title, year, release_date, meta_type, release_type, version, baseline, discovered_at, last_seen_at) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, now(), now()) " +
                    "ON CONFLICT (author_id, album_id) DO UPDATE SET title = EXCLUDED.title, year = EXCLUDED.year, " +
                    "release_date = EXCLUDED.release_date, meta_type = EXCLUDED.meta_type, " +
                    "release_type = EXCLUDED.release_type, version = EXCLUDED.version, last_seen_at = now()"
            connection.prepareStatement(sql).use { ps ->
                ps.setLong(1, authorId)
                ps.setLong(2, albumId)
                ps.setString(3, title)
                ps.setInt(4, year)
                if (releaseDate != null) ps.setTimestamp(5, releaseDate) else ps.setNull(5, java.sql.Types.TIMESTAMP)
                ps.setString(6, metaType)
                ps.setString(7, releaseType)
                ps.setString(8, version)
                ps.setBoolean(9, baseline)
                ps.executeUpdate()
            }
        }

        private fun fromResultSet(
            rs: java.sql.ResultSet,
            database: KaraokeConnection,
            storageService: KaraokeStorageService = KSS_APP,
            storageApiClient: StorageApiClient = SAC_APP,
        ): YandexMusicKnownAlbum {
            val e = YandexMusicKnownAlbum(database, storageService, storageApiClient)
            e.id = rs.getLong("id")
            e.authorId = rs.getLong("author_id")
            e.albumId = rs.getLong("album_id")
            e.title = rs.getString("title") ?: ""
            e.year = rs.getInt("year")
            e.releaseDate = rs.getTimestamp("release_date")
            e.metaType = rs.getString("meta_type") ?: "music"
            e.releaseType = rs.getString("release_type") ?: ""
            e.version = rs.getString("version") ?: ""
            e.baseline = rs.getBoolean("baseline")
            e.discoveredAt = rs.getTimestamp("discovered_at") ?: Timestamp(System.currentTimeMillis())
            e.lastSeenAt = rs.getTimestamp("last_seen_at") ?: Timestamp(System.currentTimeMillis())
            e.localAlbumId = rs.getObject("local_album_id")?.let { (it as Number).toLong() }
            return e
        }
    }
}

/**
 * DTO известного альбома.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicKnownAlbumDto(
    val id: Long = 0,
    val authorId: Long = 0,
    val albumId: Long = 0,
    val title: String = "",
    val year: Int = 0,
    val releaseDate: String? = null,
    val metaType: String = "music",
    val type: String = "",
    val version: String = "",
    val baseline: Boolean = false,
    val discoveredAt: String = "",
    val lastSeenAt: String = "",
    val localAlbumId: Long? = null,
) : Serializable,
    KaraokeDbTableDto {
    override fun fromDto(database: KaraokeConnection): KaraokeDbTable {
        val e = YandexMusicKnownAlbum(database = database)
        e.id = id
        e.authorId = authorId
        e.albumId = albumId
        e.title = title
        e.year = year
        e.releaseDate =
            releaseDate
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Timestamp.valueOf(it) }.getOrNull() }
        e.metaType = metaType
        e.releaseType = type
        e.version = version
        e.baseline = baseline
        discoveredAt
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { Timestamp.valueOf(it) }.getOrNull() }
            ?.let { e.discoveredAt = it }
        lastSeenAt
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { Timestamp.valueOf(it) }.getOrNull() }
            ?.let { e.lastSeenAt = it }
        e.localAlbumId = localAlbumId
        return e
    }
}
