package com.svoemesto.karaokeapp.model

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.WORKING_DATABASE
import com.svoemesto.karaokeapp.cropCenterSquareAndResize
import com.svoemesto.karaokeapp.model.KaraokeDbTable.Companion.getListHashes
import com.svoemesto.karaokeapp.runCommand
import com.svoemesto.karaokeapp.services.KSS_APP
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.SAC_APP
import com.svoemesto.karaokeapp.services.StorageApiClient
import java.awt.image.BufferedImage
import java.io.File
import java.io.Serializable
import java.sql.SQLException
import javax.imageio.ImageIO
import org.slf4j.LoggerFactory
import com.svoemesto.karaokeapp.AppLog

/**
 * Сущность «Альбом» — отдельная таблица `tbl_albums` (один автор — много альбомов,
 * один альбом — много песен через `Song.albumId`).
 *
 * Содержит:
 * - `id`, `authorId` (FK на `tbl_authors.id`, `ON DELETE RESTRICT`).
 * - `year`, `name` — год выпуска и название.
 * - `albumType` — тип альбома, хранится как `AlbumType.dbValue` (строка); типизированный доступ
 *   через [albumTypeEnum] (reflection-слой `KaraokeDbTable` не поддерживает enum-поля напрямую —
 *   только скалярные типы, см. `KaraokeDbTable.kt`).
 * - `sortOrder` — порядок отображения альбомов автора, сквозной (не привязан к году), меньше = раньше.
 *   Переупорядочивается драг-дропом в модалке "Альбомы автора" (webvue3, компонент Authors).
 *
 * Синхронизируется LOCAL↔SERVER через `GenericKaraokeDbTableSyncTarget<Album>` (`key = "albums"`).
 *
 * @see archive/docs/features/dual-db-sync.md
 * @see specs/011-album-song-rename/data-model.md
 */
