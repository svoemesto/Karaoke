package com.svoemesto.karaokeweb.controllers

import com.svoemesto.karaokeweb.WORKING_DATABASE

import com.svoemesto.karaokeapp.model.Author
import com.svoemesto.karaokeapp.model.AuthorAliasMatch
import com.svoemesto.karaokeapp.model.Album
import com.svoemesto.karaokeapp.model.AlbumTilesUnavailableException
import com.svoemesto.karaokeapp.model.EventType
import com.svoemesto.karaokeapp.model.Pictures
import com.svoemesto.karaokeapp.model.RestName
import com.svoemesto.karaokeapp.model.Song
import com.svoemesto.karaokeapp.model.SongAssignment
import com.svoemesto.karaokeapp.model.Zakroma
import com.svoemesto.karaokeapp.KaraokeProperties
import com.svoemesto.karaokeapp.resizeBufferedImage
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.StorageApiClient
import com.svoemesto.karaokeapp.services.KSS_APP
import com.svoemesto.karaokeapp.services.SAC_APP
import com.svoemesto.karaokeweb.StatBySong
import com.svoemesto.karaokeweb.dto.AuthorTilePublicDto
import com.svoemesto.karaokeweb.dto.AlbumTilePublicDto
import com.svoemesto.karaokeweb.dto.PagedSongsDto
import com.svoemesto.karaokeweb.dto.SongPublicDto
import com.svoemesto.karaokeweb.dto.SongsCountDto
import com.svoemesto.karaokeweb.dto.ZakromaAlbumMetaPublicDto
import com.svoemesto.karaokeweb.dto.ZakromaAlbumSongPublicDto
import com.svoemesto.karaokeweb.dto.ZakromaPublicDto
import com.svoemesto.karaokeweb.dto.ZakromaStreamMessageDto
import com.svoemesto.karaokeweb.dto.ZakromaStreamMetricDto
import com.fasterxml.jackson.databind.ObjectMapper
import com.svoemesto.karaokeweb.services.SiteUserResolver
import com.svoemesto.karaokeweb.services.ZakromaStreamProgress
import com.svoemesto.karaokeweb.services.SkipTag
import com.svoemesto.karaokeweb.services.CatalogFreeAccess
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStreamWriter
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import javax.imageio.ImageIO
import org.slf4j.LoggerFactory
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody
import org.springframework.web.server.ResponseStatusException

/**
 * JSON API для нового публичного SPA (karaoke-public). Чисто аддитивный контроллер:
 * MainController и его Thymeleaf-роуты не меняются и продолжают обслуживать старый сайт.
 */
