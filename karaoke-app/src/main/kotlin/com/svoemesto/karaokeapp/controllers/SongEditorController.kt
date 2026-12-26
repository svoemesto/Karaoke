package com.svoemesto.karaokeapp.controllers

import com.svoemesto.karaokeapp.Connection
import com.svoemesto.karaokeapp.Karaoke
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.KaraokeFileType
import com.svoemesto.karaokeapp.KaraokeProcess
import com.svoemesto.karaokeapp.KaraokeProcessTypes
import com.svoemesto.karaokeapp.KaraokeProperties
import com.svoemesto.karaokeapp.WORKING_DATABASE
import com.svoemesto.karaokeapp.llm.TextCorrectorAgent
import com.svoemesto.karaokeapp.model.KaraokeDbTable
import com.svoemesto.karaokeapp.model.SongField
import com.svoemesto.karaokeapp.model.Song
import com.svoemesto.karaokeapp.model.SiteUser
import com.svoemesto.karaokeapp.model.SongAssignment
import com.svoemesto.karaokeapp.model.SongAssignmentDraft
import com.svoemesto.karaokeapp.model.SongAssignmentStatus
import com.svoemesto.karaokeapp.model.SourceMarker
import com.svoemesto.karaokeapp.model.WhisperMarkerAligner
import com.svoemesto.karaokeapp.rightFileName
import com.svoemesto.karaokeapp.services.AlignmentServiceClient
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.StorageApiClient
import com.svoemesto.karaokeapp.services.RenderVersion
import com.svoemesto.karaokeapp.services.WhisperAsrService
import com.svoemesto.karaokeapp.services.startOneShotThread
import com.svoemesto.karaokeapp.updateRemoteDatabaseFromLocalDatabase
import com.svoemesto.karaokeapp.updateRemoteSongFromLocalDatabase
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseBody
import java.io.File
import java.sql.Timestamp
import org.slf4j.LoggerFactory
import com.svoemesto.karaokeapp.AppLog

// Админская сторона онлайн-редактора караоке-разметки (webvue3). Живёт в karaoke-app (admin-машина):
// назначение песни пользователю с автозаливкой стемов в MinIO, просмотр черновиков, апрув (применение
// разметки в tbl_songs через Song.setSourceMarkers — только здесь есть локальный диск +
// WORKING_DATABASE) и реджект с комментарием.
//
// Пары эндпоинтов по назначению БД (songassignments синкается SERVER_TO_LOCAL — remote первичен для
// реального рабочего цикла, который часто идёт целиком на PROD):
//  - digest/byId — просмотр, уважают target=local|remote (админ смотрит любую БД), withDb закрывает
//    per-request соединение (иначе "too many clients", см. resolveDb connection leak).
//  - assign/reject/delete — target-aware (withDb(target), по умолчанию local): пишут ИМЕННО в ту БД,
//    где реально идёт работа пользователя — иначе статус/комментарий уйдут в БД, которую karaoke-web не
//    читает, и правка останется невидимой (был баг: reject() был жёстко local, из-за чего отклонённое
//    задание, живущее на remote, не показывало пользователю отказ и блокировало дальнейшее редактирование).
//  - approve — читает черновик из target (обычно remote, если работа шла там), но ПРИМЕНЯЕТ разметку в
//    tbl_songs и статус задания ВСЕГДА в LOCAL — только здесь есть локальный диск для .srt/рендера.

/**
 * Контроллер (HTTP/WebSocket endpoints) для song editor .
 *
 * @see AGENTS.md
 * @see archive/docs/features/approve-pipeline.md (фича 131: helper `triggerRenderMp4DemoIfNeeded` + sync-related thread block в `approve()`)
 */
