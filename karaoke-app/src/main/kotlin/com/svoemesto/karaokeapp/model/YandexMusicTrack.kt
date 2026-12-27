package com.svoemesto.karaokeapp.model

import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.WORKING_DATABASE
import com.svoemesto.karaokeapp.services.KSS_APP
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.SAC_APP
import com.svoemesto.karaokeapp.services.StorageApiClient
import java.io.Serializable
import java.sql.ResultSet
import java.sql.Timestamp

/**
 * Реестр трека Яндекс.Музыки (спека 800, KARAOKE-480, FR-021/FR-025).
 *
 * Таблица `tbl_yandex_music_tracks` (миграция `deploy/karaoke-db/62_yandex_music.sql`).
 * `track_id` UNIQUE — глобальный дедуп (один итоговый файл на `track.id`).
 * Статус `DOWNLOADING` — активный claim процесса `processId` (`claimedAt`): это НЕ
 * успешная загрузка. После результата статус становится `DOWNLOADED`/`SKIPPED`/`ERROR`,
 * claim-поля сбрасываются (`processId = 0`, `claimedAt = null`).
 *
 * Локальная таблица админ-машины, в `SyncRegistry` не входит.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicTrack(
    override val database: KaraokeConnection = WORKING_DATABASE,
    override val storageService: KaraokeStorageService = KSS_APP,
    override val storageApiClient: StorageApiClient = SAC_APP,
) : Serializable,
    Comparable<YandexMusicTrack>,
    KaraokeDbTable {
    override fun getTableName() = TABLE_NAME

    @KaraokeDbTableField(name = "id", isId = true)
    override var id: Long = 0

    @KaraokeDbTableField(name = "track_id")
    var trackId: Long = 0

    @KaraokeDbTableField(name = "album_id")
    var albumId: Long = 0

    @KaraokeDbTableField(name = "author_id")
    var authorId: Long = 0

    @KaraokeDbTableField(name = "title")
    var title: String = ""

    @KaraokeDbTableField(name = "file_path")
    var filePath: String = ""

    @KaraokeDbTableField(name = "status")
    var status: String = DOWNLOADING

    @KaraokeDbTableField(name = "reason")
    var reason: String? = null

    @KaraokeDbTableField(name = "codec")
    var codec: String = ""

    @KaraokeDbTableField(name = "file_size")
    var fileSize: Long = 0

    @KaraokeDbTableField(name = "downloaded_at")
    var downloadedAt: Timestamp? = null

    @KaraokeDbTableField(name = "updated_at")
    var updatedAt: Timestamp = Timestamp(System.currentTimeMillis())

    @KaraokeDbTableField(name = "process_id")
    var processId: Long = 0

    @KaraokeDbTableField(name = "claimed_at")
    var claimedAt: Timestamp? = null

    /**
     * Локальный трек каталога, соответствующий этому `track.id` Яндекса.
     *
     * `null` — нормальное состояние: трек уже скачан, но ещё не добавлен/не привязан
     * к каталогу (или отсутствует в базе). Связь односторонняя (Яндекс → каталог).
     */
    @KaraokeDbTableField(name = "local_song_id")
    var localSongId: Long? = null

    override fun compareTo(other: YandexMusicTrack): Int = compareValuesBy(this, other, { it.trackId })

    override fun toDTO(): KaraokeDbTableDto =
        YandexMusicTrackDto(
            id = id,
            trackId = trackId,
            albumId = albumId,
            authorId = authorId,
            title = title,
            filePath = filePath,
            status = status,
            reason = reason,
            codec = codec,
            fileSize = fileSize,
            downloadedAt = downloadedAt?.toString(),
            updatedAt = updatedAt.toString(),
            processId = processId,
            claimedAt = claimedAt?.toString(),
            localSongId = localSongId,
        )

    companion object {
        const val TABLE_NAME = "tbl_yandex_music_tracks"
        const val DOWNLOADING = "DOWNLOADING"
        const val DOWNLOADED = "DOWNLOADED"
        const val SKIPPED = "SKIPPED"
        const val ERROR = "ERROR"

        fun findByTrackId(
            trackId: Long,
            database: KaraokeConnection = WORKING_DATABASE,
            storageService: KaraokeStorageService = KSS_APP,
            storageApiClient: StorageApiClient = SAC_APP,
        ): YandexMusicTrack? {
            val connection = database.getConnection() ?: return null
            return try {
                connection
                    .prepareStatement("SELECT * FROM $TABLE_NAME WHERE track_id = ? LIMIT 1")
                    .use { ps ->
                        ps.setLong(1, trackId)
                        ps.executeQuery().use { rs ->
                            if (rs.next()) fromResultSet(rs, database, storageService, storageApiClient) else null
                        }
                    }
            } catch (e: Exception) {
                null
            }
        }

        fun listByAlbum(
            albumId: Long,
            database: KaraokeConnection = WORKING_DATABASE,
            storageService: KaraokeStorageService = KSS_APP,
            storageApiClient: StorageApiClient = SAC_APP,
        ): List<YandexMusicTrack> {
            val connection = database.getConnection() ?: return emptyList()
            return try {
                connection
                    .prepareStatement("SELECT * FROM $TABLE_NAME WHERE album_id = ? ORDER BY track_id")
                    .use { ps ->
                        ps.setLong(1, albumId)
                        ps.executeQuery().use { rs ->
                            val result = mutableListOf<YandexMusicTrack>()
                            while (rs.next()) result.add(fromResultSet(rs, database, storageService, storageApiClient))
                            result
                        }
                    }
            } catch (e: Exception) {
                emptyList()
            }
        }

        fun countByAlbum(
            albumId: Long,
            database: KaraokeConnection = WORKING_DATABASE,
        ): Map<String, Int> {
            val connection = database.getConnection() ?: return emptyMap()
            return try {
                connection
                    .prepareStatement("SELECT status, count(*) AS cnt FROM $TABLE_NAME WHERE album_id = ? GROUP BY status")
                    .use { ps ->
                        ps.setLong(1, albumId)
                        ps.executeQuery().use { rs ->
                            val result = mutableMapOf<String, Int>()
                            while (rs.next()) result[rs.getString("status")] = rs.getInt("cnt")
                            result
                        }
                    }
            } catch (e: Exception) {
                emptyMap()
            }
        }

        private fun fromResultSet(
            rs: ResultSet,
            database: KaraokeConnection,
            storageService: KaraokeStorageService = KSS_APP,
            storageApiClient: StorageApiClient = SAC_APP,
        ): YandexMusicTrack {
            val e = YandexMusicTrack(database, storageService, storageApiClient)
            e.id = rs.getLong("id")
            e.trackId = rs.getLong("track_id")
            e.albumId = rs.getLong("album_id")
            e.authorId = rs.getLong("author_id")
            e.title = rs.getString("title") ?: ""
            e.filePath = rs.getString("file_path") ?: ""
            e.status = rs.getString("status") ?: DOWNLOADING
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

/**
 * DTO трека реестра Яндекс.Музыки.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicTrackDto(
    val id: Long = 0,
    val trackId: Long = 0,
    val albumId: Long = 0,
    val authorId: Long = 0,
    val title: String = "",
    val filePath: String = "",
    val status: String = YandexMusicTrack.DOWNLOADING,
    val reason: String? = null,
    val codec: String = "",
    val fileSize: Long = 0,
    val downloadedAt: String? = null,
    val updatedAt: String = "",
    val processId: Long = 0,
    val claimedAt: String? = null,
    val localSongId: Long? = null,
) : Serializable,
    KaraokeDbTableDto {
    override fun fromDto(database: KaraokeConnection): KaraokeDbTable {
        val e = YandexMusicTrack(database = database)
        e.id = id
        e.trackId = trackId
        e.albumId = albumId
        e.authorId = authorId
        e.title = title
        e.filePath = filePath
        e.status = status
        e.reason = reason
        e.codec = codec
        e.fileSize = fileSize
        e.downloadedAt =
            downloadedAt
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Timestamp.valueOf(it) }.getOrNull() }
        updatedAt
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { Timestamp.valueOf(it) }.getOrNull() }
            ?.let { e.updatedAt = it }
        e.processId = processId
        e.claimedAt =
            claimedAt
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { Timestamp.valueOf(it) }.getOrNull() }
        e.localSongId = localSongId
        return e
    }
}
