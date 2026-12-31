package com.svoemesto.karaokeweb.controllers

import com.svoemesto.karaokeweb.WORKING_DATABASE

import com.fasterxml.jackson.databind.ObjectMapper
import com.svoemesto.karaokeapp.KaraokeFileType
import com.svoemesto.karaokeapp.model.EventType
import com.svoemesto.karaokeapp.model.PlayerAction
import com.svoemesto.karaokeapp.model.Song
import com.svoemesto.karaokeapp.model.SongAssignment
import com.svoemesto.karaokeapp.model.SongAssignmentDraft
import com.svoemesto.karaokeapp.model.Subscription
import com.svoemesto.karaokeapp.rightFileName
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.StorageApiClient
import com.svoemesto.karaokeweb.services.PlayerAccessService
import com.svoemesto.karaokeweb.services.CatalogFreeAccess
import com.svoemesto.karaokeweb.services.PlayerGestureUnlockService
import com.svoemesto.karaokeweb.services.PlayerSongLoader
import com.svoemesto.karaokeweb.services.SiteUserResolver
import com.svoemesto.karaokeweb.services.SongShareLinkService
import com.svoemesto.karaokeweb.services.SkipTag
import com.svoemesto.karaokeweb.util.Mp3Trimmer
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import kotlinx.serialization.json.Json
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.*
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Онлайн-плеер для публичного сайта (karaoke-public). Токен доступа к плееру выдаётся двумя
 * путями: (1) открыто, через [access] — страница песни сама решает по статусу "в эфире"/премиум,
 * можно ли встроить плеер вместо видео ВК / вместо сообщения об ожидании; (2) редакторское
 * задание — токен, привязанный к конкретному заданию (предпросмотр неодобренной разметки).
 *
 * ВАЖНО (спека 557, OpenProject #358, аудит BR-018): токен — НЕ право на платный контент.
 * Раньше двойная авторизация ("валидный токен ИЛИ share-сессия") считалась достаточным
 * основанием для отдачи полных mp3 — а токен одинаково выдавался легитимному пути и
 * "скрытому жесту", который анонимный посетитель минтил публичным POST /api/public/events.
 * Теперь право проверяется В МОМЕНТ ЗАПРОСА: [PlayerAccessService.evaluate] перечитывает
 * публичность песни, премиум, подписку, гостевую share-сессию и владение заданием редактора.
 * Без действующего права полный файл и полная разметка не выдаются — посетитель получает
 * демо-фрагмент (обрезанный на сервере) либо 404, если не предъявил ни токена, ни сессии.
 * Без токена (или с чужим/просроченным) файловые эндпоинты (fileminus.mp3 и т.п.) ведут себя
 * как несуществующий ресурс (404).
 *
 * ДЕМО-РЕЖИМ: если контент готов ([stemsReady] — персистентные флаги idStatus>=6 + оба стема
 * + обе картинки, без единого живого обращения к MinIO, см. ниже), но пользователь не может
 * смотреть целиком (не премиум/не подписан/не "в эфире"), [access] всё равно выдаёт токен — но демо-токен,
 * ограниченный ДИАПАЗОНОМ (см. Song.demoFragmentStartSeconds/demoFragmentEndSeconds — фрагмент
 * "первый куплет (текст группы 0) минус отступ под фейд-ин" по маркерам разметки; куплет закрывает
 * смена группы или принудительная пустая строка). Ограничение применяется на СЕРВЕРЕ в двух местах:
 * [stemResponse] обрезает байты стема через [Mp3Trimmer] (полный файл физически не отдаётся —
 * тот же принцип, что и у постоянно-публичного URL, см. комментарий у stemResponse ниже), а
 * [playerData] обрезает список маркеров ДО диапазона и ПЕРЕБАЗИРУЕТ их время (вычитает начало
 * диапазона), чтобы совпадать с обрезанным аудио, которое для плеера снова "начинается с нуля".
 * Различить обычный и демо-токен на фронте позволяют поля isDemo/demoFadeInSeconds в ответах
 * [access]/[playerData] — demoFadeInSeconds задаёт длину фейд-ина в начале фрагмента.
 *
 * ВАЖНО: karaoke-web выполняется на другом хосте, чем karaoke-app (тот, где физически лежат FLAC
 * и работает Demucs/ffmpeg) — доступа к локальным путям вроде Song.accompanimentNameFlac у
 * этого процесса нет и быть не может (кроме того, обращение к ним из процесса karaoke-web роняет
 * его целиком, см. IllegalStateException: Property APP_WORK_ON_SERVER should be initialized before
 * get — Song.rootFolder тянет за собой инициализацию karaoke-app, которая тут никогда не
 * происходит; тот же класс проблем уже отмечен комментарием в SongPublicDto.kt).
 * Поэтому стемы читаются ИСКЛЮЧИТЕЛЬНО из MinIO (storageService, как и картинки в
 * PublicApiController) — их туда лениво заливает karaoke-app (см. ApiController.pushMp3ToStorage),
 * при каждом обращении к admin-эндпоинтам fileminus.mp3/filevoice.mp3/filebass.mp3/filedrums.mp3.
 * Если админ ни разу не открывал плеер для песни — стемов в MinIO ещё нет, и публичный плеер
 * корректно покажет "песня пока не может быть проиграна" вместо падения.
 *
 * ГОТОВНОСТЬ (см. [stemsReady]) больше не проверяется живым обращением к MinIO — раньше это были
 * 2 HEAD-запроса на КАЖДЫЙ вызов [access]/[readiness], что било по MinIO на каждый показ списка
 * песен (Закрома/Поиск). Теперь готовность — персистентные булевы поля Song (см.
 * deploy/karaoke-db/26_player_readiness_flags.sql), которые karaoke-app проставляет точечно в
 * момент успешной заливки файла в хранилище и сверяет через HealthReport. [existsInMinIO] всё ещё
 * используется — но только для отдачи самих байт (stemResponse/fetchFromMinIO) и для необязательных
 * bass/drums-полей в [playerData], которые не входят в гейт готовности.
 */

/**
 * Контроллер (HTTP/WebSocket endpoints) для public player .
 *
 * @see AGENTS.md
 */
@RestController
@RequestMapping("/api/public/player")
class PublicPlayerController(
    private val storageService: KaraokeStorageService,
    private val storageApiClient: StorageApiClient,
    private val gestureUnlockService: PlayerGestureUnlockService,
    private val accessService: PlayerAccessService,
    private val songLoader: PlayerSongLoader,
    private val siteUserResolver: SiteUserResolver,
    private val mainController: MainController,
    private val shareLinkService: SongShareLinkService,
    // Новогодняя акция (KARAOKE-489): флаг бесплатного прослушивания всей коллекции.
    // По умолчанию — живой хелпер; в тестах подменяется fake-подклассом (шов).
    private val catalogFreeAccess: CatalogFreeAccess = CatalogFreeAccess(),
    @Value("\${storage.proxy-url}") private val minioProxyUrl: String,
) {
    private val bucket = "karaoke"
    private val lenientJson = Json { ignoreUnknownKeys = true }

    // Живая проверка права доступа в момент отдачи байт/разметки (FR-002, FR-004). Токен сам по
    // себе НЕ является правом на платный контент: он указывает, что проверять (id пользователя,
    // id задания редактора), а решение принимается здесь и сейчас — публичность песни, живой
    // премиум, живая подписка, гостевая share-сессия, владение заданием. Без действующего права
    // полный файл не отдаётся: посетитель получает демо-фрагмент либо 404.
    private fun accessDecision(
        song: Song,
        token: String?,
        session: String?,
    ): PlayerAccessService.AccessDecision = accessService.evaluate(song, token, session)

    // Живая проверка премиум-статуса — намеренно не кэшируется в токене плеера, чтобы бан/снятие
    // премиума посреди 30-минутного TTL токена плеера подействовали немедленно.
    private fun isPremiumUser(request: HttpServletRequest): Boolean = siteUserResolver.resolve(request)?.isEffectivePremium == true

    // Оформлена ли у текущего пользователя бессрочная подписка именно на эту песню (scope=SONG).
    // Отдельная ветка доступа от isPremiumUser — подписка на одну песню не даёт isEffectivePremium.
    private fun isSubscribedToSong(
        request: HttpServletRequest,
        id: Long,
    ): Boolean {
        val userId = siteUserResolver.resolve(request)?.id ?: return false
        return Subscription.isSubscribedToSong(userId, id, WORKING_DATABASE, storageService, storageApiClient)
    }

    // Готовность — персистентные флаги (см. deploy/karaoke-db/26_player_readiness_flags.sql),
    // проставляемые karaoke-app в момент успешной заливки стема/картинки в хранилище и сверяемые
    // HealthReport'ом. НИКАКИХ обращений к MinIO здесь больше нет — раньше стемы проверялись через
    // 2 живых HEAD-запроса на каждый вызов, что било по MinIO на каждый показ списка песен.
    // Делегирует в Song.isContentReady — единственный источник истины для этого условия (см. KDoc
    // Song.isContentReady, specs/089-auto-news-song-release).
    private fun stemsReady(song: Song): Boolean = song.isContentReady

    /** Тег `SKIP` — контент снят по требованию правообладателя (specs/293-skip-author-toggle). */
    private fun hasSkipTag(tags: String?): Boolean = SkipTag.hasSkipTag(tags)

    /**
     * Решает, можно ли прямо сейчас показать на странице песни встроенный онлайн-плеер вместо
     * видео ВК (для "в эфире") или сообщения об ожидании (для остального). Не требует секретного
     * жеста — это открытая, документированная точка входа для обычного показа плеера.
     */
    @GetMapping("/{id}/access")
    fun access(
        @PathVariable id: Long,
        @RequestParam(required = false) session: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Map<String, Any?>> {
        val song = loadSong(id) ?: return ResponseEntity.notFound().build()
        val ready = stemsReady(song)
        // Пользователь резолвится один раз: его id кладётся в выдаваемый токен, чтобы право можно
        // было перепроверить в момент отдачи байт (аудио-эндпоинты не получают заголовок
        // Authorization — см. PlayerAccessService).
        val me = siteUserResolver.resolve(request)
        val userId = me?.id
        val premium = me?.isEffectivePremium == true
        val subscribed = !premium && isSubscribedToSong(request, id)
        // Share-сессия: если есть валидный session и контент готов — гость смотрит плеер.
        // canExport всегда false для гостя (Clarifications Q1: гость НЕ скачивает стемы).
        val shareGuest = ready && session != null && shareLinkService.validateShareSession(session, id) != null
        // Аудит BR-022 (OpenProject #378): SKIP-контент (песня снята по требованию правообладателя)
        // не отдаётся публичными путями — «эфир / премиум / подписка» больше не являются
        // достаточным основанием. Исключение — пользователи с флагом `canWorkWithSkipped`
        // (автор/владелец контента, specs/293-skip-author-toggle). Тот же рубеж продублирован в
        // `PlayerAccessService` — он проверяется в момент отдачи байт.
        val contentBlocked = hasSkipTag(song.tags) && me?.canWorkWithSkipped != true
        // Новогодняя акция (KARAOKE-489/483): в период акции вся коллекция доступна на
        // прослушивание всем (FR-001). Флаг НЕ затрагивает canExport (FR-002) и SKIP-гейт.
        val catalogFreeActive = catalogFreeAccess.isActiveNow(WORKING_DATABASE)
        val canWatch = ready && !contentBlocked && (song.isFreelyAvailableNow || catalogFreeActive || premium || subscribed || shareGuest)
        val canExport = canWatch && premium && !shareGuest
        // Демо-режим: контент готов, но полного доступа нет — вместо отказа выдаём токен,
        // ограниченный диапазоном (фрагмент "куплет минус отступ под фейд-ин"), чтобы не-премиум
        // мог послушать и оценить разметку/качество перед подпиской.
        // Для SKIP-контента демо-фрагмент тоже не выдаётся (compliance).
        val isDemo = ready && !canWatch && !contentBlocked
        val demoFadeInSeconds = if (isDemo) song.demoFragmentFadeInSeconds else null
        val token =
            when {
                canWatch -> gestureUnlockService.issueDirectAccessToken(id, userId)
                isDemo ->
                    gestureUnlockService.issueDemoAccessToken(
                        id,
                        song.demoFragmentStartSeconds,
                        song.demoFragmentEndSeconds,
                        userId,
                    )
                else -> null
            }
        if (canWatch || isDemo) {
            // source=list — клик по иконке плеера в таблице «Закрома»/«Поиск» (осознанное открытие
            // новой вкладкой) логируется как OPENED; заход на страницу песни (пассивный показ
            // встроенного плеера) — как SHOWN.
            val linkType =
                if (request.getParameter("source") == "list") {
                    PlayerAction.OPENED.dbValue
                } else {
                    PlayerAction.SHOWN.dbValue
                }
            mainController.doRegisterEvent(
                mapOf(
                    "eventType" to EventType.PLAYER.dbValue,
                    "linkType" to linkType,
                    "songId" to id.toString(),
                    "anonId" to (request.getParameter("anonId") ?: ""),
                ),
                request,
                userId ?: 0,
            )
        }
        return ResponseEntity.ok(
            mapOf(
                "ready" to ready,
                "isPremiumUser" to premium,
                "canWatch" to canWatch,
                "canExport" to canExport,
                "isDemo" to isDemo,
                "demoFadeInSeconds" to demoFadeInSeconds,
                "token" to token,
            ),
        )
    }

    /**
     * Пакетная проверка готовности плеера для списка песен (иконка плеера в таблицах «Закрома»/
     * «Поиск»). НИЧЕГО не логирует и НЕ выдаёт токенов — только сообщает, можно ли прямо сейчас
     * открыть плеер для каждой песни, чтобы фронт отрисовал активную/недоступную иконку (сам показ
     * плеера и его логирование происходят позже, по клику, через [access] с source=list).
     *
     * Премиум резолвится один раз на весь запрос. Возвращаемые поля на песню:
     *  - contentReady — премиум-независимая готовность контента ([stemsReady]: idStatus>=6 + оба
     *    стема + обе картинки (персистентные флаги Song, БЕЗ обращения к MinIO) + непустые
     *    маркеры). Нужна фронту, чтобы отличить «золотую» монетку (контент готов, премиум смог бы
     *    открыть плеер прямо сейчас) от «серебряной» (ещё не готов).
     *  - watchable (= ready, для обратной совместимости) — может ли ПРЯМО СЕЙЧАС открыть плеер сам
     *    запрашивающий: contentReady && (isFreelyAvailableNow || premium) — см.
     *    Song.isFreelyAvailableNow (specs/143-song-free-access-window: бесплатно доступна, если
     *    помечена "всегда бесплатно" или эфир наступил и окно в 1 месяц ещё не истекло). Управляет
     *    активностью иконки плеера.
     * Короткого замыкания по (isFreelyAvailableNow||premium) больше нет — [stemsReady] нужен и для
     * недоступных бесплатно песен,
     * чтобы вычислить contentReady для монетки. Батч больше не бьёт по MinIO (раньше — 2 HEAD на
     * песню, смягчённые чанками/параллелизмом на фронте, см. usePlayerReadiness.js), т.к. readiness
     * теперь строится только из уже загруженных полей Song.
     */
    @PostMapping("/readiness")
    fun readiness(
        @RequestParam ids: String,
        request: HttpServletRequest,
    ): ResponseEntity<Map<String, Any?>> {
        val premium = isPremiumUser(request)
        val songIds = ids.split(",").mapNotNull { it.trim().toLongOrNull() }.distinct()
        // Батч-проверка подписок на песню одним запросом (не премиуму — премиум уже видит всё).
        val userId = if (premium) 0L else (siteUserResolver.resolve(request)?.id ?: 0L)
        val subscribedIds =
            if (premium) {
                emptySet()
            } else {
                Subscription.subscribedSongIds(userId, songIds, WORKING_DATABASE, storageService, storageApiClient)
            }
        // Новогодняя акция (KARAOKE-489/483): одно чтение флага на запрос батча.
        val catalogFreeActive = catalogFreeAccess.isActiveNow(WORKING_DATABASE)
        val items =
            songIds.associate { id ->
                val song = loadSong(id)
                val contentReady = song != null && stemsReady(song)
                // Новогодняя акция (KARAOKE-489/483): то же акционное слагаемое в батч-решении.
                val watchable = contentReady && (song!!.isFreelyAvailableNow || catalogFreeActive || premium || id in subscribedIds)
                id.toString() to mapOf("ready" to watchable, "watchable" to watchable, "contentReady" to contentReady)
            }
        return ResponseEntity.ok(mapOf("items" to items))
    }

    // Same template HealthReport.kt/ApiController.pushMp3ToStorage use for every KaraokeFileType
    // with a REMOTE_STORAGE location: "${song.storageFileName}${suffix}.${extention}" — suffix
    // already carries its own leading dot (e.g. ".accompaniment"), NOT a dash.
    private fun stemStorageKey(
        song: Song,
        fileType: KaraokeFileType,
    ) = "${song.storageFileName}${fileType.suffix}.${fileType.extention}"

    // Тот же формат ключа, что HealthReport.kt использует для PICTURE_ALBUM/PICTURE_AUTHOR — ЧИСТАЯ
    // строковая формула, без обращения к song.pictureAlbum/pictureAuthor. Эти геттеры трогают
    // rootFolder и валят процесс karaoke-web, если для песни ещё нет строки в tbl_pictures и они
    // пытаются лениво создать её из локального файла (см. предупреждение в комментарии класса выше).
    private fun pictureAlbumStorageKey(song: Song) =
        "${song.author}/${song.year} - ${song.album}/${song.author} - ${song.year} - " +
            "${song.album}${KaraokeFileType.PICTURE_ALBUM.suffix}.${KaraokeFileType.PICTURE_ALBUM.extention}"

    private fun pictureAuthorStorageKey(song: Song) =
        "${song.author}/${song.author}${KaraokeFileType.PICTURE_AUTHOR.suffix}.${KaraokeFileType.PICTURE_AUTHOR.extention}"

    private fun encodedProxyPath(storageKey: String): String =
        storageKey.split("/").joinToString("/") { segment ->
            java.net.URLEncoder
                .encode(segment, Charsets.UTF_8)
                .replace("+", "%20")
        }

    // HEAD-запрос через nginx-прокси — минует MinIO SDK и MTU-проблему Docker bridge
    private fun existsInMinIO(storageKey: String): Boolean =
        try {
            val conn =
                java.net
                    .URL("$minioProxyUrl/minio/karaoke/${encodedProxyPath(storageKey)}")
                    .openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.connectTimeout = 5_000
            conn.readTimeout = 5_000
            conn.responseCode == 200
        } catch (e: Exception) {
            false
        }

    // GET-запрос через nginx-прокси — для ZIP-экспорта (.smkaraoke)
    private fun fetchFromMinIO(storageKey: String): ByteArray? =
        try {
            val conn =
                java.net
                    .URL("$minioProxyUrl/minio/karaoke/${encodedProxyPath(storageKey)}")
                    .openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 120_000
            if (conn.responseCode == 200) conn.inputStream.use { it.readBytes() } else null
        } catch (e: Exception) {
            null
        }

    // Байты стема проксируются напрямую через этот же токен-защищённый эндпоинт — НЕ 302-редиректом
    // на статический /minio/-путь. Редирект на постоянный публичный URL раньше был единственной
    // защитой (только на входе): токен проверялся один раз, а полученный браузером конечный адрес
    // MinIO дальше был доступен бессрочно и без проверки токена вообще (закладка/шаринг ссылки/кэш
    // download-менеджера обходили токен и его 30-минутный TTL). Проксирование байтов устраняет этот
    // постоянный публичный URL — каждый запрос снова проверяет token.
    private fun stemResponse(
        song: Song,
        fileType: KaraokeFileType,
        demoRange: PlayerGestureUnlockService.DemoRange?,
    ): ResponseEntity<ByteArray> {
        val storageKey = stemStorageKey(song, fileType)
        val bytes = fetchFromMinIO(storageKey) ?: return ResponseEntity.notFound().build()
        // Демо-токен — обрезаем байты стема на границе mp3-фрейма (Mp3Trimmer), чтобы полный
        // файл физически не покидал сервер. Обычный токен получает bytes как есть.
        val payload = if (demoRange != null) Mp3Trimmer.trimToRange(bytes, demoRange.startSeconds, demoRange.endSeconds) else bytes
        return ResponseEntity.ok().contentType(MediaType.valueOf("audio/mpeg")).body(payload)
    }

    private fun loadSong(id: Long) = songLoader.load(id)

    @GetMapping("/{id}/fileminus.mp3")
    fun fileAccompaniment(
        @PathVariable id: Long,
        @RequestParam token: String?,
        @RequestParam(required = false) session: String?,
    ): ResponseEntity<ByteArray> = stemEndpoint(id, token, session, KaraokeFileType.MP3_ACCOMPANIMENT)

    @GetMapping("/{id}/filevoice.mp3")
    fun fileVocals(
        @PathVariable id: Long,
        @RequestParam token: String?,
        @RequestParam(required = false) session: String?,
    ): ResponseEntity<ByteArray> = stemEndpoint(id, token, session, KaraokeFileType.MP3_VOCAL)

    @GetMapping("/{id}/filebass.mp3")
    fun fileBass(
        @PathVariable id: Long,
        @RequestParam token: String?,
        @RequestParam(required = false) session: String?,
    ): ResponseEntity<ByteArray> = stemEndpoint(id, token, session, KaraokeFileType.MP3_BASS)

    @GetMapping("/{id}/filedrums.mp3")
    fun fileDrums(
        @PathVariable id: Long,
        @RequestParam token: String?,
        @RequestParam(required = false) session: String?,
    ): ResponseEntity<ByteArray> = stemEndpoint(id, token, session, KaraokeFileType.MP3_DRUMS)

    // Общий путь отдачи стема: право проверяется В МОМЕНТ ЗАПРОСА (PlayerAccessService), и только
    // потом решается, отдавать полный файл, демо-фрагмент или ничего (FR-002, FR-004, FR-005).
    private fun stemEndpoint(
        id: Long,
        token: String?,
        session: String?,
        fileType: KaraokeFileType,
    ): ResponseEntity<ByteArray> {
        val song = loadSong(id) ?: return ResponseEntity.notFound().build()
        val decision = accessDecision(song, token, session)
        if (!decision.allowed) return ResponseEntity.notFound().build()
        return stemResponse(song, fileType, decision.demoRange)
    }

    @GetMapping("/{id}/playerdata")
    fun playerData(
        @PathVariable id: Long,
        @RequestParam token: String?,
        @RequestParam(required = false) session: String?,
        request: HttpServletRequest,
    ): ResponseEntity<Map<String, Any?>> {
        val song = loadSong(id) ?: return ResponseEntity.notFound().build()
        // Право проверяется в момент запроса (FR-002, FR-004): решение одно и то же, что и для
        // отдачи байт стемов, поэтому playerdata и сами стемы не могут разойтись.
        val decision = accessDecision(song, token, session)
        if (!decision.allowed) return ResponseEntity.notFound().build()
        // Гость по share-сессии не может экспортировать стемы (Clarifications Q1). Свой доступ
        // (премиум/подписка/публичность песни) — экспорт разрешён как обычно.
        val shareGuest = decision.shareGuest

        // Если токен был выдан онлайн-редактором для конкретного задания (issueDirectAccessTokenForAssignment),
        // подставляем НЕОДОБРЕННЫЙ черновик этого задания целиком вместо опубликованных маркеров —
        // превью "проиграть, что я уже сделал" в самом редакторе (см. PublicSongEditorController.task).
        // Задание покрывает всю песню — черновик несёт ВСЕ голоса разом, отдельный voice не нужен.
        var markersList = song.sourceMarkersList
        decision.assignmentId?.let { assignmentId ->
            val assignment =
                SongAssignment
                    .getById(assignmentId, WORKING_DATABASE, storageService, storageApiClient)
                    ?.takeIf { it.songId == id }
            val draft = assignment?.let { SongAssignmentDraft.getByAssignment(it.id, WORKING_DATABASE, storageService, storageApiClient) }
            if (draft != null) {
                val draftMarkersPerVoice = draft.editedMarkersPerVoice(lenientJson)
                if (draftMarkersPerVoice.any { it.isNotEmpty() }) markersList = draftMarkersPerVoice
            }
        }

        // Демо-режим — обрезаем маркеры до диапазона фрагмента и ПЕРЕБАЗИРУЕМ их время (вычитаем
        // начало диапазона), чтобы совпасть с обрезанным аудио — stemResponse обрезает те же байты
        // стема тем же диапазоном через Mp3Trimmer.trimToRange, и для плеера итоговый файл снова
        // "начинается с нуля". Диапазон берётся из РЕШЕНИЯ о доступе: это либо диапазон демо-токена,
        // либо диапазон демо-фрагмента песни (когда право закончилось, а токен ещё жив).
        val demoRange = decision.demoRange
        var demoFadeInSeconds: Double? = null
        if (demoRange != null) {
            markersList =
                markersList.map { voiceMarkers ->
                    voiceMarkers
                        .filter { it.time in demoRange.startSeconds..demoRange.endSeconds }
                        .map { it.copy(time = it.time - demoRange.startSeconds) }
                }
            demoFadeInSeconds = song.demoFragmentFadeInSeconds
        }

        val tokenSuffix = "?token=$token"
        val hasAccompaniment = existsInMinIO(stemStorageKey(song, KaraokeFileType.MP3_ACCOMPANIMENT))
        val hasVocals = existsInMinIO(stemStorageKey(song, KaraokeFileType.MP3_VOCAL))
        val hasBass = existsInMinIO(stemStorageKey(song, KaraokeFileType.MP3_BASS))
        val hasDrums = existsInMinIO(stemStorageKey(song, KaraokeFileType.MP3_DRUMS))

        val data =
            mapOf(
                "id" to id,
                "songName" to song.songName,
                "author" to song.author,
                "album" to song.album,
                "year" to song.year.takeIf { it > 0 },
                "track" to song.track.takeIf { it > 0 },
                "key" to song.key.takeIf { it.isNotBlank() },
                "bpm" to song.bpm,
                "songType" to song.songType.dbValue,
                "markers" to markersList,
                "audioAccompanimentUrl" to if (hasAccompaniment) "/api/public/player/$id/fileminus.mp3$tokenSuffix" else null,
                "audioVocalsUrl" to if (hasVocals) "/api/public/player/$id/filevoice.mp3$tokenSuffix" else null,
                "audioBassUrl" to if (hasBass) "/api/public/player/$id/filebass.mp3$tokenSuffix" else null,
                "audioDrumsUrl" to if (hasDrums) "/api/public/player/$id/filedrums.mp3$tokenSuffix" else null,
                // Ключи строятся чистой формулой (pictureAlbumStorageKey/pictureAuthorStorageKey), НЕ
                // через song.pictureAlbum/pictureAuthor — см. предупреждение в комментарии класса
                // выше про rootFolder/APP_WORK_ON_SERVER. Гейтируется персистентным флагом готовности,
                // а не наличием файла (флаг уже проверен в stemsReady() выше по вызовам access/readiness,
                // но playerData может быть вызван и напрямую по валидному токену — перепроверяем).
                "albumImageUrl" to
                    if (song.pictureAlbumReady) {
                        "/api/public/picture?file=${java.net.URLEncoder.encode(pictureAlbumStorageKey(song), java.nio.charset.StandardCharsets.UTF_8)}"
                    } else {
                        null
                    },
                "artistImageUrl" to
                    if (song.pictureAuthorReady) {
                        "/api/public/picture?file=${java.net.URLEncoder.encode(pictureAuthorStorageKey(song), java.nio.charset.StandardCharsets.UTF_8)}"
                    } else {
                        null
                    },
                "exportBaseName" to "${song.fileName} [id-$id]".rightFileName(),
                // Живая проверка, не завязанная на TTL токена плеера — открывает/закрывает пункт меню
                // "Экспорт аудио..." на фронте. Сама выдача байт стемов (fileminus.mp3 и т.п.) этим
                // флагом не ограничена — эти же URL нужны и для обычного воспроизведения всем, у кого
                // есть валидный token; canExport — только про предложение сохранить файл себе.
                // Гость по share-сессии получает canExport=false независимо от реального премиума
                // (Clarifications Q1).
                "canExport" to (isPremiumUser(request) && !shareGuest),
                "isDemo" to (demoRange != null),
                "demoFadeInSeconds" to demoFadeInSeconds,
            )
        return ResponseEntity.ok(data)
    }

    // Полный .smkaraoke-контейнер — тот же формат, что и admin-эндпоинт /song/{id}/playerfile
    // в karaoke-app, но собранный из MinIO (стемы + картинки), без обращения к локальным дискам.
    // Пункт меню "Сохранить файл" убран из публичного плеера (KaraokePlayer.js, karaoke-public) —
    // этот эндпоинт больше не вызывается обычным UI, но оставлен для будущей платной выдачи файла
    // покупателям. Защищён отдельно от токена плеера: требует живого премиум-статуса — токен
    // плеера сам по себе доступ к паковке не даёт (иначе любой посмотревший видео "в эфире" мог бы
    // напрямую дёрнуть URL и получить весь платный файл).
    @GetMapping("/{id}/playerfile")
    fun playerFile(
        @PathVariable id: Long,
        @RequestParam token: String?,
        @RequestParam(required = false) session: String?,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        val song =
            loadSong(id) ?: run {
                response.status = 404
                return
            }
        // Право — как и для стемов, проверяется в момент запроса. Демо-режим пакет не отдаёт:
        // пакета в демо-режиме не существует.
        val decision = accessDecision(song, token, session)
        if (!decision.full) {
            response.status = 403
            response.contentType = "application/json"
            response.writer.write("{\"error\":\"premium_required\"}")
            return
        }
        // Гость по share-сессии не может экспортировать .smkaraoke (Clarifications Q1) —
        // даже если он формально премиум (например, открыл свой линк в инкогнито и залогинился).
        // Премиум — живой: по заголовку Authorization ИЛИ по id пользователя из токена (запрос
        // выгрузки приходит без заголовка — см. research.md D7).
        val premiumLive = isPremiumUser(request) || accessService.isPremiumByToken(song, token)
        if (decision.shareGuest || !premiumLive) {
            response.status = 403
            response.contentType = "application/json"
            response.writer.write("{\"error\":\"premium_required\"}")
            return
        }

        val tracks = mutableMapOf<String, String>()
        val images = mutableMapOf<String, String>()
        val bos = ByteArrayOutputStream()
        val zip = ZipOutputStream(bos)

        fun addStemIfPresent(
            fileType: KaraokeFileType,
            entryName: String,
            trackKey: String,
        ) {
            fetchFromMinIO(stemStorageKey(song, fileType))?.let { bytes ->
                addStored(zip, entryName, bytes)
                tracks[trackKey] = entryName
            }
        }
        addStemIfPresent(KaraokeFileType.MP3_ACCOMPANIMENT, "audio/accompaniment.mp3", "accompaniment")
        addStemIfPresent(KaraokeFileType.MP3_VOCAL, "audio/vocals.mp3", "vocals")
        addStemIfPresent(KaraokeFileType.MP3_BASS, "audio/bass.mp3", "bass")
        addStemIfPresent(KaraokeFileType.MP3_DRUMS, "audio/drums.mp3", "drums")

        // Ключи строятся чистой формулой, а не через song.pictureAlbum/pictureAuthor — см.
        // предупреждение в комментарии класса выше про rootFolder/APP_WORK_ON_SERVER.
        if (song.pictureAlbumReady) {
            fetchFromMinIO(pictureAlbumStorageKey(song))?.let { bytes ->
                addStored(zip, "images/album.png", bytes)
                images["album"] = "images/album.png"
            }
        }
        if (song.pictureAuthorReady) {
            fetchFromMinIO(pictureAuthorStorageKey(song))?.let { bytes ->
                addStored(zip, "images/artist.png", bytes)
                images["artist"] = "images/artist.png"
            }
        }

        val manifest =
            mapOf(
                "version" to 1,
                "format" to "smkaraoke",
                "id" to id,
                "songName" to song.songName,
                "author" to song.author,
                "album" to song.album,
                "year" to song.year.takeIf { it > 0 },
                "track" to song.track.takeIf { it > 0 },
                "key" to song.key.takeIf { it.isNotBlank() },
                "bpm" to song.bpm,
                "markers" to song.sourceMarkersList,
                "tracks" to tracks,
                "images" to images,
                "exportBaseName" to "${song.fileName} [id-$id]".rightFileName(),
            )
        val manifestBytes = ObjectMapper().writeValueAsBytes(manifest)
        val manifestEntry = ZipEntry("manifest.json").apply { method = ZipEntry.DEFLATED }
        zip.putNextEntry(manifestEntry)
        zip.write(manifestBytes)
        zip.closeEntry()
        zip.close()

        val downloadName = "${song.fileName} [id-$id].smkaraoke".rightFileName()
        val encodedName = URLEncoder.encode(downloadName, "UTF-8").replace("+", "%20")
        response.contentType = "application/x-smkaraoke"
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"song-$id.smkaraoke\"; filename*=UTF-8''$encodedName")
        response.outputStream.write(bos.toByteArray())
    }

    private fun addStored(
        zip: ZipOutputStream,
        name: String,
        bytes: ByteArray,
    ) {
        val crc = CRC32().also { it.update(bytes) }
        val entry =
            ZipEntry(name).apply {
                method = ZipEntry.STORED
                size = bytes.size.toLong()
                compressedSize = bytes.size.toLong()
                this.crc = crc.value
            }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }
}