@Controller
@RequestMapping("/api/songeditor")
class SongEditorController(
    private val storageService: KaraokeStorageService,
    private val storageApiClient: StorageApiClient,
) {
    // Терпимый к неизвестным ключам декодер: маркеры с фронта могут нести поля, которых нет
    // в SourceMarker (служебные и т.п.), и строгий Json.Default бросил бы на них.
    //
    // ВНИМАНИЕ, история: этот комментарий раньше приводил `locklad` как «поле admin-формата,
    // которого нет в SourceMarker». На деле это была опечатка в регистре: фронты отправляли
    // `locklad`, тогда как поле называется `lockLad` (SourceMarker), и ignoreUnknownKeys молча
    // выбрасывал значение. Фича «прибить ноту к струне/ладу» не работала ни разу.
    // Каноническое имя — `lockLad`, как в SourceMarker. См. тикет #201 карты #186.
    private val json = Json { ignoreUnknownKeys = true }

    // BR-224 (аудит #336, OpenProject #409): SLF4J-логгер контроллера (ADR local-0005).
    // Раньше сбои апрува попадали в stdout через `println` — без уровня, категории и стека.
    private val log = LoggerFactory.getLogger(SongEditorController::class.java)

    /**
     * BR-223 (аудит #336, OpenProject #409): полосовые локи для апрува.
     *
     * Фиксированный массив (без карты): память не растёт с числом заданий
     * (в отличие от `songLocks` в BR-155). Номер полосы — `id % N`.
     */
    private val approveLocks: Array<Any> = Array(APPROVE_LOCKS) { Any() }

    private fun resolveDb(target: String?): KaraokeConnection = if (target == "remote") Connection.remote() else Connection.local()

    private fun <T> withDb(
        target: String?,
        block: (KaraokeConnection) -> T,
    ): T {
        val db = resolveDb(target)
        return try {
            block(db)
        } finally {
            try {
                db.getConnection()?.close()
            } catch (_: Exception) {
            }
        }
    }

    // --- Автозаливка стемов (та же логика, что ApiController.getSongFileVocalMp3/getSongFileMusicMp3:
    // convertFlacToMp3 + pushMp3ToStorage). Best-effort: если FLAC недоступен локально — тихо пропускаем,
    // публичный редактор просто не покажет соответствующую дорожку.

    private fun convertFlacToMp3(flacPath: String): File? {
        val flacFile = File(flacPath)
        if (!flacFile.exists()) return null
        val mp3File = File(flacPath.removeSuffix(".flac") + ".mp3")
        if (!mp3File.exists()) {
            val process =
                ProcessBuilder("ffmpeg", "-i", flacPath, "-codec:a", "libmp3lame", "-qscale:a", "2", "-y", mp3File.absolutePath)
                    .redirectErrorStream(true)
                    .start()
            process.waitFor()
            if (!mp3File.exists()) return null
        }
        return mp3File
    }

    private fun pushMp3ToStorage(
        mp3File: File,
        song: Song,
        fileType: KaraokeFileType,
    ) {
        val bucket = "karaoke"
        val storageKey = "${song.storageFileName}${fileType.suffix}.${fileType.extention}"
        if (!storageService.fileExists(bucket, storageKey)) {
            storageService.uploadFile(bucket, storageKey, mp3File.absolutePath)
        }
        // Персистентный флаг готовности плеера (см. deploy/karaoke-db/26_player_readiness_flags.sql) —
        // см. аналогичный хук в ApiController.pushMp3ToStorage.
        when (fileType) {
            KaraokeFileType.MP3_ACCOMPANIMENT ->
                if (!song.stemAccompanimentReady) {
                    song.stemAccompanimentReady = true
                    song.saveToDb()
                }
            KaraokeFileType.MP3_VOCAL ->
                if (!song.stemVocalReady) {
                    song.stemVocalReady = true
                    song.saveToDb()
                }
            else -> {}
        }
    }

    private fun ensureStemsInStorage(song: Song) {
        convertFlacToMp3(song.vocalsNameFlac)?.let { pushMp3ToStorage(it, song, KaraokeFileType.MP3_VOCAL) }
        convertFlacToMp3(song.accompanimentNameFlac)?.let { pushMp3ToStorage(it, song, KaraokeFileType.MP3_ACCOMPANIMENT) }
    }

    // --- Эндпоинты ---

    // Назначить песню (ВСЮ, все голоса) пользователю сайта. Заодно гарантирует наличие вокала/минуса
    // в MinIO. Поле SongAssignment.voice сохранено в схеме (не удалено ради избежания SQL-миграции),
    // но больше ничего не определяет — задание всегда покрывает все голоса песни (см. approve/byId).
    //
    // target — где создавать (по умолчанию local): реальный цикл работы (назначить → пользователь
    // делает → админ апрувит) часто идёт ЦЕЛИКОМ на PROD — тогда назначение должно появиться сразу
    // на сервере, а не в LOCAL с последующим ожиданием push'а (songassignments теперь синкается
    // SERVER_TO_LOCAL, как pull пользователей/статистики — см. SyncTarget.kt).
    // clearMarkers — участвует только когда у песни УЖЕ есть непустые маркеры (переиздание/повторная
    // обработка): null → эндпоинт ничего не создаёт и просит фронт переспросить пользователя (ошибка
    // "markers_exist"); true/false — фронт уже получил ответ, назначение создаётся, а при true черновик
    // задания сразу заводится с ПУСТЫМИ маркерами по каждому голосу (song.sourceMarkersList в БД не
    // трогаем — очистка касается только рабочей копии пользователя, не самой песни).
    @PostMapping("/assign")
    @ResponseBody
    fun assign(
        @RequestParam songId: Long,
        @RequestParam assigneeId: Long,
        @RequestParam(required = false, defaultValue = "0") assignedBy: Long,
        @RequestParam(required = false) target: String?,
        @RequestParam(required = false) clearMarkers: Boolean?,
    ): Map<String, Any?> =
        withDb(target) { db ->
            val song =
                Song.loadFromDbById(songId, db, storageService = storageService, storageApiClient = storageApiClient)
                    ?: return@withDb mapOf("ok" to false, "error" to "song_not_found")
            SiteUser.getSiteUserById(assigneeId, db, storageService, storageApiClient)
                ?: return@withDb mapOf("ok" to false, "error" to "user_not_found")
            SongAssignment.findExisting(songId, assigneeId, db, storageService, storageApiClient)?.let {
                return@withDb mapOf("ok" to false, "error" to "already_assigned", "id" to it.id)
            }
            val hasMarkers = song.sourceMarkersList.any { it.isNotEmpty() }
            if (hasMarkers && clearMarkers == null) {
                return@withDb mapOf("ok" to false, "error" to "markers_exist")
            }
            // Best-effort автозаливка стемов (не роняем назначение, если конвертация не удалась). karaoke-app
            // работает только на машине админа — локальный диск с FLAC доступен независимо от того, в какую
            // БД (local/remote) пишем сам SongAssignment.
            try {
                ensureStemsInStorage(song)
            } catch (_: Exception) {
            }
            val a = SongAssignment(database = db, storageService = storageService, storageApiClient = storageApiClient)
            a.assigneeId = assigneeId
            a.songId = songId
            a.assignedBy = assignedBy
            a.adminStatus = SongAssignmentStatus.ADMIN_OPEN
            val created =
                KaraokeDbTable.createDbInstance(entity = a, database = db) as? SongAssignment
                    ?: return@withDb mapOf("ok" to false, "error" to "create_failed")
            if (hasMarkers && clearMarkers == true) {
                val draft = SongAssignmentDraft(database = db, storageService = storageService, storageApiClient = storageApiClient)
                draft.assignmentId = created.id
                draft.assigneeId = assigneeId
                draft.editedSourceText = SongAssignmentDraft.encodeTextsPerVoice(song.sourceTextList)
                draft.editedMarkers = SongAssignmentDraft.encodeMarkersPerVoice(List(song.countVoices) { emptyList<SourceMarker>() })
                draft.userStatus = SongAssignmentStatus.USER_IN_PROGRESS
                KaraokeDbTable.createDbInstance(entity = draft, database = db)
            }
            mapOf("ok" to true, "id" to created.id)
        }

    // Список заданий (webvue3): композитный статус + метаданные песни/пользователя. Черновики тянем
    // батчем (без N+1), из них — user_status для композитного статуса и submitted_at.
    @PostMapping("/digest")
    @ResponseBody
    fun digest(
        @RequestParam(required = false) target: String?,
        @RequestParam(required = false) filterAssigneeId: Long?,
        @RequestParam(required = false) filterStatus: String?,
        @RequestParam(required = false) filterAuthor: String?,
    ): Map<String, Any> =
        withDb(target) { db ->
            // BR-221 (аудит #336, OpenProject #409): фильтры `assigneeId` и `author`
            // применяются В SQL (раньше — в памяти после загрузки ВСЕХ назначений).
            // `filterStatus` остаётся в памяти: композитный статус выводится из
            // (admin_status, draft.user_status, reviewed_at, submitted_at) — выразить
            // это в SQL значило бы продублировать `SongAssignmentStatus.resolve()`
            // и разойтись с ним при правках (см. отчёт пакета #409).
            val assignments =
                SongAssignment.loadList(
                    assigneeId = filterAssigneeId,
                    authorLike = filterAuthor,
                    database = db,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )

            val drafts = SongAssignmentDraft.loadByAssignments(assignments.map { it.id }, db, storageService, storageApiClient)
            // BR-220 (родственная правка): владельцы — ОДНИМ запросом, а не по SELECT на каждого.
            val users =
                SiteUser.loadByIds(
                    ids = assignments.map { it.assigneeId }.distinct(),
                    database = db,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            val songs =
                if (assignments.isEmpty()) {
                    emptyMap()
                } else {
                    Song.loadListFromDbByIds(assignments.map { it.songId }.distinct(), db, storageService, storageApiClient)
                }

            var list =
                assignments.map { a ->
                    val draft = drafts[a.id]
                    val status = SongAssignmentStatus.resolve(a.adminStatus, draft?.userStatus, a.reviewedAt, draft?.submittedAt)
                    val user = users[a.assigneeId]
                    val s = songs[a.songId]
                    mapOf(
                        "id" to a.id,
                        "assigneeId" to a.assigneeId,
                        "assigneeEmail" to (user?.email ?: ""),
                        "assigneeName" to (user?.displayName ?: ""),
                        "songId" to a.songId,
                        "songName" to (s?.songName ?: ""),
                        "author" to (s?.author ?: ""),
                        "album" to (s?.album ?: ""),
                        "year" to (s?.year ?: 0),
                        "status" to status.dbValue,
                        "adminStatus" to a.adminStatus,
                        "reviewComment" to a.reviewComment,
                        "assignedAt" to a.assignedAt,
                        "reviewedAt" to a.reviewedAt,
                        "submittedAt" to draft?.submittedAt,
                    )
                }
            filterStatus?.takeIf { it.isNotBlank() }?.let { st -> list = list.filter { it["status"] == st } }
            mapOf("songAssignmentsDigest" to list)
        }

    // Одно задание + черновик (просмотр submitted в webvue3): текст/маркеры пользователя для ревью,
    // ПО ВСЕМ ГОЛОСАМ (draftSourceTexts/draftMarkersPerVoice — массивы, индекс = номер голоса).
    //
    // Feature 184: ответ дополнительно содержит поле `idStatus` — текущий id_status ПЕСНИ
    // (не задания; `status` — это SongAssignmentStatus). Используется UI ReviewModal для гейта
    // radio-group «Финальный статус песни» (US2). Песня уже загружена (Song.loadFromDbById),
    // дополнительных SQL-запросов нет. Аддитивное изменение, обратно совместимо.
    //
    // @see specs/184-approve-status-choice/contracts/byid-endpoint.md
    @PostMapping("/byId")
    @ResponseBody
    fun byId(
        @RequestParam id: Long,
        @RequestParam(required = false) target: String?,
    ): Any? =
        withDb(target) { db ->
            val a = SongAssignment.getById(id, db, storageService, storageApiClient) ?: return@withDb null
            val draft = SongAssignmentDraft.getByAssignment(id, db, storageService, storageApiClient)
            val user = SiteUser.getSiteUserById(a.assigneeId, db, storageService, storageApiClient)
            val s = Song.loadFromDbById(a.songId, db, storageService = storageService, storageApiClient = storageApiClient)
            val status = SongAssignmentStatus.resolve(a.adminStatus, draft?.userStatus, a.reviewedAt, draft?.submittedAt)
            mapOf(
                "id" to a.id,
                "assigneeId" to a.assigneeId,
                "assigneeEmail" to (user?.email ?: ""),
                "assigneeName" to (user?.displayName ?: ""),
                "songId" to a.songId,
                "songName" to (s?.songName ?: ""),
                "author" to (s?.author ?: ""),
                "album" to (s?.album ?: ""),
                "year" to (s?.year ?: 0),
                "status" to status.dbValue,
                "adminStatus" to a.adminStatus,
                "reviewComment" to a.reviewComment,
                "assignedAt" to a.assignedAt,
                "reviewedAt" to a.reviewedAt,
                "submittedAt" to draft?.submittedAt,
                // NEW (feature 184): текущий id_status ПЕСНИ (не задания — `status` выше это
                // SongAssignmentStatus). Используется в ReviewModal для гейта radio-group (US2).
                // Песня уже загружена (s = Song.loadFromDbById выше), +0 SQL. Аддитивное поле,
                // обратно совместимо (existing потребители просто игнорируют).
                // @see specs/184-approve-status-choice/contracts/byid-endpoint.md
                "idStatus" to (s?.idStatus ?: 0L),
                "draftSourceTexts" to (draft?.editedTextsPerVoice(json) ?: emptyList()),
                "draftMarkersPerVoice" to (draft?.editedMarkersPerVoice(json) ?: emptyList()),
            )
        }

    // Одобрить: применить черновик в tbl_songs для КАЖДОГО голоса черновика (setSourceMarkers
    // пересчитывает resultText/formattedText*/srt + saveToDb) и поднять id_status до 3 (порог
    // доступности в онлайн-плеере — PublicPlayerController.stemsReady). Если голосов в черновике
    // МЕНЬШЕ, чем сейчас в Song — пользователь удалил хвостовые голоса, обрезаем их и в Song
    // (truncateVoicesTo).
    //
    // Задание/черновик читаются И апрувятся (статус, reviewComment, reviewedAt) в ОДНОЙ И ТОЙ ЖЕ БД —
    // той, что выбрана в target (по умолчанию local). Пока сайт-юзер работает на проде (karaoke-web),
    // его черновик и само задание реально лежат НА СЕРВЕРЕ и могут быть ещё не подтянуты синхронизацией
    // (songassignments/songassignmentdrafts, SERVER_TO_LOCAL) — читать/писать local в этом случае значило
    // бы применить УСТАРЕВШУЮ разметку и апрувить "чужую" (несинкнутую) копию задания, которую следующий
    // pull с сервера перезатрёт обратно статусом "open" (remote первичен для sync).
    //
    // ИСКЛЮЧЕНИЕ — сама песня (`Song`): применение разметки (setSourceMarkers/.srt-файлы) и подъём
    // id_status ВСЕГДА идёт в LOCAL, независимо от target — karaoke-app умеет писать .srt и резолвить
    // rootFolder только на локальном диске админ-машины.
    //
    // Feature 184 (specs/184-approve-status-choice): необязательный параметр `idStatus` (5 или 6)
    // позволяет админу выбрать финальный статус песни при апруве: 5 — «Маркеры проверены»
    // (без рендера DEMO и без sync related-таблиц), 6 — «Готова» (текущее поведение). При null/отсутствии —
    // дефолт 6 (backward-compatible). Невалидное значение → 400 invalid_idstatus.
    // Контракт и гейты — specs/184-approve-status-choice/contracts/approve-endpoint.md.
    //
    // @see specs/184-approve-status-choice/contracts/approve-endpoint.md
    @PostMapping("/approve")
    @ResponseBody
    fun approve(
        @RequestParam id: Long,
        @RequestParam(required = false) target: String?,
        @RequestParam(required = false) idStatus: Int?,
    ): Map<String, Any?> {
        // BR-223 (аудит #336, OpenProject #409): два параллельных запроса на ОДНО
        // задание сериализуются полосовым локом (фиксированный массив — без карты,
        // которая росла бы как `songLocks` в BR-155). Второй запрос дождётся
        // первого, перечитает задание и увидит `approved` → `already_approved`
        // без повторного применения разметки, push'а и рендера.
        val lock = approveLocks[(id % APPROVE_LOCKS).toInt()]
        return synchronized(lock) { approveInternal(id = id, target = target, idStatus = idStatus) }
    }

    /**
     * BR-223: тело апрува (вызывается под полосовым локом, см. [approve]).
     */
    private fun approveInternal(
        id: Long,
        target: String?,
        idStatus: Int?,
    ): Map<String, Any?> {
        val isRemoteRead = target == "remote"
        val readDb = if (isRemoteRead) Connection.remote() else null
        try {
            return withDb("local") { localDb ->
                val assignmentDb = readDb ?: localDb
                val aRead =
                    SongAssignment.getById(id, assignmentDb, storageService, storageApiClient)
                        ?: return@withDb mapOf("ok" to false, "status" to "error", "error" to "assignment_not_found")

                // Повторный/двойной клик по уже одобренному заданию — короткое замыкание
                // (specs/094-fix-approve-news-failure, FR-002/FR-006): не переприменяем разметку/push/
                // анонс повторно, просто сообщаем администратору, что задание уже одобрено.
                if (aRead.adminStatus == SongAssignmentStatus.ADMIN_APPROVED) {
                    return@withDb mapOf("ok" to true, "status" to "already_approved")
                }

                // BR-222 (аудит #336, OpenProject #409): валидация `idStatus` — ДО любых
                // мутаций. Раньше проверка стояла ПОСЛЕ `song.setAllVoices(...)`, который
                // сохраняет песню в БД: запрос с `idStatus=7` успевал записать
                // маркеры/текст и поднять `id_status`, и только потом отвечал
                // `invalid_idstatus` — состояние БД не соответствовало ответу.
                // specs/184-approve-status-choice/contracts/approve-endpoint.md:
                // «валидация выполняется до любых записей».
                if (idStatus != null && idStatus != 5 && idStatus != 6) {
                    log.warn("approve: INVALID idStatus={} assignmentId={}", idStatus, id)
                    return@withDb mapOf("ok" to false, "status" to "error", "error" to "invalid_idstatus: must be 5 or 6")
                }

                val draft =
                    SongAssignmentDraft.getByAssignment(id, assignmentDb, storageService, storageApiClient)
                        ?: return@withDb mapOf("ok" to false, "status" to "error", "error" to "draft_not_found")
                val song =
                    Song.loadFromDbById(aRead.songId, localDb, storageService = storageService, storageApiClient = storageApiClient)
                        ?: return@withDb mapOf("ok" to false, "status" to "error", "error" to "song_not_found")

                val markersPerVoice = draft.editedMarkersPerVoice(json)
                val textsPerVoice = draft.editedTextsPerVoice(json)
                if (markersPerVoice.isEmpty()) {
                    return@withDb mapOf("ok" to false, "status" to "error", "error" to "bad_markers")
                }

                // Применение разметки к Song (маркеры/текст/файлы .srt + подъём idStatus) не должно
                // остаться необработанным исключением (specs/095-fix-approve-song-save-exception, тот
                // же класс риска, что чинил specs/094-fix-approve-news-failure для aRead.save()): при
                // сбое (например, SQLException на JDBC-соединении внутри song.saveToDb()) задание
                // НЕ помечается одобренным (return ниже — до блока push/aRead.save()),
                // администратор получает типизированную ошибку вместо необработанного HTTP 500.
                try {
                    val prevVoiceCount = song.sourceMarkersList.size
                    // specs/547-drop-empty-song-voices (FR-011): весь набор голосов применяется
                    // ОДНИМ сохранением. Цикл setSourceMarkers писал каждый голос отдельно, а
                    // нормализация пустых голосов выполняется внутри сохранения — пустой средний
                    // голос удалялся бы прямо в цикле и следующие голоса легли бы не на свои индексы.
                    // specs/544-song-artifact-cleanup (FR-008): файл субтитров при апруве не пишется.
                    song.setAllVoices(
                        markers = markersPerVoice,
                        texts = markersPerVoice.indices.map { textsPerVoice.getOrElse(it) { "" } },
                    )
                    // Хвостовые голоса, удалённые пользователем в черновике (были в Song, но их больше
                    // нет в присланном списке) — обрезаем.
                    if (markersPerVoice.size < prevVoiceCount) {
                        song.truncateVoicesTo(markersPerVoice.size)
                    }

                    // Сделать песню доступной в онлайн-плеере (idStatus>=6). Апрув админом присланной
                    // разметки — явное ручное подтверждение (не автоматика, FR-011 не применяется),
                    // поэтому статус выставляется сразу в терминальное значение 6 (READY), а не на 1 шаг
                    // вперёд (specs/022-song-status-lifecycle).
                    //
                    // BR-222: валидация `idStatus` вынесена ВВЕРХ (до `setAllVoices`) —
                    // см. комментарий в [approveInternal].
                    val requestedIdStatus = idStatus ?: 6

                    // Фактический статус, до которого ПОДНИМАЕМ: max(current, requested).
                    // Не понижаем (data-model INV-1): если песня уже в 6, а запросили 5 — остаётся 6
                    // с явным логом `downgrade IGNORED` (US1 acceptance #4 + Edge Cases).
                    val targetIdStatus = if (song.idStatus < requestedIdStatus) requestedIdStatus else song.idStatus

                    if (targetIdStatus != song.idStatus) {
                        song.fields[SongField.ID_STATUS] = targetIdStatus.toString()
                        song.saveToDb()
                    }

                    // Логирование выбора (US3 / observability) — строки должны быть ДО гейтов ниже,
                    // чтобы разбор инцидентов по `feature-184` сразу давал полную картину.
                    when {
                        requestedIdStatus == 5 && song.idStatus == 5L ->
                            println("[approve/feature-184] songId=${song.id} idStatus=5 reason=manual_choice")
                        requestedIdStatus == 5 && song.idStatus == 6L ->
                            println("[approve/feature-184] idStatus downgrade IGNORED songId=${song.id} current=6 requested=5")
                        song.idStatus == 6L && idStatus == null ->
                            println("[approve/feature-184] songId=${song.id} idStatus=6 reason=default")
                    }
                } catch (e: Exception) {
                    // BR-224: SLF4J со стеком (ADR local-0005) — `println` с одним
                    // `e.message` терял и категорию, и уровень, и стек.
                    AppLog.error(
                        category = CATEGORY,
                        code = "EDITOR-001",
                        event = "editor.apply.failed",
                        fields = mapOf("songId" to song.id),
                        error = e,
                    )
                    return@withDb mapOf("ok" to false, "status" to "error", "error" to "song_save_failed")
                }

                // Пушим изменённую песню на сервер — тот же механизм, что кнопка "Обновить на сервере"
                // в SongEdit.vue (doUpdateRemoteSettingFromLocalDatabase). Applied markers/idStatus
                // живут пока только в LOCAL; без явного push remote их не увидит (обычная запись
                // Song НЕ синкается по diff'у автоматически). Тот же предохранитель, что у самой
                // кнопки (allowUpdateRemote, :disabled="!allowUpdateRemote") — best-effort, ошибка
                // пуша не должна откатывать уже совершённый апрув.
                if (Karaoke.allowUpdateRemote) {
                    // Тайминги (specs/096-approve-news-timing-diagnostics) — временная диагностика:
                    // раньше сбой здесь тонул в пустом catch (_: Exception) без единого сообщения в
                    // логе, что делало невозможным отличить "быстро упало" от "долго висело".
                    val pushStart = System.currentTimeMillis()
                    try {
                        val pushResult = updateRemoteSongFromLocalDatabase(song.id)
                        val pushDone = System.currentTimeMillis()
                        println(
                            "[approve/timing] push на SERVER: ${pushDone - pushStart} ms, " +
                                "created=${pushResult.created.size} updated=${pushResult.updated.size}",
                        )
                        // Новость «в эфире» здесь больше НЕ создаётся напрямую (specs/101-song-news-flag,
                        // FR-007 spec.md) — только плановая проверка (SongReleaseAnnouncementScheduler)
                        // или ручное создание администратором. Новость «доступна» тоже не создаётся
                        // здесь: флаг newsAvailableAnnounced уже выставлен внутри song.saveToDb()
                        // выше (см. Song.markNewsAvailableIfReady) и уже отправлен этим push'ом — сама
                        // новость появится при следующей серверной синхронизации, обнаружившей переход
                        // (MainController.doChangeRecords).
                    } catch (e: Exception) {
                        // BR-224 (аудит #336, OpenProject #409): SLF4J со стеком, а не
                        // `println` с одним `e.message` — по docker logs было видно
                        // строку без категории, без уровня и без стека (ADR local-0005).
                        log.error(
                            "approve: push на SERVER не удался songId={} durationMs={}",
                            song.id,
                            System.currentTimeMillis() - pushStart,
                            e,
                        )
                    }
                }

                // Спека 131 (US1): сразу после апрува идемпотентно создаём процесс рендера DEMO
                // (1280x720@30fps). Пост-хук в KaraokeProcessThread.run() после успешного
                // завершения RENDER_MP4_DEMO запустит Telegram-публикацию (D-1 в research.md).
                // Сбой здесь НЕ откатывает уже совершённый апрув: изоляция в helper'е.
                //
                // Feature 184: гейт по ФАКТИЧЕСКОМУ song.idStatus (не по запрошенному, см. research D-2):
                // при idStatus=5 рендер не запускается, чтобы админ мог отложить релиз без костылей
                // с ручным даунгрейдом в SongEdit. Push самой песни выше (if Karaoke.allowUpdateRemote)
                // при этом НЕ гейтится — одобренная разметка должна попасть на PROD при любом статусе
                // (research D-3).
                println("[approve/feature-131] US1 — render-demo trigger START for songId=${song.id}")
                if (song.idStatus >= 6L) {
                    triggerRenderMp4DemoIfNeeded(song)
                } else {
                    println("[approve/feature-184] render-demo SKIPPED for songId=${song.id} reason=idStatus=5")
                }
                println("[approve/feature-131] US1 — render-demo trigger END for songId=${song.id}")

                // Спека 131 (US2): после апрува и US1 fire-and-forget синхронизируем связанные
                // таблицы (tbl_pictures, tbl_authors, tbl_albums) на SERVER (D-2 в research.md).
                // updateSongs=false — tbl_songs уже засинкан выше (existing updateRemoteSongFromLocalDatabase).
                // Сбой здесь НЕ блокирует HTTP-ответ approve (SC-003 — ≤5 с).
                //
                // Feature 184: тот же гейт, что и render-demo (research D-2) — sync related при
                // idStatus=5 не имеет смысла (картинки/авторы на проде могли уже обновиться через
                // предыдущие операции, дублирующий sync — лишний шум).
                println("[approve/feature-131] US2 — sync-related thread SCHEDULED for songId=${song.id}")
                // Одноразовый фоновый поток: канонический `startOneShotThread` закрывает
                // thread-local соединение потока в `finally` при любом исходе (успех/исключение).
                // Сырой `kotlin.concurrent.thread` здесь оставлял канал к БД висеть до
                // финализации сборщиком мусора (BR-627, аудит #336, OpenProject #410).
                // Синхронизация related-таблиц ходит в ДВЕ БД (LOCAL и SERVER, см.
                // updateRemoteDatabaseFromLocalDatabase) — у каждого экземпляра
                // KaraokeConnection свой thread-local кеш, поэтому закрываем оба.
                if (song.idStatus >= 6L) {
                    startOneShotThread(
                        database = WORKING_DATABASE,
                        name = "approve-sync-related",
                        alsoClose = listOf(Connection.remote()),
                    ) {
                        println("[approve/sync-related] thread START for songId=${song.id}")
                        try {
                            val syncRelatedStart = System.currentTimeMillis()
                            println("[approve/sync-related] calling updateRemoteDatabaseFromLocalDatabase(updateSongs=false, updatePictures=true, updateAuthors=true)")
                            val syncRelatedResult =
                                updateRemoteDatabaseFromLocalDatabase(
                                    updateSongs = false,
                                    updatePictures = true,
                                    updateAuthors = true,
                                )
                            println(
                                "[approve/sync-related] push related на SERVER: " +
                                    "${System.currentTimeMillis() - syncRelatedStart} ms, " +
                                    "created=${syncRelatedResult.created.size} updated=${syncRelatedResult.updated.size}",
                            )
                            println("[approve/sync-related] thread END OK for songId=${song.id}")
                        } catch (e: Exception) {
                            // BR-224 (аудит #336, OpenProject #409): SLF4J со стеком.
                            // Раньше — `println` с одним `e.message`: в фоновом потоке
                            // исключение вообще не оставляло throwable, и по docker logs
                            // было невозможно понять, где именно упало.
                            log.error(
                                "approve: sync-related не удался songId={} thread=END EXCEPTION",
                                song.id,
                                e,
                            )
                        }
                    }
                } else {
                    println("[approve/feature-184] sync-related SKIPPED for songId=${song.id} reason=idStatus=5")
                }

                // Дополнительный лог news (research D-4) — news не выставится автоматически
                // (markNewsAvailableIfReady гейтит по idStatus == 6L), но строка нужна для grep
                // по инцидентам.
                if (song.idStatus < 6L) {
                    println("[approve/feature-184] news SKIPPED for songId=${song.id} reason=idStatus=5")
                }

                // Дополнительный лог news (research D-4) — news не выставится автоматически
                // (markNewsAvailableIfReady гейтит по idStatus == 6L), но строка нужна для grep
                // по инцидентам.
                if (song.idStatus < 6L) {
                    println("[approve/feature-184] news SKIPPED for songId=${song.id} reason=idStatus=5")
                }

                // Апрув пишется В ТУ ЖЕ БД, откуда прочитали задание (assignmentDb) — не всегда local.
                // Локальное применение к Song выше уже удалось — эта запись не должна остаться
                // необработанным исключением (specs/094-fix-approve-news-failure, FR-003/FR-005): при
                // сбое задание НЕ помечается одобренным, администратор получает типизированную ошибку
                // вместо необработанного HTTP 500 (см. research.md, п.2 — ранее незащищённое место).
                //
                // BR-223 (аудит #336, OpenProject #409): переход статуса — АТОМАРНЫЙ
                // (`UPDATE ... WHERE admin_status <> 'approved'`), а не «прочитал — потом
                // записал». Два параллельных апрува одного задания больше не могут оба
                // применить разметку, оба запустить push и оба поставить процесс
                // `RENDER_MP4_DEMO`: выигрывает ровно один, второй получает
                // `already_approved` (состояние БД уже соответствует ответу).
                val saveStatusStart = System.currentTimeMillis()
                val approved =
                    try {
                        SongAssignment.markApprovedIfNotApproved(
                            id = id,
                            reviewedAt = Timestamp(System.currentTimeMillis()),
                            previousStatus = aRead.adminStatus,
                            database = assignmentDb,
                            storageService = storageService,
                            storageApiClient = storageApiClient,
                        )
                    } catch (e: Exception) {
                        log.error(
                            "approve: сохранение статуса задания id={} не удалось durationMs={}",
                            id,
                            System.currentTimeMillis() - saveStatusStart,
                            e,
                        )
                        return@withDb mapOf("ok" to false, "status" to "error", "error" to "save_failed")
                    }
                if (!approved) {
                    // Задание уже одобрено (гонка выиграна другим запросом) — БД уже в
                    // состоянии approved, отвечаем accordingly, без ложного «success».
                    log.warn("approve: задание id={} уже одобрено (гонка апрувов)", id)
                    return@withDb mapOf("ok" to true, "status" to "already_approved")
                }
                mapOf("ok" to true, "status" to "success", "idStatus" to song.idStatus)
            }
        } finally {
            if (readDb != null) {
                try {
                    readDb.getConnection()?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    // Отклонить с комментарием — правки НЕ применяются, задание возвращается пользователю на доработку.
    // target ОБЯЗАН указывать на ту же БД, где реально работает пользователь (обычно remote, если весь
    // цикл идёт на PROD) — иначе статус/комментарий уйдут в БД, которую karaoke-web не читает, и
    // пользователь так и останется заблокирован в статусе "submitted" (не увидит отказ и не сможет
    // продолжить редактировать). Не "безопасно из любого вида", как для чистого чтения по id — это запись.
    @PostMapping("/reject")
    @ResponseBody
    fun reject(
        @RequestParam id: Long,
        @RequestParam(required = false, defaultValue = "") comment: String,
        @RequestParam(required = false) target: String?,
    ): Map<String, Any?> =
        withDb(target) { db ->
            val a =
                SongAssignment.getById(id, db, storageService, storageApiClient)
                    ?: return@withDb mapOf("ok" to false, "error" to "assignment_not_found")
            a.adminStatus = SongAssignmentStatus.ADMIN_REJECTED
            a.reviewComment = comment
            a.reviewedAt = Timestamp(System.currentTimeMillis())
            a.save()
            mapOf("ok" to true)
        }

    // Удалить назначение (снять задание). target — та же оговорка, что у reject() выше: запись должна
    // идти в реальную БД задания, иначе на ней задание останется висеть нетронутым.
    @PostMapping("/delete")
    @ResponseBody
    fun delete(
        @RequestParam id: Long,
        @RequestParam(required = false) target: String?,
    ): Map<String, Any?> =
        withDb(target) { db ->
            val ok = SongAssignment.delete(id, db)
            mapOf("ok" to ok)
        }

    // Отозвать назначение у редактора (забрать задание, чтобы передать другому). Семантически тот же
    // эффект, что у delete(), но с обязательной очисткой черновика — иначе в tbl_song_assignment_drafts
    // остаётся «висящая» строка на уже не существующее назначение, которая сбивает с толку при
    // аудите/отладке. После revoke() песня снова «не назначена» — другой редактор открывает её через
    // обычный селектор «Назначить…» в таблице песен, без необходимости сначала нажимать Delete.
    //
    // target — та же оговорка, что у reject()/delete(): пишем в реальную БД задания, иначе на ней
    // задание останется висеть нетронутым (на стороне пользователя будет виден старый draft).
    @PostMapping("/revoke")
    @ResponseBody
    fun revoke(
        @RequestParam id: Long,
        @RequestParam(required = false) target: String?,
    ): Map<String, Any?> =
        withDb(target) { db ->
            val exists =
                SongAssignment.getById(id, db, storageService, storageApiClient)
                    ?: return@withDb mapOf("ok" to false, "error" to "assignment_not_found")
            // Чистим черновик ДО удаления задания — на случай, если БД ловит FK наоборот
            // (на нашей схемы FK нет, но порядок не повредит, и черновик точно не «осиротеет»).
            //
            // BR-129 (аудит #336, пакет `PKG-S3-23`): если очистка черновика НЕ удалась,
            // задание НЕ удаляем — иначе в tbl_song_assignment_drafts осталась бы ровно та
            // осиротевшая строка, ради предотвращения которой метод и написан. Причина уже
            // залогирована в SongAssignmentDraft.deleteByAssignment.
            if (!SongAssignmentDraft.deleteByAssignment(id, db)) {
                return@withDb mapOf("ok" to false, "error" to "draft_cleanup_failed")
            }
            val ok = SongAssignment.delete(id, db)
            mapOf("ok" to ok)
        }

    /**
     * Массовое удаление одобренных заданий (US-5 в `editor-tasks`) с учётом активных фильтров
     * (`filterStatus`/`filterAssigneeId`/`filterAuthor`) и `target` (local/remote). Один SQL
     * `KaraokeDbTable.deleteIn`. Идемпотентно — повторный клик возвращает `ok: true, deleted: 0`.
     * Песня (`tbl_songs`) и разметка не трогаются.
     *
     * @see archive/docs/features/editor-tasks.md
     */
    @PostMapping("/delete-approved")
    @ResponseBody
    fun deleteApprovedAssignments(
        @RequestParam(required = false) target: String?,
        @RequestParam(required = false) filterAssigneeId: Long?,
        @RequestParam(required = false) filterStatus: String?,
        @RequestParam(required = false) filterAuthor: String?,
    ): Map<String, Any?> =
        withDb(target) { db ->
            var assignments = SongAssignment.loadAll(db, storageService, storageApiClient)
            if (filterAssigneeId != null) assignments = assignments.filter { it.assigneeId == filterAssigneeId }
            if (assignments.isEmpty()) return@withDb mapOf("ok" to true, "deleted" to 0)
            val drafts = SongAssignmentDraft.loadByAssignments(assignments.map { it.id }, db, storageService, storageApiClient)
            val songs =
                Song.loadListFromDbByIds(
                    assignments.map { it.songId }.distinct(),
                    database = db,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            val approvedIds =
                assignments
                    .filter { a ->
                        val draft = drafts[a.id]
                        val s = SongAssignmentStatus.resolve(a.adminStatus, draft?.userStatus, a.reviewedAt, draft?.submittedAt)
                        val authorOk =
                            filterAuthor.isNullOrBlank() ||
                                (songs[a.songId]?.author?.contains(filterAuthor, ignoreCase = true) == true)
                        val statusOk = filterStatus.isNullOrBlank() || s.dbValue == filterStatus
                        s == SongAssignmentStatus.APPROVED && authorOk && statusOk
                    }.map { it.id }
            if (approvedIds.isEmpty()) return@withDb mapOf("ok" to true, "deleted" to 0)
            val deleted = KaraokeDbTable.deleteIn(SongAssignment.TABLE_NAME, approvedIds, db)
            println(
                "[editor-tasks/admin-delete-approved] target=$target filters={status=$filterStatus, assignee=$filterAssigneeId, author=$filterAuthor} requested=${approvedIds.size} deleted=$deleted",
            )
            mapOf("ok" to true, "deleted" to deleted)
        }

    // Количество заданий "на проверке" — бейдж пункта меню «Задания редактора» в webvue3 (по образцу
    // /api/chat/unreadcount).
    @PostMapping("/submittedcount")
    @ResponseBody
    fun submittedCount(
        @RequestParam(required = false) target: String?,
    ): Int =
        withDb(target) { db ->
            SongAssignment.countSubmitted(db, storageService, storageApiClient)
        }

    // Батч-статус назначений для таблицы/карточки песни (кнопка «Назначить»/«Назначено») — без N+1:
    // одним запросом узнаём для целой страницы/одной песни, есть ли задание и в каком оно статусе.
    // songIds — CSV. Имя исполнителя — точечные getSiteUserById по уникальным assigneeId (их на
    // страницу мало — не N+1 в существенном смысле).
    @PostMapping("/statusbysongids")
    @ResponseBody
    fun statusBySongIds(
        @RequestParam songIds: String,
        @RequestParam(required = false) target: String?,
    ): Map<String, Any?> =
        withDb(target) { db ->
            val ids = songIds.split(",").mapNotNull { it.trim().toLongOrNull() }
            val composed = SongAssignment.composeStatusesForSongIds(ids, db, storageService, storageApiClient)
            val users =
                composed.values
                    .map { it.first.assigneeId }
                    .distinct()
                    .associateWith { SiteUser.getSiteUserById(it, db, storageService, storageApiClient) }
            val statuses =
                composed.mapValues { (_, pair) ->
                    val (a, status) = pair
                    val user = users[a.assigneeId]
                    mapOf(
                        "assignmentId" to a.id,
                        "status" to status.dbValue,
                        "assigneeName" to (user?.displayName?.takeIf { it.isNotBlank() } ?: user?.email ?: ""),
                    )
                }
            mapOf("statuses" to statuses)
        }

    // ---- Админский онлайн-редактор (webvue3) -----------------------------------------------
    //
    // Зеркало PublicSongEditorController для админской стороны: тот же UX редактора, что и в
    // karaoke-public, но canEdit=true всегда (админ — не конечный редактор сайта, проверки ему не
    // мешают) и без кнопок submit/recall. Поддерживает два режима, по параметру mode:
    //   - "song"        — id это songId; читаем/пишем Song (tbl_songs) для ВСЕХ голосов.
    //   - "assignment"  — id это assignmentId; читаем/пишем черновик задания (tbl_song_assignment_drafts).
    // target (local|remote) — куда писать и откуда читать (по умолчанию local). Для режима
    // "assignment" target определяет, ГДЕ лежит само задание (status и draft) — поведение
    // target-aware остаётся по-прежнему. Для режима "song" (фича 232) target игнорируется
    // серверной стороной: Song ВСЕГДА читается/пишется в Connection.local() (LOCAL-БД
    // admin-машины). Это устраняет расхождение «что вижу — что сохраняю», которое возникало
    // при editorAssignmentDefaultTarget='remote': правки уезжали на SERVER, а пользователь
    // видел LOCAL-версию. Sync LOCAL → SERVER — отдельная, явная операция пользователя.
    //
    // @see specs/232-admin-song-editor-local-db/spec.md (после merge)
    // @see specs/232-admin-song-editor-local-db/spec.md
    // @see specs/232-admin-song-editor-local-db/contracts/api-contracts.md

    // Открыть задание/песню в редакторе. Возвращает sourceTexts[]/markersPerVoice[] ВСЕХ голосов,
    // URLs стемов (используются для waveform и превью-плеера) и метаданные для шапки редактора.
    // canEdit=true жёстко (из режима редактор никогда не блокируется; submit/recall в этой версии нет).
    @PostMapping("/edit/byId")
    @ResponseBody
    fun editById(
        @RequestParam id: Long,
        @RequestParam(required = false, defaultValue = "song") mode: String,
        @RequestParam(required = false) target: String?,
    ): Any? {
        if (mode != "song" && mode != "assignment") {
            return mapOf("ok" to false, "error" to "bad_mode")
        }
        return withDb(target) { db ->
            // Резолвим songId в зависимости от режима.
            val songId: Long =
                if (mode == "song") {
                    id
                } else {
                    SongAssignment.getById(id, db, storageService, storageApiClient)?.songId
                        ?: return@withDb mapOf("found" to false, "id" to id)
                }

            // Song читаем ВСЕГДА из Connection.local() — локальная БД admin-машины.
            // В mode='song' параметр target игнорируется для выбора БД (см. FR-007 спеки
            // specs/232-admin-song-editor-local-db и контракт в contracts/api-contracts.md):
            // правки должны жить в LOCAL до явного sync LOCAL → SERVER, а не уезжать на
            // сервер сразу при сохранении. WORKING_DATABASE на admin-машине = Connection.local()
            // (см. Constants.kt:204), но используем явный Connection.local() чтобы контракт
            // не зависел от глобального синглтона (который может быть перенаправлен на REMOTE
            // через закомментированную строку в Constants.kt:206).
            val song =
                Song.loadFromDbById(
                    songId,
                    Connection.local(),
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                ) ?: return@withDb mapOf(
                    "found" to false,
                    "id" to id,
                    "songId" to songId,
                    // FR-005 спеки specs/232-admin-song-editor-local-db: отличимый код ошибки,
                    // чтобы UI мог показать пользователю понятное сообщение вместо общего
                    // «Не удалось загрузить данные». Возникает, если песня есть в SERVER-БД,
                    // но ещё не стянута в LOCAL-БД (sync LOCAL ← SERVER не запускался).
                    "error" to "song_not_found_in_local_db",
                )

            val sourceTexts: List<String>
            val markersPerVoice: List<List<SourceMarker>>
            var assignmentId: Long? = null
            var statusForResponse: String = "song"
            var reviewCommentForResponse: String = ""

            if (mode == "song") {
                sourceTexts = song.sourceTextList.toMutableList()
                markersPerVoice = song.sourceMarkersList.toMutableList()
            } else {
                val a =
                    SongAssignment.getById(id, db, storageService, storageApiClient)
                        ?: return@withDb mapOf("found" to false, "id" to id, "songId" to songId)
                if (a.songId != song.id) return@withDb mapOf("found" to false, "id" to id, "songId" to songId)
                assignmentId = a.id
                val draft = SongAssignmentDraft.getByAssignment(a.id, db, storageService, storageApiClient)
                if (draft != null) {
                    sourceTexts = draft.editedTextsPerVoice(json).toMutableList()
                    markersPerVoice = draft.editedMarkersPerVoice(json).toMutableList()
                } else {
                    sourceTexts = song.sourceTextList.toMutableList()
                    markersPerVoice = song.sourceMarkersList.toMutableList()
                }
                statusForResponse =
                    SongAssignmentStatus
                        .resolve(
                            a.adminStatus,
                            draft?.userStatus,
                            a.reviewedAt,
                            draft?.submittedAt,
                        ).dbValue
                reviewCommentForResponse = if (statusForResponse == SongAssignmentStatus.REJECTED.dbValue) a.reviewComment else ""
            }

            mapOf(
                "found" to true,
                "mode" to mode,
                "id" to id,
                "songId" to song.id,
                "songName" to song.songName,
                "author" to song.author,
                "album" to song.album,
                "year" to song.year.takeIf { it > 0 },
                "track" to song.track.takeIf { it > 0 },
                "key" to song.key.takeIf { it.isNotBlank() },
                "bpm" to song.bpm,
                // BR-480 (аудит #336, пакет PKG-S3-33, OpenProject #405): тип песни —
                // часть контракта `/api/song/{id}/playerdata`. Без него инлайн-превью
                // мини-редактора (buildInlinePlayerData → KaraokePlayer._isCaptionOnly)
                // не могло отличить инструменталь/поэзию от обычной песни и рисовало
                // пустую караоке-разметку вместо статичной надписи.
                "songType" to song.songType.dbValue,
                "voiceCount" to markersPerVoice.size,
                "sourceTexts" to sourceTexts,
                "markersPerVoice" to markersPerVoice,
                "audioVocalsUrl" to "/api/song/${song.id}/filevoice.mp3",
                "audioAccompanimentUrl" to "/api/song/${song.id}/fileminus.mp3",
                "audioBassUrl" to if (File(song.bassNameFlac).exists()) "/api/song/${song.id}/filebass.mp3" else null,
                "audioDrumsUrl" to if (File(song.drumsNameFlac).exists()) "/api/song/${song.id}/filedrums.mp3" else null,
                "albumImageUrl" to
                    song.pictureAlbum?.storageFileName?.let {
                        "/api/picture/file?file=${java.net.URLEncoder.encode(it, java.nio.charset.StandardCharsets.UTF_8)}"
                    },
                "artistImageUrl" to
                    song.pictureAuthor?.storageFileName?.let {
                        "/api/picture/file?file=${java.net.URLEncoder.encode(it, java.nio.charset.StandardCharsets.UTF_8)}"
                    },
                "exportBaseName" to "${song.fileName} [id-${song.id}]".rightFileName(),
                "canEdit" to true,
                "assignmentId" to assignmentId,
                "reviewComment" to reviewCommentForResponse,
                "status" to statusForResponse,
            )
        }
    }

    // Сохранить правки (ВСЕ голоса разом). sourceTexts/markersPerVoice — JSON-массивы.
    // В режиме "song" пишет напрямую в Song в ту же БД, что и assignmentsTarget (setSourceMarkers/
    // setSourceText тригерят saveToDb внутри). В режиме "assignment" — создаёт/обновляет черновик
    // задания (аналогично PublicSongEditorController.save, но без проверки canEdit — для админа
    // редактирование открыто в любом статусе).
    @PostMapping("/edit/save")
    @ResponseBody
    fun editSave(
        @RequestParam id: Long,
        @RequestParam(required = false, defaultValue = "song") mode: String,
        @RequestParam(required = false) target: String?,
        @RequestParam sourceTexts: String,
        @RequestParam markersPerVoice: String,
    ): Map<String, Any?> {
        if (mode != "song" && mode != "assignment") {
            return mapOf("ok" to false, "error" to "bad_mode")
        }
        // Парсим payload один раз (терпимый Json — ignoreUnknownKeys уже настроен в `json`).
        val parsedTexts: List<String>
        val parsedMarkers: List<List<SourceMarker>>
        try {
            parsedTexts = json.decodeFromString(ListSerializer(String.serializer()), sourceTexts)
            parsedMarkers = json.decodeFromString(ListSerializer(ListSerializer(SourceMarker.serializer())), markersPerVoice)
        } catch (_: Exception) {
            return mapOf("ok" to false, "error" to "bad_payload")
        }

        if (mode == "song") {
            // Пишем Song ВСЕГДА в Connection.local() (локальная БД admin-машины), независимо от
            // значения параметра target (FR-002 спеки specs/232-admin-song-editor-local-db).
            // Sync LOCAL → SERVER — отдельная, явная операция пользователя, а не побочный эффект
            // редактирования. Song.setSourceMarkers/setSourceText делают saveToDb() внутри
            // (пересчитывают resultText/formattedTextSong/formattedTextTabs/formattedTextChords).
            val song =
                Song.loadFromDbById(id, Connection.local(), storageService = storageService, storageApiClient = storageApiClient)
                    ?: return mapOf("ok" to false, "error" to "song_not_found")
            // specs/547-drop-empty-song-voices (FR-011): весь набор голосов применяется ОДНИМ
            // сохранением. Цикл setSourceMarkers/setSourceText писал каждый голос отдельно, а
            // нормализация пустых голосов выполняется внутри сохранения — пустой голос удалялся бы
            // прямо в цикле и следующие голоса легли бы не на свои индексы.
            // Раньше здесь был цикл `for (v in 0 until maxOf(song.countVoices, parsedMarkers.size))`
            // с последующим truncateVoicesTo; итоговое состояние то же: набор из payload.
            song.setAllVoices(markers = parsedMarkers, texts = parsedTexts)
            return mapOf("ok" to true, "voiceCount" to song.countVoices, "idStatus" to song.idStatus)
        } else {
            return withDb(target) { db ->
                val a =
                    SongAssignment.getById(id, db, storageService, storageApiClient)
                        ?: return@withDb mapOf("ok" to false, "error" to "assignment_not_found")
                var draft = SongAssignmentDraft.getByAssignment(a.id, db, storageService, storageApiClient)
                if (draft == null) {
                    draft = SongAssignmentDraft(database = db, storageService = storageService, storageApiClient = storageApiClient)
                    draft.assignmentId = a.id
                    draft.assigneeId = a.assigneeId
                    draft.userStatus = SongAssignmentStatus.USER_IN_PROGRESS
                    KaraokeDbTable.createDbInstance(entity = draft, database = db)
                }
                draft.editedSourceText = SongAssignmentDraft.encodeTextsPerVoice(parsedTexts)
                draft.editedMarkers = SongAssignmentDraft.encodeMarkersPerVoice(parsedMarkers)
                draft.save()
                mapOf(
                    "ok" to true,
                    "status" to SongAssignmentStatus.resolve(a.adminStatus, draft.userStatus, a.reviewedAt, draft.submittedAt).dbValue,
                )
            }
        }
    }

    // Бутстрап текста песни через Whisper-транскрипцию (см. WhisperAsrService) - ТОЛЬКО для
    // голоса, у которого текста ещё нет вообще: "сырой" распознанный текст (whisperText) можно
    // скопировать в WhisperDebugModal и использовать как отправную точку. Раньше этот эндпоинт
    // ещё и расставлял маркеры (word-level интерполяция через WhisperMarkerAligner.alignToMarkers)
    // для уже введённого текста - убрано: forced-alignment ("Точные маркеры",
    // editForcedAlignMarkers) даёт точность на слог вместо интерполяции по слову и дублировал
    // этот путь при непустом тексте, поэтому кнопка "Авто-маркеры" в SubsEdit.vue теперь
    // задизейблена, если текст уже есть - используйте "Точные маркеры" вместо неё.
    @PostMapping("/edit/autoMarkers")
    @ResponseBody
    fun editAutoMarkers(
        @RequestParam id: Long,
        @RequestParam sourceText: String,
    ): Map<String, Any?> {
        if (sourceText.isNotBlank()) return mapOf("ok" to false, "error" to "text_already_exists")

        val song =
            Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return mapOf("ok" to false, "error" to "song_not_found")

        val vocalsFile = File(song.vocalsNameFlac)
        if (!vocalsFile.exists()) return mapOf("ok" to false, "error" to "vocals_not_found")

        // BR-159 (аудит #336, пакет `PKG-S3-23`): причина сбоя ASR доходит до ответа —
        // раньше всё сводилось к «whisper_unavailable», и «сервис не настроен» было
        // неотличимо от «сервер вернул 500».
        val transcription =
            when (val outcome = WhisperAsrService.transcribeDetailed(vocalsFile)) {
                is WhisperAsrService.Outcome.Transcribed -> outcome.dto
                is WhisperAsrService.Outcome.Failed -> return mapOf("ok" to false, "error" to "whisper_unavailable", "reason" to outcome.reason)
            }
        val words = WhisperAsrService.flatWords(transcription)
        if (words.isEmpty()) return mapOf("ok" to false, "error" to "no_speech_recognized")

        // "Сырой" ответ Whisper - SubsEdit.vue показывает его в отдельном отладочном окне,
        // markers всегда пуст (см. комментарий выше) - WhisperDebugModal умеет копировать один
        // текст без применения маркеров (кнопка "Применить маркеры" задизейблена без них).
        val whisperText = transcription.text.ifBlank { transcription.segments.joinToString(" ") { it.text }.trim() }

        return mapOf(
            "ok" to true,
            "whisperText" to whisperText,
            "whisperWords" to words,
            "markers" to emptyList<Any>(),
        )
    }

    // Согласование официального текста с Whisper для ещё НЕ размеченной песни (см. план фичи
    // "Согласование официального текста с Whisper"): находит вставки (что-то реально спето, но
    // отсутствует в тексте) и возвращает дополненный текст. Ничего не сохраняет - только
    // предоставляет исправленный текст, дальше он идёт как вход для forced-alignment (align.py/
    // serve.py, взамен нынешнего alignToMarkers на этом эндпоинте) - интеграция с SubsEdit/serve.py
    // отдельная, следующая итерация (см. план фичи, "Вне рамок").
    @PostMapping("/edit/reconcileText")
    @ResponseBody
    fun editReconcileText(
        @RequestParam id: Long,
        @RequestParam sourceText: String,
    ): Map<String, Any?> {
        if (sourceText.isBlank()) return mapOf("ok" to false, "error" to "empty_source_text")

        val song =
            Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return mapOf("ok" to false, "error" to "song_not_found")

        val vocalsFile = File(song.vocalsNameFlac)
        if (!vocalsFile.exists()) return mapOf("ok" to false, "error" to "vocals_not_found")

        // BR-159: причина сбоя ASR доходит до ответа.
        val transcription =
            when (val outcome = WhisperAsrService.transcribeDetailed(vocalsFile)) {
                is WhisperAsrService.Outcome.Transcribed -> outcome.dto
                is WhisperAsrService.Outcome.Failed -> return mapOf("ok" to false, "error" to "whisper_unavailable", "reason" to outcome.reason)
            }
        val words = WhisperAsrService.flatWords(transcription)
        if (words.isEmpty()) return mapOf("ok" to false, "error" to "no_speech_recognized")

        val reconciledText = WhisperMarkerAligner.reconcileText(sourceText, words)
        return mapOf(
            "ok" to true,
            "text" to reconciledText,
            "changed" to (reconciledText != sourceText),
            // Для отладочного окна на фронте (переиспользует WhisperDebugModal) - видно, что именно
            // услышал Whisper, раз текст в итоге поменялся.
            "whisperWords" to words,
        )
    }

    // Расстановка маркеров через forced-alignment (alignment-ml/serve.py, см. AlignmentServiceClient) -
    // взамен Whisper ASR (editAutoMarkers): текст УЖЕ известен (обычно после /edit/reconcileText),
    // модель просто выравнивает его по аудио - точность на слог, без интерполяции. Ничего не
    // сохраняет, как и editAutoMarkers - фронт показывает результат на подтверждение, сохраняет
    // обычным Save.
    @PostMapping("/edit/forcedAlignMarkers")
    @ResponseBody
    fun editForcedAlignMarkers(
        @RequestParam id: Long,
        @RequestParam sourceText: String,
        @RequestParam(required = false) useFinetunedModel: Boolean?,
    ): Map<String, Any?> {
        if (sourceText.isBlank()) return mapOf("ok" to false, "error" to "empty_source_text")

        val song =
            Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return mapOf("ok" to false, "error" to "song_not_found")

        val vocalsFile = File(song.vocalsNameFlac)
        if (!vocalsFile.exists()) return mapOf("ok" to false, "error" to "vocals_not_found")

        // useFinetunedModel не передан фронтом (старый кэш и т.п.) - берём дефолт из настроек
        // (alignmentUseFinetunedModel), а не жёстко false, чтобы свойство реально на что-то влияло.
        val effectiveUseFinetuned = useFinetunedModel ?: KaraokeProperties.getBoolean("alignmentUseFinetunedModel")
        val response =
            AlignmentServiceClient.align(vocalsFile, sourceText, effectiveUseFinetuned)
                ?: return mapOf("ok" to false, "error" to "alignment_service_unavailable")
        if (!response.ok || response.syllables.isEmpty()) return mapOf("ok" to false, "error" to "no_alignment_result")

        val syllableTimes = response.syllables.map { (it.startMs / 1000.0) to (it.endMs / 1000.0) }
        val markers =
            WhisperMarkerAligner.buildMarkersFromSyllableTimes(sourceText, syllableTimes)
                ?: return mapOf("ok" to false, "error" to "syllable_count_mismatch")

        return mapOf("ok" to true, "markers" to markers)
    }

    // AI-редактор текста (кнопка в SubsEdit.vue): исправление орфографии/пунктуации через LLM -
    // Единый клиент LLM (LlmChatService: «Пресет DSH» через хост-фасад либо fallback LM Studio),
    // тот же клиент, что и у ScraperAgent для поиска текстов песен (решение 3a)
    // (см. archive/docs/features/llm-lyrics-search.md). Ничего не сохраняет - фронт показывает результат
    // с подсветкой правок, применяет обычным Apply, сохраняет обычным Save.
    @PostMapping("/edit/correctText")
    @ResponseBody
    fun editCorrectText(
        @RequestParam mode: String,
        @RequestParam sourceText: String,
    ): Map<String, Any?> {
        if (sourceText.isBlank()) return mapOf("ok" to false, "error" to "empty_source_text")
        if (mode != "spelling" && mode != "punctuation") return mapOf("ok" to false, "error" to "bad_mode")

        val corrected =
            try {
                if (mode == "spelling") TextCorrectorAgent.fixSpelling(sourceText) else TextCorrectorAgent.fixPunctuation(sourceText)
            } catch (e: Exception) {
                null
            } ?: return mapOf("ok" to false, "error" to "lm_studio_unavailable")

        return mapOf("ok" to true, "text" to corrected)
    }

    // Спека 131 (US1): идемпотентно ставит задачу RENDER_MP4_DEMO в tbl_processes для только что
    // одобренной песни. Гард «уже есть активный процесс (WAITING/WORKING)» — пропускаем, чтобы
    // повторный approve (или параллельный ручной триггер «Рендер MP4 DEMO») не плодил дублей.
    //
    // Логика:
    //   1. SELECT по tbl_processes — есть ли активный процесс для этой песни.
    //   2. Если есть — пишем в лог skip и выходим.
    //   3. Иначе — KaraokeProcess.createProcess(...) с параметрами DEMO (1280x720@30,
    //      threadId=0 — HEAVY_RENDER lane, prior=5).
    //   4. Любое исключение ловим здесь, чтобы сбой не откатил уже совершённый апрув
    //      (см. contracts/pipeline.md §5 «Изоляция сбоев»).
    //
    // Пост-хук публикации в Telegram живёт в KaraokeProcessThread.run() — не здесь.
    //
    // @see archive/docs/features/approve-pipeline.md
    // @see specs/131-fix-approve-demo-render-telegram-sync/contracts/pipeline.md
    // @see specs/131-fix-approve-demo-render-telegram-sync/research.md (D-1, D-3)
    private fun triggerRenderMp4DemoIfNeeded(song: Song) {
        println("[approve/render-demo-helper] START for songId=${song.id}")
        val connection = WORKING_DATABASE.getConnection()
        if (connection == null) {
            println("[approve/render-demo-helper] WORKING_DATABASE.getConnection() == null — bail out (no LOCAL connection)")
            return
        }
        try {
            connection.createStatement().use { st ->
                val rs =
                    st.executeQuery(
                        """
                        SELECT id FROM tbl_processes
                        WHERE song_id = ${song.id}
                          AND process_type = 'RENDER_MP4_DEMO'
                          AND process_status IN ('WAITING','WORKING')
                        """.trimIndent(),
                    )
                rs.use {
                    val hasActive = it.next()
                    println("[approve/render-demo-helper] SELECT guard done: hasActive=$hasActive for songId=${song.id}")
                    if (hasActive) {
                        println("[approve/render-demo] skip — уже есть активный процесс для песни ${song.id}")
                        return
                    }
                }
            }
            println("[approve/render-demo-helper] calling KaraokeProcess.createProcess(action=RENDER_MP4_DEMO, prior=5, threadId=0, doWait=true) for songId=${song.id}")
            KaraokeProcess.createProcess(
                song = song,
                action = KaraokeProcessTypes.RENDER_MP4_DEMO,
                doWait = true,
                prior = 5,
                threadId = 0,
                // Фича 136: БЕЗ ЭТОГО context'а KaraokeProcess.createProcess упадёт на
                // defaults в KaraokeProcess.kt:1857 — version="KARAOKE", 1920x1080@60fps. То есть вместо
                // DEMO-рендера запускался полноценный KARAOKE-рендер (медленно, 1920x1080@60fps), а сообщение
                // «процесс создан» печаталось безобидно. С этим контекстом:
                // - "version=DEMO" -> isDemo=true -> defaults становятся 1280/720/30 (если context
                //   не указан, fallback на KARAOKE!). Раньше fallback'ы ловили «по умолчанию KARAOKE».
                // - явные значения 1280/720/30 — перестраховка: если в будущем дефолты снова изменятся,
                //   наш DEMO-рендер останется маленьким.
                context =
                    mapOf(
                        "version" to RenderVersion.DEMO.name,
                        "width" to 1280,
                        "height" to 720,
                        "fps" to 30,
                        // Спека 144: маркер источника — читается пост-хуком в KaraokeProcessWorker,
                        // чтобы публикация в Telegram шла ТОЛЬКО за рендером, запущенным апрувом
                        // (сменой idStatus на 6), а не любым ручным рендером DEMO из интерфейса.
                        "trigger" to "approve",
                    ),
            )
            println("[approve/render-demo] создан процесс RENDER_MP4_DEMO для песни ${song.id}")
            println("[approve/render-demo-helper] END OK for songId=${song.id}")
        } catch (e: Exception) {
            // BR-224: SLF4J со стеком (ADR local-0005) — `println` с одним
            // `e.message` терял и уровень, и категорию, и стек.
            AppLog.error(
                category = CATEGORY,
                code = "EDITOR-002",
                event = "editor.render_demo.failed",
                fields = mapOf("songId" to song.id),
                error = e,
            )
        }
    }

    companion object {
        /** Категория логов (KARAOKE-387). */
        const val CATEGORY = "com.svoemesto.karaokeapp.controllers.SongEditorController"

        /** BR-223: число полос локов апрува (степень двойной параллельности). */
        private const val APPROVE_LOCKS = 16
    }
}