@JsonIgnoreProperties(value = ["database", "sqlToInsert"])
class Album(
    override val database: KaraokeConnection = WORKING_DATABASE,
    override val storageService: KaraokeStorageService = KSS_APP,
    override val storageApiClient: StorageApiClient = SAC_APP,
) : Serializable,
    Comparable<Album>,
    KaraokeDbTable {
    override fun getTableName() = TABLE_NAME

    @KaraokeDbTableField(name = "id", isId = true)
    override var id: Long = 0

    @KaraokeDbTableField(name = "author_id")
    var authorId: Long = 0

    @KaraokeDbTableField(name = "year")
    var year: Int = 0

    @KaraokeDbTableField(name = "name")
    var name: String = ""

    @KaraokeDbTableField(name = "album_type")
    var albumType: String = AlbumType.STUDIO.dbValue

    @KaraokeDbTableField(name = "sort_order")
    var sortOrder: Int = 0

    /** Краткий текст-факт об альбоме (без разметки/выделения), показывается в тултипе на Закромах. */
    @KaraokeDbTableField(name = "description")
    var description: String = ""

    /** Короткая пометка после названия альбома на Закромах (напр. "Remastered 2018"). */
    @KaraokeDbTableField(name = "short_description")
    var shortDescription: String = ""

    /** Предупреждение, показываемое красным над названием альбома на Закромах. */
    @KaraokeDbTableField(name = "warning")
    var warning: String = ""

    /**
     * Общее кол-во песен альбома. Поддерживается SQL-триггером
     * `trg_tbl_songs_update_album_counts` (миграция `49_albums_song_counts.sql`)
     * атомарно при INSERT/UPDATE/DELETE в `tbl_songs`. Не редактировать вручную.
     * @see specs/286-author-song-counts-cache (прецедент для tbl_authors)
     * @see specs/356-zakroma-albums-by-author (FR-006, FR-007)
     */
    @KaraokeDbTableField(name = "total_song_count")
    var totalSongCount: Long = 0

    /**
     * Кол-во песен альбома с `id_status >= 6` (APPROVED, см.
     * `knowledge/domains/catalog/components/dictionaries.md`). Поддерживается
     * SQL-триггером `trg_tbl_songs_update_album_counts` атомарно.
     * @see specs/286-author-song-counts-cache
     * @see specs/356-zakroma-albums-by-author
     */
    @KaraokeDbTableField(name = "ready_song_count")
    var readySongCount: Long = 0

    var albumTypeEnum: AlbumType
        get() = AlbumType.fromDb(albumType)
        set(value) {
            albumType = value.dbValue
        }

    override fun compareTo(other: Album): Int =
        compareValuesBy(this, other, { it.authorId }, { it.sortOrder }, { it.year }, { it.name })

    override fun toDTO(): AlbumDTO {
        // Превью автора/альбома ищутся в tbl_pictures по имени — тот же паттерн, что и
        // Author.toDTO() (по имени автора) и Zakroma.kt (по "$author - $year - $name" для
        // альбома). Пустое имя автора (не должно случаться при корректном authorId) — без превью.
        val author = Author.getAuthorById(authorId, database, storageService, storageApiClient)
        val authorName = author?.author ?: ""
        val authorPicture =
            authorName
                .takeIf { it.isNotEmpty() }
                ?.let { Pictures.getPictureByName(name = it, database = database, storageService = storageService, storageApiClient = storageApiClient) }
        val albumPicture =
            authorName
                .takeIf { it.isNotEmpty() }
                ?.let {
                    Pictures.getPictureByName(
                        name = "$it - $year - $name",
                        database = database,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    )
                }
        return AlbumDTO(
            id = id,
            authorId = authorId,
            authorName = authorName,
            year = year,
            name = name,
            albumType = albumType,
            sortOrder = sortOrder,
            description = description,
            shortDescription = shortDescription,
            warning = warning,
            authorPictureId = authorPicture?.id ?: 0,
            authorPicturePreviewUrl = authorPicture?.toDTO()?.previewUrl ?: "",
            albumPictureId = albumPicture?.id ?: 0,
            albumPicturePreviewUrl = albumPicture?.toDTO()?.previewUrl ?: "",
        )
    }

    companion object {
        /** Категория логов (KARAOKE-387). */
        const val CATEGORY = "com.svoemesto.karaokeapp.model.Album"

        const val TABLE_NAME = "tbl_albums"

        /**
         * Логгер по конвенции ADR local-0005 (SLF4J, не println).
         *
         * BR-184 (аудит #336): нужен для create-or-get путей — сбой чтения справочника
         * авторов теперь логируется и НЕ приводит к созданию дубликата автора.
         */
        private val log = LoggerFactory.getLogger(Album::class.java)

        /**
         * Облегчённая версия [Album.toDTO] для потребителей, которым НЕ нужны денормализованные
         * автор/картинки/счётчик песен — только сырые поля альбома (id/authorId/year/name/...).
         * Используется пикером «Альбом (ссылка)» в `SongEdit.vue` (нужны только id/authorId/year/
         * name для клиентской фильтрации по автору и подписи в `<option>`). Ни одного
         * дополнительного запроса к БД, в отличие от [toDigestDTOs].
         */
        fun toLiteDTOs(albums: List<Album>): List<AlbumDTO> =
            albums.map { album ->
                AlbumDTO(
                    id = album.id,
                    authorId = album.authorId,
                    year = album.year,
                    name = album.name,
                    albumType = album.albumType,
                    sortOrder = album.sortOrder,
                    description = album.description,
                    shortDescription = album.shortDescription,
                    warning = album.warning,
                )
            }

        /**
         * Пакетная версия [Album.toDTO] для дайджест-эндпоинтов (`apisAlbumsDigest`) — избегает
         * N+1. Обычный `toDTO()` делает до 3 отдельных запросов НА КАЖДЫЙ альбом (автор по id +
         * 2 картинки по имени); на 2000+ альбомах это тысячи запросов и десятки секунд (упавший
         * в проде дайджест-пикер «Альбом (ссылка)» в SongEdit — 504 Gateway Timeout). Здесь автор
         * и картинки грузятся пакетно (`WHERE id IN (..)` / `WHERE picture_name IN (..)`), не в
         * цикле — Constitution Principle II.
         */
        fun toDigestDTOs(
            albums: List<Album>,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): List<AlbumDTO> {
            if (albums.isEmpty()) return emptyList()
            val authorsById =
                Author.getAuthorsByIds(albums.map { it.authorId }.distinct(), database, storageService, storageApiClient)
            val pictureNames = mutableSetOf<String>()
            albums.forEach { album ->
                val authorName = authorsById[album.authorId]?.author ?: ""
                if (authorName.isNotEmpty()) {
                    pictureNames += authorName
                    pictureNames += "$authorName - ${album.year} - ${album.name}"
                }
            }
            val picturesByName = Pictures.getPicturesByNames(pictureNames.toList(), database, storageService, storageApiClient)
            return albums.map { album ->
                val authorName = authorsById[album.authorId]?.author ?: ""
                val authorPicture = picturesByName[authorName]
                val albumPicture = picturesByName["$authorName - ${album.year} - ${album.name}"]
                AlbumDTO(
                    id = album.id,
                    authorId = album.authorId,
                    authorName = authorName,
                    year = album.year,
                    name = album.name,
                    albumType = album.albumType,
                    sortOrder = album.sortOrder,
                    description = album.description,
                    shortDescription = album.shortDescription,
                    warning = album.warning,
                    authorPictureId = authorPicture?.id ?: 0,
                    authorPicturePreviewUrl = authorPicture?.previewUrl() ?: "",
                    albumPictureId = albumPicture?.id ?: 0,
                    albumPicturePreviewUrl = albumPicture?.previewUrl() ?: "",
                )
            }
        }

        @Suppress("unused")
        fun listHashes(
            database: KaraokeConnection,
            whereText: String = "",
        ): List<RecordHash>? = getListHashes(tableName = TABLE_NAME, database = database, whereText = whereText)

        /**
         * `WHERE`-условие с параметрами (BR-237): `id`/`author_id`/`year` приводятся
         * к `Long`, строковые значения (`name`, `name_search`) и `album_type`
         * биндятся через `?`. `album_type` дополнительно проходит белый список
         * [AlbumType] — неизвестное значение даёт `1=0` (пустая выборка), как и
         * раньше, когда оно не совпадало ни с одной строкой.
         */
        private fun getWhereList(whereArgs: Map<String, String>): SqlWhere {
            val where = SqlWhereBuilder()
            if (whereArgs.containsKey("id")) {
                val id = whereArgs["id"]?.trim()?.toLongOrNull()
                if (id == null) where.none() else where.add("id = ?", id)
            }
            if (whereArgs.containsKey("author_id")) {
                val authorId = whereArgs["author_id"]?.trim()?.toLongOrNull()
                if (authorId == null) where.none() else where.add("author_id = ?", authorId)
            }
            if (whereArgs.containsKey("year")) {
                val year = whereArgs["year"]?.trim()?.toLongOrNull()
                if (year == null) where.none() else where.add("year = ?", year)
            }
            if (whereArgs.containsKey("name")) where.add("name = ?", whereArgs["name"])
            // Частичный поиск по названию для UI-фильтра (в отличие от точного "name" выше,
            // используемого getAlbumByAuthorYearName/findOrCreateForSongImport — их менять нельзя).
            if (whereArgs.containsKey("name_search")) {
                where.add("LOWER(name) LIKE ?", "%${whereArgs["name_search"]?.lowercase()}%")
            }
            if (whereArgs.containsKey("album_type")) {
                val albumType = AlbumType.entries.find { it.dbValue == whereArgs["album_type"] }
                if (albumType == null) where.none() else where.add("album_type = ?", albumType.dbValue)
            }
            return where.build()
        }

        fun loadList(
            whereArgs: Map<String, String>,
            limit: Int = 0,
            offset: Int = 0,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
            ignoreUseInList: Boolean = true,
        ): List<Album> =
            KaraokeDbTable
                .loadList(
                    clazz = Album::class,
                    tableName = TABLE_NAME,
                    where = getWhereList(whereArgs),
                    limit = limit,
                    offset = offset,
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    ignoreUseInList = ignoreUseInList,
                ).map { it as Album }

        fun delete(
            id: Long,
            database: KaraokeConnection,
        ): Boolean =
            KaraokeDbTable.delete(
                tableName = TABLE_NAME,
                id = id,
                database = database,
            )

        fun createNewAlbum(
            newAlbum: Album,
            database: KaraokeConnection,
        ): Album? =
            (
                KaraokeDbTable.createDbInstance(
                    entity = newAlbum,
                    database = database,
                ) as? Album?
            )

        fun getAlbumById(
            id: Long,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): Album? =
            KaraokeDbTable.loadById(
                clazz = Album::class,
                tableName = TABLE_NAME,
                id = id,
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) as? Album?

        /**
         * Пакетная версия [getAlbumById] — `WHERE id IN (...)` одним запросом, не по одному
         * id в цикле (Constitution Principle II).
         *
         * Используется в [Zakroma.buildFromSongs] (Pass 186, фича ускорения Закромов) — раньше
         * для каждого альбома автора делался отдельный SQL, что давало N+1 запросов на странице
         * крупного автора (например, 30 альбомов → 30 SQL).
         *
         * @param ids список ID альбомов из `tbl_songs.album_id`; null-элементы игнорируются;
         *              дубликаты дедуплицируются.
         * @param database соединение с БД (см. Constitution II: только [KaraokeConnection]).
         * @param storageService сервис MinIO (lazy).
         * @param storageApiClient клиент MinIO API (lazy).
         * @return `Map<id, Album>` для O(1) lookup по id; если альбома с таким id нет —
         *         отсутствует в Map. Порядок НЕ сохраняется.
         * @see archive/docs/features/zakroma-stream-progress.md
         */
        fun getAlbumsByIds(
            ids: List<Long>,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): Map<Long, Album> =
            KaraokeDbTable
                .loadByIds(
                    clazz = Album::class,
                    tableName = TABLE_NAME,
                    ids = ids,
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                ).filterIsInstance<Album>()
                .associateBy { it.id }

        /**
         * Батч-подсчёт количества песен по списку album_id.
         * Один SQL-запрос с `album_id = ANY(?)` + `GROUP BY album_id` (см. [AlbumBackfill]
         * — тот же паттерн setArray/createArrayOf). Используется в [apisAlbumsDigest] для
         * денормализации `AlbumDTO.songsCount` (UI-таблица "Альбомы" в webvue3).
         *
         * @return map albumId -> songsCount; альбомы без песен в map не попадают
         * (потребитель должен дефолтить на 0 — см. ApiController).
         */
        fun countSongsByAlbumIds(
            ids: List<Long>,
            database: KaraokeConnection,
        ): Map<Long, Int> {
            if (ids.isEmpty()) return emptyMap()
            val connection = database.getConnection() ?: return emptyMap()
            val result = mutableMapOf<Long, Int>()
            val sql = "SELECT album_id, COUNT(*) AS cnt FROM tbl_songs WHERE album_id = ANY(?) GROUP BY album_id"
            connection.prepareStatement(sql).use { ps ->
                ps.setArray(1, connection.createArrayOf("bigint", ids.toTypedArray()))
                val rs = ps.executeQuery()
                while (rs.next()) {
                    val albumId = rs.getLong("album_id")
                    if (!rs.wasNull()) {
                        result[albumId] = rs.getInt("cnt")
                    }
                }
            }
            return result
        }

        /**
         * Возвращает id «репрезентативной» песни альбома — песни с минимальным id в этом альбоме.
         * `null`, если у альбома нет песен.
         *
         * Используется в админском компоненте `webvue3/src/components/Albums/AlbumsTable.vue`
         * для контекста [AlbumCoverModal]: модалка привязана к конкретной песне через
         * `currentSongId` (нужен [Song.rootFolder] для чтения/записи `LogoAlbum.png`).
         * Возвращаемый id — это «репрезентативная» песня альбома, через которую модалка
         * получает доступ к обложке. Никак не модифицирует данные.
         *
         * **Замечание:** в [Song] есть in-memory поле [Song.firstSongInAlbum] (Boolean), но
         * оно **не сохраняется в БД** (нет колонки «first_song_in_album» в «tbl_songs» —
         * см. миграции в «deploy/karaoke-db/», нет упоминания в [Song.getSqlToInsert]).
         * Поэтому «семантический» вариант `WHERE first_song_in_album = TRUE` невозможен —
         * используем `MIN(id)` как единственный стабильный критерий.
         *
         * @return id песни альбома или `null`, если у альбома нет ни одной песни
         * @see specs/014-album-cell-album-cover-modal/contracts/api.md
         */
        fun getFirstSongId(
            albumId: Long,
            database: KaraokeConnection,
        ): Long? {
            val connection = database.getConnection() ?: return null

            // Репрезентативная песня альбома — с минимальным id. Это стабильный
            // критерий, не зависящий от того, выставлен ли first_song_in_album (который
            // сейчас не сохраняется в БД — см. KDoc).
            val sql =
                """
                SELECT id FROM tbl_songs
                WHERE album_id = ?
                ORDER BY id
                LIMIT 1
                """.trimIndent()
            connection.prepareStatement(sql).use { ps ->
                ps.setLong(1, albumId)
                val rs = ps.executeQuery()
                if (rs.next()) {
                    val id = rs.getLong("id")
                    if (!rs.wasNull()) return id
                }
            }

            return null
        }

        /**
         * Переупорядочить альбомы (например, после drag-and-drop в модалке "Альбомы автора"):
         * `orderedIds` — id альбомов в желаемом порядке отображения (сквозном, не по годам),
         * каждому присваивается `sortOrder` = его индекс в списке. Альбомы, чей `sortOrder` уже
         * совпадает с целевым, не пересохраняются. Id, не найденные в БД, молча пропускаются.
         */
        fun reorderAlbums(
            orderedIds: List<Long>,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ) {
            val albumsById = getAlbumsByIds(orderedIds, database, storageService, storageApiClient)
            orderedIds.forEachIndexed { index, id ->
                albumsById[id]?.let { album ->
                    if (album.sortOrder != index) {
                        album.sortOrder = index
                        album.save()
                    }
                }
            }
        }

        /**
         * Одноразовая (идемпотентная) миграция: раньше `sortOrder` был порядковым номером ВНУТРИ
         * пары (автор, год) (см. [AlbumBackfill], старый компаратор), теперь — сквозной по автору
         * (см. [reorderAlbums]). Пересчитывает `sortOrder` = индекс при сортировке по (год, старый
         * `sortOrder`, название) — то есть сохраняет прежний видимый порядок альбомов, просто
         * "разворачивая" его в сквозную нумерацию. Повторный запуск на уже нормализованных данных
         * ничего не меняет.
         *
         * @return число обновлённых записей.
         */
        fun normalizeSortOrderAcrossYears(
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): Int {
            var updated = 0
            loadList(
                whereArgs = emptyMap(),
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ).groupBy { it.authorId }
                .forEach { (_, albumsOfAuthor) ->
                    albumsOfAuthor
                        .sortedWith(compareBy({ it.year }, { it.sortOrder }, { it.name }))
                        .forEachIndexed { index, album ->
                            if (album.sortOrder != index) {
                                album.sortOrder = index
                                album.save()
                                updated++
                            }
                        }
                }
            return updated
        }

        /**
         * Найти альбом по (авторId, год, название) — для идемпотентного бэкфилла и для UI-проверки
         * дублей при ручном создании (см. также уникальный констрейнт `tbl_albums_author_year_name_key`).
         */
        fun getAlbumByAuthorYearName(
            authorId: Long,
            year: Int,
            name: String,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): Album? =
            loadList(
                whereArgs = mapOf("author_id" to "$authorId", "year" to "$year", "name" to name),
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ).firstOrNull()

        fun getAlbumsByAuthorId(
            authorId: Long,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): List<Album> =
            loadList(
                whereArgs = mapOf("author_id" to "$authorId"),
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )

        /**
         * Загружает список альбомов автора с денормализованными счётчиками песен для публичного
         * эндпоинта `GET /api/public/authors/{authorId}/albums?scope=main` (spec 356, FR-014).
         *
         * Возвращает сырые `Album` (raw model) — маппинг в `AlbumTilePublicDto` делает
         * `PublicApiController` (паттерн `Author.loadAuthorTilesWithCounts` + `AuthorTilePublicDto.fromAuthorName`).
         *
         * Логика видимости:
         * - `onlyPublished=true` (гость / premium): `ready_song_count > 0` — только альбомы с готовыми песнями.
         * - `onlyPublished=false` (редактор): ВСЕ альбомы автора (без фильтра по счётчику) — issue #70
         *   явно: «Для обычных редакторов альбом показывается в любом случае и кол-во песен это
         *   общее количество». Альбомы с 0 песен — видны.
         *
         * Сортировка: `year ASC NULLS LAST, name ASC` — хронологический порядок (от старых к новым),
         * в одной группе года — алфавитный тай-брейкер. Альбомы с `year = 0` или `NULL` уходят в конец
         * (Clarification Q1 спеки 356, A-009).
         *
         * Skip-фильтр: в `tbl_albums` сейчас нет колонки `skip` (Pass 357), фильтрация
         * не выполняется. `includeSkipped` зарезервирован на будущее.
         *
         * Не использует `GROUP BY tbl_songs.album_id` — счётчики денормализованы
         * (`trg_tbl_songs_update_album_counts` миграции `49_albums_song_counts.sql`, FR-015).
         *
         * @param authorId ID автора (`tbl_authors.id`).
         * @param onlyPublished см. выше.
         * @param includeSkipped зарезервировано для редакторов с правами `canWorkWithSkipped=true`
         *   (спека 293); по умолчанию `false` — текущее поведение UI скрывает skip-альбомы.
         * @param database KaraokeConnection.
         * @return список `Album`, отсортированный `year ASC NULLS LAST, name ASC`.
         *
         * @see specs/356-zakroma-albums-by-author/spec.md FR-010, FR-011, FR-014, FR-016
         * @see specs/286-author-song-counts-cache (прецедент для tbl_authors)
         */
        fun loadAlbumTilesWithCounts(
            authorId: Long,
            onlyPublished: Boolean,
            includeSkipped: Boolean = false,
            database: KaraokeConnection,
        ): List<Album> {
            // BR-240: «нет соединения» и «ошибка выборки» больше НЕ выглядят как
            // «у автора нет альбомов». Раньше оба случая возвращали пустой (или
            // частичный) список, публичный эндпоинт отдавал 200 с `[]`, а частичный
            // результат ещё и кэшировался на TTL. Теперь сбой БД — исключение
            // [AlbumTilesUnavailableException], публичный эндпоинт превращает его в 503.
            val connection =
                database.getConnection()
                    ?: throw AlbumTilesUnavailableException(
                        "Нет соединения с БД ${database.name} при загрузке альбомов автора $authorId",
                    )
            val sql =
                buildString {
                    append("SELECT id, author_id, year, name, album_type, sort_order, description, short_description, warning, ")
                    append("total_song_count, ready_song_count ")
                    append("FROM $TABLE_NAME ")
                    append("WHERE author_id = ? ")
                    // specs/356-zakroma-albums-by-author FR-011: редактор видит ВСЕ альбомы автора
                    // «в любом случае» (issue #70: «Для обычных редакторов альбом показывается в
                    // любом случае и кол-во песен это общее количество»). Для гостя — только с
                    // ready_song_count > 0 (FR-010, issue #70: «для других пользователей альбом
                    // показывается если у него есть хотя бы одна готовая песня»).
                    if (onlyPublished) {
                        append("AND ready_song_count > 0 ")
                    }
                    // else: editor — никакого фильтра по count, видит все (включая 0 песен).
                    append("ORDER BY year ASC NULLS LAST, name ASC")
                }
            val result = mutableListOf<Album>()
            try {
                connection.prepareStatement(sql).use { ps ->
                    ps.setLong(1, authorId)
                    ps.executeQuery().use { rs ->
                        while (rs.next()) {
                            val album =
                                Album(
                                    database = database,
                                    storageService = KSS_APP,
                                    storageApiClient = SAC_APP,
                                )
                            album.id = rs.getLong("id")
                            album.authorId = rs.getLong("author_id")
                            album.year = rs.getInt("year")
                            album.name = rs.getString("name") ?: ""
                            album.albumType = rs.getString("album_type") ?: "studio"
                            album.sortOrder = rs.getInt("sort_order")
                            album.description = rs.getString("description") ?: ""
                            album.shortDescription = rs.getString("short_description") ?: ""
                            album.warning = rs.getString("warning") ?: ""
                            album.totalSongCount = rs.getLong("total_song_count")
                            album.readySongCount = rs.getLong("ready_song_count")
                            result.add(album)
                        }
                    }
                }
            } catch (e: SQLException) {
                // BR-240: частичный список больше не маскируется под «у автора нет
                // альбомов» — сбой выборки пробрасывается наружу.
                throw AlbumTilesUnavailableException(
                    "Ошибка выборки альбомов автора $authorId: ${e.message}",
                    e,
                )
            }
            return result
        }

        /**
         * Найти или создать альбом по свободнотекстовым автору/году/названию — используется как
         * при импорте новых песен из папки ([Song.createFromPath]), так и одноразовым бэкфиллом
         * ([AlbumBackfill]). Создаёт (или переиспользует) [Author] по имени. Пустое название альбома
         * — валидный случай "без альбома" (сингл), возвращает `null`, альбом не создаётся (FR-006).
         * Новый альбом получает `sortOrder` = "в конец" (максимум среди ВСЕХ уже существующих
         * альбомов этого автора плюс один — порядок сквозной по автору, не привязан к году) — не
         * пытается угадать алфавитную позицию среди ещё не загруженных альбомов, чтобы не
         * переставлять уже сохранённый вручную порядок соседей.
         */
        fun findOrCreateForSongImport(
            authorName: String,
            year: Int,
            albumName: String,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): Album? {
            if (albumName.isBlank()) return null
            // BR-184 (аудит #336): сбой чтения справочника авторов НЕ приводит к
            // созданию второго автора с тем же именем — вызывающий получает `null`,
            // и импорт повторится после восстановления БД.
            val author =
                try {
                    Author.getAuthorByName(
                        author = authorName,
                        database = database,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                        throwOnError = true,
                    )
                } catch (e: SQLException) {
                    AppLog.error(
                        category = CATEGORY,
                        code = "ALBUM-DB-001",
                        event = "album.author.read.failed",
                        fields = mapOf("author" to authorName),
                        error = e,
                    )
                    return null
                } ?: Author
                    .createNewAuthor(
                        newAuthor =
                            Author(database = database, storageService = storageService, storageApiClient = storageApiClient).apply {
                                this.author = authorName
                            },
                        database = database,
                    ) ?: return null

            getAlbumByAuthorYearName(
                authorId = author.id,
                year = year,
                name = albumName,
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { return it }

            val nextSortOrder =
                getAlbumsByAuthorId(author.id, database, storageService, storageApiClient)
                    .maxOfOrNull { it.sortOrder }
                    ?.plus(1) ?: 0

            return createNewAlbum(
                newAlbum =
                    Album(database = database, storageService = storageService, storageApiClient = storageApiClient).apply {
                        this.authorId = author.id
                        this.year = year
                        this.name = albumName
                        this.sortOrder = nextSortOrder
                    },
                database = database,
            )
        }

        /**
         * Внутренний helper для [findOrCreateForSongImportWithAutoCover]. Делает то же, что и
         * [findOrCreateForSongImport], но возвращает пару `(album, isJustCreated)` — флаг `isJustCreated`
         * позволяет вызывающему коду понять, нужно ли запускать побочную логику (автообложку) только
         * для **вновь созданных** альбомов (FR-009). Существующая [findOrCreateForSongImport] остаётся
         * **без изменений** — её использует [AlbumBackfill] и другие пути без автообложки.
         *
         * @see specs/238-import-folder-author-album-cover/spec.md (FR-009, US2)
         */
        fun findOrCreateForSongImportRaw(
            authorName: String,
            year: Int,
            albumName: String,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): Pair<Album?, Boolean> {
            if (albumName.isBlank()) return Pair(null, false)
            // BR-184 (аудит #336): сбой чтения справочника авторов НЕ приводит к
            // созданию второго автора с тем же именем (см. findOrCreateForSongImport).
            val author =
                try {
                    Author.getAuthorByName(
                        author = authorName,
                        database = database,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                        throwOnError = true,
                    )
                } catch (e: SQLException) {
                    AppLog.error(
                        category = CATEGORY,
                        code = "ALBUM-DB-001",
                        event = "album.author.read.failed",
                        fields = mapOf("author" to authorName),
                        error = e,
                    )
                    return Pair(null, false)
                } ?: Author
                    .createNewAuthor(
                        newAuthor =
                            Author(database = database, storageService = storageService, storageApiClient = storageApiClient).apply {
                                this.author = authorName
                            },
                        database = database,
                    ) ?: return Pair(null, false)

            getAlbumByAuthorYearName(
                authorId = author.id,
                year = year,
                name = albumName,
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { return Pair(it, false) }

            val nextSortOrder =
                getAlbumsByAuthorId(author.id, database, storageService, storageApiClient)
                    .maxOfOrNull { it.sortOrder }
                    ?.plus(1) ?: 0

            val created =
                createNewAlbum(
                    newAlbum =
                        Album(database = database, storageService = storageService, storageApiClient = storageApiClient).apply {
                            this.authorId = author.id
                            this.year = year
                            this.name = albumName
                            this.sortOrder = nextSortOrder
                        },
                    database = database,
                )
            return Pair(created, true)
        }

        /**
         * Применить автообложку альбома из графического файла в [rootFolder]: плоский обход
         * (не рекурсивный — каждый диск много-дискового альбома имеет свою обложку, см. Q1),
         * фильтр по расширению (`jpg`, `jpeg`, `png`, `webp`, `bmp`, `tiff` без учёта регистра),
         * исключая скрытые файлы (`.DS_Store` и т. п.) и `LogoAlbum.png` / `LogoAlbum.preview.png`
         * (это результаты предыдущей генерации — считаются обычными графическими файлами и НЕ
         * исключаются из подсчёта, см. Q3).
         *
         * При **ровно одном** кандидате — обрезать по короткой стороне до 1:1, масштабировать до
         * 400×400 пикселей, сохранить как `$rootFolder/LogoAlbum.png` (`chmod 666`), затем
         * создать/обновить запись `Pictures` через [song.pictureAlbum] — тот же путь, что и
         * ручная обложка через `ApiController.saveAlbumCover` (FR-006, FR-007).
         *
         * При 0 или ≥2 кандидатах — обложка не создаётся (FR-008). При любой ошибке внутри
         * (битый файл, ошибка `ImageIO`, ошибка записи) — `false` без проброса исключения (FR-010).
         *
         * @return `true` если обложка была создана или обновлена; `false` если не создана ни по
         * какой причине (см. выше). Возвращаемое значение вызывающим кодом игнорируется
         * (автообложка — опциональная фича; альбом создаётся независимо).
         *
         * @see specs/238-import-folder-author-album-cover/spec.md (FR-005..FR-010, US2)
         */
        fun applyAutoAlbumCoverFromFolder(
            rootFolder: String,
            authorName: String,
            year: Int,
            albumName: String,
            song: Song,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): Boolean {
            if (rootFolder.isBlank()) return false
            val rootDir = File(rootFolder)
            if (!rootDir.isDirectory) return false

            val allowedExtensions = setOf("jpg", "jpeg", "png", "webp", "bmp", "tiff")
            val candidates =
                rootDir.listFiles { f ->
                    f.isFile &&
                        !f.name.startsWith(".") &&
                        f.extension.lowercase() in allowedExtensions
                } ?: return false

            // FR-008: ровно один кандидат (включая LogoAlbum.png / LogoAlbum.preview.png как обычные
            // графические файлы — см. Clarifications Q3).
            if (candidates.size != 1) return false
            return applyAlbumCoverFromFile(rootFolder, candidates.first(), song)
        }

        /**
         * Применить обложку альбома из конкретного графического файла: обрезка по короткой
         * стороне до 1:1, масштаб до 400×400, сохранение `LogoAlbum.png` и запись `Pictures`.
         */
        fun applyAlbumCoverFromFile(
            rootFolder: String,
            sourceFile: File,
            song: Song,
        ): Boolean {
            if (!sourceFile.isFile) return false
            val rootDir = File(rootFolder)
            if (!rootDir.isDirectory) return false
            val targetPath = "$rootFolder/LogoAlbum.png"

            val sourceBytes =
                try {
                    sourceFile.readBytes()
                } catch (_: Exception) {
                    return false
                }

            val cropped: BufferedImage =
                try {
                    cropCenterSquareAndResize(sourceBytes, targetSize = 400) ?: return false
                } catch (_: Exception) {
                    return false
                }

            try {
                ImageIO.write(cropped, "png", File(targetPath))
                runCommand(listOf("chmod", "666", targetPath))
            } catch (_: Exception) {
                return false
            }

            // Создать/обновить запись Pictures через song.pictureAlbum (тот же путь, что и
            // saveAlbumCover) — никакого прямого SQL или MinIO из этого кода.
            // BR-074 (аудит #336, пакет PKG-S3-22): геттер song.pictureAlbum больше не создаёт
            // запись (чистое чтение) — создание перенесено в явный write-путь.
            try {
                val pic = song.ensurePictureAlbum()
                return pic != null
            } catch (_: Exception) {
                return false
            }
        }

        /**
         * Оркестратор для пути импорта из папки: находит/создаёт альбом через [findOrCreateForSongImportRaw],
         * и если альбом **только что создан** (`isJustCreated = true`) — запускает автообложку через
         * [applyAutoAlbumCoverFromFolder]. Для **уже существующих** альбомов автообложка НЕ вызывается
         * (FR-009 — никаких «перезатираний» уже оформленных обложек).
         *
         * Существующая [findOrCreateForSongImport] остаётся без изменений для обратной совместимости
         * с [AlbumBackfill] (намеренно без автообложки — backfill-операция для уже существующих
         * песен, не для новых альбомов).
         *
         * @return созданный или переиспользованный [Album] (или `null` если `albumName.isBlank()` —
         * валидный случай «сингл без альбома»).
         *
         * @see specs/238-import-folder-author-album-cover/spec.md (FR-005..FR-011, US2)
         */
        fun findOrCreateForSongImportWithAutoCover(
            authorName: String,
            year: Int,
            albumName: String,
            rootFolder: String,
            song: Song,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): Album? {
            val (album, isJustCreated) =
                findOrCreateForSongImportRaw(
                    authorName = authorName,
                    year = year,
                    albumName = albumName,
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )

            if (album != null && isJustCreated) {
                // Возвращаемое значение игнорируется: автообложка — опциональная фича.
                applyAutoAlbumCoverFromFolder(
                    rootFolder = rootFolder,
                    authorName = authorName,
                    year = year,
                    albumName = albumName,
                    song = song,
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            }

            return album
        }
    }
}

/**
 * BR-240: сбой загрузки альбомов автора.
 *
 * Отличает «у автора нет альбомов» (пустой список — штатный результат) от «БД
 * недоступна / выборка упала» (сбой). Публичный эндпоинт
 * `GET /api/public/authors/{authorId}/albums` превращает это исключение в 503,
 * а не отдаёт 200 с пустым/частичным списком.
 */
class AlbumTilesUnavailableException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