@RestController
@RequestMapping("/api/public")
class PublicApiController(
    private val mainController: MainController,
    private val storageService: KaraokeStorageService,
    private val storageApiClient: StorageApiClient,
    private val siteUserResolver: SiteUserResolver,
    // KARAOKE-489 (косметическая правка каталога): флаг акции «весь каталог бесплатно».
    // Контроллер читает его ОДИН раз на запрос и прокидывает в DTO каталога — чтобы
    // Закрома/поиск/альбомы/главная визуально показывали акционный статус (зелёная иконка,
    // не «демо/платно»). Прослушивание и без этого открыто общим гейтом (PlayerAccessService).
    private val catalogFreeAccess: CatalogFreeAccess,
    @org.springframework.beans.factory.annotation.Value("\${storage.proxy-url}") private val minioProxyUrl: String,
) {
    private val log = LoggerFactory.getLogger(PublicApiController::class.java)

    /**
     * In-memory cache для /api/public/authors-tiles (FR-001, FR-105 parent спеки 241).
     *
     * Hot endpoint на главной странице «Закромов» — без кеша делает 2 full-scan
     * к tbl_songs (DISTINCT + GROUP BY) на каждый запрос. С этим кешем — 1 cold
     * start + cache hits в течение TTL=30 мин (FR-005).
     *
     * Инвалидация — через [StatBySong.consumeDirty]: если кто-то (save/sync песни)
     * взвёл dirty-флаг через [StatBySong.markDirty], следующий вызов сбрасывает
     * cache и пересчитывает данные (FR-004).
     *
     * Не сохраняет пустые результаты (FR-007) — cache miss повторит попытку.
     *
     * Thread-safe через [ConcurrentHashMap] — два одновременных запроса в момент
     * cache miss могут сделать двойной loadFn, это допустимо (UI не блокируется).
     *
     * @see specs/248-authors-tiles-cache FR-001..FR-009
     * @see specs/241-db-storage-perf-audit FR-105
     * @see StatBySong.consumeDirty
     */
    companion object {
        /**
         * Максимальный размер батча метрик NDJSON-стрима в одном запросе (аудит BR-015).
         *
         * Фронт шлёт за раз события одного стрима (обычно единицы штук), поэтому 500 — с большим
         * запасом. Батч больше — отклоняется с 413, в БД не пишется.
         */
        const val MAX_STREAM_METRICS_BATCH = 500

        /** TTL кеша — 30 минут (FR-005 spec.md / plan.md). */
        private const val CACHE_TTL_MS = 30 * 60 * 1000L

        /** Ключ свойства в [KaraokeProperties] (FR-003). */
        private const val KARAOKE_PROPERTY_CACHE_ENABLED = "karaoke.public.authors-tiles-cache.enabled"

        /**
         * Запись кеша — пара (value, expiresAtMs). Immutable, чтобы не было гонок
         * при чтении в одном потоке и записи в другом.
         */
        private data class CachedAuthorsTiles(
            val value: List<AuthorTilePublicDto>,
            val expiresAtMs: Long,
        )

        /** Thread-safe хранилище кеша (FR-002). */
        private val authorsTilesCache = ConcurrentHashMap<String, CachedAuthorsTiles>()

        /**
         * Запись кеша `albumsTilesCache` (spec 356) — пара (value, expiresAtMs).
         * Паттерн `CachedAuthorsTiles`, TTL короче (≤60с) — числа в альбомах меняются реже,
         * но при импорте новой песни редактор видит обновление быстро.
         */
        private data class CachedAlbumsTiles(
            val value: List<AlbumTilePublicDto>,
            val expiresAtMs: Long,
        )

        /** Thread-safe хранилище кеша для `/authors/{authorId}/albums` (FR-002 спеки 356). */
        private val albumsTilesCache = ConcurrentHashMap<String, CachedAlbumsTiles>()

        /** TTL кеша альбомов: 60 секунд (быстрее, чем у `authorsTilesCache` = 30 мин). */
        private const val ALBUMS_CACHE_TTL_MS = 60 * 1000L

        /**
         * Возвращает кешированный список `AlbumTilePublicDto` для ключа
         * `scope:authorId:onlyPublished:includeSkipped` или выполняет `loadFn` и кладёт
         * результат в кеш.
         *
         * Алгоритм (паттерн `getCachedAuthorsTiles`, спека 248):
         * 1. Если [StatBySong.consumeDirty] вернул `true` → cache очищается.
         * 2. Cache hit → возврат из кеша.
         * 3. Cache miss → `loadFn()`. Если результат непустой — cache put.
         *
         * @param scope "main" / "all" / etc. — часть cache key (зарезервировано для будущего).
         * @param authorId ID автора (часть cache key — каждая выборка кешируется отдельно).
         * @param onlyPublished `true` для гостя / premium, `false` для редактора.
         * @param includeSkipped `true` для редактора с правом `canWorkWithSkipped`.
         * @param loadFn функция загрузки (выполняет SQL).
         * @return список `AlbumTilePublicDto` (из кеша или свежий).
         *
         * @see specs/356-zakroma-albums-by-author/spec.md FR-014
         */
        private fun getCachedAlbumsTiles(
            scope: String,
            authorId: Long,
            onlyPublished: Boolean,
            includeSkipped: Boolean,
            loadFn: () -> List<AlbumTilePublicDto>,
        ): List<AlbumTilePublicDto> {
            try {
                if (StatBySong.consumeDirty()) {
                    albumsTilesCache.clear()
                    println("[albumsTilesCache] cache cleared by consumeDirty()")
                }
            } catch (_: Throwable) {
                // ignore — consumeDirty shouldn't throw, but defensive
            }

            val now = System.currentTimeMillis()
            val key = "$scope:$authorId:$onlyPublished:$includeSkipped"
            val cached = albumsTilesCache[key]
            if (cached != null && cached.expiresAtMs > now) {
                return cached.value
            }
            println("[albumsTilesCache] cache miss scope=$scope authorId=$authorId onlyPublished=$onlyPublished includeSkipped=$includeSkipped")
            val fresh = loadFn()
            if (fresh.isNotEmpty()) {
                albumsTilesCache[key] = CachedAlbumsTiles(fresh, now + ALBUMS_CACHE_TTL_MS)
            }
            return fresh
        }

        /**
         * Возвращает кешированный список `AuthorTilePublicDto` для ключа
         * `scope:onlyPublished` или выполняет `loadFn` и кладёт результат в кеш.
         *
         * Алгоритм (FR-001):
         * 1. Если кеш отключён через [KARAOKE_PROPERTY_CACHE_ENABLED] → `loadFn()`.
         * 2. Если [StatBySong.consumeDirty] вернул `true` → cache очищается
         *    (dirty-инвалидация имеет приоритет над TTL).
         * 3. Cache hit (ключ есть + `expiresAtMs > now`) → возврат из кеша.
         * 4. Cache miss → `loadFn()`. Если результат непустой (FR-007) — cache put.
         * 5. Если `loadFn()` бросил — cache не меняется, исключение пробрасывается.
         *
         * @param scope "main" / "special" / "all" / etc. — используется в cache key.
         * @param onlyPublished `true` для анонимов/обычных, `false` для редактора.
         * @param loadFn функция загрузки (выполняет 2 SQL: counts + authors).
         * @return список `AuthorTilePublicDto` (из кеша или свежий).
         *
         * @see specs/248-authors-tiles-cache FR-001..FR-009
         */
        private fun getCachedAuthorsTiles(
            scope: String,
            onlyPublished: Boolean,
            // specs/293-skip-author-toggle: новый параметр — включать ли SKIP-авторов в тайлы.
            // Используется как часть cache key, чтобы редактор с галочкой получал свежие данные
            // (а не кэшированный список анонима, в котором SKIP-авторов нет).
            includeSkipped: Boolean = false,
            loadFn: () -> List<AuthorTilePublicDto>,
        ): List<AuthorTilePublicDto> {
            if (!isCacheEnabled()) {
                return loadFn()
            }
            try {
                if (StatBySong.consumeDirty()) {
                    authorsTilesCache.clear()
                    println("[authorsTilesCache] cache cleared by consumeDirty()")
                }
            } catch (_: Throwable) {
                // ignore — consumeDirty shouldn't throw, but defensive
            }

            val now = System.currentTimeMillis()
            // specs/293-skip-author-toggle: cache key расширен до "$scope:$onlyPublished:$includeSkipped".
            val key = "$scope:$onlyPublished:$includeSkipped"
            val cached = authorsTilesCache[key]
            if (cached != null && cached.expiresAtMs > now) {
                return cached.value
            }
            println("[authorsTilesCache] cache miss scope=$scope onlyPublished=$onlyPublished includeSkipped=$includeSkipped")
            val fresh = loadFn()
            if (fresh.isNotEmpty()) {
                authorsTilesCache[key] = CachedAuthorsTiles(fresh, now + CACHE_TTL_MS)
            }
            return fresh
        }

        /**
         * Проверяет, разрешён ли cache свойством `karaoke.public.authors-tiles-cache.enabled`
         * в [KaraokeProperties] (дефолт `true`, зарегистрировано в `KaraokeProperties.kt`).
         *
         * Если `KaraokeProperties` по какой-то причине недоступен (ранняя инициализация,
         * проблемы с файлом) — функция возвращает `true` через `try/catch`. Безопасный
         * дефолт = кеш работает (минимизируем SQL round-trip'ы в типовом сценарии).
         *
         * @return `true` если кеш разрешён; `false` если явно отключён в свойствах.
         *
         * @see specs/248-authors-tiles-cache FR-003
         * @see KaraokeProperties.getBoolean
         */
        private fun isCacheEnabled(): Boolean =
            try {
                KaraokeProperties.getBoolean(KARAOKE_PROPERTY_CACHE_ENABLED)
            } catch (_: Throwable) {
                true
            }
    }

    // Fetches a PNG from MinIO via the nginx /minio/ proxy on the host.
    // The proxy runs on the host (MTU=1450), avoiding the Docker MTU=1500 mismatch
    // that causes silent packet drops when Java contacts the remote MinIO directly.
    private fun fetchFromMinIO(fileName: String): ByteArray? {
        if (fileName.isEmpty()) return null
        val encodedPath =
            fileName.split("/").joinToString("/") { segment ->
                java.net.URLEncoder
                    .encode(segment, Charsets.UTF_8)
                    .replace("+", "%20")
            }
        return try {
            val conn =
                java.net
                    .URL("$minioProxyUrl/minio/karaoke/$encodedPath")
                    .openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            if (conn.responseCode == 200) conn.inputStream.use { it.readBytes() } else null
        } catch (e: Exception) {
            println("fetchFromMinIO error for $fileName: ${e.message}")
            null
        }
    }

    // specs/017-editor-status-bypass: анонимные/обычные посетители продолжают видеть только
    // готовые песни (id_status >= 6, specs/013-song-status-filter, specs/022-song-status-lifecycle);
    // для "редактора" (SiteUser
    // .isEditor) фильтр по статусу снимается целиком — поэтому здесь и в местах вызова
    // проверяем именно "!= true", а не "== false": невалидный/отсутствующий токен, как и явный
    // isEditor=false, должны попадать в ветку "фильтр действует", а не в исключение.
    private fun onlyPublishedFor(request: HttpServletRequest): Boolean = siteUserResolver.resolve(request)?.isEditor != true

    /**
     * Порог публикации песни (`id_status >= 6`) — тот же критерий, что и в выборках
     * `/api/public/songs`, `/api/public/zakroma`, `/api/public/authors-tiles`
     * (см. `knowledge/domains/karaoke-web/components/public-controllers-3.md`).
     */
    private val publishedIdStatus = 6L

    /**
     * Публично ли видна песня (аудит BR-013, OpenProject #378).
     *
     * Раньше точечная загрузка (`GET /api/public/song/{id}`) и картинки песен отдавали ЛЮБУЮ
     * песню по id — без `id_status >= 6` и без проверки тега `SKIP`, — то есть анонимный
     * посетитель получал полный текст неопубликованной (черновиковой) песни.
     *
     * @see specs/293-skip-author-toggle — SKIP-контент не показывается публично.
     */
    internal fun isPubliclyVisible(song: Song): Boolean = song.idStatus >= publishedIdStatus && !hasSkipTag(song.tags)

    /** Тег SKIP — контент снят по требованию правообладателя (тот же разбор, что в SongPublicDto). */
    internal fun hasSkipTag(tags: String?): Boolean = SkipTag.hasSkipTag(tags)

    /**
     * Счётчики главной страницы (BR-016, аудит #336).
     *
     * `state` различает три случая, которые раньше выглядели одинаково (нули):
     * - `warming_up` — успешного пересчёта ещё не было, числовые поля — fallback `0`;
     * - `ready` — последний пересчёт успешен, `0` — настоящий ноль;
     * - `error` — последний пересчёт упал, числовые поля — от предыдущего успеха.
     *
     * Поле добавлено к прежнему формату (5 чисел не изменились), поэтому старые потребители
     * продолжают работать; SPA может показать прочерк вместо нуля при `state != ready`.
     */
    @GetMapping("/stats")
    fun stats(
        @RequestParam(required = false) anonId: String?,
        @RequestParam(required = false) referrer: String?,
        request: HttpServletRequest,
    ): Map<String, Any> {
        mainController.doRegisterEvent(
            mapOf(
                "eventType" to EventType.CALL_REST.dbValue,
                "restName" to RestName.MAIN.dbValue,
                "parameters" to emptyMap<String, Any>(),
                "anonId" to (anonId ?: ""),
                "referrer" to (referrer ?: ""),
            ),
            request,
            siteUserResolver.resolve(request)?.id ?: 0,
        )
        val counters = StatBySong.getCounters(database = WORKING_DATABASE)
        return mapOf(
            "onSponsr" to counters.collection,
            "freeNow" to counters.freeNow,
            "subscriptionOnly" to counters.subscriptionOnly,
            "inWork" to counters.inWork,
            "total" to counters.total,
            "state" to counters.state.apiValue,
        )
    }

    @GetMapping("/authors")
    fun authors(
        @RequestParam(required = false, defaultValue = "main") scope: String?,
        request: HttpServletRequest,
    ): List<String> {
        val isSpecialOrderFilter: Boolean? =
            when (scope) {
                "special" -> true
                "main" -> false
                "all" -> null
                else -> false
            }
        // specs/293-skip-author-toggle: для залогиненного пользователя с правом — включаем
        // SKIP-авторов в список. Анонимный пользователь — null → false (прежнее поведение).
        val canSeeSkipped = siteUserResolver.resolve(request)?.canWorkWithSkipped ?: false
        return Song.loadListAuthors(
            withSkiped = canSeeSkipped,
            isSpecialOrder = isSpecialOrderFilter,
            database = WORKING_DATABASE,
        )
    }

    @GetMapping("/authors-tiles")
    fun authorsTiles(
        @RequestParam(required = false, defaultValue = "main") scope: String?,
        request: HttpServletRequest,
    ): List<AuthorTilePublicDto> {
        val isSpecialOrderFilter: Boolean? =
            when (scope) {
                "special" -> true
                "main" -> false
                "all" -> null
                else -> false
            }
        val onlyPublished = onlyPublishedFor(request)
        // specs/293-skip-author-toggle: для залогиненного пользователя с правом — включаем
        // SKIP-авторов в тайлы. Анонимный пользователь — null → false (прежнее поведение).
        val canSeeSkipped = siteUserResolver.resolve(request)?.canWorkWithSkipped ?: false
        // Оборачиваем существующую логику в cache-helper (FR-001, FR-105 parent спеки 241).
        // specs/293-skip-author-toggle: cache key расширен до "$scope:$onlyPublished:$canSeeSkipped"
        // — иначе аноним и редактор с галочкой делили бы один кэш (редактор видел бы только
        // не-skip-авторов из кэша, загруженного до этого анонимом).
        return getCachedAuthorsTiles(scope ?: "main", onlyPublished, canSeeSkipped) {
            // specs/286-author-song-counts-cache: счётчики песен читаются напрямую
            // из tbl_authors.ready_songs_count / total_songs_count (один SQL) вместо
            // GROUP BY по tbl_songs. Счётчики поддерживаются актуальными DB-триггером
            // trg_tbl_songs_update_author_counts.
            //
            // Публичная поверхность прода — считаем и показываем только готовые песни
            // (specs/013-song-status-filter): плашка автора без готовых песен не отображается,
            // подпись плашки считает только их. Кроме "редактора" — для него фильтр по статусу снят,
            // подпись отражает полное количество песен автора (specs/017-editor-status-bypass).
            val rows =
                Author.loadAuthorTilesWithCounts(
                    onlyPublished = onlyPublished,
                    isSpecialOrder = isSpecialOrderFilter,
                    includeSkipped = canSeeSkipped,
                    database = WORKING_DATABASE,
                )
            rows.map { row ->
                AuthorTilePublicDto.fromAuthorName(
                    id = row.id,
                    author = row.author,
                    songCount = if (onlyPublished) row.readySongsCount else row.totalSongsCount,
                    isSpecialOrder = row.isSpecialOrder,
                    sortOrder = row.sortOrder,
                )
            }
        }
    }

    /**
     * Возвращает список плашек альбомов конкретного автора для публичного сайта
     * (`/zakroma/{authorId}/albums`, спека 356).
     *
     * Логика видимости (как у `/authors-tiles`):
     * - Гость / premium: только альбомы с `ready_song_count > 0` (FR-010).
     * - Редактор: ВСЕ альбомы автора (FR-011) с подписью `total_song_count`.
     * - Skip-альбомы (`tbl_albums.skip = true`) скрыты для всех ролей (FR-016).
     *
     * Сортировка: `year ASC NULLS LAST, name ASC` (см. data-model.md, Clarification Q1).
     *
     * Денормализованные счётчики читаются напрямую из `tbl_albums.total_song_count` /
     * `ready_song_count` (без `GROUP BY` по `tbl_songs`, FR-015) — поддерживаются триггером
     * `trg_tbl_songs_update_album_counts` миграции `49_albums_song_counts.sql`.
     *
     * Кеш `albumsTilesCache` (TTL ≤60с) — паттерн `authorsTilesCache` (спека 248/286),
     * инвалидация через `StatBySong.consumeDirty()`.
     *
     * @see specs/356-zakroma-albums-by-author/spec.md FR-014
     * @see specs/356-zakroma-albums-by-author/contracts/albums-tiles-api.md
     */
    @GetMapping("/authors/{authorId}/albums")
    fun authorAlbums(
        @PathVariable authorId: Long,
        @RequestParam(required = false, defaultValue = "main") scope: String?,
        request: HttpServletRequest,
    ): List<AlbumTilePublicDto> {
        val onlyPublished = onlyPublishedFor(request)
        val canSeeSkipped = siteUserResolver.resolve(request)?.canWorkWithSkipped ?: false
        return getCachedAlbumsTiles(scope ?: "main", authorId, onlyPublished, canSeeSkipped) {
            // Загружаем сырые Album (raw model) + имя автора (для URL обложки).
            // Паттерн: Author.loadAuthorTilesWithCounts + AuthorTilePublicDto.fromAuthorName.
            val authorEntity =
                Author.getAuthorById(authorId, WORKING_DATABASE, KSS_APP, SAC_APP)
            val authorName = authorEntity?.author ?: ""
            val albums =
                try {
                    Album.loadAlbumTilesWithCounts(
                        authorId = authorId,
                        onlyPublished = onlyPublished,
                        includeSkipped = canSeeSkipped,
                        database = WORKING_DATABASE,
                    )
                } catch (e: AlbumTilesUnavailableException) {
                    // BR-240: сбой БД — это 503, а не «у автора нет альбомов» (200 + []).
                    // Исключение пробрасывается ДО кэширования, поэтому сбойный (частичный)
                    // результат в кеш не попадает.
                    throw ResponseStatusException(
                        HttpStatus.SERVICE_UNAVAILABLE,
                        "albums.unavailable",
                    )
                }
            albums.map { album -> AlbumTilePublicDto.fromAlbum(album, authorName) }
        }
    }

    @GetMapping("/zakroma")
    fun zakroma(
        @RequestParam(required = false) author: String?,
        @RequestParam(required = false, defaultValue = "false") specialBucket: Boolean,
        // Pass 359 (spec 356): фильтр по FK album_id. Если задан — с бэка
        // прилетают ТОЛЬКО песни этого альбома, а не все песни автора.
        // Для legacy `song_album`-виртуальных альбомов (album_id=NULL) — no-op.
        @RequestParam(required = false) albumId: Long?,
        @RequestParam(required = false) anonId: String?,
        @RequestParam(required = false) referrer: String?,
        request: HttpServletRequest,
    ): List<ZakromaPublicDto> {
        val data: MutableMap<String, Any> = mutableMapOf()
        author?.let { data["author"] = it }
        if (specialBucket) data["specialBucket"] = true
        albumId?.let { data["albumId"] = it }
        mainController.doRegisterEvent(
            mapOf(
                "eventType" to EventType.CALL_REST.dbValue,
                "restName" to RestName.ZAKROMA.dbValue,
                "parameters" to data,
                "anonId" to (anonId ?: ""),
                "referrer" to (referrer ?: ""),
            ),
            request,
            siteUserResolver.resolve(request)?.id ?: 0,
        )
        // specialBucket=true — виртуальная плашка «Отдельные песни разных авторов»: все
        // is_special_order=true авторы одним запросом, вместо N+1 по каждому автору отдельно.
        // @see archive/docs/features/special-orders.md
        // Публичная поверхность прода — показываем только готовые песни (specs/013-song-status-filter),
        // кроме "редактора" — для него фильтр по статусу снят (specs/017-editor-status-bypass).
        val onlyPublished = onlyPublishedFor(request)
        // specs/293-skip-author-toggle: флаг canWorkWithSkipped для залогиненного пользователя
        // с правом работать с SKIP-контентом. Анонимный пользователь — null → false.
        val canSeeSkipped = siteUserResolver.resolve(request)?.canWorkWithSkipped ?: false
        val zakroma =
            if (specialBucket) {
                Zakroma.getZakromaBySpecialOrder(
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    onlyPublished = onlyPublished,
                    canSeeSkipped = canSeeSkipped,
                )
            } else {
                Zakroma.getZakroma(
                    author = author ?: "",
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    onlyPublished = onlyPublished,
                    canSeeSkipped = canSeeSkipped,
                    albumId = albumId,
                )
            }
        // BR-629 (контракты публичного API): REST и NDJSON отдают флаг SKIP-автора
        // одинаково — null тем, кому видеть SKIP-контент не положено. Раньше REST
        // отдавал его всем, а поток — только привилегированным: расхождение двух
        // представлений одних и тех же данных.
        // KARAOKE-489: акция в каталожных DTO — один tiny indexed-поиск на запрос.
        return ZakromaPublicDto.fromZakroma(zakroma, canSeeSkipped, catalogFreeAccess.isActiveNow(WORKING_DATABASE))
    }

    /**
     * NDJSON chunked-stream версия /zakroma для real-time прогресса на фронте.
     *
     * Отдаёт 5 типов сообщений (FR-BE-003): `meta` (1 шт.) → `album` (N шт.) →
     * `song` (M шт.) → `done` (1 шт.). Альбомы и песни итерируются в
     * порядке их получения из [Zakroma.getZakroma], что совпадает с порядком
     * отображения на странице (TOCTOU-консистентность).
     *
     * **Прогресс-контракт**: `expectedCount` в `meta` MUST совпадать с числом
     * на тайле автора (`Song.loadAuthorSongCounts(author, onlyPublished)`) —
     * иначе фронт покажет «дрейф» счётчика (получили X из 230, а на тайле 234).
     *
     * **Ошибки**: при SQLException шлём `{"type":"error",...}` + close,
     * HTTP 200 (НЕ 500 — иначе fetch не сможет парсить тело, см. FR-BE-006).
     *
     * **Prod-конфиг**: файлу `/etc/nginx/sites-enabled/80to8897` MUST быть
     * добавлен location-блок с `proxy_buffering off; gzip off; proxy_read_timeout 300s;`
     * (см. `deploy/80to8897.stream-addition.frag` + `tools/deploy-nginx-stream.sh`).
     * Без этой правки nginx буферизует chunked-ответ и фронт получит весь
     * массив одним блоком — никакого «real-time» не будет.
     *
     * @see archive/docs/features/zakroma-stream-progress.md
     */
    @GetMapping("/zakroma/stream", produces = ["application/x-ndjson"])
    fun zakromaStream(
        @RequestParam(required = false) author: String?,
        @RequestParam(required = false) expectedCount: Long?,
        // Pass 359 (spec 356): фильтр по альбому. Если задан — стрим отдаёт
        // ТОЛЬКО песни этого альбома, а не все песни автора. Без него — всё.
        @RequestParam(required = false) albumId: Long?,
        @RequestParam(required = false) anonId: String?,
        @RequestParam(required = false) referrer: String?,
        request: HttpServletRequest,
    ): ResponseEntity<StreamingResponseBody> {
        val data: MutableMap<String, Any> = mutableMapOf()
        author?.let { data["author"] = it }
        data["stream"] = true
        mainController.doRegisterEvent(
            mapOf(
                "eventType" to EventType.CALL_REST.dbValue,
                "restName" to RestName.ZAKROMA.dbValue,
                "parameters" to data,
                "anonId" to (anonId ?: ""),
                "referrer" to (referrer ?: ""),
            ),
            request,
            siteUserResolver.resolve(request)?.id ?: 0,
        )
        val onlyPublished = onlyPublishedFor(request)
        // specs/293-skip-author-toggle: флаг canWorkWithSkipped для залогиненного пользователя
        // с правом работать с SKIP-контентом. Анонимный пользователь — null → false.
        val canSeeSkipped = siteUserResolver.resolve(request)?.canWorkWithSkipped ?: false
        val auth = author ?: ""
        // KARAOKE-489: флаг акции считаем ОДИН раз на запрос (до стрима) и прокидываем
        // в каждый song-DTO — same-запросная консистентность отображения.
        val catalogFreeActive = catalogFreeAccess.isActiveNow(WORKING_DATABASE)

        val body =
            StreamingResponseBody { out ->
                val writer = BufferedWriter(OutputStreamWriter(out, StandardCharsets.UTF_8))
                val mapper = ObjectMapper()
                try {
                    // 1. meta — отправляем ДО загрузки данных, чтобы фронт сразу
                    //    узнал expectedCount.
                    //
                    // specs/444-fix-album-progress (issue #179): при фильтре по альбому
                    // (`?albumId=N`) знаменатель — число песен ЭТОГО альбома, а не всего
                    // автора. Значение album-scoped авторитетно на сервере: не доверяем
                    // присланному фронтом `expectedCount` (иначе на альбоме с 10 песнями
                    // прогресс показывал «0 из 2485 песен автора»). Для гостя —
                    // `ready_song_count`, для редактора — `total_song_count` (совпадение
                    // с подписью плашки альбома, спека 356/360).
                    //
                    // Без `albumId` — прежняя стратегия (спека 181):
                    // - Если фронт прислал `expectedCount > 0` (счётчик с тайла
                    //   `AuthorTilePublicDto.songCount`) — TRUST его (та же формула
                    //   `Song.loadAuthorSongCounts`). Saves 100-500мс DB-запроса.
                    // - Иначе (null/0/missing) — FALLBACK на `Song.loadAuthorSongCounts()`.
                    //   Это MUST для deep-link URL `/zakroma?author=...` — тайлы
                    //   могут быть НЕ загружены к моменту `mounted()`, фронт
                    //   ещё в процессе fetching `authors-tiles`. Без fallback
                    //   метрика «0 из 0» (user видит после предыдущего fix'а 181/243).
                    //
                    // FR-BE-008 (sanity check): backend всё равно отдаёт
                    // `done.actualCount` — frontend может сверить с
                    // мета.expectedCount (для drift detection).
                    val albumCounters: ZakromaStreamProgress.AlbumCounters? =
                        albumId
                            ?.let { id ->
                                Album.getAlbumById(
                                    id = id,
                                    database = WORKING_DATABASE,
                                    storageService = storageService,
                                    storageApiClient = storageApiClient,
                                )
                            }?.let { ZakromaStreamProgress.AlbumCounters(it.readySongCount, it.totalSongCount) }
                    val metaExpectedCount: Long =
                        ZakromaStreamProgress.resolveExpectedCount(
                            albumId = albumId,
                            album = albumCounters,
                            onlyPublished = onlyPublished,
                            providedExpectedCount = expectedCount,
                        ) {
                            Song.loadAuthorSongCounts(
                                isSpecialOrder = null,
                                onlyPublished = onlyPublished,
                                database = WORKING_DATABASE,
                            )[auth] ?: 0L
                        }
                    // BR-354: метаданные автора (описание/предупреждение/SKIP) — для `meta`.
                    val authorMeta = Author.loadPublicMetaByName(auth, WORKING_DATABASE)
                    writer.write(
                        mapper.writeValueAsString(
                            ZakromaStreamMessageDto.meta(
                                auth,
                                metaExpectedCount,
                                // BR-354 (аудит #336, PKG-S3-28): авторские поля страницы
                                // песен автора. Раньше они были только в REST-версии
                                // (`ZakromaPublicDto`), а при переходе на NDJSON-стрим терялись —
                                // блок автора показывал пустое описание/предупреждение и
                                // никогда — бейдж SKIP. Метаданные читаются одним лёгким
                                // raw-SELECT'ом (без создания сущности Author и без storage).
                                //
                                // `authorSkip` отдаём только тем, кто имеет право видеть
                                // SKIP-контент (`canSeeSkipped`) — иначе это раскрытие
                                // скрытого автора обычному посетителю.
                                authorDescription = authorMeta.description,
                                authorShortDescription = authorMeta.shortDescription,
                                authorWarning = authorMeta.warning,
                                authorSkip = if (canSeeSkipped) authorMeta.skip else null,
                            ),
                        ),
                    )
                    writer.newLine()
                    writer.flush()
                    // Явный out.flush() — гарантирует, что servlet-буфер
                    // (Tomcat 8KB default) отправит байты клиенту СРАЗУ, а не
                    // будет держать их до заполнения буфера. writer.flush() уже
                    // должен вызвать out.flush() через OutputStreamWriter, но
                    // Tomcat-уровневая буферизация делает явный вызов
                    // безопаснее.
                    out.flush()

                    // 2. Загрузка данных (тот же код, что в обычном /zakroma).
                    val zakroma =
                        Zakroma.getZakroma(
                            author = auth,
                            database = WORKING_DATABASE,
                            storageService = storageService,
                            storageApiClient = storageApiClient,
                            onlyPublished = onlyPublished,
                            // specs/293-skip-author-toggle: для редакторов с галочкой — не фильтровать SKIP-песни.
                            canSeeSkipped = canSeeSkipped,
                            // Pass 359: фильтр по альбому. Если в URL `?albumId=N`, стрим
                            // отдаст только песни этого альбома (а не все песни автора).
                            albumId = albumId,
                        )

                    // 3. Streaming loop по альбомам и песням (FR-BE-004).
                    //    Pass 186 (specs/186-zakroma-songs-fast-load): батч-flush по 50 песен.
                    //    Раньше `writer.flush() + out.flush()` после КАЖДОЙ песни — на 2500
                    //    песен / 30 альбомов это 5064 flush (×2 лишних syscall на песню). Теперь —
                    //    `StringBuilder`-буфер + flush раз в 50 песен: ~82 flush на стрим.
                    //    Контракт NDJSON НЕ меняется (5 типов сообщений), меняется только ритмика.
                    //    См. specs/186-zakroma-songs-fast-load/research.md R2 + contracts/stream-chunking.md.
                    //
                    //    ВАЖНО (Pass 186 hotfix): album-сообщение ОБЯЗАТЕЛЬНО flush'ится ДО
                    //    своих песен (отдельным writer.flush() + out.flush() после writer.write(album)).
                    //    Без этого album остаётся в BufferedWriter (8 KB) вместе с предыдущими
                    //    album'ами, и при flush пачки песен BufferedWriter авто-флашит ВСЕ накопленные
                    //    album'ы + 50 песен одним TCP-чанком. Фронт (NDJSON-парсер в
                    //    useZakromaStreamProgress.js) обрабатывает сообщения последовательно:
                    //    `song` всегда добавляется в `albums[albums.length - 1]` (последний
                    //    полученный album). Если album'ы пришли одним пакетом ПЕРЕД всеми песнями —
                    //    ВСЕ песни попадают в ПОСЛЕДНИЙ album, остальные альбомы остаются пустыми.
                    //    Инкремент по flush: 30 album + 50 batch = 80 (вместо 82). Не критично.
                    val flushEveryNSongs = 50
                    val songBuffer = StringBuilder(64 * 1024)
                    var bufferedSongCount = 0
                    var actualCount = 0L
                    for (zak in zakroma) {
                        for (album in zak.albums.sorted()) {
                            // album message — метаданные (без albumSettings, FR-BE-003).
                            // Album маркирует границу группы: фронт ожидает его ДО своих
                            // song-сообщений (sequential grouping, см.
                            // archive/docs/features/zakroma-stream-progress.md). Поэтому ПЕРЕД album
                            // сбрасываем накопленные песни предыдущего альбома (если есть) —
                            // иначе они придут в одном TCP-чанке с album'ом нового альбома и
                            // фронт обработает их как песни нового альбома.
                            if (bufferedSongCount > 0) {
                                writer.write(songBuffer.toString())
                                songBuffer.clear()
                                bufferedSongCount = 0
                                writer.flush()
                                out.flush()
                            }
                            writer.write(mapper.writeValueAsString(ZakromaStreamMessageDto.album(ZakromaAlbumMetaPublicDto.fromAlbum(album))))
                            writer.newLine()
                            writer.flush()
                            out.flush()
                            for (song in album.albumSongs) {
                                songBuffer.append(
                                    mapper.writeValueAsString(
                                        ZakromaStreamMessageDto.song(
                                            ZakromaAlbumSongPublicDto(
                                                id = song.id,
                                                track = song.track,
                                                songName = song.songName,
                                                onAir = song.onAir,
                                                datePublish = song.datePublish,
                                                airTimestamp = song.airTimestamp,
                                                songSubscriptionAvailable = song.songSubscriptionAvailable,
                                                alwaysFree = song.alwaysFree,
                                                freelyAvailableNow = song.freelyAvailableNow || catalogFreeActive,
                                                freeAccessWindowEndText = song.freeAccessWindowEndText,
                                                // Pass 239: иконка плеера без per-row readiness —
                                                // persistent-флаги Pass 100 (см. Song.isContentReady).
                                                // Стрим строит DTO напрямую, минуя fromZakroma(),
                                                // поэтому пробрасываем явно (без этого иконки
                                                // были серые). `song` здесь — ZakromaAlbumSong,
                                                // у которого `contentReady` уже заполнен в
                                                // buildFromSongs из song.isContentReady.
                                                idStatus = song.idStatus,
                                                contentReady = song.contentReady,
                                                // specs/293-skip-author-toggle: прокидываем флаг SKIP для UI бейджа.
                                                contentRemoved = song.contentRemoved,
                                            ),
                                        ),
                                    ),
                                )
                                songBuffer.append('\n')
                                bufferedSongCount++
                                actualCount++
                                if (bufferedSongCount >= flushEveryNSongs) {
                                    writer.write(songBuffer.toString())
                                    songBuffer.clear()
                                    bufferedSongCount = 0
                                    writer.flush()
                                    out.flush()
                                }
                            }
                        }
                    }
                    // Финальный flush — остаток песен, не заполнивший пачку.
                    if (bufferedSongCount > 0) {
                        writer.write(songBuffer.toString())
                        songBuffer.clear()
                        bufferedSongCount = 0
                        writer.flush()
                        out.flush()
                    }

                    // 4. done — финал (FR-BE-003: actualCount = реально отправленных песен,
                    //    FR-BE-008: должен совпадать с expectedCount, если фильтр не удалил).
                    writer.write(mapper.writeValueAsString(ZakromaStreamMessageDto.done(actualCount)))
                    writer.newLine()
                    writer.flush()
                    out.flush()
                } catch (e: Exception) {
                    // FR-BE-006: 200 + {"type":"error",...} при любой ошибке SQL/IO.
                    // НЕ отдаём 500 — иначе fetch не сможет прочитать тело.
                    try {
                        writer.write(mapper.writeValueAsString(ZakromaStreamMessageDto.error("Не удалось загрузить песни автора")))
                        writer.newLine()
                        writer.flush()
                        out.flush()
                    } catch (_: Exception) {
                        // Если даже error-сообщение не удалось записать — стрим уже
                        // сломан, ничего не поделать. Tomcat закроет соединение.
                    }
                } finally {
                    try {
                        writer.flush()
                        out.flush()
                    } catch (_: Exception) {
                        // ignore
                    }
                }
            }

        return ResponseEntity
            .ok()
            .contentType(MediaType("application", "x-ndjson"))
            .body(body)
    }

    /**
     * Принимает батч метрик NDJSON-стрима (FR-FE-010).
     *
     * Фронт при `pagehide` (через `navigator.sendBeacon`, fallback `fetch keepalive`)
     * шлёт массив [ZakromaStreamMetricDto] со всеми событиями стрима
     * (`zakroma_stream_start` / `_done` / `_error` / `_abort`). Каждое
     * регистрируется в `tbl_events` для последующего анализа (SC-004).
     *
     * **Возврат 200 даже при ошибках БД** — метрики не должны ломать UX
     * посетителя (страница уже закрывается через `pagehide`). Если БД
     * недоступна — событие просто теряется, это нормально (sampling loss).
     *
     * **Совместимо с `sendBeacon`**: `Content-Type`=`application/json`,
     * `Keep-Alive` через `keepalive: true` fallback.
     *
     * **Ограничение размера батча (аудит BR-015, OpenProject #378)**: тело запроса принималось
     * без верхней границы — при `client_max_body_size 200m` один запрос мог раздуть heap
     * (десериализация всего массива) и `tbl_events` (INSERT на каждый элемент). Теперь батч
     * длиннее [MAX_STREAM_METRICS_BATCH] отклоняется с 413 и НЕ пишется в БД.
     *
     * @see archive/docs/features/zakroma-stream-progress.md
     */
    @PostMapping("/zakroma/stream/metrics")
    fun zakromaStreamMetrics(
        @RequestBody metrics: List<ZakromaStreamMetricDto>,
        @RequestParam(required = false) anonId: String?,
        @RequestParam(required = false) referrer: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Unit> {
        if (metrics.isEmpty()) return ResponseEntity.ok().build()
        if (metrics.size > MAX_STREAM_METRICS_BATCH) {
            log.warn(
                "zakroma:stream:metrics: батч слишком большой size={} limit={} — отклонён",
                metrics.size,
                MAX_STREAM_METRICS_BATCH,
            )
            return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).build()
        }
        try {
            for (m in metrics) {
                // eventType берём из самого DTO (специализированный, НЕ CALL_REST),
                // чтобы админ-фильтры в tbl_events могли выделять stream-события
                // в отдельную категорию.
                val parameters: MutableMap<String, Any?> =
                    mutableMapOf(
                        "author" to m.author,
                        "firstChunkMs" to m.firstChunkMs,
                        "durationMs" to m.durationMs,
                        "expectedCount" to m.expectedCount,
                        "receivedCount" to m.receivedCount,
                        "streamAborted" to m.streamAborted,
                        "errorCategory" to m.errorCategory,
                    )
                mainController.doRegisterEvent(
                    mapOf(
                        "eventType" to m.eventType,
                        "restName" to RestName.ZAKROMA.dbValue,
                        "parameters" to parameters,
                        "anonId" to (anonId ?: ""),
                        "referrer" to (referrer ?: ""),
                    ),
                    request,
                    siteUserResolver.resolve(request)?.id ?: 0,
                )
            }
        } catch (e: Exception) {
            // Не падаем — метрики best-effort.
            println("zakromaStreamMetrics error: ${e.message}")
        }
        return ResponseEntity.ok().build()
    }

    @GetMapping("/songs")
    fun songs(
        @RequestParam(required = false) songName: String?,
        @RequestParam(required = false) author: String?,
        @RequestParam(required = false) text: String?,
        @RequestParam(required = false) album: String?,
        @RequestParam(required = false) anonId: String?,
        @RequestParam(required = false) referrer: String?,
        // Spec 262-search-pagination: опциональные параметры пагинации.
        // Если хотя бы один из них передан в запросе — возвращается PagedSongsDto
        // (с `totalCount`, `hasMore`); иначе — обратная совместимость со старым
        // форматом `List<SongPublicDto>` (FR-003 спеки). Допустимые `pageSize`:
        // 10 / 25 / 35 / 50 / 100; не из списка → 35. `page < 1` → 1.
        @RequestParam(required = false) page: Int?,
        @RequestParam(required = false) pageSize: Int?,
        request: HttpServletRequest,
    ): Any =
        songsWith(
            songName = songName,
            author = author,
            text = text,
            album = album,
            anonId = anonId,
            referrer = referrer,
            page = page,
            pageSize = pageSize,
            request = request,
        )

    /**
     * Тело `GET /songs` — вынесено из обработчика, чтобы поведение можно было проверить
     * без БД: загрузка песен, подсчёт и резолв автора — зависимости-параметры (швы),
     * прод-значения те же, что и раньше.
     *
     * Логику за статикой в проекте не мокают, а тестируют шов
     * (`knowledge/domains/karaoke-web/components/testing-controllers.md`, Правило 3):
     * `mockStatic`/`mockito-inline` в проекте нет, поэтому единственный способ проверить
     * счётчик — подменить его лямбдой.
     *
     * @see specs/390-songs-count
     */
    internal fun songsWith(
        songName: String?,
        author: String?,
        text: String?,
        album: String?,
        anonId: String?,
        referrer: String?,
        page: Int?,
        pageSize: Int?,
        request: HttpServletRequest,
        resolveAuthor: (String) -> List<AuthorAliasMatch> = { term -> Author.resolveByTerm(term, WORKING_DATABASE) },
        loadSongs: (Map<String, String>) -> List<Song> = { args ->
            Song.loadListFromDb(
                args,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
                withoutMarkersAndText = true,
            )
        },
        countSongs: (Map<String, String>) -> Int = { args -> Song.countMatchingAttr(args, database = WORKING_DATABASE) },
    ): Any {
        // Поиск по автору: сначала резолвим term (может быть и реальным именем, и алиасом —
        // солист/участник группы) через tbl_authors, затем ищем песни по НАБОРУ реальных имён.
        // Если совпадений в tbl_authors нет (автор не заведён как отслеживаемый) — фолбэк на
        // прежнее строгое равенство, чтобы не потерять существующее поведение поиска.
        val matches: List<AuthorAliasMatch> = if (!author.isNullOrEmpty()) resolveAuthor(author) else emptyList()
        val aliasByAuthor: Map<String, String> = aliasMapFor(matches)
        val attr: Map<String, String> =
            songFilterArgs(songName, author, text, album, onlyPublishedFor(request), matches)

        // Spec 262-search-pagination: нормализация параметров пагинации.
        // pageSize — whitelist [10, 25, 35, 50, 100]; не из списка → 35.
        // page — минимум 1; null → 1.
        val pageNormalized: Int = if (page == null || page < 1) 1 else page
        val pageSizeNormalized: Int =
            if (pageSize != null && pageSize in listOf(10, 25, 35, 50, 100)) pageSize else 35
        // Триггер обёртки: если клиент явно передал хотя бы один параметр пагинации.
        val usePagedResponse: Boolean = page != null || pageSize != null

        // Базовый фильтр без limit/offset для totalCount — иначе count(*) с
        // LIMIT/OFFSET семантически некорректен (вернёт размер страницы).
        // Для items — добавляем limit/offset, чтобы получить нужную порцию.
        val attrForItems: Map<String, String> =
            if (usePagedResponse) {
                attr + ("limit" to pageSizeNormalized.toString()) +
                    ("offset" to ((pageNormalized - 1) * pageSizeNormalized).toString())
            } else {
                attr
            }

        val song: List<Song> =
            if (isSearchTooShort(songName, author, album, text)) {
                emptyList()
            } else {
                loadSongs(attrForItems)
            }

        val data: MutableMap<String, Any> = mutableMapOf()
        if (!songName.isNullOrEmpty()) data["song_name"] = songName
        if (!author.isNullOrEmpty()) data["author"] = author
        if (!text.isNullOrEmpty()) data["text"] = text
        if (!album.isNullOrEmpty()) data["album"] = album
        // Spec 262-search-pagination: page/pageSize НЕ логируются в tbl_events
        // (избыточный шум для аналитики; не нужны для отчётов).
        mainController.doRegisterEvent(
            mapOf(
                "eventType" to EventType.CALL_REST.dbValue,
                "restName" to RestName.FILTER.dbValue,
                "parameters" to data,
                "anonId" to (anonId ?: ""),
                "referrer" to (referrer ?: ""),
            ),
            request,
            siteUserResolver.resolve(request)?.id ?: 0,
        )

        // KARAOKE-489: флаг акции считаем ОДИН раз на запрос (до map по песням) —
        // same-запросная консистентность и один tiny indexed-поиск, а не N запросов.
        val catalogFreeActive = catalogFreeAccess.isActiveNow(WORKING_DATABASE)
        val items =
            song.map {
                // Spec 261 (FR-006): URL превью обложки альбома и автора (поля `albumPictureUrl` /
                // `authorPictureUrl` в `SongPublicDto`) — фолбэк "" если картинки нет или данных
                // недостаточно (фронт показывает плейсхолдер «♪»/«👤»). Шаблон ключа — точно как
                // в `Pictures.storageFileNamePreview` и как использует `PublicPlaylistController`
                // для строк плейлиста (единый визуал с эталонной страницей).
                val albumUrl = albumPreviewUrlForSong(it)
                val authorUrl = authorPreviewUrlForName(it.author)
                val dto =
                    SongPublicDto.fromSong(
                        it,
                        includeDetails = false,
                        albumPictureUrl = albumUrl,
                        authorPictureUrl = authorUrl,
                        catalogFreeActive = catalogFreeActive,
                    )
                dto.copy(authorAlias = aliasByAuthor[dto.author.lowercase()] ?: "")
            }

        // Spec 262-search-pagination: возврат обёртки `PagedSongsDto` только если
        // клиент явно передал page/pageSize. Без параметров — старый формат
        // `List<SongPublicDto>` (FR-003, обратная совместимость).
        return if (usePagedResponse) {
            val totalCount =
                if (isSearchTooShort(songName, author, album, text)) {
                    0
                } else {
                    countSongs(attr)
                }
            val hasMore = (pageNormalized.toLong() * pageSizeNormalized) < totalCount
            PagedSongsDto(
                items = items,
                totalCount = totalCount.toLong(),
                page = pageNormalized,
                pageSize = pageSizeNormalized,
                hasMore = hasMore,
            )
        } else {
            items
        }
    }

    /**
     * Аргументы фильтра публичного поиска — общий источник правды для `GET /songs`
     * (и его `totalCount`) и `GET /songs/count` (счётчик). Оба эндпоинта зовут эту
     * функцию, поэтому `count` и `totalCount` для одних и тех же фильтров совпадают
     * структурно, а не «по совпадению» (KARAOKE-390).
     *
     * Функция чистая: БД не трогает — резолв автора (алиасы солиста/участника группы)
     * делает вызывающий и передаёт готовый список [matches].
     *
     * Ключи повторяют соглашения `Song.getWhereList`: `song_name`, `author` (строгое
     * равенство — фолбэк), `author_in` (набор имён, склейка [Song.AUTHOR_IN_DELIMITER]),
     * `text`, `song_album`, `id_status` (только для не-редактора).
     */
    internal fun songFilterArgs(
        songName: String?,
        author: String?,
        text: String?,
        album: String?,
        onlyPublishedFor: Boolean,
        matches: List<AuthorAliasMatch>,
    ): Map<String, String> {
        val attr: MutableMap<String, String> = mutableMapOf()
        if (!songName.isNullOrEmpty()) attr["song_name"] = songName
        if (!author.isNullOrEmpty()) {
            if (matches.isNotEmpty()) {
                attr["author_in"] = matches.joinToString(Song.AUTHOR_IN_DELIMITER) { it.author }
            } else {
                attr["author"] = author
            }
        }
        if (!text.isNullOrEmpty()) attr["text"] = text
        if (!album.isNullOrEmpty()) attr["song_album"] = album
        // Публичная поверхность прода — показываем только готовые песни (specs/013-song-status-filter),
        // кроме "редактора" — для него фильтр по статусу снят целиком (specs/017-editor-status-bypass).
        if (onlyPublishedFor) attr["id_status"] = ">=6"
        return attr
    }

    /**
     * Алиасы авторов, по которым реально совпал term — для поля `authorAlias` в DTO.
     * Ключ — имя автора в нижнем регистре (как сравнивается с `dto.author.lowercase()`).
     */
    internal fun aliasMapFor(matches: List<AuthorAliasMatch>): Map<String, String> =
        matches
            .filter { it.matchedAliases.isNotEmpty() }
            .associate { it.author.lowercase() to it.matchedAliases.joinToString(", ") }

    /**
     * Порог «слишком короткий поиск»: суммарная длина фильтров < 3 — результат пустой,
     * БД не спрашивается. Правило то же, что в `GET /songs` (обе проверки — одна
     * и та же функция, чтобы `/songs` и `/songs/count` вели себя одинаково).
     */
    internal fun isSearchTooShort(
        songName: String?,
        author: String?,
        album: String?,
        text: String?,
    ): Boolean = "${songName ?: ""}${author ?: ""}${album ?: ""}${text ?: ""}".length < 3

    /**
     * `GET /api/public/songs/count` — число песен по тем же фильтрам, что и у `GET /songs`.
     *
     * Ответ — ровно одно поле `{"count": N}`: фронту нужен счётчик (плашка «найдено N»,
     * превью фильтров, пагинация) там, где тянуть страницу песен ради одного числа невыгодно.
     *
     * Нового SQL нет: счёт — тот же `Song.countMatchingAttr`, что и `totalCount` в
     * `PagedSongsDto`, и по той же карте аргументов (`songFilterArgs`), поэтому значения
     * совпадают (KARAOKE-390). Видимость — та же (`onlyPublishedFor`), порог «< 3
     * символов» — тот же, и он срабатывает ДО любого обращения к БД (включая резолв
     * автора), то есть короткий запрос не ходит в базу вообще.
     *
     * Событие `RestName.FILTER` не пишется: фильтр в аналитике уже считается по
     * `GET /songs`, а второй вызов удвоил бы статистику фильтров.
     */
    @GetMapping("/songs/count")
    fun songsCount(
        @RequestParam(required = false) songName: String?,
        @RequestParam(required = false) author: String?,
        @RequestParam(required = false) text: String?,
        @RequestParam(required = false) album: String?,
        request: HttpServletRequest,
    ): SongsCountDto = songsCountWith(songName, author, text, album, request)

    /**
     * Тело `GET /songs/count` — вынесено из обработчика ради тестируемости без БД
     * (швы вместо моков статики — `testing-controllers.md`, Правило 3).
     *
     * @see specs/390-songs-count
     */
    internal fun songsCountWith(
        songName: String?,
        author: String?,
        text: String?,
        album: String?,
        request: HttpServletRequest,
        resolveAuthor: (String) -> List<AuthorAliasMatch> = { term -> Author.resolveByTerm(term, WORKING_DATABASE) },
        countSongs: (Map<String, String>) -> Int = { args -> Song.countMatchingAttr(args, database = WORKING_DATABASE) },
    ): SongsCountDto {
        // Короткий запрос — 0 без обращения к БД (в том числе без резолва автора).
        if (isSearchTooShort(songName, author, album, text)) return SongsCountDto(count = 0)
        val matches: List<AuthorAliasMatch> = if (!author.isNullOrEmpty()) resolveAuthor(author) else emptyList()
        val attr: Map<String, String> =
            songFilterArgs(songName, author, text, album, onlyPublishedFor(request), matches)
        return SongsCountDto(count = countSongs(attr).toLong())
    }

    // Spec 261 (FR-006): превью автора — `${author}/${author}.preview.author.png`. Дубль
    // PublicPlaylistController.authorPreviewUrl — намеренный (разные контроллеры, минимизируем
    // coupling; принцип тот же, что в FR-015 «минимальный diff бэка» — никаких общих helper'ов
    // вне PublicApiController). При пустом/некоректном имени — "" → плейсхолдер «👤» на фронте.
    private fun authorPreviewUrlForName(author: String): String {
        if (author.isBlank()) return ""
        val key = "$author/$author.preview.author.png"
        val encoded = URLEncoder.encode(key, StandardCharsets.UTF_8).replace("+", "%20")
        return "/minio/karaoke/$encoded"
    }

    // Spec 261 (FR-006): превью обложки альбома —
    // `${author}/${year} - ${album}/${author} - ${year} - ${album}.preview.album.png`.
    // Шаблон совпадает с `Pictures.storageFileNamePreview` и `PublicPlaylistController.albumPreviewUrl`.
    // Пустой/неполный набор полей → "" → плейсхолдер «♪» на фронте.
    private fun albumPreviewUrlForSong(song: Song): String {
        if (song.author.isBlank() || song.album.isBlank()) return ""
        val key = "${song.author}/${song.year} - ${song.album}/${song.author} - ${song.year} - ${song.album}.preview.album.png"
        val encoded = URLEncoder.encode(key, StandardCharsets.UTF_8).replace("+", "%20")
        return "/minio/karaoke/$encoded"
    }

    /**
     * Точечная загрузка песни для публичного SPA.
     *
     * Аудит BR-013 (OpenProject #378): эндпоинт отдавал ЛЮБУЮ песню по id — без
     * `id_status >= 6` и без проверки тега `SKIP`, — то есть анонимный посетитель получал
     * полный текст неопубликованной (черновиковой) песни, хотя все остальные публичные
     * выборки фильтруют по `id_status >= 6`. Теперь действует то же правило, что и в
     * `/api/public/songs`: не-редактору неопубликованная/SKIP-песня — 404 (как для
     * несуществующей), редактору (site-user с `isEditor`) — видна.
     */
    @GetMapping("/song/{id}")
    fun song(
        @PathVariable id: Long,
        @RequestParam(required = false) anonId: String?,
        @RequestParam(required = false) referrer: String?,
        request: HttpServletRequest,
    ): ResponseEntity<SongPublicDto?> {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        mainController.doRegisterEvent(
            mapOf(
                "eventType" to EventType.CALL_REST.dbValue,
                "restName" to RestName.SONG.dbValue,
                "parameters" to mapOf("id" to id),
                "anonId" to (anonId ?: ""),
                "referrer" to (referrer ?: ""),
            ),
            request,
            siteUserResolver.resolve(request)?.id ?: 0,
        )
        // FR-008 (self-assign): для self-assign-редакторов — батч-перетяжка активного задания
        // ровно по ЭТОЙ песне. Если песни нет или user не self-assign-editor — assignment:null.
        val me = siteUserResolver.resolve(request)
        val isSelfAssignEditor = me?.isEditor == true && me.canSelfAssignTasks
        val assignmentDto =
            if (isSelfAssignEditor && song != null) {
                SongAssignment
                    .loadBySongIds(
                        listOf(song.id),
                        WORKING_DATABASE,
                        storageService,
                        storageApiClient,
                    )[song.id]
                    ?.let { assignments ->
                        // BR-128: на песню может быть несколько назначений. Показываем
                        // назначение текущего редактора (если есть), иначе — детерминированно
                        // предпочтительное (активное/последнее), а не произвольную строку.
                        val myId = me?.id
                        assignments.firstOrNull { myId != null && it.assigneeId == myId } ?: assignments.firstOrNull()
                    }?.let { a ->
                        com.svoemesto.karaokeapp.model.SongAssignmentBriefDto(
                            id = a.id,
                            assigneeId = a.assigneeId,
                            assignedAt = a.assignedAt,
                            adminStatus = a.adminStatus,
                        )
                    }
            } else {
                null
            }
        // Неопубликованная/SKIP-песня анониму не показывается — 404, как для несуществующей
        // (не раскрываем сам факт существования черновика).
        if (song != null && onlyPublishedFor(request) && !isPubliclyVisible(song)) {
            log.warn(
                "public:api: song скрыта от не-редактора id={} idStatus={}",
                id,
                song.idStatus,
            )
            return ResponseEntity.notFound().build()
        }
        return ResponseEntity.ok(
            song?.let { s ->
                // specs/259-playlist-clickable-links: фронту нужен authorId для back-link из SongView
                // на /zakroma/<authorId>. Song.author — свободный текст (не FK), резолвим по имени
                // одним batch-запросом (Author.loadIdsByNames) — никаких лишних SQL при пустой БД,
                // при наличии записи в tbl_authors возвращается её id (null если автор удалён).
                val authorIds = Author.loadIdsByNames(listOf(s.author), WORKING_DATABASE)
                // KARAOKE-489: акция в каталожном DTO страницы песни.
                val catalogFreeActive = catalogFreeAccess.isActiveNow(WORKING_DATABASE)
                SongPublicDto
                    .fromSong(s, catalogFreeActive = catalogFreeActive)
                    .copy(assignment = assignmentDto, authorId = authorIds[s.author])
            },
        )
    }

    @PostMapping("/events")
    fun events(
        @RequestParam(required = true) data: Map<String, Any>,
        request: HttpServletRequest,
    ): Map<String, Any?> {
        val ok = mainController.doRegisterEvent(data, request, siteUserResolver.resolve(request)?.id ?: 0)

        // Скрытый «жест разблокировки» больше НЕ является основанием доступа (спека 557,
        // OpenProject #358, аудит BR-018): публичный эндпоинт событий принимает и учитывает
        // обычные клики по метаданным песни, но НИКОГДА не возвращает значение, пригодное как
        // ключ доступа к платному контенту (FR-001, FR-007). Право на полный доступ проверяется
        // в момент отдачи байт — см. PlayerAccessService.
        // Поле `meta` в ответе сохранено (формат публичных ответов не меняется, FR-014), но его
        // значение всегда null — ответ ничего не сообщает вызывающему о доступе.
        return mapOf("ok" to ok, "meta" to null)
    }

    /**
     * Картинка песни (альбом 400x400). Rate-limit 60 req/мин на IP применяется через
     * [com.svoemesto.karaokeweb.services.RateLimitInterceptor], зарегистрированный в
     * `WebMvcConfig` (см. `site-traffic-resilience.md` / FR-010 / SC-008).
     *
     * Аудит BR-013: картинка неопубликованной/SKIP-песни анониму не отдаётся — 404 (та же
     * проверка видимости, что и для `GET /api/public/song/{id}`).
     *
     * @see archive/docs/features/site-traffic-resilience.md (FR-010)
     */
    @GetMapping("/song-picture/{id}")
    fun songPicture(
        @PathVariable id: Long,
        request: HttpServletRequest,
    ): ResponseEntity<ByteArray> {
        val bucket = "karaoke"
//        val cacheKey = "song_banner_$id.png"

//        if (storageService.fileExists(bucket, cacheKey)) {
//            val bytes = storageService.downloadFile(bucket, cacheKey).use { it.readBytes() }
//            return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(bytes)
//        }

        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
                ?: return ResponseEntity.notFound().build()

        if (onlyPublishedFor(request) && !isPubliclyVisible(song)) {
            log.warn("public:api: картинка песни скрыта от не-редактора id={} idStatus={}", id, song.idStatus)
            return ResponseEntity.notFound().build()
        }

        val albumPicName = "${song.author} - ${song.year} - ${song.album}"
        val albumPic =
            Pictures.getPictureByName(
                albumPicName,
                WORKING_DATABASE,
                storageService,
                storageApiClient,
                ignoreUseInList = false,
            )
        val authorPic =
            Pictures.getPictureByName(
                song.author,
                WORKING_DATABASE,
                storageService,
                storageApiClient,
                ignoreUseInList = false,
            )

        val frameW = 800
        val frameH = 194
        val resultImage = BufferedImage(frameW, frameH, BufferedImage.TYPE_INT_ARGB)
        val g = resultImage.graphics as Graphics2D
        g.color = Color.BLACK
        g.fillRect(0, 0, frameW, frameH)

        fun loadFromMinIO(fileName: String): BufferedImage? = fetchFromMinIO(fileName)?.let { ImageIO.read(ByteArrayInputStream(it)) }

        loadFromMinIO(albumPic?.storageFileName ?: "")?.let {
            g.drawImage(resizeBufferedImage(it, 154, 154), 20, 20, null)
        }
        loadFromMinIO(authorPic?.storageFileName ?: "")?.let {
            g.drawImage(resizeBufferedImage(it, 385, 154), 294, 20, null)
        }
        g.dispose()

        val out = ByteArrayOutputStream()
        ImageIO.write(resultImage, "png", out)
        val bytes = out.toByteArray()
//        storageService.uploadFile(bucket, cacheKey, ByteArrayInputStream(bytes), bytes.size.toLong())
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(bytes)
    }

    /**
     * VK-картинка песни (автор 1000x400). Rate-limit 60 req/мин на IP применяется через
     * [com.svoemesto.karaokeweb.services.RateLimitInterceptor], зарегистрированный в
     * `WebMvcConfig` (см. `site-traffic-resilience.md` / FR-010 / SC-008).
     *
     * Аудит BR-013: та же проверка видимости, что и для `GET /api/public/song/{id}` —
     * неопубликованная/SKIP-песня анониму не отдаётся (404).
     *
     * @see archive/docs/features/site-traffic-resilience.md (FR-010)
     */
    @GetMapping("/song-vk-image/{id}")
    fun songVkImage(
        @PathVariable id: Long,
        request: HttpServletRequest,
    ): ResponseEntity<ByteArray> {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
                ?: return ResponseEntity.notFound().build()

        if (onlyPublishedFor(request) && !isPubliclyVisible(song)) {
            log.warn("public:api: vk-картинка песни скрыта от не-редактора id={} idStatus={}", id, song.idStatus)
            return ResponseEntity.notFound().build()
        }

        val cacheFile = File("/tmp/vk_$id.png")
        val bucket = "karaoke"
        val albumPicName = "${song.author} - ${song.year} - ${song.album}"
        val albumPic =
            Pictures.getPictureByName(
                albumPicName,
                WORKING_DATABASE,
                storageService,
                storageApiClient,
                ignoreUseInList = false,
            )
        val authorPic =
            Pictures.getPictureByName(
                song.author,
                WORKING_DATABASE,
                storageService,
                storageApiClient,
                ignoreUseInList = false,
            )

        val albumFilePath = "${song.author}/${song.year} - ${song.album}/$albumPicName.album.png"
        val authorFilePath = "${song.author}/${song.author}.author.png"

        if (cacheFile.exists()) {
            val cached = cacheFile.readBytes()
            // specs/130-vk-preview-generation: защита от чтения частично записанного/повреждённого
            // кэша. Проверяем PNG magic-signature (8 байт) — дешёвая и достаточная защита,
            // поскольку генерация теперь атомарна (см. ниже) и валидный файл не может иметь
            // мусор в первых 8 байтах.
            if (cached.isNotEmpty() && isPngSignature(cached)) {
                return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(cached)
            }
            // Повреждённый или пустой кэш — удаляем и регенерируем.
            cacheFile.delete()
        }

        val albumBytes = fetchFromMinIO(albumFilePath)
        val authorBytes = fetchFromMinIO(authorFilePath)

        if (albumBytes == null || authorBytes == null) {
            return ResponseEntity
                .status(HttpStatus.FOUND)
                .header(HttpHeaders.LOCATION, "/KARAOKE_LOGO.png")
                .build()
        }

        val frameW = 1200
        val frameH = 630
        val padding = 20
        val picAreaH = 176
        val albumW = ((frameW - 3 * padding) / 3.5).toInt()
        val albumH = albumW
        val authorW = (albumW * 2.5).toInt()
        val authorH = albumH

        val resultImage = BufferedImage(frameW, frameH, BufferedImage.TYPE_INT_ARGB)
        val g = resultImage.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color = Color.BLACK
        g.fillRect(0, 0, frameW, frameH)

        g.drawImage(resizeBufferedImage(ImageIO.read(ByteArrayInputStream(albumBytes)), albumW, albumH), padding, padding, null)
        g.drawImage(
            resizeBufferedImage(ImageIO.read(ByteArrayInputStream(authorBytes)), authorW, authorH),
            albumW + 2 * padding,
            padding,
            null,
        )

        val textAreaW = frameW - 2 * padding
        val textAreaH = frameH - picAreaH
        val songText = song.songName
        val baseFont =
            PublicApiController::class.java
                .getResourceAsStream("/Roboto-Black.ttf")
                ?.let { Font.createFont(Font.TRUETYPE_FONT, it) }
                ?: Font("SansSerif", Font.PLAIN, 10)
        var fontSize = textAreaH
        var font = baseFont.deriveFont(fontSize.toFloat())
        g.font = font
        while (g.fontMetrics.stringWidth(songText) > textAreaW && fontSize > 8) {
            fontSize--
            font = baseFont.deriveFont(fontSize.toFloat())
            g.font = font
        }
        g.color = Color(255, 255, 127)
        val fm = g.fontMetrics
        val textX = padding + maxOf(0, (textAreaW - fm.stringWidth(songText)) / 2)
        val textY = picAreaH + (textAreaH + fm.ascent - fm.descent) / 2
        g.drawString(songText, textX, textY)

        g.dispose()

        val out = ByteArrayOutputStream()
        ImageIO.write(resultImage, "png", out)
        val bytes = out.toByteArray()
        writeAtomically(cacheFile, bytes)

        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(bytes)
    }

    /**
     * Атомарная запись PNG в [target]: пишем во временный файл в той же директории и затем
     * [Files.move] с [StandardCopyOption.ATOMIC_MOVE]. На файловых системах без поддержки
     * `ATOMIC_MOVE` (например, некоторые сетевые FS) — fallback на обычную замену
     * `REPLACE_EXISTING`. Параллельный читатель увидит либо старый файл, либо новый,
     * но не частично записанный (specs/130-vk-preview-generation).
     */
    private fun writeAtomically(
        target: File,
        bytes: ByteArray,
    ) {
        val tempFile = File(target.parentFile, "${target.name}.tmp.${System.nanoTime()}")
        try {
            tempFile.writeBytes(bytes)
            try {
                Files.move(tempFile.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tempFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            tempFile.delete()
            throw e
        }
    }

    /** Проверяет PNG magic signature (8 байт: 89 50 4E 47 0D 0A 1A 0A). */
    private fun isPngSignature(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        return bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
    }

    @GetMapping("/picture")
    fun picture(
        @RequestParam file: String,
    ): ResponseEntity<Void> {
        // Redirect to nginx MinIO proxy — nginx runs on the host (MTU=1450) so large TCP packets
        // are not silently dropped the way they are when Java in Docker (MTU=1500) talks to
        // the remote MinIO server across an ens3 interface with MTU=1450.
        val encodedPath =
            file.split("/").joinToString("/") { segment ->
                java.net.URLEncoder
                    .encode(segment, Charsets.UTF_8)
                    .replace("+", "%20")
            }
        return ResponseEntity
            .status(HttpStatus.FOUND)
            .location(URI.create("/minio/karaoke/$encodedPath"))
            .build()
    }
}
