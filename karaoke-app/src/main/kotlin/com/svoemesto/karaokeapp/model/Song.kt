@file:Suppress("ktlint:standard:max-line-length")

package com.svoemesto.karaokeapp.model

import com.svoemesto.karaokeapp.tuple.AudioProbe
import com.svoemesto.karaokeapp.tuple.KeyBpmSidecar
import com.svoemesto.karaokeapp.tuple.TupleScope

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.svoemesto.karaokeapp.*
import com.svoemesto.karaokeapp.mlt.MltProp
import com.svoemesto.karaokeapp.services.*
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicConfig
import com.svoemesto.karaokeapp.textfiledictionary.SyncIdsDictionary
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.Serializable
import java.nio.file.Files
import java.nio.file.Paths
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.sql.Timestamp
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.*
import javax.imageio.ImageIO
import kotlin.io.path.Path
import kotlin.jvm.Transient
import kotlin.math.abs
import org.slf4j.LoggerFactory
import com.svoemesto.karaokeapp.AppLog

// @Component

/**
 * Главная сущность Karaoke — песня (одна запись в `tbl_songs`).
 *
 * Хранит:
 * - Метаданные: `id`, `name`, `author`, `year`, `album`, `songType` (song/instrumental/poetry).
 * - Аудио: `sourceFileName`, `vocalsFileName`, `accompanimentFileName`, `mixFileName`.
 * - Контент: `sourceText`, `translatedText`, `chordsText`.
 * - Параметры рендера: ~150 настраиваемых полей из [KaraokeProperties]
 *   (шрифты, цвета, отступы, тайминги, горизонт, watermark).
 * - Состояние пайплайна: `idStatus` (0..7), `lastUpdate`, флаги ремонта
 *   (`isAudioAnalizeNeed`, `isMelodyNeed`, и т.п.).
 * - Внешние ссылки: Telegram (`id_telegram_*`), VK, SponsorBoard и др.
 *
 * Реализует:
 * - [KaraokeDbTable] — reflection-loader: [saveToDb] через диффинг in-memory
 *   состояния с БД, [loadListFromDb] / [loadFromDbById] через SELECT.
 *   ВАЖНО: nullable-колонки в БД должны быть объявлены nullable в Kotlin
 *   (см. [constitution.md] и DEVELOPMENT.md «reflection-loader и nullable-колонки»).
 * - [KaraokeStorage] — `storageBucketName = "karaoke"`, `storageFileName`
 *   строится из автора/года/альбома/имени-файла.
 * - [Comparable] — сортировка по [com.svoemesto.karaokeapp.model.SongField].
 *
 * JSON-сериализация (Jackson): при сериализации поля `database`, `storageService`,
 * `pictureAuthor`, `pictureAlbum` исключаются (transient/runtime-зависимости).
 * ВАЖНО: Kotlin `val isX: Boolean` Jackson сериализует как `"x"` (без `is`) —
 * см. DEVELOPMENT.md «Kotlin is*-поля».
 *
 * @property database подключение к БД (local/remote/virtual) — DI через конструктор.
 * @property storageService MinIO-клиент — DI через конструктор.
 * @property storageApiClient HTTP-клиент для remote-операций — DI через конструктор.
 * @see archive/docs/features/async-process-queue.md (Song создаёт процессы)
 * @see archive/docs/features/dual-db-sync.md (Song — основная syncable-сущность)
 * @see archive/docs/features/mlt-generator.md (Song — входные данные для MLT)
 */
@JsonIgnoreProperties(value = ["database", "storageService", "pictureAuthor", "pictureAlbum"])
class Song(
    override val database: KaraokeConnection = WORKING_DATABASE,
    override val storageService: KaraokeStorageService = KSS_APP,
    override val storageApiClient: StorageApiClient = SAC_APP,
) : Serializable,
    Comparable<Song>,
    KaraokeStorage,
    KaraokeDbTable {
    override val storageBucketName: String get() = "karaoke"
    override val storageFileName: String get() = "$author/$year - $album/$fileName"
    override val storageFileNamePreview: String get() = ""

    override fun getTableName() = TABLE_NAME

    fun createProcessDemux2(
        threadId: Int? = null,
        prior: Int? = null,
    ) {
        KaraokeProcess.createProcess(
            song = this,
            action = KaraokeProcessTypes.DEMUCS2,
            doWait = true,
            prior = prior ?: -1,
            threadId = threadId ?: 1,
        )
    }

    fun createProcessDemux5(
        threadId: Int? = null,
        prior: Int? = null,
    ) {
        KaraokeProcess.createProcess(
            song = this,
            action = KaraokeProcessTypes.DEMUCS5,
            doWait = true,
            prior = prior ?: -1,
            threadId = threadId ?: 1,
        )
    }

//    fun createProcessMp3Song(threadId: Int? = null, prior:Int? = null) {
//        KaraokeProcess.createProcess(
//            song = this,
//            action = KaraokeProcessTypes.FF_MP3_LYR,
//            doWait = true,
//            prior = prior ?: -1,
//            threadId = threadId ?: 1
//        )
//    }
//
//    fun createProcessMp3Accompaniment(threadId: Int? = null, prior:Int? = null) {
//        KaraokeProcess.createProcess(
//            song = this,
//            action = KaraokeProcessTypes.FF_MP3_KAR,
//            doWait = true,
//            prior = prior ?: -1,
//            threadId = threadId ?: 1
//        )
//    }

    fun createProcessVideo720(
        songVersion: SongVersion,
        threadId: Int? = null,
        prior: Int? = null,
    ) {
        when (songVersion) {
            SongVersion.KARAOKE -> {
                KaraokeProcess.createProcess(
                    song = this,
                    action = KaraokeProcessTypes.FF_720_KAR,
                    doWait = true,
                    prior = prior ?: -1,
                    threadId = threadId ?: 1,
                )
            }
            SongVersion.LYRICS -> {
                KaraokeProcess.createProcess(
                    song = this,
                    action = KaraokeProcessTypes.FF_720_LYR,
                    doWait = true,
                    prior = prior ?: -1,
                    threadId = threadId ?: 1,
                )
            }

            SongVersion.CHORDS,
            SongVersion.TABS,
            -> {}
        }
    }

    @Suppress("unused")
    fun healthReportList(): List<HealthReport> = HealthReport.getHealthReportList(song = this)

    var formattedTextSong: String
        get() {
            val txt = fields[SongField.FORMATTED_TEXT_SONG] ?: ""
            return txt
        }
        set(value) {
            fields[SongField.FORMATTED_TEXT_SONG] = value
        }

    var formattedTextTabs: String
        get() {
            val txt = fields[SongField.FORMATTED_TEXT_TABS] ?: ""
            return txt
        }
        set(value) {
            fields[SongField.FORMATTED_TEXT_TABS] = value
        }

    var formattedTextChords: String
        get() {
            val txt = fields[SongField.FORMATTED_TEXT_CHORDS] ?: ""
            return txt
        }
        set(value) {
            fields[SongField.FORMATTED_TEXT_CHORDS] = value
        }

    /** Краткий текст-факт о песне (без разметки/выделения), показывается в тултипе на странице песни. */
    var description: String
        get() = fields[SongField.DESCRIPTION] ?: ""
        set(value) {
            fields[SongField.DESCRIPTION] = value
        }

    /** Короткая пометка рядом с названием песни в информационном блоке. */
    var shortDescription: String
        get() = fields[SongField.SHORT_DESCRIPTION] ?: ""
        set(value) {
            fields[SongField.SHORT_DESCRIPTION] = value
        }

    /** Предупреждение, показываемое красным в информационном блоке карточки песни. */
    var warning: String
        get() = fields[SongField.WARNING] ?: ""
        set(value) {
            fields[SongField.WARNING] = value
        }

    private var _rootFolder: String = ""
    var readonly = false

    /**
     * Корневой каталог песни.
     *
     * BR-073 (аудит #336, пакет PKG-S3-22): геттер — **чистое чтение**.
     *
     * Раньше при отсутствующем каталоге геттер перебирал [PROJECT_ROOT_FOLDERS], подставляя
     * хвост исходного пути, и при ПЕРВОМ совпадении (1) менял `_rootFolder` и (2) выполнял
     * `UPDATE tbl_songs SET root_folder = ?` — то есть обычное чтение свойства писало в БД,
     * а совпадение хвоста не проверялось на однозначность (чужой каталог того же автора
     * под другим корнем давал «чужой» `root_folder`, который дальше использовался как рабочий:
     * `done_files/`, `symlink_*`, `renameAllArtifacts`, `deleteFromDb`).
     *
     * Теперь починка — явная операция [repairRootFolder]: кандидат принимается, только если
     * он ЕДИНСТВЕННЫЙ и в нём лежит файл этой песни. Вызывается из health-проверки песни
     * (`HealthReport.getHealthReportList`), а не из геттера.
     */
    var rootFolder: String
        get() = _rootFolder
        set(value) {
            _rootFolder = value
        }

    /**
     * Кандидаты корневого каталога для починки [rootFolder] (BR-073) — чистая функция,
     * ничего не пишет ни в БД, ни в память объекта.
     *
     * Кандидат — существующий каталог вида `<корень из PROJECT_ROOT_FOLDERS>/<хвост исходного
     * пути>`; хвосты перебираются от самого длинного к самому короткому (как в прежней
     * эвристике). Список может содержать несколько элементов — тогда починка не выполняется
     * (fail-closed, см. [repairRootFolder]).
     *
     * @return существующие каталоги-кандидаты (пустой список — починить нечего)
     */
    internal fun rootFolderRepairCandidates(roots: List<String> = PROJECT_ROOT_FOLDERS): List<String> {
        if (_rootFolder.isBlank()) return emptyList()
        if (database.name != "LOCAL") return emptyList()
        return rootFolderCandidatePaths(_rootFolder, roots)
    }

    /**
     * Явная починка [rootFolder] (BR-073) — единственное место, где `root_folder` пишется.
     *
     * Правила (fail-closed):
     * 1. Кандидат должен быть **единственным**: иначе непонятно, чей это каталог — починка
     *    не выполняется, в лог уходит WARN;
     * 2. В кандидате должен лежать файл этой песни (сверка по имени файла) — иначе это
     *    каталог другой песни;
     * 3. Запись в БД — только после успешной проверки; ошибка записи — WARN, а не `println`.
     *
     * @return `true`, если корень был найден, применён и записан
     */
    fun repairRootFolder(roots: List<String> = PROJECT_ROOT_FOLDERS): Boolean {
        if (id <= 0L) {
            persistenceLog.warn("song.root_folder.repair_skipped: songId={} песня ещё не сохранена — корень не меняем", id)
            return false
        }
        val candidates = rootFolderRepairCandidates(roots).filter { rootFolderContainsSongFile(it) }
        if (candidates.size != 1) {
            persistenceLog.warn(
                "song.root_folder.repair_skipped: songId={} кандидатов={} (нужен ровно один) — корень не изменён",
                id,
                candidates.size,
            )
            return false
        }
        val candidate = candidates.first()
        val connection = database.getConnection()
        if (connection == null) {
            persistenceLog.warn("song.root_folder.repair_failed: songId={} нет соединения с БД {} — корень не изменён", id, database.name)
            return false
        }
        return try {
            connection.prepareStatement("UPDATE tbl_songs SET root_folder = ? WHERE id = ?").use { ps ->
                ps.setString(1, candidate)
                ps.setLong(2, id)
                ps.executeUpdate()
            }
            _rootFolder = candidate
            persistenceLog.warn("song.root_folder.repaired: songId={} новый корень '{}'", id, candidate)
            true
        } catch (e: Exception) {
            persistenceLog.warn("song.root_folder.repair_failed: songId={} корень '{}' не записан: {}", id, candidate, e.toString())
            false
        }
    }

    /**
     * Проверка «каталог принадлежит этой песне» (BR-073): в каталоге должен лежать файл
     * с именем этой песни (`<fileName>.flac`, либо производное имя вида `<fileName>-vocals.flac`).
     */
    private fun rootFolderContainsSongFile(candidate: String): Boolean =
        rootFolderHasSongFile(candidate, fileName)

    /**
     * Длительность аудиофайла песни, мс.
     *
     * BR-083 (аудит #336, пакет PKG-S3-22): геттер больше НЕ запускает `ffprobe` и НЕ пишет
     * `UPDATE tbl_songs SET song_ms = …`. Раньше обычное чтение свойства (в том числе из DTO
     * списка и из эндпоинта границ демо) порождало subprocess, а при недоступном файле —
     * ещё и subprocess на КАЖДОЕ обращение. Теперь: чистое чтение сохранённого значения,
     * отсутствие — `0`; заполнение — явной операцией [refreshDurationMsFromAudioFile]
     * (импорт/анализ/редактор).
     */
    var ms: Long
        get() = fields[SongField.MS]?.toLongOrNull() ?: 0L
        set(value) {
            fields[SongField.MS] = value.toString()
        }

    /**
     * Явное заполнение [ms] по аудиофайлу (`ffprobe`), BR-083.
     *
     * Вызывать осознанно (импорт, анализ, рендер), а не из геттера. Ошибка внешнего CLI —
     * `WARN` с путём и `0`, без исключения: шаг цепочки не должен падать из-за метаданных.
     *
     * @param measuredDurationMs уже измеренная длительность (мс). Если задана — повторный
     *   запуск `ffprobe` не делается: кортеж уже измерил длительность источника (см.
     *   [com.svoemesto.karaokeapp.tuple.AudioProbe]), а второй прогон — лишний процесс.
     * @return длительность в мс (0 — файл недоступен/`ffprobe` не ответил)
     */
    fun refreshDurationMsFromAudioFile(measuredDurationMs: Long? = null): Long {
        val stored = ms
        if (stored > 0L) return stored
        val durationMs = measuredDurationMs ?: measureDurationMsFromAudioFile()
        if (durationMs <= 0L) return 0L
        fields[SongField.MS] = durationMs.toString()
        val connection = database.getConnection()
        if (connection == null) {
            sourceMarkersLog.warn("refreshDurationMsFromAudioFile: нет соединения с БД {} — song_ms не сохранён", database.name)
            return durationMs
        }
        connection.prepareStatement("UPDATE tbl_songs SET song_ms = ? WHERE id = ?").use { ps ->
            ps.setLong(1, durationMs)
            ps.setLong(2, id)
            try {
                ps.executeUpdate()
            } catch (e: Exception) {
                sourceMarkersLog.warn("refreshDurationMsFromAudioFile: song_ms не сохранён (songId={}): {}", id, e.toString())
            }
        }
        return durationMs
    }

    /**
     * Измерить длительность аудиофайла песни (`ffprobe`), ничего не сохраняя.
     *
     * @return длительность в мс (0 — файл недоступен/`ffprobe` не ответил).
     */
    fun measureDurationMsFromAudioFile(): Long {
        val args =
            listOf(
                "ffprobe",
                "-v",
                "error",
                "-show_entries",
                "format=duration",
                "-of",
                "default=noprint_wrappers=1:nokey=1",
                fileAbsolutePath,
            )
        return try {
            ((runCommand(args).trim().toDoubleOrNull() ?: 0.0) * 1000L).toLong()
        } catch (e: Exception) {
            sourceMarkersLog.warn(
                "refreshDurationMsFromAudioFile: ffprobe не дал длительность (songId={}, файл='{}'): {}",
                id,
                fileAbsolutePath,
                e.toString(),
            )
            0L
        }
    }

    /**
     * Перечитать песню из БД перед применением правок (паттерн «reload-from-db-before-save»).
     *
     * **Зачем.** Песня, созданная импортом из папки, живёт в памяти десятки секунд: за это время
     * параллельный кортеж (демукс → mp3 → загрузка) успевает записать в БД длительность
     * (`song_ms`) и тональность/темп (`song_tone`/`song_bpm`). Если применить правки к
     * устаревшему объекту, `getDiff()` увидит расхождение по этим полям и `UPDATE` затрёт их
     * пустыми значениями из устаревшего объекта — песня останется с нулевой длительностью.
     *
     * Тот же приём применён в импорте для текста (specs/278-fix-key-loss-on-lyrics-search,
     * specs/281-find-lyrics-overwrites-key-bpm) — здесь он нужен и для применения правок
     * родителя/аудио-родителя.
     *
     * @return свежий объект песни или `null`, если песни в БД нет (тогда вызывающий решает сам).
     */
    fun reloadForApply(): Song? {
        if (id <= 0L) return null
        return Song.loadFromDbById(
            id = id,
            database = database,
            sync = false,
            storageService = storageService,
            storageApiClient = storageApiClient,
        )
    }

    var fileName: String = ""
//    val rightSettingFileName: String get() {
//        val resultList: MutableList<String> = mutableListOf()
//        if (year != 0L ) resultList.add("$year")
//        if (track != 0L ) resultList.add("(${"%02d".format(track)})")
//        resultList.add("[$author] -")
//        resultList.add(songName)
//        return resultList
//            .joinToString(" ")
//            .replace("?","")
//            .replace(":","-")
//            .replace("!","")
//            .replace("$","s")
//            .replace("*","x")
//            .replace("/","")
//    }

    var tags: String = ""
    var fields: MutableMap<SongField, String> = mutableMapOf()

    var firstSongInAlbum: Boolean = false

    val sortString: String get() {
        return listOf(
            author,
            year.toString(),
            album,
            "%3d".format(track),
        ).joinToString(" - ")
//        return if (dateTimePublish == null) {
//            listOf(
//                author, year.toString(), album, "%3d".format(track)
//            ).joinToString(" - ")
//        } else
//        {
//            "%15d".format(dateTimePublish.time)
//        }
    }

    override var id: Long
        get() = fields[SongField.ID]?.toLongOrNull() ?: 0L
        set(value) {
            fields[SongField.ID] = value.toString()
        }
    val idStatus: Long get() = fields[SongField.ID_STATUS]?.toLongOrNull() ?: 0L
    val status: String get() {
        return when (idStatus) {
            0L -> "NONE"
            1L -> "TEXT_CREATE"
            2L -> "TEXT_CHECK"
            3L -> "TEXT_WORDS_VERIFIED"
            4L -> "MARKERS_CREATED"
            5L -> "MARKERS_VERIFIED"
            6L -> "READY"
            else -> "N/A"
        }
    }

    var sourceText: String
        get() {
            val txt = fields[SongField.SOURCE_TEXT] ?: ""
            return txt
        }
        set(value) {
            fields[SongField.SOURCE_TEXT] = value
        }

    val haveSourceText: Boolean get() = (sourceText != "" && sourceText != "[\"\"]")

    var resultText: String
        get() {
            val txt = fields[SongField.RESULT_TEXT] ?: ""
            return txt
        }
        set(value) {
            fields[SongField.RESULT_TEXT] = value
        }

    var statusProcessLyrics: String = ""
    var statusProcessKaraoke: String = ""
    var statusProcessChords: String = ""
    var statusProcessMelody: String = ""
    var statusProcessDemo: String = ""

    @get:JsonIgnore
    val sourceTextList: List<String>
        get() {
            return try {
                Json.decodeFromString(ListSerializer(String.serializer()), sourceText)
            } catch (_: Exception) {
                val data = listOf(sourceText)
//                fields[SongField.SOURCE_TEXT] = Json.encodeToString(data)
//                saveToDb()
                data
            }
        }

    @get:JsonIgnore
    @Suppress("unused")
    val sourceSyllables: String get() {
        return Json.encodeToString(sourceSyllablesList)
    }

    @get:JsonIgnore
    val sourceSyllablesList: List<List<String>> get() {
        val result: MutableList<List<String>> = mutableListOf()
        sourceTextList.forEachIndexed { index, _ ->
            val voiceText = getSourceText(index)
            result.add(getSyllables(voiceText))
        }
        return result
    }

    @get:JsonIgnore
    var sourceMarkers: String
        get() =
            if (fields[SongField.SOURCE_MARKERS] == null ||
                fields[SongField.SOURCE_MARKERS] == ""
            ) {
                "[[]]"
            } else {
                fields[SongField.SOURCE_MARKERS]!!
            }
        set(value) {
            fields[SongField.SOURCE_MARKERS] = value
        }

    /**
     * Разметка песни по голосам.
     *
     * BR-072 (аудит #336, пакет PKG-S3-22): геттер больше НЕ пишет в БД. Раньше при
     * неразбираемом JSON он перезаписывал `source_markers` результатом разбора и вызывал
     * `saveToDb()` — обычное ЧТЕНИЕ объекта уничтожало разметку (`"[]"`), если не разобрался
     * ни multi-voice, ни одиночный формат. Теперь: fallback + `ERROR` с `songId` и исходной
     * строкой; миграция формата — явная операция ([migrateSourceMarkersFormat]).
     */
    @get:JsonIgnore
    val sourceMarkersList: List<List<SourceMarker>> get() = parseSourceMarkersOrEmpty(sourceMarkers)

    /**
     * Разбор `source_markers` без побочных эффектов: multi-voice формат, при неудаче —
     * одиночный голос, при неудаче — пустой список (BR-072).
     */
    internal fun parseSourceMarkersOrEmpty(raw: String): List<List<SourceMarker>> =
        try {
            Json.decodeFromString(ListSerializer(ListSerializer(SourceMarker.serializer())), raw)
        } catch (_: Exception) {
            try {
                listOf(Json.decodeFromString(ListSerializer(SourceMarker.serializer()), raw))
            } catch (_: Exception) {
                sourceMarkersLog.error(
                    "Не удалось десериализовать source_markers (songId={}, файл='{}'): значение '{}'",
                    id,
                    fileName,
                    raw,
                )
                emptyList()
            }
        }

    /**
     * Явная миграция формата `source_markers` (BR-072): единственное место, где разбор
     * «одиночного» формата превращается в запись. Вызывать осознанно (health-action/импорт),
     * а не из геттера; исходное значение теряется только здесь и осознанно.
     *
     * @return `true`, если формат требовал миграции и он был переписан
     */
    fun migrateSourceMarkersFormat(): Boolean {
        val raw = sourceMarkers
        try {
            Json.decodeFromString(ListSerializer(ListSerializer(SourceMarker.serializer())), raw)
            return false
        } catch (_: Exception) {
            // падаем дальше: возможно, это одиночный формат
        }
        val single =
            try {
                listOf(Json.decodeFromString(ListSerializer(SourceMarker.serializer()), raw))
            } catch (_: Exception) {
                sourceMarkersLog.error(
                    "migrateSourceMarkersFormat: значение не разбирается, миграция отменена (songId={}, файл='{}')",
                    id,
                    fileName,
                )
                return false
            }
        sourceMarkersLog.warn(
            "migrateSourceMarkersFormat: одиночный формат source_markers переписан в multi-voice (songId={}, файл='{}')",
            id,
            fileName,
        )
        sourceMarkers = Json.encodeToString(single)
        saveToDb()
        return true
    }

    @get:JsonIgnore
    val hasMelody: Boolean get() =
        sourceMarkersList.flatten().any {
            it.markertype in
                listOf(Markertype.SYLLABLES.value, Markertype.NOTE.value) &&
                it.note.isNotBlank()
        }

    // specs/544-song-artifact-cleanup (FR-007): признак аккордов считается по маркерам
    // разметки из БД (см. [hasChordsInMarkers]) — без чтения файлов субтитров.
    @get:JsonIgnore
    val hasChords: Boolean get() = hasChordsInMarkers(sourceMarkersList.flatten())

    @get:JsonIgnore
    val countVoices: Int get() = sourceMarkersList.size

    /**
     * Число голосов песни по РЕАЛЬНО загруженным маркерам (BR-105, аудит #336).
     *
     * `null` — маркеры не загружены (песня из списка с `withoutMarkersAndText = true`): число
     * голосов НЕИЗВЕСТНО, а не «1». Раньше геттер [sourceMarkers] для незагруженного поля
     * возвращал заглушку `"[[]]"` → [countVoices] == 1 у всех песен списка, и фильтр
     * «Количество голосов» показывал всё при значении 1 и пусто при 2+.
     */
    val countVoicesLoaded: Int?
        get() {
            val raw = fields[SongField.SOURCE_MARKERS] ?: return null
            if (raw.isBlank()) return 0
            return parseSourceMarkersOrEmpty(raw).size
        }

    @Suppress("unused")
    val countNotEmptyVoices: Int get() = sourceMarkersList.filter { it.isNotEmpty() }.size

    /**
     * Результат нормализации голосов последнего сохранения (specs/547-drop-empty-song-voices).
     *
     * Живёт только в памяти: API сохранения голоса по нему вычисляет новый индекс голоса после
     * удаления пустого (FR-010). Сбрасывается в начале каждого `saveToDb()`; в JSON/БД не уходит.
     *
     * @see knowledge/product/features/drop-empty-song-voices.md
     */
    @get:JsonIgnore
    @Transient
    var lastVoiceNormalization: VoiceNormalization? = null

    // specs/547-drop-empty-song-voices: WARN-лог нормализации голосов — факт удаления и fail-safe
    // при нечитаемых данных (FR-012). Категория по конвенции infra.<subsystem>.<feature>.
    private val voiceNormalizeLog = LoggerFactory.getLogger("infra.song.voices")

    /** Логгер разметки/маркеров (BR-072/076/077/078/080/081/082, PKG-S3-22). */
    private val sourceMarkersLog = LoggerFactory.getLogger("infra.song.markers")

    @get:JsonIgnore
    val sourceUnmute: List<Pair<Double, Double>> get() {
        if (sourceMarkersList.isEmpty()) return emptyList()
        val unMuteTimeList = sourceMarkersList[0].filter { it.markertype == Markertype.UNMUTE.value }.map { it.time }
        if (unMuteTimeList.isEmpty()) return emptyList()
        if (unMuteTimeList.size % 2 != 0) return emptyList()
        val result: MutableList<Pair<Double, Double>> = mutableListOf()
        for (i in unMuteTimeList.indices step 2) {
            result.add(Pair(unMuteTimeList[i], unMuteTimeList[i + 1]))
        }
        return result
    }

    val pathToFileLyrics: String get() = "$rootFolder/done_files/$nameFileLyrics".rightFileName()
    val pathToFileKaraoke: String get() = "$rootFolder/done_files/$nameFileKaraoke".rightFileName()
    val pathToFileChords: String get() = "$rootFolder/done_files/$nameFileChords".rightFileName()
    val pathToFileMelody: String get() = "$rootFolder/done_files/$nameFileMelody".rightFileName()
    val pathToFileRenderMp4: String get() = "$rootFolder/done_files/$nameFileRenderMp4".rightFileName()
    val pathToFileKeyBpmFinder: String get() = "$rootFolder/$nameFileKeyBpmFinder".rightFileName()

    val pathToFile720Lyrics: String get() =
        "$pathToFolder720Lyrics/${nameFileLyrics.replace(
            " [lyrics].mp4",
            " [lyrics] 720p.mp4",
        )}".rightFileName()

//    val pathToFileMP3Lyrics: String  get() = "$pathToFolderMP3Lyrics/${nameFileLyrics.replace(" [lyrics].mp4", " [lyrics].mp3")}".rightFileName()
    val pathToFile720Karaoke: String get() =
        "$pathToFolder720Karaoke/${nameFileKaraoke.replace(
            " [karaoke].mp4",
            " [karaoke] 720p.mp4",
        )}".rightFileName()

//    val pathToFileMP3Karaoke: String  get() = "$pathToFolderMP3Karaoke/${nameFileKaraoke.replace(" [karaoke].mp4", " [karaoke].mp3")}".rightFileName()
    val pathToFile720Chords: String get() =
        "$pathToFolder720Chords/${nameFileChords.replace(
            " [chords].mp4",
            " [chords] 720p.mp4",
        )}".rightFileName()
    val pathToFile720Melody: String get() =
        "$pathToFolder720Melody/${nameFileMelody.replace(
            " [tabs].mp4",
            " [tabs] 720p.mp4",
        )}".rightFileName()

    val pathToFolder720Lyrics: String get() = "$PATH_TO_STORE_FOLDER/720p_Lyrics/$author 720p".rightFileName()

//    val pathToFolderMP3Lyrics: String  get() = "$PATH_TO_STORE_FOLDER/MP3_Lyrics/${author} MP3".rightFileName()
    val pathToFolder720Karaoke: String get() = "$PATH_TO_STORE_FOLDER/720p_Karaoke/$author 720p".rightFileName()

//    val pathToFolderMP3Karaoke: String  get() = "$PATH_TO_STORE_FOLDER/MP3_Karaoke/${author} MP3".rightFileName()
    val pathToFolder720Chords: String get() = "$PATH_TO_STORE_FOLDER/720p_Chords/$author 720p".rightFileName()
    val pathToFolder720Melody: String get() = "$PATH_TO_STORE_FOLDER/720p_TABS/$author 720p".rightFileName()

    val pathToStoreFileLyrics: String get() = "$pathToStoreFolderLyrics/$nameFileLyrics".rightFileName()
    val pathToStoreFileKaraoke: String get() = "$pathToStoreFolderKaraoke/$nameFileKaraoke".rightFileName()
    val pathToStoreFileChords: String get() = "$pathToStoreFolderChords/$nameFileChords".rightFileName()
    val pathToStoreFileMelody: String get() = "$pathToStoreFolderMelody/$nameFileMelody".rightFileName()

    val pathToStoreFolderLyrics: String get() = "$PATH_TO_STORE_FOLDER/Lyrics/$author - Lyrics".rightFileName()
    val pathToStoreFolderKaraoke: String get() = "$PATH_TO_STORE_FOLDER/Karaoke/$author - Karaoke".rightFileName()
    val pathToStoreFolderChords: String get() = "$PATH_TO_STORE_FOLDER/Chords/$author - Chords".rightFileName()
    val pathToStoreFolderMelody: String get() = "$PATH_TO_STORE_FOLDER/TABS/$author - TABS".rightFileName()

    val nameFileLogoAlbum: String get() = "$fileName [album].png".rightFileName()
    val nameFileLogoAuthor: String get() = "$fileName [author].png".rightFileName()
    val nameFileLogoAlbumPreview: String get() = "$fileName [album].preview.png".rightFileName()
    val nameFileLogoAuthorPreview: String get() = "$fileName [author].preview.png".rightFileName()
    val nameFileLyrics: String get() = "$fileName [lyrics].mp4".rightFileName()
    val nameFileKaraoke: String get() = "$fileName [karaoke].mp4".rightFileName()
    val nameFileChords: String get() = "$fileName [chords].mp4".rightFileName()
    val nameFileMelody: String get() = "$fileName [tabs].mp4".rightFileName()

    // specs/544-song-artifact-cleanup (FR-009): имя [render]-видео СОХРАНЕНО, хотя файл
    // практически мёртв (на дисках 1 экземпляр): у него есть читатель — ручное
    // воспроизведение через smplayer ([pathToFileRenderMp4], Song.kt:3451-3460).
    val nameFileRenderMp4: String get() = "$fileName [render].mp4".rightFileName()

    fun nameFileRenderMp4ForVersion(version: com.svoemesto.karaokeapp.services.RenderVersion): String =
        "$fileName ${version.fileSuffix}.mp4".rightFileName()

    fun pathToFileRenderMp4ForVersion(version: com.svoemesto.karaokeapp.services.RenderVersion): String =
        "$rootFolder/done_files/${nameFileRenderMp4ForVersion(version)}".rightFileName()

    val nameFileKeyBpmFinder: String get() = "$fileName [key].json".rightFileName()

    val pathToFolderSheetsage: String get() = "$rootFolder/sheetsage".rightFileName()
    val nameFileSheetsagePDF: String get() = "$fileName [sheetsage].pdf".rightFileName()
    val nameFileSheetsageMIDI: String get() = "$fileName [sheetsage].midi".rightFileName()
    val nameFileSheetsageLY: String get() = "$fileName [sheetsage].ly".rightFileName()
    val nameFileSheetsageBeattimes: String get() = "$fileName [beattimes].txt".rightFileName()
    val pathToFileSheetsagePDF: String get() = "$pathToFolderSheetsage/$nameFileSheetsagePDF".rightFileName()
    val pathToFileSheetsageMIDI: String get() = "$pathToFolderSheetsage/$nameFileSheetsageMIDI".rightFileName()
    val pathToFileSheetsageLY: String get() = "$pathToFolderSheetsage/$nameFileSheetsageLY".rightFileName()
    val pathToFileSheetsageBeattimes: String get() = "$pathToFolderSheetsage/$nameFileSheetsageBeattimes".rightFileName()

    @get:JsonIgnore
    val pathToFileLogoAlbum: String get() {
        var path = "$rootFolder/$nameFileLogoAlbum"
        if (File(path).exists()) return path
        path = "$rootFolder/LogoAlbum.png"
        if (File(path).exists()) return path
        path = "${File(rootFolder).parentFile.absolutePath}/LogoAlbum.png"
        if (File(path).exists()) return path
        return ""
    }

    @get:JsonIgnore
    val pathToFileLogoAuthor: String get() {
        var path = "$rootFolder/$nameFileLogoAuthor"
        if (File(path).exists()) return path
        path = "$rootFolder/LogoAuthor.png"
        if (File(path).exists()) return path
        path = "${File(rootFolder).parentFile.absolutePath}/LogoAuthor.png"
        if (File(path).exists()) return path
        return ""
    }

    @get:JsonIgnore
    val pathToFileLogoAlbumPreview: String get() {
        return pathToFileLogoAlbum.replace(".png", ".preview.png")
    }

    @get:JsonIgnore
    val pathToFileLogoAuthorPreview: String get() {
        return pathToFileLogoAuthor.replace(".png", ".preview.png")
    }

    val color: String get() = fields[SongField.COLOR] ?: ""
    val songName: String get() = fields[SongField.NAME] ?: ""

    // specs/277-song-name-censored: цензурированное название песни, предвычисленное по словарю
    // «Censored» ([com.svoemesto.karaokeapp.textfiledictionary.CensoredWordsDictionary])
    // или введённое вручную в SongEdit. Читается из БД-колонки
    // `tbl_songs.song_name_censored` без обращения к `tbl_dictionaries` на горячем пути.
    // `var`, не `val` — сеттер нужен для SongEdit через существующий механизм
    // `setCurrentSongField` в `webvue3-store` (store.js:1610).
    // @see specs/277-song-name-censored/spec.md
    var songNameCensored: String
        get() = fields[SongField.NAME_CENSORED] ?: ""
        set(value) {
            fields[SongField.NAME_CENSORED] = value
        }
    val author: String get() = fields[SongField.AUTHOR] ?: ""
    val album: String get() = fields[SongField.ALBUM] ?: ""
    val date: String get() = fields[SongField.DATE] ?: ""
    val time: String get() = fields[SongField.TIME] ?: ""
    val dateTimePublish: Date? get() = parsePublishDateTime(date, time)
    val onAir: Boolean get() = (
        dateTimePublish != null &&
            dateTimePublish!! <= Calendar.getInstance(TimeZone.getTimeZone("Europe/Moscow")).time
    )

    // Конец окна бесплатного доступа (specs/143-song-free-access-window) — момент эфира + 1
    // календарный месяц (Calendar.MONTH, не фиксированные 30/31 сутки — согласовано с
    // пользователем в /speckit-clarify, длина варьируется 28-31 день). null, если эфир ещё не
    // наступил (onAir=false) — окно отсчитывается только от уже наступившего эфира.
    val freeAccessWindowEnd: Date? get() {
        if (!onAir) return null
        val cal = Calendar.getInstance(TimeZone.getTimeZone("Europe/Moscow"))
        cal.time = dateTimePublish!!
        cal.add(Calendar.MONTH, FREE_ACCESS_WINDOW_MONTHS)
        return cal.time
    }

    // Единственный источник истины для "бесплатно доступна прямо сейчас" (specs/143). НЕ путать с
    // onAir/isPubliclyWatchable — те управляют одноразовым триггером авто-новости "вышла в эфир"
    // (SongReleaseAnnouncementService, specs/089) и намеренно не должны меняться этой формулой.
    // free=true ("всегда бесплатно") даёт доступ независимо от даты эфира/окна.
    // freeAfterOnAir=true (specs/369) — после эфира песня остаётся доступной даже после окончания
    // стандартного окна (см. Song.freeAfterOnAir KDoc). Флаги независимы и хранятся раздельно.
    val isFreelyAvailableNow: Boolean get() = (
        free ||
            (freeAfterOnAir && onAir) ||
            (
                onAir &&
                    Calendar.getInstance(TimeZone.getTimeZone("Europe/Moscow")).time < freeAccessWindowEnd
            )
    )

    // Отформатированный конец окна бесплатного доступа для UI ("В эфире до …", закрома/поиск) —
    // тем же паттерном, что date/time ("dd.MM.yy HH:mm"). null, если песня всегда бесплатна (нет
    // смысла показывать окно) или эфир ещё не наступил.
    val freeAccessWindowEndText: String? get() {
        if (free) return null
        val end = freeAccessWindowEnd ?: return null
        return SimpleDateFormat("dd.MM.yy HH:mm")
            .apply { timeZone = TimeZone.getTimeZone("Europe/Moscow") }
            .format(end)
    }
    val year: Long get() = fields[SongField.YEAR]?.toLongOrNull() ?: 0L
    val track: Long get() = fields[SongField.TRACK]?.toLongOrNull() ?: 0L
    val key: String get() = fields[SongField.KEY] ?: ""
    val bpm: Long get() = fields[SongField.BPM]?.toLongOrNull() ?: 0L
    val resultVersion: Long get() = fields[SongField.RESULT_VERSION]?.toLongOrNull() ?: 0L
    val diffBeats: Long get() = fields[SongField.DIFFBEATS]?.toLongOrNull() ?: 0L

    // specs/126-key-from-file (#126, OpenProject): instance-логгер для keybpm-кеша.
    // Семантически похоже на infra.cache.hrpool (Pass 128, HealthReportBatchPool.kt:132).
    private val keyBpmLog = LoggerFactory.getLogger("infra.cache.keybpm")

    @Suppress("unused")
    val subtitleFileName: String get() = "$fileName.kdenlive.srt"
    val audioSongFileName: String get() = "$fileName.flac"
//        if (fields.contains(SongField.FORMAT)) {
//            "${fileName}.${fields[SongField.FORMAT]}"
//        } else {
//            if (fields.contains(SongField.AUDIOSONG)) {
//                fields[SongField.AUDIOSONG] ?: ""
//            } else {
//                "${fileName}.flac"
//            }
//        }

    val pictureNameAuthor: String get() = author
    val pictureNameAlbum: String get() = "$author - $year - $album"

    /**
     * Картинка автора песни (логотип автора).
     *
     * BR-074 (аудит #336, пакет PKG-S3-22): геттер — **чистое чтение**.
     *
     * Раньше это был read-путь, который ПИСАЛ: при отсутствии записи в `tbl_pictures` он
     * читал локальный файл, создавал запись `Pictures` (INSERT + заливка в MinIO) и выставлял
     * флаг готовности плеера — по факту наличия ЛОКАЛЬНОГО файла, без проверки, что объект
     * доступен в хранилище. Итог: обычный `GET` менял БД и хранилище и мог завысить
     * готовность песни в публичном плеере.
     *
     * Создание картинки — явная операция [ensurePictureAuthor] (write-путь: импорт, загрузка
     * обложки, health-repair). Флаг готовности выставляется только после проверки, что
     * объект РЕАЛЬНО лежит в хранилище.
     */
    @get:JsonIgnore
    val pictureAuthor: Pictures? get() =
        Pictures.getPictureByName(
            name = pictureNameAuthor,
            database = database,
            storageService = storageService,
            storageApiClient = storageApiClient,
        )

    /**
     * Обложка альбома песни. BR-074 — чистое чтение, см. [pictureAuthor].
     */
    @get:JsonIgnore
    val pictureAlbum: Pictures? get() =
        Pictures.getPictureByName(
            name = pictureNameAlbum,
            database = database,
            storageService = storageService,
            storageApiClient = storageApiClient,
        )

    /**
     * Явное создание картинки автора из локального файла (BR-074) — write-путь.
     *
     * @return запись `Pictures` (существующая или созданная), `null` — если файла нет
     */
    fun ensurePictureAuthor(): Pictures? =
        ensurePicture(name = pictureNameAuthor, pathToFile = pathToFileLogoAuthor, width = 1000, height = 400)

    /**
     * Явное создание обложки альбома из локального файла (BR-074) — write-путь.
     *
     * @return запись `Pictures` (существующая или созданная), `null` — если файла нет
     */
    fun ensurePictureAlbum(): Pictures? =
        ensurePicture(name = pictureNameAlbum, pathToFile = pathToFileLogoAlbum, width = 400, height = 400)

    /**
     * Общая часть [ensurePictureAuthor]/[ensurePictureAlbum] (BR-074).
     *
     * Порядок: сначала существующая запись, иначе — создание из локального файла
     * (INSERT + заливка в хранилище). Флаг готовности выставляется ТОЛЬКО после проверки
     * наличия объекта в хранилище (`storageService.fileExists`).
     *
     * `ImageIO.read` может вернуть `null` (файл не является изображением) — раньше это давало
     * NPE в геттере; теперь — `WARN` и `null`.
     */
    private fun ensurePicture(
        name: String,
        pathToFile: String,
        width: Int,
        height: Int,
    ): Pictures? {
        val existing =
            Pictures.getPictureByName(
                name = name,
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        if (existing != null) {
            markPictureReadyIfStored(existing)
            return existing
        }
        if (pathToFile.isBlank()) return null
        val file = File(pathToFile)
        if (!file.exists()) {
            persistenceLog.warn("song.picture.file_missing: songId={} '{}' — картинка не создана", id, pathToFile)
            return null
        }
        val pictureBites =
            try {
                file.inputStream().readAllBytes()
            } catch (e: Exception) {
                persistenceLog.warn("song.picture.read_failed: songId={} '{}': {}", id, pathToFile, e.toString())
                return null
            }
        val bi = ImageIO.read(ByteArrayInputStream(pictureBites))
        if (bi == null) {
            persistenceLog.warn("song.picture.not_an_image: songId={} '{}' — картинка не создана", id, pathToFile)
            return null
        }
        val resizedBi = if (bi.width == width && bi.height == height) bi else resizeBufferedImage(bi, newW = width, newH = height)
        val iosFull = ByteArrayOutputStream()
        ImageIO.write(resizedBi, "png", iosFull)
        val full = Base64.getEncoder().encodeToString(iosFull.toByteArray())
        val pict = Pictures(database)
        pict.name = name
        pict.full = full
        val created =
            Pictures.createNewPicture(pict, database, storageService = storageService, storageApiClient = storageApiClient)
        if (created != null) markPictureReadyIfStored(created)
        return created
    }

    /**
     * Персистентный флаг готовности картинки (см. deploy/karaoke-db/26_player_readiness_flags.sql).
     *
     * BR-074: флаг выставляется только после того, как объект ПРОВЕРЕН в хранилище. Раньше
     * он ставился по факту наличия локального файла (или записи в БД) — публичный плеер
     * считал песню готовой при недоступной картинке.
     */
    private fun markPictureReadyIfStored(pic: Pictures) {
        val stored =
            try {
                storageService.fileExists(pic.storageBucketName, pic.storageFileName)
            } catch (e: Exception) {
                persistenceLog.warn("song.picture.ready_check_failed: songId={} '{}': {}", id, pic.name, e.toString())
                false
            }
        if (!stored) {
            persistenceLog.warn("song.picture.not_stored: songId={} '{}' — флаг готовности НЕ выставлен", id, pic.name)
            return
        }
        if (pic.name == pictureNameAuthor) {
            if (!pictureAuthorReady) pictureAuthorReady = true
        } else if (pic.name == pictureNameAlbum) {
            if (!pictureAlbumReady) pictureAlbumReady = true
        }
    }

    @get:JsonIgnore
    val audioMusicFileName: String get() =
        if (fields.contains(SongField.AUDIOMUSIC)) {
            fields[SongField.AUDIOMUSIC] ?: ""
        } else {
            val tmp = getFileNameByMasks(rootFolder, fileName, listOf("-accompaniment", " [music]"), ".flac")
            if (tmp == "") {
                DEMUCS_MODEL_NAME + "/" +
                    getFileNameByMasks("$rootFolder/$DEMUCS_MODEL_NAME", fileName, listOf("-accompaniment", " [music]"), ".flac")
            } else {
                tmp
            }
        }

    @get:JsonIgnore
    val audioVocalFileName: String get() =
        if (fields.contains(SongField.AUDIOVOCALS)) {
            fields[SongField.AUDIOVOCALS] ?: ""
        } else {
            val tmp = getFileNameByMasks(rootFolder, fileName, listOf("-vocals", " [vocals]"), ".flac")
            if (tmp == "") {
                DEMUCS_MODEL_NAME + "/" +
                    getFileNameByMasks("$rootFolder/$DEMUCS_MODEL_NAME", fileName, listOf("-vocals", " [vocals]"), ".flac")
            } else {
                tmp
            }
        }

    @get:JsonIgnore
    val audioBassFileName: String get() =
        if (fields.contains(SongField.AUDIOBASS)) {
            fields[SongField.AUDIOBASS] ?: ""
        } else {
            val tmp = getFileNameByMasks(rootFolder, fileName, listOf("-bass", " [bass]"), ".flac")
            if (tmp == "") {
                DEMUCS_MODEL_NAME + "/" +
                    getFileNameByMasks(
                        "$rootFolder/$DEMUCS_MODEL_NAME",
                        fileName,
                        listOf("-bass", " [bass]"),
                        ".flac",
                    )
            } else {
                tmp
            }
        }

    @get:JsonIgnore
    val audioDrumsFileName: String get() =
        if (fields.contains(SongField.AUDIODRUMS)) {
            fields[SongField.AUDIODRUMS] ?: ""
        } else {
            val tmp = getFileNameByMasks(rootFolder, fileName, listOf("-drums", " [drums]"), ".flac")
            if (tmp == "") {
                DEMUCS_MODEL_NAME + "/" +
                    getFileNameByMasks(
                        "$rootFolder/$DEMUCS_MODEL_NAME",
                        fileName,
                        listOf("-drums", " [drums]"),
                        ".flac",
                    )
            } else {
                tmp
            }
        }

    var rootId: Long
        get() {
            val txt = fields[SongField.ROOT_ID] ?: "0"
            return txt.toLong()
        }
        set(value) {
            fields[SongField.ROOT_ID] = value.toString()
        }

    var audioParentId: Long
        get() = (fields[SongField.AUDIO_PARENT_ID] ?: "0").toLongOrNull() ?: 0L
        set(value) {
            fields[SongField.AUDIO_PARENT_ID] = value.toString()
        }

    /**
     * Ссылка на альбом (`tbl_albums.id`) — `null`, если песня не привязана к альбому (сингл).
     * Настоящий FK (`ON DELETE SET NULL`), в отличие от свободнотекстовых [author]/[album]/[year].
     *
     * @see specs/011-album-song-rename/data-model.md
     */
    var albumId: Long?
        get() = fields[SongField.ALBUM_ID]?.toLongOrNull()
        set(value) {
            fields[SongField.ALBUM_ID] = value?.toString() ?: ""
        }

    var audioSimilarityPercent: Int
        get() = (fields[SongField.AUDIO_SIMILARITY_PERCENT] ?: "0").toIntOrNull() ?: 0
        set(value) {
            fields[SongField.AUDIO_SIMILARITY_PERCENT] = value.toString()
        }

    var audioDeltaMs: Long
        get() = (fields[SongField.AUDIO_DELTA_MS] ?: "0").toLongOrNull() ?: 0L
        set(value) {
            fields[SongField.AUDIO_DELTA_MS] = value.toString()
        }

    @get:JsonIgnore
    var audioCompareHistory: String
        get() = fields[SongField.AUDIO_COMPARE_HISTORY]?.ifBlank { "[]" } ?: "[]"
        set(value) {
            fields[SongField.AUDIO_COMPARE_HISTORY] = value
        }

    @get:JsonIgnore
    val audioCompareHistoryList: List<AudioCompareHistoryEntry> get() =
        try {
            Json.decodeFromString(ListSerializer(AudioCompareHistoryEntry.serializer()), audioCompareHistory)
        } catch (_: Exception) {
            emptyList()
        }

    var free: Boolean
        get() {
            val txt = fields[SongField.FREE] ?: false.toString()
            return txt == true.toString()
        }
        set(value) {
            fields[SongField.FREE] = value.toString()
        }

    /**
     * Флаг «не снимать с эфира» (см. specs/369-free-after-onair-flag/spec.md,
     * OpenProject #81).
     *
     * Семантика: после наступления [dateTimePublish] песня остаётся публично
     * доступной (ON_AIR / AccessMode.open) даже после истечения стандартного
     * окна бесплатного доступа (1 календарный месяц).
     *
     * Не путать с:
     * - [free] — «всегда бесплатно, независимо от эфира»;
     * - `isExclusive` — «premium-only по бизнес-решению»;
     * - [dateTimePublish] — «момент выхода в эфир».
     *
     * Флаги [free] и `freeAfterOnAir` независимы и хранятся в БД раздельно
     * (см. clarification 2026-09-11). Приоритет в логике доступа: сначала
     * `idStatus < 6` → IN_WORK, затем `free=true` → ON_AIR, затем
     * `freeAfterOnAir=true && onAir` → ON_AIR, затем стандартное окно.
     */
    var freeAfterOnAir: Boolean
        get() {
            val txt = fields[SongField.FREE_AFTER_ON_AIR] ?: false.toString()
            return txt == true.toString()
        }
        set(value) {
            fields[SongField.FREE_AFTER_ON_AIR] = value.toString()
        }

    // Персистентная готовность файлов песни к онлайн-плееру (см. SongField.PLAYER_READINESS_FLAGS)
    // — проставляется точечно при успешной заливке в хранилище, сверяется HealthReport'ом. Хранится
    // одним JSON-полем (формат {"stemAccompanimentReady":true,...}), а не отдельной колонкой на флаг,
    // чтобы новый флаг добавлялся без новой миграции/колонки/правки recordhash-триггера — см.
    // deploy/karaoke-db/26_player_readiness_flags.sql.
    @get:JsonIgnore
    var playerReadinessFlags: String
        get() = fields[SongField.PLAYER_READINESS_FLAGS]?.ifBlank { "{}" } ?: "{}"
        set(value) {
            fields[SongField.PLAYER_READINESS_FLAGS] = value
            // BR-084: кэш разбора инвалидируется сменой значения поля.
            readinessFlagsCache = null
        }

    /**
     * BR-084 (аудит #336, пакет PKG-S3-22): кэш разбора `player_readiness_flags`.
     *
     * Раньше JSON парсился заново на КАЖДОЕ чтение КАЖДОГО из ~20 флагов (а `isContentReady`
     * дёргает четыре из них) — на 18k песен это десятки тысяч лишних разборов без изменения
     * результата. Теперь разобранный объект кэшируется и инвалидируется сменой значения поля
     * (ключ кэша — сама строка JSON, поэтому «забыть» инвалидировать невозможно).
     *
     * @property raw строка JSON, из которой построен кэш
     * @property json разобранный JSON-объект
     * @property booleans boolean-флаги из JSON (string-ключи в отдельную карту не попадают)
     */
    private data class ReadinessFlagsCache(
        val raw: String,
        val json: kotlinx.serialization.json.JsonObject,
        val booleans: Map<String, Boolean>,
    )

    @Volatile
    private var readinessFlagsCache: ReadinessFlagsCache? = null

    /**
     * Разбор JSON-флага готовности с кэшем (BR-084).
     *
     * Парсим как JsonObject (а не Map<String, Boolean>) — это позволяет сосуществовать
     * boolean-флагам (stemAccompanimentReady) и string-флагам (telegramAutoPublishState)
     * в одном JSON-объекте без потери string-ключей (это был критический баг 02.08.2026:
     * setReadinessFlag через MapSerializer(String, Boolean) при encodeToString ОТБРАСЫВАЛ
     * string-значения и сохранял только текущий boolean).
     */
    private fun readinessFlagsCacheOf(raw: String): ReadinessFlagsCache {
        readinessFlagsCache?.let { if (it.raw == raw) return it }
        val json =
            try {
                Json.decodeFromString(
                    kotlinx.serialization.json.JsonObject
                        .serializer(),
                    raw,
                )
            } catch (_: Exception) {
                kotlinx.serialization.json.JsonObject(emptyMap())
            }
        val booleans =
            json.entries
                .mapNotNull { (k, v) ->
                    // JsonPrimitive.booleanOrNull появился в kotlinx-serialization-json 1.5+;
                    // для совместимости (на старых версиях booleanContent) используем .content.
                    val prim = v as? kotlinx.serialization.json.JsonPrimitive ?: return@mapNotNull null
                    when (prim.content) {
                        "true" -> k to true
                        "false" -> k to false
                        else -> null
                    }
                }.toMap()
        val cache = ReadinessFlagsCache(raw = raw, json = json, booleans = booleans)
        readinessFlagsCache = cache
        return cache
    }

    @get:JsonIgnore
    val playerReadinessFlagsMap: Map<String, Boolean> get() = readinessFlagsCacheOf(playerReadinessFlags).booleans

    private fun readinessFlag(key: String): Boolean = playerReadinessFlagsMap[key] == true

    /**
     * BR-075 (аудит #336, пакет PKG-S3-22): запись ОДНОГО флага в `player_readiness_flags`.
     *
     * Раньше это был read-modify-write всего JSON: объект читал поле из своей памяти, добавлял
     * ключ и писал **весь** JSON обратно. Два потока с разными объектами `Song` (заливка стемов
     * ставит `stemVocalReady`, планировщик автопубликации пишет `telegramAutoPublishState`)
     * вычисляли каждый свой полный JSON из старого состояния — последний UPDATE затирал ключи
     * другого (терялся флаг готовности либо состояние автопубликации).
     *
     * Теперь запись — **compare-and-swap по содержимому колонки**:
     * `UPDATE tbl_songs SET player_readiness_flags = ? WHERE id = ? AND player_readiness_flags = ?`
     * (значение-ожидание читается из БД непосредственно перед записью). Если строку изменил
     * кто-то ещё — CAS не срабатывает, читаем значение заново и повторяем (ограниченное число
     * попыток). Ключи разных потоков при этом не теряются.
     *
     * Дифф-обновление (`saveToDb`) поле `player_readiness_flags` НЕ пишет — иначе он опять
     * записал бы весь устаревший JSON (см. [getDiff]).
     */
    private fun setReadinessFlag(
        key: String,
        value: Boolean,
    ) = setReadinessFlagValue(key, kotlinx.serialization.json.JsonPrimitive(value))

    // Фаза 2 (specs/113-telegram-demo-publish): string-ключи состояния автопубликации демо в тот же
    // JSON-блоб player_readiness_flags. В отличие от boolean readiness-флагов выше, эти ключи хранят
    // строковые значения (state-code, ISO-8601 timestamp, текст ошибки) — поэтому парсятся через
    // JsonObject, а не Map<String, Boolean>. Существующие boolean-флаги не затрагиваются: kx-сериализация
    // JsonObject прозрачно сосуществует с boolean-значениями в том же объекте (см. specs/101-song-news-flag
    // — тот же паттерн «новый ключ в существующем JSON без миграции/колонки»).
    private fun readinessStringFlag(key: String): String {
        val obj = readinessFlagsCacheOf(playerReadinessFlags).json
        return obj[key]?.let { el ->
            if (el is kotlinx.serialization.json.JsonPrimitive) el.content else ""
        } ?: ""
    }

    private fun setReadinessStringFlag(
        key: String,
        value: String,
    ) = setReadinessFlagValue(key, kotlinx.serialization.json.JsonPrimitive(value))

    /**
     * Общая точка записи флага готовности: локальное обновление + CAS-запись в БД (BR-075).
     */
    private fun setReadinessFlagValue(
        key: String,
        value: kotlinx.serialization.json.JsonPrimitive,
    ) {
        // Локально — сразу (объект должен отражать намерение вызывающего).
        playerReadinessFlags = mergeReadinessFlag(playerReadinessFlags, key, value)
        if (id <= 0L || readonly) return
        if (!writeReadinessFlagToDb(key, value)) {
            persistenceLog.warn(
                "song.readiness_flag.write_failed: songId={} key={} — флаг записан только в память объекта",
                id,
                key,
            )
        }
    }

    /**
     * Слияние одного ключа в JSON-строку флагов (BR-075) — чистая функция.
     *
     * @param raw исходный JSON (может быть пустым/битым — тогда берётся пустой объект)
     * @param key ключ флага
     * @param value значение флага (boolean или string)
     * @return новый JSON-объект (формат `{"key":value}` — компактный, как в БД)
     */
    internal fun mergeReadinessFlag(
        raw: String,
        key: String,
        value: kotlinx.serialization.json.JsonPrimitive,
    ): String {
        val obj =
            try {
                Json
                    .decodeFromString(
                        kotlinx.serialization.json.JsonObject
                            .serializer(),
                        raw.ifBlank { "{}" },
                    ).toMutableMap()
            } catch (_: Exception) {
                mutableMapOf()
            }
        obj[key] = value
        return Json.encodeToString(kotlinx.serialization.json.JsonObject(obj))
    }

    /**
     * CAS-запись одного флага в БД (BR-075): читаем текущее значение колонки, сливаем ключ и
     * пишем только если колонка не менялась с момента чтения.
     *
     * @return `true`, если флаг записан в БД
     */
    private fun writeReadinessFlagToDb(
        key: String,
        value: kotlinx.serialization.json.JsonPrimitive,
    ): Boolean {
        val connection = database.getConnection() ?: return false
        repeat(READINESS_FLAG_CAS_ATTEMPTS) { attempt ->
            val current =
                try {
                    connection
                        .prepareStatement("SELECT COALESCE(player_readiness_flags, '{}') FROM tbl_songs WHERE id = ?")
                        .use { ps ->
                            ps.setLong(1, id)
                            ps.executeQuery().use { rs ->
                                if (rs.next()) rs.getString(1)?.ifBlank { "{}" } ?: "{}" else null
                            }
                        }
                } catch (e: Exception) {
                    persistenceLog.warn("song.readiness_flag.read_failed: songId={} key={}: {}", id, key, e.toString())
                    return false
                }
            if (current == null) {
                // Строки нет — записать флаг некуда (песня удалена или ещё не создана).
                persistenceLog.warn("song.readiness_flag.row_missing: songId={} key={} — флаг не записан", id, key)
                return false
            }
            val merged = mergeReadinessFlag(current, key, value)
            if (merged == current) {
                // В БД уже это значение — UPDATE не нужен (меньше блокировок строки).
                playerReadinessFlags = merged
                return true
            }
            val updated =
                try {
                    connection
                        .prepareStatement(
                            "UPDATE tbl_songs SET player_readiness_flags = ? " +
                                "WHERE id = ? AND COALESCE(player_readiness_flags, '{}') = ?",
                        ).use { ps ->
                            ps.setString(1, merged)
                            ps.setLong(2, id)
                            ps.setString(3, current)
                            ps.executeUpdate()
                        }
                } catch (e: Exception) {
                    persistenceLog.warn("song.readiness_flag.write_failed: songId={} key={}: {}", id, key, e.toString())
                    return false
                }
            if (updated == 1) {
                playerReadinessFlags = merged
                return true
            }
            // Колонку изменил кто-то ещё — читаем заново и повторяем (ограниченное число попыток).
            persistenceLog.warn(
                "song.readiness_flag.cas_retry: songId={} key={} attempt={} — колонка изменена параллельно",
                id,
                key,
                attempt + 1,
            )
        }
        persistenceLog.warn(
            "song.readiness_flag.cas_failed: songId={} key={} — флаг НЕ записан (параллельные изменения)",
            id,
            key,
        )
        return false
    }

    // Текущее состояние автопубликации демо в Telegram (один из TelegramAutoPublishState.code или ""
    // если ещё не устанавливался). Хранится в player_readiness_flags, не отдельной колонкой.
    var telegramAutoPublishState: String
        get() = readinessStringFlag("telegramAutoPublishState")
        set(value) = setReadinessStringFlag("telegramAutoPublishState", value)

    // ISO-8601 timestamp последней попытки публикации (для отладки в UI). Пусто = попыток не было.
    var telegramAutoPublishLastAttemptAt: String
        get() = readinessStringFlag("telegramAutoPublishLastAttemptAt")
        set(value) = setReadinessStringFlag("telegramAutoPublishLastAttemptAt", value)

    // Текст последней ошибки публикации (для отладки в UI). Пусто = ошибок не было или успех.
    var telegramAutoPublishLastError: String
        get() = readinessStringFlag("telegramAutoPublishLastError")
        set(value) = setReadinessStringFlag("telegramAutoPublishLastError", value)

    // specs/121-vk-news-auto-publish: состояние автопубликации в группу ВКонтакте (один из
    // VkAutoPublishState.code или "" если ещё не устанавливался). Хранится в player_readiness_flags,
    // не отдельной колонкой (паттерн specs/101-song-news-flag). Для типичного случая состояние
    // выводится из Song.idVk через effectiveVkAutoPublishState; это поле — только для промежуточных
    // состояний (RENDERING, PUBLISHING, SEND_FAILED).
    var vkAutoPublishState: String
        get() = readinessStringFlag("vkAutoPublishState")
        set(value) = setReadinessStringFlag("vkAutoPublishState", value)

    // ISO-8601 timestamp последней попытки публикации в ВК (для отладки в UI).
    var vkAutoPublishLastAttemptAt: String
        get() = readinessStringFlag("vkAutoPublishLastAttemptAt")
        set(value) = setReadinessStringFlag("vkAutoPublishLastAttemptAt", value)

    // Текст последней ошибки публикации в ВК (для отладки в UI).
    var vkAutoPublishLastError: String
        get() = readinessStringFlag("vkAutoPublishLastError")
        set(value) = setReadinessStringFlag("vkAutoPublishLastError", value)

    var stemAccompanimentReady: Boolean
        get() = readinessFlag("stemAccompanimentReady")
        set(value) = setReadinessFlag("stemAccompanimentReady", value)

    var stemVocalReady: Boolean
        get() = readinessFlag("stemVocalReady")
        set(value) = setReadinessFlag("stemVocalReady", value)

    var pictureAlbumReady: Boolean
        get() = readinessFlag("pictureAlbumReady")
        set(value) = setReadinessFlag("pictureAlbumReady", value)

    var pictureAuthorReady: Boolean
        get() = readinessFlag("pictureAuthorReady")
        set(value) = setReadinessFlag("pictureAuthorReady", value)

    // Одноразовый флаг «песня появилась в коллекции» (specs/101-song-news-flag) — хранится тем же
    // ключом-в-JSON паттерном, что и флаги готовности выше, НЕ новой колонкой: избегает правки
    // md5-формулы recordhash-триггера/миграции схемы (см. deploy/karaoke-db/26_player_readiness_flags.sql,
    // research.md фичи). Устанавливается в true в saveToDb(), когда впервые выполняется условие полной
    // готовности контента (см. isContentReady); никогда не сбрасывается обратно в false. Сервер
    // детектирует переход false→true при применении синхронизации и создаёт по этому событию новость
    // (см. MainController.doChangeRecords) — это НЕ то же самое, что готовность к онлайн-плееру.
    var newsAvailableAnnounced: Boolean
        get() = readinessFlag("newsAvailableAnnounced")
        set(value) = setReadinessFlag("newsAvailableAnnounced", value)

    // Флаг «нужно сделать автоматическую премиум-публикацию в Telegram+VK» (specs/122-premium-auto-publish).
    // Выставляется в true в markNewsAvailableIfReady() при первом переходе newsAvailableAnnounced false→true,
    // обрабатывается PremiumAutoPublishScheduler каждые 30 сек. После успешной отправки в ОБА канала
    // (TG+VK), либо после исчерпания лимита попыток, сбрасывается в false. Никогда не выставляется
    // обратно в true после первого сброса — повторных событий «доступна» для одной песни быть не может
    // (newsAvailableAnnounced монотонно растёт).
    var newsPremiumPublishPending: Boolean
        get() = readinessFlag("newsPremiumPublishPending")
        set(value) = setReadinessFlag("newsPremiumPublishPending", value)

    // Премиум-публикация в Telegram успешно выполнена (для избежания дублей между тиками scheduler'a
    // и ручными вызовами /api/telegram/publishPremium). Устанавливается после PUBLISHED, не сбрасывается.
    var newsPremiumTelegramSent: Boolean
        get() = readinessFlag("newsPremiumTelegramSent")
        set(value) = setReadinessFlag("newsPremiumTelegramSent", value)

    // Премиум-публикация в VK успешно выполнена. Устанавливается после PUBLISHED, не сбрасывается.
    var newsPremiumVkSent: Boolean
        get() = readinessFlag("newsPremiumVkSent")
        set(value) = setReadinessFlag("newsPremiumVkSent", value)

    // DEPRECATED (specs/122-premium-auto-publish, FR-010 fix): общий счётчик попыток на оба
    // канала — независимый сбой одного канала (напр. ВК временно недоступен) мог преждевременно
    // исчерпать общий лимит и пометить FAILED канал (напр. Telegram), который сам по себе ещё не
    // исчерпал разумное число попыток. Больше НЕ инкрементируется новым кодом
    // (PremiumAutoPublishScheduler.handleFailure использует premiumAttemptCountTelegram/
    // premiumAttemptCountVk ниже) — поле оставлено нетронутым для чтения старых
    // записей/логов, не удаляется.
    var premiumAttemptCount: Int
        get() = readinessStringFlag("premiumAttemptCount").toIntOrNull() ?: 0
        set(value) = setReadinessStringFlag("premiumAttemptCount", value.toString())

    // Раздельные счётчики попыток премиум-публикации по каналам (specs/122-premium-auto-publish,
    // FR-010) — заменяют общий premiumAttemptCount выше. Независимый сбой одного канала не
    // блокирует и не ускоряет исчерпание лимита другого. Хранятся как String (тот же паттерн,
    // что premiumAttemptCount), парсятся через toIntOrNull с дефолтом 0.
    var premiumAttemptCountTelegram: Int
        get() = readinessStringFlag("premiumAttemptCountTelegram").toIntOrNull() ?: 0
        set(value) = setReadinessStringFlag("premiumAttemptCountTelegram", value.toString())

    var premiumAttemptCountVk: Int
        get() = readinessStringFlag("premiumAttemptCountVk").toIntOrNull() ?: 0
        set(value) = setReadinessStringFlag("premiumAttemptCountVk", value.toString())

    // Состояние премиум-публикации (для UI): "" если ещё не начинали, "RUNNING" если в процессе
    // (хотя бы один канал ещё не завершён), "COMPLETE" если оба канала опубликованы, "FAILED"
    // если исчерпаны попытки без успеха в обоих каналах.
    var premiumAutoPublishState: String
        get() = readinessStringFlag("premiumAutoPublishState")
        set(value) = setReadinessStringFlag("premiumAutoPublishState", value)

    // Текст последней ошибки премиум-публикации (для UI / отладки).
    var premiumAutoPublishLastError: String
        get() = readinessStringFlag("premiumAutoPublishLastError")
        set(value) = setReadinessStringFlag("premiumAutoPublishLastError", value)

    // Готовность КОНТЕНТА песни (без учёта даты эфира/премиума) — статус жизненного цикла (см.
    // specs/022-song-status-lifecycle) + персистентные флаги готовности стемов/обложек + непустые
    // маркеры. Единственный источник истины для этого условия — используется и
    // PublicPlayerController.stemsReady() (караоке-плеер, с доп. онлайн/премиум-логикой), и
    // isPubliclyWatchable ниже (specs/089-auto-news-song-release), чтобы не заводить третью
    // независимую копию одного и того же условия (см. StatBySong.CONTENT_READY_FILTER — это
    // отдельная, оправданная raw-SQL реализация того же условия ради производительности
    // агрегатных COUNT-запросов; при изменении правил готовности проверять оба места).
    val isContentReady: Boolean get() = (
        idStatus >= 6 &&
            stemAccompanimentReady &&
            stemVocalReady &&
            pictureAlbumReady &&
            pictureAuthorReady &&
            sourceMarkersList.isNotEmpty()
    )

    // Песня публично доступна ЛЮБОМУ пользователю сайта прямо сейчас — контент готов И наступила
    // дата эфира. В отличие от PublicPlayerController.canWatch, НЕ включает premium/подписочный обход
    // даты эфира (ранний доступ премиум-пользователей — это отдельная, более узкая ситуация, не
    // «песня стала публично доступна всем», см. specs/089-auto-news-song-release/spec.md FR-009).
    val isPubliclyWatchable: Boolean get() = isContentReady && onAir

    val idBoosty: String get() = fields[SongField.ID_BOOSTY]?.nullIfEmpty() ?: ""
    val versionBoosty: Int get() = (fields[SongField.VERSION_BOOSTY]?.nullIfEmpty() ?: "0").toInt()
    val idBoostyFiles: String get() = fields[SongField.ID_BOOSTY_FILES]?.nullIfEmpty() ?: ""
    val versionBoostyFiles: Int get() = (fields[SongField.VERSION_BOOSTY_FILES]?.nullIfEmpty() ?: "0").toInt()
    val idVk: String get() = fields[SongField.ID_VK]?.nullIfEmpty() ?: ""
    val idDzenLyrics: String get() = fields[SongField.ID_DZEN_LYRICS]?.nullIfEmpty() ?: ""
    val idDzenKaraoke: String get() = fields[SongField.ID_DZEN_KARAOKE]?.nullIfEmpty() ?: ""
    val idDzenChords: String get() = fields[SongField.ID_DZEN_CHORDS]?.nullIfEmpty() ?: ""
    val idDzenMelody: String get() = fields[SongField.ID_DZEN_MELODY]?.nullIfEmpty() ?: ""
    val versionDzenLyrics: Int get() = (fields[SongField.VERSION_DZEN_LYRICS]?.nullIfEmpty() ?: "0").toInt()
    val versionDzenKaraoke: Int get() = (fields[SongField.VERSION_DZEN_KARAOKE]?.nullIfEmpty() ?: "0").toInt()
    val versionDzenChords: Int get() = (fields[SongField.VERSION_DZEN_CHORDS]?.nullIfEmpty() ?: "0").toInt()
    val versionDzenMelody: Int get() = (fields[SongField.VERSION_DZEN_MELODY]?.nullIfEmpty() ?: "0").toInt()

    val idVkLyrics: String get() = fields[SongField.ID_VK_LYRICS]?.nullIfEmpty() ?: ""
    val idVkLyricsOID: String get() = if (idVkLyrics != "" && idVkLyrics.contains("_")) idVkLyrics.split("_")[0] else ""
    val idVkLyricsID: String get() = if (idVkLyrics != "" && idVkLyrics.contains("_")) idVkLyrics.split("_")[1] else ""
    val idVkKaraoke: String get() = fields[SongField.ID_VK_KARAOKE]?.nullIfEmpty() ?: ""
    val idVkKaraokeOID: String get() = if (idVkKaraoke != "" && idVkKaraoke.contains("_")) idVkKaraoke.split("_")[0] else ""
    val idVkKaraokeID: String get() = if (idVkKaraoke != "" && idVkKaraoke.contains("_")) idVkKaraoke.split("_")[1] else ""
    val idVkChords: String get() = fields[SongField.ID_VK_CHORDS]?.nullIfEmpty() ?: ""
    val idVkMelody: String get() = fields[SongField.ID_VK_MELODY]?.nullIfEmpty() ?: ""
    val idVkChordsOID: String get() = if (idVkChords != "" && idVkChords.contains("_")) idVkChords.split("_")[0] else ""
    val idVkMelodyOID: String get() = if (idVkMelody != "" && idVkMelody.contains("_")) idVkMelody.split("_")[0] else ""
    val idVkChordsID: String get() = if (idVkChords != "" && idVkChords.contains("_")) idVkChords.split("_")[1] else ""
    val idVkMelodyID: String get() = if (idVkMelody != "" && idVkMelody.contains("_")) idVkMelody.split("_")[1] else ""

    val versionVkLyrics: Int get() = (fields[SongField.VERSION_VK_LYRICS]?.nullIfEmpty() ?: "0").toInt()
    val versionVkKaraoke: Int get() = (fields[SongField.VERSION_VK_KARAOKE]?.nullIfEmpty() ?: "0").toInt()
    val versionVkChords: Int get() = (fields[SongField.VERSION_VK_CHORDS]?.nullIfEmpty() ?: "0").toInt()
    val versionVkMelody: Int get() = (fields[SongField.VERSION_VK_MELODY]?.nullIfEmpty() ?: "0").toInt()

    val idTelegramLyrics: String get() = fields[SongField.ID_TELEGRAM_LYRICS]?.nullIfEmpty() ?: ""
    val idTelegramKaraoke: String get() = fields[SongField.ID_TELEGRAM_KARAOKE]?.nullIfEmpty() ?: ""
    val idTelegramChords: String get() = fields[SongField.ID_TELEGRAM_CHORDS]?.nullIfEmpty() ?: ""
    val idTelegramMelody: String get() = fields[SongField.ID_TELEGRAM_MELODY]?.nullIfEmpty() ?: ""

    val versionTelegramLyrics: Int get() = (fields[SongField.VERSION_TELEGRAM_LYRICS]?.nullIfEmpty() ?: "0").toInt()
    val versionTelegramKaraoke: Int get() = (fields[SongField.VERSION_TELEGRAM_KARAOKE]?.nullIfEmpty() ?: "0").toInt()
    val versionTelegramChords: Int get() = (fields[SongField.VERSION_TELEGRAM_CHORDS]?.nullIfEmpty() ?: "0").toInt()
    val versionTelegramMelody: Int get() = (fields[SongField.VERSION_TELEGRAM_MELODY]?.nullIfEmpty() ?: "0").toInt()

    // Сопоставление версии песни с полем-идентификатором Telegram-поста (используется автоматизацией
    // отлова ссылки - см. TelegramUpdatesConsumer): SongVersion.TABS исторически хранится в поле "Melody".
    fun telegramIdSettingField(songVersion: SongVersion): SongField =
        when (songVersion) {
            SongVersion.LYRICS -> SongField.ID_TELEGRAM_LYRICS
            SongVersion.KARAOKE -> SongField.ID_TELEGRAM_KARAOKE
            SongVersion.CHORDS -> SongField.ID_TELEGRAM_CHORDS
            SongVersion.TABS -> SongField.ID_TELEGRAM_MELODY
        }

    fun idTelegramFor(songVersion: SongVersion): String =
        when (songVersion) {
            SongVersion.LYRICS -> idTelegramLyrics
            SongVersion.KARAOKE -> idTelegramKaraoke
            SongVersion.CHORDS -> idTelegramChords
            SongVersion.TABS -> idTelegramMelody
        }

    val idPlLyrics: String get() = fields[SongField.ID_PL_LYRICS]?.nullIfEmpty() ?: ""
    val idPlKaraoke: String get() = fields[SongField.ID_PL_KARAOKE]?.nullIfEmpty() ?: ""
    val idPlChords: String get() = fields[SongField.ID_PL_CHORDS]?.nullIfEmpty() ?: ""
    val idPlMelody: String get() = fields[SongField.ID_PL_MELODY]?.nullIfEmpty() ?: ""

    val versionPlLyrics: Int get() = (fields[SongField.VERSION_PL_LYRICS]?.nullIfEmpty() ?: "0").toInt()
    val versionPlKaraoke: Int get() = (fields[SongField.VERSION_PL_KARAOKE]?.nullIfEmpty() ?: "0").toInt()
    val versionPlChords: Int get() = (fields[SongField.VERSION_PL_CHORDS]?.nullIfEmpty() ?: "0").toInt()
    val versionPlMelody: Int get() = (fields[SongField.VERSION_PL_MELODY]?.nullIfEmpty() ?: "0").toInt()

    val idMaxLyrics: String get() = fields[SongField.ID_MAX_LYRICS]?.nullIfEmpty() ?: ""
    val idMaxKaraoke: String get() = fields[SongField.ID_MAX_KARAOKE]?.nullIfEmpty() ?: ""
    val idMaxChords: String get() = fields[SongField.ID_MAX_CHORDS]?.nullIfEmpty() ?: ""
    val idMaxMelody: String get() = fields[SongField.ID_MAX_MELODY]?.nullIfEmpty() ?: ""

    val versionMaxLyrics: Int get() = (fields[SongField.VERSION_MAX_LYRICS]?.nullIfEmpty() ?: "0").toInt()
    val versionMaxKaraoke: Int get() = (fields[SongField.VERSION_MAX_KARAOKE]?.nullIfEmpty() ?: "0").toInt()
    val versionMaxChords: Int get() = (fields[SongField.VERSION_MAX_CHORDS]?.nullIfEmpty() ?: "0").toInt()
    val versionMaxMelody: Int get() = (fields[SongField.VERSION_MAX_MELODY]?.nullIfEmpty() ?: "0").toInt()

    // Публикация DEMO-версии (RenderVersion.DEMO) — независимо от SongVersion, см. karaoke-app CLAUDE.md/архитектурные заметки.
    val idDzenDemo: String get() = fields[SongField.ID_DZEN_DEMO]?.nullIfEmpty() ?: ""
    val versionDzenDemo: Int get() = (fields[SongField.VERSION_DZEN_DEMO]?.nullIfEmpty() ?: "0").toInt()
    val idVkDemo: String get() = fields[SongField.ID_VK_DEMO]?.nullIfEmpty() ?: ""
    val versionVkDemo: Int get() = (fields[SongField.VERSION_VK_DEMO]?.nullIfEmpty() ?: "0").toInt()
    val idTelegramDemo: String get() = fields[SongField.ID_TELEGRAM_DEMO]?.nullIfEmpty() ?: ""
    val versionTelegramDemo: Int get() = (fields[SongField.VERSION_TELEGRAM_DEMO]?.nullIfEmpty() ?: "0").toInt()
    val idMaxDemo: String get() = fields[SongField.ID_MAX_DEMO]?.nullIfEmpty() ?: ""
    val versionMaxDemo: Int get() = (fields[SongField.VERSION_MAX_DEMO]?.nullIfEmpty() ?: "0").toInt()

    // Производное состояние автопубликации демо в Telegram (Фаза 2, specs/113-telegram-demo-publish,
    // см. data-model.md «Производное правило чтения»). Единый источник истины для UI и для логики
    // scheduler'а: PUBLISHED определяется по заполненному idTelegramDemo (FR-008), а не по полю state —
    // чтобы любая попытка записи (Фаза 2 автоматически или Фаза 1 через TelegramUpdatesConsumer)
    // согласованно отражалась в UI. Прошедшая date/time отображается как SCHEDULED («опоздавшая» в UI)
    // и НЕ публикуется ботом (Q1 clarify) — админ должен переставить дату/время или нажать «Опубликовать
    // сейчас». Поле state из player_readiness_flags уважается, только если не противоречит двум
    // вышестоящим правилам (PUBLISHED/CANCELLED).
    @get:JsonIgnore
    val effectiveTelegramAutoPublishState: com.svoemesto.karaokeapp.services.TelegramAutoPublishState
        get() {
            if (idTelegramDemo.isNotEmpty()) {
                return com.svoemesto.karaokeapp.services.TelegramAutoPublishState.PUBLISHED
            }
            if (telegramAutoPublishState == "cancelled") {
                return com.svoemesto.karaokeapp.services.TelegramAutoPublishState.CANCELLED
            }
            val dt = dateTimePublish
            if (dt == null) {
                return com.svoemesto.karaokeapp.services.TelegramAutoPublishState.SCHEDULED
            }
            val nowMoscow = Calendar.getInstance(TimeZone.getTimeZone("Europe/Moscow")).time
            if (dt.before(nowMoscow)) {
                // Прошедшая дата/время — «опоздавшая» (Q1 clarify): бот НЕ публикует; UI маркирует.
                return com.svoemesto.karaokeapp.services.TelegramAutoPublishState.SCHEDULED
            }
            return com.svoemesto.karaokeapp.services.TelegramAutoPublishState
                .fromCode(telegramAutoPublishState)
                ?: com.svoemesto.karaokeapp.services.TelegramAutoPublishState.SCHEDULED
        }

    // specs/121-vk-news-auto-publish: эффективное состояние автопубликации в ВК для UI/логики.
    // PUBLISHED определяется по заполненному Song.idVk (FR-008), а не по vkAutoPublishState —
    // чтобы любая попытка записи (бот или ручная) согласованно отражалась в UI. Идемпотентность
    // общая для air и premium (один пост на песню, независимо от типа, FR-007/FR-016/FR-026).
    @get:JsonIgnore
    val effectiveVkAutoPublishState: com.svoemesto.karaokeapp.services.VkAutoPublishState
        get() {
            if (idVk.isNotEmpty()) {
                return com.svoemesto.karaokeapp.services.VkAutoPublishState.PUBLISHED
            }
            return com.svoemesto.karaokeapp.services.VkAutoPublishState
                .fromCode(vkAutoPublishState)
                ?: com.svoemesto.karaokeapp.services.VkAutoPublishState.SCHEDULED
        }

    val idSponsr: String get() = fields[SongField.ID_SPONSR]?.nullIfEmpty() ?: ""
    val versionSponsr: Int get() = (fields[SongField.VERSION_SPONSR]?.nullIfEmpty() ?: "0").toInt()
    val indexTabsVariant: Int get() = (fields[SongField.INDEX_TABS_VARIANT]?.nullIfEmpty() ?: "0").toInt()

    val rate: Int get() = (fields[SongField.RATE]?.nullIfEmpty() ?: "0").toInt()

    // Разрешение подписки на песню (монетизация). 0 (дефолт новой песни) = подписка разрешена, при
    // оформлении используется тариф по умолчанию scope=SONG; -1 = автор запретил подписку на эту
    // песню в карточке (webvue3). Переключатель, не FK на конкретный тариф.
    var idTariff: Int
        get() = (fields[SongField.ID_TARIFF]?.nullIfEmpty() ?: "0").toInt()
        set(value) {
            fields[SongField.ID_TARIFF] = value.toString()
        }

    // Тип песни: песня (вокал+музыка), инструментал (только музыка), стихи (только вокал).
    // Хранится в tbl_songs.song_type в lowercase (song/instrumental/poetry) — сравниваем через
    // SongType.dbValue. Дефолт SONG — для старых песен и новых единообразно (миграция БД задаёт
    // DEFAULT 'song' на колонке).
    var songType: SongType
        get() {
            val raw = fields[SongField.SONG_TYPE]?.nullIfEmpty() ?: SongType.SONG.dbValue
            return SongType.entries.firstOrNull { it.dbValue == raw.lowercase() } ?: SongType.SONG
        }
        set(value) {
            fields[SongField.SONG_TYPE] = value.dbValue
        }

    val linkSM: String get() = URL_PREFIX_SM.replace("{REPLACE}", id.toString())
    val linkBoosty: String get() = idBoosty.let { URL_PREFIX_BOOSTY.replace("{REPLACE}", idBoosty) }
    val linkBoostyFiles: String? get() = idBoostyFiles.let { URL_PREFIX_BOOSTY.replace("{REPLACE}", idBoostyFiles) }

    @Suppress("unused")
    val linkVk: String? get() = idVk.let { URL_PREFIX_VK.replace("{REPLACE}", idVk) }
    val linkDzenLyricsPlay: String? get() = idDzenLyrics.let { URL_PREFIX_DZEN_PLAY.replace("{REPLACE}", idDzenLyrics) }

    @Suppress("unused")
    val linkDzenLyricsEdit: String? get() = idDzenLyrics.let { URL_PREFIX_DZEN_EDIT.replace("{REPLACE}", idDzenLyrics) }

    val linkDzenKaraokePlay: String? get() = idDzenKaraoke.let { URL_PREFIX_DZEN_PLAY.replace("{REPLACE}", idDzenKaraoke) }

    @Suppress("unused")
    val linkDzenKaraokeEdit: String? get() = idDzenKaraoke.let { URL_PREFIX_DZEN_EDIT.replace("{REPLACE}", idDzenKaraoke) }

    val linkDzenChordsPlay: String? get() = idDzenChords.let { URL_PREFIX_DZEN_PLAY.replace("{REPLACE}", idDzenChords) }

    @Suppress("unused")
    val linkDzenChordsEdit: String? get() = idDzenChords.let { URL_PREFIX_DZEN_EDIT.replace("{REPLACE}", idDzenChords) }
    val linkDzenMelodyPlay: String? get() = idDzenMelody.let { URL_PREFIX_DZEN_PLAY.replace("{REPLACE}", idDzenMelody) }

    @Suppress("unused")
    val linkDzenMelodyEdit: String? get() = idDzenMelody.let { URL_PREFIX_DZEN_EDIT.replace("{REPLACE}", idDzenMelody) }

    val linkVkLyricsPlay: String? get() = idVkLyrics.let { URL_PREFIX_VK_PLAY.replace("{REPLACE}", idVkLyrics) }

    @Suppress("unused")
    val linkVkLyricsEdit: String? get() = idVkLyrics.let { URL_PREFIX_VK_EDIT.replace("{REPLACE}", idVkLyrics) }

    val linkVkKaraokePlay: String? get() = idVkKaraoke.let { URL_PREFIX_VK_PLAY.replace("{REPLACE}", idVkKaraoke) }

    @Suppress("unused")
    val linkVkKaraokeEdit: String? get() = idVkKaraoke.let { URL_PREFIX_VK_EDIT.replace("{REPLACE}", idVkKaraoke) }

    val linkVkChordsPlay: String? get() = idVkChords.let { URL_PREFIX_VK_PLAY.replace("{REPLACE}", idVkChords) }

    @Suppress("unused")
    val linkVkChordsEdit: String? get() = idVkChords.let { URL_PREFIX_VK_EDIT.replace("{REPLACE}", idVkChords) }

    val linkVkMelodyPlay: String? get() = idVkMelody.let { URL_PREFIX_VK_PLAY.replace("{REPLACE}", idVkMelody) }

    @Suppress("unused")
    val linkVkMelodyEdit: String? get() = idVkMelody.let { URL_PREFIX_VK_EDIT.replace("{REPLACE}", idVkMelody) }

    val linkTelegramLyricsPlay: String? get() = idTelegramLyrics.let { URL_PREFIX_TELEGRAM_PLAY.replace("{REPLACE}", idTelegramLyrics) }

    @Suppress("unused")
    val linkTelegramLyricsEdit: String? get() = idTelegramLyrics.let { URL_PREFIX_TELEGRAM_EDIT.replace("{REPLACE}", idTelegramLyrics) }

    val linkTelegramKaraokePlay: String? get() = idTelegramKaraoke.let { URL_PREFIX_TELEGRAM_PLAY.replace("{REPLACE}", idTelegramKaraoke) }

    @Suppress("unused")
    val linkTelegramKaraokeEdit: String? get() = idTelegramKaraoke.let { URL_PREFIX_TELEGRAM_EDIT.replace("{REPLACE}", idTelegramKaraoke) }

    val linkTelegramChordsPlay: String? get() = idTelegramChords.let { URL_PREFIX_TELEGRAM_PLAY.replace("{REPLACE}", idTelegramChords) }

    @Suppress("unused")
    val linkTelegramChordsEdit: String? get() = idTelegramChords.let { URL_PREFIX_TELEGRAM_EDIT.replace("{REPLACE}", idTelegramChords) }

    val linkTelegramMelodyPlay: String? get() = idTelegramMelody.let { URL_PREFIX_TELEGRAM_PLAY.replace("{REPLACE}", idTelegramMelody) }

    @Suppress("unused")
    val linkTelegramMelodyEdit: String? get() = idTelegramMelody.let { URL_PREFIX_TELEGRAM_EDIT.replace("{REPLACE}", idTelegramMelody) }

    val linkPlLyricsPlay: String? get() = idPlLyrics.let { URL_PREFIX_PL_PLAY.replace("{REPLACE}", idPlLyrics) }

    @Suppress("unused")
    val linkPlLyricsEdit: String? get() = idPlLyrics.let { URL_PREFIX_PL_EDIT.replace("{REPLACE}", idPlLyrics) }

    val linkPlKaraokePlay: String? get() = idPlKaraoke.let { URL_PREFIX_PL_PLAY.replace("{REPLACE}", idPlKaraoke) }

    @Suppress("unused")
    val linkPlKaraokeEdit: String? get() = idPlKaraoke.let { URL_PREFIX_PL_EDIT.replace("{REPLACE}", idPlKaraoke) }

    val linkPlChordsPlay: String? get() = idPlChords.let { URL_PREFIX_PL_PLAY.replace("{REPLACE}", idPlChords) }

    @Suppress("unused")
    val linkPlChordsEdit: String? get() = idPlChords.let { URL_PREFIX_PL_EDIT.replace("{REPLACE}", idPlChords) }

    val linkPlMelodyPlay: String? get() = idPlMelody.let { URL_PREFIX_PL_PLAY.replace("{REPLACE}", idPlMelody) }

    @Suppress("unused")
    val linkPlMelodyEdit: String? get() = idPlMelody.let { URL_PREFIX_PL_EDIT.replace("{REPLACE}", idPlMelody) }

    val linkSponsrPlay: String get() = if (idSponsr == "") "" else URL_PREFIX_SPONSR_PLAY.replace("{REPLACE}", idSponsr)

    @Suppress("unused")
    val linkSponsrEdit: String get() = if (idSponsr == "") "" else URL_PREFIX_SPONSR_EDIT.replace("{REPLACE}", idSponsr)

    val linkMaxLyricsPlay: String? get() = idMaxLyrics.let { URL_PREFIX_MAX_PLAY.replace("{REPLACE}", idMaxLyrics) }

    @Suppress("unused")
    val linkMaxLyricsEdit: String? get() = idMaxLyrics.let { URL_PREFIX_MAX_EDIT.replace("{REPLACE}", idMaxLyrics) }

    val linkMaxKaraokePlay: String? get() = idMaxKaraoke.let { URL_PREFIX_MAX_PLAY.replace("{REPLACE}", idMaxKaraoke) }

    @Suppress("unused")
    val linkMaxKaraokeEdit: String? get() = idMaxKaraoke.let { URL_PREFIX_MAX_EDIT.replace("{REPLACE}", idMaxKaraoke) }

    val linkMaxChordsPlay: String? get() = idMaxChords.let { URL_PREFIX_MAX_PLAY.replace("{REPLACE}", idMaxChords) }

    @Suppress("unused")
    val linkMaxChordsEdit: String? get() = idMaxChords.let { URL_PREFIX_MAX_EDIT.replace("{REPLACE}", idMaxChords) }

    val linkMaxMelodyPlay: String? get() = idMaxMelody.let { URL_PREFIX_MAX_PLAY.replace("{REPLACE}", idMaxMelody) }

    @Suppress("unused")
    val linkMaxMelodyEdit: String? get() = idMaxMelody.let { URL_PREFIX_MAX_EDIT.replace("{REPLACE}", idMaxMelody) }

    val linkDzenDemoPlay: String? get() = idDzenDemo.let { URL_PREFIX_DZEN_PLAY.replace("{REPLACE}", idDzenDemo) }

    @Suppress("unused")
    val linkDzenDemoEdit: String? get() = idDzenDemo.let { URL_PREFIX_DZEN_EDIT.replace("{REPLACE}", idDzenDemo) }
    val linkVkDemoPlay: String? get() = idVkDemo.let { URL_PREFIX_VK_PLAY.replace("{REPLACE}", idVkDemo) }

    @Suppress("unused")
    val linkVkDemoEdit: String? get() = idVkDemo.let { URL_PREFIX_VK_EDIT.replace("{REPLACE}", idVkDemo) }
    val linkTelegramDemoPlay: String? get() = idTelegramDemo.let { URL_PREFIX_TELEGRAM_PLAY.replace("{REPLACE}", idTelegramDemo) }

    @Suppress("unused")
    val linkTelegramDemoEdit: String? get() = idTelegramDemo.let { URL_PREFIX_TELEGRAM_EDIT.replace("{REPLACE}", idTelegramDemo) }
    val linkMaxDemoPlay: String? get() = idMaxDemo.let { URL_PREFIX_MAX_PLAY.replace("{REPLACE}", idMaxDemo) }

    @Suppress("unused")
    val linkMaxDemoEdit: String? get() = idMaxDemo.let { URL_PREFIX_MAX_EDIT.replace("{REPLACE}", idMaxDemo) }

    val flagBoosty: String get() =
        if (idBoosty == "null" || idBoosty == "") {
            "-"
        } else if (idBoostyFiles == "null" || idBoostyFiles == "") {
            "✅"
        } else {
            if (versionBoosty != resultVersion.toInt()) versionBoosty.toString() else "✔"
        }

    val haveSponsr: Boolean get() = (idSponsr != "null" && idSponsr != "")
    val haveVkGroup: Boolean get() = (idVk != "null" && idVk != "")
    val haveDzenLyrics: Boolean get() = (idDzenLyrics != "null" && idDzenLyrics != "")
    val haveDzenKaraoke: Boolean get() = (idDzenKaraoke != "null" && idDzenKaraoke != "")

    @Suppress("unused")
    val haveDzenChords: Boolean get() = (idDzenChords != "null" && idDzenChords != "")

    @Suppress("unused")
    val haveDzenTabs: Boolean get() = (idDzenMelody != "null" && idDzenMelody != "")
    val haveDzen: Boolean get() = haveDzenLyrics && haveDzenKaraoke
    val haveVkLyrics: Boolean get() = (idVkLyrics != "null" && idVkLyrics != "")
    val haveVkKaraoke: Boolean get() = (idVkKaraoke != "null" && idVkKaraoke != "")

    @Suppress("unused")
    val haveVkChords: Boolean get() = (idVkChords != "null" && idVkChords != "")

    @Suppress("unused")
    val haveVkTabs: Boolean get() = (idVkMelody != "null" && idVkMelody != "")
    val haveVk: Boolean get() = haveVkLyrics && haveVkKaraoke
    val haveTelegramLyrics: Boolean get() = (idTelegramLyrics != "null" && idTelegramLyrics != "")
    val haveTelegramKaraoke: Boolean get() = (idTelegramKaraoke != "null" && idTelegramKaraoke != "")

    @Suppress("unused")
    val haveTelegramChords: Boolean get() = (idTelegramChords != "null" && idTelegramChords != "")

    @Suppress("unused")
    val haveTelegramTabs: Boolean get() = (idTelegramMelody != "null" && idTelegramMelody != "")
    val haveTelegram: Boolean get() = haveTelegramLyrics && haveTelegramKaraoke
    val havePlLyrics: Boolean get() = (idPlLyrics != "null" && idPlLyrics != "" && idPlLyrics != "-")
    val havePlKaraoke: Boolean get() = (idPlKaraoke != "null" && idPlKaraoke != "" && idPlKaraoke != "-")

    @Suppress("unused")
    val havePlChords: Boolean get() = (idPlChords != "null" && idPlChords != "")

    @Suppress("unused")
    val havePlTabs: Boolean get() = (idPlMelody != "null" && idPlMelody != "")
    val havePl: Boolean get() = havePlLyrics && havePlKaraoke
    val haveMaxLyrics: Boolean get() = (idMaxLyrics != "null" && idMaxLyrics != "")
    val haveMaxKaraoke: Boolean get() = (idMaxKaraoke != "null" && idMaxKaraoke != "")

    @Suppress("unused")
    val haveMaxChords: Boolean get() = (idMaxChords != "null" && idMaxChords != "")

    @Suppress("unused")
    val haveMaxTabs: Boolean get() = (idMaxMelody != "null" && idMaxMelody != "")
    val haveMax: Boolean get() = haveMaxLyrics && haveMaxKaraoke

    val flagSponsr: String get() =
        if (idSponsr == "null" || idSponsr == "") {
            "-"
        } else if (versionSponsr != resultVersion.toInt()) {
            versionSponsr.toString()
        } else {
            "✓"
        }

    @Suppress("unused")
    val flagBoostyFiles: String get() =
        if (idBoostyFiles == "null" ||
            idBoostyFiles == ""
        ) {
            "-"
        } else if (versionBoostyFiles != resultVersion.toInt()) {
            versionBoostyFiles.toString()
        } else {
            "✓"
        }
    val flagVk: String get() = if (idVk == "null" || idVk == "") "-" else "✓"
    val flagDzenLyrics: String get() =
        if (idDzenLyrics == "null" ||
            idDzenLyrics == ""
        ) {
            "-"
        } else if (versionDzenLyrics != resultVersion.toInt()) {
            versionDzenLyrics.toString()
        } else {
            "✓"
        }
    val flagDzenKaraoke: String get() =
        if (idDzenKaraoke == "null" ||
            idDzenKaraoke == ""
        ) {
            "-"
        } else if (versionDzenKaraoke != resultVersion.toInt()) {
            versionDzenKaraoke.toString()
        } else {
            "✓"
        }
    val flagDzenChords: String get() =
        if (idDzenChords == "null" ||
            idDzenChords == ""
        ) {
            "-"
        } else if (versionDzenChords != resultVersion.toInt()) {
            versionDzenChords.toString()
        } else {
            "✓"
        }
    val flagDzenMelody: String get() =
        if (idDzenMelody == "null" ||
            idDzenMelody == ""
        ) {
            "-"
        } else if (versionDzenMelody != resultVersion.toInt()) {
            versionDzenMelody.toString()
        } else {
            "✓"
        }

    val flagVkLyrics: String get() =
        if (idVkLyrics == "null" ||
            idVkLyrics == ""
        ) {
            "-"
        } else if (versionVkLyrics != resultVersion.toInt()) {
            versionVkLyrics.toString()
        } else {
            "✓"
        }
    val flagVkKaraoke: String get() =
        if (idVkKaraoke == "null" ||
            idVkKaraoke == ""
        ) {
            "-"
        } else if (versionVkKaraoke != resultVersion.toInt()) {
            versionVkKaraoke.toString()
        } else {
            "✓"
        }
    val flagVkChords: String get() =
        if (idVkChords == "null" ||
            idVkChords == ""
        ) {
            "-"
        } else if (versionVkChords != resultVersion.toInt()) {
            versionVkChords.toString()
        } else {
            "✓"
        }
    val flagVkMelody: String get() =
        if (idVkMelody == "null" ||
            idVkMelody == ""
        ) {
            "-"
        } else if (versionVkMelody != resultVersion.toInt()) {
            versionVkMelody.toString()
        } else {
            "✓"
        }

    val flagTelegramLyrics: String get() =
        if (idTelegramLyrics == "null" ||
            idTelegramLyrics == ""
        ) {
            "-"
        } else if (versionTelegramLyrics != resultVersion.toInt()) {
            versionTelegramLyrics.toString()
        } else {
            "✓"
        }
    val flagTelegramKaraoke: String get() =
        if (idTelegramKaraoke == "null" ||
            idTelegramKaraoke == ""
        ) {
            "-"
        } else if (versionTelegramKaraoke != resultVersion.toInt()) {
            versionTelegramKaraoke.toString()
        } else {
            "✓"
        }
    val flagTelegramChords: String get() =
        if (idTelegramChords == "null" ||
            idTelegramChords == ""
        ) {
            "-"
        } else if (versionTelegramChords != resultVersion.toInt()) {
            versionTelegramChords.toString()
        } else {
            "✓"
        }
    val flagTelegramMelody: String get() =
        if (idTelegramMelody == "null" ||
            idTelegramMelody == ""
        ) {
            "-"
        } else if (versionTelegramMelody != resultVersion.toInt()) {
            versionTelegramMelody.toString()
        } else {
            "✓"
        }

    val flagPlLyrics: String get() =
        if (idPlLyrics == "null" ||
            idPlLyrics == ""
        ) {
            "-"
        } else if (versionPlLyrics != resultVersion.toInt()) {
            versionPlLyrics.toString()
        } else {
            "✓"
        }
    val flagPlKaraoke: String get() =
        if (idPlKaraoke == "null" ||
            idPlKaraoke == ""
        ) {
            "-"
        } else if (versionPlKaraoke != resultVersion.toInt()) {
            versionPlKaraoke.toString()
        } else {
            "✓"
        }
    val flagPlChords: String get() =
        if (idPlChords == "null" ||
            idPlChords == ""
        ) {
            "-"
        } else if (versionPlChords != resultVersion.toInt()) {
            versionPlChords.toString()
        } else {
            "✓"
        }
    val flagPlMelody: String get() =
        if (idPlMelody == "null" ||
            idPlMelody == ""
        ) {
            "-"
        } else if (versionPlMelody != resultVersion.toInt()) {
            versionPlMelody.toString()
        } else {
            "✓"
        }

    val flagMaxLyrics: String get() =
        if (idMaxLyrics == "null" ||
            idMaxLyrics == ""
        ) {
            "-"
        } else if (versionMaxLyrics != resultVersion.toInt()) {
            versionMaxLyrics.toString()
        } else {
            "✓"
        }
    val flagMaxKaraoke: String get() =
        if (idMaxKaraoke == "null" ||
            idMaxKaraoke == ""
        ) {
            "-"
        } else if (versionMaxKaraoke != resultVersion.toInt()) {
            versionMaxKaraoke.toString()
        } else {
            "✓"
        }
    val flagMaxChords: String get() =
        if (idMaxChords == "null" ||
            idMaxChords == ""
        ) {
            "-"
        } else if (versionMaxChords != resultVersion.toInt()) {
            versionMaxChords.toString()
        } else {
            "✓"
        }
    val flagMaxMelody: String get() =
        if (idMaxMelody == "null" ||
            idMaxMelody == ""
        ) {
            "-"
        } else if (versionMaxMelody != resultVersion.toInt()) {
            versionMaxMelody.toString()
        } else {
            "✓"
        }

    val flagFree: String get() = if (!free) "-" else "✓"

    // specs/369-free-after-onair-flag: «IA» (Infinity Air) — флаг "не снимать с эфира"
    // после окончания стандартного окна бесплатного доступа. Тот же формат что flagFree:
    // "-" если флаг не установлен, "✓" если установлен. Не путать с flagFree — оба
    // флага независимы (см. Song.freeAfterOnAir KDoc).
    val flagFreeAfterOnAir: String get() = if (!freeAfterOnAir) "-" else "✓"

    val pathToResultedModel: String get() = "$rootFolder/$DEMUCS_MODEL_NAME"
    val pathToSymlinkFolderMP4: String get() = "$rootFolder/symlink_mp4"
    val pathToSymlinkFolderPNG: String get() = "$rootFolder/symlink_png"
    val pathToSymlinkFolderSponsr: String get() = "$rootFolder/symlink_sponsr"
    val separatedStem: String get() = "vocals"
    val oldNoStemNameWav: String get() = "$pathToResultedModel/$fileName-no_$separatedStem.wav"
    val accompanimentNameWav: String get() = "$pathToResultedModel/$fileName-accompaniment.wav"
    val accompanimentNameFlac: String get() = "$pathToResultedModel/$fileName-accompaniment.flac"
    val accompanimentNameMp3: String get() = "$pathToResultedModel/$fileName-accompaniment.mp3"
    val accompanimentNameFlacSymlink: String get() = "$pathToSymlinkFolderSponsr/$fileName-accompaniment.flac"
    val vocalsNameWav: String get() = "$pathToResultedModel/$fileName-vocals.wav"
    val vocalsNameMp3: String get() = "$pathToResultedModel/$fileName-vocals.mp3"
    val vocalsNameFlac: String get() = "$pathToResultedModel/$fileName-vocals.flac"
    val drumsNameWav: String get() = "$pathToResultedModel/$fileName-drums.wav"
    val drumsNameFlac: String get() = "$pathToResultedModel/$fileName-drums.flac"
    val drumsNameMp3: String get() = "$pathToResultedModel/$fileName-drums.mp3"
    val bassNameWav: String get() = "$pathToResultedModel/$fileName-bass.wav"
    val bassNameFlac: String get() = "$pathToResultedModel/$fileName-bass.flac"
    val bassNameMp3: String get() = "$pathToResultedModel/$fileName-bass.mp3"
    val guitarsNameWav: String get() = "$pathToResultedModel/$fileName-guitars.wav"
    val guitarsNameFlac: String get() = "$pathToResultedModel/$fileName-guitars.flac"
    val otherNameWav: String get() = "$pathToResultedModel/$fileName-other.wav"
    val otherNameFlac: String get() = "$pathToResultedModel/$fileName-other.flac"
    val otherNameMp3: String get() = "$pathToResultedModel/$fileName-other.mp3"
    val fileAbsolutePath: String get() = "$rootFolder/$fileName.flac"

    @Suppress("unused")
    val fileAbsolutePathTmp: String get() = "$rootFolder/$fileName-tmp.flac"

    // specs/544-song-artifact-cleanup (FR-006): пути sidecar-файлов состояния песни
    // (.song / .settings) удалены вместе с их писателями и читателем — сериализованное
    // состояние больше не создаётся, источник истины — БД.
    val fileSearchedLinksAbsolutePath: String get() = "$rootFolder/$fileName [searched links].xml"

    @Suppress("unused")
    val relativePathToFile: String get() = "../$fileName.flac"
    val relativePathToNoStemNameFlac: String get() = "../$DEMUCS_MODEL_NAME/$fileName-accompaniment.flac"

    @Suppress("unused")
    val relativePathToVocalsNameFlac: String get() = "../$DEMUCS_MODEL_NAME/$fileName-vocals.flac"

    val fileNameVocals: String get() = "$fileName-vocals.flac"
    val fileNameAccompaniment: String get() = "$fileName-accompaniment.flac"

    val kdenliveFileName: String get() = "$rootFolder/$fileName.kdenlive"
    val kdenliveSubsFileName: String get() = "$rootFolder/$fileName.kdenlive.srt"

    @get:JsonIgnore
    val durationInMilliseconds: Long get() {
        // BR-035 (аудит #336, пакет PKG-S3-22): `?: "0.0"` подменял сбой mediainfo нулём
        // без следа, а `toDouble()` на нечисловом ответе («1 234», пустая строка) бросал
        // NumberFormatException. Теперь `toDoubleOrNull()`: причина сбоя уже залогирована
        // WARN в MediaInfo, здесь — только безопасное значение по умолчанию.
        val seconds =
            MediaInfo
                .getInfoBySectionAndParameter(fileAbsolutePath, "Audio", "Duration")
                ?.trim()
                ?.toDoubleOrNull()
                ?: 0.0
        return (seconds * 1000).toLong()
    }

    @get:JsonIgnore
    val durationTimecode: String get() = convertMillisecondsToTimecode(durationInMilliseconds)

    @get:JsonIgnore
    val durationFrames: Long get() = convertMillisecondsToFrames(durationInMilliseconds)

    val linkBoostyTxt: String get() = if (idBoosty == "") "" else linkBoosty!!

    @Suppress("unused")
    val linkBoostyFilesTxt: String get() = if (idBoostyFiles == "") "" else linkBoostyFiles!!
    val linkDzenKaraoke: String get() = if (idDzenKaraoke == "") "" else linkDzenKaraokePlay!!
    val linkDzenLyrics: String get() = if (idDzenLyrics == "") "" else linkDzenLyricsPlay!!
    val linkDzenTabs: String get() = if (idDzenMelody == "") "" else linkDzenMelodyPlay!!
    val linkDzenChords: String get() = if (idDzenChords == "") "" else linkDzenChordsPlay!!

    val linkVkKaraoke: String get() = if (idVkKaraoke == "") "" else linkVkKaraokePlay!!
    val linkVkLyrics: String get() = if (idVkLyrics == "") "" else linkVkLyricsPlay!!
    val linkVkTabs: String get() = if (idVkMelody == "") "" else linkVkMelodyPlay!!
    val linkVkChords: String get() = if (idVkChords == "") "" else linkVkChordsPlay!!

    val linkTgKaraoke: String get() = if (idTelegramKaraoke == "" || idTelegramKaraoke == "-") "" else linkTelegramKaraokePlay!!
    val linkTgLyrics: String get() = if (idTelegramLyrics == "" || idTelegramLyrics == "-") "" else linkTelegramLyricsPlay!!
    val linkTgTabs: String get() = if (idTelegramMelody == "" || idTelegramMelody == "-") "" else linkTelegramMelodyPlay!!
    val linkTgChords: String get() = if (idTelegramChords == "" || idTelegramChords == "-") "" else linkTelegramChordsPlay!!

    val linkPlKaraoke: String get() = if (idPlKaraoke == "") "" else linkPlKaraokePlay!!
    val linkPlLyrics: String get() = if (idPlLyrics == "") "" else linkPlLyricsPlay!!
    val linkPlTabs: String get() = if (idPlMelody == "") "" else linkPlMelodyPlay!!
    val linkPlChords: String get() = if (idPlChords == "") "" else linkPlChordsPlay!!

    val linkMaxKaraoke: String get() = if (idMaxKaraoke == "") "" else linkMaxKaraokePlay!!
    val linkMaxLyrics: String get() = if (idMaxLyrics == "") "" else linkMaxLyricsPlay!!
    val linkMaxTabs: String get() = if (idMaxMelody == "") "" else linkMaxMelodyPlay!!
    val linkMaxChords: String get() = if (idMaxChords == "") "" else linkMaxChordsPlay!!

    val datePublish: String get() =
        if (date == "" || time == "") {
            "Дата пока не определена"
        } else {
            "$date $time"
        }

    fun getKeyBpmFromFile(reFind: Boolean = false): Pair<String, Int> {
        // 674 (FR-001/FR-004): шаг не перезапускает keybpmfinder синхронно — это нарушало бы
        // кортежность и изоляцию scope. Отсутствие файла — ошибка шага, а не скрытый перезапуск.
        // BR-085 (аудит #336, пакет PKG-S3-22): нечитаемый/недописанный `<file> [key].json`
        // ронял шаг цепочки исключением (`Json.decodeFromString` без try/catch). Теперь —
        // уже существующий безопасный разбор `parseKeyBpmFileOrNull`: при неудаче `WARN`
        // и `Pair("", 0)`, шаг цепочки деградирует, а не падает. `println` пути — в лог.
        val fromFile = parseKeyBpmFileOrNull(pathToFileKeyBpmFinder)
        if (fromFile != null) {
            return Pair(fromFile.key!!, fromFile.bpm!!)
        }
        if (File(pathToFileKeyBpmFinder).exists()) {
            sourceMarkersLog.warn(
                "getKeyBpmFromFile: файл '{}' есть, но не разобран (songId={}) — ключ/темп не получены",
                pathToFileKeyBpmFinder,
                id,
            )
        }
        return Pair("", 0)
    }

    /**
     * specs/126-key-from-file (#126, OpenProject): применяет key/bpm из существующего
     * `<songFile> [key].json`, если файл есть и валиден. Используется как единая точка
     * проверки из HealthReport и KaraokeProcess — чтобы не запускать docker заново.
     *
     * @return true если файл найден, валиден и key/bpm применены к песне;
     *         false если файла нет / он не читается / невалидный JSON / поля null.
     *
     * Race-safety: использует saveToDbLocked() (Pass 299/357), защищает от race
     * с параллельной ручной правкой через SongEdit. Не вызывает docker.
     */
    fun applyKeyBpmFromFileIfExists(): Boolean {
        val data =
            parseKeyBpmFileOrNull(pathToFileKeyBpmFinder)
                ?: return false
        // 674 (FR-012/FR-013): применяем только файл, чей sidecar-отпечаток совпадает с источником.
        val sidecar = KeyBpmSidecar.read(pathToFileKeyBpmFinder) ?: return false
        val sourceDuration = AudioProbe.durationMs(fileAbsolutePath) ?: refreshDurationMsFromAudioFile()
        // Длительность источника измерена — сохраняем её. Без этого у песен, добавленных из
        // папки, `song_ms` оставался 0: измеряли длительность, но в БД её не клали
        // (инцидент 2026-11-13, «Концертные синглы»).
        if (ms <= 0L && sourceDuration > 0L) {
            refreshDurationMsFromAudioFile(sourceDuration)
        }
        if (!sidecar.matches(fileAbsolutePath, sourceDuration)) return false

        fields[SongField.KEY] = data.key!!
        fields[SongField.BPM] = data.bpm!!.toString()
        // Pass 299/357: KEY_BPM_FROM_FILE — между load и save проходит заметное время.
        // saveToDbLocked() атомарно берёт SELECT FOR NO KEY UPDATE + UPDATE, защищая от race
        // с параллельной ручной правкой через SongEdit (см. song-entity.md § saveToDbLocked).
        saveToDbLocked()
        keyBpmLog.info("keybpm: applied from file for songId=$id fileName=$fileName key=${data.key} bpm=${data.bpm}")
        return true
    }

    fun argsKeyBpmFinder(): Pair<List<List<String>>, Map<String, String>> {
        // Сначала копируем файл аудио в папку PATH_TO_TEMP_KEYBPMFINDER_FOLDER с именем file.flac, потом вызываем докер,
        // потом копируем оттуда результат result_key_bpm_finder.json и удаляем папку PATH_TO_TEMP_KEYBPMFINDER_FOLDER
        val tmpFileName = "file"
        val cpuFlags = dockerCpusFlag(cpuLimitPercentForType(KaraokeProcessTypes.KEY_BPM_FROM_FILE))
        return Pair(
            listOf(
                listOf("mkdir", "-p", "$PATH_TO_TEMP_KEYBPMFINDER_FOLDER/${TupleScope.TOKEN}"),
                listOf("chmod", "775", "$PATH_TO_TEMP_KEYBPMFINDER_FOLDER/${TupleScope.TOKEN}"),
                listOf("cp", fileAbsolutePath.rightFileName(), "$PATH_TO_TEMP_KEYBPMFINDER_FOLDER/${TupleScope.TOKEN}/$tmpFileName.flac"),
                listOf("docker", "run", "--rm") + cpuFlags +
                    listOf(
                        "-v",
                        "$PATH_TO_TEMP_KEYBPMFINDER_FOLDER/${TupleScope.TOKEN}:/input",
                        "svoemestodev/keybpmfinder:latest",
                        "/input/$tmpFileName.flac",
                    ),
                listOf(
                    "mv",
                    "$PATH_TO_TEMP_KEYBPMFINDER_FOLDER/${TupleScope.TOKEN}/result_key_bpm_finder.json",
                    pathToFileKeyBpmFinder.rightFileName(),
                ),
                listOf("chmod", "666", pathToFileKeyBpmFinder.rightFileName()),
                listOf("rm", "-rf", "$PATH_TO_TEMP_KEYBPMFINDER_FOLDER/${TupleScope.TOKEN}"),
                listOf("runFunctionWithArgs", "getKeyBpmFromFile", "songId=$id", "scopeId=${TupleScope.TOKEN}"),
            ),
            mapOf("DOCKER_API_VERSION" to "1.53"),
        )
    }

    fun argsDemucs2(
        device: String = "cuda",
        threadId: Int = 1,
    ): Pair<List<List<String>>, Map<String, String>> {
        // Сначала копируем файл аудио в папку PATH_TO_TEMP_DEMUCS_FOLDER с именем file.flac, потом вызываем докер,
        // потом копируем оттуда результат. Финальный шаг (executeFinalizeDemucs) сам удаляет
        // PATH_TO_TEMP_DEMUCS_FOLDER — очередь заданий не прерывает цепочку шагов при ошибке одного из
        // них (см. KaraokeProcessThread.run()/getProcessesToStart), поэтому только финальный шаг может
        // достоверно проверить, что demucs реально создал оба стема, и при необходимости поставить в
        // очередь повтор без GPU (argsDemucs2RetryCpu) вместо молчаливого "успеха".

        val tmpFileName = "file"
        val gpuFlags = demucsGpuFlags(device)
        val cpuFlags = dockerCpusFlag(cpuLimitPercentForType(KaraokeProcessTypes.DEMUCS2))
        return Pair(
            listOf(
                listOf("mkdir", "-p", pathToResultedModel),
                listOf("chmod", "777", pathToResultedModel),
                listOf("mkdir", "-p", "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}"),
                listOf("chmod", "775", "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}"),
                listOf("cp", fileAbsolutePath.rightFileName(), "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}/$tmpFileName.flac"),
                listOf("docker", "run", "--rm", "-i", "--name=demucs-${TupleScope.TOKEN}") + gpuFlags + cpuFlags +
                    listOf(
                        "-v",
                        "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}:/data/input",
                        "-v",
                        "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}:/data/output",
                        "svoemestodev/demucs:latest",
                        "''./demucs2 -file $PATH_TO_TEMP_DEMUCS_FOLDER/$tmpFileName.flac -recode flac -device $device''",
                    ),
                listOf("runFunctionWithArgs", "finalizeDemucs", "songId=$id", "demucsType=DEMUCS2", "threadId=$threadId", "scopeId=${TupleScope.TOKEN}"),
            ),
            mapOf("DOCKER_API_VERSION" to "1.53"),
        )
    }

    fun argsDemucs5(
        device: String = "cuda",
        threadId: Int = 1,
    ): Pair<List<List<String>>, Map<String, String>> {
        // Сначала копируем файл аудио в папку PATH_TO_TEMP_DEMUCS_FOLDER с именем file.flac, потом вызываем докер,
        // потом копируем оттуда результат. См. комментарий в argsDemucs2 про executeFinalizeDemucs/CPU-повтор.
        // Второй возвращаемый параметр = мапа для энверонмента процессбилдера
        val tmpFileName = "file"
        val gpuFlags = demucsGpuFlags(device)
        val cpuFlags = dockerCpusFlag(cpuLimitPercentForType(KaraokeProcessTypes.DEMUCS5))
        return Pair(
            listOf(
                listOf("mkdir", "-p", pathToResultedModel),
                listOf("chmod", "777", pathToResultedModel),
                listOf("mkdir", "-p", "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}"),
                listOf("chmod", "775", "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}"),
                listOf("cp", fileAbsolutePath.rightFileName(), "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}/$tmpFileName.flac"),
                listOf("docker", "run", "--rm", "-i", "--name=demucs-${TupleScope.TOKEN}") + gpuFlags + cpuFlags +
                    listOf(
                        "-v",
                        "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}:/data/input",
                        "-v",
                        "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}:/data/output",
                        "svoemestodev/demucs:latest",
                        "''./demucs5 -file $PATH_TO_TEMP_DEMUCS_FOLDER/$tmpFileName.flac -recode flac -device $device''",
                    ),
                listOf("runFunctionWithArgs", "finalizeDemucs", "songId=$id", "demucsType=DEMUCS5", "threadId=$threadId", "scopeId=${TupleScope.TOKEN}"),
            ),
            mapOf("DOCKER_API_VERSION" to "1.53"),
        )
    }

    /**
     * Повторная попытка demucs2-шага БЕЗ GPU — вызывается из executeFinalizeDemucs (Utils.kt), когда
     * GPU-попытка (argsDemucs2, device="cuda") не досоздала часть стемов. По образцу
     * argsStemJobDemucsRetryCpu (StemJobProcessing.kt) — на админской машине GPU общий с локальной
     * LLM-моделью (не наше собственное задание из очереди), типичная причина: CUDA OOM. Шаги
     * mkdir/chmod/cp не повторяются — file.flac уже скопирован первой попыткой (это и проверяет
     * executeFinalizeDemucs перед тем, как поставить этот повтор в очередь).
     */
    fun argsDemucs2RetryCpu(threadId: Int = 1): Pair<List<List<String>>, Map<String, String>> {
        val tmpFileName = "file"
        val cpuFlags = dockerCpusFlag(cpuLimitPercentForType(KaraokeProcessTypes.DEMUCS2))
        return Pair(
            listOf(
                listOf("docker", "run", "--rm", "-i", "--name=demucs-${TupleScope.TOKEN}") + cpuFlags +
                    listOf(
                        "-v",
                        "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}:/data/input",
                        "-v",
                        "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}:/data/output",
                        "svoemestodev/demucs:latest",
                        "''./demucs2 -file $PATH_TO_TEMP_DEMUCS_FOLDER/$tmpFileName.flac -recode flac -device cpu''",
                    ),
                listOf(
                    "runFunctionWithArgs",
                    "finalizeDemucs",
                    "songId=$id",
                    "demucsType=DEMUCS2",
                    "threadId=$threadId",
                    "scopeId=${TupleScope.TOKEN}",
                    "retriedOnCpu=true",
                ),
            ),
            mapOf("DOCKER_API_VERSION" to "1.53"),
        )
    }

    /**
     * Повторная попытка demucs5-шага БЕЗ GPU — см. argsDemucs2RetryCpu.
     */
    fun argsDemucs5RetryCpu(threadId: Int = 1): Pair<List<List<String>>, Map<String, String>> {
        val tmpFileName = "file"
        val cpuFlags = dockerCpusFlag(cpuLimitPercentForType(KaraokeProcessTypes.DEMUCS5))
        return Pair(
            listOf(
                listOf("docker", "run", "--rm", "-i", "--name=demucs-${TupleScope.TOKEN}") + cpuFlags +
                    listOf(
                        "-v",
                        "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}:/data/input",
                        "-v",
                        "$PATH_TO_TEMP_DEMUCS_FOLDER/${TupleScope.TOKEN}:/data/output",
                        "svoemestodev/demucs:latest",
                        "''./demucs5 -file $PATH_TO_TEMP_DEMUCS_FOLDER/$tmpFileName.flac -recode flac -device cpu''",
                    ),
                listOf(
                    "runFunctionWithArgs",
                    "finalizeDemucs",
                    "songId=$id",
                    "demucsType=DEMUCS5",
                    "threadId=$threadId",
                    "scopeId=${TupleScope.TOKEN}",
                    "retriedOnCpu=true",
                ),
            ),
            mapOf("DOCKER_API_VERSION" to "1.53"),
        )
    }

    /**
     * Разбор файлов Sheetsage песни (BR-078/BR-079, аудит #336, пакет PKG-S3-22).
     *
     * BR-079: возвращается **типизированный** [SheetsageInfo], а не `Map<String, Any>`.
     * Раньше ключи появлялись в карте только при совпадении регулярки, а потребители читали
     * их приведениями `as String` / `as List<String>`: `null as String` даёт NPE (элвис `?: ""`
     * применяется к результату приведения, а не к значению в карте) — то есть 500 на песне без
     * `\tempo` вместо пустой строки.
     *
     * BR-078: разбор устойчив. Раньше `substring(1, length - 2)`, destructuring `split(" \\")`,
     * `v1[0]`, `beattimes[indexBeat]` и `toDouble()`/`toLong()` бросали исключения наружу
     * (`StringIndexOutOfBounds`, `IndexOutOfBounds`, `NumberFormatException`) — диагностический
     * эндпоинт отвечал 500, а массовый проход `updateBpmAndKeyLV` обрывался на первой
     * нештатной песне. Теперь: проверки длины, `toDoubleOrNull`/`toLongOrNull`, `getOrNull` по
     * индексам; нештатный файл — `WARN` с `songId`/путём и пустой результат.
     *
     * @property key тональность (`"C♭ major"` и т.п.)
     * @property tempo темп (bpm) строкой
     * @property chords аккорды в формате `"аккорд время длительность_в_битах бит_по_счёту"`
     * @property beattimes времена каждой 1/16 такта
     */
    val sheetsageInfo: SheetsageInfo get() {
        val file = File(pathToFileSheetsageLY)
        val fileBeatTime = File(pathToFileSheetsageBeattimes)
        if (!file.exists() || !fileBeatTime.exists()) return SheetsageInfo()
        val bodyLY =
            try {
                file.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                persistenceLog.warn("song.sheetsage.read_failed: songId={} файл='{}': {}", id, pathToFileSheetsageLY, e.toString())
                return SheetsageInfo()
            }
        val bodyBeattimes =
            try {
                fileBeatTime.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                persistenceLog.warn(
                    "song.sheetsage.read_failed: songId={} файл='{}': {}",
                    id,
                    pathToFileSheetsageBeattimes,
                    e.toString(),
                )
                return SheetsageInfo()
            }

        val beattimes = parseSheetsageBeattimes(bodyBeattimes)

        val regexChords = Regex("\\\\chordmode \\{([\\n?|\\s\\S.]*?)}")
        val regexKey = Regex("\\\\key\\s([\\S|\\s]*?)\\n")
        val regexTempo = Regex("\\\\tempo\\s([\\S|\\s]*?)\\n")
        val regexChord = Regex("(\\D)(\\D{0,2})(\\d{1,2})\\*(\\d{1,3})(:|)(\\S*|)")

        val matchResultChords = regexChords.find(bodyLY)
        val matchResultKey = regexKey.find(bodyLY)
        val matchResultTempo = regexTempo.find(bodyLY)

        var key = ""
        if (matchResultKey != null) {
            // BR-078: destructuring `val (v1, v2) = …split(" \\")` падал IndexOutOfBounds на
            // строке `\key` без второго поля, `v1[0]` — на пустом значении.
            val parts = matchResultKey.groupValues[1].split(" \\")
            val v1 = parts.getOrNull(0)?.trim().orEmpty()
            val v2 = parts.getOrNull(1)?.trim().orEmpty()
            if (v1.isNotEmpty()) {
                key =
                    v1[0].toString().uppercase() +
                    (
                        when (v1.length) {
                            3 if v1.endsWith("is") -> "#"
                            3 if v1.endsWith("es") -> "♭"
                            else -> ""
                        }
                    ) + " " + v2
            } else {
                persistenceLog.warn("song.sheetsage.key_unparsed: songId={} файл='{}'", id, pathToFileSheetsageLY)
            }
        }

        var tempo = ""
        if (matchResultTempo != null) {
            // BR-078: `val (_, tempo) = …split("=")` падал, если символа '=' не было.
            tempo =
                matchResultTempo.groupValues[1]
                    .split("=")
                    .getOrNull(1)
                    ?.trim()
                    .orEmpty()
        }

        val chordsList: MutableList<String> = mutableListOf()
        if (matchResultChords != null) {
            val chords = matchResultChords.groupValues[1].trim().split(" ")
            // BR-078: `diffBeats.toInt()` и `beattimes[indexBeat]` падали на нечисловом
            // `diff_beats` и выходе за границу списка.
            var indexBeat = diffBeats.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
            if (indexBeat < 0) indexBeat = 0
            var chordTime = beattimes.getOrNull(indexBeat) ?: 0.0

            chords.forEach { chordText ->
                val matchResultChord = regexChord.find(chordText)
                if (matchResultChord != null) {
                    var chord =
                        matchResultChord.groupValues[1].uppercase() +
                            if (matchResultChord.groupValues[2] == "is") {
                                "#"
                            } else if (matchResultChord.groupValues[2] == "es") {
                                "♭"
                            } else {
                                ""
                            }

                    chord = chord + matchResultChord.groupValues.getOrElse(6) { "" }

                    val beats =
                        (matchResultChord.groupValues[3].toLongOrNull() ?: 0L) *
                            (matchResultChord.groupValues[4].toLongOrNull() ?: 0L) / 16
                    chord = "$chord $chordTime $beats $indexBeat"
                    for (@Suppress("unused") i in 0 until beats) {
                        indexBeat++
                        beattimes.getOrNull(indexBeat)?.let { chordTime = it }
                    }

                    chordsList.add(chord)
                }
            }
        }

        return SheetsageInfo(
            key = key,
            tempo = tempo,
            chords = chordsList,
            beattimes = beattimes,
        )
    }

    /**
     * Разбор списка beat-times из файла `[sheetsage] [beattimes].txt` (BR-078).
     *
     * Формат файла — `[0.0, 0.5, 1.0]` (возможен хвостовой перевод строки). Раньше разбор шёл
     * через `substring(1, length - 2)`, что падало `StringIndexOutOfBoundsException` на
     * коротком/пустом файле, а `toDouble()` — `NumberFormatException` на нечисловом значении.
     *
     * @param body содержимое файла
     * @return список времён 1/16 такта (пустой список — если файл нечитаем)
     */
    internal fun parseSheetsageBeattimes(body: String): List<Double> {
        val inner =
            body
                .trim()
                .removePrefix("[")
                .removeSuffix("]")
                .trim()
        if (inner.isBlank()) {
            persistenceLog.warn("song.sheetsage.beattimes_empty: songId={} файл='{}'", id, pathToFileSheetsageBeattimes)
            return emptyList()
        }
        val numbers = mutableListOf<Double>()
        var skipped = 0
        inner.split(",").forEach { part ->
            val value = part.trim().toDoubleOrNull()
            if (value == null) skipped++ else numbers.add(value)
        }
        if (skipped > 0) {
            persistenceLog.warn(
                "song.sheetsage.beattimes_partial: songId={} файл='{}' нечисловых значений={}",
                id,
                pathToFileSheetsageBeattimes,
                skipped,
            )
        }
        if (numbers.size < 2) return emptyList()
        val result = mutableListOf<Double>()
        for (i in 0 until numbers.size - 1) {
            val currentBeatTime = numbers[i]
            val nextBeatTime = numbers[i + 1]
            val lenOneBeat = (nextBeatTime - currentBeatTime) / 4
            result.add(currentBeatTime)
            result.add(currentBeatTime + lenOneBeat)
            result.add(currentBeatTime + lenOneBeat * 2)
            result.add(currentBeatTime + lenOneBeat * 2)
            result.add(currentBeatTime + lenOneBeat * 3)
        }
        return result
    }

    @Suppress("unused")
    fun getAudioAspectRate(): String {
        val args =
            listOf(
                "ffprobe",
                "-v",
                "error",
                "-select_streams",
                "a:0",
                "-show_entries",
                "stream=sample_rate",
                "-of",
                "default=noprint_wrappers=1:nokey=1",
                fileAbsolutePath,
            )
        return runCommand(args)
    }

    @Suppress("unused")
    fun getVKPictureBase64(): String = getVKPictureBase64(this)

    @get:JsonIgnore
    val kdenliveTemplate: String get() =
        "<?xml version='1.0' encoding='utf-8'?>\n" +
            "<mlt LC_NUMERIC=\"C\" producer=\"main_bin\" version=\"7.28.0\" root=\"${rootFolder.replace("&", "&amp;")}\">\n" +
            " <profile frame_rate_num=\"60\" sample_aspect_num=\"1\" display_aspect_den=\"9\" colorspace=\"709\"" +
            " progressive=\"1\" description=\"HD 1080p 60 fps\" display_aspect_num=\"16\"" +
            " frame_rate_den=\"1\" width=\"1920\" height=\"1080\" sample_aspect_den=\"1\"/>\n" +
            " <producer id=\"producer0\" in=\"00:00:00.000\" out=\"${durationTimecode}\">\n" +
            "  <property name=\"length\">$durationFrames</property>\n" +
            "  <property name=\"eof\">pause</property>\n" +
            "  <property name=\"resource\">${DEMUCS_MODEL_NAME}/${fileNameVocals.replace("&", "&amp;")}</property>\n" +
            "  <property name=\"seekable\">1</property>\n" +
            "  <property name=\"audio_index\">0</property>\n" +
            "  <property name=\"video_index\">-1</property>\n" +
            "  <property name=\"mute_on_pause\">1</property>\n" +
            "  <property name=\"mlt_service\">avformat</property>\n" +
            "  <property name=\"kdenlive:clipname\">VOICE</property>\n" +
            "  <property name=\"kdenlive:clip_type\">1</property>\n" +
            "  <property name=\"kdenlive:folderid\">-1</property>\n" +
            "  <property name=\"kdenlive:id\">3</property>\n" +
            " </producer>\n" +
            " <producer id=\"producer1\" in=\"00:00:00.000\" out=\"${durationTimecode}\">\n" +
            "  <property name=\"length\">$durationFrames</property>\n" +
            "  <property name=\"eof\">pause</property>\n" +
            "  <property name=\"resource\">${DEMUCS_MODEL_NAME}/${fileNameAccompaniment.replace("&", "&amp;")}</property>\n" +
            "  <property name=\"seekable\">1</property>\n" +
            "  <property name=\"audio_index\">0</property>\n" +
            "  <property name=\"video_index\">-1</property>\n" +
            "  <property name=\"mute_on_pause\">1</property>\n" +
            "  <property name=\"mlt_service\">avformat</property>\n" +
            "  <property name=\"kdenlive:clipname\">MUSIC</property>\n" +
            "  <property name=\"kdenlive:clip_type\">1</property>\n" +
            "  <property name=\"kdenlive:folderid\">-1</property>\n" +
            "  <property name=\"kdenlive:id\">2</property>\n" +
            " </producer>\n" +
            " <playlist id=\"main_bin\">\n" +
            "  <property name=\"kdenlive:docproperties.activeTrack\">0</property>\n" +
            "  <property name=\"kdenlive:docproperties.audioChannels\">2</property>\n" +
            "  <property name=\"kdenlive:docproperties.audioTarget\">1</property>\n" +
            "  <property name=\"kdenlive:docproperties.compositing\">1</property>\n" +
            "  <property name=\"kdenlive:docproperties.disablepreview\">0</property>\n" +
            "  <property name=\"kdenlive:docproperties.documentid\">1671265183813</property>\n" +
            "  <property name=\"kdenlive:docproperties.enableTimelineZone\">0</property>\n" +
            "  <property name=\"kdenlive:docproperties.enableexternalproxy\">0</property>\n" +
            "  <property name=\"kdenlive:docproperties.enableproxy\">0</property>\n" +
            "  <property name=\"kdenlive:docproperties.externalproxyparams\">./;GL;.LRV;./;GX;.MP4;./;GP;.LRV;./;GP;.MP4</property>\n" +
            "  <property name=\"kdenlive:docproperties.generateimageproxy\">0</property>\n" +
            "  <property name=\"kdenlive:docproperties.generateproxy\">0</property>\n" +
            "  <property name=\"kdenlive:docproperties.groups\">[\n" +
            "]\n" +
            "</property>\n" +
            "  <property name=\"kdenlive:docproperties.kdenliveversion\">22.12.3</property>\n" +
            "  <property name=\"kdenlive:docproperties.position\">0</property>\n" +
            "  <property name=\"kdenlive:docproperties.previewextension\"/>\n" +
            "  <property name=\"kdenlive:docproperties.previewparameters\"/>\n" +
            "  <property name=\"kdenlive:docproperties.profile\">atsc_1080p_60</property>\n" +
            "  <property name=\"kdenlive:docproperties.proxyextension\"/>\n" +
            "  <property name=\"kdenlive:docproperties.proxyimageminsize\">2000</property>\n" +
            "  <property name=\"kdenlive:docproperties.proxyimagesize\">800</property>\n" +
            "  <property name=\"kdenlive:docproperties.proxyminsize\">1000</property>\n" +
            "  <property name=\"kdenlive:docproperties.proxyparams\"/>\n" +
            "  <property name=\"kdenlive:docproperties.proxyresize\">640</property>\n" +
            "  <property name=\"kdenlive:docproperties.scrollPos\">0</property>\n" +
            "  <property name=\"kdenlive:docproperties.seekOffset\">30000</property>\n" +
            "  <property name=\"kdenlive:docproperties.version\">1.04</property>\n" +
            "  <property name=\"kdenlive:docproperties.verticalzoom\">1</property>\n" +
            "  <property name=\"kdenlive:docproperties.videoTarget\">-1</property>\n" +
            "  <property name=\"kdenlive:docproperties.zonein\">0</property>\n" +
            "  <property name=\"kdenlive:docproperties.zoneout\">75</property>\n" +
            "  <property name=\"kdenlive:docproperties.zoom\">8</property>\n" +
            "  <property name=\"kdenlive:expandedFolders\"/>\n" +
            "  <property name=\"kdenlive:documentnotes\"/>\n" +
            "  <property name=\"xml_retain\">1</property>\n" +
            "  <entry producer=\"producer0\" in=\"00:00:00.000\" out=\"${durationTimecode}\"/>\n" +
            "  <entry producer=\"producer1\" in=\"00:00:00.000\" out=\"${durationTimecode}\"/>\n" +
            " </playlist>\n" +
            " <producer id=\"black_track\" in=\"00:00:00.000\" out=\"00:10:59.333\">\n" +
            "  <property name=\"eof\">continue</property>\n" +
            "  <property name=\"resource\">black</property>\n" +
            "  <property name=\"aspect_ratio\">1</property>\n" +
            "  <property name=\"mlt_service\">color</property>\n" +
            "  <property name=\"mlt_image_format\">rgba</property>\n" +
            "  <property name=\"set.test_audio\">0</property>\n" +
            " </producer>\n" +
            " <producer id=\"producer2\" in=\"00:00:00.000\" out=\"${durationTimecode}\">\n" +
            "  <property name=\"length\">$durationFrames</property>\n" +
            "  <property name=\"eof\">pause</property>\n" +
            "  <property name=\"resource\">${DEMUCS_MODEL_NAME}/${fileNameAccompaniment.replace("&", "&amp;")}</property>\n" +
            "  <property name=\"seekable\">1</property>\n" +
            "  <property name=\"audio_index\">0</property>\n" +
            "  <property name=\"video_index\">-1</property>\n" +
            "  <property name=\"mute_on_pause\">0</property>\n" +
            "  <property name=\"mlt_service\">avformat-novalidate</property>\n" +
            "  <property name=\"kdenlive:clipname\">MUSIC</property>\n" +
            "  <property name=\"kdenlive:clip_type\">1</property>\n" +
            "  <property name=\"kdenlive:folderid\">-1</property>\n" +
            "  <property name=\"kdenlive:id\">2</property>\n" +
            "  <property name=\"kdenlive:audio_max0\">236</property>\n" +
            "  <property name=\"xml\">was here</property>\n" +
            "  <property name=\"set.test_audio\">0</property>\n" +
            "  <property name=\"set.test_image\">1</property>\n" +
            " </producer>\n" +
            " <playlist id=\"playlist0\">\n" +
            "  <property name=\"kdenlive:audio_track\">1</property>\n" +
            "  <entry producer=\"producer2\" in=\"00:00:00.000\" out=\"${durationTimecode}\">\n" +
            "   <property name=\"kdenlive:id\">2</property>\n" +
            "  </entry>\n" +
            " </playlist>\n" +
            " <playlist id=\"playlist1\">\n" +
            "  <property name=\"kdenlive:audio_track\">1</property>\n" +
            " </playlist>\n" +
            " <tractor id=\"tractor0\" in=\"00:00:00.000\" out=\"${durationTimecode}\">\n" +
            "  <property name=\"kdenlive:audio_track\">1</property>\n" +
            "  <property name=\"kdenlive:trackheight\">69</property>\n" +
            "  <property name=\"kdenlive:timeline_active\">1</property>\n" +
            "  <property name=\"kdenlive:collapsed\">28</property>\n" +
            "  <property name=\"kdenlive:thumbs_format\"/>\n" +
            "  <property name=\"kdenlive:audio_rec\"/>\n" +
            "  <track hide=\"both\" producer=\"playlist0\"/>\n" +
            "  <track hide=\"both\" producer=\"playlist1\"/>\n" +
            "  <filter id=\"filter0\">\n" +
            "   <property name=\"window\">75</property>\n" +
            "   <property name=\"max_gain\">20dB</property>\n" +
            "   <property name=\"mlt_service\">volume</property>\n" +
            "   <property name=\"internal_added\">237</property>\n" +
            "   <property name=\"disable\">1</property>\n" +
            "  </filter>\n" +
            "  <filter id=\"filter1\">\n" +
            "   <property name=\"channel\">-1</property>\n" +
            "   <property name=\"mlt_service\">panner</property>\n" +
            "   <property name=\"internal_added\">237</property>\n" +
            "   <property name=\"start\">0.5</property>\n" +
            "   <property name=\"disable\">1</property>\n" +
            "  </filter>\n" +
            "  <filter id=\"filter2\">\n" +
            "   <property name=\"iec_scale\">0</property>\n" +
            "   <property name=\"mlt_service\">audiolevel</property>\n" +
            "   <property name=\"dbpeak\">1</property>\n" +
            "   <property name=\"disable\">1</property>\n" +
            "  </filter>\n" +
            " </tractor>\n" +
            " <producer id=\"producer3\" in=\"00:00:00.000\" out=\"${durationTimecode}\">\n" +
            "  <property name=\"length\">$durationFrames</property>\n" +
            "  <property name=\"eof\">pause</property>\n" +
            "  <property name=\"resource\">${DEMUCS_MODEL_NAME}/${fileNameVocals.replace("&", "&amp;")}</property>\n" +
            "  <property name=\"seekable\">1</property>\n" +
            "  <property name=\"audio_index\">0</property>\n" +
            "  <property name=\"video_index\">-1</property>\n" +
            "  <property name=\"mute_on_pause\">0</property>\n" +
            "  <property name=\"mlt_service\">avformat-novalidate</property>\n" +
            "  <property name=\"kdenlive:clipname\">VOICE</property>\n" +
            "  <property name=\"kdenlive:clip_type\">1</property>\n" +
            "  <property name=\"kdenlive:folderid\">-1</property>\n" +
            "  <property name=\"kdenlive:id\">3</property>\n" +
            "  <property name=\"kdenlive:audio_max0\">197</property>\n" +
            "  <property name=\"xml\">was here</property>\n" +
            "  <property name=\"set.test_audio\">0</property>\n" +
            "  <property name=\"set.test_image\">1</property>\n" +
            " </producer>\n" +
            " <playlist id=\"playlist2\">\n" +
            "  <property name=\"kdenlive:audio_track\">1</property>\n" +
            "  <entry producer=\"producer3\" in=\"00:00:00.000\" out=\"${durationTimecode}\">\n" +
            "   <property name=\"kdenlive:id\">3</property>\n" +
            "  </entry>\n" +
            " </playlist>\n" +
            " <playlist id=\"playlist3\">\n" +
            "  <property name=\"kdenlive:audio_track\">1</property>\n" +
            " </playlist>\n" +
            " <tractor id=\"tractor1\" in=\"00:00:00.000\" out=\"${durationTimecode}\">\n" +
            "  <property name=\"kdenlive:audio_track\">1</property>\n" +
            "  <property name=\"kdenlive:trackheight\">246</property>\n" +
            "  <property name=\"kdenlive:timeline_active\">1</property>\n" +
            "  <property name=\"kdenlive:collapsed\">0</property>\n" +
            "  <property name=\"kdenlive:thumbs_format\"/>\n" +
            "  <property name=\"kdenlive:audio_rec\"/>\n" +
            "  <track hide=\"video\" producer=\"playlist2\"/>\n" +
            "  <track hide=\"video\" producer=\"playlist3\"/>\n" +
            "  <filter id=\"filter3\">\n" +
            "   <property name=\"window\">75</property>\n" +
            "   <property name=\"max_gain\">20dB</property>\n" +
            "   <property name=\"mlt_service\">volume</property>\n" +
            "   <property name=\"internal_added\">237</property>\n" +
            "   <property name=\"disable\">1</property>\n" +
            "  </filter>\n" +
            "  <filter id=\"filter4\">\n" +
            "   <property name=\"channel\">-1</property>\n" +
            "   <property name=\"mlt_service\">panner</property>\n" +
            "   <property name=\"internal_added\">237</property>\n" +
            "   <property name=\"start\">0.5</property>\n" +
            "   <property name=\"disable\">1</property>\n" +
            "  </filter>\n" +
            "  <filter id=\"filter5\">\n" +
            "   <property name=\"iec_scale\">0</property>\n" +
            "   <property name=\"mlt_service\">audiolevel</property>\n" +
            "   <property name=\"dbpeak\">1</property>\n" +
            "   <property name=\"disable\">1</property>\n" +
            "  </filter>\n" +
            " </tractor>\n" +
            " <tractor id=\"tractor2\" in=\"00:00:00.000\">\n" +
            "  <track producer=\"black_track\"/>\n" +
            "  <track producer=\"tractor0\"/>\n" +
            "  <track producer=\"tractor1\"/>\n" +
            "  <transition id=\"transition0\">\n" +
            "   <property name=\"a_track\">0</property>\n" +
            "   <property name=\"b_track\">1</property>\n" +
            "   <property name=\"mlt_service\">mix</property>\n" +
            "   <property name=\"kdenlive_id\">mix</property>\n" +
            "   <property name=\"internal_added\">237</property>\n" +
            "   <property name=\"always_active\">1</property>\n" +
            "   <property name=\"accepts_blanks\">1</property>\n" +
            "   <property name=\"sum\">1</property>\n" +
            "  </transition>\n" +
            "  <transition id=\"transition1\">\n" +
            "   <property name=\"a_track\">0</property>\n" +
            "   <property name=\"b_track\">2</property>\n" +
            "   <property name=\"mlt_service\">mix</property>\n" +
            "   <property name=\"kdenlive_id\">mix</property>\n" +
            "   <property name=\"internal_added\">237</property>\n" +
            "   <property name=\"always_active\">1</property>\n" +
            "   <property name=\"accepts_blanks\">1</property>\n" +
            "   <property name=\"sum\">1</property>\n" +
            "  </transition>\n" +
            "  <filter id=\"filter6\">\n" +
            "   <property name=\"window\">75</property>\n" +
            "   <property name=\"max_gain\">20dB</property>\n" +
            "   <property name=\"mlt_service\">volume</property>\n" +
            "   <property name=\"internal_added\">237</property>\n" +
            "   <property name=\"disable\">1</property>\n" +
            "  </filter>\n" +
            "  <filter id=\"filter7\">\n" +
            "   <property name=\"channel\">-1</property>\n" +
            "   <property name=\"mlt_service\">panner</property>\n" +
            "   <property name=\"internal_added\">237</property>\n" +
            "   <property name=\"start\">0.5</property>\n" +
            "   <property name=\"disable\">1</property>\n" +
            "  </filter>\n" +
            "  <filter id=\"filter8\">\n" +
            "   <property name=\"mlt_service\">avfilter.subtitles</property>\n" +
            "   <property name=\"internal_added\">237</property>\n" +
            "   <property name=\"av.filename\">/var/tmp/1671265183813.srt</property>\n" +
            "  </filter>\n" +
            " </tractor>\n" +
            "</mlt>\n"

    @get:JsonIgnore
    val textDemucs2track: String get() =
        "python3 -m demucs -n $DEMUCS_MODEL_NAME -d cuda --filename \"{track}-{stem}.{ext}\" --two-stems=$separatedStem -o \"$rootFolder\" \"$fileAbsolutePath\"\n" +
            "mv \"$oldNoStemNameWav\" \"$accompanimentNameWav\"" + "\n" +
            "ffmpeg -i \"$accompanimentNameWav\" -compression_level 8 \"$accompanimentNameFlac\" -y" + "\n" +
            "rm \"$accompanimentNameWav\"" + "\n" +
            "ffmpeg -i \"$vocalsNameWav\" -compression_level 8 \"$vocalsNameFlac\" -y" + "\n" +
            "rm \"$vocalsNameWav\"" + "\n"

    @get:JsonIgnore
    val textDemucs4track: String get() =
        "python3 -m demucs -n $DEMUCS_MODEL_NAME -d cuda --filename \"{track}-{stem}.{ext}\" -o \"$rootFolder\" \"$fileAbsolutePath\"\n" +
            "ffmpeg -i \"$drumsNameWav\" -compression_level 8 \"$drumsNameFlac\" -y" + "\n" +
            "rm \"$drumsNameWav\"" + "\n" +
            "ffmpeg -i \"$bassNameWav\" -compression_level 8 \"$bassNameFlac\" -y" + "\n" +
            "rm \"$bassNameWav\"" + "\n" +
            "ffmpeg -i \"$guitarsNameWav\" -compression_level 8 \"$guitarsNameFlac\" -y" + "\n" +
            "rm \"$guitarsNameWav\"" + "\n" +
            "ffmpeg -i \"$otherNameWav\" -compression_level 8 \"$otherNameFlac\" -y" + "\n" +
            "rm \"$otherNameWav\"" + "\n" +
            "ffmpeg -i \"$vocalsNameWav\" -compression_level 8 \"$vocalsNameFlac\" -y" + "\n" +
            "rm \"$vocalsNameWav\"" + "\n"

    @get:JsonIgnore
    @Suppress("unused")
    val textDemucs5track: String get() = "$textDemucs2track$textDemucs4track"

    @get:JsonIgnore
    val subsTemplate: String get() {
        val durationSubsTimecode1 = convertMillisecondsToTimecode(durationInMilliseconds).replace(".", ",")
        val durationSubsTimecode2 = convertFramesToTimecode(convertMillisecondsToFrames(durationInMilliseconds) + 1).replace(".", ",")
        return "1\n" +
            "00:00:00,000 --> 00:00:00,083\n" +
            "~[G0]\n" +
            "\n" +
            "2\n" +
            "$durationSubsTimecode1 --> ${durationSubsTimecode2}\n" +
            "//\\\\\n"
    }

    val processColorMeltLyrics: String get() = getColorToProcessTypeName(statusProcessLyrics)
    val processColorMeltKaraoke: String get() = getColorToProcessTypeName(statusProcessKaraoke)
    val processColorMeltChords: String get() = getColorToProcessTypeName(statusProcessChords)
    val processColorMeltMelody: String get() = getColorToProcessTypeName(statusProcessMelody)
    val processColorPlayerDemo: String get() = getColorToProcessTypeName(statusProcessDemo)

    @get:JsonIgnore
    val flagPlayerDemo: String get() =
        if (File(
                pathToFileRenderMp4ForVersion(com.svoemesto.karaokeapp.services.RenderVersion.DEMO),
            ).exists()
        ) {
            "✓"
        } else {
            "-"
        }

    val processColorVk: String get() = if (idVk.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorBoosty: String get() =
        if (idBoosty.isNotBlank() && idBoostyFiles.isNotBlank()) {
            "#00FF00"
        } else if (idBoosty.isNotBlank()) {
            "#00B500"
        } else {
            "#A9A9A9"
        }
    val processColorSponsr: String get() = if (idSponsr.isNotBlank()) "#00FF00" else "#A9A9A9"

    @Suppress("unused")
    val processColorBoostyFiles: String get() = if (idBoostyFiles.isNotBlank()) "#00FF00" else "#A9A9A9"

    val processColorVkLyrics: String get() = if (idVkLyrics.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorVkKaraoke: String get() = if (idVkKaraoke.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorVkChords: String get() = if (idVkChords.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorVkMelody: String get() = if (idVkMelody.isNotBlank()) "#00FF00" else "#A9A9A9"

    val processColorDzenLyrics: String get() = if (idDzenLyrics.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorDzenKaraoke: String get() = if (idDzenKaraoke.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorDzenChords: String get() = if (idDzenChords.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorDzenMelody: String get() = if (idDzenMelody.isNotBlank()) "#00FF00" else "#A9A9A9"

    val processColorTelegramLyrics: String get() =
        if (idTelegramLyrics == "-" || idTelegramKaraoke == "-") {
            "#F08080"
        } else if (idTelegramLyrics.isNotBlank()) {
            "#00FF00"
        } else {
            "#A9A9A9"
        }

    val processColorTelegramKaraoke: String get() =
        if (idTelegramLyrics == "-" || idTelegramKaraoke == "-") {
            "#F08080"
        } else if (idTelegramKaraoke.isNotBlank()) {
            "#00FF00"
        } else {
            "#A9A9A9"
        }

    val processColorTelegramChords: String get() =
        if (idTelegramChords == "-" || idTelegramChords == "-") {
            "#F08080"
        } else if (idTelegramChords.isNotBlank()) {
            "#00FF00"
        } else {
            "#A9A9A9"
        }
    val processColorTelegramMelody: String get() =
        if (idTelegramMelody == "-" || idTelegramMelody == "-") {
            "#F08080"
        } else if (idTelegramMelody.isNotBlank()) {
            "#00FF00"
        } else {
            "#A9A9A9"
        }

    val processColorPlLyrics: String get() = if (idPlLyrics.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorPlKaraoke: String get() = if (idPlKaraoke.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorPlChords: String get() = if (idPlChords.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorPlMelody: String get() = if (idPlMelody.isNotBlank()) "#00FF00" else "#A9A9A9"

    val processColorMaxLyrics: String get() = if (idMaxLyrics.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorMaxKaraoke: String get() = if (idMaxKaraoke.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorMaxChords: String get() = if (idMaxChords.isNotBlank()) "#00FF00" else "#A9A9A9"
    val processColorMaxMelody: String get() = if (idMaxMelody.isNotBlank()) "#00FF00" else "#A9A9A9"

    @get:JsonIgnore
    val haveBoostyLink: Boolean get() = idBoosty.isNotBlank()

    @get:JsonIgnore
    @Suppress("unused")
    val haveSponsrLink: Boolean get() = idSponsr.isNotBlank()

    @get:JsonIgnore
    @Suppress("unused")
    val haveBoostyFilesLink: Boolean get() = idBoostyFiles.isNotBlank()

    @get:JsonIgnore
    val haveVkGroupLink: Boolean get() = idVk.isNotBlank()

    @get:JsonIgnore
    val haveDzenLinks: Boolean get() =
        idDzenLyrics.isNotBlank() ||
            idDzenKaraoke.isNotBlank() ||
            idDzenChords.isNotBlank()

    @get:JsonIgnore
    val haveVkLinks: Boolean get() =
        idVkLyrics.isNotBlank() ||
            idVkKaraoke.isNotBlank() ||
            idVkChords.isNotBlank()

    @get:JsonIgnore
    val haveTelegramLinks: Boolean get() = idTelegramLyrics.isNotBlank() && idTelegramKaraoke.isNotBlank() && idTelegramKaraoke != "-"
    val haveMaxLinks: Boolean get() = idMaxLyrics.isNotBlank() && idMaxKaraoke.isNotBlank() && idMaxKaraoke != "-"

    @get:JsonIgnore
    val flags: String get() =
        if (haveBoostyLink &&
            haveVkGroupLink &&
            haveVkLinks &&
            haveTelegramLinks &&
            haveDzenLinks
        ) {
            ""
        } else {
            "(${if (haveBoostyLink) "b" else "-"}${if (haveVkGroupLink) "g" else "-"}${if (haveVkLinks) "v" else "-"}${if (haveTelegramLinks) "t" else "-"}${if (haveDzenLinks) "z" else "-"}) "
        }

    @get:JsonIgnore
    @Suppress("unused")
    val havePlLinks: Boolean get() =
        idPlLyrics.isNotBlank() ||
            idPlKaraoke.isNotBlank() ||
            idPlChords.isNotBlank()

    @get:JsonIgnore
    val digest: String get() =
        (if (firstSongInAlbum) "Альбом: «$album» ($year)\n\n" else "") +
            "$songName\n$linkBoosty\n" +
            "${if (idVkKaraoke.isNotBlank()) "Karaoke VK $linkVkKaraokePlay\n" else ""}${if (idTelegramKaraoke.isNotBlank() && idTelegramKaraoke != "-") "Karaoke TG $linkTelegramKaraokePlay\n" else ""}${if (idDzenKaraoke
                    .isNotBlank()
            ) {
                "Karaoke DZ $linkDzenKaraokePlay\n"
            } else {
                ""
            }}" +
            "${if (idVkLyrics.isNotBlank()) "Lyrics VK $linkVkLyricsPlay\n" else ""}${if (idTelegramLyrics.isNotBlank()) "Lyrics TG $linkTelegramLyricsPlay\n" else ""}${if (idDzenLyrics
                    .isNotBlank()
            ) {
                "Lyrics DZ $linkDzenLyricsPlay\n"
            } else {
                ""
            }}\n"

    @get:JsonIgnore
    val digestIsFull: Boolean get() =
        idVkKaraoke.isNotBlank() &&
            (idTelegramKaraoke.isNotBlank() && idTelegramKaraoke != "-") &&
            idDzenKaraoke.isNotBlank() &&
            idVkLyrics.isNotBlank() &&
            idTelegramLyrics.isNotBlank() &&
            idDzenLyrics.isNotBlank()

    @get:JsonIgnore
    var voicesForMlt: List<SongVoice> = emptyList()

    /**
     * Длительность песни по END-маркеру, мс.
     *
     * BR-080 (аудит #336, пакет PKG-S3-22): `maxOf` на пустом списке голосов бросал
     * `NoSuchElementException`, а пустой список — штатное состояние (`source_markers = "[]"`).
     * Теперь `maxOfOrNull … ?: 0` — 0 для песни без маркеров.
     */
    val songLengthMs: Long get() =
        (
            (
                sourceMarkersList.maxOfOrNull { marker ->
                    marker
                        .firstOrNull {
                            it.markertype == Markertype.SETTING.value &&
                                it.label == "END"
                        }?.time
                        ?: 0.0
                } ?: 0.0
            ) * 1000
        ).toLong()

    val endTimecode: String get() = convertMillisecondsToTimecode(songLengthMs)

    val propAudioVolumeOn: String get() {
        val prop = mutableListOf<String>()
        prop.add("00:00:00.000=0")
        prop.add("$endTimecode=0")
        return prop.joinToString(";")
    }

    val propAudioVolumeOff: String get() {
        val prop = mutableListOf<String>()
        prop.add("00:00:00.000=-100")
        prop.add("$endTimecode=-100")
        return prop.joinToString(";")
    }

    val propAudioVolumeCustom: String get() {
        val prop = mutableListOf<String>()
        prop.add("00:00:00.000=-100")
        sourceUnmute.forEach { (unMuteStart, unMuteEnd) ->
            prop.add("${convertFramesToTimecode(convertMillisecondsToFrames((unMuteStart * 1000).toLong()) - 2)}=-100")
            prop.add("${convertFramesToTimecode(convertMillisecondsToFrames((unMuteStart * 1000).toLong()))}=0")
            prop.add("${convertFramesToTimecode(convertMillisecondsToFrames((unMuteEnd * 1000).toLong()))}=0")
            prop.add("${convertFramesToTimecode(convertMillisecondsToFrames((unMuteEnd * 1000).toLong()) + 2)}=-100")
        }
        prop.add("$endTimecode=-100")
        return prop.joinToString(";")
    }

    fun getOutputFilename(
        songOutputFile: SongOutputFile,
        songVersion: SongVersion? = null,
        relative: Boolean = false,
    ): String {
        val folderName =
            when (songOutputFile) {
                SongOutputFile.PROJECT,
                SongOutputFile.SUBTITLE,
                SongOutputFile.MLT,
                SongOutputFile.RUN,
                SongOutputFile.RUNALL,
                SongOutputFile.TEXT,
                -> "done_projects"
                SongOutputFile.PICTURECHORDS -> "done_chords"
                else -> "done_files"
            }

        val fileName = "${fileName}${songVersion?.suffix ?: ""}"
        val fileNameSuffix =
            when (songOutputFile) {
                SongOutputFile.PICTURECHORDS -> " chords"
                SongOutputFile.PICTUREBOOSTY -> " boosty"
                SongOutputFile.PICTUREVK -> " VK"
                SongOutputFile.VK -> " [VK]"
                SongOutputFile.PICTUREBOOSTYTEASER -> " [boosty]"
                SongOutputFile.PICTUREBOOSTYFILES -> " [files]"
                SongOutputFile.PICTURESPONSRTEASER -> " [sponsr]"
                else -> ""
            }

        return "${if (relative) ".." else rootFolder}/$folderName/$fileName$fileNameSuffix.${songOutputFile.extension}".rightFileName()
    }

    @Suppress("unused")
    fun clone(): Song {
        val result = Song()
        result._rootFolder = this._rootFolder
        result.readonly = this.readonly
        result.fileName = this.fileName
        result.tags = this.tags
        result.firstSongInAlbum = this.firstSongInAlbum
        result.sourceText = this.sourceText
        result.resultText = this.resultText
        result.statusProcessLyrics = this.statusProcessLyrics
        result.statusProcessKaraoke = this.statusProcessKaraoke
        result.statusProcessChords = this.statusProcessChords
        result.statusProcessMelody = this.statusProcessMelody
        result.sourceMarkers = this.sourceMarkers
        result.voicesForMlt = this.voicesForMlt
        result.fields = this.fields
        return result
    }

    fun getMltProp(songVersion: SongVersion): MltProp {
        val mltProp = MltProp()

        // setSong - текущий song
        mltProp.setSong(this)

        this.voicesForMlt = getVoices(this, songVersion)

        val startSilentOffsetMs = getStartSilentOffsetMs()

        // setFrameWidthPx - ширина экрана в пикселях
        mltProp.setFrameWidthPx(Karaoke.frameWidthPx)

        // setFrameHeightPx - высота экрана в пикселях
        mltProp.setFrameHeightPx(Karaoke.frameHeightPx)

        // setSongVersion - версия (Lyrics, Karaoke и т.п.)
        mltProp.setSongVersion(songVersion)

        // setCountAudioTracks - кол-во аудиодорожек. Зависит от songVersion
        val countAudioTracks = songVersion.producers.count { it.isAudio && it != ProducerType.MAINBIN }
        mltProp.setCountAudioTracks(countAudioTracks)

        /** setCountAllTracks - кол-во треков. Треки аудио + 10 видео треков.
         V1 - BACKGROUND
         V2 - SPLASHSTART
         V3 - BOOSTY
         V4 - HORIZON
         V5 - FLASH
         V6 - PROGRESS
         V7 - VOICES
         V8 - FADERTEXT
         V9 - HEADER
         V10 - WATERMARK
         **/
        val countAllTracks = countAudioTracks + 10
        mltProp.setCountAllTracks(countAllTracks)

        // setCountVoices - кол-во голосов. Минимум 1
        val countVoices = voicesForMlt.size
        mltProp.setCountVoices(countVoices)

        // setSongCapo - лад каподастра
        // BR-080: `sourceMarkersList[0]` до этой правки падал на пустом списке голосов —
        // заменяем на явный пустой список и не разыменовываем [0].
        val markers = this.sourceMarkersList.firstOrNull() ?: emptyList()
        val capo =
            markers
                .firstOrNull { marker -> marker.markertype == Markertype.SETTING.value && marker.label.startsWith("CAPO|") }
                ?.label
                ?.split("|")
                ?.get(1)
                ?.toInt() ?: 0
        mltProp.setSongCapo(capo)

        // setSongLengthFr - длительность песни в кадрах
        val songLengthFr = convertMillisecondsToFrames(songLengthMs + startSilentOffsetMs)
        mltProp.setSongLengthFr(songLengthFr)

        // setSplashLengthMs - длительность заставки (5 секунд) в миллисекундах
        val splashLengthMs = Karaoke.timeSplashScreenLengthMs
        mltProp.setSplashLengthMs(splashLengthMs)

        // setBoostyLengthMs - длительность бусти (3 секунды) в миллисекундах
        val boostyLengthMs = Karaoke.timeBoostyLengthMs
        mltProp.setBoostyLengthMs(boostyLengthMs)

        // НЕ ИСПОЛЬЗУЕТСЯ
        // setTimelineLengthMs - длительность таймлайна в миллисекундах
        val timelineLengthMs = songLengthMs + splashLengthMs + boostyLengthMs

        // setTimelineStartTimecode - таймкод начала таймлайна
        val timelineStartTimecode = convertMillisecondsToTimecode(0L)
        mltProp.setTimelineStartTimecode(timelineStartTimecode)

        // setTimelineEndTimecode - таймкод конца таймлайна
        val timelineEndTimecode = convertMillisecondsToTimecode(timelineLengthMs)
        mltProp.setTimelineEndTimecode(timelineEndTimecode)

        // setTotalLengthFr - общая длительность в кадрах
        val totalLengthFr = convertMillisecondsToFrames(timelineLengthMs + startSilentOffsetMs)
        mltProp.setTotalLengthFr(totalLengthFr)

        // setBackgroundLengthFr - общая длительность фона в кадрах
        val backgroundLengthFr = totalLengthFr
        mltProp.setBackgroundLengthFr(backgroundLengthFr)

        // setFadeLengthMs - время затухания в миллисекундах (1 сек)
        val fadeMs = 1000L
//        mltProp.setFadeLengthMs(fadeMs)

        // setSongStartTimecode - таймкод начала песни (0)
        val songStartTimecode = convertMillisecondsToTimecode(0L)
        mltProp.setSongStartTimecode(songStartTimecode)

        // setSongEndTimecode - таймкод конца песни
        val songEndTimecode = convertMillisecondsToTimecode(songLengthMs + startSilentOffsetMs)
        mltProp.setSongEndTimecode(songEndTimecode)

        // setSongFadeInTimecode - таймкод начала фейда (fadeMs)
        val songFadeInTimecode = convertMillisecondsToTimecode(fadeMs)
        mltProp.setSongFadeInTimecode(songFadeInTimecode)

        // songFadeOutTimecode - таймкод конца фейда (за fadeMs до конца песни)
        val songFadeOutTimecode = convertMillisecondsToTimecode(songLengthMs - fadeMs + startSilentOffsetMs)
        mltProp.setSongFadeOutTimecode(songFadeOutTimecode)

        // setTotalStartTimecode - таймкод начала всего (0)
        val totalStartTimecode = convertMillisecondsToTimecode(0L)
        mltProp.setTotalStartTimecode(totalStartTimecode)

        // setTotalEndTimecode - таймкод конца всего (общая длительность)
        val totalEndTimecode = convertMillisecondsToTimecode(timelineLengthMs + startSilentOffsetMs)
        mltProp.setTotalEndTimecode(totalEndTimecode)

        // setBackgroundEndTimecode - таймкод конца фона (общая длительность)
        val backgroundEndTimecode = totalEndTimecode
        mltProp.setBackgroundEndTimecode(backgroundEndTimecode)

        // setTotalFadeInTimecode - таймкод начала фейда всего (fadeMs)
        val totalFadeInTimecode = convertMillisecondsToTimecode(fadeMs)
        mltProp.setTotalFadeInTimecode(totalFadeInTimecode)

        // setTotalFadeOutTimecode - таймкод конца фейда всего (за fadeMs до конца всего)
        val totalFadeOutTimecode = convertMillisecondsToTimecode(timelineLengthMs - fadeMs + startSilentOffsetMs)
        mltProp.setTotalFadeOutTimecode(totalFadeOutTimecode)

        // setBoostyStartTimecode - таймкод начала бусти (длина заставки)
        val boostyBlankTimecode = convertMillisecondsToTimecode(splashLengthMs)
        mltProp.setBoostyStartTimecode(boostyBlankTimecode)

        // setBoostyEndTimecode - таймкод конца бусти (длина заставки + длина бусти)
        val boostyEndTimecode = convertMillisecondsToTimecode(splashLengthMs + boostyLengthMs)
        val voiceBlankTimecode = convertMillisecondsToTimecode(splashLengthMs + boostyLengthMs + startSilentOffsetMs)
        mltProp.setBoostyEndTimecode(boostyEndTimecode)

        // setBoostyFadeInTimecode - начало фейда бусти (начало бусти + fadeMs)
        val boostyFadeInTimecode = convertMillisecondsToTimecode(splashLengthMs + fadeMs)
        mltProp.setBoostyFadeInTimecode(boostyFadeInTimecode)

        // setBoostyFadeOutTimecode - конец фейда бусти (за fadeMs до конца бусти)
        val boostyFadeOutTimecode = convertMillisecondsToTimecode(splashLengthMs + boostyLengthMs - fadeMs)
        mltProp.setBoostyFadeOutTimecode(boostyFadeOutTimecode)

        // setBoostyBlankTimecode - то же, что и setBoostyStartTimecode
        mltProp.setBoostyBlankTimecode(boostyBlankTimecode)

        // setVoiceBlankTimecode - то же, что и setBoostyEndTimecode
        mltProp.setVoiceBlankTimecode(voiceBlankTimecode)

        // setSplashStartTimecode - таймкод начала заставки (0)
        mltProp.setSplashStartTimecode(songStartTimecode)

        // setSplashEndTimecode - таймкод конца заставки (длина заставки)
        mltProp.setSplashEndTimecode(boostyBlankTimecode)

        // setSplashFadeInTimecode - таймкод начала фейда заставки (fadeMs)
        val splashFadeInTimecode = songFadeInTimecode
        mltProp.setSplashFadeInTimecode(splashFadeInTimecode)

        // setSplashFadeOutTimecode - таймкод конца фейда заставки (за fadeMs до конца заставки)
        val splashFadeOutTimecode = convertMillisecondsToTimecode(splashLengthMs - fadeMs)
        mltProp.setSplashFadeOutTimecode(splashFadeOutTimecode)

//        val offsetInAudioMs = splashLengthMs + boostyLengthMs
        val offsetInVideoMs = splashLengthMs + boostyLengthMs
        val offsetInVideoTimecode = convertMillisecondsToTimecode(offsetInVideoMs)

        mltProp.setStartSilentOffsetMs(startSilentOffsetMs)

//        val audioLengthFr = convertMillisecondsToFrames(songLengthMs)
        val argForDurationFromAudioFileMs =
            listOf(
                "ffprobe",
                "-v",
                "error",
                "-show_entries",
                "format=duration",
                "-of",
                "default=noprint_wrappers=1:nokey=1",
                fileAbsolutePath,
            )
        val durationFromAudioFileMs =
            try {
                ((runCommand(argForDurationFromAudioFileMs).toDoubleOrNull() ?: 0.0) * 1000L).toLong()
            } catch (_: Exception) {
                val message = "runCommand - Ошибка получения длительности аудиофайла для песни $fileName. Параметры вызова: $argForDurationFromAudioFileMs"
                throw RuntimeException(message)
            }
        val audioLengthFr = convertMillisecondsToFrames(durationFromAudioFileMs)
        mltProp.setAudioLengthFr(audioLengthFr)
//        val audioEndTimecode = convertMillisecondsToTimecode(songLengthMs - startSilentOffsetMs)
        val audioEndTimecode = convertMillisecondsToTimecode(songLengthMs)
        mltProp.setAudioEndTimecode(audioEndTimecode)
//        val progressSymbolHalfWidth = 0 //(getTextWidthHeightPx(Karaoke.progressSymbol, Karaoke.progressFont.font).first/2).toLong()
//        val fontNameSizePt = Integer.min(getFontSizeBySymbolWidth(1100.0 / songName.length), 80)
//        val yOffset = 0 //-5

        // setSongName - название песни
        mltProp.setSongName(songName)

        // setSongTone - тональность песни
        mltProp.setSongTone(this.key.replace(" minor", "m").replace(" major", ""))

        // setSongBpm - темп песни
        mltProp.setSongBpm(this.bpm.toString())

        // setVolume - громкость определенного аудиотрека в зависимости от songVersion
        when (songVersion) {
            SongVersion.LYRICS -> {
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIOVOCAL)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIOMUSIC)
                mltProp.setVolume(propAudioVolumeOn, ProducerType.AUDIOSONG)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIOBASS)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIODRUMS)
            }
            SongVersion.KARAOKE -> {
                mltProp.setVolume(propAudioVolumeCustom, ProducerType.AUDIOVOCAL)
                mltProp.setVolume(propAudioVolumeOn, ProducerType.AUDIOMUSIC)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIOSONG)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIOBASS)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIODRUMS)
            }
            SongVersion.CHORDS -> {
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIOVOCAL)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIOMUSIC)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIOSONG)
                mltProp.setVolume(propAudioVolumeOn, ProducerType.AUDIOBASS)
                mltProp.setVolume(propAudioVolumeOn, ProducerType.AUDIODRUMS)
            }
            SongVersion.TABS -> {
                mltProp.setVolume(propAudioVolumeCustom, ProducerType.AUDIOVOCAL)
                mltProp.setVolume(propAudioVolumeOn, ProducerType.AUDIOMUSIC)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIOSONG)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIOBASS)
                mltProp.setVolume(propAudioVolumeOff, ProducerType.AUDIODRUMS)
            }
        }

        // setFileName - имя файла в зависимости от SongOutputFile
        mltProp.setFileName(getOutputFilename(SongOutputFile.VIDEO, songVersion), SongOutputFile.VIDEO)

        // setTone - тональность песни (для HEADER)
        mltProp.setTone(key, ProducerType.HEADER)

        // setBpm - Bpm песни (для HEADER)
        mltProp.setBpm(bpm, ProducerType.HEADER)

        // setYear - Year песни (для HEADER)
        mltProp.setYear(year, ProducerType.HEADER)

        // setAuthor - Author песни (для HEADER)
        mltProp.setAuthor(author, ProducerType.HEADER)

        // setAlbum - Album песни (для HEADER)
        mltProp.setAlbum(album, ProducerType.HEADER)

        // setSongName - Название песни (для HEADER)
        mltProp.setSongName(songName, ProducerType.HEADER)

        // setPath - путь к файлу логотипа автора для песни
        mltProp.setPath(pathToFileLogoAuthor, "LogoAuthor")

        // setPath - путь к файлу логотипа альбома для песни
        mltProp.setPath(pathToFileLogoAlbum, "LogoAlbum")

        // setBase64 - base64 файла логотипа автора для песни
        mltProp.setBase64(pathToFileLogoAuthor.base64ifFileExists(), "LogoAuthor")

        // setBase64 - base64 файла логотипа альбома для песни
        mltProp.setBase64(pathToFileLogoAlbum.base64ifFileExists(), "LogoAlbum")

        // setPath - путь к файлу бусти-заставки для песни
        mltProp.setPath("/sm-karaoke/system/SPLASH.png", ProducerType.BOOSTY)

        // setBase64 - base64 файла бусти-заставки для песни
        mltProp.setBase64("/sm-karaoke/system/SPLASH.png".base64ifFileExists(), ProducerType.BOOSTY)

        // setChords
        val chords =
            voicesForMlt[0]
                .linesForMlt()
                .flatMap { line -> line.getElements(SongVersion.CHORDS) }
                .flatMap { element -> element.getSyllables() }
                .filter { syllable -> syllable.chord.isNotEmpty() }
                .toMutableList()
        mltProp.setChords(chords)

        mltProp.setRootFolder(rootFolder, "Song")
        mltProp.setLengthMs(songLengthMs, "Song")
//        mltProp.setLengthFr(songLengthFr, "Song")
//        mltProp.setLengthFr(convertMillisecondsToFrames(timelineLengthMs, Karaoke.frameFps), "Total")
        mltProp.setInOffsetVideo(offsetInVideoTimecode)

        val listOfVoices = voicesForMlt

        listOfVoices.forEachIndexed { indexVoice, voice ->
            mltProp.setCountChilds(voice.linesForMlt().size, listOf(ProducerType.LINES, indexVoice))
            mltProp.setId(ProducerType.LINES.ordinal * 1000 + indexVoice * 100, listOf(ProducerType.LINES, indexVoice))
            val key = listOf(ProducerType.LINES, indexVoice)
            if (mltProp.getUUID(key) == "") mltProp.setUUID(getStoredUuid(key), key)

            voice.linesForMlt().forEachIndexed { indexLine, line ->
                mltProp.setCountChilds(line.getElements(songVersion).size, listOf(ProducerType.ELEMENT, indexVoice, indexLine))
                mltProp.setId(
                    ProducerType.ELEMENT.ordinal * 1000 + indexVoice * 100 + indexLine * 10,
                    listOf(ProducerType.ELEMENT, indexVoice, indexLine),
                )
                var key = listOf(ProducerType.ELEMENT, indexVoice, indexLine)
                if (mltProp.getUUID(key) == "") mltProp.setUUID(getStoredUuid(key), key)

                ProducerType.ELEMENT.childs().asReversed().forEach {
                    if (it in songVersion.producers) {
                        mltProp.setCountChilds(line.getElements(songVersion).size, listOf(it, indexVoice, indexLine))
                        mltProp.setId(it.ordinal * 1000 + indexVoice * 100 + indexLine * 10, listOf(it, indexVoice, indexLine))
                        key = listOf(it, indexVoice, indexLine)
                        if (mltProp.getUUID(key) == "") mltProp.setUUID(getStoredUuid(key), key)
                    }
                }
            }

            chords.forEachIndexed { indexChord, chord ->
                val indexLine = indexChord

                mltProp.setId(
                    ProducerType.CHORDPICTURELINES.ordinal * 1000 + indexVoice * 100,
                    listOf(ProducerType.CHORDPICTURELINES, indexVoice),
                )
                val key = listOf(ProducerType.CHORDPICTURELINES, indexVoice)
                if (mltProp.getUUID(key) == "") mltProp.setUUID(getStoredUuid(key), key)

                mltProp.setId(
                    ProducerType.CHORDPICTURELINE.ordinal * 1000 + indexVoice * 100 + indexLine * 10,
                    listOf(ProducerType.CHORDPICTURELINE, indexVoice, indexLine),
                )
                val key1 = listOf(ProducerType.CHORDPICTURELINE, indexVoice, indexLine)
                if (mltProp.getUUID(key1) == "") mltProp.setUUID(getStoredUuid(key1), key1)

                mltProp.setId(
                    ProducerType.CHORDPICTUREELEMENT.ordinal * 1000 + indexVoice * 100 + indexLine * 10,
                    listOf(ProducerType.CHORDPICTUREELEMENT, indexVoice, indexLine),
                )
                val key2 = listOf(ProducerType.CHORDPICTUREELEMENT, indexVoice, indexLine)
                if (mltProp.getUUID(key2) == "") mltProp.setUUID(getStoredUuid(key2), key2)

                ProducerType.CHORDPICTUREELEMENT.childs().asReversed().forEach {
                    if (it in songVersion.producers) {
                        mltProp.setId(it.ordinal * 1000 + indexVoice * 100 + indexLine * 10, listOf(it, indexVoice, indexLine))
                        val key3 = listOf(it, indexVoice, indexLine)
                        if (mltProp.getUUID(key3) == "") mltProp.setUUID(getStoredUuid(key3), key3)
                    }
                }
            }
        }

        // Цикл по голосам для предварительной инициализации параметров
        for (voiceId in 0 until countVoices) {
            ProducerType.entries.forEach { type ->
                if (type.ids.isEmpty()) {
                    mltProp.setId(type.ordinal * 100 + voiceId * 10, listOf(type, voiceId))
                    val key = listOf(type, voiceId)
                    if (mltProp.getUUID(key) == "") mltProp.setUUID(getStoredUuid(key), key)
                } else {
                    for (childId in 0 until type.ids.size) {
                        mltProp.setId(type.ordinal * 100 + voiceId * 10 + childId * 1, listOf(type, voiceId, childId))
                        val key = listOf(type, voiceId, childId)
                        if (mltProp.getUUID(key) == "") mltProp.setUUID(getStoredUuid(key), key)
                    }
                }
            }
        }

        mltProp.setPath(audioSongFileName, listOf(ProducerType.AUDIOSONG))
        mltProp.setPath(audioMusicFileName, listOf(ProducerType.AUDIOMUSIC))
        mltProp.setPath(audioVocalFileName, listOf(ProducerType.AUDIOVOCAL))
        mltProp.setPath(audioBassFileName, listOf(ProducerType.AUDIOBASS))
        mltProp.setPath(audioDrumsFileName, listOf(ProducerType.AUDIODRUMS))

        mltProp.setEnabled(Karaoke.createAudioVocal, listOf(ProducerType.AUDIOVOCAL))
        mltProp.setEnabled(Karaoke.createAudioMusic, listOf(ProducerType.AUDIOMUSIC))
        mltProp.setEnabled(Karaoke.createAudioSong, listOf(ProducerType.AUDIOSONG))
        mltProp.setEnabled(Karaoke.createAudioBass, listOf(ProducerType.AUDIOBASS))
        mltProp.setEnabled(Karaoke.createAudioDrums, listOf(ProducerType.AUDIODRUMS))
        mltProp.setEnabled(Karaoke.createBackground, listOf(ProducerType.BACKGROUND))
        mltProp.setEnabled(Karaoke.createHorizon, listOf(ProducerType.HORIZON))
        mltProp.setEnabled(Karaoke.createProgress, listOf(ProducerType.PROGRESS))
        mltProp.setEnabled(Karaoke.createFillsSongtext, listOf(ProducerType.FILLCOLORSONGTEXT))
        mltProp.setEnabled(Karaoke.createSongtext, listOf(ProducerType.SONGTEXT))
        mltProp.setEnabled(Karaoke.createFader, listOf(ProducerType.FADERTEXT))
        mltProp.setEnabled(Karaoke.createFader, listOf(ProducerType.CHORDPICTUREFADER))
        mltProp.setEnabled(Karaoke.createHeader, listOf(ProducerType.HEADER))
        mltProp.setEnabled(Karaoke.createCounters, listOf(ProducerType.COUNTER))
        mltProp.setEnabled(Karaoke.createWatermark, listOf(ProducerType.WATERMARK))

        val quarterNoteLengthMs =
            if (bpm == 0L) {
                (60000.0 / 120.0).toLong()
            } else {
                (60000.0 / bpm).toLong()
            }
        // Находим длительность звучания 1/4 ноты в миллисекундах
        val halfNoteLengthMs = quarterNoteLengthMs * 2

        // Времена для "вспыхивания" Тут времена всех каунтеров и времена начала всех текстовых линий
        val timesForFlashSet: MutableSet<Long> = mutableSetOf()

        // Находим первый текстовый элемент, из него получаем размер шрифта
        val textElement =
            this.voicesForMlt
                .firstOrNull()
                ?.getLinesForCounters(songVersion)
                ?.firstOrNull()
                ?.textElement(songVersion)
        val fontSize = textElement?.fontSize ?: 10
        mltProp.setFontSize(fontSize)

        // Вычисляем ширину и высоту одного символа с найденным размером шрифта
        val symbolHeightPx =
            Karaoke.voices[0]
                .groups[0]
                .mltText
                .copy("0", fontSize)
                .h()
        mltProp.setSymbolHeightPx(symbolHeightPx)
        val symbolWidthPx =
            Karaoke.voices[0]
                .groups[0]
                .mltText
                .copy("0", fontSize)
                .w()

        // Позиция горизонта в пикселах по Y = половина экрана + половина высоты символа минус оффтсет (-7)
        val horizonPositionPx = ((Karaoke.frameHeightPx / 2 + symbolHeightPx.toLong() / 2) - Karaoke.horizonOffsetPx).toInt()

        mltProp.setPositionYPx(horizonPositionPx.toLong(), ProducerType.HORIZON)

        // Позиция каунтеров по Y = позиция горизонта минус высота символа
        mltProp.setPositionYPx((horizonPositionPx - symbolHeightPx).toLong(), ProducerType.COUNTER)

        val frameWPx = Karaoke.frameWidthPx
        val frameHPx = Karaoke.frameHeightPx

        for (voiceId in 0 until countVoices) {
            val voice = this.voicesForMlt[voiceId]
            // Расстояние по X в пикселях, на которое сдвинут голос относительно левого края экрана
            val deltaX = voice.longerElementPreviousVoice?.w() ?: 0
            val offsetX = Karaoke.songtextStartPositionXpx
            val currentVoiceOffset = deltaX + offsetX * (voiceId + 1)

            // Позиция каунтеров для голоса по X - посередине левого отступа
            mltProp.setPositionXPx(
                (currentVoiceOffset - offsetX + ((offsetX - symbolWidthPx) / 2).coerceAtLeast(0)).toLong(),
                listOf(ProducerType.COUNTER, voiceId),
            )

            // Добавляем в сет флешеров времена начала текстовых линий и каунтеров
            timesForFlashSet.addAll(voice.getLines().filter { it.haveTextElement(songVersion) }.map { it.lineStartMs })
            val timesForCounters = voice.getLinesForCounters(songVersion).map { it.lineStartMs }
            // Для каждого каунтера заполняем TransformProperty
            for (counter in 0..4) {
                timesForFlashSet.addAll(timesForCounters.map { it - counter * halfNoteLengthMs }.filter { it > 0 })
                val counterTimesMs = timesForCounters.map { it - counter * halfNoteLengthMs }.filter { it > 0 }
                val counterTps: MutableList<TransformProperty> = mutableListOf()
                counterTimesMs.forEach { timeMs ->
                    counterTps.add(
                        TransformProperty(
                            time = convertFramesToTimecode(convertMillisecondsToFrames(timeMs) - 2),
                            x = 0,
                            y = 0,
                            w = frameWPx,
                            h = frameHPx,
                            opacity = 0.0,
                        ),
                    )
                    counterTps.add(
                        TransformProperty(
                            time = convertMillisecondsToTimecode(timeMs),
                            x = 0,
                            y = 0,
                            w = frameWPx,
                            h = frameHPx,
                            opacity = 1.0,
                        ),
                    )
                    counterTps.add(
                        TransformProperty(
                            time =
                                convertFramesToTimecode(
                                    convertMillisecondsToFrames(timeMs + halfNoteLengthMs) - 2,
                                ),
                            x = 0,
                            y = -symbolHeightPx,
                            w = frameWPx,
                            h = frameHPx,
                            opacity = 0.0,
                        ),
                    )
                }
                mltProp.setRect(counterTps.joinToString(";") { it.toString() }, listOf(ProducerType.COUNTER, voiceId, counter))
            }
        }

        // В timesForFlashSet находятся времена начала всех текстовых линий всех голосов и времена всех каунтеров
        // Нужно преобразовать сет в лист, отсортировать, сформировать TransformProperty
        val timesForFlashList = timesForFlashSet.toList().sorted()
        val flashTps: MutableList<TransformProperty> = mutableListOf()
        timesForFlashList.forEachIndexed { index, timeMs ->
            val nextTime = if (index != timesForFlashList.size - 1) timesForFlashList[index + 1] else songLengthMs + startSilentOffsetMs
            val durationMs =
                convertFramesToMilliseconds(
                    convertMillisecondsToFrames(
                        (nextTime - timeMs).coerceAtMost(
                            1000,
                        ),
                    ) - 2,
                )
            flashTps.add(
                TransformProperty(
                    time = convertFramesToTimecode(convertMillisecondsToFrames(timeMs) - 2),
                    x = 0,
                    y = 0,
                    w = frameWPx,
                    h = frameHPx,
                    opacity = 0.0,
                ),
            )
            flashTps.add(
                TransformProperty(time = convertMillisecondsToTimecode(timeMs), x = 0, y = 0, w = frameWPx, h = frameHPx, opacity = 1.0),
            )
            flashTps.add(
                TransformProperty(
                    time = convertMillisecondsToTimecode(timeMs + durationMs),
                    x = 0,
                    y = 0,
                    w = frameWPx,
                    h = frameHPx,
                    opacity = 0.0,
                ),
            )
        }
        mltProp.setRect(flashTps.joinToString(";") { it.toString() }, listOf(ProducerType.FLASH))

        // Заполняем TransformProperty для HEADER
        // Изначально HEADER на экране. Начинать убираться вверх он должен в момент появления первого каунтера и делать это в течение 2 тактов (4 полу ноты)
        // Начинать показываться сверху в конце песни HEADER должен в момент окончания последней текстовой строки, но не позже чем за 4 такта до конца песни
        // BR-080: список времён FLASH пуст, если ни у одного голоса нет текстовых строк —
        // `[0]` падал `IndexOutOfBoundsException`; для пустого случая берём начало песни.
        val startTimeFirstCounterMs = timesForFlashList.firstOrNull() ?: 0L
        val endTimeHidingHeaderMs =
            startSilentOffsetMs +
                (
                    this.voicesForMlt.maxOfOrNull { voice ->
                        (voice.getLastTextLine(songVersion)?.lineEndMs ?: songLengthMs)
                    }
                        ?: (songLengthMs - halfNoteLengthMs * 8)
                ).coerceAtMost((songLengthMs - halfNoteLengthMs * 8))
        val propHeaderLineTps: MutableList<TransformProperty> = mutableListOf()
        propHeaderLineTps.add(
            TransformProperty(
                time = convertMillisecondsToTimecode(startTimeFirstCounterMs),
                x = 0,
                y = 0,
                w = frameWPx,
                h = frameHPx,
                opacity = 1.0,
            ),
        )
        propHeaderLineTps.add(
            TransformProperty(
                time = convertMillisecondsToTimecode(startTimeFirstCounterMs + halfNoteLengthMs * 4),
                x = 0,
                y = -592,
                w = frameWPx,
                h = frameHPx,
                opacity = 1.0,
            ),
        )
        propHeaderLineTps.add(
            TransformProperty(
                time = convertMillisecondsToTimecode(endTimeHidingHeaderMs),
                x = 0,
                y = -592,
                w = frameWPx,
                h = frameHPx,
                opacity = 1.0,
            ),
        )
        propHeaderLineTps.add(
            TransformProperty(
                time = convertMillisecondsToTimecode(endTimeHidingHeaderMs + halfNoteLengthMs * 4),
                x = 0,
                y = 0,
                w = frameWPx,
                h = frameHPx,
                opacity = 1.0,
            ),
        )
        mltProp.setRect(propHeaderLineTps.joinToString(";") { it.toString() }, listOf(ProducerType.HEADER))

        mltProp.setPath(getRandomFile(Karaoke.backgroundFolderPath, ".png"), listOf(ProducerType.BACKGROUND))

        val propProgressLineTps: MutableList<TransformProperty> = mutableListOf()
        propProgressLineTps.add(
            TransformProperty(time = convertMillisecondsToTimecode(0), x = 0, y = 0, w = frameWPx, h = frameHPx, opacity = 1.0),
        )
        propProgressLineTps.add(
            TransformProperty(
                time = convertMillisecondsToTimecode(songLengthMs + startSilentOffsetMs),
                x = frameWPx,
                y = 0,
                w = frameWPx,
                h = frameHPx,
                opacity = 1.0,
            ),
        )
        mltProp.setRect(propProgressLineTps.joinToString(";") { it.toString() }, listOf(ProducerType.PROGRESS))

        return mltProp
    }

    @Suppress("unused")
    fun getDescriptionLinks(): String {
        val result = "Все версии этой песни: ${linkSM}\n\n"

        return result
    }

    private fun getColorToProcessTypeName(statusName: String): String =
        when (statusName) {
            KaraokeProcessStatuses.CREATING.name -> "#FFDEAD"
            KaraokeProcessStatuses.WAITING.name -> "#FFFF00"
            KaraokeProcessStatuses.WORKING.name -> "#FF1493"
            KaraokeProcessStatuses.DONE.name -> "#00FFFF"
            KaraokeProcessStatuses.ERROR.name -> "#8B0000"
            else -> "#FFFFFF"
        }

    fun playLyrics() {
        if (File(pathToFileLyrics).exists()) {
            if (APP_WORK_IN_CONTAINER) {
                // BR-271: значение НЕ оборачивается в апострофы вручную — createScriptForHost
                // экранирует его сам (shellEscape) и передаёт позиционным параметром.
                val args = listOf("smplayer", pathToFileLyrics)
                createScriptForHost(args = args)
            } else {
                val args = listOf("smplayer", pathToFileLyrics)
                runCommand(args = args, ignoreErrors = true)
            }
        } else {
            println("Не найден $pathToFileLyrics")
        }
    }

    fun playKaraoke() {
        if (File(pathToFileKaraoke).exists()) {
            if (APP_WORK_IN_CONTAINER) {
                val args = listOf("smplayer", pathToFileKaraoke)
                createScriptForHost(args = args)
            } else {
                val args = listOf("smplayer", pathToFileKaraoke)
                runCommand(args = args, ignoreErrors = true)
            }
        } else {
            println("Не найден $pathToFileKaraoke")
        }
    }

    fun playRenderMp4() {
        if (File(pathToFileRenderMp4).exists()) {
            if (APP_WORK_IN_CONTAINER) {
                val args = listOf("smplayer", pathToFileRenderMp4)
                createScriptForHost(args = args)
            } else {
                val args = listOf("smplayer", pathToFileRenderMp4)
                runCommand(args = args, ignoreErrors = true)
            }
        } else {
            println("Не найден $pathToFileRenderMp4")
        }
    }

    fun playRenderMp4ForVersion(version: com.svoemesto.karaokeapp.services.RenderVersion) {
        val path = pathToFileRenderMp4ForVersion(version)
        if (File(path).exists()) {
            if (APP_WORK_IN_CONTAINER) {
                val args = listOf("smplayer", path)
                createScriptForHost(args = args)
            } else {
                val args = listOf("smplayer", path)
                runCommand(args = args, ignoreErrors = true)
            }
        } else {
            println("Не найден $path")
        }
    }

    fun playChords() {
        if (File(pathToFileChords).exists()) {
            if (APP_WORK_IN_CONTAINER) {
                val args = listOf("smplayer", pathToFileChords)
                createScriptForHost(args = args)
            } else {
                val args = listOf("smplayer", pathToFileChords)
                runCommand(args = args, ignoreErrors = true)
            }
        } else {
            println("Не найден $pathToFileChords")
        }
    }

    fun playTabs() {
        if (File(pathToFileMelody).exists()) {
            if (APP_WORK_IN_CONTAINER) {
                val args = listOf("smplayer", pathToFileMelody)
                createScriptForHost(args = args)
            } else {
                val args = listOf("smplayer", pathToFileMelody)
                runCommand(args = args, ignoreErrors = true)
            }
        } else {
            println("Не найден $pathToFileMelody")
        }
    }

    fun getSongDurationAudioMs(): Long = songLengthMs + getStartSilentOffsetMs()

    @Suppress("unused")
    fun getSongDurationAudioTimecode() = convertMillisecondsToTimecode(getSongDurationAudioMs())

    fun getSongDurationVideoMs() = getSongDurationAudioMs() + Karaoke.timeSplashScreenLengthMs + Karaoke.timeBoostyLengthMs

    @Suppress("unused")
    fun getSongDurationVideoMsTimecode() = convertMillisecondsToTimecode(getSongDurationVideoMs())

    /**
     * Тишина перед первым слогом, мс.
     *
     * BR-082 (аудит #336, пакет PKG-S3-22): раньше минимум считался по ВСЕМ голосам сразу:
     * если хотя бы один голос не содержал ни `SYLLABLES`-, ни `NOTE`-маркеров, внутренний
     * `minOf` бросал `NoSuchElementException`, его глушил общий `catch`, и функция молча
     * возвращала 5000 мс — сдвиг всей разметки относительно аудио до 5 секунд. Теперь минимум
     * по НЕПУСТЫМ голосам, пустой случай — явный 0, сбой — `WARN` с id песни.
     */
    fun getStartSilentOffsetMs(): Long {
        val firstSyllableMs =
            try {
                val firstMarkers =
                    sourceMarkersList
                        .mapNotNull { lstMarkers ->
                            lstMarkers
                                .filter { marker ->
                                    marker.markertype in
                                        listOf(Markertype.SYLLABLES.value, Markertype.NOTE.value)
                                }.minOfOrNull { it.time }
                        }.minOrNull()
                ((firstMarkers ?: 0.0) * 1000).toLong()
            } catch (e: Exception) {
                sourceMarkersLog.warn(
                    "getStartSilentOffsetMs: сбой расчёта первого слога (songId={}, файл='{}') — принят 0",
                    id,
                    fileName,
                    e,
                )
                0L
            }
        return if (firstSyllableMs > 5000L) 0L else 5000L - firstSyllableMs
    }

    // Демо-режим онлайн-плеера: "первый куплет" = текст группы 0 (по умолчанию currentGroupId=0 —
    // если в маркерах сразу идёт текст без явного SETTING GROUP|N, он уже в группе 0). Ищет
    // (начало, конец) этого куплета в потоке маркеров основного голоса (voice 0): начало — время
    // первого SYLLABLES-маркера, встреченного, пока действует группа 0; конец — первая из границ
    // ПОСЛЕ начала куплета: смена группы (SETTING GROUP|N ≠ текущей) или принудительная пустая
    // строка (ENDOFLINE без накопленных слогов, либо явный NEWLINE — та же логика разбиения на
    // строки/куплеты, что и в KaraokePlayer.js::_parseMarkers). Возвращает null, если куплет не
    // начался (нет SYLLABLES в группе 0) или граница конца не найдена — вызывающая сторона обязана
    // подставить дефолт, см. demoFragmentStartSeconds/demoFragmentEndSeconds ниже.
    //
    // ВАЖНО (фикс границ DEMO): до того как verseStart установлен (т.е. пока ни один SYLLABLES
    // ещё не пришёл), НЕ обновлять currentGroupId на SETTING|GROUP|N. Иначе первая же
    // GROUP-метка с N≠0 в начале файла блокирует установку verseStart (условие
    // `currentGroupId == 0` не выполнится) → цикл доходит до конца без возврата → fallback
    // DEMO_FRAGMENT_DEFAULT_SECONDS (60с) → на DEMO-видео показывается "почти вся песня".
    // currentGroupId начинает "реально" отслеживаться только после первого слога — и
    // последующая смена группы становится валидной границей куплета.
    //
    // Дополнительно: если явной границы (смена GROUP / NEWLINE / пустой ENDOFLINE) в маркерах
    // voice 0 нет (типичный случай для песен с простой разметкой), в качестве конца куплета
    // используется первый UNMUTE-маркер — обычно им помечается момент, когда вокал "вступает"
    // в припеве; это наилучшее приближение к границе "конец куплета → начало припева".
    private fun computeDemoVerseBounds(): Pair<Double, Double>? {
        if (sourceMarkersList.isEmpty()) return null
        val markers = sourceMarkersList[0].sortedBy { it.time }
        if (markers.isEmpty()) return null

        var currentGroupId = 0
        var openSyllablesCount = 0
        var closedLinesInVerse = 0
        var verseStart: Double? = null
        var firstUnmuteTime: Double? = null

        for (m in markers) {
            when (m.markertype) {
                Markertype.SETTING.value -> {
                    val parts = m.label.split("|")
                    if (parts.getOrNull(0) == "GROUP") {
                        val newGroupId = parts.getOrNull(1)?.toIntOrNull() ?: 0
                        if (verseStart != null && newGroupId != currentGroupId) return Pair(verseStart, m.time)
                        // Границы группы реальны только после verseStart (см. KDoc выше).
                        if (verseStart != null) currentGroupId = newGroupId
                    }
                }
                Markertype.SYLLABLES.value -> {
                    if (verseStart == null && currentGroupId == 0) verseStart = m.time
                    if (verseStart != null) openSyllablesCount++
                }
                Markertype.ENDOFLINE.value -> {
                    if (verseStart != null) {
                        if (openSyllablesCount > 0) {
                            closedLinesInVerse++
                            openSyllablesCount = 0
                        } else if (closedLinesInVerse > 0) {
                            return Pair(verseStart, m.time)
                        }
                    }
                }
                Markertype.NEWLINE.value -> {
                    if (verseStart != null) {
                        if (openSyllablesCount > 0) {
                            closedLinesInVerse++
                            openSyllablesCount = 0
                        }
                        if (closedLinesInVerse > 0) return Pair(verseStart, m.time)
                    }
                }
                Markertype.UNMUTE.value -> {
                    // Запоминаем первый UNMUTE (потенциальная граница конца куплета),
                    // даже до verseStart — на случай если явных разделителей вообще нет.
                    if (firstUnmuteTime == null) firstUnmuteTime = m.time
                }
            }
        }
        // Если verseStart установился, но до конца маркеров не встречено ни одной границы —
        // используем первый UNMUTE как наилучшее приближение к концу первого куплета.
        if (verseStart != null && firstUnmuteTime != null && firstUnmuteTime!! > verseStart) {
            return Pair(verseStart, firstUnmuteTime!!)
        }
        return null
    }

    // Итоговые границы демо-фрагмента (сек, в системе координат ИСХОДНОЙ песни — не обрезанного
    // файла): (начало куплета − DEMO_FRAGMENT_LEAD_IN_SECONDS, с фейд-ином аудио на этом отступе) …
    // (конец куплета). Если куплет не определён надёжно (не найден либо подозрительно короткий,
    // см. DEMO_FRAGMENT_MIN_SECONDS) — фолбэк: первые DEMO_FRAGMENT_DEFAULT_SECONDS с начала песни,
    // без отступа (отступать не от чего) и без фейд-ина. Конец никогда не длиннее самой песни.
    //
    // INSTRUMENTAL/POETRY: маркеры-based "первый куплет" не применим (плеер их вообще не
    // обрабатывает для этих типов, см. KaraokePlayer.js) — фрагмент считается чисто по
    // длительности: первые 30с, если песня длиннее 60с, иначе первая половина песни. Без отступа
    // и без фейд-ина (фрагмент всегда с начала песни).
    // Длительность здесь нельзя брать из songLengthMs — оно вычисляется из маркера SETTING END,
    // а у INSTRUMENTAL/POETRY зачастую вообще нет маркеров (нет текста), из-за чего songLengthMs
    // получался 0 и демо-фрагмент схлопывался в 1 секунду. `ms` — реальная длительность аудиофайла
    // (ffprobe, кешируется в БД), не зависящая от разметки.
    @get:JsonIgnore
    private val demoFragmentBounds: Triple<Double, Double, Double> get() {
        val songLengthSeconds = songLengthMs / 1000.0
        if (songType != SongType.SONG) {
            val realLengthSeconds = (if (songLengthMs > 0) songLengthMs else ms) / 1000.0
            val fragmentEnd =
                (if (realLengthSeconds > 60.0) 30.0 else realLengthSeconds * 0.5)
                    .coerceAtLeast(1.0)
                    .coerceAtMost(realLengthSeconds.coerceAtLeast(1.0))
            return Triple(0.0, fragmentEnd, 0.0)
        }
        val bounds = computeDemoVerseBounds()
        if (bounds == null || (bounds.second - bounds.first) < DEMO_FRAGMENT_MIN_SECONDS) {
            val fallbackEnd =
                (
                    if (songLengthSeconds >
                        0
                    ) {
                        DEMO_FRAGMENT_DEFAULT_SECONDS.coerceAtMost(songLengthSeconds)
                    } else {
                        DEMO_FRAGMENT_DEFAULT_SECONDS
                    }
                ).coerceAtLeast(1.0)
            return Triple(0.0, fallbackEnd, 0.0)
        }
        val (verseStart, verseEnd) = bounds
        val fragmentStart = (verseStart - DEMO_FRAGMENT_LEAD_IN_SECONDS).coerceAtLeast(0.0)
        val fadeInSeconds = verseStart - fragmentStart
        val fragmentEnd =
            (if (songLengthSeconds > 0) verseEnd.coerceAtMost(songLengthSeconds) else verseEnd)
                .coerceAtLeast(fragmentStart + 1.0)
        return Triple(fragmentStart, fragmentEnd, fadeInSeconds)
    }

    @get:JsonIgnore
    val demoFragmentStartSeconds: Double get() = demoFragmentBounds.first

    @get:JsonIgnore
    val demoFragmentEndSeconds: Double get() = demoFragmentBounds.second

    // Сколько секунд в начале обрезанного демо-фрагмента — реально существующий "разгон" перед
    // куплетом (≤ DEMO_FRAGMENT_LEAD_IN_SECONDS — короче, если куплет и так начинается рано в песне):
    // клиент растягивает fade-in аудио ровно на этот отрезок (см. KaraokePlayer.js).
    @get:JsonIgnore
    val demoFragmentFadeInSeconds: Double get() = demoFragmentBounds.third

    fun getSourceMarkers(voice: Int): List<SourceMarker> =
        if (sourceMarkersList.size > voice) {
            sourceMarkersList[voice]
        } else {
            emptyList()
        }

    fun setSourceMarkers(
        voice: Int,
        markers: List<SourceMarker>,
    ) {
        if (sourceMarkersList.size < voice) return
        if (sourceMarkersList.size == voice) {
            val lst = sourceMarkersList.toMutableList()
            lst.add(markers)
            sourceMarkers = Json.encodeToString(lst)
            resultText = getText()
            formattedTextSong = getTextFormatted()
            formattedTextTabs = getFormattedNotes()
            formattedTextChords = getFormattedChords()
            // specs/299-song-fields-overwrite-race-condition (FR-016): `this` мог жить в памяти долго
            // (например, цикл апрува задания редактора с записью .srt файлов между голосами).
            // Параллельный KEY_BPM_FROM_FILE / DEMUCS2 мог успеть обновить key/bpm/URL'ы стемов.
            // saveToDbLocked() делает reload под блокировкой SELECT ... FOR NO KEY UPDATE и
            // сохраняет diff в той же транзакции — гарантирует атомарность.
            saveToDbLocked()
            return
        }
        if (voice >= 0 && voice < sourceMarkersList.size) {
            val lst = sourceMarkersList.toMutableList()
            lst[voice] = markers
            sourceMarkers = Json.encodeToString(lst)
            resultText = getText()
            formattedTextSong = getTextFormatted()
            formattedTextTabs = getFormattedNotes()
            formattedTextChords = getFormattedChords()
            // specs/299-song-fields-overwrite-race-condition (FR-016): см. комментарий выше.
            saveToDbLocked()
            return
        }
    }

    fun getSourceText(voice: Int): String =
        if (sourceTextList.size > voice) {
            sourceTextList[voice].replace("\\n", "\n").replace("\"", "")
        } else {
            ""
        }

    fun setSourceText(
        voice: Int,
        text: String,
    ) {
        if (sourceTextList.size < voice) return
        if (sourceTextList.size == voice) {
            val lst = sourceTextList.toMutableList()
            lst.add(text)
            sourceText = Json.encodeToString(lst)
            // specs/299-song-fields-overwrite-race-condition (FR-016): см. setSourceMarkers.
            saveToDbLocked()
            return
        }
        if (voice >= 0 && voice < sourceTextList.size) {
            val lst = sourceTextList.toMutableList()
            lst[voice] = text
            sourceText = Json.encodeToString(lst)
            // specs/299-song-fields-overwrite-race-condition (FR-016): см. setSourceMarkers.
            saveToDbLocked()
            return
        }
    }

    // Обрезает список голосов (sourceMarkersList/sourceTextList) до count элементов — единственный
    // способ УДАЛИТЬ голос(а): setSourceMarkers/setSourceText умеют только обновить существующий
    // или добавить в конец, укоротить список они не могут. Используется онлайн-редактором (сайт),
    // когда пользователь удаляет последний(е) голос(а) из своего черновика перед апрувом.
    // Не трогает count>=текущего размера — тогда обрезать нечего.
    fun truncateVoicesTo(count: Int) {
        if (count < 0) return
        val markersLst = sourceMarkersList
        if (markersLst.size > count) {
            sourceMarkers = Json.encodeToString(markersLst.take(count))
            resultText = getText()
            formattedTextSong = getTextFormatted()
            formattedTextTabs = getFormattedNotes()
            formattedTextChords = getFormattedChords()
        }
        val textsLst = sourceTextList
        if (textsLst.size > count) {
            sourceText = Json.encodeToString(textsLst.take(count))
        }
        if (markersLst.size > count || textsLst.size > count) {
            // specs/357-folder-import-overwrite (FR-140): объект `song` мог жить долго в цикле
            // setSourceMarkers/setSourceText (вызывается после цикла по голосам). Параллельный
            // SongEdit мог успеть обновить поля. saveToDbLocked() защищает от перезатирания.
            saveToDbLocked()
        }
    }

    /**
     * Записывает текст и маркеры одного голоса **одним** сохранением
     * (specs/547-drop-empty-song-voices, research R4).
     *
     * Зачем не два вызова [setSourceMarkers] + [setSourceText]: каждый из них сохраняет песню
     * сразу, а нормализация пустых голосов выполняется внутри `saveToDb()`. После удаления
     * пустого голоса второй вызов `setSourceText` попал бы в ветку «дописать в конец» и вернул
     * бы пустой голос обратно уже в `source_text` — списки текстов и маркеров разошлись бы.
     *
     * @param voice индекс голоса с нуля; если равен числу голосов — голос добавляется
     * @param text текст голоса (может быть пустым)
     * @param markers маркеры голоса (может быть пустым списком)
     *
     * @see knowledge/product/features/drop-empty-song-voices.md
     */
    fun setSourceTextAndMarkers(
        voice: Int,
        text: String,
        markers: List<SourceMarker>,
    ) {
        if (voice < 0) return

        val markersLst = sourceMarkersList.toMutableList()
        val textsLst = sourceTextList.toMutableList()
        while (markersLst.size <= voice) markersLst.add(emptyList())
        while (textsLst.size <= voice) textsLst.add("")
        markersLst[voice] = markers
        textsLst[voice] = text
        sourceMarkers = Json.encodeToString(markersLst)
        sourceText = Json.encodeToString(textsLst)

        resultText = getText()
        formattedTextSong = getTextFormatted()
        formattedTextTabs = getFormattedNotes()
        formattedTextChords = getFormattedChords()

        // specs/547: saveToDbLocked() защищает от перезатирания параллельной правки (specs/299)
        // и запускает нормализацию голосов внутри saveToDb().
        saveToDbLocked()
    }

    /**
     * Заменяет **весь** набор голосов песни одним сохранением
     * (specs/547-drop-empty-song-voices, T008).
     *
     * Нужен применению черновика онлайн-редактора: цикл `setSourceMarkers` по голосам писал бы
     * каждый голос отдельным сохранением, а нормализация удаляла бы пустой средний голос прямо
     * внутри цикла — следующие голоса легли бы не на свои индексы.
     *
     * @param markers маркеры по голосам — первичный список, задаёт число голосов
     * @param texts тексты по голосам; недостающие дополняются пустой строкой
     *
     * @see knowledge/product/features/drop-empty-song-voices.md
     */
    fun setAllVoices(
        markers: List<List<SourceMarker>>,
        texts: List<String>,
    ) {
        if (markers.isEmpty()) return

        val normalizedMarkers = markers
        val normalizedTexts = markers.indices.map { texts.getOrNull(it).orEmpty() }
        sourceMarkers = Json.encodeToString(normalizedMarkers)
        sourceText = Json.encodeToString(normalizedTexts)

        resultText = getText()
        formattedTextSong = getTextFormatted()
        formattedTextTabs = getFormattedNotes()
        formattedTextChords = getFormattedChords()

        saveToDbLocked()
    }

    /**
     * Нормализация голосов перед сохранением (specs/547-drop-empty-song-voices, T009).
     *
     * Удаляет пустые голоса с индексом больше нуля (текст пуст И маркеров нет), пересчитывает
     * производные тексты и запоминает результат в [lastVoiceNormalization].
     *
     * Гард (research R3): песня, загруженная с `withoutMarkersAndText = true`, не содержит полей
     * голосов в `fields` — нормализация такой песни записала бы пустой текст в БД.
     *
     * Fail-safe (FR-012): нечитаемые данные голосов — нормализация пропускается, сохранение
     * продолжается обычным путём, факт пишется в лог.
     *
     * BR-103: нормализация применяется к **объединённому** набору голосов (результат
     * трёхстороннего слияния, см. [applyVoiceMerge]), а не к устаревшему снимку объекта.
     *
     * @see knowledge/product/features/drop-empty-song-voices.md
     */
    private fun normalizeVoicesBeforeSave() {
        lastVoiceNormalization = null
        val rawMarkers = fields[SongField.SOURCE_MARKERS]
        val rawTexts = fields[SongField.SOURCE_TEXT]
        if (!canNormalize(hasMarkersField = rawMarkers != null, hasTextField = rawTexts != null)) return

        val markers = parseVoiceMarkers(rawMarkers)
        val texts = parseVoiceTexts(rawTexts)
        if (markers == null || texts == null) {
            voiceNormalizeLog.warn("song.voices.normalize_skipped: songId=$id reason=parse_failed")
            return
        }

        val normalization = normalizeVoices(texts, markers)
        if (!normalization.changed) return

        applyVoiceNormalization(normalization)
    }

    /**
     * Применение результата нормализации голосов: запись полей, пересчёт производных текстов,
     * запоминание результата (BR-103 — вынесено из [normalizeVoicesBeforeSave], чтобы тем же
     * кодом нормализовался ОБЪЕДИНЁННЫЙ набор голосов).
     */
    private fun applyVoiceNormalization(normalization: VoiceNormalization) {
        fields[SongField.SOURCE_MARKERS] = Json.encodeToString(normalization.markers)
        fields[SongField.SOURCE_TEXT] = Json.encodeToString(normalization.texts)
        // Производные тексты — только при фактическом удалении (редкое событие, research R6).
        resultText = getText()
        formattedTextSong = getTextFormatted()
        formattedTextTabs = getFormattedNotes()
        formattedTextChords = getFormattedChords()
        lastVoiceNormalization = normalization
        voiceNormalizeLog.warn(
            "song.voices.normalized: songId=$id removed=${normalization.removedIndices.joinToString(",")} count=${normalization.count}",
        )
    }

    /**
     * Снимок голосов, прочитанный из БД при загрузке песни (BR-103).
     *
     * Позволяет отличить «объект изменил голоса» от «объект несёт устаревший снимок»:
     * без снимка фоновая задача, загрузившая песню ДО правки редактора, при сохранении
     * записывала свой устаревший набор голосов — и голос, добавленный редактором, исчезал.
     */
    private var loadedVoicesSnapshot: Pair<String, String>? = null

    /**
     * Признак «голоса заменены явно» (BR-103) — копирование полей из другой песни
     * ([copyFieldsFromAnother]). Такой набор голосов пишется как есть: слияние с БД здесь
     * не применяется, потому что решение «заменить» принято вызывающим осознанно.
     */
    private var voiceFieldsExplicitlyReplaced = false

    /**
     * Текущие значения полей голосов (`source_text`, `source_markers`) или `null`, если поля
     * не загружены (песня из списка с `withoutMarkersAndText = true`).
     */
    internal fun voiceFieldsRaw(): Pair<String, String>? {
        val text = fields[SongField.SOURCE_TEXT] ?: return null
        val markers = fields[SongField.SOURCE_MARKERS] ?: return null
        return text to markers
    }

    /**
     * Запомнить снимок голосов, прочитанных из БД (BR-103). Вызывается при загрузке песни.
     */
    internal fun rememberLoadedVoices() {
        loadedVoicesSnapshot = voiceFieldsRaw()
    }

    /**
     * Трёхстороннее слияние голосов (BR-103).
     *
     * @param base снимок голосов на момент загрузки объекта
     * @param mine текущие значения объекта (до нормализации)
     * @param theirs свежие значения из БД
     * @return объединённые значения (`source_text`, `source_markers`)
     */
    internal fun mergeVoiceFields(
        base: Pair<String, String>,
        mine: Pair<String, String>,
        theirs: Pair<String, String>,
    ): Pair<String, String> {
        val baseTexts = parseVoiceTexts(base.first) ?: return mine
        val baseMarkers = parseVoiceMarkers(base.second) ?: return mine
        val mineTexts = parseVoiceTexts(mine.first) ?: return mine
        val mineMarkers = parseVoiceMarkers(mine.second) ?: return mine
        val theirsTexts = parseVoiceTexts(theirs.first) ?: return mine
        val theirsMarkers = parseVoiceMarkers(theirs.second) ?: return mine

        val size = maxOf(mineTexts.size, theirsTexts.size)
        val mergedTexts = mutableListOf<String>()
        val mergedMarkers = mutableListOf<List<SourceMarker>>()
        for (i in 0 until size) {
            val mineText = mineTexts.getOrNull(i)
            val mineMarker = mineMarkers.getOrNull(i)
            val baseText = baseTexts.getOrNull(i)
            val baseMarker = baseMarkers.getOrNull(i)
            val mineAbsent = mineText == null && mineMarker == null
            val baseAbsent = baseText == null && baseMarker == null
            if (mineAbsent && !baseAbsent) continue // этот объект удалил голос — удаление приоритетно
            if (mineText == baseText && mineMarker == baseMarker) {
                // Объект этот голос не трогал — берём версию из БД (это может быть голос,
                // добавленный редактором параллельно).
                val theirText = theirsTexts.getOrNull(i)
                val theirMarker = theirsMarkers.getOrNull(i)
                if (theirText == null && theirMarker == null) continue
                mergedTexts.add(theirText.orEmpty())
                mergedMarkers.add(theirMarker.orEmpty())
            } else {
                if (mineAbsent) continue
                mergedTexts.add(mineText.orEmpty())
                mergedMarkers.add(mineMarker.orEmpty())
            }
        }
        return Json.encodeToString(mergedTexts) to Json.encodeToString(mergedMarkers)
    }

    /**
     * Применение трёхстороннего слияния голосов перед вычислением diff (BR-103).
     *
     * Сценарий дефекта: фоновый процесс держит объект песни, загруженный ДО того, как редактор
     * добавил голос. Раньше `normalizeVoicesBeforeSave()` нормализовала УСТАРЕВШИЙ снимок, а
     * diff (против свежей строки) записывал его — добавленный редактором голос исчезал.
     *
     * Теперь:
     * - если объект голоса НЕ менял (значения совпадают со снимком загрузки) — берётся
     *   свежая версия из БД (голос редактора сохраняется);
     * - если объект голоса менял — выполняется слияние по голосам ([mergeVoiceFields]):
     *   изменённые этим объектом голоса приоритетны, не тронутые — из БД.
     */
    private fun applyVoiceMerge(
        savedSong: Song?,
        mine: Pair<String, String>?,
    ) {
        if (voiceFieldsExplicitlyReplaced) return
        val base = loadedVoicesSnapshot ?: return
        val mineValues = mine ?: return
        val theirs = savedSong?.voiceFieldsRaw() ?: return
        if (base == mineValues) {
            // Голоса не менялись — оставляем свежую версию из БД.
            fields[SongField.SOURCE_TEXT] = theirs.first
            fields[SongField.SOURCE_MARKERS] = theirs.second
            return
        }
        val merged = mergeVoiceFields(base = base, mine = mineValues, theirs = theirs)
        fields[SongField.SOURCE_TEXT] = merged.first
        fields[SongField.SOURCE_MARKERS] = merged.second
    }

    fun setIndexTabsVariant(ind: Int) {
        fields[SongField.INDEX_TABS_VARIANT] = ind.toString()
        saveToDb()
    }

    fun getSourceSyllables(voice: Int): List<String> =
        if (sourceSyllablesList.size > voice) {
            sourceSyllablesList[voice]
        } else {
            emptyList()
        }

    // По текстовой ноте возвращает массив "номер струны - номер лада"
    fun getStrings(note: String): List<GuitarStringLad> {
        val result: MutableList<GuitarStringLad> = mutableListOf()
        val guitar =
            listOf(
                listOf(
                    "E|4",
                    "F|4",
                    "F#|4",
                    "G|4",
                    "G#|4",
                    "A|4",
                    "A#|4",
                    "B|4",
                    "C|5",
                    "C#|5",
                    "D|5",
                    "D#|5",
                    "E|5",
                    "F|5",
                    "F#|5",
                    "G|5",
                    "G#|5",
                    "A|5",
                    "A#|5",
                    "B|5",
                    "C|6",
                ),
                listOf(
                    "B|3",
                    "C|4",
                    "C#|4",
                    "D|4",
                    "D#|4",
                    "E|4",
                    "F|4",
                    "F#|4",
                    "G|4",
                    "G#|4",
                    "A|4",
                    "A#|4",
                    "B|4",
                    "C|5",
                    "C#|5",
                    "D|5",
                    "D#|5",
                    "E|5",
                    "F|5",
                    "F#|5",
                    "G|5",
                ),
                listOf(
                    "G|3",
                    "G#|3",
                    "A|3",
                    "A#|3",
                    "B|3",
                    "C|4",
                    "C#|4",
                    "D|4",
                    "D#|4",
                    "E|4",
                    "F|4",
                    "F#|4",
                    "G|4",
                    "G#|4",
                    "A|4",
                    "A#|4",
                    "B|4",
                    "C|5",
                    "C#|5",
                    "D|5",
                    "D#|5",
                ),
                listOf(
                    "D|3",
                    "D#|3",
                    "E|3",
                    "F|3",
                    "F#|3",
                    "G|3",
                    "G#|3",
                    "A|3",
                    "A#|3",
                    "B|3",
                    "C|4",
                    "C#|4",
                    "D|4",
                    "D#|4",
                    "E|4",
                    "F|4",
                    "F#|4",
                    "G|4",
                    "G#|4",
                    "A|4",
                    "A#|4",
                ),
                listOf(
                    "A|2",
                    "A#|2",
                    "B|2",
                    "C|3",
                    "C#|3",
                    "D|3",
                    "D#|3",
                    "E|3",
                    "F|3",
                    "F#|3",
                    "G|3",
                    "G#|3",
                    "A|3",
                    "A#|3",
                    "B|3",
                    "C|4",
                    "C#|4",
                    "D|4",
                    "D#|4",
                    "E|4",
                    "F|4",
                ),
                listOf(
                    "E|2",
                    "F|2",
                    "F#|2",
                    "G|2",
                    "G#|2",
                    "A|2",
                    "A#|2",
                    "B|2",
                    "C|3",
                    "C#|3",
                    "D|3",
                    "D#|3",
                    "E|3",
                    "F|3",
                    "F#|3",
                    "G|3",
                    "G#|3",
                    "A|3",
                    "A#|3",
                    "B|3",
                    "C|4",
                ),
            )
        guitar.forEachIndexed { indexString, string ->
            string.forEachIndexed stringLoop@{ lad, noteInLad ->
                if (noteInLad == note) {
                    result.add(GuitarStringLad(string = indexString, lad = lad))
                    return@stringLoop
                }
            }
        }
        return result
    }

    data class GuitarStringLad(
        val string: Int,
        val lad: Int,
    )

    data class DiffGuitarStringLad(
        val diff: Int,
        val guitarStringLad: GuitarStringLad,
    )

    data class ListDiffGuitarStringLadDiff(
        val listDiffGuitarStringLad: List<DiffGuitarStringLad>,
        val diff: Int,
    )

    /**
     * Разбор зафиксированной пользователем аппликатуры `stringLad` (`"5|3"`), BR-081.
     *
     * @return `null`, если значение невалидно (нет разделителя, не число, струна вне 0..5
     *   или отрицательный лад) — вызывающий падает обратно на автоматический подбор строя.
     */

    /**
     * Безопасный индекс варианта строя (BR-077, аудит #336, пакет PKG-S3-22).
     *
     * Было `size.coerceAtMost(index)` — при `index >= size` возвращался `size`, то есть на
     * единицу больше последнего валидного индекса → `IndexOutOfBoundsException` на следующей
     * строке. Теперь `coerceIn(0, size - 1)`, а для пустого списка — 0.
     */
    internal fun clampTabsVariantIndex(
        index: Int,
        size: Int,
    ): Int = if (size <= 0) 0 else index.coerceIn(0, size - 1)

    internal fun parseLockedStringLad(raw: String): GuitarStringLad? {
        val parts = raw.split("|")
        if (parts.size != 2) {
            sourceMarkersLog.warn("parseLockedStringLad: ожидался формат 'струна|лад', получено '{}' (songId={})", raw, id)
            return null
        }
        val string = parts[0].trim().toIntOrNull()
        val lad = parts[1].trim().toIntOrNull()
        if (string == null || lad == null || string !in 0..5 || lad < 0) {
            sourceMarkersLog.warn(
                "parseLockedStringLad: невалидная аппликатура '{}' (струна={}, лад={}, songId={}) — автоподбор",
                raw,
                string,
                lad,
                id,
            )
            return null
        }
        return GuitarStringLad(string = string, lad = lad)
    }

    /**
     * Варианты аппликатур (строй/лад) для всех нот голоса [voice].
     *
     * BR-076 (аудит #336, пакет PKG-S3-22): раньше `sourceMarkersList[voice]` брался без проверки
     * размера (`IndexOutOfBoundsException` при несуществующем голосе), а `variants.minOf { … }`
     * падал `NoSuchElementException`, когда ни одна нота не нашлась в таблицах струн (пустой
     * `variants`). Теперь: несуществующий голос — пустой результат, пустые варианты — пустой
     * список (как уже было для пустых `markersNotes`).
     */
    fun getStringsForAllNotesInSong(voice: Int): List<List<DiffGuitarStringLad>> {
        if (voice !in sourceMarkersList.indices) {
            sourceMarkersLog.warn(
                "getStringsForAllNotesInSong: голос {} отсутствует (songId={}, голосов={}) — пустой результат",
                voice,
                id,
                sourceMarkersList.size,
            )
            return emptyList()
        }
        val markersNotes = this.sourceMarkersList[voice].filter { it.note != "" }.map { it.note }
        if (markersNotes.isEmpty()) return emptyList()
        val notes = markersNotes.toSet().toList() // Уникальный список нот в песне
        val notesAndStringsArray: MutableMap<String, List<GuitarStringLad>> = mutableMapOf()
        notes.forEach { note ->
            notesAndStringsArray[note] = getStrings(note)
        }
        val variants: MutableList<ListDiffGuitarStringLadDiff> = mutableListOf()

        for (lad in 0 until 20) {
            var minLad = 20
            var maxLad = 0
            val variant: MutableList<DiffGuitarStringLad> = mutableListOf()
            var isBadLad = false
            markersNotes.forEach markersLoop@{ note ->

                val stringsForNote = notesAndStringsArray[note]!!
                val tmpArray =
                    stringsForNote
                        .filter { it.lad >= lad }
                        .map { DiffGuitarStringLad(diff = abs(it.lad - lad), guitarStringLad = it) }
                if (tmpArray.isNotEmpty()) {
                    var minDiffIndex = 0
                    var minDiff = tmpArray[minDiffIndex].diff
                    tmpArray.forEachIndexed { index, diffGuitarStringLad ->
                        if (minDiff > diffGuitarStringLad.diff) {
                            minDiffIndex = index
                            minDiff = diffGuitarStringLad.diff
                        }
                    }
                    if (minLad > tmpArray[minDiffIndex].guitarStringLad.lad) {
                        minLad = tmpArray[minDiffIndex].guitarStringLad.lad
                    }
                    if (maxLad < tmpArray[minDiffIndex].guitarStringLad.lad) {
                        maxLad = tmpArray[minDiffIndex].guitarStringLad.lad
                    }
                    variant.add(tmpArray[minDiffIndex])
                } else {
                    isBadLad = true
                    return@markersLoop
                }
            }
            if (variant.isNotEmpty() && !isBadLad) {
                variants.add(ListDiffGuitarStringLadDiff(listDiffGuitarStringLad = variant, diff = abs(maxLad - minLad)))
            }
        }

        // BR-076: `variants` пуст, если ни одна нота песни не нашлась в таблицах струн —
        // `minOf` падал `NoSuchElementException`; пустой результат для UI осмысленнее.
        if (variants.isEmpty()) {
            sourceMarkersLog.warn(
                "getStringsForAllNotesInSong: нет ни одного варианта аппликатуры (songId={}, голос={}, нот={})",
                id,
                voice,
                markersNotes.size,
            )
            return emptyList()
        }
        val minDiffLad = variants.minOf { it.diff }
        return variants.filter { it.diff == minDiffLad }.map { it.listDiffGuitarStringLad }
    }

    fun getFormattedChords(): String {
        val resultArray: MutableList<String> = mutableListOf()
        for (voice in 0 until countVoices) {
            val markers = this.sourceMarkersList[voice]
            val hasChords = markers.any { it.chord.isNotEmpty() }

            if (hasChords) {
                val br = """<br>"""

                val spanStyleCapo = """<span style="color: #FFFF00; font-family: monospace; font-size: 15px; font-style: normal; font-weight: bolder;">"""
                val spanStyleChord = """<span style="color: #00BFFF; font-family: monospace; font-size: 15px; font-style: normal; font-weight: bolder;">"""
                val spanStyleText = """<span style="color: #FFFFFF; font-family: monospace; font-size: 15px; font-style: normal; font-weight: bolder;">"""
                val spanEnd = """</span>"""

                var result = ""
                var wasBr = true
                var lineChords = ""
                var lineChordsIsEmpty = true
                var lineText = ""
                var slide = 0
                val capo =
                    markers
                        .firstOrNull { marker -> marker.markertype == Markertype.SETTING.value && marker.label.startsWith("CAPO|") }
                        ?.label
                        ?.split("|")
                        ?.get(1)
                        ?.toInt() ?: 0

                if (capo > 0) {
                    val originalNote = key.replace(" minor", "").replace(" major", "")
                    val originalMinor = if (key.endsWith(" minor")) "m" else ""
                    val originalKey = originalNote + originalMinor
                    val newKey = getTransposingChord(originalKey, capo)

                    // BR-086 (аудит #336, пакет PKG-S3-22): HTML собирается конкатенацией, и
                    // `originalKey`/`newKey` (из поля `key` редактора) попадали в разметку БЕЗ
                    // экранирования. Сейчас путь инъекции закрыт случайно (падение
                    // `getTransposingChord`), но после «мягкой» починки парсера нота — прямой
                    // stored XSS в `v-html` публичной страницы. Экранируем всё интерполируемое.
                    val capoSafe = capo.toString().escapeHtml()
                    val originalKeySafe = originalKey.escapeHtml()
                    val newKeySafe = newKey.escapeHtml()
                    var lineCapo = spanStyleCapo + "Каподастр на $capoSafe-м ладу" + spanEnd + br
                    lineCapo += spanStyleCapo + "Оригинальная тональность: $originalKeySafe" + spanEnd + br
                    lineCapo += spanStyleCapo + "Аккорды для тональности: $newKeySafe" + spanEnd + br
                    result += lineCapo + br
                }
                markers.forEach { marker ->
                    when (marker.markertype) {
                        Markertype.SETTING.value -> {
                            if (marker.label.startsWith("GROUP|")) {
                                if (!lineChordsIsEmpty) result += lineChords + br
                                result += lineText + br
                                lineChordsIsEmpty = true
                                lineChords = ""
                                lineText = ""
                                wasBr = true
                            }
                        }
                        Markertype.ENDOFLINE.value,
                        Markertype.EOL_NOTE.value,
                        Markertype.EOL_CHORD.value,
                        Markertype.NEWLINE_NOTE.value,
                        Markertype.NEWLINE.value,
                        -> {
                            if (!lineChordsIsEmpty) result += lineChords + br
                            result += lineText + br
                            lineChordsIsEmpty = true
                            lineChords = ""
                            lineText = ""
                            wasBr = true
                        }

                        Markertype.SYLLABLES.value, Markertype.CHORD.value -> {
                            var txt = ""
                            var txtHtml = ""

                            if (marker.markertype == Markertype.CHORD.value) {
                                if (marker.label.isBlank() || marker.label == marker.chord) {
                                    txt = "♪  "
                                    txtHtml = "♪&nbsp;&nbsp;"
                                } else {
                                    txt = marker.label
                                    txtHtml = txt.escapeHtml().replace(" ", "&nbsp;")
                                }
                            } else if (marker.markertype == Markertype.SYLLABLES.value) {
                                // Если в маркере не пустой лейбл (т.е. Есть слог)
                                if (marker.label.isNotEmpty()) {
                                    txt = marker.label.replace("_", " ") // Заменяем подчеркивания на пробелы
                                    txtHtml = marker.label.escapeHtml().replace("_", "&nbsp;")
                                    // Если был перенос строки - инициализируем новые переменны (3 пробела + слог)
                                    if (wasBr) {
                                        txt = "   " + txt.uppercaseFirstLetter()
                                        txtHtml =
                                            "&nbsp;&nbsp;&nbsp;" +
                                            marker.label
                                                .escapeHtml()
                                                .uppercaseFirstLetter()
                                                .replace("_", "&nbsp;")
                                    }
                                } else {
                                    if (marker.markertype == Markertype.CHORD.value) {
                                        // Если в маркере пустой лейбл - пробел в тексте
                                        txt = " "
                                        txtHtml = "&nbsp;"
                                    }
                                }
                            }

                            var chord: String
                            var chordHtml: String

                            // Если в маркере есть аккорд
                            if (marker.chord.isNotEmpty()) {
                                // Находим аккорд
                                lineChordsIsEmpty = false

                                val (musicChord, musicNote) = MusicChord.getChordNote(marker.chord)
                                if (musicChord == null || musicNote == null) {
                                    // BR-071 (аудит #336, пакет PKG-S2-10): аккорд вне
                                    // справочника MusicChord (N.C., C/H, Cadd11, опечатка)
                                    // раньше давал NPE и ронял сохранение голоса (500).
                                    // Неизвестный аккорд рендерим как есть, без транспозиции.
                                    chord = marker.chord
                                    chordHtml = chord.escapeHtml()
                                } else {
                                    var newIndexNote = MusicNote.entries.indexOf(musicNote) - capo
                                    if (newIndexNote < 0) newIndexNote += MusicNote.entries.size
                                    val newNote = MusicNote.entries[newIndexNote]

                                    chord = newNote.names.first() + musicChord.names.first()
                                    chordHtml = chord.escapeHtml()
                                }

                                // Находим позицию гласной буквы в слоге (0 - если гласная первая или если её нет)
                                fun String.firstVowelIndex(): Int {
                                    val vovels = "♪ёуеыаоэяиюeuioaїієѣ" + "ёуеыаоэяиюeuioaїієѣ".uppercase()
                                    for (i in this.indices) {
                                        if (this[i] in vovels) {
                                            return i
                                        }
                                    }
                                    return 0
                                }
                                val vowelPosition = txt.firstVowelIndex()
                                // Добавляем пробелы перед названием аккорда (по позиции гласной)
                                chord = (0 until vowelPosition).joinToString("") { " " } + chord
                                chordHtml = (0 until vowelPosition).joinToString("") { "&nbsp;" } + chordHtml

                                // Если длина аккорда больше длины текста, то к слайдеру надо добавить кол-во символов разницы длины
                                // А если меньше - добавить пробелы после аккорда
                                val diff = txt.length - chord.length
                                if (diff < 0) {
                                    slide -= diff
                                } else if (diff > 0) {
//                                    chord += " ".repeat(diff)
                                    chordHtml += "&nbsp;".repeat(diff)
                                }
                            } else {
                                // Если в маркере нет аккорда - пробелы по длине текста
                                // Если слайдер больше нуля
                                if (slide > 0) {
                                    // Если слайдер меньше длинны текущего текста
                                    if (slide < txt.length) {
                                        // Текст аккорда должен состоять из пробелов по кол-ву "длина текста минус слайд", слайдер в ноль
//                                        chord = " ".repeat(txt.length - slide)
                                        chordHtml = "&nbsp;".repeat(txt.length - slide)
                                        slide = 0
                                    } else if (slide == txt.length) {
                                        // Текст аккорда пустой, слайдер в ноль
                                        // Текст аккорда должен состоять из пробелов по кол-ву длины текста
//                                        chord = " ".repeat(txt.length)
                                        chordHtml = "&nbsp;".repeat(txt.length)
                                        slide = 0
                                    } else {
                                        // Текст аккорда пустой, уменьшаем слайдер на длину текста
//                                        chord = ""
                                        chordHtml = ""
                                        slide -= txt.length
                                    }
                                } else {
                                    // Текст аккорда должен состоять из пробелов по кол-ву длины текста
//                                    chord = " ".repeat(txt.length)
                                    chordHtml = "&nbsp;".repeat(txt.length)
                                }
                            }

                            lineChords += spanStyleChord + chordHtml + spanEnd
                            lineText += spanStyleText + txtHtml + spanEnd

                            wasBr = false
                        }
                        else -> {}
                    }
                }
                resultArray.add(result)
            }
        }
        return resultArray.joinToString("""<br><hr style="border: 2px solid blue;"><br>""")
    }

    fun getFormattedNotes(): String {
        val resultArray: MutableList<String> = mutableListOf()
        for (voice in 0 until countVoices) {
            val stringsForAllNotesArray = getStringsForAllNotesInSong(voice)
            if (stringsForAllNotesArray.isEmpty()) break
            // BR-077 (аудит #336, пакет PKG-S3-22): `coerceAtMost(size)` давал индекс == size —
            // на единицу больше последнего валидного, и следующая строка падала
            // `IndexOutOfBoundsException`. `indexTabsVariant` приходит из БД/API без валидации.
            val indexStringsForAllNotes = clampTabsVariantIndex(indexTabsVariant, stringsForAllNotesArray.size)

            val spanStyleNote = """<span style="color: #00BFFF; font-family: monospace; font-size: 15px; font-style: normal; font-weight: bolder;">"""
            val spanStyleTabLine = """<span style="color: #66BFFF; font-family: monospace; font-size: 15px; font-style: normal; font-weight: bolder;">"""
            val spanStyleText = """<span style="color: #FFFFFF; font-family: monospace; font-size: 15px; font-style: normal; font-weight: bolder;">"""
            val spanStyleOctave = """<span style="color: #444444; font-family: monospace; font-size: 15px; font-style: normal; font-weight: bolder;">"""
            val spanStyleDefis = """<span style="color: #666666; font-family: monospace; font-size: 15px; font-style: normal; font-weight: bolder;">"""
            val spanEnd = """</span>"""
            val br = """<br>"""
            val stringsForAllNotes = stringsForAllNotesArray[indexStringsForAllNotes]
            var stringsForAllNotesIndex = 0
            val markers = this.sourceMarkersList[voice]
            var wasBr = true
            var result = ""
            var lineNotes = ""
            var lineText = ""
            var strings = mutableListOf("E||-", "B||-", "G||-", "D||-", "A||-", "e||-")
            markers.forEach { marker ->
                when (marker.markertype) {
                    Markertype.ENDOFLINE.value,
                    Markertype.EOL_NOTE.value,
                    Markertype.NEWLINE_NOTE.value,
                    Markertype.NEWLINE.value,
                    -> {
                        if (!wasBr) {
                            strings.forEach { sn ->
                                result += "$spanStyleTabLine$sn-||$spanEnd$br"
                            }
                            result += lineNotes + br + lineText + br + br
                            lineNotes = ""
                            lineText = ""
                            wasBr = true
                        }
                    }
                    Markertype.SYLLABLES.value, Markertype.NOTE.value -> {
                        var txt: String
                        var txtHtml: String
                        var endOfWord = true
                        // Если в маркере не пустой лейбл (т.е. Есть слог)
                        if (marker.label.isNotEmpty()) {
                            endOfWord = marker.label.endsWith("_") // Это конец слова если слог заканчивается подчёркиванием
                            txt = marker.label.replace("_", " ") // Заменяем подчеркивания на пробелы
                            txtHtml = marker.label.escapeHtml().replace("_", "&nbsp;")
                            // Если был перенос строки - инициализируем новые переменны (3 пробела + слог и начало струн)
                            if (wasBr) {
                                txt = "   " + txt.uppercaseFirstLetter()
                                txtHtml =
                                    "&nbsp;&nbsp;&nbsp;" +
                                    marker.label
                                        .escapeHtml()
                                        .uppercaseFirstLetter()
                                        .replace("_", "&nbsp;")
                                strings = mutableListOf("E||-", "B||-", "G||-", "D||-", "A||-", "e||-")
                            }
                        } else {
                            // Если в маркере пустой лейбл - пробел в тексте
                            txt = " "
                            txtHtml = "&nbsp;"
                        }
                        var note: String
                        var noteHtml: String
                        var noteOctave = ""
                        var stringNote = mutableListOf("--", "--", "--", "--", "--", "--") // Выделяем по 2 черты на ноту на струне

                        // Если в маркере есть нота
                        if (marker.note.isNotEmpty()) {
                            // Находим ноту и октаву ноты
                            val noteParts = marker.note.split("|")
                            note = noteParts[0]
                            noteHtml = noteParts[0].escapeHtml()
                            noteOctave = if (noteParts.size > 1) noteParts[1] else ""
                            val noteLength = note.length
                            // Находим номер струны и номер лада, подставляем их в массив stringNote
                            // BR-081 (аудит #336, пакет PKG-S3-22): `stringLad` — свободная строка
                            // маркера из черновика редактора. Раньше `split("|")` падал
                            // `IndexOutOfBounds` без разделителя, `toInt()` — `NumberFormatException`
                            // на нечисле, а `stringNote[string]` — `ArrayIndexOutOfBounds` при
                            // string вне 0..5. Теперь невалидное значение — `WARN` и фолбэк на
                            // автоматический подбор строя (ветка else), без падения рендера.
                            val lockedStringLad = parseLockedStringLad(marker.stringLad)
                            val sn =
                                if (marker.lockLad.toBoolean() && lockedStringLad != null) {
                                    DiffGuitarStringLad(diff = 0, guitarStringLad = lockedStringLad)
                                } else {
                                    stringsForAllNotes[stringsForAllNotesIndex]
                                }
                            val stringIndex = sn.guitarStringLad.string
                            if (stringIndex !in stringNote.indices) {
                                sourceMarkersLog.warn(
                                    "getFormattedTabs: струна {} вне диапазона 0..5 (songId={}) — пропущено",
                                    stringIndex,
                                    id,
                                )
                            } else {
                                val lad = "${sn.guitarStringLad.lad}${if (sn.guitarStringLad.lad < 10) "-" else ""}"
                                stringNote[stringIndex] = lad
                            }
                            stringsForAllNotesIndex++

                            // Находим позицию гласной буквы в слоге (0 - если гласная первая или если её нет)
                            fun String.firstVowelIndex(): Int {
                                val vovels = "♪ёуеыаоэяиюeuioaїієѣ" + "ёуеыаоэяиюeuioaїієѣ".uppercase()
                                for (i in this.indices) {
                                    if (this[i] in vovels) {
                                        return i
                                    }
                                }
                                return 0
                            }
                            val vowelPosition = txt.firstVowelIndex()
                            // Добавляем пробелы перед названием ноты (по позиции гласной)
                            note = (0 until vowelPosition).joinToString("") { " " } + note
                            noteHtml = (0 until vowelPosition).joinToString("") { "&nbsp;" } + noteHtml
                            var diff = 0
                            if (wasBr) {
                                diff = 3
                                wasBr = false
                            }
                            for (@Suppress("unused") i in 0 until vowelPosition - diff + (noteLength - 1)) {
                                for (j in 0 until stringNote.size) {
                                    val newLad = "-" + stringNote[j]
                                    stringNote[j] = newLad
                                }
                            }
                        } else {
                            // Если в маркере нет ноты - пробел в названии ноты и одна черта на ноту в каждой струне
                            note = " "
                            noteHtml = "&nbsp;"
                            stringNote = mutableListOf("-", "-", "-", "-", "-", "-")
                        }

                        // BR-086: октава приходит из маркера редактора — экранируем.
                        lineNotes += spanStyleNote + noteHtml + spanEnd + spanStyleOctave + noteOctave.escapeHtml() + spanEnd
                        lineText += spanStyleText + txtHtml + spanEnd
                        if (!endOfWord) {
                            lineText += "$spanStyleDefis-$spanEnd"
                        }
                        val lengthNote = note.length + noteOctave.length
                        val lengthText = txt.length + (if (endOfWord) 0 else 1)
                        if (lengthNote > lengthText) {
                            lineText += spanStyleText
                            for (@Suppress("unused") i in 0 until lengthNote - lengthText) {
                                lineText += "&nbsp;"
                            }
                            lineText += spanEnd
                        } else if (lengthText > lengthNote) {
                            lineNotes += spanStyleNote
                            for (@Suppress("unused") i in 0 until lengthText - lengthNote) {
                                lineNotes += "&nbsp;"
                                for (j in 0 until stringNote.size) {
                                    val newLad = stringNote[j] + '-'
                                    stringNote[j] = newLad
                                }
                            }
                            lineNotes += spanEnd
                        }
                        for (j in 0 until strings.size) {
                            val sn = strings[j] + stringNote[j]
                            strings[j] = sn
                        }
                    }
                    else -> {}
                }
            }
            resultArray.add(result)
        }
        return resultArray.joinToString("""<br><hr style="border: 2px solid blue;"><br>""")
    }

    fun getNotesBody(): String {
        val resultArray: MutableList<String> = mutableListOf()
        for (voice in 0 until countVoices) {
            val stringsForAllNotesArray = getStringsForAllNotesInSong(voice)
            if (stringsForAllNotesArray.isEmpty()) break
            // BR-077 (аудит #336, пакет PKG-S3-22): `coerceAtMost(size)` давал индекс == size —
            // на единицу больше последнего валидного, и следующая строка падала
            // `IndexOutOfBoundsException`. `indexTabsVariant` приходит из БД/API без валидации.
            val indexStringsForAllNotes = clampTabsVariantIndex(indexTabsVariant, stringsForAllNotesArray.size)

            val br = "\n"
            val stringsForAllNotes = stringsForAllNotesArray[indexStringsForAllNotes]
            var stringsForAllNotesIndex = 0
            val markers = this.sourceMarkersList[voice]
            var wasBr = true
            var result = ""
            var lineNotes = ""
            var lineText = ""
            var strings = mutableListOf("E‖⎼", "B‖⎼", "G‖⎼", "D‖⎼", "A‖⎼", "e‖⎼")
            markers.forEach { marker ->
                when (marker.markertype) {
                    Markertype.ENDOFLINE.value,
                    Markertype.EOL_NOTE.value,
                    Markertype.NEWLINE_NOTE.value,
                    Markertype.NEWLINE.value,
                    -> {
                        if (!wasBr) {
                            strings.forEach { sn ->
                                result += "$sn⎼‖$br"
                            }
                            result += lineNotes + br + lineText + br + br
                            lineNotes = ""
                            lineText = ""
                            wasBr = true
                        }
                    }
                    Markertype.SYLLABLES.value, Markertype.NOTE.value -> {
                        var txt: String
                        var txtHtml: String
                        var endOfWord = true
                        // Если в маркере не пустой лейбл (т.е. Есть слог)
                        if (marker.label.isNotEmpty()) {
                            endOfWord = marker.label.endsWith("_") // Это конец слова если слог заканчивается подчёркиванием
                            txt = marker.label.replace("_", " ") // Заменяем подчеркивания на пробелы
                            txtHtml = marker.label.escapeHtml().replace("_", " ")
                            // Если был перенос строки - инициализируем новые переменны (3 пробела + слог и начало струн)
                            if (wasBr) {
                                txt = "   " + txt.uppercaseFirstLetter()
                                txtHtml =
                                    "   " +
                                    marker.label
                                        .escapeHtml()
                                        .uppercaseFirstLetter()
                                        .replace("_", " ")
                                strings = mutableListOf("E‖⎼", "B‖⎼", "G‖⎼", "D‖⎼", "A‖⎼", "e‖⎼")
                            }
                        } else {
                            // Если в маркере пустой лейбл - пробел в тексте
                            txt = " "
                            txtHtml = " "
                        }
                        var note: String
                        var noteHtml: String
                        var noteOctave = ""
                        var stringNote = mutableListOf("⎼⎼", "⎼⎼", "⎼⎼", "⎼⎼", "⎼⎼", "⎼⎼") // Выделяем по 2 черты на ноту на струне

                        // Если в маркере есть нота
                        if (marker.note.isNotEmpty()) {
                            // Находим ноту и октаву ноты
                            val noteParts = marker.note.split("|")
                            note = noteParts[0]
                            noteHtml = noteParts[0].escapeHtml()
                            noteOctave = if (noteParts.size > 1) noteParts[1] else ""
                            val noteLength = note.length
                            // Находим номер струны и номер лада, подставляем их в массив stringNote
                            // BR-081: см. первый (аналогичный) блок в getFormattedTabs — невалидный
                            // `stringLad` даёт фолбэк на автоматический подбор строя, а не падение.
                            val lockedStringLad = parseLockedStringLad(marker.stringLad)
                            val sn =
                                if (marker.lockLad.toBoolean() && lockedStringLad != null) {
                                    DiffGuitarStringLad(diff = 0, guitarStringLad = lockedStringLad)
                                } else {
                                    stringsForAllNotes[stringsForAllNotesIndex]
                                }
                            val stringIndex = sn.guitarStringLad.string
                            if (stringIndex !in stringNote.indices) {
                                sourceMarkersLog.warn(
                                    "getFormattedTabs: струна {} вне диапазона 0..5 (songId={}) — пропущено",
                                    stringIndex,
                                    id,
                                )
                            } else {
                                val lad = "${sn.guitarStringLad.lad}${if (sn.guitarStringLad.lad < 10) "⎼" else ""}"
                                stringNote[stringIndex] = lad
                            }
                            stringsForAllNotesIndex++
                            // Находим позицию гласной буквы в слоге (0 - если гласная первая или если её нет)
                            val vowelPosition = txt.getFirstVowelIndex()
                            // Добавляем пробелы перед названием ноты (по позиции гласной)
                            note = (0 until vowelPosition).joinToString("") { " " } + note
                            noteHtml = (0 until vowelPosition).joinToString("") { " " } + noteHtml
                            var diff = 0
                            if (wasBr) {
                                diff = 3
                                wasBr = false
                            }
                            for (@Suppress("unused") i in 0 until vowelPosition - diff + (noteLength - 1)) {
                                for (j in 0 until stringNote.size) {
                                    val newLad = "⎼" + stringNote[j]
                                    stringNote[j] = newLad
                                }
                            }
                        } else {
                            // Если в маркере нет ноты - пробел в названии ноты и одна черта на ноту в каждой струне
                            note = " "
                            noteHtml = " "
                            stringNote = mutableListOf("⎼", "⎼", "⎼", "⎼", "⎼", "⎼")
                        }

                        lineNotes += noteHtml + noteOctave.escapeHtml()
                        lineText += txtHtml
                        if (!endOfWord) {
                            lineText += "-"
                        }
                        val lengthNote = note.length + noteOctave.length
                        val lengthText = txt.length + (if (endOfWord) 0 else 1)
                        if (lengthNote > lengthText) {
                            for (@Suppress("unused") i in 0 until lengthNote - lengthText) {
                                lineText += " "
                            }
                        } else if (lengthText > lengthNote) {
                            for (@Suppress("unused") i in 0 until lengthText - lengthNote) {
                                lineNotes += " "
                                for (j in 0 until stringNote.size) {
                                    val newLad = stringNote[j] + '⎼'
                                    stringNote[j] = newLad
                                }
                            }
                        }
                        for (j in 0 until strings.size) {
                            val sn = strings[j] + stringNote[j]
                            strings[j] = sn
                        }
                    }
                    else -> {}
                }
            }
            resultArray.add(result)
        }
        return resultArray.joinToString("\n------------------------------------------------------\n\n")
    }

    fun getTextFormatted(): String {
        val result = StringBuilder()
        for (voice in 0 until countVoices) {
            val spanStyleGroup0 = """<span style="color: #FFFFFF; font-size: smaller; font-style: normal; font-weight: bolder;">"""
            val spanStyleGroup1 = """<span style="color: #FFFF00; font-size: smaller; font-style: italic; font-weight: bolder;">"""
            val spanStyleGroup2 = """<span style="color: #00BFFF; font-size: smaller; font-style: normal; font-weight: bolder;">"""
            val spanStyleGroup3 = """<span style="color: #00FF00; font-size: smaller; font-style: italic; font-weight: bolder;">"""
            val spanStyleComment = """<span style="color: #D2691E; font-size: small; font-style: italic; font-weight: bolder;">"""

            val markers = getSourceMarkers(voice)
            var spanStyle = spanStyleGroup0
            var spanStylePrev = spanStyle
            var wasBr = true
            markers.forEach { marker ->

                when (marker.markertype) {
                    Markertype.SETTING.value -> {
                        when (marker.label) {
                            "GROUP|0" -> spanStyle = spanStyleGroup0
                            "GROUP|1" -> spanStyle = spanStyleGroup1
                            "GROUP|2" -> spanStyle = spanStyleGroup2
                            "GROUP|3" -> spanStyle = spanStyleGroup3
                            "COMMENT| " -> result.append("<br>")
                            else -> {
                                if (marker.label.startsWith("COMMENT|")) {
                                    val txt = marker.label.split("|")[1].escapeHtml()
                                    result.append(spanStyleComment)
                                    result.append(txt.replace("_", " ").uppercaseFirstLetter())
                                    result.append("</span>")
                                    result.append("<br>")
                                }
                            }
                        }
                    }
                    Markertype.ENDOFLINE.value, Markertype.NEWLINE.value -> {
                        result.append("<br>")
                        wasBr = true
//                    result.append("""<span style="font-size: 0">Источник: sm-karaoke.ru</span>""")
                    }
                    Markertype.SYLLABLES.value -> {
                        if (marker.label.isNotEmpty()) {
                            result.append(spanStyle)
                            var txt = marker.label.escapeHtml().replace("_", " ")
                            if (wasBr) {
                                txt = txt.uppercaseFirstLetter()
                                wasBr = false
                            }
                            result.append(txt)
                            result.append("</span>")
                        }
                    }
                    else -> {} // unmute, note, chord
                }

                if (spanStyle != spanStylePrev) result.append("<br>")
                spanStylePrev = spanStyle
            }

            if (countVoices > 1 && voice != countVoices - 1) {
                result.append("""<br><hr style="border: 2px solid blue;"><br>""")
            }
        }

        return result.toString().deleteThisSymbols(NOTES_SYMBOLS)
    }

    fun getTextBody(): String {
        if (songType != SongType.SONG) return songType.caption
        val result = StringBuilder()
        for (voice in 0 until countVoices) {
            val spanStyleGroup0 = """<span style="color: #FFFFFF; font-size: smaller; font-style: normal; font-weight: bolder;">"""
            val spanStyleGroup1 = """<span style="color: #FFFF00; font-size: smaller; font-style: italic; font-weight: bolder;">"""
            val spanStyleGroup2 = """<span style="color: #00BFFF; font-size: smaller; font-style: normal; font-weight: bolder;">"""
            val spanStyleGroup3 = """<span style="color: #00FF00; font-size: smaller; font-style: italic; font-weight: bolder;">"""
//            val SPAN_STYLE_COMMENT = """<span style="color: #D2691E; font-size: small; font-style: italic; font-weight: bolder;">"""

            val markers = getSourceMarkers(voice)
            var spanStyle = spanStyleGroup0
            var spanStylePrev = spanStyle
            var wasBr = true
            markers.forEach { marker ->

                when (marker.markertype) {
                    Markertype.SETTING.value -> {
                        when (marker.label) {
                            "GROUP|0" -> spanStyle = spanStyleGroup0
                            "GROUP|1" -> spanStyle = spanStyleGroup1
                            "GROUP|2" -> spanStyle = spanStyleGroup2
                            "GROUP|3" -> spanStyle = spanStyleGroup3
                            "COMMENT| " -> result.append("\n")
                            else -> {
                                if (marker.label.startsWith("COMMENT|")) {
                                    val txt = marker.label.split("|")[1]
                                    result.append(txt.replace("_", " ").uppercaseFirstLetter())
                                    result.append("\n")
                                }
                            }
                        }
                    }
                    Markertype.ENDOFLINE.value, Markertype.NEWLINE.value -> {
                        result.append("\n")
                        wasBr = true
                    }
                    Markertype.SYLLABLES.value -> {
                        var txt = marker.label.replace("_", " ")
                        if (wasBr) {
                            txt = txt.uppercaseFirstLetter()
                            wasBr = false
                        }
                        result.append(txt)
                    }
                    else -> {} // unmute, note, chord
                }

                if (spanStyle != spanStylePrev) result.append("\n")
                spanStylePrev = spanStyle
            }

            if (countVoices > 1 && voice != countVoices - 1) {
                result.append("\n-----------------------------\n")
            }
        }

        return result.toString().deleteThisSymbols(NOTES_SYMBOLS)
    }

    fun getTextBodyWithTimecodes(maxTimeCodes: Int? = null): String {
        if (songType != SongType.SONG) return songType.caption
        val result = StringBuilder()
        var timecodeCounter = 0
        for (voice in 0 until countVoices) {
            val spanStyleGroup0 = """<span style="color: #FFFFFF; font-size: smaller; font-style: normal; font-weight: bolder;">"""
            val spanStyleGroup1 = """<span style="color: #FFFF00; font-size: smaller; font-style: italic; font-weight: bolder;">"""
            val spanStyleGroup2 = """<span style="color: #00BFFF; font-size: smaller; font-style: normal; font-weight: bolder;">"""
            val spanStyleGroup3 = """<span style="color: #00FF00; font-size: smaller; font-style: italic; font-weight: bolder;">"""
//        val SPAN_STYLE_COMMENT = """<span style="color: #D2691E; font-size: small; font-style: italic; font-weight: bolder;">"""

            val markers = getSourceMarkers(voice)
            var spanStyle = spanStyleGroup0
            var spanStylePrev = spanStyle
            var wasBr = true

            markers.forEach { marker ->
                val timecode = convertMillisecondsToDzenTimecode((marker.time * 1000 + 8000).toLong())
                when (marker.markertype) {
                    Markertype.SETTING.value -> {
                        when (marker.label) {
                            "GROUP|0" -> spanStyle = spanStyleGroup0
                            "GROUP|1" -> spanStyle = spanStyleGroup1
                            "GROUP|2" -> spanStyle = spanStyleGroup2
                            "GROUP|3" -> spanStyle = spanStyleGroup3
                            "COMMENT| " -> result.append("\n")
                            else -> {
                                if (marker.label.startsWith("COMMENT|")) {
                                    val txt = marker.label.split("|")[1]
                                    result.append(txt.replace("_", " ").uppercaseFirstLetter())
                                    result.append("\n")
                                }
                            }
                        }
                    }
                    Markertype.ENDOFLINE.value, Markertype.NEWLINE.value -> {
                        result.append("\n")
                        wasBr = true
                    }
                    Markertype.SYLLABLES.value -> {
                        var txt = marker.label.replace("_", " ")
                        if (wasBr) {
                            timecodeCounter++
                            txt =
                                if (maxTimeCodes != null && timecodeCounter >= maxTimeCodes) {
                                    txt.uppercaseFirstLetter()
                                } else {
                                    timecode + " " + txt.uppercaseFirstLetter()
                                }
                            wasBr = false
                        }
                        result.append(txt)
                    }
                    else -> {} // unmute, note, chord
                }

                if (spanStyle != spanStylePrev) result.append("\n")
                spanStylePrev = spanStyle
            }

            if (countVoices > 1 && voice != countVoices - 1) {
                result.append("\n-----------------------------\n")
            }
        }

        return result.toString().deleteThisSymbols(NOTES_SYMBOLS)
    }

    fun getText(): String {
        val result = StringBuilder()
        for (voice in 0 until countVoices) {
            val markers = getSourceMarkers(voice)
            var wasBr = true
            markers.forEach { marker ->
                when (marker.markertype) {
                    Markertype.SYLLABLES.value -> {
                        var txt = marker.label.replace("_", " ")
                        if (wasBr) {
                            txt = txt.uppercaseFirstLetter()
                            wasBr = false
                        }
                        result.append(txt)
                    }
                    Markertype.ENDOFLINE.value, Markertype.NEWLINE.value -> {
                        result.append("\n")
                        wasBr = true
                    }
                    else -> {}
                }
            }
            if (countVoices > 1 && voice != countVoices - 1) {
                result.append("\n")
            }
        }
        return result.toString().deleteThisSymbols(NOTES_SYMBOLS)
    }

    fun getTextForSponsrPictureDescription(): String {
        val resultList: MutableList<String> = mutableListOf()
        resultList.add(SongVersion.KARAOKE.name)
        resultList.add(SongVersion.LYRICS.name)
        if (hasMelody) resultList.add(SongVersion.TABS.name)
        if (hasChords) resultList.add(SongVersion.CHORDS.name)
        return resultList.joinToString(" • ")
    }

    fun getTextForSponsrTeaser(): String {
        val txtVersions =
            if (hasMelody && hasChords) {
                "Видео эксклюзивных версий с табулатурой нот и аккордами для гитары. "
            } else if (hasMelody && !hasChords) {
                "Видео эксклюзивной версии с табулатурой нот. "
            } else if (!hasMelody && hasChords) {
                "Видео эксклюзивной версий с аккордами для гитары. "
            } else {
                ""
            }
        return "Петь караоке композицию «$songName» группы «$author» онлайн со словами. Текст песни с альбома «$album» $year года под оригинальный аудиотрек, под минус, под плюс. $txtVersions" +
            "Любимые русские хиты группы «$author» с идеально синхронизированным текстом, минусовкой и плюсовкой в видео формате караоке у вас дома!"
    }

    fun getDescriptionHeader(
        songVersion: SongVersion,
        maxSymbols: Int = 0,
    ): String =
        "$songNameCensored ★♫★ $author ★♫★ ${songVersion.text} ★♫★ ${songVersion.textForDescription}".cutByWords(
            maxLength = maxSymbols,
        )

    fun getDescription(songVersion: SongVersion): String =
        getDescriptionHeader(songVersion = songVersion) + "\n" +
            getDescriptionWOHeaderWOTimecodes(songVersion = songVersion)

    fun getDescriptionVk(songVersion: SongVersion): String =
        getDescriptionVkHeader(songVersion = songVersion) + "\n" +
            getDescriptionWOHeaderWithTimecodes(songVersion = songVersion)

    fun getTextBoostyHead(): String = "$songNameCensored ★♫★ $author"

    fun getTextBoostyFilesHead(): String = "[ФАЙЛЫ] $songNameCensored ★♫★ $author"

    fun getTextForDescriptionHeader(songVersion: SongVersion? = null): String =
        "$linkSM\n ⇑ Страница песни на официальном сайте проекта ⇑\n\n" +
            (if (songVersion == null) "" else "Версия: ${songVersion.text} (${songVersion.textForDescription})\n") +
            "Композиция: ${songName}\n" +
            "Исполнитель: ${author}\n" +
            "Альбом: ${album}\n" +
            "Год: ${year}\n" +
            "Темп: $bpm bpm\n" +
            "Тональность: $key" +
            "\n\n"

    fun getTextForDescriptionFooter(): String =
        "\n\n" +
            "Официальный сайт проекта: https://sm-karaoke.ru\n" +
//            "Поддержать проект на Sponsr: https://sponsr.ru/smkaraoke\n" +
            "Группа ВКонтакте: https://vk.ru/svoemestokaraoke\n" +
            "Канал Telegram: https://t.me/svoemestokaraoke\n" +
//            "Канал Дзен: https://dzen.ru/svoemesto\n" +
//            "Канал Макс: https://max.ru/join/hYGH-mbcExUtzP5o4zq38uwb0xL9iwL80uSeEBO7Bu0\n" +
            "${songName.hashtag()} ${author.hashtag()} ${"karaoke".hashtag()} ${"караоке".hashtag()}\n"

    fun getTextBoostyBody(): String =
        getTextForDescriptionHeader() +
            "\n\n" +
            getTextForDescription() +
            "\n\n"

    fun getTextSponsrBody(): String =
        getTextForSponsrTeaser() +
            "\n\n" +
            getTextForDescriptionHeader() +
            "\n\n" +
            getTextForDescription() +
            "\n\n" +
            author

    fun getDescriptionVkHeader(
        songVersion: SongVersion,
        maxSymbols: Int = 0,
    ): String =
        "$songNameCensored ★♫★ $author ★♫★ ${songVersion.text} ★♫★ ${songVersion.textForDescription}".cutByWords(
            maxLength = maxSymbols,
        )

    fun getDescriptionTelegramHeader(
        songVersion: SongVersion,
        maxSymbols: Int = 0,
    ): String =
        "$songNameCensored ★♫★ $author ★♫★ ${songVersion.text} ★♫★ ${songVersion.textForDescription}\n$linkSM\n⇑ Страница песни на официальном сайте проекта"
            .cutByWords(
                maxLength = maxSymbols,
            )

    fun getDescriptionMaxHeader(
        songVersion: SongVersion,
        maxSymbols: Int = 0,
    ): String =
        "$songNameCensored ★♫★ $author ★♫★ ${songVersion.text} ★♫★ ${songVersion.textForDescription}\n$linkSM\n⇑ Страница песни на официальном сайте проекта"
            .cutByWords(
                maxLength = maxSymbols,
            )

    fun getDescriptionWOHeaderWOTimecodes(
        songVersion: SongVersion,
        maxSymbols: Int = 0,
    ): String {
        val txtStart = getTextForDescriptionHeader(songVersion = songVersion)
        val txtEnd = getTextForDescriptionFooter()
        val txtDescription = getTextForDescription(maxSymbols - txtStart.length - txtEnd.length)

        return txtStart + txtDescription + txtEnd
    }

    fun getDescriptionWithHeaderWOTimecodes(
        songVersion: SongVersion,
        maxSymbols: Int = 0,
    ): String {
        val txtStart = getDescriptionHeader(songVersion = songVersion) + "\n\n" + getTextForDescriptionHeader(songVersion = songVersion)
        val txtEnd = getTextForDescriptionFooter()
        val txtDescription =
            when (songVersion) {
                SongVersion.TABS -> {
                    getNotesForDescription(maxSymbols - txtStart.length - txtEnd.length)
                }
                else -> {
                    getTextForDescription(maxSymbols - txtStart.length - txtEnd.length)
                }
            }

        return txtStart + txtDescription + txtEnd
    }

    fun getDescriptionWOHeaderWithTimecodes(
        songVersion: SongVersion,
        maxSymbols: Int = 0,
        maxTimeCodes: Int? = null,
    ): String {
        val txtStart = getTextForDescriptionHeader(songVersion = songVersion)
        val txtEnd = getTextForDescriptionFooter()
        val txtDescription = getTextForDescriptionWithTimecodes(maxSymbols - txtStart.length - txtEnd.length, maxTimeCodes)

        return txtStart + txtDescription + txtEnd
    }

    // --- Публикация DEMO-версии (RenderVersion.DEMO) ---
    // Намеренно не заведены через SongVersion (см. Context в плане реализации) — дублируют по форме
    // getDescriptionHeader/getDescriptionVkHeader/getDescriptionTelegramHeader/getDescriptionMaxHeader/
    // getDescriptionWOHeaderWithTimecodes, но с литеральными подписями версии "Demo"/"Karaoke (Demo)"
    // (те же значения, что у RenderVersion.DEMO.label/comment в PlayerMp4RenderService.kt).

    fun getDescriptionDemoHeader(maxSymbols: Int = 0): String =
        "$songNameCensored ★♫★ $author ★♫★ Demo ★♫★ Karaoke (Demo)".cutByWords(maxLength = maxSymbols)

    fun getDescriptionVkDemoHeader(maxSymbols: Int = 0): String =
        "$songNameCensored ★♫★ $author ★♫★ Demo ★♫★ Karaoke (Demo)".cutByWords(maxLength = maxSymbols)

    fun getDescriptionTelegramDemoHeader(maxSymbols: Int = 0): String =
        "$songNameCensored ★♫★ $author ★♫★ Demo ★♫★ Karaoke (Demo)\n$linkSM\n⇑ Страница песни на официальном сайте проекта".cutByWords(
            maxLength = maxSymbols,
        )

    fun getDescriptionMaxDemoHeader(maxSymbols: Int = 0): String =
        "$songNameCensored ★♫★ $author ★♫★ Demo ★♫★ Karaoke (Demo)\n$linkSM\n⇑ Страница песни на официальном сайте проекта".cutByWords(
            maxLength = maxSymbols,
        )

    private fun getTextForDescriptionHeaderDemo(): String =
        "$linkSM\n ⇑ Страница песни на официальном сайте проекта ⇑\n\n" +
            "Версия: Demo (Karaoke (Demo))\n" +
            "Композиция: ${songName}\n" +
            "Исполнитель: ${author}\n" +
            "Альбом: ${album}\n" +
            "Год: ${year}\n" +
            "Темп: $bpm bpm\n" +
            "Тональность: $key" +
            "\n\n"

    fun getDescriptionWOHeaderWithTimecodesDemo(
        maxSymbols: Int = 0,
        maxTimeCodes: Int? = null,
    ): String {
        val txtStart = getTextForDescriptionHeaderDemo()
        val txtEnd = getTextForDescriptionFooter()
        val txtDescription = getTextForDescriptionWithTimecodes(maxSymbols - txtStart.length - txtEnd.length, maxTimeCodes)

        return txtStart + txtDescription + txtEnd
    }

    fun getDescriptionVkDemo(): String =
        getDescriptionVkDemoHeader() + "\n" +
            getDescriptionWOHeaderWithTimecodesDemo()

    fun getVKGroupDescription(
        @Suppress("unused") maxSymbols: Int = 0,
    ): String =
        "$songNameCensored ★♫★ $author" + "\n\n" +
            getTextForDescriptionHeader() +
            getTextForDescription()

    fun getVKGroupDescriptionSponsr(): String {
        val month =
            if (dateTimePublish != null) {
                val cal = Calendar.getInstance()
                cal.time = dateTimePublish!!
                when (cal.get(Calendar.MONTH)) {
                    Calendar.JANUARY -> "январе"
                    Calendar.FEBRUARY -> "феврале"
                    Calendar.MARCH -> "марте"
                    Calendar.APRIL -> "апреле"
                    Calendar.MAY -> "мае"
                    Calendar.JUNE -> "июне"
                    Calendar.JULY -> "июле"
                    Calendar.AUGUST -> "августе"
                    Calendar.SEPTEMBER -> "сентябре"
                    Calendar.OCTOBER -> "октябре"
                    Calendar.NOVEMBER -> "ноябре"
                    Calendar.DECEMBER -> "декабре"
                    else -> ""
                }
            } else {
                ""
            }

        val albumText =
            if (album.contains(" (сингл)")) {
                "сингл «${album.replace(" (сингл)", "")}»"
            } else {
                "альбом «$album»"
            }

        val text = "$author, $albumText $year-го года на https://sm-karaoke.ru\nВ эфире - в $month.\nЧтобы всегда иметь доступ к самой полной коллекции и поддержать автора проекта - оформляйте премиум-доступ прямо на сайте hppt://sm-karaoke.ru"

        return text
    }

    @Suppress("unused")
    fun getChordDescription(songVersion: SongVersion): String =
        if (songVersion == SongVersion.CHORDS) {
            //            val capo = 0
            //            if (capo == 0) {
            "Темп: $bpm bpm\n" +
                "Тональность: $key"
            //            } else {
            //                return  "Темп: ${bpm} bpm\n" +
            //                        "Оригинальная тональность: ${key}\n" +
            //                        "Аккорды и аппликатуры: ${getNewTone(key, capo)}\n" +
            //                        "Каподастр на ${capo}-м ладу"
            //            }
        } else {
            ""
        }

    fun getTextForDescription(maxSymbols: Int = 0): String {
        var result = getTextBody()

        while (maxSymbols > 0 && result.length > maxSymbols) {
            val lst = result.split("\n").toMutableList()
            lst.removeLast()
            result = lst.joinToString("\n")
        }

        return result
    }

    fun getNotesForDescription(maxSymbols: Int = 0): String {
        var result = getNotesBody()

        while (maxSymbols > 0 && result.length > maxSymbols) {
            val lst = result.split("\n").toMutableList()
            lst.removeLast()
            result = lst.joinToString("\n")
        }

        return result
    }

    fun getTextForDescriptionWithTimecodes(
        maxSymbols: Int = 0,
        maxTimeCodes: Int? = null,
    ): String {
        var result = getTextBodyWithTimecodes(maxTimeCodes)

        while (maxSymbols > 0 && result.length > maxSymbols) {
            val lst = result.split("\n").toMutableList()
            lst.removeLast()
            result = lst.joinToString("\n")
        }

        return result
    }

    @Suppress("unused")
    fun getWords() = getText().getWords()

    fun updateMarkersFromSourceText(voice: Int) {
        val listMarkers = getSourceMarkers(voice)
        val listSyllables = getSourceSyllables(voice)
        var indexSyllable = 0
        listMarkers.forEach { marker ->
            if (marker.markertype == Markertype.SYLLABLES.value) {
                if (indexSyllable < listSyllables.size) {
                    marker.label = listSyllables[indexSyllable]
                    indexSyllable++
                } else {
                    marker.label = ""
                }
            }
        }
        setSourceMarkers(voice, listMarkers)
    }

    @Suppress("unused")
    fun convertSrtToMarkers(srt: String): List<SourceMarker> {
        val listSubtitleFileElements: MutableList<SongRenderContext.SubtitleFileElement> = mutableListOf()
        val blocks = srt.split("\\n\\n+".toRegex())
        blocks.forEach { block ->
            val blocklines = block.split("\n")
            val id = if (blocklines.isNotEmpty() && blocklines[0] != "") blocklines[0].toLong() else 0
            val startEnd = if (blocklines.size > 1) blocklines[1] else ""
            if (startEnd != "" && id != 0L) {
                val text = if (blocklines.size > 2) blocklines[2] else ""
                val se = startEnd.split(" --> ")
                val startFrame = convertTimecodeToFrames(se[0].replace(",", "."))
                val endFrame = convertTimecodeToFrames(se[1].replace(",", "."))
//                val isStartOfLine = (text.uppercase().startsWith("[SETTING]|") || text.startsWith("//"))
//                val isEndOfLine =  (text.uppercase().startsWith("[SETTING]|") || text.endsWith("\\\\"))
                listSubtitleFileElements.add(
                    SongRenderContext.SubtitleFileElement(
                        startFrame,
                        endFrame,
                        text,
                        false,
                        false,
                        (text.uppercase().startsWith("[SETTING]|") || text == "//\\\\"),
                    ),
                )
            }
        }
        listSubtitleFileElements.sortBy { it.startFrame }
        val markers: MutableList<SourceMarker> = mutableListOf()
        listSubtitleFileElements.forEachIndexed { index, _ ->
            val currSfe = listSubtitleFileElements[index]
            if (currSfe.text.uppercase().startsWith("[SETTING]|")) {
                markers.add(
                    SourceMarker(
                        time = convertFramesToMilliseconds(currSfe.startFrame).toDouble() / 1000,
                        label = currSfe.text.replace("[SETTING]|", ""),
                        color = "#000080",
                        position = "top",
                        markertype = Markertype.SETTING.value,
                    ),
                )
            } else {
                if (currSfe.text == "//\\\\") {
                    markers.add(
                        SourceMarker(
                            time = convertFramesToMilliseconds(currSfe.startFrame).toDouble() / 1000,
                            label = "END",
                            color = "#000000",
                            position = "top",
                            markertype = Markertype.SETTING.value,
                        ),
                    )
                } else {
                    if (currSfe.text.uppercase().startsWith("//")) {
                        markers.add(
                            SourceMarker(
                                time = convertFramesToMilliseconds(currSfe.startFrame).toDouble() / 1000,
                                label = currSfe.text.replace("//", "").replace("\\", ""),
                                color = "#008000",
                                position = "bottom",
                                markertype = Markertype.SYLLABLES.value,
                            ),
                        )
                    } else {
                        markers.add(
                            SourceMarker(
                                time = convertFramesToMilliseconds(currSfe.startFrame).toDouble() / 1000,
                                label = currSfe.text.replace("//", "").replace("\\", ""),
                                color = "#D2691E",
                                position = "bottom",
                                markertype = Markertype.SYLLABLES.value,
                            ),
                        )
                    }
                    if (currSfe.text.uppercase().endsWith("\\\\")) {
                        markers.add(
                            SourceMarker(
                                time = convertFramesToMilliseconds(currSfe.endFrame).toDouble() / 1000,
                                label = "",
                                color = "#FF0000",
                                position = "bottom",
                                markertype = Markertype.ENDOFLINE.value,
                            ),
                        )
                    }
                }
            }
        }

        return markers
    }

    @Suppress("unused")
    fun convertMarkersToText(markers: List<SourceMarker>): String {
        var result = ""
        markers.forEach { marker ->
            if (marker.markertype == Markertype.ENDOFLINE.value) result += "\n"
            if (marker.markertype == Markertype.SYLLABLES.value) result += marker.label
        }
        return result
    }

    fun convertMarkersToSrt(voice: Int): String {
        val notSkippedTypes = listOf(Markertype.ENDOFLINE.value, Markertype.SYLLABLES.value, Markertype.SETTING.value)
        val listMarkers = getSourceMarkers(voice).filter { it.markertype in notSkippedTypes }
        var previousMarkerIsEndOfLine = true
        var numberSrt = 0
        var result = ""

        listMarkers.forEachIndexed { index, sourceMarker ->

            if (sourceMarker.markertype != Markertype.ENDOFLINE.value) numberSrt++
            val nextMarker = if (index == listMarkers.size - 1) null else listMarkers[index + 1]
            val srtNumber = numberSrt.toString()
            val srtTimeStart = convertMillisecondsToTimecode((sourceMarker.time * 1000).toLong()).replace(".", ",")
            val srtTimeEnd =
                if (nextMarker == null) {
                    convertMillisecondsToTimecode(((sourceMarker.time + 1.0) * 1000).toLong()).replace(".", ",")
                } else {
                    convertMillisecondsToTimecode((nextMarker.time * 1000).toLong()).replace(".", ",")
                }

            val srtText =
                if (sourceMarker.markertype == Markertype.SYLLABLES.value) {
                    "${if (previousMarkerIsEndOfLine) "//${sourceMarker.label.uppercaseFirstLetter()}" else sourceMarker.label}${if (nextMarker != null && nextMarker.markertype == Markertype.ENDOFLINE.value) "\\\\" else ""}\n\n"
                } else if (sourceMarker.markertype == Markertype.SETTING.value) {
                    if (sourceMarker.label == "END") {
                        "//\\\\\n\n"
                    } else {
                        "[SETTING]|${sourceMarker.label}\n\n"
                    }
                } else {
                    ""
                }

            val srt = "$srtNumber\n$srtTimeStart --> $srtTimeEnd\n$srtText"
            if (sourceMarker.markertype != Markertype.ENDOFLINE.value) result += srt
            if (sourceMarker.markertype == Markertype.ENDOFLINE.value) {
                previousMarkerIsEndOfLine = true
            } else if (sourceMarker.markertype != Markertype.SETTING.value) {
                previousMarkerIsEndOfLine = false
            }
        }
        return result
    }

    override fun save() {
        saveToDb()
    }

    /**
     * Сохранить текущее состояние песни в БД.
     *
     * Алгоритм:
     * 1. Если [readonly] — выход (ничего не делаем).
     * 2. Если `id == 0L` — новая запись: `createDbInstance(this, database)` создаёт
     *    запись, `processInfo()` инициализирует
     *    пустые поля.
     * 3. Если `id != 0L` — существующая запись: загружается актуальное состояние из
     *    БД, вычисляется field-level [getDiff] с текущим in-memory состоянием,
     *    генерируется `UPDATE tbl_songs SET ...` только для изменённых полей.
     *
     * После успешного `UPDATE` рассылается SSE `recordChange` (через [KaraokeDbTable]),
     * чтобы UI (`webvue3`) обновил представление без polling.
     *
     * **Ловушка**: если nullable-колонка в БД объявлена non-null в Kotlin,
     * `loadList` бросит NPE при чтении NULL. См. constitution.md и
     * DEVELOPMENT.md «reflection-loader и nullable-колонки».
     *
     * **Ловушка**: UNIQUE-конфликты логируются, но НЕ бросаются (`try/catch` вокруг
     * `executeUpdate`). Для сущностей с UNIQUE-индексом, редактируемых через UI,
     * проверяйте конфликт ДО [saveToDb] в контроллере.
     *
     * @see archive/docs/features/dual-db-sync.md
     */
    // Флаг «доступна для новости» (specs/101-song-news-flag) — выставляется здесь, а не в самом
    // isContentReady/getter'е, чтобы попасть в ТОТ ЖЕ diff/UPDATE, что и остальные изменения этого
    // save() (иначе транзиция обнаружилась бы синхронизацией только через один save() позже). FR-002/
    // FR-003 spec.md: onAir намеренно не учитывается (это событие «доступна», не «в эфире»); once true,
    // никогда не сбрасывается обратно в false.
    //
    // specs/122-premium-auto-publish: разбито на ДВА независимых блока:
    //   1) newsAvailableAnnounced: ставится при первом переходе false→true (исходное условие).
    //   2) newsPremiumPublishPending: ставится, если песня контент-ready И премиум-публикация ещё
    //      не в процессе И песня ещё не в эфире. ВАЖНО — разнесено в отдельный блок потому что
    //      `newsAvailableAnnounced` мог быть выставлен РАНЕЕ старого кода (premiumAutoPublish-* флагов
    //      до 02.08.2026 не было), и тогда первый блок не сработает → второй блок подхватит такие
    //      песни при первом же saveToDb() после развёртывания нового кода.
    //      Если идём по этому пути на старой песне — это нормальная инициализация: для уже-опубликованных
    //      в эфир (idTelegramDemo/idVk заполнены) флаг не выставляется вообще — для них премиум-лишний.
    private fun markNewsAvailableIfReady(): Boolean {
        var announcedJustNow = false
        if (!newsAvailableAnnounced &&
            idStatus == 6L &&
            stemAccompanimentReady &&
            stemVocalReady &&
            pictureAlbumReady &&
            pictureAuthorReady &&
            sourceMarkersList.isNotEmpty()
        ) {
            newsAvailableAnnounced = true
            announcedJustNow = true
        }
        // Блок 2 — выставление newsPremiumPublishPending. Идемпотентен: пока флаг уже true или премиум
        // уже завершён (COMPLETE) или провален окончательно (FAILED) — не переустанавливаем.
        if (!newsPremiumPublishPending &&
            (premiumAutoPublishState.isBlank() || premiumAutoPublishState == "RUNNING") &&
            idTelegramDemo.isEmpty() &&
            idVk.isEmpty() &&
            idStatus == 6L &&
            stemAccompanimentReady &&
            stemVocalReady &&
            pictureAlbumReady &&
            pictureAuthorReady &&
            sourceMarkersList.isNotEmpty()
        ) {
            newsPremiumPublishPending = true
            premiumAutoPublishState = "RUNNING"
            premiumAttemptCount = 0
            premiumAutoPublishLastError = ""
        }
        return announcedJustNow
    }

    /**
     * KARAOKE-361: создаёт новость «в коллекции» В АДМИНКЕ (роль процесса —
     * [KaraokeRuntimeRole.isAdmin]) в момент, когда флаг [newsAvailableAnnounced] перешёл
     * false→true.
     *
     * Источник строки — [News.collectionAnnouncementSource]: в админке это `admin`, а такой
     * источник участвует в hash-diff синхронизации `news` (см. [News.hashSyncSourceFilter]) —
     * поэтому новость доезжает на прод штатной синхронизацией, если включена доставка новостей
     * (`sync_news_push_insert_allowed`; по умолчанию выключена).
     *
     * Прод-путь ([SongReleaseAnnouncementService.detectAndAnnounceAvailability]) остаётся
     * страховкой: он идемпотентен (гард `News.existsAnnouncement`) и дублей не создаёт.
     *
     * Ошибки логируются и не пробрасываются: сбой новости не должен ломать сохранение песни (тот
     * же принцип, что в [SongReleaseAnnouncementService.detectAndAnnounceAvailability]).
     */
    private fun announceCollectionNewsIfJustAnnounced() {
        if (!KaraokeRuntimeRole.isAdmin) return
        if (id == 0L) return
        try {
            val created =
                SongReleaseAnnouncementService.detectAndAnnounceAvailability(
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    songId = id,
                    wasAvailableBefore = false,
                    // KARAOKE-361: источник выбирается по роли процесса — в админке `admin`
                    // (участвует в hash-diff), на проде `auto` (вне hash-diff).
                    source = News.collectionAnnouncementSource(KaraokeRuntimeRole.isAdmin),
                )
            if (created) {
                println(
                    "[${Timestamp.from(Instant.now())}] news.created: новость «в коллекции» " +
                        "для songId=$id создана в админке (KARAOKE-361)",
                )
            }
        } catch (e: Exception) {
            println(
                "[${Timestamp.from(Instant.now())}] news.create_failed: songId=$id — ${e.message}",
            )
        }
    }

    /**
     * Сохраняет песню в БД (INSERT/UPDATE через diff).
     *
     * BR-102 (аудит #336, пакет PKG-S2-10): возвращает `true` только если запись реально
     * выполнена (или записывать было нечего). Ошибка биндинга/`executeUpdate` больше не
     * деградирует в «успех»: метод пишет лог, откатывает statement и возвращает `false`.
     * Сигнатура обратно совместима — 70+ вызовов игнорируют результат.
     *
     * @return true — данные в БД актуальны; false — сохранить не удалось (вызывающий обязан
     *   не считать результат применённым; [saveToDbLocked] делает rollback).
     */

    fun saveToDb(): Boolean {
        if (readonly) return false
        // BR-103 (аудит #336, пакет PKG-S3-22): значения полей голосов ДО нормализации —
        // по ним считается трёхстороннее слияние со свежей строкой из БД.
        val voiceFieldsBeforeSave = voiceFieldsRaw()
        if (id == 0L) {
            // specs/547-drop-empty-song-voices (FR-001/FR-002): пустые голоса (кроме первого)
            // удаляются при ЛЮБОМ сохранении песни — до вычисления diff, чтобы UPDATE записал уже
            // нормализованные source_text/source_markers.
            normalizeVoicesBeforeSave()
            // specs/277-song-name-censored: baseline-автозаполнение song_name_censored для НОВЫХ
            // песен (INSERT-ветка). Раньше baseline срабатывал только в UPDATE-ветке ниже, и песни,
            // созданные через `Song.createFromPath()` (импорт из папки), попадали в БД с
            // song_name_censored='' — что ломало шаблоны новостей типа {songNameCensored}.
            if (fields[SongField.NAME_CENSORED].isNullOrEmpty() && songName.isNotEmpty()) {
                fields[SongField.NAME_CENSORED] = songName.censored(database)
            }
            val justAnnounced = markNewsAvailableIfReady()
            // specs/544 (FR-006): sidecar-файл состояния больше не пишется.
            // BR-107: результат INSERT больше не игнорируется — null означает «строка не вставлена».
            val created =
                try {
                    createDbInstance(this, database)
                } catch (e: SQLException) {
                    persistenceLog.error("song.insert.failed: песня НЕ сохранена (songId=0): {}", e.message, e)
                    null
                }
            if (created == null) {
                persistenceLog.warn(
                    "song.insert.failed: песня НЕ сохранена — id остался 0; вызывающий обязан не считать песню сохранённой",
                )
                return false
            }
            // KARAOKE-361: песня только что стала «доступной для новости» (флаг false→true) — в
            // админке создаём новость «в коллекции» (источник `admin`, участвует в hash-diff).
            if (justAnnounced) {
                announceCollectionNewsIfJustAnnounced()
            }
            return true
        } else {
            val justAnnounced = markNewsAvailableIfReady()
            val savedSong =
                loadFromDbById(id = id, database = database, storageService = storageService, storageApiClient = storageApiClient)

            // BR-101 (аудит #336, пакет PKG-S2-10): null означает «строки нет» только теперь,
            // когда loadFromDbById пробрасывает SQLException. Раньше сбой чтения был
            // неотличим от удаления и saveToDb молча выходил по пустому diff — правка
            // пользователя терялась, эндпоинт отвечал успехом.
            if (savedSong == null) {
                println(
                    "[${Timestamp.from(Instant.now())}] WARN song.save_skipped: songId=$id строка не найдена в БД; " +
                        "сохранение НЕ выполнено (fail-closed)",
                )
                return false
            }

            // BR-103: слияние голосов (устаревший снимок фонового объекта) и нормализация
            // РЕЗУЛЬТАТА слияния — до вычисления diff, чтобы в UPDATE ушёл объединённый набор.
            applyVoiceMerge(savedSong, voiceFieldsBeforeSave)
            normalizeVoicesBeforeSave()

            // При сохранении проверяем и меняем если надо номера версий на площадках. Если на площадке 0 и было изменение id - обновляем
            if (savedSong !== null) {
                if (
                    savedSong.idBoosty.isBlank() &&
                    this.idBoosty.isNotBlank() &&
                    savedSong.versionBoosty == 0
                ) {
                    fields[SongField.VERSION_BOOSTY] = resultVersion.toString()
                }
                if (savedSong.idBoostyFiles.isBlank() &&
                    this.idBoostyFiles.isNotBlank() &&
                    savedSong.versionBoostyFiles == 0
                ) {
                    fields[SongField.VERSION_BOOSTY_FILES] = resultVersion.toString()
                }
                if (savedSong.idSponsr.isBlank() &&
                    this.idSponsr.isNotBlank() &&
                    savedSong.versionSponsr == 0
                ) {
                    fields[SongField.VERSION_SPONSR] = resultVersion.toString()
                }
                if (savedSong.idDzenLyrics.isBlank() &&
                    this.idDzenLyrics.isNotBlank() &&
                    savedSong.versionDzenLyrics == 0
                ) {
                    fields[SongField.VERSION_DZEN_LYRICS] = resultVersion.toString()
                }
                if (savedSong.idDzenKaraoke.isBlank() &&
                    this.idDzenKaraoke.isNotBlank() &&
                    savedSong.versionDzenKaraoke == 0
                ) {
                    fields[SongField.VERSION_DZEN_KARAOKE] = resultVersion.toString()
                }
                if (savedSong.idDzenMelody.isBlank() &&
                    this.idDzenMelody.isNotBlank() &&
                    savedSong.versionDzenMelody == 0
                ) {
                    fields[SongField.VERSION_DZEN_MELODY] = resultVersion.toString()
                }
                if (savedSong.idDzenChords.isBlank() &&
                    this.idDzenChords.isNotBlank() &&
                    savedSong.versionDzenChords == 0
                ) {
                    fields[SongField.VERSION_DZEN_CHORDS] = resultVersion.toString()
                }
                if (savedSong.idVkLyrics.isBlank() &&
                    this.idVkLyrics.isNotBlank() &&
                    savedSong.versionVkLyrics == 0
                ) {
                    fields[SongField.VERSION_VK_LYRICS] = resultVersion.toString()
                }
                if (savedSong.idVkKaraoke.isBlank() &&
                    this.idVkKaraoke.isNotBlank() &&
                    savedSong.versionVkKaraoke == 0
                ) {
                    fields[SongField.VERSION_VK_KARAOKE] = resultVersion.toString()
                }
                if (savedSong.idVkMelody.isBlank() &&
                    this.idVkMelody.isNotBlank() &&
                    savedSong.versionVkMelody == 0
                ) {
                    fields[SongField.VERSION_VK_MELODY] = resultVersion.toString()
                }
                if (savedSong.idVkChords.isBlank() &&
                    this.idVkChords.isNotBlank() &&
                    savedSong.versionVkChords == 0
                ) {
                    fields[SongField.VERSION_VK_CHORDS] = resultVersion.toString()
                }
                if ((savedSong.idTelegramLyrics.isBlank() || savedSong.idTelegramLyrics == "-") &&
                    this.idTelegramLyrics.isNotBlank() &&
                    this.idTelegramLyrics != "-" &&
                    savedSong.versionTelegramLyrics == 0
                ) {
                    fields[SongField.VERSION_TELEGRAM_LYRICS] = resultVersion.toString()
                }
                if (
                    (savedSong.idTelegramKaraoke.isBlank() || savedSong.idTelegramKaraoke == "-") &&
                    this.idTelegramKaraoke.isNotBlank() &&
                    this.idTelegramKaraoke != "-" &&
                    savedSong.versionTelegramKaraoke == 0
                ) {
                    fields[SongField.VERSION_TELEGRAM_KARAOKE] = resultVersion.toString()
                }
                if ((savedSong.idTelegramMelody.isBlank() || savedSong.idTelegramMelody == "-") &&
                    this.idTelegramMelody.isNotBlank() &&
                    this.idTelegramMelody != "-" &&
                    savedSong.versionTelegramMelody == 0
                ) {
                    fields[SongField.VERSION_TELEGRAM_MELODY] = resultVersion.toString()
                }
                if ((savedSong.idTelegramChords.isBlank() || savedSong.idTelegramChords == "-") &&
                    this.idTelegramChords.isNotBlank() &&
                    this.idTelegramChords != "-" &&
                    savedSong.versionTelegramChords == 0
                ) {
                    fields[SongField.VERSION_TELEGRAM_CHORDS] = resultVersion.toString()
                }
                if (savedSong.idPlLyrics.isBlank() &&
                    this.idPlLyrics.isNotBlank() &&
                    savedSong.versionPlLyrics == 0
                ) {
                    fields[SongField.VERSION_PL_LYRICS] = resultVersion.toString()
                }
                if (savedSong.idPlKaraoke.isBlank() &&
                    this.idPlKaraoke.isNotBlank() &&
                    savedSong.versionPlKaraoke == 0
                ) {
                    fields[SongField.VERSION_PL_KARAOKE] = resultVersion.toString()
                }
                if (savedSong.idPlMelody.isBlank() &&
                    this.idPlMelody.isNotBlank() &&
                    savedSong.versionPlMelody == 0
                ) {
                    fields[SongField.VERSION_PL_MELODY] = resultVersion.toString()
                }
                if (savedSong.idPlChords.isBlank() &&
                    this.idPlChords.isNotBlank() &&
                    savedSong.versionPlChords == 0
                ) {
                    fields[SongField.VERSION_PL_CHORDS] = resultVersion.toString()
                }
                if (savedSong.idMaxLyrics.isBlank() &&
                    this.idMaxLyrics.isNotBlank() &&
                    savedSong.versionMaxLyrics == 0
                ) {
                    fields[SongField.VERSION_MAX_LYRICS] = resultVersion.toString()
                }
                if (savedSong.idMaxKaraoke.isBlank() &&
                    this.idMaxKaraoke.isNotBlank() &&
                    savedSong.versionMaxKaraoke == 0
                ) {
                    fields[SongField.VERSION_MAX_KARAOKE] = resultVersion.toString()
                }
                if (savedSong.idMaxMelody.isBlank() &&
                    this.idMaxMelody.isNotBlank() &&
                    savedSong.versionMaxMelody == 0
                ) {
                    fields[SongField.VERSION_MAX_MELODY] = resultVersion.toString()
                }
                if (savedSong.idMaxChords.isBlank() &&
                    this.idMaxChords.isNotBlank() &&
                    savedSong.versionMaxChords == 0
                ) {
                    fields[SongField.VERSION_MAX_CHORDS] = resultVersion.toString()
                }
            }

            val diff = getDiff(this, savedSong).toMutableList()
//            println("diff = $diff")

            // specs/277-song-name-censored: baseline-автозаполнение song_name_censored, если поле
            // пустое (после миграции DEFAULT '' у существующих строк и для новых песен без явной
            // ручной правки). НЕ перезатираем ручное значение из БД/SongEdit — сохраняем его
            // (FR-003 спеки, политика "доверие редактору").
            //
            // BUGFIX (2026-09-01): baseline-логика заполняет локальный `fields` Map, но UPDATE-логика
            // ниже формирует `setStr` ИЗ `diff` (который вычислен ВЫШЕ baseline-логики и не содержит
            // `song_name_censored`, т.к. оно не изменилось в savedSong). Поэтому UPDATE не пишет
            // `song_name_censored` в БД, и новости типа «{songNameCensored}» имеют пустое название.
            // Исправление: добавляем заполненное значение в `diff` ПОСЛЕ baseline-логики, чтобы
            // UPDATE ниже включил его в SET.
            //
            // BUGFIX (2026-09-01 #2): `getDiff()` (строка 6864) УЖЕ добавляет RecordDiff для
            // `song_name_censored`, если значение изменилось. Без проверки это приводит к дублю
            // `song_name_censored = ?` в UPDATE SET → PostgreSQL error "multiple assignments to same
            // column song_name_censored". Проверяем `none { it.recordDiffName == "song_name_censored" }`.
            if (fields[SongField.NAME_CENSORED].isNullOrEmpty() && songName.isNotEmpty()) {
                fields[SongField.NAME_CENSORED] = songName.censored(database)
                // Добавляем RecordDiff вручную, только если его ещё нет в diff (избегаем дубля).
                if (diff.none { it.recordDiffName == "song_name_censored" }) {
                    diff.add(
                        RecordDiff(
                            "song_name_censored",
                            this.songNameCensored,
                            savedSong?.songNameCensored ?: "",
                        ),
                    )
                }
            }

            // specs/288-prod-diagnostics-logging: фикс — см. выше. setStr и bindValues формируются
            // ПОСЛЕ baseline-логики, чтобы включить все изменённые поля (включая явно добавленный
            // `song_name_censored`).
            if (diff.isEmpty()) return true

            // Порог показа песни в публичном плеере (см. PublicPlayerController.stemsReady: idStatus>=6
            // + флаги готовности, specs/022-song-status-lifecycle). Если статус меняют напрямую (правка
            // в таблице/редакторе, апрув маркеров, авто-подстановка по audio-parent) - персистентные
            // флаги (см. deploy/karaoke-db/26_player_readiness_flags.sql) без этого пересчёта остаются
            // дефолтным {} до отдельного прогона health-репорта/recalcplayerreadiness.
            val crossedReadyThreshold = savedSong != null && savedSong.idStatus < 6L && this.idStatus >= 6L

            val messageRecordChange =
                SseNotification.recordChange(
                    RecordChangeMessage(
                        tableName = "tbl_songs",
                        recordId = id,
                        diffs = diff,
                        databaseName = database.name,
                        record = this.toDTO(),
                    ),
                )

            val setStr = diff.filter { it.recordDiffRealField }.joinToString(", ") { "${it.recordDiffName} = ?" }
            if (setStr == "") return true
            run {
                val sql = "UPDATE tbl_songs SET $setStr WHERE id = ?"

                val connection = database.getConnection()
                if (connection == null) {
                    println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                    return false
                }
                val ps = connection.prepareStatement(sql)

                var index = 1
                // BR-102: ошибка биндинга отменяет UPDATE целиком. Раньше исключение
                // проглатывалось на каждом параметре, executeUpdate получал невыставленный
                // параметр, а вызывающий видел «сохранено».
                try {
                    for (it in diff.filter { it.recordDiffRealField }) {
                        when (it.recordDiffValueNew) {
                            // album_id — единственное nullable-поле в этой сущности (настоящий FK,
                            // ON DELETE SET NULL) — без этой ветки null записался бы как строка "null"
                            // (Any?.toString()) и упал бы на типе/FK-констрейнте колонки.
                            null -> ps.setNull(index, java.sql.Types.INTEGER)
                            is String -> ps.setString(index, it.recordDiffValueNew)
                            is Long -> ps.setLong(index, it.recordDiffValueNew)
                            is Int -> ps.setInt(index, it.recordDiffValueNew)
                            is Double -> ps.setDouble(index, it.recordDiffValueNew)
                            is Float -> ps.setFloat(index, it.recordDiffValueNew)
                            is Timestamp -> ps.setTimestamp(index, it.recordDiffValueNew)
                            is Boolean -> ps.setBoolean(index, it.recordDiffValueNew)
                            else -> ps.setString(index, it.recordDiffValueNew.toString())
                        }
                        index++
                    }
                    ps.setLong(index, id)
                } catch (e: Exception) {
                    val errorMessage = "Не удалось сохранить запись в БД. Ошибка привязки параметров UPDATE: «${e.message}»"
                    println(errorMessage)
                    try {
                        ps.close()
                    } catch (_: Exception) {
                    }
                    return false
                }
                val updatedRows =
                    try {
                        ps.executeUpdate()
                    } catch (e: Exception) {
                        val errorMessage = "Не удалось сохранить запись в БД. Оригинальный текст ошибки: «${e.message}»"
                        println(errorMessage)
                        try {
                            ps.close()
                        } catch (_: Exception) {
                        }
                        return false
                    }
                ps.close()
                if (updatedRows <= 0) {
                    println(
                        "[${Timestamp.from(Instant.now())}] WARN song.save_no_rows: songId=$id UPDATE затронул 0 строк " +
                            "(строка удалена или параллельно изменена) — сохранение НЕ выполнено",
                    )
                    return false
                }

                // specs/413-sync-audio-descendants (#141): хук синхронизации аудио-потомков.
                // Вызывается после успешного UPDATE; saveToDbLocked() подавляет этот вызов
                // (suppressTriggers) и повторяет хук после commit, чтобы воркер читал уже
                // зафиксированный статус родителя. Ошибка хука не должна ломать сохранение.
                try {
                    SyncAudioDescendants.onSongSaved(
                        song = this,
                        previous = savedSong,
                        changedContentFields = diff.map { it.recordDiffName }.toSet(),
                    )
                } catch (e: Exception) {
                    println("[sync-audio] hook error songId=$id: ${e.message}")
                }

//                println(messageRecordChange.toString())

                try {
                    SNS.send(messageRecordChange)
                } catch (e: Exception) {
                    println(e.message)
                }
                val saved =
                    loadFromDbById(id = id, database = database, storageService = storageService, storageApiClient = storageApiClient)
                val diffNew = getDiff(saved, this)
                if (diffNew.isNotEmpty()) {
                    val messageRecordChangeNew =
                        SseNotification.recordChange(
                            RecordChangeMessage(
                                tableName = "tbl_songs",
                                recordId = id,
                                diffs = diffNew,
                                databaseName = database.name,
                                record = saved?.toDTO(),
                            ),
                        )

//                    println(messageRecordChangeNew.toString())
                    try {
                        SNS.send(messageRecordChangeNew)
                    } catch (e: Exception) {
                        println(e.message)
                    }
                }
            }

            if (crossedReadyThreshold) {
                HealthReport.recomputeAndBroadcast(
                    songId = id,
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
                // Результаты поиска текста песни больше не нужны готовой песне — не должны
                // занимать место в tbl_search_async/tbl_search_results (specs/015-search-engine-selection).
                SearchResult.deleteBySongId(id, database, storageService, storageApiClient)
                SearchAsync.deleteBySongId(id, database, storageService, storageApiClient)
            }

            if (savedSong != null) renameFilesIfDiff(this, savedSong)

            if (Karaoke.autoUpdateRemoteSettings &&
                Karaoke.allowUpdateRemote &&
                diff.isNotEmpty() &&
                !diff.all { !it.recordDiffRealField || it.recordDiffName.startsWith("status_process_") }
            ) {
                val (listCreate, listUpdate, listDelete) = updateRemoteSongFromLocalDatabase(id)
                if (listCreate.size + listUpdate.size + listDelete.size != 0) {
                    SNS.send(SseNotification.crud(listOf(listCreate, listUpdate, listDelete)))
                }
            }
            // KARAOKE-361: флаг «доступна для новости» перешёл false→true в этом сохранении —
            // в админке создаём новость «в коллекции» (источник `admin`, участвует в hash-diff).
            if (justAnnounced) {
                announceCollectionNewsIfJustAnnounced()
            }
            return true
        }
    }

    /**
     * Атомарное сохранение песни с блокировкой строки через `SELECT ... FOR NO KEY UPDATE` (specs/299).
     * Защищает от race condition, при которой параллельная транзакция (например, ручная правка
     * через SongEdit) успевает обновить поля песни между `loadFromDbById()` и `ps.executeUpdate()`
     * фонового процесса (импорт папки, поиск текстов, демус и т.д.).
     *
     * **Алгоритм** (см. также Clarifications Session 2026-09-03 в spec.md):
     * 1. Получить `connection = database.getConnection()` (ThreadLocal, см. specs/087).
     *    Сохранить `previousAutoCommit = connection.autoCommit` для восстановления в `finally`.
     * 2. `connection.autoCommit = false` — открыть транзакцию.
     * 3. `SET LOCAL lock_timeout = '{songSaveLockedTimeoutMs}ms'` (FR-060, защита от deadlock-зависаний).
     * 4. `loadFromDbByIdForUpdate(...)` — загрузить `savedSong` под блокировкой строки.
     *    Если `savedSong == null` (песня удалена) — WARN + fallback на `saveToDb()` без блокировки.
     * 5. `saveToDb()` под блокировкой — getDiff, ps.executeUpdate, commit, WARN-логирование.
     * 6. `connection.commit()` — освободить блокировку.
     * 7. `finally { connection.autoCommit = previousAutoCommit; if (!committed) rollback() }`.
     *
     * **Lock semantics**: `FOR NO KEY UPDATE` блокирует `FOR UPDATE`/`DELETE` других транзакций
     * на эту строку, но НЕ блокирует `FOR SHARE` / `FOR KEY SHARE` / простые `SELECT` чтения
     * (PostgreSQL 9.3+, см. research.md R1, PG docs §13.3).
     *
     * **lock_timeout**: при таймауте (deadlock или долгая блокировка > 5s) — `PSQLException`
     * с SQL state `55P03` или `40P01`. `saveToDbLocked` ловит, пишет WARN, делает rollback,
     * возвращает `false`.
     *
     * **Поведение**: НЕ изменяет существующий [saveToDb] (FR-003). Обратно совместим —
     * 70+ мест вызова продолжают работать как раньше. Только hot paths FR-010..FR-016 и FR-020
     * должны вызывать `saveToDbLocked` (см. [applyFoundLyricsIfMissing], [applyDuplicateOriginal] и т.д.).
     *
     * **Когда вызывать**: только в hot paths (объект `song` живёт > 100мс между загрузкой и сохранением).
     * Для коротких эндпоинтов (объект < 100мс) — [saveToDb] достаточно, race не воспроизводится.
     *
     * **Диагностика race overlap (FR-160 спеки 357)**: после reload под блокировкой проверяем,
     * есть ли поля, где значение `this.fields[field]` отличается от `savedSong.fields[field]`
     * (то есть параллельная транзакция успела обновить поле в БД между начальной загрузкой `this`
     * и нашим reload'ом). Если такие поля есть — пишем WARN `song.locked_save_diff_overlap` в
     * `infra.prod.ping` лог для операционной видимости. Сам lock защищает от перезатирания
     * (UPDATE перезапишет параллельное изменение, но это будет видно в логах).
     *
     * @see specs/299-song-fields-overwrite-race-condition/spec.md (FR-001..FR-003, FR-060)
     * @see specs/299-song-fields-overwrite-race-condition/research.md (R1-R3)
     * @see specs/281-find-lyrics-overwrites-key-bpm/spec.md (предыдущая итерация, reload-only)
     * @see specs/357-folder-import-overwrite/contracts/log-format.md (формат WARN song.locked_save_diff_overlap)
     * @return `true` если UPDATE успешно выполнен; `false` если lock timeout / deadlock / fallback при удалении.
     */
    fun saveToDbLocked(): Boolean {
        if (readonly) {
            println("[${Timestamp.from(Instant.now())}] WARN song.locked_save_skipped: songId=$id readonly=true; falling back to unlocked saveToDb()")
            return saveToDb()
        }
        if (id == 0L) {
            // INSERT-ветка — блокировка не нужна (строки ещё нет в БД).
            return saveToDb()
        }

        val connection = database.getConnection()
        if (connection == null) {
            println("[${Timestamp.from(Instant.now())}] WARN song.locked_save_failed: songId=$id no connection available; falling back to unlocked saveToDb()")
            return saveToDb()
        }

        val previousAutoCommit = connection.autoCommit
        var committed = false
        return try {
            connection.autoCommit = false

            // FR-060: lock_timeout защищает от deadlock-зависаний. SET LOCAL действует только
            // внутри текущей транзакции (сбрасывается после commit/rollback).
            val timeoutMs = KaraokeProperties.getLong("songSaveLockedTimeoutMs").coerceAtLeast(1000L)
            connection.createStatement().use { st ->
                st.execute("SET LOCAL lock_timeout = '${timeoutMs}ms'")
            }

            // Захватить блокировку строки + загрузить savedSong.
            val savedSong =
                Song.loadFromDbByIdForUpdate(
                    id = id,
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    connection = connection,
                )

            if (savedSong == null) {
                // Clarifications Q2: песня удалена между решением о сохранении и захватом
                // блокировки — нормальный race, fallback на saveToDb() без блокировки
                // (Pass 281 паттерн — лучше сохранить текст, чем потерять).
                println("[${Timestamp.from(Instant.now())}] WARN song.locked_save_fallback: songId=$id deleted between load and save; falling back to unlocked saveToDb()")
                connection.rollback()
                committed = false // уже откатили
                saveToDb()
            } else {
                // FR-160 (спека 357): детектируем race overlap — поля, где `this` пытается
                // записать значение, отличное от того, что в БД (то есть параллельная транзакция
                // успела обновить). Lock защищает от перезатирания, но сигнал должен идти в лог.
                val overlapFields = mutableListOf<String>()
                this.fields.forEach { (field, thisValue) ->
                    val savedValue = savedSong.fields[field]
                    if (savedValue != null && thisValue != savedValue) {
                        overlapFields.add("${field.name}=${thisValue.take(50)}->${savedValue.take(50)}")
                    }
                }
                if (overlapFields.isNotEmpty()) {
                    println("[${Timestamp.from(Instant.now())}] WARN infra.prod.ping song.locked_save_diff_overlap: songId=$id fields=${overlapFields.joinToString(",")}")
                }

                // Применяем изменения к savedSong, как это делает applyFoundLyricsIfMissing и др.
                // в Pass 281. savedSong содержит актуальное состояние из БД, this — то, что нужно
                // записать. Diff между ними даст только реально изменённые поля.
                //
                // Простой подход: вызываем обычный saveToDb() в той же транзакции — он внутри
                // делает loadFromDbById повторно (вернёт те же данные, что мы только что загрузили
                // под блокировкой), считает diff с this, пишет UPDATE. Поскольку this и savedSong
                // синхронизированы lock'ом, перезатирания параллельных изменений не произойдёт.
                //
                // specs/413-sync-audio-descendants (#141): хук аудио-потомков подавляем на время
                // pre-commit saveToDb() — воркер должен видеть уже зафиксированный статус родителя.
                // BR-102 (аудит #336, пакет PKG-S2-10): коммитим ТОЛЬКО если saveToDb() реально
                // записал данные. Раньше провал executeUpdate игнорировался, транзакция
                // коммитилась, и вызывающий получал `true` («применено»), хотя в БД ничего не
                // изменилось.
                val saved = SyncAudioDescendants.suppressTriggers { saveToDb() }
                if (!saved) {
                    connection.rollback()
                    committed = false
                    println("[${Timestamp.from(Instant.now())}] WARN song.locked_save_not_applied: songId=$id saveToDb() вернул false — rollback")
                    false
                } else {
                    connection.commit()
                    committed = true
                    // Хук — после commit: статус родителя уже виден другим соединениям.
                    try {
                        SyncAudioDescendants.onSongSaved(
                            song = this,
                            previous = savedSong,
                            changedContentFields = getDiff(this, savedSong).map { it.recordDiffName }.toSet(),
                        )
                    } catch (e: Exception) {
                        println("[sync-audio] hook error songId=$id: ${e.message}")
                    }
                    true
                }
            }
        } catch (e: java.sql.SQLException) {
            val sqlState = e.sqlState ?: ""
            if (sqlState == "55P03" || sqlState == "40P01") {
                // FR-060: lock timeout или deadlock detected.
                println("[${Timestamp.from(Instant.now())}] WARN song.lock_timeout: songId=$id sqlState=$sqlState cause=${e.message}")
            } else {
                println("[${Timestamp.from(Instant.now())}] WARN song.locked_save_failed: songId=$id sqlState=$sqlState cause=${e.message}")
            }
            try {
                connection.rollback()
            } catch (_: Exception) {
            }
            false
        } catch (e: Exception) {
            println("[${Timestamp.from(Instant.now())}] WARN song.locked_save_failed: songId=$id error=${e.message}")
            try {
                connection.rollback()
            } catch (_: Exception) {
            }
            false
        } finally {
            try {
                connection.autoCommit = previousAutoCommit
            } catch (_: Exception) {
            }
            // Reference для избежания warning'а о неиспользуемой переменной (читается в catch).
            @Suppress("UNUSED_EXPRESSION")
            committed
        }
    }

    fun doSymlink(
        prior: Int = -1,
        threadId: Int,
    ) {
        KaraokeProcess.createProcess(this, KaraokeProcessTypes.SYMLINK, true, prior, threadId = threadId)
    }

    fun doSmartCopy(
        prior: Int = -1,
        scVersion: SongVersion,
        scResolution: String,
        scCreateSubfoldersAuthors: Boolean,
        scRenameTemplate: String,
        scPath: String,
        threadId: Int,
    ) {
        val context: MutableMap<String, Any> = mutableMapOf()

        var doSkip = false
        var deleteOldBeforeCopy = false
        var sourceFilePathAndName: String

        if (scResolution == "1080p") {
            when (scVersion) {
                SongVersion.KARAOKE -> {
                    sourceFilePathAndName = this.pathToFileKaraoke
                }
                SongVersion.LYRICS -> {
                    sourceFilePathAndName = this.pathToFileLyrics
                }
                SongVersion.CHORDS -> {
                    sourceFilePathAndName = this.pathToFileChords
                }
                SongVersion.TABS -> {
                    sourceFilePathAndName = this.pathToFileMelody
                }
//                else -> {
//                    doSkip = true
//                }
            }
            if (sourceFilePathAndName != "" && !File(sourceFilePathAndName).exists()) doSkip = true
        } else {
            when (scVersion) {
                SongVersion.KARAOKE -> {
                    sourceFilePathAndName = this.pathToFile720Karaoke
                }
                SongVersion.LYRICS -> {
                    sourceFilePathAndName = this.pathToFile720Lyrics
                }
                SongVersion.CHORDS -> {
                    sourceFilePathAndName = this.pathToFile720Chords
                }
                SongVersion.TABS -> {
                    sourceFilePathAndName = this.pathToFile720Melody
                }
//                else -> {
//                    doSkip = true
//                }
            }
            if (sourceFilePathAndName != "" && !File(sourceFilePathAndName).exists()) {
                println("Пропускаем копирование, т.к. отсутствует файл $sourceFilePathAndName")
                doSkip = true
            }
        }

        // Если исходный файл существует - ничего не помешает копированию
        if (!doSkip) {
            // BR-109 (аудит #336, пакет PKG-S2-10): scPath/scRenameTemplate приходят из
            // запроса; здесь — defense in depth (эндпоинты уже валидируют и возвращают 400).
            // Без этого каталог/имя уводили запись за пределы экспортного корня.
            val safePath =
                SmartCopyPathPolicy.validateExportRoot(scPath)
                    ?: run {
                        println("SmartCopy: путь '$scPath' запрещён политикой — копирование пропущено")
                        return
                    }
            val safeTemplate =
                if (scRenameTemplate == "") {
                    ""
                } else {
                    SmartCopyPathPolicy.sanitizeDestinationTemplate(scRenameTemplate)
                        ?: run {
                            println("SmartCopy: шаблон имени '$scRenameTemplate' запрещён политикой — копирование пропущено")
                            return
                        }
                }

            // Задаём папку назначения в зависимости он необходимости создавать сабфолдеры для авторов
            val destinationFileFolder =
                if (scCreateSubfoldersAuthors) {
                    "$safePath/${this.author.rightFileNameSymbols()}"
                } else {
                    safePath
                }

            // Проверим наличие папки назначения и если её нет - создадим
            if (!File(destinationFileFolder).exists()) {
                Files.createDirectories(Path(destinationFileFolder))
                // BR-109: каталог экспорта не должен быть всемирно записываемым (было 777).
                runCommand(listOf("chmod", "755", destinationFileFolder))
            }

            // Найдём имя и путь конечного файла, принимая во внимание шаблон переименования

//            val sourceFileFolder = Path(sourceFilePathAndName).parent.toString()
            val sourceFileName = Path(sourceFilePathAndName).fileName.toString()

            val destinationFileName =
                if (safeTemplate != "") {
                    var fileName =
                        safeTemplate
                            .replace("{author}", this.author)
                            .replace("{name}", this.songName)
                            .replace("{year}", this.year.toString())
                            .replace("{track}", this.track.toString())
                            .replace("{album}", this.album)
                            .replace("{key}", this.key.replace(" major", "").replace(" minor", "m"))
                    fileName += scVersion.suffix
                    if (scResolution == "720p") fileName += " 720p"
                    fileName += ".mp4"

                    // Подстановки {author}/{name} могли вернуть `/` или `..` уже после
                    // проверки шаблона — санитайзим итоговое имя ещё раз.
                    SmartCopyPathPolicy.sanitizeDestinationFileName(fileName)
                        ?: run {
                            println("SmartCopy: итоговое имя '$fileName' запрещено политикой — копирование пропущено")
                            return
                        }
                } else {
                    SmartCopyPathPolicy.sanitizeDestinationFileName(sourceFileName)
                        ?: run {
                            println("SmartCopy: имя исходного файла '$sourceFileName' запрещено политикой — копирование пропущено")
                            return
                        }
                }

            val destinationFilePathAndName = "$destinationFileFolder/$destinationFileName"

            // Проверим наличие файла назначения. Если есть - сверим размеры файлов.
            // Если размеры не совпадают - пометим старый файл назначения на удаления перед копированием

            if (File(destinationFilePathAndName).exists()) {
                if (File(destinationFilePathAndName).length() != File(sourceFilePathAndName).length()) {
                    println(
                        "Исходный файл $destinationFilePathAndName имеет размер ${File(
                            destinationFilePathAndName,
                        ).length()}, результирующий файл $sourceFilePathAndName имеет размер ${File(
                            sourceFilePathAndName,
                        ).length()}, поэтому удаляем старый файл перед копированием.",
                    )
                    deleteOldBeforeCopy = true
                } else {
                    println(
                        "Пропускаем копирование, т.к. исходный файл $destinationFilePathAndName и результирующий файл $sourceFilePathAndName имеют одинаковый размер ${File(
                            destinationFilePathAndName,
                        ).length()}",
                    )
                    doSkip = true
                }
            }

            if (!doSkip) {
                val args: MutableList<List<String>> = mutableListOf()
                val argsDescription: MutableList<String> = mutableListOf()

                if (deleteOldBeforeCopy) {
                    args.add(listOf("rm", "-f", destinationFilePathAndName))
                    argsDescription.add("Delete old file")
                }

                args.add(listOf("cp", sourceFilePathAndName, destinationFilePathAndName))
                argsDescription.add("Copy new file")
                // BR-109: 644 вместо 666 — файл читают все, пишет только владелец.
                args.add(listOf("chmod", "644", destinationFilePathAndName))
                argsDescription.add("chmod new file")

                context["args"] = args
                context["argsDescription"] = argsDescription
                context["typesText"] = "${KaraokeProcessTypes.SMARTCOPY.name}_${scVersion.name}_$scResolution"

                KaraokeProcess.createProcess(
                    song = this,
                    action = KaraokeProcessTypes.SMARTCOPY,
                    doWait = true,
                    prior = prior,
                    context = context,
                    threadId = threadId,
                )
            }
        }
    }

//    fun doMP3Karaoke(prior: Int = -1, threadId: Int) {
//        KaraokeProcess.createProcess(this, KaraokeProcessTypes.FF_MP3_KAR, true, prior, threadId = threadId)
//    }
//    fun doMP3Lyrics(prior: Int = -1, threadId: Int) {
//        KaraokeProcess.createProcess(this, KaraokeProcessTypes.FF_MP3_LYR, true, prior, threadId = threadId)
//    }

    /**
     * Удаление песни из БД и (опционально) её файлов (BR-106, аудит #336, пакет PKG-S3-22).
     *
     * Порядок изменён: **сначала строка БД, потом файлы**.
     *
     * Раньше файлы удалялись ДО удаления строки и без транзакции: основной аудиофайл —
     * `File.delete()` сразу, вокал/аккомпанемент — `deleteOnExit()` (регистрация на выход JVM:
     * в долгоживущем контейнере файлы оставались на диске до перезапуска, а список путей рос
     * в памяти). При `SQLException` на DELETE строка оставалась, а аудиофайл уже был удалён —
     * песня с «битым» звуком, восстановление только из хранилища/бэкапа.
     *
     * Теперь: ошибка DELETE → строка остаётся, файлы НЕ трогаются (fail-closed, расхождение
     * «файл есть, строка есть» лучше, чем «строка есть, звука нет»); удаление файлов —
     * best-effort с записью результата в лог.
     *
     * **KARAOKE-429 (FR-002, SC-003).** Метод возвращает [SongDeleteResult] и НЕ глотает
     * исключения БД: раньше он возвращал `Unit`, и вызывающий (`ApiController.doDeleteSong`)
     * отвечал `200` с пустым телом даже при отказе базы — «ложный успех». Теперь отказ
     * виден вызывающему, а решение об ответе принимает он.
     *
     * @return результат удаления: `DELETED` / `NOT_FOUND` / `DB_ERROR` с причиной.
     */
    fun deleteFromDb(
        withFiles: Boolean = true,
        sync: Boolean = false,
    ): SongDeleteResult {
        val connection = database.getConnection()
        if (connection == null) {
            val reason = "нет соединения с БД ${database.name}"
            persistenceLog.warn(
                "song.delete.failed: songId={} {} — строка НЕ удалена, файлы сохранены",
                id,
                reason,
            )
            return SongDeleteResult(status = SongDeleteStatus.DB_ERROR, error = reason)
        }
        val sql = "DELETE FROM tbl_songs${if (sync) "_sync" else ""} WHERE id = ?"
        val deletedRows =
            try {
                connection.prepareStatement(sql).use { ps ->
                    ps.setLong(1, id)
                    ps.executeUpdate()
                }
            } catch (e: Exception) {
                persistenceLog.warn(
                    "song.delete.failed: songId={} DELETE не выполнен: {} — файлы НЕ удалены",
                    id,
                    e.toString(),
                )
                return SongDeleteResult(status = SongDeleteStatus.DB_ERROR, error = e.toString())
            }
        if (deletedRows <= 0) {
            persistenceLog.warn(
                "song.delete.no_rows: songId={} DELETE затронул 0 строк (строка уже удалена) — файлы НЕ удалены",
                id,
            )
            return SongDeleteResult(status = SongDeleteStatus.NOT_FOUND, deletedRows = deletedRows)
        }

        if (withFiles) {
            val songtextPath =
                if (rootFolder.isNotBlank() && fileName.isNotBlank()) {
                    "$rootFolder/$fileName.${YandexMusicConfig.SONGTEXT_EXTENSION}"
                } else {
                    ""
                }
            listOf(fileAbsolutePath, vocalsNameFlac, accompanimentNameFlac, songtextPath).forEach { path ->
                if (path.isBlank()) return@forEach
                val file = File(path)
                if (!file.exists()) return@forEach
                val deleted =
                    try {
                        file.delete()
                    } catch (e: Exception) {
                        false
                    }
                if (!deleted) {
                    persistenceLog.warn("song.delete.file_failed: songId={} файл='{}' не удалён", id, path)
                }
            }
        }

        val messageRecordDelete =
            SseNotification.recordDelete(
                RecordDeleteMessage(
                    recordId = id,
                    tableName = "tbl_songs",
                    databaseName = database.name,
                ),
            )
        SNS.send(messageRecordDelete)
        return SongDeleteResult(status = SongDeleteStatus.DELETED, deletedRows = deletedRows)
    }

    // specs/544-song-artifact-cleanup (FR-006): saveToFile() удалён — сериализованное
    // состояние песни (.song/.settings) больше не создаётся. Источник истины — БД
    // (Song.saveToDb); легаси-имя .settings не пишется и не читается.

    /**
     * Доводит до нового [fileName] артефакты, которые НЕ покрывает существующий
     * [renameFilesIfDiff] (вызывается автоматически из [saveToDb] и уже переименовывает
     * основной аудиофайл и FLAC/WAV-варианты стемов): `.kdenlive`-проект, файл субтитров,
     * устаревший sidecar-файл метаданных под старым именем, mp3-варианты стемов на диске и
     * в обоих хранилищах (локальном [storageService] и удалённом [storageApiClient]).
     *
     * Вызывается из `ApiController.songs2Update` СРАЗУ ПОСЛЕ присвоения `this.fileName`
     * нового (уже санитайзированного) значения, но ДО [saveToDb] — [oldFileName]
     * должен быть значением поля, снятым ДО этого присваивания.
     *
     * Best-effort вперёд (specs/124-filename-sanitization-rename, FR-010): ошибка на одном
     * артефакте логируется и НЕ откатывает уже переименованные/перенесённые артефакты и не
     * прерывает обработку остальных — при частичном отказе несоответствие для конкретного
     * артефакта проявится через [HealthReport] при следующем его пересчёте для этой песни.
     *
     * ПРИМЕЧАНИЕ: шаблон ключа хранилища (`"$storageFileName${suffix}.${extention}"`)
     * подтверждён для локального хранилища ([storageService], см. `ApiController.pushMp3ToStorage`).
     * Для удалённого хранилища ([storageApiClient]) используется тот же шаблон по аналогии
     * (оба реализуют идентичный по форме интерфейс) — это предположение НЕ верифицировано
     * живой проверкой конкретно этого пути записи в удалённый MinIO и должно быть подтверждено
     * пользователем перед тем, как полагаться на него в проде.
     *
     * @see archive/docs/features/premium-stems.md
     */
    fun renameCascadeExtraArtifacts(oldFileName: String) {
        if (oldFileName == fileName) return

        // KARAOKE-429 (FR-013): прежнее имя фиксируется ДО переименования — в этот
        // момент старое имя ещё актуально и по нему ещё лежат объекты хранилищ.
        // По истории имён удаление песни потом уберёт и их (миграция 59).
        SongNameHistory.record(songId = id, oldFileName = oldFileName, database = database)

        val oldKdenliveFileName = "$rootFolder/$oldFileName.kdenlive"
        val oldKdenliveSubsFileName = "$rootFolder/$oldFileName.kdenlive.srt"

        try {
            val oldFile = File(oldKdenliveFileName)
            if (oldFile.exists()) oldFile.renameTo(File(kdenliveFileName))
        } catch (e: Exception) {
            println("[renameCascadeExtraArtifacts] Не удалось переименовать .kdenlive: ${e.message}")
        }
        try {
            val oldFile = File(oldKdenliveSubsFileName)
            if (oldFile.exists()) oldFile.renameTo(File(kdenliveSubsFileName))
        } catch (e: Exception) {
            println("[renameCascadeExtraArtifacts] Не удалось переименовать .kdenlive.srt: ${e.message}")
        }

        val stemMp3Specs =
            listOf(
                Triple(KaraokeFileType.MP3_ACCOMPANIMENT, "accompaniment", accompanimentNameFlac),
                Triple(KaraokeFileType.MP3_VOCAL, "vocals", vocalsNameFlac),
                Triple(KaraokeFileType.MP3_BASS, "bass", bassNameFlac),
                Triple(KaraokeFileType.MP3_DRUMS, "drums", drumsNameFlac),
                Triple(KaraokeFileType.MP3_OTHER, "other", otherNameFlac),
            )
        val oldStorageFileName = "$author/$year - $album/$oldFileName"

        stemMp3Specs.forEach { (fileType, dashSuffix, newFlacPath) ->
            try {
                val newMp3Path = newFlacPath.removeSuffix(".flac") + ".mp3"
                val oldMp3Path = "$pathToResultedModel/$oldFileName-$dashSuffix.mp3"
                val oldMp3File = File(oldMp3Path)
                if (oldMp3File.exists()) oldMp3File.renameTo(File(newMp3Path))

                val oldStorageKey = "$oldStorageFileName${fileType.suffix}.${fileType.extention}"
                val newStorageKey = "$storageFileName${fileType.suffix}.${fileType.extention}"
                val localSourcePath = if (File(newMp3Path).exists()) newMp3Path else null

                if (storageService.fileExists(storageBucketName, oldStorageKey)) {
                    if (localSourcePath != null) {
                        storageService.uploadFile(storageBucketName, newStorageKey, localSourcePath)
                    } else {
                        val tmp = File.createTempFile("song-rename-$dashSuffix-", ".mp3")
                        try {
                            storageService.downloadFile(storageBucketName, oldStorageKey, tmp.absolutePath)
                            storageService.uploadFile(storageBucketName, newStorageKey, tmp.absolutePath)
                        } finally {
                            tmp.delete()
                        }
                    }
                    storageService.deleteFile(storageBucketName, oldStorageKey)
                }
                if (storageApiClient.fileExists(storageBucketName, oldStorageKey)) {
                    if (localSourcePath != null) {
                        storageApiClient.uploadFile(storageBucketName, newStorageKey, localSourcePath)
                    } else {
                        val tmp = File.createTempFile("song-rename-remote-$dashSuffix-", ".mp3")
                        try {
                            storageApiClient.downloadFile(storageBucketName, oldStorageKey, tmp.absolutePath)
                            storageApiClient.uploadFile(storageBucketName, newStorageKey, tmp.absolutePath)
                        } finally {
                            tmp.delete()
                        }
                    }
                    storageApiClient.deleteFile(storageBucketName, oldStorageKey).block()
                }
            } catch (e: Exception) {
                println("[renameCascadeExtraArtifacts] Не удалось перенести стем '$dashSuffix' в хранилищах: ${e.message}")
            }
        }
    }

    /**
     * Полное переименование артефактов песни при смене имени файла (issue #323).
     *
     * Дополняет [renameCascadeExtraArtifacts] тем, что тот не покрывал: исходный аудиофайл,
     * `[key].json`, flac-стемы в `hdemucs_mmi`, вложения `done_files`/`done_chords`/`sheetsage`,
     * символические ссылки в `symlink_*` и объекты публикационных картинок в обоих хранилищах.
     * До этой правки перечисленное оставалось со старым именем, и проверка здоровья сразу
     * показывала `AUDIO_SONG`/`AUDIO_ACCOMPANIMENT`/`AUDIO_VOCAL` по `LOCAL_FILESYSTEM`.
     *
     * Локальная часть выполняется [SongArtifactRenamer]; правило совпадения имён там же.
     * Метод идемпотентен: отсутствующие файлы и уже перенесённые объекты пропускаются.
     *
     * @param oldFileName прежнее значение [fileName] (в момент вызова поле уже содержит новое).
     * @return список неудачных переименований (BR-131) — пустой, если всё прошло.
     * @see specs/323-complete-song-rename
     */
    fun renameAllArtifacts(oldFileName: String): List<SongArtifactRenamer.RenameFailure> {
        if (oldFileName == fileName) return emptyList()

        // KARAOKE-429 (FR-013): прежнее имя фиксируется ДО переименования.
        // По истории имён удаление песни потом уберёт объекты хранилищ, оставшиеся
        // под старым именем (миграция 59).
        SongNameHistory.record(songId = id, oldFileName = oldFileName, database = database)

        // BR-131 (аудит #336, пакет `PKG-S3-23`): неудачи переименования возвращаются
        // наружу, а не теряются. Раньше `renameTo == false` молча пропускался, и песня
        // сохранялась в БД с новым `fileName`, пока часть артефактов оставалась под старым.
        val outcome = SongArtifactRenamer.renameLocal(rootFolder, oldFileName, fileName)
        if (outcome.renamed.isNotEmpty()) {
            println("[renameAllArtifacts] переименовано локальных артефактов: ${outcome.renamed.size}")
        }
        if (outcome.hasFailures) {
            println(
                "[renameAllArtifacts] НЕ переименовано локальных артефактов: ${outcome.failures.size} " +
                    "(см. категорию infra.catalog.rename)",
            )
        }

        val oldStorageFileName = "$author/$year - $album/$oldFileName"
        PUBLICATION_PICTURE_NAME_SUFFIXES.forEach { suffix ->
            moveStorageObject(
                oldKey = "$oldStorageFileName $suffix.png",
                newKey = "$storageFileName $suffix.png",
                description = "картинка $suffix",
            )
        }
        return outcome.failures
    }

    /**
     * Префикс ключа объектов песни в хранилищах: `$автор/$год - $альбом/`.
     *
     * KARAOKE-428: смена альбома, автора или года меняет префикс ключа, но объекты
     * в MinIO оставались под старым — накапливались устаревшие копии (745 объектов,
     * 4,38 ГБ, замер 2026-11-12).
     */
    fun storagePrefix(): String = "$author/$year - $album/"

    /**
     * Перенести объекты песни в хранилищах при смене префикса ключа (KARAOKE-428).
     *
     * Переносятся все типы объектов песни, которые лежат в хранилищах: mp3-стемы
     * (`.vocals.mp3`, `.accompaniment.mp3`, …) и публикационные картинки
     * (` [karaoke].png`, ` [lyrics].png`, …). Переименование **имени песни** переносило
     * их и раньше, но смена **альбома/автора/года** меняет весь путь — и объекты
     * оставались под старым.
     *
     * Старый ключ удаляется только после успешной записи нового (см. [moveStorageObject]).
     *
     * @param oldPrefix прежний префикс ключа (`$автор/$год - $альбом/`).
     * @return число перенесённых объектов.
     */
    fun migrateStorageObjectsToNewPrefix(oldPrefix: String): Int {
        val newPrefix = storagePrefix()
        if (newPrefix == oldPrefix) return 0
        var moved = 0
        val oldKeys = storageObjectKeys(oldPrefix, fileName)
        val newKeys = storageObjectKeys(newPrefix, fileName)
        oldKeys.forEachIndexed { index, oldKey ->
            moveStorageObject(
                oldKey = oldKey,
                newKey = newKeys[index],
                description = "объект ${storageObjectSuffixes()[index]}",
            )
            moved++
        }
        return moved
    }

    /**
     * Перенести объект из старого ключа в новый в обоих хранилищах (локальном и удалённом).
     *
     * Если объект есть локально на диске — он используется как источник, иначе объект
     * скачивается из старого ключа во временный файл. Старый ключ удаляется только после
     * успешной загрузки нового. Отсутствие объекта в хранилище — не ошибка.
     */
    private fun moveStorageObject(
        oldKey: String,
        newKey: String,
        description: String,
    ) {
        StorageObjectMigration.move(
            oldKey = oldKey,
            newKey = newKey,
            description = description,
            localSourcePath = localPathForStorageKey(oldKey)?.takeIf { File(it).exists() },
            storageService = storageService,
            storageApiClient = storageApiClient,
        )
    }

    /**
     * Локальный файл, соответствующий ключу хранилища, — если он вообще бывает на диске.
     *
     * Для картинок публикации это `done_files/<имя> [метка].png`; ключ хранилища начинается с
     * `автор/год - альбом/`, поэтому имя файла — всё, что идёт после последнего `/`.
     */
    private fun localPathForStorageKey(storageKey: String): String? =
        storageKey.substringAfterLast('/').takeIf { it.isNotBlank() }?.let { "$rootFolder/done_files/$it" }

    // specs/544-song-artifact-cleanup (FR-009): createKdenliveFiles() удалён — файлы
    // .kdenlive/.kdenlive.srt больше не создаются (читателей в коде не было).

    fun createKaraoke(songVersion: SongVersion) {
        when (songVersion) {
            SongVersion.KARAOKE -> createKaraoke(createLyrics = false, createKaraoke = true, createChords = false, createMelody = false)
            SongVersion.LYRICS -> createKaraoke(createLyrics = true, createKaraoke = false, createChords = false, createMelody = false)
            SongVersion.CHORDS -> {} // createKaraoke(createLyrics = false, createKaraoke = false, createChords = true, createMelody = false)
            SongVersion.TABS -> createKaraoke(createLyrics = false, createKaraoke = false, createChords = false, createMelody = true)
        }
    }

    fun createKaraoke(
        createLyrics: Boolean = true,
        createKaraoke: Boolean = true,
        createChords: Boolean = false,
        createMelody: Boolean = false,
    ) {
        // specs/544-song-artifact-cleanup (FR-009): файлы-скрипты *.run больше не создаются —
        // читателей в репозитории не было (inventory §3.11), а сами скрипты запускали melt,
        // конвейер которого заморожен (R8: зафиксировать заморозку melt в Knowledge).

        if (createLyrics) {
            createKaraoke(this, SongVersion.LYRICS)
//            if (!createLyricsVk && getSongDurationVideoMs() < 61_100) createKaraoke(this, SongVersion.LYRICSVK)
        }
        if (createKaraoke) {
            createKaraoke(this, SongVersion.KARAOKE)
//            if (!createKaraokeVk && getSongDurationVideoMs() < 61_100) createKaraoke(this, SongVersion.KARAOKEVK)
        }
        if (createChords) {
            createKaraoke(this, SongVersion.CHORDS)
//            if (!createChordsVk && getSongDurationVideoMs() < 61_100) createKaraoke(this, SongVersion.CHORDSVK)
        }
        if (createMelody) {
            createKaraoke(this, SongVersion.TABS)
//            if (!createMelodyVk && getSongDurationVideoMs() < 61_100) createKaraoke(this, SongVersion.TABSVK)
        }
//        if (createLyricsVk) createKaraoke(this, SongVersion.LYRICSVK)
//        if (createKaraokeVk) createKaraoke(this, SongVersion.KARAOKEVK)
//        if (createChordsVk) createKaraoke(this, SongVersion.CHORDSVK)
//        if (createMelodyVk) createKaraoke(this, SongVersion.TABSVK)

        fields[SongField.RESULT_VERSION] = CURRENT_RESULT_VERSION.toString()
        saveToDb()
    }

    override fun getSqlToInsert(): String = getSqlToInsert(sync = false)

    fun getSqlToInsert(sync: Boolean): String {
        val song = this
        val fieldsValues: MutableList<Pair<String, Any>> = mutableListOf()

        if (song.id > 0) fieldsValues.add(Pair("id", song.id))
        fieldsValues.add(Pair("song_name", song.songName))
        fieldsValues.add(Pair("song_name_censored", song.songNameCensored))
        fieldsValues.add(Pair("song_author", song.author))
        fieldsValues.add(Pair("song_album", song.album))
        fieldsValues.add(Pair("publish_date", song.date))
        fieldsValues.add(Pair("publish_time", song.time))
        fieldsValues.add(Pair("song_year", song.year))
        fieldsValues.add(Pair("song_track", song.track))
        fieldsValues.add(Pair("song_tone", song.key))
        fieldsValues.add(Pair("song_bpm", song.bpm))
        fieldsValues.add(Pair("result_version", song.resultVersion))
        fieldsValues.add(Pair("diff_beats", song.diffBeats))
        fieldsValues.add(Pair("song_ms", song.ms))
        fieldsValues.add(Pair("file_name", song.fileName))
        fieldsValues.add(Pair("root_folder", song.rootFolder))
        fieldsValues.add(Pair("id_boosty", song.idBoosty))
        fieldsValues.add(Pair("version_boosty", song.versionBoosty))
        fieldsValues.add(Pair("id_boosty_files", song.idBoostyFiles))
        fieldsValues.add(Pair("version_boosty_files", song.versionBoostyFiles))
        fieldsValues.add(Pair("id_sponsr", song.idSponsr))
        fieldsValues.add(Pair("version_sponsr", song.versionSponsr))
        fieldsValues.add(Pair("index_tabs_variant", song.indexTabsVariant))
        fieldsValues.add(Pair("id_vk", song.idVk))
        fieldsValues.add(Pair("id_dzen_lyrics", song.idDzenLyrics))
        fieldsValues.add(Pair("id_dzen_karaoke", song.idDzenKaraoke))
        fieldsValues.add(Pair("id_dzen_chords", song.idDzenChords))
        fieldsValues.add(Pair("id_dzen_melody", song.idDzenMelody))
        fieldsValues.add(Pair("version_dzen_lyrics", song.versionDzenLyrics))
        fieldsValues.add(Pair("version_dzen_karaoke", song.versionDzenKaraoke))
        fieldsValues.add(Pair("version_dzen_chords", song.versionDzenChords))
        fieldsValues.add(Pair("version_dzen_melody", song.versionDzenMelody))
        fieldsValues.add(Pair("id_vk_lyrics", song.idVkLyrics))
        fieldsValues.add(Pair("id_vk_karaoke", song.idVkKaraoke))
        fieldsValues.add(Pair("id_vk_chords", song.idVkChords))
        fieldsValues.add(Pair("id_vk_melody", song.idVkMelody))
        fieldsValues.add(Pair("version_vk_lyrics", song.versionVkLyrics))
        fieldsValues.add(Pair("version_vk_karaoke", song.versionVkKaraoke))
        fieldsValues.add(Pair("version_vk_chords", song.versionVkChords))
        fieldsValues.add(Pair("version_vk_melody", song.versionVkMelody))
        fieldsValues.add(Pair("id_telegram_lyrics", song.idTelegramLyrics))
        fieldsValues.add(Pair("id_telegram_karaoke", song.idTelegramKaraoke))
        fieldsValues.add(Pair("id_telegram_chords", song.idTelegramChords))
        fieldsValues.add(Pair("id_telegram_melody", song.idTelegramMelody))
        fieldsValues.add(Pair("version_telegram_lyrics", song.versionTelegramLyrics))
        fieldsValues.add(Pair("version_telegram_karaoke", song.versionTelegramKaraoke))
        fieldsValues.add(Pair("version_telegram_chords", song.versionTelegramChords))
        fieldsValues.add(Pair("version_telegram_melody", song.versionTelegramMelody))
        fieldsValues.add(Pair("id_pl_lyrics", song.idPlLyrics))
        fieldsValues.add(Pair("id_pl_karaoke", song.idPlKaraoke))
        fieldsValues.add(Pair("id_pl_chords", song.idPlChords))
        fieldsValues.add(Pair("id_pl_melody", song.idPlMelody))
        fieldsValues.add(Pair("version_pl_lyrics", song.versionPlLyrics))
        fieldsValues.add(Pair("version_pl_karaoke", song.versionPlKaraoke))
        fieldsValues.add(Pair("version_pl_chords", song.versionPlChords))
        fieldsValues.add(Pair("version_pl_melody", song.versionPlMelody))
        fieldsValues.add(Pair("id_max_lyrics", song.idMaxLyrics))
        fieldsValues.add(Pair("id_max_karaoke", song.idMaxKaraoke))
        fieldsValues.add(Pair("id_max_chords", song.idMaxChords))
        fieldsValues.add(Pair("id_max_melody", song.idMaxMelody))
        fieldsValues.add(Pair("version_max_lyrics", song.versionMaxLyrics))
        fieldsValues.add(Pair("version_max_karaoke", song.versionMaxKaraoke))
        fieldsValues.add(Pair("version_max_chords", song.versionMaxChords))
        fieldsValues.add(Pair("version_max_melody", song.versionMaxMelody))
        fieldsValues.add(Pair("id_dzen_demo", song.idDzenDemo))
        fieldsValues.add(Pair("version_dzen_demo", song.versionDzenDemo))
        fieldsValues.add(Pair("id_vk_demo", song.idVkDemo))
        fieldsValues.add(Pair("version_vk_demo", song.versionVkDemo))
        fieldsValues.add(Pair("id_telegram_demo", song.idTelegramDemo))
        fieldsValues.add(Pair("version_telegram_demo", song.versionTelegramDemo))
        fieldsValues.add(Pair("id_max_demo", song.idMaxDemo))
        fieldsValues.add(Pair("version_max_demo", song.versionMaxDemo))
        fieldsValues.add(Pair("id_status", song.idStatus))
        fieldsValues.add(Pair("source_text", song.sourceText))
        fieldsValues.add(Pair("result_text", song.resultText))
        fieldsValues.add(Pair("source_markers", song.sourceMarkers))
        fieldsValues.add(Pair("status_process_lyrics", song.statusProcessLyrics))
        fieldsValues.add(Pair("status_process_karaoke", song.statusProcessKaraoke))
        fieldsValues.add(Pair("status_process_chords", song.statusProcessChords))
        fieldsValues.add(Pair("status_process_melody", song.statusProcessMelody))
        fieldsValues.add(Pair("status_process_demo", song.statusProcessDemo))
        fieldsValues.add(Pair("tags", song.tags))
        fieldsValues.add(Pair("rate", song.rate))
        fieldsValues.add(Pair("id_tariff", song.idTariff))
        fieldsValues.add(Pair("song_type", song.songType.dbValue))
        fieldsValues.add(Pair("formatted_text_song", song.formattedTextSong))
        fieldsValues.add(Pair("formatted_text_tabs", song.formattedTextTabs))
        fieldsValues.add(Pair("formatted_text_chords", song.formattedTextChords))
        fieldsValues.add(Pair("description", song.description))
        fieldsValues.add(Pair("short_description", song.shortDescription))
        fieldsValues.add(Pair("warning", song.warning))
        // BR-108 (аудит #336, пакет PKG-S2-10): список колонок отставал от схемы — при
        // INSERT в tbl_songs/tbl_songs_sync терялись флаги доступа, связь с альбомом и
        // аудио-родитель, поэтому recordhash вставленной строки не сходился с исходной.
        // album_id — nullable FK: при null колонку не пишем (DEFAULT NULL), иначе
        // построитель превратил бы null в строку "null".
        song.albumId?.let { fieldsValues.add(Pair("album_id", it)) }
        fieldsValues.add(Pair("root_id", song.rootId))
        fieldsValues.add(Pair("free", song.free))
        fieldsValues.add(Pair("free_after_on_air", song.freeAfterOnAir))
        fieldsValues.add(Pair("audio_parent_id", song.audioParentId))
        fieldsValues.add(Pair("audio_similarity_percent", song.audioSimilarityPercent))
        fieldsValues.add(Pair("audio_delta_ms", song.audioDeltaMs))
        fieldsValues.add(Pair("audio_compare_history", song.audioCompareHistory))
        fieldsValues.add(Pair("player_readiness_flags", song.playerReadinessFlags))
        // Колонка `exclusive` остаётся непереносимой: в сущности Song нет её поля (значение
        // читается/фильтруется только сырым SQL, см. getWhereList «exclusive»). Это
        // зафиксировано в отчёте specs/373-pkg-s2-10/report.md как «за владельцем»:
        // чтобы переносить её, нужно поле в сущности и SongField.

        return "INSERT INTO tbl_songs${if (sync) "_sync" else ""} (${fieldsValues.joinToString(
            ", ",
        ) { it.first }}) OVERRIDING SYSTEM VALUE VALUES(${
            fieldsValues.joinToString(
                ", ",
            ) { if (it.second is Long) "${it.second}" else "'${it.second.toString().replace("'", "''")}'" }
        })"
    }

    /**
     * Производный цвет состояния песни — единый источник истины для всех представлений
     * (SongDTO.color / SongDTOdigest.color / поле `color` в сетке публикаций).
     *
     * Инварианты и приоритеты — [SongState]; подробное описание и обоснование —
     * [archive/docs/features/song-state-colors.md](../../../../../archive/docs/features/song-state-colors.md).
     */
    val state: SongState get() = resolveStateFor(moscowNow())

    /**
     * Резолвинг состояния для фиксированного момента времени (для тестов и batch-пересчёта).
     * Использует чистую top-level функцию [SongStateResolver.resolve] — контракт покрыт
     * `SongStateTest` без создания экземпляра `Song` (и без Spring/БД/KSS_APP).
     */
    fun resolveStateFor(now: java.util.Date): SongState =
        SongStateResolver.resolve(
            idStatus = idStatus,
            free = free,
            dateTimePublish = dateTimePublish,
            now = now,
        )

    /** Текущий момент в московском часовом поясе; выделен для подмены в тестах. */
    @Suppress("MemberVisibilityCanBePrivate")
    fun moscowNow(): java.util.Date =
        Calendar.getInstance(TimeZone.getTimeZone("Europe/Moscow")).time

    companion object {
        /** Категория логов (KARAOKE-387). */
        const val CATEGORY = "com.svoemesto.karaokeapp.model.Song"

        const val TABLE_NAME = "tbl_songs"

        /**
         * Суффиксы объектов песни, которые лежат в хранилищах: mp3-стемы и
         * публикационные картинки (KARAOKE-428).
         *
         * Ключ объекта: `$автор/$год - $альбом/$имя песни` + суффикс.
         * Множество совпадает с фактически найденными устаревшими копиями
         * (инвентаризация KARAOKE-418, замер 2026-11-12): и mp3-стемы, и
         * публикационные картинки оставались под старым путём.
         */
        internal fun storageObjectSuffixes(): List<String> =
            listOf(
                KaraokeFileType.MP3_ACCOMPANIMENT,
                KaraokeFileType.MP3_VOCAL,
                KaraokeFileType.MP3_BASS,
                KaraokeFileType.MP3_DRUMS,
                KaraokeFileType.MP3_OTHER,
            ).map { type -> "${type.suffix}.${type.extention}" } +
                PUBLICATION_PICTURE_NAME_SUFFIXES.map { suffix -> " $suffix.png" }

        /**
         * Ключи объектов песни в хранилище по префиксу и имени песни.
         *
         * @param prefix префикс пути (`$автор/$год - $альбом/`).
         * @param fileName имя файла песни.
         */
        internal fun storageObjectKeys(
            prefix: String,
            fileName: String,
        ): List<String> = storageObjectSuffixes().map { suffix -> "$prefix$fileName$suffix" }

        /**
         * Логгер операций записи песни в БД (BR-073/075/106/107, аудит #336).
         *
         * В companion — потому что используется и в инстанс-методах, и в статических
         * (`createDbInstance`).
         */
        private val persistenceLog = LoggerFactory.getLogger("infra.song.persistence")

        /**
         * Кандидаты корневого каталога песни по сохранённому `root_folder` (BR-073).
         *
         * Перебирает существующие каталоги вида `<корень из roots>/<хвост пути>`; хвосты —
         * от самого длинного к самому короткому. Чистая функция: ничего не пишет.
         */
        internal fun rootFolderCandidatePaths(
            storedRootFolder: String,
            roots: List<String> = PROJECT_ROOT_FOLDERS,
        ): List<String> {
            if (storedRootFolder.isBlank()) return emptyList()
            val segments = storedRootFolder.split("/").filter { it.isNotBlank() }
            if (segments.isEmpty()) return emptyList()
            val result = mutableListOf<String>()
            roots.forEach { root ->
                for (take in segments.size downTo 1) {
                    val candidate = (listOf(root) + segments.takeLast(take)).joinToString("/")
                    if (candidate !in result && File(candidate).isDirectory) result.add(candidate)
                }
            }
            return result
        }

        /**
         * В каталоге [candidate] лежит файл песни [fileName] (BR-073): сам файл либо
         * производное имя вида `<fileName>.flac` / `<fileName>-...` / `<fileName> ...`.
         */
        internal fun rootFolderHasSongFile(
            candidate: String,
            fileName: String,
        ): Boolean {
            if (fileName.isBlank()) return false
            val names = File(candidate).list() ?: return false
            val base = fileName
            return names.any { it == base || it == "$base.flac" || it.startsWith("$base-") || it.startsWith("$base ") }
        }

        /**
         * Единственный реальный каталог песни (по наличию её файла) среди кандидатов.
         * Возвращает `null`, если кандидатов нет или их несколько (fail-closed).
         */
        internal fun resolveRootFolderBySongFile(
            storedRootFolder: String,
            fileName: String,
            roots: List<String> = PROJECT_ROOT_FOLDERS,
        ): String? =
            rootFolderCandidatePaths(storedRootFolder, roots)
                .filter { rootFolderHasSongFile(it, fileName) }
                .singleOrNull()

        /**
         * BR-075 (аудит #336, пакет PKG-S3-22): число попыток CAS-записи одного флага
         * готовности в `player_readiness_flags`.
         *
         * Каждая попытка — чтение текущего значения колонки + `UPDATE ... WHERE <значение не
         * менялось>`. Значение меняется редко (несколько писателей на песню), поэтому трёх
         * попыток достаточно; при исчерпании — `WARN` и флаг остаётся записанным только
         * в памяти объекта (следующий пересчёт health его восстановит).
         */
        const val READINESS_FLAG_CAS_ATTEMPTS = 3

        /**
         * Читает проекцию «id_status, free, publish_date, publish_time» без материализации
         * объектов [Song].
         *
         * @param inWork `true` — только песни `id_status < 6` (состояние [SongState.IN_WORK]);
         *   `false` — только опубликованные (`id_status >= 6`). Предикат тот же, что первый
         *   шаг [SongStateResolver.resolve], поэтому отсечение по нему не меняет результат.
         */
        fun loadPublicationDateCandidates(
            database: KaraokeConnection,
            inWork: Boolean,
        ): List<PublicationDateCandidate> {
            val connection =
                database.getConnection()
                    ?: throw IllegalStateException("Невозможно установить соединение с базой данных ${database.name}")
            val sql =
                "SELECT id_status, free, publish_date, publish_time " +
                    "FROM $TABLE_NAME WHERE id_status " + if (inWork) "< 6" else ">= 6"
            val result = mutableListOf<PublicationDateCandidate>()
            connection.prepareStatement(sql).use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        result.add(
                            PublicationDateCandidate(
                                idStatus = rs.getLong("id_status"),
                                free = rs.getBoolean("free"),
                                date = rs.getString("publish_date") ?: "",
                                time = rs.getString("publish_time") ?: "",
                            ),
                        )
                    }
                }
            }
            return result
        }

        // specs/126-key-from-file (#126, OpenProject): pure-parse helper.
        // Без side-effects (БД/log), тестируется в KeyBpmFromFileCacheTest без БД.
        // Возвращает AudioAnalysisResult только если файл существует, валиден
        // И оба поля key/bpm не null. Иначе — null.
        @JvmStatic
        internal fun parseKeyBpmFileOrNull(filePath: String): AudioAnalysisResult? {
            val file = File(filePath)
            if (!file.exists()) return null
            return try {
                val text = file.readText(Charsets.UTF_8)
                val data = Json.decodeFromString(AudioAnalysisResult.serializer(), text)
                if (data.key != null && data.bpm != null) data else null
            } catch (e: Exception) {
                null
            }
        }

        // Разделитель для ключа "author_in" в getWhereList (поиск песен по НАБОРУ имён авторов —
        // используется при резолвинге алиаса автора в реальные имена, см. Author.resolveByTerm).
        // Управляющий символ, а не ';'/','/пробел, чтобы не пересечься с символами в именах авторов.
        const val AUTHOR_IN_DELIMITER = "\u0001"

        // Демо-режим онлайн-плеера (не-премиум/неавторизованный пользователь): фрагмент "первый
        // куплет (группа 0) минус отступ под фейд-ин" — см. demoFragmentStartSeconds/
        // demoFragmentEndSeconds/demoFragmentFadeInSeconds. Если границу куплета не удалось
        // определить по маркерам, либо она подозрительно короткая (обрыв разметки на первой
        // строке) — фолбэк: дефолт секунд с начала песни, без отступа.
        const val DEMO_FRAGMENT_DEFAULT_SECONDS = 60.0
        const val DEMO_FRAGMENT_MIN_SECONDS = 8.0
        const val DEMO_FRAGMENT_LEAD_IN_SECONDS = 5.0

        // Длительность окна бесплатного доступа после эфира (specs/143-song-free-access-window,
        // FR-002 spec.md) — фиксированное системное значение, НЕ настраивается на уровне песни.
        const val FREE_ACCESS_WINDOW_MONTHS = 1

        // Палитра фона строки песни на стадии жизненного цикла (idStatus 0..5 — в работе, 6.. — готово).
        // Применяется только когда `Song.state == IN_WORK` (idStatus < 6), для UI-презентации стадии;
        // готовые песни (idStatus >= 6) используют цвет, возвращаемый `Song.state.color` (DONE/TODAY/
        // ON_AIR/EXCLUSIVE). См. `archive/docs/features/song-state-colors.md` и `contracts/song-state-color.md`.
        @JvmStatic
        fun colorByIdStatus(idStatus: Long): String =
            when (idStatus) {
                0L -> "#FFFFFF" // NONE — нет данных
                1L -> "#DDA0DD" // Текст найден
                2L -> "#EE82EE" // Текст проверен
                3L -> "#98FB98" // Проект создан
                4L -> "#00FF7F" // Проект проверен
                5L -> "#D2691E" // Рендер готов
                6L -> "#00FF00" // Готово (страховка — здесь не должно оказаться, state.color приоритетнее)
                else -> "#FFFFFF"
            }

        // Автоматизация публикации в Telegram (TelegramUpdatesConsumer): сопоставление вышедшего
        // channel_post с песней/версией по СОДЕРЖИМОМУ поста, без отдельного маркера. Каждый пост,
        // подготовленный через getDescriptionTelegramHeader(), уже содержит ссылку на страницу песни
        // ($linkSM = "https://sm-karaoke.ru/song?id=<id>") и явный разделитель версии
        // (" ★♫★ ${songVersion.text} ★♫★ ${songVersion.textForDescription}") — этого достаточно для
        // точного разбора без изменения видимого текста поста.
        private val TELEGRAM_POST_SONG_ID_REGEX = Regex("""sm-karaoke\.ru/song\?id=(\d+)""")

        fun parseTelegramPostSongId(text: String): Long? =
            TELEGRAM_POST_SONG_ID_REGEX
                .find(text)
                ?.groupValues
                ?.get(1)
                ?.toLongOrNull()

        fun parseTelegramPostSongVersion(text: String): SongVersion? =
            SongVersion.entries.firstOrNull { v -> text.contains("★♫★ ${v.text} ★♫★ ${v.textForDescription}") }

        fun renameFilesIfDiff(
            settNewVersion: Song,
            settOldVersion: Song,
        ): Pair<Boolean, Boolean> {
            val rsfnNew = settNewVersion.fileName
            val rsfnOld = settOldVersion.fileName
            var was1 = false
            var was2 = false
            if (rsfnNew != rsfnOld) {
                if (Paths
                        .get(
                            settOldVersion.pathToFileLyrics,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFileLyrics,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFileLyrics).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFileKaraoke,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFileKaraoke,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFileKaraoke).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFileChords,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFileChords,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFileChords).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFileMelody,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFileMelody,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFileMelody).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFile720Lyrics,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFile720Lyrics,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFile720Lyrics).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFile720Karaoke,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFile720Karaoke,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFile720Karaoke).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFile720Chords,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFile720Chords,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFile720Chords).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFile720Melody,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFile720Melody,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFile720Melody).toFile())
                }
//                if (Paths.get(settOldVersion.pathToFileMP3Lyrics).toFile().exists()) Paths.get(settOldVersion.pathToFileMP3Lyrics).toFile().renameTo(Paths.get(settNewVersion.pathToFileMP3Lyrics).toFile())
//                if (Paths.get(settOldVersion.pathToFileMP3Karaoke).toFile().exists()) Paths.get(settOldVersion.pathToFileMP3Karaoke).toFile().renameTo(Paths.get(settNewVersion.pathToFileMP3Karaoke).toFile())
                if (Paths
                        .get(
                            settOldVersion.pathToStoreFileLyrics,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToStoreFileLyrics,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToStoreFileLyrics).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToStoreFileKaraoke,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToStoreFileKaraoke,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToStoreFileKaraoke).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToStoreFileChords,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToStoreFileChords,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToStoreFileChords).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToStoreFileMelody,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToStoreFileMelody,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToStoreFileMelody).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFileSheetsagePDF,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFileSheetsagePDF,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFileSheetsagePDF).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFileSheetsageLY,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFileSheetsageLY,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFileSheetsageLY).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFileSheetsageMIDI,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFileSheetsageMIDI,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFileSheetsageMIDI).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.pathToFileSheetsageBeattimes,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.pathToFileSheetsageBeattimes,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.pathToFileSheetsageBeattimes).toFile())
                }
//                if (Paths.get("~/Karaoke/karaoke-web/src/main/resources/static/tmp/${settNewVersion.id}.png").toFile().exists()) createVKLinkPictureWeb(settNewVersion)
//                if (Paths.get(settNewVersion.getOutputFilename(SongOutputFile.PICTUREBOOSTYFILES)).toFile().exists()) createBoostyFilesPicture(settNewVersion)
//                if (Paths.get(settNewVersion.getOutputFilename(SongOutputFile.PICTUREBOOSTYTEASER)).toFile().exists()) createBoostyTeaserPicture(settNewVersion)
                if (Paths
                        .get(
                            settNewVersion.getOutputFilename(SongOutputFile.PICTURESPONSRTEASER),
                        ).toFile()
                        .exists()
                ) {
                    createSponsrTeaserPicture(settNewVersion)
                }
                if (Paths
                        .get(
                            settNewVersion.getOutputFilename(SongOutputFile.PICTURE, SongVersion.LYRICS),
                        ).toFile()
                        .exists()
                ) {
                    createSongPicture(settNewVersion, SongVersion.LYRICS)
                }
                if (Paths
                        .get(
                            settNewVersion.getOutputFilename(SongOutputFile.PICTURE, SongVersion.KARAOKE),
                        ).toFile()
                        .exists()
                ) {
                    createSongPicture(settNewVersion, SongVersion.KARAOKE)
                }
                if (Paths
                        .get(
                            settNewVersion.getOutputFilename(SongOutputFile.PICTURE, SongVersion.CHORDS),
                        ).toFile()
                        .exists()
                ) {
                    createSongPicture(settNewVersion, SongVersion.CHORDS)
                }
                if (Paths
                        .get(
                            settNewVersion.getOutputFilename(SongOutputFile.PICTURE, SongVersion.TABS),
                        ).toFile()
                        .exists()
                ) {
                    createSongPicture(settNewVersion, SongVersion.TABS)
                }
                was1 = true
            }

            if (rsfnNew != settNewVersion.fileName) {
                settNewVersion.fileName = rsfnNew
                if (Paths
                        .get(
                            settOldVersion.fileAbsolutePath,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.fileAbsolutePath,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.fileAbsolutePath).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.oldNoStemNameWav,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.oldNoStemNameWav,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.oldNoStemNameWav).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.accompanimentNameWav,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.accompanimentNameWav,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.accompanimentNameWav).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.accompanimentNameFlac,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.accompanimentNameFlac,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.accompanimentNameFlac).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.vocalsNameWav,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.vocalsNameWav,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.vocalsNameWav).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.vocalsNameFlac,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.vocalsNameFlac,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.vocalsNameFlac).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.drumsNameWav,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.drumsNameWav,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.drumsNameWav).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.drumsNameFlac,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.drumsNameFlac,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.drumsNameFlac).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.bassNameWav,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.bassNameWav,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.bassNameWav).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.bassNameFlac,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.bassNameFlac,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.bassNameFlac).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.guitarsNameWav,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.guitarsNameWav,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.guitarsNameWav).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.guitarsNameFlac,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.guitarsNameFlac,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.guitarsNameFlac).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.otherNameWav,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.otherNameWav,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.otherNameWav).toFile())
                }
                if (Paths
                        .get(
                            settOldVersion.otherNameFlac,
                        ).toFile()
                        .exists()
                ) {
                    Paths
                        .get(
                            settOldVersion.otherNameFlac,
                        ).toFile()
                        .renameTo(Paths.get(settNewVersion.otherNameFlac).toFile())
                }
                // specs/357-folder-import-overwrite (FR-140): цикл по версиям может жить секунды
                // (несколько переименований файлов между load и save). Параллельный SongEdit мог
                // успеть обновить поля. saveToDbLocked() защищает от перезатирания.
                settNewVersion.saveToDbLocked()
                was2 = true
            }
            return Pair(was1, was2)
        }

        fun getDiff(
            settA: Song?,
            settB: Song?,
        ): List<RecordDiff> {
            val result: MutableList<RecordDiff> = mutableListOf()
            if (settA != null && settB != null) {
                if (settA.songName != settB.songName) result.add(RecordDiff("song_name", settA.songName, settB.songName))
                if (settA.author != settB.author) result.add(RecordDiff("song_author", settA.author, settB.author))
                if (settA.album != settB.album) result.add(RecordDiff("song_album", settA.album, settB.album))
                if (settA.date != settB.date) result.add(RecordDiff("publish_date", settA.date, settB.date))
                if (settA.time != settB.time) result.add(RecordDiff("publish_time", settA.time, settB.time))
                if (settA.year != settB.year) result.add(RecordDiff("song_year", settA.year, settB.year))
                if (settA.track != settB.track) result.add(RecordDiff("song_track", settA.track, settB.track))
                if (settA.key != settB.key) result.add(RecordDiff("song_tone", settA.key, settB.key))
                if (settA.bpm != settB.bpm) result.add(RecordDiff("song_bpm", settA.bpm, settB.bpm))
                if (settA.resultVersion !=
                    settB.resultVersion
                ) {
                    result.add(RecordDiff("result_version", settA.resultVersion, settB.resultVersion))
                }
                if (settA.diffBeats != settB.diffBeats) result.add(RecordDiff("diff_beats", settA.diffBeats, settB.diffBeats))
                if (settA.ms != settB.ms) result.add(RecordDiff("song_ms", settA.ms, settB.ms))
                if (settA.fileName != settB.fileName) result.add(RecordDiff("file_name", settA.fileName, settB.fileName))
                if (settA.rootFolder != settB.rootFolder) result.add(RecordDiff("root_folder", settA.rootFolder, settB.rootFolder))
                if (settA.idBoosty != settB.idBoosty) result.add(RecordDiff("id_boosty", settA.idBoosty, settB.idBoosty))
                if (settA.versionBoosty !=
                    settB.versionBoosty
                ) {
                    result.add(RecordDiff("version_boosty", settA.versionBoosty, settB.versionBoosty))
                }
                if (settA.idBoostyFiles !=
                    settB.idBoostyFiles
                ) {
                    result.add(RecordDiff("id_boosty_files", settA.idBoostyFiles, settB.idBoostyFiles))
                }
                if (settA.versionBoostyFiles !=
                    settB.versionBoostyFiles
                ) {
                    result.add(RecordDiff("version_boosty_files", settA.versionBoostyFiles, settB.versionBoostyFiles))
                }
                if (settA.idSponsr != settB.idSponsr) result.add(RecordDiff("id_sponsr", settA.idSponsr, settB.idSponsr))
                if (settA.versionSponsr !=
                    settB.versionSponsr
                ) {
                    result.add(RecordDiff("version_sponsr", settA.versionSponsr, settB.versionSponsr))
                }
                if (settA.indexTabsVariant !=
                    settB.indexTabsVariant
                ) {
                    result.add(RecordDiff("index_tabs_variant", settA.indexTabsVariant, settB.indexTabsVariant))
                }
                if (settA.idVk != settB.idVk) result.add(RecordDiff("id_vk", settA.idVk, settB.idVk))
                if (settA.idDzenLyrics !=
                    settB.idDzenLyrics
                ) {
                    result.add(RecordDiff("id_dzen_lyrics", settA.idDzenLyrics, settB.idDzenLyrics))
                }
                if (settA.idDzenKaraoke !=
                    settB.idDzenKaraoke
                ) {
                    result.add(RecordDiff("id_dzen_karaoke", settA.idDzenKaraoke, settB.idDzenKaraoke))
                }
                if (settA.idDzenChords !=
                    settB.idDzenChords
                ) {
                    result.add(RecordDiff("id_dzen_chords", settA.idDzenChords, settB.idDzenChords))
                }
                if (settA.idDzenMelody !=
                    settB.idDzenMelody
                ) {
                    result.add(RecordDiff("id_dzen_melody", settA.idDzenMelody, settB.idDzenMelody))
                }
                if (settA.versionDzenLyrics !=
                    settB.versionDzenLyrics
                ) {
                    result.add(RecordDiff("version_dzen_lyrics", settA.versionDzenLyrics, settB.versionDzenLyrics))
                }
                if (settA.versionDzenKaraoke !=
                    settB.versionDzenKaraoke
                ) {
                    result.add(RecordDiff("version_dzen_karaoke", settA.versionDzenKaraoke, settB.versionDzenKaraoke))
                }
                if (settA.versionDzenChords !=
                    settB.versionDzenChords
                ) {
                    result.add(RecordDiff("version_dzen_chords", settA.versionDzenChords, settB.versionDzenChords))
                }
                if (settA.versionDzenMelody !=
                    settB.versionDzenMelody
                ) {
                    result.add(RecordDiff("version_dzen_melody", settA.versionDzenMelody, settB.versionDzenMelody))
                }
                if (settA.idVkLyrics != settB.idVkLyrics) result.add(RecordDiff("id_vk_lyrics", settA.idVkLyrics, settB.idVkLyrics))
                if (settA.idVkKaraoke != settB.idVkKaraoke) result.add(RecordDiff("id_vk_karaoke", settA.idVkKaraoke, settB.idVkKaraoke))
                if (settA.idVkChords != settB.idVkChords) result.add(RecordDiff("id_vk_chords", settA.idVkChords, settB.idVkChords))
                if (settA.idVkMelody != settB.idVkMelody) result.add(RecordDiff("id_vk_melody", settA.idVkMelody, settB.idVkMelody))
                if (settA.versionVkLyrics !=
                    settB.versionVkLyrics
                ) {
                    result.add(RecordDiff("version_vk_lyrics", settA.versionVkLyrics, settB.versionVkLyrics))
                }
                if (settA.versionVkKaraoke !=
                    settB.versionVkKaraoke
                ) {
                    result.add(RecordDiff("version_vk_karaoke", settA.versionVkKaraoke, settB.versionVkKaraoke))
                }
                if (settA.versionVkChords !=
                    settB.versionVkChords
                ) {
                    result.add(RecordDiff("version_vk_chords", settA.versionVkChords, settB.versionVkChords))
                }
                if (settA.versionVkMelody !=
                    settB.versionVkMelody
                ) {
                    result.add(RecordDiff("version_vk_melody", settA.versionVkMelody, settB.versionVkMelody))
                }
                if (settA.idTelegramLyrics !=
                    settB.idTelegramLyrics
                ) {
                    result.add(RecordDiff("id_telegram_lyrics", settA.idTelegramLyrics, settB.idTelegramLyrics))
                }
                if (settA.idTelegramKaraoke !=
                    settB.idTelegramKaraoke
                ) {
                    result.add(RecordDiff("id_telegram_karaoke", settA.idTelegramKaraoke, settB.idTelegramKaraoke))
                }
                if (settA.idTelegramChords !=
                    settB.idTelegramChords
                ) {
                    result.add(RecordDiff("id_telegram_chords", settA.idTelegramChords, settB.idTelegramChords))
                }
                if (settA.idTelegramMelody !=
                    settB.idTelegramMelody
                ) {
                    result.add(RecordDiff("id_telegram_melody", settA.idTelegramMelody, settB.idTelegramMelody))
                }
                // Фаза 2 автопубликации (specs/113-telegram-demo-publish): demo-message_id для
                // всех 4 площадок (dzen/vk/telegram/max). Без этого getDiff() возвращает пустой diff
                // и saveToDb() не делает UPDATE — поля остаются в памяти, но не попадают в БД.
                if (settA.idTelegramDemo !=
                    settB.idTelegramDemo
                ) {
                    result.add(RecordDiff("id_telegram_demo", settA.idTelegramDemo, settB.idTelegramDemo))
                }
                if (settA.idDzenDemo !=
                    settB.idDzenDemo
                ) {
                    result.add(RecordDiff("id_dzen_demo", settA.idDzenDemo, settB.idDzenDemo))
                }
                if (settA.idVkDemo !=
                    settB.idVkDemo
                ) {
                    result.add(RecordDiff("id_vk_demo", settA.idVkDemo, settB.idVkDemo))
                }
                if (settA.idMaxDemo !=
                    settB.idMaxDemo
                ) {
                    result.add(RecordDiff("id_max_demo", settA.idMaxDemo, settB.idMaxDemo))
                }
                if (settA.versionTelegramLyrics !=
                    settB.versionTelegramLyrics
                ) {
                    result.add(RecordDiff("version_telegram_lyrics", settA.versionTelegramLyrics, settB.versionTelegramLyrics))
                }
                if (settA.versionTelegramKaraoke !=
                    settB.versionTelegramKaraoke
                ) {
                    result.add(RecordDiff("version_telegram_karaoke", settA.versionTelegramKaraoke, settB.versionTelegramKaraoke))
                }
                if (settA.versionTelegramChords !=
                    settB.versionTelegramChords
                ) {
                    result.add(RecordDiff("version_telegram_chords", settA.versionTelegramChords, settB.versionTelegramChords))
                }
                if (settA.versionTelegramMelody !=
                    settB.versionTelegramMelody
                ) {
                    result.add(RecordDiff("version_telegram_melody", settA.versionTelegramMelody, settB.versionTelegramMelody))
                }
                // Фаза 2 автопубликации (specs/113-telegram-demo-publish): version_*_demo для
                // всех 4 площадок (dzen/vk/telegram/max). Аналогично id_*_demo выше — без этого
                // getDiff() не видит изменений version и saveToDb() не делает UPDATE.
                if (settA.versionTelegramDemo !=
                    settB.versionTelegramDemo
                ) {
                    result.add(RecordDiff("version_telegram_demo", settA.versionTelegramDemo, settB.versionTelegramDemo))
                }
                if (settA.versionDzenDemo !=
                    settB.versionDzenDemo
                ) {
                    result.add(RecordDiff("version_dzen_demo", settA.versionDzenDemo, settB.versionDzenDemo))
                }
                if (settA.versionVkDemo !=
                    settB.versionVkDemo
                ) {
                    result.add(RecordDiff("version_vk_demo", settA.versionVkDemo, settB.versionVkDemo))
                }
                if (settA.versionMaxDemo !=
                    settB.versionMaxDemo
                ) {
                    result.add(RecordDiff("version_max_demo", settA.versionMaxDemo, settB.versionMaxDemo))
                }
                if (settA.idPlLyrics != settB.idPlLyrics) result.add(RecordDiff("id_pl_lyrics", settA.idPlLyrics, settB.idPlLyrics))
                if (settA.idPlKaraoke != settB.idPlKaraoke) result.add(RecordDiff("id_pl_karaoke", settA.idPlKaraoke, settB.idPlKaraoke))
                if (settA.idPlChords != settB.idPlChords) result.add(RecordDiff("id_pl_chords", settA.idPlChords, settB.idPlChords))
                if (settA.idPlMelody != settB.idPlMelody) result.add(RecordDiff("id_pl_melody", settA.idPlMelody, settB.idPlMelody))
                if (settA.versionPlLyrics !=
                    settB.versionPlLyrics
                ) {
                    result.add(RecordDiff("version_pl_lyrics", settA.versionPlLyrics, settB.versionPlLyrics))
                }
                if (settA.versionPlKaraoke !=
                    settB.versionPlKaraoke
                ) {
                    result.add(RecordDiff("version_pl_karaoke", settA.versionPlKaraoke, settB.versionPlKaraoke))
                }
                if (settA.versionPlChords !=
                    settB.versionPlChords
                ) {
                    result.add(RecordDiff("version_pl_chords", settA.versionPlChords, settB.versionPlChords))
                }
                if (settA.versionPlMelody !=
                    settB.versionPlMelody
                ) {
                    result.add(RecordDiff("version_pl_melody", settA.versionPlMelody, settB.versionPlMelody))
                }
                if (settA.idMaxLyrics != settB.idMaxLyrics) result.add(RecordDiff("id_max_lyrics", settA.idMaxLyrics, settB.idMaxLyrics))
                if (settA.idMaxKaraoke !=
                    settB.idMaxKaraoke
                ) {
                    result.add(RecordDiff("id_max_karaoke", settA.idMaxKaraoke, settB.idMaxKaraoke))
                }
                if (settA.idMaxChords != settB.idMaxChords) result.add(RecordDiff("id_max_chords", settA.idMaxChords, settB.idMaxChords))
                if (settA.idMaxMelody != settB.idMaxMelody) result.add(RecordDiff("id_max_melody", settA.idMaxMelody, settB.idMaxMelody))
                if (settA.versionMaxLyrics !=
                    settB.versionMaxLyrics
                ) {
                    result.add(RecordDiff("version_max_lyrics", settA.versionMaxLyrics, settB.versionMaxLyrics))
                }
                if (settA.versionMaxKaraoke !=
                    settB.versionMaxKaraoke
                ) {
                    result.add(RecordDiff("version_max_karaoke", settA.versionMaxKaraoke, settB.versionMaxKaraoke))
                }
                if (settA.versionMaxChords !=
                    settB.versionMaxChords
                ) {
                    result.add(RecordDiff("version_max_chords", settA.versionMaxChords, settB.versionMaxChords))
                }
                if (settA.versionMaxMelody !=
                    settB.versionMaxMelody
                ) {
                    result.add(RecordDiff("version_max_melody", settA.versionMaxMelody, settB.versionMaxMelody))
                }
                if (settA.idStatus != settB.idStatus) result.add(RecordDiff("id_status", settA.idStatus, settB.idStatus))
                if (settA.sourceText != settB.sourceText) result.add(RecordDiff("source_text", settA.sourceText, settB.sourceText))
                if (settA.resultText != settB.resultText) result.add(RecordDiff("result_text", settA.resultText, settB.resultText))
                if (settA.sourceMarkers !=
                    settB.sourceMarkers
                ) {
                    result.add(RecordDiff("source_markers", settA.sourceMarkers, settB.sourceMarkers))
                }
                if (settA.statusProcessLyrics !=
                    settB.statusProcessLyrics
                ) {
                    result.add(RecordDiff("status_process_lyrics", settA.statusProcessLyrics, settB.statusProcessLyrics))
                }
                if (settA.statusProcessKaraoke !=
                    settB.statusProcessKaraoke
                ) {
                    result.add(RecordDiff("status_process_karaoke", settA.statusProcessKaraoke, settB.statusProcessKaraoke))
                }
                if (settA.statusProcessChords !=
                    settB.statusProcessChords
                ) {
                    result.add(RecordDiff("status_process_chords", settA.statusProcessChords, settB.statusProcessChords))
                }
                if (settA.statusProcessMelody !=
                    settB.statusProcessMelody
                ) {
                    result.add(RecordDiff("status_process_melody", settA.statusProcessMelody, settB.statusProcessMelody))
                }
                if (settA.statusProcessDemo !=
                    settB.statusProcessDemo
                ) {
                    result.add(RecordDiff("status_process_demo", settA.statusProcessDemo, settB.statusProcessDemo))
                }
                if (settA.tags != settB.tags) result.add(RecordDiff("tags", settA.tags, settB.tags))
                if (settA.rate != settB.rate) result.add(RecordDiff("rate", settA.rate, settB.rate))
                if (settA.formattedTextSong !=
                    settB.formattedTextSong
                ) {
                    result.add(RecordDiff("formatted_text_song", settA.formattedTextSong, settB.formattedTextSong))
                }
                if (settA.formattedTextTabs !=
                    settB.formattedTextTabs
                ) {
                    result.add(RecordDiff("formatted_text_tabs", settA.formattedTextTabs, settB.formattedTextTabs))
                }
                if (settA.formattedTextChords !=
                    settB.formattedTextChords
                ) {
                    result.add(RecordDiff("formatted_text_chords", settA.formattedTextChords, settB.formattedTextChords))
                }
                if (settA.description != settB.description) result.add(RecordDiff("description", settA.description, settB.description))
                if (settA.shortDescription !=
                    settB.shortDescription
                ) {
                    result.add(RecordDiff("short_description", settA.shortDescription, settB.shortDescription))
                }
                if (settA.warning != settB.warning) result.add(RecordDiff("warning", settA.warning, settB.warning))
                // specs/277-song-name-censored: цензурированное название — отдельное поле, не вычисляется
                // из song_name (может быть ручная правка в SongEdit). ВАЖНО для sync: без этого
                // UPDATE SET не включает song_name_censored, и изменения не доходят до REMOTE.
                if (settA.songNameCensored != settB.songNameCensored) {
                    result.add(RecordDiff("song_name_censored", settA.songNameCensored, settB.songNameCensored))
                }
                if (settA.rootId != settB.rootId) result.add(RecordDiff("root_id", settA.rootId, settB.rootId))
                if (settA.audioParentId !=
                    settB.audioParentId
                ) {
                    result.add(RecordDiff("audio_parent_id", settA.audioParentId, settB.audioParentId))
                }
                if (settA.audioSimilarityPercent !=
                    settB.audioSimilarityPercent
                ) {
                    result.add(RecordDiff("audio_similarity_percent", settA.audioSimilarityPercent, settB.audioSimilarityPercent))
                }
                if (settA.albumId != settB.albumId) result.add(RecordDiff("album_id", settA.albumId, settB.albumId))
                if (settA.audioDeltaMs !=
                    settB.audioDeltaMs
                ) {
                    result.add(RecordDiff("audio_delta_ms", settA.audioDeltaMs, settB.audioDeltaMs))
                }
                if (settA.audioCompareHistory !=
                    settB.audioCompareHistory
                ) {
                    result.add(RecordDiff("audio_compare_history", settA.audioCompareHistory, settB.audioCompareHistory))
                }
                if (settA.free != settB.free) result.add(RecordDiff("free", settA.free, settB.free))
                if (settA.freeAfterOnAir != settB.freeAfterOnAir) result.add(RecordDiff("free_after_on_air", settA.freeAfterOnAir, settB.freeAfterOnAir))
                if (settA.playerReadinessFlags != settB.playerReadinessFlags) {
                    // BR-075 (аудит #336, пакет PKG-S3-22): поле НЕ пишется diff-обновлением.
                    // Флаги готовности пишутся только атомарным CAS-вызовом (см.
                    // setReadinessFlagValue): общее JSON-поле при записи «всей строки» затирало
                    // ключи, записанные параллельным потоком. Diff остаётся диагностическим
                    // (recordDiffRealField = false) — значение видно в SSE, но в UPDATE не попадает.
                    result.add(RecordDiff("player_readiness_flags", settA.playerReadinessFlags, settB.playerReadinessFlags, false))
                }
                if (settA.idTariff != settB.idTariff) result.add(RecordDiff("id_tariff", settA.idTariff, settB.idTariff))
                if (settA.songType != settB.songType) result.add(RecordDiff("song_type", settA.songType.dbValue, settB.songType.dbValue))

                if (settA.status != settB.status) result.add(RecordDiff("status", settA.status, settB.status, false))
                if (settA.color != settB.color) result.add(RecordDiff("color", settA.color, settB.color, false))
                if (settA.processColorMeltLyrics !=
                    settB.processColorMeltLyrics
                ) {
                    result.add(RecordDiff("processColorMeltLyrics", settA.processColorMeltLyrics, settB.processColorMeltLyrics, false))
                }
                if (settA.processColorMeltKaraoke !=
                    settB.processColorMeltKaraoke
                ) {
                    result.add(
                        RecordDiff("processColorMeltKaraoke", settA.processColorMeltKaraoke, settB.processColorMeltKaraoke, false),
                    )
                }
                if (settA.processColorMeltChords !=
                    settB.processColorMeltChords
                ) {
                    result.add(RecordDiff("processColorMeltChords", settA.processColorMeltChords, settB.processColorMeltChords, false))
                }
                if (settA.processColorMeltMelody !=
                    settB.processColorMeltMelody
                ) {
                    result.add(RecordDiff("processColorMeltMelody", settA.processColorMeltMelody, settB.processColorMeltMelody, false))
                }
                if (settA.processColorPlayerDemo !=
                    settB.processColorPlayerDemo
                ) {
                    result.add(RecordDiff("processColorPlayerDemo", settA.processColorPlayerDemo, settB.processColorPlayerDemo, false))
                }
                if (settA.processColorDzenLyrics !=
                    settB.processColorDzenLyrics
                ) {
                    result.add(RecordDiff("processColorDzenLyrics", settA.processColorDzenLyrics, settB.processColorDzenLyrics, false))
                }
                if (settA.processColorDzenKaraoke !=
                    settB.processColorDzenKaraoke
                ) {
                    result.add(
                        RecordDiff("processColorDzenKaraoke", settA.processColorDzenKaraoke, settB.processColorDzenKaraoke, false),
                    )
                }
                if (settA.processColorDzenChords !=
                    settB.processColorDzenChords
                ) {
                    result.add(RecordDiff("processColorDzenChords", settA.processColorDzenChords, settB.processColorDzenChords, false))
                }
                if (settA.processColorDzenMelody !=
                    settB.processColorDzenMelody
                ) {
                    result.add(RecordDiff("processColorDzenMelody", settA.processColorDzenMelody, settB.processColorDzenMelody, false))
                }
                if (settA.processColorVkLyrics !=
                    settB.processColorVkLyrics
                ) {
                    result.add(RecordDiff("processColorVkLyrics", settA.processColorVkLyrics, settB.processColorVkLyrics, false))
                }
                if (settA.processColorVkKaraoke !=
                    settB.processColorVkKaraoke
                ) {
                    result.add(RecordDiff("processColorVkKaraoke", settA.processColorVkKaraoke, settB.processColorVkKaraoke, false))
                }
                if (settA.processColorVkChords !=
                    settB.processColorVkChords
                ) {
                    result.add(RecordDiff("processColorVkChords", settA.processColorVkChords, settB.processColorVkChords, false))
                }
                if (settA.processColorVkMelody !=
                    settB.processColorVkMelody
                ) {
                    result.add(RecordDiff("processColorVkMelody", settA.processColorVkMelody, settB.processColorVkMelody, false))
                }
                if (settA.processColorTelegramLyrics !=
                    settB.processColorTelegramLyrics
                ) {
                    result.add(
                        RecordDiff(
                            "processColorTelegramLyrics",
                            settA.processColorTelegramLyrics,
                            settB.processColorTelegramLyrics,
                            false,
                        ),
                    )
                }
                if (settA.processColorTelegramKaraoke !=
                    settB.processColorTelegramKaraoke
                ) {
                    result.add(
                        RecordDiff(
                            "processColorTelegramKaraoke",
                            settA.processColorTelegramKaraoke,
                            settB.processColorTelegramKaraoke,
                            false,
                        ),
                    )
                }
                if (settA.processColorTelegramChords !=
                    settB.processColorTelegramChords
                ) {
                    result.add(
                        RecordDiff(
                            "processColorTelegramChords",
                            settA.processColorTelegramChords,
                            settB.processColorTelegramChords,
                            false,
                        ),
                    )
                }
                if (settA.processColorTelegramMelody !=
                    settB.processColorTelegramMelody
                ) {
                    result.add(
                        RecordDiff(
                            "processColorTelegramMelody",
                            settA.processColorTelegramMelody,
                            settB.processColorTelegramMelody,
                            false,
                        ),
                    )
                }
                if (settA.processColorVk !=
                    settB.processColorVk
                ) {
                    result.add(RecordDiff("processColorVk", settA.processColorVk, settB.processColorVk, false))
                }
                if (settA.processColorBoosty !=
                    settB.processColorBoosty
                ) {
                    result.add(RecordDiff("processColorBoosty", settA.processColorBoosty, settB.processColorBoosty, false))
                }
                if (settA.processColorSponsr !=
                    settB.processColorSponsr
                ) {
                    result.add(RecordDiff("processColorSponsr", settA.processColorSponsr, settB.processColorSponsr, false))
                }
                if (settA.processColorPlLyrics !=
                    settB.processColorPlLyrics
                ) {
                    result.add(RecordDiff("processColorPlLyrics", settA.processColorPlLyrics, settB.processColorPlLyrics, false))
                }
                if (settA.processColorPlKaraoke !=
                    settB.processColorPlKaraoke
                ) {
                    result.add(RecordDiff("processColorPlKaraoke", settA.processColorPlKaraoke, settB.processColorPlKaraoke, false))
                }
                if (settA.processColorPlChords !=
                    settB.processColorPlChords
                ) {
                    result.add(RecordDiff("processColorPlChords", settA.processColorPlChords, settB.processColorPlChords, false))
                }
                if (settA.processColorPlMelody !=
                    settB.processColorPlMelody
                ) {
                    result.add(RecordDiff("processColorPlMelody", settA.processColorPlMelody, settB.processColorPlMelody, false))
                }
            }
            return result
        }

        fun getLastUpdated(
            lastTime: Long? = null,
            database: KaraokeConnection,
        ): List<Int> {
            if (lastTime == null) return emptyList()

            val connection = database.getConnection()
            if (connection == null) {
                println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                return emptyList()
            }
            var statement: Statement? = null
            var rs: ResultSet? = null
            val sql: String

            val result: MutableList<Int> = mutableListOf()

            try {
                statement = connection.createStatement()
                sql = "SELECT id FROM tbl_songs WHERE last_update > '${Timestamp(lastTime)}'::timestamp"
                rs = statement.executeQuery(sql)
                while (rs.next()) {
                    result.add(rs.getInt("id"))
                }
                return result
            } catch (e: SQLException) {
                AppLog.warn(
                    category = CATEGORY,
                    code = "SONG-DB-001",
                    event = "song.db.failed",
                    fields = mapOf("operation" to "getLastUpdated"),
                    error = e,
                )
            } finally {
                try {
                    rs?.close() // close result set
                    statement?.close() // close statement
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "SONG-DB-001",
                        event = "song.db.failed",
                        fields = mapOf("operation" to "getLastUpdated"),
                        error = e,
                    )
                }
            }
            return emptyList()
        }

        /**
         * Создание записи песни в БД (INSERT + RETURNING id) — BR-107 (аудит #336).
         *
         * Раньше `catch (_: Exception)` ловил ЛЮБУЮ ошибку INSERT (NOT NULL, длина, тип,
         * конфликт), «лечил» сиквенс и возвращал `null`: INSERT не выполнен, `song.id` оставался
         * `0`, а вызывающий (импорт папки, создание песни) продолжал работать с несохранённым
         * объектом и ставил процессы с `songId = 0`.
         *
         * Теперь:
         * - ловится ТОЛЬКО [SQLException];
         * - «починка» сиквенса применяется только к рассинхрону последовательности
         *   (нарушение уникальности при `last_value` сиквенса позади `max(id)`);
         * - остальные ошибки INSERT **пробрасываются наружу** — их нельзя превращать в «null»;
         * - `null` возвращается только когда строка действительно не вставлена
         *   (пустые `generatedKeys`).
         *
         * @return созданная песня с проставленным `id` или `null` (строка не вставлена)
         * @throws SQLException ошибка INSERT, не связанная с рассинхроном сиквенса
         */

        /**
         * Починка рассинхрона последовательности `tbl_songs_id_seq` (BR-107).
         *
         * @return `true`, если последовательность была позади `max(id)` и перезапущена
         */
        private fun repairSongIdSequenceIfOutOfSync(connection: Connection): Boolean {
            connection.createStatement().use { statement ->
                val lastId =
                    statement.executeQuery("select max(id) as last_value from tbl_songs;").use { rs ->
                        if (rs.next()) rs.getLong("last_value") else 0L
                    }
                val lastSeq =
                    statement.executeQuery("select last_value from tbl_songs_id_seq;").use { rs ->
                        if (rs.next()) rs.getLong("last_value") else 0L
                    }
                if (lastSeq < lastId) {
                    statement.execute("alter sequence tbl_songs_id_seq restart with ${lastId + 1};")
                    return true
                }
            }
            return false
        }

        fun createDbInstance(
            song: Song,
            database: KaraokeConnection,
        ): Song? {
            val sql = song.getSqlToInsert()

            val connection = database.getConnection()
            if (connection == null) {
                println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                return null
            }
            val ps = connection.prepareStatement(sql)
            try {
                ps.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS)
            } catch (e: SQLException) {
                // BR-107: рассинхрон сиквенса — единственная ситуация, которую можно «починить».
                val isDuplicateKey = e.sqlState == "23505" || (e.message?.contains("duplicate key") == true)
                if (!isDuplicateKey || !repairSongIdSequenceIfOutOfSync(connection)) {
                    ps.close()
                    throw e
                }
                ps.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS)
            }
            val generatedId =
                try {
                    ps.generatedKeys.use { rs ->
                        if (rs.next()) rs.getInt(1) else -1
                    }
                } catch (e: Exception) {
                    -1
                }
            ps.close()

            val result =
                if (generatedId > 0 && song.id <= 0) {
                    song.fields[SongField.ID] = generatedId.toString()
                    song
                } else {
                    null
                }

            if (result == null) {
                println(
                    "[${Timestamp.from(Instant.now())}] WARN song.insert.no_generated_key: песня НЕ вставлена " +
                        "(generatedKeys пуст) — id остался 0",
                )
                return null
            }
            result?.let {
                val messageRecordAdd =
                    SseNotification.recordAdd(
                        RecordAddMessage(
                            tableName = "tbl_songs",
                            recordId = result.id,
                            databaseName = database.name,
                            record = result.toDTO(),
                        ),
                    )
                SNS.send(messageRecordAdd)
            }

            return result
        }

        fun loadListAuthors(
            withSkiped: Boolean = true,
            isSpecialOrder: Boolean? = null,
            database: KaraokeConnection,
        ): List<String> {
            val connection = database.getConnection()
            if (connection == null) {
                println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                return emptyList()
            }
            var statement: Statement? = null
            var rs: ResultSet? = null
            var sql: String

            try {
                statement = connection.createStatement()
                sql =
                    when {
                        // from tbl_songs (с skip-фильтром по умолчанию); опционально только спецзаказные
                        withSkiped && isSpecialOrder == null -> "select DISTINCT song_author from tbl_songs order by song_author"
                        withSkiped && isSpecialOrder == true ->
                            "select DISTINCT song_author from tbl_songs where song_author in (select author from tbl_authors where is_special_order = true) order by song_author"
                        withSkiped && isSpecialOrder == false ->
                            "select DISTINCT song_author from tbl_songs where song_author in (select author from tbl_authors where is_special_order = false) order by song_author"
                        // from tbl_authors (фильтрованные по skip); опционально по is_special_order
                        !withSkiped && isSpecialOrder == null -> "select DISTINCT author as song_author from tbl_authors where skip = false order by author"
                        !withSkiped && isSpecialOrder == true -> "select DISTINCT author as song_author from tbl_authors where skip = false and is_special_order = true order by author"
                        !withSkiped && isSpecialOrder == false -> "select DISTINCT author as song_author from tbl_authors where skip = false and is_special_order = false order by author"
                        else -> "select DISTINCT author as song_author from tbl_authors where skip = false order by author"
                    }

                rs = statement.executeQuery(sql)
                val result: MutableList<String> = mutableListOf()
                while (rs.next()) {
                    result.add(rs.getString("song_author"))
                }
                result.sort()
                return result
            } catch (e: SQLException) {
                AppLog.warn(
                    category = CATEGORY,
                    code = "SONG-DB-001",
                    event = "song.db.failed",
                    fields = mapOf("operation" to "loadListAuthors"),
                    error = e,
                )
            } finally {
                try {
                    rs?.close() // close result set
                    statement?.close() // close statement
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "SONG-DB-001",
                        event = "song.db.failed",
                        fields = mapOf("operation" to "loadListAuthors"),
                        error = e,
                    )
                }
            }
            return emptyList()
        }

        // Количество песен в базе по каждому автору (song_author -> count). Один запрос с GROUP BY.
        //
        // @param onlyPublished при true считает только песни со статусом готовности >= 6 (то же
        // определение «в коллекции», что и в [Zakroma.getZakroma]) — используется для подписи
        // плашки автора в закромах на проде, чтобы счётчик не включал ещё не готовые песни.
        //
        // Pass 297: помечена как legacy — используется в PublicApiController:443 (metaExpectedCount).
        // TODO: перевести на Author.loadAuthorTilesWithCounts() (Pass 286) как follow-up.
        fun loadAuthorSongCounts(
            isSpecialOrder: Boolean? = null,
            onlyPublished: Boolean = false,
            database: KaraokeConnection,
        ): Map<String, Long> {
            val connection = database.getConnection()
            if (connection == null) {
                println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                return emptyMap()
            }
            var statement: Statement? = null
            var rs: ResultSet? = null
            try {
                statement = connection.createStatement()
                val where = mutableListOf<String>()
                when (isSpecialOrder) {
                    true -> where += "song_author in (select author from tbl_authors where is_special_order = true)"
                    false -> where += "song_author in (select author from tbl_authors where is_special_order = false)"
                    null -> {}
                }
                if (onlyPublished) where += "id_status >= 6"
                val whereClause = if (where.isNotEmpty()) "where ${where.joinToString(" AND ")}" else ""
                val sql = "select song_author, count(*) as cnt from tbl_songs $whereClause group by song_author"
                rs = statement.executeQuery(sql)
                val result: MutableMap<String, Long> = mutableMapOf()
                while (rs.next()) {
                    result[rs.getString("song_author")] = rs.getLong("cnt")
                }
                return result
            } catch (e: SQLException) {
                AppLog.warn(
                    category = CATEGORY,
                    code = "SONG-DB-001",
                    event = "song.db.failed",
                    fields = mapOf("operation" to "loadAuthorSongCounts"),
                    error = e,
                )
            } finally {
                try {
                    rs?.close()
                    statement?.close()
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "SONG-DB-001",
                        event = "song.db.failed",
                        fields = mapOf("operation" to "loadAuthorSongCounts"),
                        error = e,
                    )
                }
            }
            return emptyMap()
        }

        fun loadListAlbums(database: KaraokeConnection): List<String> {
            val connection = database.getConnection()
            if (connection == null) {
                println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                return emptyList()
            }
            var statement: Statement? = null
            var rs: ResultSet? = null
            var sql: String

            try {
                statement = connection.createStatement()
                sql = "select DISTINCT song_album from tbl_songs order by song_album"

                rs = statement.executeQuery(sql)
                val result: MutableList<String> = mutableListOf()
                while (rs.next()) {
                    result.add(rs.getString("song_album"))
                }
                result.sort()
                return result
            } catch (e: SQLException) {
                AppLog.warn(
                    category = CATEGORY,
                    code = "SONG-DB-001",
                    event = "song.db.failed",
                    fields = mapOf("operation" to "loadListAlbums"),
                    error = e,
                )
            } finally {
                try {
                    rs?.close() // close result set
                    statement?.close() // close statement
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "SONG-DB-001",
                        event = "song.db.failed",
                        fields = mapOf("operation" to "loadListAlbums"),
                        error = e,
                    )
                }
            }
            return emptyList()
        }

        @Suppress("unused")
        fun loadListIds(database: KaraokeConnection): List<Long> {
            val connection = database.getConnection()
            if (connection == null) {
                println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                return emptyList()
            }
            var statement: Statement? = null
            var rs: ResultSet? = null
            var sql: String

            try {
                statement = connection.createStatement()
                sql = "select id from tbl_songs"

                rs = statement.executeQuery(sql)
                val result: MutableList<Long> = mutableListOf()
                while (rs.next()) {
                    result.add(rs.getLong("id"))
                }
                return result
            } catch (e: SQLException) {
                AppLog.warn(
                    category = CATEGORY,
                    code = "SONG-DB-001",
                    event = "song.db.failed",
                    fields = mapOf("operation" to "loadListIds"),
                    error = e,
                )
            } finally {
                try {
                    rs?.close() // close result set
                    statement?.close() // close statement
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "SONG-DB-001",
                        event = "song.db.failed",
                        fields = mapOf("operation" to "loadListIds"),
                        error = e,
                    )
                }
            }
            return emptyList()
        }

        fun listHashes(
            database: KaraokeConnection,
            whereText: String = "",
        ): List<RecordHash>? {
            var result: MutableList<RecordHash>? = mutableListOf()
            val sql = "SELECT id, recordhash FROM tbl_songs $whereText"

            val connection = database.getConnection()
            if (connection == null) {
                println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                return null
            }
            var statement: Statement? = null
            var rs: ResultSet? = null

            try {
                statement = connection.createStatement()

                println("[${Timestamp.from(Instant.now())}] Запрос хешей...")
                rs = statement.executeQuery(sql)
                var cnt = 0
                while (rs.next()) {
                    cnt++
                    result!!.add(RecordHash(id = rs.getLong("id"), recordhash = rs.getString("recordhash")))
                }
                println("[${Timestamp.from(Instant.now())}] Получено хешей: $cnt")
            } catch (e: SQLException) {
                AppLog.warn(
                    category = CATEGORY,
                    code = "SONG-DB-001",
                    event = "song.db.failed",
                    fields = mapOf("operation" to "listHashes"),
                    error = e,
                )
                result = null
            } finally {
                try {
                    rs?.close() // close result set
                    statement?.close() // close statement
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "SONG-DB-001",
                        event = "song.db.failed",
                        fields = mapOf("operation" to "listHashes"),
                        error = e,
                    )
                }
            }
            return result
        }

        // Дешёвое точечное чтение флага «доступна для новости» одной песни (specs/101-song-news-flag)
        // — без загрузки полного Song (стемы/маркеры/base64), нужно только для before/after-сравнения
        // в MainController.doChangeRecords перед применением UPDATE к tbl_songs. Отсутствие строки или
        // самого ключа в JSON трактуется как false (тот же дефолт, что и readinessFlag() у экземпляра).
        fun readNewsAvailableFlag(
            songId: Long,
            database: KaraokeConnection,
        ): Boolean {
            val connection = database.getConnection() ?: return false
            return try {
                connection.prepareStatement("SELECT player_readiness_flags FROM tbl_songs WHERE id = ?").use { ps ->
                    ps.setLong(1, songId)
                    ps.executeQuery().use { rs ->
                        if (!rs.next()) return false
                        val raw = rs.getString("player_readiness_flags")?.ifBlank { "{}" } ?: "{}"
                        val flags =
                            try {
                                Json.decodeFromString(MapSerializer(String.serializer(), Boolean.serializer()), raw)
                            } catch (_: Exception) {
                                emptyMap()
                            }
                        flags["newsAvailableAnnounced"] == true
                    }
                }
            } catch (e: SQLException) {
                println("Song.readNewsAvailableFlag SQLException: ${e.message}")
                false
            }
        }

        /**
         * Собрать `WHERE`-условие для [loadListFromDb] / [countMatchingAttr] из
         * фильтров `args` (BR-100).
         *
         * Все значения HTTP-фильтров уходят в `PreparedStatement` как `?`
         * (сами значения — в [SqlWhere.params]); в SQL остаются только имена
         * колонок-констант. Числовые фильтры (`ids`, `album_id`, `song_bpm`,
         * `song_tone`, `song_year`, `song_track`, `filter_*`) приводятся к `Long`,
         * операторы сравнения — белый список `>=|>|<=|<|!=`, флаги — только
         * `+`/`-`. Невалидное значение даёт `1=0` (пустая выборка), а не
         * расширение фильтра.
         *
         * @param tableName имя таблицы (`tbl_songs`).
         * @param args карта фильтров из контроллера.
         * @param sync `true` — таблица `tbl_songs_sync`.
         * @see SqlWhere
         */
        fun getWhereList(
            tableName: String,
            args: Map<String, String>,
            sync: Boolean,
        ): SqlWhere {
            val where = SqlWhereBuilder()
            val table = "$tableName${if (sync) "_sync" else ""}"

            fun addIn(
                column: String,
                values: List<String>,
            ) {
                val numbers = values.map { it.trim().toLongOrNull() }
                if (numbers.isEmpty() || numbers.any { it == null }) {
                    where.none()
                } else {
                    where.add("$column IN (${numbers.joinToString(", ") { "?" }})", *numbers.toTypedArray())
                }
            }

            fun addNumeric(
                column: String,
                value: String?,
            ) {
                val number = value?.trim()?.toLongOrNull()
                if (number == null) where.none() else where.add("$column = ?", number)
            }

            if (args.containsKey("ids")) addIn("$table.id", args["ids"]!!.split(","))
            if (args.containsKey("is_sync")) {
                val syncIds = SyncIdsDictionary().loadList()
                if (syncIds.isNotEmpty()) addIn("$table.id", syncIds) else where.raw("$table.id < 0")
            }

            // ВАЖНО (KARAOKE-436, спека 794, D1): значения, которые сравниваются с
            // ИМЕНЕМ в каталоге, идут БЕЗ преобразования путей (SanitizePath), которое
            // заменяет `&` на `_`, `:` на `-`, `'` на обратную кавычку и т.д. Оно нужно
            // путям и именам файлов, но не именам каталога: в базе они хранятся сырыми
            // (`Чиж & Co`), и преобразованное значение не совпадает ни с одной записью,
            // а в `LIKE` символ `_` работает как wildcard «любой один символ» и даёт
            // ложные совпадения. Правило и инвариант домена:
            // knowledge/domains/catalog/domain.md (инвариант № 6),
            // knowledge/domains/catalog/components/song-entity.md.
            if (args.containsKey("file_name")) where.add("LOWER(file_name) = ?", args["file_name"]?.lowercase())
            if (args.containsKey("root_folder")) where.add("LOWER(root_folder) = ?", args["root_folder"]?.lowercase())
            if (args.containsKey("song_name")) where.add("LOWER(song_name) LIKE ?", "%${args["song_name"]?.lowercase()}%")
            if (args.containsKey("song_author")) where.add("LOWER(song_author) LIKE ?", "%${args["song_author"]?.lowercase()}%")
            if (args.containsKey("author")) where.add("LOWER(song_author) = ?", args["author"]?.lowercase())
            if (args.containsKey("author_in")) {
                // Поиск песен по набору реальных имён авторов — используется, когда пользователь ищет
                // по алиасу (солист/участник группы); набор имён приходит уже резолвленным через
                // Author.resolveByTerm (см. PublicApiController в karaoke-web).
                val names = args["author_in"]!!.split(AUTHOR_IN_DELIMITER).filter { it.isNotBlank() }
                if (names.isNotEmpty()) {
                    where.add(
                        "LOWER(song_author) IN (${names.joinToString(", ") { "?" }})",
                        *names.map { it.lowercase() }.toTypedArray(),
                    )
                } else {
                    where.raw("1=0")
                }
            }
            if (args.containsKey("song_album")) where.add("LOWER(song_album) LIKE ?", "%${args["song_album"]?.lowercase()}%")
            if (args.containsKey("album")) where.add("LOWER(song_album) = ?", args["album"]?.lowercase())
            // Pass 359 (spec 356): фильтр по FK album_id (tbl_songs.album_id). Используется
            // при переходе на /zakroma/{id}?albumId=N чтобы не гонять ВСЕ песни автора,
            // а только песни нужного альбома. Для legacy `song_album`-виртуальных альбомов
            // (album_id=NULL) этот фильтр не сработает — там останется fallback на song_album.
            if (args.containsKey("album_id")) addNumeric("album_id", args["album_id"])

            if (args.containsKey("publish_date")) {
                val pd = args["publish_date"]!!
                when {
                    pd.isEmpty() -> where.none()
                    pd[0] == '>' -> where.add("to_date(publish_date, 'DD.MM.YY') >= to_date(?, 'DD.MM.YY')", pd.substring(1))
                    pd.last() == '<' -> where.add("to_date(publish_date, 'DD.MM.YY') <= to_date(?, 'DD.MM.YY')", pd.dropLast(1))
                    pd == "-" -> where.raw("publish_date = ''")
                    pd == "+" -> where.raw("publish_date <> ''")
                    else -> where.add("publish_date LIKE ?", "%$pd%")
                }
            }
            if (args.containsKey("publish_time")) {
                when (val pt = args["publish_time"]!!) {
                    "-" -> where.raw("publish_time = ''")
                    "+" -> where.raw("publish_date <> ''")
                    else -> where.add("publish_time LIKE ?", "%$pt%")
                }
            }
            if (args.containsKey("status")) where.add("status LIKE ?", "%${args["status"]}%")
            if (args.containsKey("song_bpm")) addNumeric("song_bpm", args["song_bpm"])
            if (args.containsKey("song_tone")) addNumeric("song_tone", args["song_tone"])
            if (args.containsKey("song_year")) addNumeric("song_year", args["song_year"])
            if (args.containsKey("song_track")) addNumeric("song_track", args["song_track"])
            if (args.containsKey("song_type")) where.add("song_type = ?", args["song_type"])

            val flagFields =
                listOf(
                    "flag_boosty" to "id_boosty",
                    "flag_sponsr" to "id_sponsr",
                    "flag_vk" to "id_vk",
                    "flag_dzen_lyrics" to "id_dzen_lyrics",
                    "flag_dzen_karaoke" to "id_dzen_karaoke",
                    "flag_dzen_chords" to "id_dzen_chords",
                    "flag_dzen_melody" to "id_dzen_melody",
                    "flag_vk_lyrics" to "id_vk_lyrics",
                    "flag_vk_karaoke" to "id_vk_karaoke",
                    "flag_vk_chords" to "id_vk_chords",
                    "flag_vk_melody" to "id_vk_melody",
                    "flag_telegram_lyrics" to "id_telegram_lyrics",
                    "flag_telegram_karaoke" to "id_telegram_karaoke",
                    "flag_telegram_chords" to "id_telegram_chords",
                    "flag_telegram_melody" to "id_telegram_melody",
                    "flag_pl_lyrics" to "id_pl_lyrics",
                    "flag_pl_karaoke" to "id_pl_karaoke",
                    "flag_pl_chords" to "id_pl_chords",
                    "flag_pl_melody" to "id_pl_melody",
                    "flag_max_lyrics" to "id_max_lyrics",
                    "flag_max_karaoke" to "id_max_karaoke",
                    "flag_max_chords" to "id_max_chords",
                    "flag_max_melody" to "id_max_melody",
                )
            flagFields.forEach { (flagName, column) ->
                if (args.containsKey(flagName)) {
                    val value = args[flagName]
                    if (value != "+" && value != "-") {
                        where.none()
                    } else {
                        where.add(
                            "CASE WHEN $column IS NOT NULL AND $column <> 'null' AND $column <> '' THEN '+' ELSE '-' END = ?",
                            value,
                        )
                    }
                }
            }

            val booleanFlagFields = listOf("flag_exclusive" to "exclusive", "flag_free" to "free")
            booleanFlagFields.forEach { (flagName, column) ->
                if (args.containsKey(flagName)) {
                    val value = args[flagName]
                    if (value != "+" && value != "-") {
                        where.none()
                    } else {
                        where.add("CASE WHEN $column = true THEN '+' ELSE '-' END = ?", value)
                    }
                }
            }

            if (args.containsKey("filter_status_process_lyrics")) {
                where.add("LOWER(status_process_lyrics) LIKE ?", "%${args["filter_status_process_lyrics"]?.rightFileName()?.lowercase()}%")
            }
            if (args.containsKey("filter_status_process_karaoke")) {
                where.add("LOWER(status_process_karaoke) LIKE ?", "%${args["filter_status_process_karaoke"]?.rightFileName()?.lowercase()}%")
            }
            if (args.containsKey("filter_status_process_demo")) {
                where.add("LOWER(status_process_demo) LIKE ?", "%${args["filter_status_process_demo"]?.rightFileName()?.lowercase()}%")
            }

            val listFields =
                listOf(
                    Pair("id", "id"),
                    Pair("id_status", "id_status"),
                    Pair("filter_result_version", "result_version"),
                    Pair("filter_version_boosty", "version_boosty"),
                    Pair("filter_version_boosty_files", "version_boosty_files"),
                    Pair("filter_version_sponsr", "version_sponsr"),
                    Pair("filter_version_dzen_karaoke", "version_dzen_karaoke"),
                    Pair("filter_version_vk_karaoke", "version_vk_karaoke"),
                    Pair("filter_version_telegram_karaoke", "version_telegram_karaoke"),
                    Pair("filter_version_pl_karaoke", "version_pl_karaoke"),
                    Pair("filter_version_max_karaoke", "version_max_karaoke"),
                    Pair("filter_rate", "rate"),
                    Pair("filter_root_id", "root_id"),
                    Pair("filter_audio_parent_id", "audio_parent_id"),
                    Pair("filter_exclusive", "exclusive"),
                    Pair("filter_free", "free"),
                    Pair("filter_free_after_on_air", "free_after_on_air"),
                )

            // Оператор — только из белого списка (длинные префиксы первыми, иначе ">=" съест ">").
            val comparisonOperators = listOf(">=" to ">=", "<=" to "<=", "!=" to "<>", ">" to ">", "<" to "<")
            listFields.forEach { (filterFldName, fldName) ->
                if (args.containsKey(filterFldName)) {
                    args[filterFldName]!!.split("&&").forEach {
                        val value = it.trim()
                        val matched = comparisonOperators.firstOrNull { (prefix, _) -> value.startsWith(prefix) }
                        val operator = matched?.second ?: "="
                        val rawNumber = if (matched == null) value else value.substring(matched.first.length)
                        val number = rawNumber.trim().toLongOrNull()
                        if (number == null) {
                            where.none()
                        } else {
                            where.add("$table.$fldName $operator ?", number)
                        }
                    }
                }
            }

            if (args.containsKey("tags")) {
                val tg = args["tags"]!!
                when {
                    tg.startsWith("~") -> where.add("tags = ?", tg.substring(1).rightFileName())
                    tg.length > 2 && tg.startsWith("!~") -> where.add("tags NOT LIKE ?", "%${tg.substring(2).rightFileName()}%")
                    else -> where.add("LOWER(tags) LIKE ?", "%${tg.rightFileName().lowercase()}%")
                }
            }
            if (args.containsKey("text")) {
                where.add(
                    "to_tsvector('russian', result_text) @@ plainto_tsquery('russian', ?)",
                    args["text"]?.rightFileName()?.lowercase(),
                )
            }

            return where.build()
        }

        /**
         * Подсчитать число песен, удовлетворяющих фильтру `args`
         * (без загрузки самих записей). Используется для totalCount
         * в `PagedSongsDto` (спека 262-search-pagination).
         *
         * Использует **тот же** helper `getWhereList(...)`, что и
         * `loadListFromDb(...)`, — WHERE-логика не дублируется.
         * Применяется на той же таблице (`tbl_songs` или `tbl_songs_sync`
         * если `sync = true`).
         *
         * Паттерн взят из `Author.countWithNewAlbum`:
         * то же `KaraokeConnection.getConnection()` + `try/catch` +
         * защита `?: return 0` при отсутствии соединения.
         *
         * @param args карта фильтров (те же ключи, что и в [loadListFromDb]).
         * @param database подключение к БД.
         * @param sync `true` — считать по `tbl_songs_sync` (remote).
         * @return число строк или `0` при отсутствии соединения / SQLException.
         * @see specs/262-search-pagination/contracts/api-songs.md
         */
        fun countMatchingAttr(
            args: Map<String, String> = emptyMap(),
            database: KaraokeConnection,
            sync: Boolean = false,
        ): Int {
            val connection = database.getConnection() ?: return 0
            val where = getWhereList(tableName = TABLE_NAME, args = args, sync = sync)
            val tableNameResolved = TABLE_NAME + if (sync) "_sync" else ""
            val sql =
                "SELECT COUNT(*) AS cnt FROM $tableNameResolved" +
                    if (!where.isEmpty) " WHERE ${where.joinToString(" AND ")}" else ""
            return try {
                connection.prepareStatement(sql).use { ps ->
                    where.bind(ps)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getInt("cnt") else 0 }
                }
            } catch (e: SQLException) {
                println("[${Timestamp.from(Instant.now())}] Song.countMatchingAttr SQLException: ${e.message}")
                0
            }
        }

        /**
         * Загрузить список песен из БД с фильтрацией.
         *
         * Алгоритм:
         * 1. Формирует SQL `SELECT ... FROM tbl_songs` с `WHERE`-условиями из [args]
         *    (например, `"author" -> "Ундервуд"`, `"year" -> "2024"`, `"text" -> "любовь"`).
         * 2. Выполняет запрос пакетно (НЕ N+1), сохраняет результат в `List<Song>`.
         * 3. Если [withoutMarkersAndText] = true — НЕ загружает `sourceMarkers`,
         *    `sourceText`, `translatedText` (используется для списочных view
         *    в UI, чтобы ускорить загрузку).
         *
         * Доступные фильтры (`args`):
         * - `author`, `year`, `album` — точные совпадения.
         * - `text` — full-text search по `result_text` через `to_tsvector('russian', ...)` +
         *   `plainto_tsquery('russian', ...)`.
         * - `id_status` — фильтр по статусу пайплайна (≥3 = в коллекции, ≥6 = опубликовано).
         * - `skip` — фильтр авторов с `skip = true` (тег SKIP).
         * - `hasTelegram` — есть ли `id_telegram_*` (опубликовано в Telegram).
         * - и другие (см. [getWhereList]).
         *
         * @param args карта фильтров (ключ → значение).
         * @param database подключение к БД.
         * @param sync `true` — загружать с remote-БД для sync-сравнения;
         *   по умолчанию `false` (используется [database]).
         * @param storageService MinIO-клиент (для загрузки файлов).
         * @param storageApiClient HTTP-клиент (для remote-операций).
         * @param withoutMarkersAndText `true` — пропустить тяжёлые поля
         *   (markers, text) для быстрого отображения в таблицах.
         * @return список песен, удовлетворяющих фильтрам.
         * @see archive/docs/features/dual-db-sync.md
         */
        fun loadListFromDb(
            args: Map<String, String> = emptyMap(),
            database: KaraokeConnection,
            sync: Boolean = false,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
            withoutMarkersAndText: Boolean = false,
            // BR-101 (аудит #336, пакет PKG-S2-10): при true SQL-ошибка пробрасывается,
            // а не превращается в пустой список. Списочные endpoint'ы по умолчанию
            // сохраняют прежнее fail-soft поведение; одиночная загрузка (loadFromDbById)
            // обязана отличать «строки нет» от «ошибка чтения».
            throwOnError: Boolean = false,
        ): List<Song> {
            val connection = database.getConnection()
            if (connection == null) {
                println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                if (throwOnError) throw SQLException("Невозможно установить соединение с базой данных ${database.name}")
                return emptyList()
            }
            var statement: Statement? = null
            var preparedStatement: PreparedStatement? = null
            var rs: ResultSet? = null
            var sql: String
            val where = getWhereList(tableName = TABLE_NAME, args = args, sync = sync)

            try {
                sql = "SELECT * FROM $TABLE_NAME${if (sync) "_sync" else ""}"
                val limit = args["limit"]?.toInt() ?: 0
                val offset = args["offset"]?.toInt() ?: 0

                if (!where.isEmpty) sql += " WHERE ${where.joinToString(" AND ")}"

                sql += " ORDER BY $TABLE_NAME${if (sync) "_sync" else ""}.id"
                if (limit > 0) sql += " LIMIT $limit"
                if (offset > 0) sql += " OFFSET $offset"

                rs =
                    if (where.params.isEmpty()) {
                        statement = connection.createStatement()
                        statement.executeQuery(sql)
                    } else {
                        preparedStatement = connection.prepareStatement(sql)
                        where.bind(preparedStatement)
                        preparedStatement.executeQuery()
                    }
                val result: MutableList<Song> = mutableListOf()
                var prevAlbum = ""
                while (rs.next()) {
                    val song = Song(database = database, storageService = storageService, storageApiClient = storageApiClient)
                    song.fileName = rs.getString("file_name")
                    song.rootFolder = rs.getString("root_folder")
                    rs.getInt("id").let { value -> song.fields[SongField.ID] = value.toString() }
                    rs.getInt("id_status").let { value -> song.fields[SongField.ID_STATUS] = value.toString() }
                    rs.getString("song_name")?.let { value -> song.fields[SongField.NAME] = value }
                    rs.getString("song_name_censored")?.let { value -> song.fields[SongField.NAME_CENSORED] = value }
                    rs.getString("song_author")?.let { value -> song.fields[SongField.AUTHOR] = value }
                    rs.getString("song_album")?.let { value ->
                        song.fields[SongField.ALBUM] = value
                        if (value != prevAlbum) {
                            prevAlbum = value
                            song.firstSongInAlbum = true
                        }
                    }
                    rs.getString("publish_date")?.let { value -> song.fields[SongField.DATE] = value }
                    rs.getString("publish_time")?.let { value -> song.fields[SongField.TIME] = value }
                    rs.getInt("song_year").let { value -> song.fields[SongField.YEAR] = value.toString() }
                    // album_id nullable — rs.getInt() не отличает NULL от 0, поэтому getObject().
                    (rs.getObject("album_id") as? Number)?.let { value -> song.fields[SongField.ALBUM_ID] = value.toString() }
                    rs.getInt("song_track").let { value -> song.fields[SongField.TRACK] = value.toString() }
                    rs.getString("song_tone")?.let { value -> song.fields[SongField.KEY] = value }
                    rs.getInt("song_bpm").let { value -> song.fields[SongField.BPM] = value.toString() }
                    rs.getInt("song_ms").let { value -> song.fields[SongField.MS] = value.toString() }
                    rs.getString("id_boosty")?.let { value -> song.fields[SongField.ID_BOOSTY] = value }
                    rs.getString("id_boosty_files")?.let { value -> song.fields[SongField.ID_BOOSTY_FILES] = value }
                    rs.getString("id_sponsr")?.let { value -> song.fields[SongField.ID_SPONSR] = value }
                    rs.getInt("version_boosty").let { value -> song.fields[SongField.VERSION_BOOSTY] = value.toString() }
                    rs.getInt("version_boosty_files").let { value -> song.fields[SongField.VERSION_BOOSTY_FILES] = value.toString() }
                    rs.getInt("version_sponsr").let { value -> song.fields[SongField.VERSION_SPONSR] = value.toString() }
                    rs.getInt("index_tabs_variant").let { value -> song.fields[SongField.INDEX_TABS_VARIANT] = value.toString() }
                    rs.getString("id_vk")?.let { value -> song.fields[SongField.ID_VK] = value }
                    rs.getString("id_dzen_lyrics")?.let { value -> song.fields[SongField.ID_DZEN_LYRICS] = value }
                    rs.getString("id_dzen_karaoke")?.let { value -> song.fields[SongField.ID_DZEN_KARAOKE] = value }
                    rs.getString("id_dzen_chords")?.let { value -> song.fields[SongField.ID_DZEN_CHORDS] = value }
                    rs.getString("id_dzen_melody")?.let { value -> song.fields[SongField.ID_DZEN_MELODY] = value }
                    rs.getString("id_vk_lyrics")?.let { value -> song.fields[SongField.ID_VK_LYRICS] = value }
                    rs.getString("id_vk_karaoke")?.let { value -> song.fields[SongField.ID_VK_KARAOKE] = value }
                    rs.getString("id_vk_chords")?.let { value -> song.fields[SongField.ID_VK_CHORDS] = value }
                    rs.getString("id_vk_melody")?.let { value -> song.fields[SongField.ID_VK_MELODY] = value }
                    rs.getString("id_telegram_lyrics")?.let { value -> song.fields[SongField.ID_TELEGRAM_LYRICS] = value }
                    rs.getString("id_telegram_karaoke")?.let { value -> song.fields[SongField.ID_TELEGRAM_KARAOKE] = value }
                    rs.getString("id_telegram_chords")?.let { value -> song.fields[SongField.ID_TELEGRAM_CHORDS] = value }
                    rs.getString("id_telegram_melody")?.let { value -> song.fields[SongField.ID_TELEGRAM_MELODY] = value }
                    // Фаза 2 автопубликации (specs/113-telegram-demo-publish): demo-поля для
                    // всех 4 площадок. Без чтения из БД объект Song имеет id_*_demo="" (default),
                    // и дайджест для webvue3 возвращает пустое значение — даже если в БД оно есть.
                    rs.getString("id_dzen_demo")?.let { value -> song.fields[SongField.ID_DZEN_DEMO] = value }
                    rs.getString("id_vk_demo")?.let { value -> song.fields[SongField.ID_VK_DEMO] = value }
                    rs.getString("id_telegram_demo")?.let { value -> song.fields[SongField.ID_TELEGRAM_DEMO] = value }
                    rs.getString("id_max_demo")?.let { value -> song.fields[SongField.ID_MAX_DEMO] = value }
                    rs.getString("id_pl_lyrics")?.let { value -> song.fields[SongField.ID_PL_LYRICS] = value }
                    rs.getString("id_pl_karaoke")?.let { value -> song.fields[SongField.ID_PL_KARAOKE] = value }
                    rs.getString("id_pl_chords")?.let { value -> song.fields[SongField.ID_PL_CHORDS] = value }
                    rs.getString("id_pl_melody")?.let { value -> song.fields[SongField.ID_PL_MELODY] = value }
                    rs.getString("id_max_lyrics")?.let { value -> song.fields[SongField.ID_MAX_LYRICS] = value }
                    rs.getString("id_max_karaoke")?.let { value -> song.fields[SongField.ID_MAX_KARAOKE] = value }
                    rs.getString("id_max_chords")?.let { value -> song.fields[SongField.ID_MAX_CHORDS] = value }
                    rs.getString("id_max_melody")?.let { value -> song.fields[SongField.ID_MAX_MELODY] = value }
                    rs.getInt("version_dzen_lyrics").let { value -> song.fields[SongField.VERSION_DZEN_LYRICS] = value.toString() }
                    rs.getInt("version_dzen_karaoke").let { value -> song.fields[SongField.VERSION_DZEN_KARAOKE] = value.toString() }
                    rs.getInt("version_dzen_chords").let { value -> song.fields[SongField.VERSION_DZEN_CHORDS] = value.toString() }
                    rs.getInt("version_dzen_melody").let { value -> song.fields[SongField.VERSION_DZEN_MELODY] = value.toString() }
                    rs.getInt("version_vk_lyrics").let { value -> song.fields[SongField.VERSION_VK_LYRICS] = value.toString() }
                    rs.getInt("version_vk_karaoke").let { value -> song.fields[SongField.VERSION_VK_KARAOKE] = value.toString() }
                    rs.getInt("version_vk_chords").let { value -> song.fields[SongField.VERSION_VK_CHORDS] = value.toString() }
                    rs.getInt("version_vk_melody").let { value -> song.fields[SongField.VERSION_VK_MELODY] = value.toString() }
                    rs.getInt("version_telegram_lyrics").let { value ->
                        song.fields[SongField.VERSION_TELEGRAM_LYRICS] =
                            value.toString()
                    }
                    rs.getInt("version_telegram_karaoke").let { value ->
                        song.fields[SongField.VERSION_TELEGRAM_KARAOKE] =
                            value.toString()
                    }
                    rs.getInt("version_telegram_chords").let { value ->
                        song.fields[SongField.VERSION_TELEGRAM_CHORDS] =
                            value.toString()
                    }
                    rs.getInt("version_telegram_melody").let { value ->
                        song.fields[SongField.VERSION_TELEGRAM_MELODY] =
                            value.toString()
                    }
                    // Фаза 2 автопубликации: version_*_demo для всех 4 площадок (см. id_*_demo выше).
                    rs.getInt("version_dzen_demo").let { value -> song.fields[SongField.VERSION_DZEN_DEMO] = value.toString() }
                    rs.getInt("version_vk_demo").let { value -> song.fields[SongField.VERSION_VK_DEMO] = value.toString() }
                    rs.getInt("version_telegram_demo").let { value -> song.fields[SongField.VERSION_TELEGRAM_DEMO] = value.toString() }
                    rs.getInt("version_max_demo").let { value -> song.fields[SongField.VERSION_MAX_DEMO] = value.toString() }
                    rs.getInt("version_pl_lyrics").let { value -> song.fields[SongField.VERSION_PL_LYRICS] = value.toString() }
                    rs.getInt("version_pl_karaoke").let { value -> song.fields[SongField.VERSION_PL_KARAOKE] = value.toString() }
                    rs.getInt("version_pl_chords").let { value -> song.fields[SongField.VERSION_PL_CHORDS] = value.toString() }
                    rs.getInt("version_pl_melody").let { value -> song.fields[SongField.VERSION_PL_MELODY] = value.toString() }
                    rs.getInt("version_max_lyrics").let { value -> song.fields[SongField.VERSION_MAX_LYRICS] = value.toString() }
                    rs.getInt("version_max_karaoke").let { value -> song.fields[SongField.VERSION_MAX_KARAOKE] = value.toString() }
                    rs.getInt("version_max_chords").let { value -> song.fields[SongField.VERSION_MAX_CHORDS] = value.toString() }
                    rs.getInt("version_max_melody").let { value -> song.fields[SongField.VERSION_MAX_MELODY] = value.toString() }
                    rs.getInt("result_version").let { value -> song.fields[SongField.RESULT_VERSION] = value.toString() }
                    rs.getInt("diff_beats").let { value -> song.fields[SongField.DIFFBEATS] = value.toString() }
                    if (!withoutMarkersAndText) {
                        rs.getString("source_text")?.let { value -> song.sourceText = value }
                        rs.getString("result_text")?.let { value -> song.resultText = value }
                        rs.getString("source_markers")?.let { value -> song.sourceMarkers = value }
                        rs.getString("formatted_text_song")?.let { value -> song.formattedTextSong = value }
                        rs.getString("formatted_text_tabs")?.let { value -> song.formattedTextTabs = value }
                        rs.getString("formatted_text_chords")?.let { value -> song.formattedTextChords = value }
                        // BR-103: снимок голосов на момент загрузки — по нему позже отличается
                        // «объект изменил голоса» от «объект несёт устаревший снимок».
                        song.rememberLoadedVoices()
                    } else if (args.containsKey("filter_count_voices")) {
                        // BR-105: для фильтра «Количество голосов» маркеры грузятся принудительно —
                        // иначе счётчик голосов считался бы по заглушке "[[]]" (всегда 1).
                        rs.getString("source_markers")?.let { value -> song.sourceMarkers = value }
                        song.rememberLoadedVoices()
                    }
                    rs.getInt("rate").let { value -> song.fields[SongField.RATE] = value.toString() }
                    rs.getInt("id_tariff").let { value -> song.fields[SongField.ID_TARIFF] = value.toString() }
                    rs.getString("song_type")?.let { value -> song.fields[SongField.SONG_TYPE] = value }
                    rs.getString("description")?.let { value -> song.description = value }
                    rs.getString("short_description")?.let { value -> song.shortDescription = value }
                    rs.getString("warning")?.let { value -> song.warning = value }

                    rs.getLong("root_id").let { value -> song.rootId = value }
                    rs.getLong("audio_parent_id").let { value -> song.audioParentId = value }
                    rs.getInt("audio_similarity_percent").let { value -> song.audioSimilarityPercent = value }
                    rs.getLong("audio_delta_ms").let { value -> song.audioDeltaMs = value }
                    rs.getString("audio_compare_history")?.let { value -> song.audioCompareHistory = value }
                    rs.getBoolean("free").let { value -> song.free = value }
                    rs.getBoolean("free_after_on_air").let { value -> song.freeAfterOnAir = value }
                    rs.getString("player_readiness_flags")?.let { value -> song.playerReadinessFlags = value }

                    song.statusProcessLyrics = rs.getString("status_process_lyrics") ?: ""
                    song.statusProcessKaraoke = rs.getString("status_process_karaoke") ?: ""
                    song.statusProcessChords = rs.getString("status_process_chords") ?: ""
                    song.statusProcessMelody = rs.getString("status_process_melody") ?: ""
                    song.statusProcessDemo = rs.getString("status_process_demo") ?: ""
                    song.tags = rs.getString("tags") ?: ""

//                    val currentCalendar = Calendar.getInstance()
//                    val currentDateTime = currentCalendar.time

//                    val formatter = SimpleDateFormat("dd/MM/yyyy")
//                    val currentDate = formatter.parse(formatter.format(currentDateTime))
//                    val datePublish = if (song.dateTimePublish == null) null else  formatter.parse(formatter.format(song.dateTimePublish))

                    // Готовые песни (idStatus >= 6) получают цвет канонического состояния
                    // (DONE/TODAY/ON_AIR/EXCLUSIVE). Для песен в работе (idStatus < 6)
                    // применяется палитра по `idStatus` через [colorByIdStatus], чтобы строка
                    // оставалась различимой по стадии жизненного цикла (NONE / текст найден /
                    // текст проверен / проект создан / проект проверен / рендер готов).
                    // Подробнее — archive/docs/features/song-state-colors.md.
                    song.fields[SongField.COLOR] =
                        if (song.idStatus < 6L) {
                            Song.colorByIdStatus(song.idStatus)
                        } else {
                            song.state.color
                        }

//                    if (args.containsKey("text")) {
//                        if (song.getWords().containsAll((args["text"]?:"").getWords())) result.add(song)
//                    } else {
//                        result.add(song)
//                    }

                    // BR-105 (аудит #336, пакет PKG-S3-22): фильтр «Количество голосов» считается
                    // по РЕАЛЬНЫМ маркерам. Раньше в списочных путях маркеры не грузились, геттер
                    // отдавал заглушку "[[]]" → countVoices == 1 у всех песен (фильтр показывал всё
                    // при 1 и пусто при 2+). Маркеры для этого фильтра грузятся принудительно
                    // (см. блок загрузки выше), поэтому здесь значение всегда реальное.
                    val countVoicesFilter = args["filter_count_voices"]
                    if (countVoicesFilter == null || countVoicesFilter == song.countVoicesLoaded?.toString()) {
                        result.add(song)
                    }
                }
                result.sort()

                if (args.containsKey("sort")) {
                    when (args["sort"]) {
                        "id" -> return result.sortedWith(compareBy { it.id })
                        "author" -> return result.sortedWith(
                            compareBy<Song> { it.author }.thenBy { it.dateTimePublish }.thenBy { it.id },
                        )
                    }
                }

                return result
            } catch (e: SQLException) {
                if (throwOnError) throw e
                AppLog.warn(
                    category = CATEGORY,
                    code = "SONG-DB-001",
                    event = "song.db.failed",
                    fields = mapOf("operation" to "loadListFromDb"),
                    error = e,
                )
            } finally {
                try {
                    rs?.close() // close result set
                    statement?.close() // close statement
                    preparedStatement?.close() // close prepared statement
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "SONG-DB-001",
                        event = "song.db.failed",
                        fields = mapOf("operation" to "loadListFromDb"),
                        error = e,
                    )
                }
            }
            return emptyList()
        }

        fun loadFromDbById(
            id: Long,
            database: KaraokeConnection,
            sync: Boolean = false,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): Song? {
            val setting =
                loadListFromDb(
                    mapOf(Pair("id", id.toString())),
                    database = database,
                    sync = sync,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    // BR-101: сбой чтения не должен выглядеть как «песни нет».
                    throwOnError = true,
                ).firstOrNull()
            return setting
        }

        /**
         * Загружает песню из БД с блокировкой строки через `SELECT ... FOR NO KEY UPDATE` (specs/299).
         * Используется ТОЛЬКО внутри [Song.saveToDbLocked] — НЕ открывает свою транзакцию, требует уже
         * открытую JDBC-транзакцию (`connection.autoCommit = false`).
         *
         * **Алгоритм**: сначала выполняется `SELECT id FROM tbl_songs WHERE id = ? FOR NO KEY UPDATE` —
         * это берёт блокировку на строку. Затем вызывается [loadListFromDb], который читает полные
         * данные песни в той же транзакции (блокировка удерживается до `commit`/`rollback`).
         *
         * **Lock semantics**: `FOR NO KEY UPDATE` блокирует `FOR UPDATE`/`DELETE` других транзакций
         * на эту строку, но НЕ блокирует `FOR SHARE` / `FOR KEY SHARE` / простые `SELECT` чтения
         * (PostgreSQL 9.3+, см. PG docs §13.3 «Explicit Locking»). PK `tbl_songs.id` не меняется,
         * поэтому `FOR NO KEY UPDATE` достаточно для защиты от гонок — не требуется полная `FOR UPDATE`.
         *
         * **Важно**: после вызова блокировка держится до `connection.commit()` / `connection.rollback()`.
         * Вызывающий код ОБЯЗАН коммитить/роллбэчить транзакцию.
         *
         * @param id ID песни для загрузки
         * @param database KaraokeConnection (для логирования и error context)
         * @param storageService / storageApiClient — нужны для создания Song-объекта
         * @param connection уже открытая JDBC-транзакция (`autoCommit = false`)
         * @return `Song?` — загруженная песня или `null`, если не найдена (песня удалена)
         * @see Song.saveToDbLocked
         * @see specs/299-song-fields-overwrite-race-condition/spec.md (FR-001)
         * @see specs/299-song-fields-overwrite-race-condition/research.md (R1)
         */
        fun loadFromDbByIdForUpdate(
            id: Long,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
            connection: java.sql.Connection,
        ): Song? {
            // ШАГ 1: захватить блокировку на строку через SELECT id ... FOR NO KEY UPDATE.
            // Минимальный SELECT — только id, чтобы блокировка была взята быстро и не
            // зависела от изменений схемы (доп. колонки не сломают этот запрос).
            val lockSql = "SELECT id FROM tbl_songs WHERE id = ? FOR NO KEY UPDATE"
            val lockPs = connection.prepareStatement(lockSql)
            try {
                lockPs.setLong(1, id)
                val lockRs = lockPs.executeQuery()
                try {
                    if (!lockRs.next()) {
                        // Песня удалена между моментом принятия решения о сохранении
                        // и моментом захвата блокировки — нормальный race, fallback
                        // вызывающий код обработает через `?: this` в saveToDbLocked.
                        return null
                    }
                } finally {
                    try {
                        lockRs.close()
                    } catch (e: SQLException) {
                        AppLog.warn(
                            category = CATEGORY,
                            code = "SONG-DB-001",
                            event = "song.db.failed",
                            fields = mapOf("operation" to "loadFromDbByIdForUpdate"),
                            error = e,
                        )
                    }
                }
            } finally {
                try {
                    lockPs.close()
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "SONG-DB-001",
                        event = "song.db.failed",
                        fields = mapOf("operation" to "loadFromDbByIdForUpdate"),
                        error = e,
                    )
                }
            }

            // ШАГ 2: загрузить полные данные песни в той же транзакции.
            // Блокировка, взятая в ШАГ 1, удерживается до commit/rollback на этом connection.
            // loadListFromDb использует connection из database.getConnection(), который
            // возвращает ThreadLocal-соединение текущего потока (specs/087).
            // В Kotlin ThreadLocal.currentThread() == Thread.currentThread(), так что
            // connection в saveToDbLocked и connection в loadListFromDb — одно и то же.
            val setting =
                loadListFromDb(
                    mapOf(Pair("id", id.toString())),
                    database = database,
                    sync = false,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    throwOnError = true,
                ).firstOrNull()
            return setting
        }

        fun loadListFromDbByIds(
            ids: List<Long>,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): Map<Long, Song> {
            if (ids.isEmpty()) return emptyMap()
            return loadListFromDb(
                args = mapOf("ids" to ids.joinToString(",")),
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ).associateBy { it.id }
        }

        fun deleteFromDb(
            id: Long,
            database: KaraokeConnection,
            sync: Boolean = false,
        ): SongDeleteResult {
            val connection = database.getConnection()
            if (connection == null) {
                println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                return SongDeleteResult(
                    status = SongDeleteStatus.DB_ERROR,
                    error = "нет соединения с БД ${database.name}",
                )
            }
            val sql = "DELETE FROM tbl_songs${if (sync) "_sync" else ""} WHERE id = ?"
            // BR-106: statement закрывается в use{}, ошибка DELETE — в лог (раньше исключение
            // уходило наружу, а statement не закрывался).
            // KARAOKE-429 (FR-002): результат возвращается вызывающему — отказ БД не должен
            // выглядеть как успешное удаление.
            return try {
                val deletedRows =
                    connection.prepareStatement(sql).use { ps ->
                        ps.setLong(1, id)
                        ps.executeUpdate()
                    }
                if (deletedRows <= 0) {
                    SongDeleteResult(status = SongDeleteStatus.NOT_FOUND, deletedRows = deletedRows)
                } else {
                    SongDeleteResult(status = SongDeleteStatus.DELETED, deletedRows = deletedRows)
                }
            } catch (e: Exception) {
                println("[${Timestamp.from(Instant.now())}] WARN song.delete.failed: songId=$id DELETE не выполнен: ${e.message}")
                SongDeleteResult(status = SongDeleteStatus.DB_ERROR, error = e.toString())
            }
        }

        /**
         * BR-104 (аудит #336, пакет PKG-S2-10): DTO списка песен с пакетным заполнением
         * `albumName`.
         *
         * [toDTO] больше не делает SELECT по `tbl_albums` на каждую песню; имена альбомов
         * берутся ОДНИМ запросом [Album.getAlbumsByIds]. Использовать для любых списков
         * песен (таблица, дайджест), где UI показывает название альбома.
         */
        fun toDTOsWithAlbumNames(
            songs: List<Song>,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): List<SongDTO> {
            val dtos = songs.map { it.toDTO() }
            val albumIds = songs.mapNotNull { it.albumId }.filter { it > 0L }.distinct()
            if (albumIds.isEmpty()) return dtos
            val names =
                Album
                    .getAlbumsByIds(
                        ids = albumIds,
                        database = database,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    ).mapValues { it.value.name }
            return dtos.map { dto -> dto.copy(albumName = names[dto.albumId] ?: "") }
        }

        // specs/544-song-artifact-cleanup (FR-006): loadFromFile удалён — единственный
        // читатель sidecar-состояния (.song/.settings); вызовов в репозитории не было.

        /**
         * Результат [createFromPath]: добавленные песни и общее число подходящих по расширению
         * файлов, найденных в папке — разница ([skippedFilesCount]) нужна вызывающей стороне для
         * итоговой сводки «добавлено/пропущено» (specs/082-fix-import-folder-oom, SC-004).
         */
        data class FolderImportResult(
            val addedSongs: List<Song>,
            val totalFilesFound: Int,
        ) {
            val skippedFilesCount: Int get() = totalFilesFound - addedSongs.size
        }

        /**
         * Найти уже заведённые песни с тем же файлом в той же папке.
         *
         * Один и тот же физический файл может лежать в каталоге под **тремя** написаниями
         * `tbl_songs.file_name`, и проверка коллизии обязана охватить все три
         * (specs/794-fix-catalog-name-filters, FR-006/FR-007):
         *
         * 1. **санитизированное** — современный импорт, коллизии в папке не было
         *    ([String.sanitizeSongFileName]);
         * 2. **санитизированное + `" (N)"`** — современный импорт с коллизией внутри одного
         *    прогона: суффикс добавляется к уже санитизированному имени ([createFromPath]);
         * 3. **сырое** — легаси-импорт до появления санитайзера (`Чиж & Co`).
         *
         * Вариант «сырое + `" (N)"`» в базе не встречается (легаси-импорт суффикс не
         * добавлял) и в набор поиска **не входит** — набор без нужды не расширяется.
         *
         * Инварианты:
         * - `root_folder` сравнивается **сырым** значением: в базе он всегда сырой;
         * - значения уходят в SQL параметрами `?` через [loadListFromDb] и [getWhereList],
         *   а не конкатенацией — иначе `&` в имени дал бы подстановку/wildcard `_`;
         * - пустой набор написаний или пустая папка → пустой список (не ошибка);
         * - одинаковые написания схлопываются — один `SELECT` на уникальное написание;
         * - результат дедуплицируется по [Song.id].
         *
         * Побочных эффектов нет: функция только читает (`SELECT`), ничего не пишет.
         *
         * @param fileNameSpellings написания имени файла (санитизированное, с суффиксом
         *   `" (N)"`, сырое); пустые отбрасываются, одинаковые — схлопываются.
         * @param rootFolder сырое значение папки на диске.
         * @return найденные песни (пустой список — дубля нет).
         * @see knowledge/domains/catalog/components/song-entity.md
         * @see knowledge/domains/catalog/domain.md
         */
        fun findExistingByFileNameSpellings(
            fileNameSpellings: List<String>,
            rootFolder: String,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): List<Song> {
            if (rootFolder.isEmpty()) return emptyList()
            val spellings = fileNameSpellings.filter { it.isNotEmpty() }.distinct()
            if (spellings.isEmpty()) return emptyList()
            return spellings
                .flatMap { spelling ->
                    loadListFromDb(
                        args = mapOf("file_name" to spelling, "root_folder" to rootFolder),
                        database = database,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                        withoutMarkersAndText = true,
                    )
                }.distinctBy { it.id }
        }

        /**
         * Найти текст песни в файле `<имя>.songtext` рядом с аудиофайлом.
         *
         * Проверяются сырое и санитизированное имя: импорт мог переименовать аудиофайл,
         * а файл текста остался под исходным именем. Пустой/нечитаемый файл игнорируется.
         */
        fun readSongtextSidecar(
            rootFolder: String,
            rawBaseName: String,
            sanitizedBaseName: String,
        ): String? {
            val names = listOf(rawBaseName, sanitizedBaseName).filter { it.isNotBlank() }.distinct()
            for (base in names) {
                val file = File(rootFolder, "$base.${YandexMusicConfig.SONGTEXT_EXTENSION}")
                if (!file.isFile) continue
                val text =
                    try {
                        file.readText(Charsets.UTF_8).removePrefix("\uFEFF").trim()
                    } catch (_: Exception) {
                        continue
                    }
                if (text.isNotBlank()) return text
            }
            return null
        }

        /** Переименовать sidecar текста вслед за переименованным аудиофайлом. */
        fun renameSongtextSidecar(
            rootFolder: String,
            fromBaseName: String,
            toBaseName: String,
        ) {
            if (fromBaseName == toBaseName) return
            val from = File(rootFolder, "$fromBaseName.${YandexMusicConfig.SONGTEXT_EXTENSION}")
            val to = File(rootFolder, "$toBaseName.${YandexMusicConfig.SONGTEXT_EXTENSION}")
            if (!from.isFile || to.exists()) return
            runCatching { from.renameTo(to) }
        }

        /**
         * Импортирует flac/mp3/m4a-файлы из [startFolder] (рекурсивно, включая подпапки) как новые
         * песни, распознавая автора/альбом/год/номер/название из пути по имени файла и родительской
         * папки-альбома. Для каждой добавленной песни сразу ставит в очередь KEY_BPM_FROM_FILE
         * (свой независимый лейн) и DEMUCS2 (первый шаг кортежа демукс→mp3→загрузка).
         *
         * Имя файла на диске/в БД ([Song.fileName]) всегда санитайзируется через
         * [String.sanitizeSongFileName] до перекодирования в FLAC (specs/124-filename-sanitization-rename,
         * FR-001) — устраняет падение последующей обработки (Demucs) на символах вроде `!`. Отображаемое
         * название песни (`SongField.NAME`) сохраняет исходные символы (FR-002). Коллизия
         * санитайзированного имени между двумя РАЗНЫМИ файлами ОДНОГО вызова этой функции разрешается
         * автоматическим числовым суффиксом (FR-005) — не влияет на повторный импорт уже существующих
         * в БД песен (эта проверка не меняется).
         *
         * @see archive/docs/features/async-process-queue.md
         */
        fun createFromPath(
            startFolder: String,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
        ): FolderImportResult {
            val result: MutableList<Song> = mutableListOf()
            // Имена файлов, уже присвоенным песням В РАМКАХ ЭТОГО вызова createFromPath, по папке
            // (rootFolder) — используется только для разрешения коллизии санитайзинга МЕЖДУ файлами
            // одного импорта (specs/124-filename-sanitization-rename, FR-005/клэрификация Q4). Не
            // персистится и не влияет на повторный импорт уже существующих в БД песен (та проверка —
            // отдельная, через loadListFromDb ниже, и её семантика "уже импортировано, пропустить"
            // не меняется).
            val usedFileNamesThisRun: MutableMap<String, MutableSet<String>> = mutableMapOf()
            val listFiles = getListFiles(startFolder, listOf("flac", "mp3", "m4a"))
            listFiles.forEach { pathToFile ->

                val file = File(pathToFile)
                val rawFileName = file.nameWithoutExtension
                val fileExtension = file.extension
                val rootFolder = file.parent
                val albumFolder = file.parentFile.name

                val regexFile = Regex("(\\d+)\\s+\\((\\d+)\\)\\s+\\[([\\S|\\s]+)]\\s+-\\s+([\\S|\\s]+)")
                val regexAlbum = Regex("(\\d+)\\s+-\\s+([\\S|\\s]+)")
                val matchResultAlbum = regexAlbum.find(albumFolder)
                // Regex-парсинг ВСЕГДА идёт по "сырому" (не санитайзированному) имени — иначе
                // отображаемое название песни (songNameStr, FR-002) потеряло бы оригинальные символы
                // (например `!`) ещё до того, как оно попало бы в SongField.NAME.
                val matchResultFile = regexFile.find(rawFileName)
                if (matchResultAlbum != null) {
                    val yearStr = matchResultAlbum.groupValues[1]
                    val albumStr = matchResultAlbum.groupValues[2]
                    if (matchResultFile != null) {
                        val numberStr = matchResultFile.groupValues[2]
                        val authorStr = matchResultFile.groupValues[3]
                        val songNameStr = matchResultFile.groupValues[4]

                        // Санитайзинг имени файла на диске (FR-001/FR-003/FR-012) — НЕ влияет на
                        // songNameStr выше. При коллизии с другим файлом ЭТОГО ЖЕ импорта в той же
                        // папке — числовой суффикс (FR-005).
                        val sanitizedBaseFileName = rawFileName.sanitizeSongFileName()
                        val usedInThisFolder = usedFileNamesThisRun.getOrPut(rootFolder) { mutableSetOf() }
                        var fileName = sanitizedBaseFileName
                        var suffixN = 1
                        while (usedInThisFolder.contains(fileName)) {
                            suffixN++
                            fileName = "$sanitizedBaseFileName ($suffixN)"
                        }
                        usedInThisFolder.add(fileName)

                        // Проверка «файл уже заведён» — по ТРЁМ написаниям: санитизированное
                        // (с суффиксом `(N)`, если он применён этим прогоном), санитизированное
                        // базовое и сырое (легаси-импорт). Набор «сырое + (N)» в базе не
                        // встречается, поэтому в поиск не входит (спека 794, FR-006).
                        val existingSongs =
                            findExistingByFileNameSpellings(
                                fileNameSpellings = listOf(fileName, sanitizedBaseFileName, rawFileName),
                                rootFolder = rootFolder,
                                database = database,
                                storageService = storageService,
                                storageApiClient = storageApiClient,
                            )
                        if (existingSongs.isEmpty()) {
                            // если файл не флак - преобразуем во флак (под уже санитайзированным
                            // именем) и удаляем исходник
                            if (fileExtension != "flac") {
                                runCommand(
                                    listOf(
                                        "ffmpeg",
                                        "-i",
                                        pathToFile,
                                        "-compression_level",
                                        "8",
                                        "$rootFolder/$fileName.flac",
                                        "-y",
                                    ),
                                )
                                runCommand(listOf("rm", pathToFile))
                            } else if (fileName != rawFileName) {
                                // Источник уже .flac, но санитайзинг/авто-суффикс изменили имя —
                                // переименовываем физический файл, чтобы он совпадал с song.fileName
                                // (иначе — тот самый баг: song.fileName не совпадает с реальным файлом
                                // на диске, и последующая обработка/Demucs не находит файл).
                                runCommand(listOf("mv", pathToFile, "$rootFolder/$fileName.flac"))
                            }
                            if (fileName != rawFileName) {
                                renameSongtextSidecar(rootFolder, rawFileName, fileName)
                            }
                            val song = Song(database)
                            song.fileName = fileName
                            song.rootFolder = rootFolder
                            song.fields[SongField.NAME] = songNameStr
                            song.fields[SongField.YEAR] = yearStr
                            song.fields[SongField.ALBUM] = albumStr
                            song.fields[SongField.TRACK] = numberStr
                            song.fields[SongField.AUTHOR] = authorStr
                            val sidecarText = readSongtextSidecar(rootFolder, rawFileName, sanitizedBaseFileName)
                            if (sidecarText != null) {
                                song.sourceText = sidecarText
                                song.fields[SongField.ID_STATUS] = "1"
                            }
                            // specs/011-album-song-rename: находим/создаём Author+Album по тем же
                            // author/year/album, что распарсили из пути, и сразу проставляем albumId
                            // — иначе песня из импорта остаётся без связи с альбомом до ручного
                            // запуска бэкфилла (см. AlbumBackfill).
                            song.albumId =
                                Album
                                    .findOrCreateForSongImportWithAutoCover(
                                        authorName = authorStr,
                                        year = yearStr.toIntOrNull() ?: 0,
                                        albumName = albumStr,
                                        rootFolder = rootFolder,
                                        song = song,
                                        database = database,
                                        storageService = storageService,
                                        storageApiClient = storageApiClient,
                                    )?.id
                            song.saveToDb()
                            result.add(song)

                            // threadId=2 (THREAD_LANE_STEM_JOBS) - НАМЕРЕННО отдельный от кортежа лейн: определение
                            // key/BPM ни от чего в кортеже не зависит и ничего в кортеже от него не зависит, поэтому
                            // не должно занимать слот в THREAD_LANE_HEALTH_REPORT (specs/082-fix-import-folder-oom,
                            // research.md Находка C). НЕ "выравнивать" под threadId=1 без отдельного решения.
                            KaraokeProcess.createProcess(
                                song = song,
                                action = KaraokeProcessTypes.KEY_BPM_FROM_FILE,
                                doWait = true,
                                prior = -1,
                                threadId = 2,
                            )

                            // Первый шаг кортежа демукс→mp3→загрузка (см. archive/docs/features/async-process-queue.md):
                            // threadId=1 (THREAD_LANE_HEALTH_REPORT) - тот же лейн, в котором HealthReport.actions()
                            // по умолчанию ставит все дальнейшие шаги каскада (FF_MP3_*/UPLOAD_*), иначе кортеж
                            // расползётся по разным лейнам. specs/282-import-folder-mp3-uploads-tuple + Pass 285:
                            // после DEMUCS2 явно добавляются 6 шагов кортежа — 2 × FF_MP3_* (prior=-1) и 4 ×
                            // UPLOAD_* (prior=0, в одном lane), чтобы mp3 голоса/аккомпанимента автоматически
                            // попадали в локальный и удалённый MinIO без отдельного HealthReport.startRepairAll.
                            // ВАЖНО про приоритеты (Pass 285): KaraokeProcessWorker выбирает задания по
                            // ORDER BY process_priority ASC (см. KaraokeProcess.kt:803), то есть МЕНЬШЕ priority
                            // = РАНЬШЕ в очереди. UPLOAD_* должны идти ПОСЛЕ FF_MP3_* (иначе пытаются
                            // загрузить mp3, которого ещё нет) → UPLOAD_* получают priority=0 > -1 у FF_MP3_*/DEMUCS2.
                            KaraokeProcess.createProcess(
                                song = song,
                                action = KaraokeProcessTypes.DEMUCS2,
                                doWait = true,
                                prior = -1,
                                threadId = 1,
                            )

                            KaraokeProcess.createProcess(
                                song = song,
                                action = KaraokeProcessTypes.FF_MP3_ACCOMPANIMENT,
                                doWait = true,
                                prior = -1,
                                threadId = 1,
                            )

                            KaraokeProcess.createProcess(
                                song = song,
                                action = KaraokeProcessTypes.FF_MP3_VOCAL,
                                doWait = true,
                                prior = -1,
                                threadId = 1,
                            )

                            KaraokeProcess.createProcess(
                                song = song,
                                action = KaraokeProcessTypes.UPLOAD_TO_LOCAL_STORE,
                                doWait = true,
                                prior = 0,
                                threadId = 1,
                                context =
                                    mapOf(
                                        "pathToFile" to song.accompanimentNameMp3,
                                        "karaokeFileType" to "MP3_ACCOMPANIMENT",
                                        "storageFileName" to "${song.storageFileName}.accompaniment.mp3",
                                        "bucketName" to song.storageBucketName,
                                    ),
                            )

                            KaraokeProcess.createProcess(
                                song = song,
                                action = KaraokeProcessTypes.UPLOAD_TO_LOCAL_STORE,
                                doWait = true,
                                prior = 0,
                                threadId = 1,
                                context =
                                    mapOf(
                                        "pathToFile" to song.vocalsNameMp3,
                                        "karaokeFileType" to "MP3_VOCAL",
                                        "storageFileName" to "${song.storageFileName}.vocals.mp3",
                                        "bucketName" to song.storageBucketName,
                                    ),
                            )

                            KaraokeProcess.createProcess(
                                song = song,
                                action = KaraokeProcessTypes.UPLOAD_TO_REMOTE_STORE,
                                doWait = true,
                                prior = 0,
                                threadId = 1,
                                context =
                                    mapOf(
                                        "pathToFile" to song.accompanimentNameMp3,
                                        "karaokeFileType" to "MP3_ACCOMPANIMENT",
                                        "storageFileName" to "${song.storageFileName}.accompaniment.mp3",
                                        "bucketName" to song.storageBucketName,
                                    ),
                            )

                            KaraokeProcess.createProcess(
                                song = song,
                                action = KaraokeProcessTypes.UPLOAD_TO_REMOTE_STORE,
                                doWait = true,
                                prior = 0,
                                threadId = 1,
                                context =
                                    mapOf(
                                        "pathToFile" to song.vocalsNameMp3,
                                        "karaokeFileType" to "MP3_VOCAL",
                                        "storageFileName" to "${song.storageFileName}.vocals.mp3",
                                        "bucketName" to song.storageBucketName,
                                    ),
                            )
                        } else {
                            // Файл уже заведён под одним из написаний: вторую запись в каталоге
                            // НЕ создаём (FR-008). `skippedFilesCount` считает его пропущенным —
                            // формат ответа импорта прежний (FR-011).
                            AppLog.warn(
                                category = CATEGORY,
                                code = "SONG-IMPORT-002",
                                event = "song.import.duplicate_skipped",
                                fields =
                                    mapOf(
                                        "fileName" to fileName,
                                        "rootFolder" to rootFolder,
                                        "existingSongId" to existingSongs.firstOrNull()?.id,
                                        "existingFileName" to existingSongs.firstOrNull()?.fileName,
                                    ),
                            )
                        }
                    }
                }
            }
            return FolderImportResult(addedSongs = result, totalFilesFound = listFiles.size)
        }

        fun getSetOfTags(database: KaraokeConnection): Set<String> {
            val result: MutableSet<String> = mutableSetOf()

            val connection = database.getConnection()
            if (connection == null) {
                println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${database.name}")
                return emptySet()
            }
            var statement: Statement? = null
            var rs: ResultSet? = null
            var sql: String

            try {
                statement = connection.createStatement()
                sql = "select DISTINCT tbl_songs.tags as tags " +
                    "from tbl_songs " +
                    "where tags != '' AND tags IS NOT NULL"

                rs = statement.executeQuery(sql)
                while (rs.next()) {
                    result.addAll(rs.getString("tags").split(" ").map { it.uppercase() })
                }
                return result
            } catch (e: SQLException) {
                AppLog.warn(
                    category = CATEGORY,
                    code = "SONG-DB-001",
                    event = "song.db.failed",
                    fields = mapOf("operation" to "getSetOfTags"),
                    error = e,
                )
            } finally {
                try {
                    rs?.close() // close result set
                    statement?.close() // close statement
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "SONG-DB-001",
                        event = "song.db.failed",
                        fields = mapOf("operation" to "getSetOfTags"),
                        error = e,
                    )
                }
            }
            return emptySet()
        }

        fun setPublishDateTimeToAuthor(
            startSong: Song,
            skipPublished: Boolean = false,
        ) {
            val listOfSongs =
                loadListFromDb(
                    args = mapOf(Pair("song_author", startSong.author)),
                    database = startSong.database,
                    storageService = startSong.storageService,
                    storageApiClient = startSong.storageApiClient,
                    withoutMarkersAndText = false,
                ).filter { it.id > startSong.id }

            if (startSong.date == "") {
                listOfSongs.forEach { song ->
                    // Уже опубликованные песни (onAir) не трогаем, если так указано
                    if (skipPublished && song.onAir) return@forEach
                    song.fields[SongField.DATE] = ""
                    song.fields[SongField.TIME] = ""
                    // specs/357-folder-import-overwrite (FR-140): цикл по listOfSongs — может жить
                    // секунды (большая выборка автора). Параллельный SongEdit мог обновить поля.
                    // saveToDbLocked() защищает от перезатирания.
                    song.saveToDbLocked()
                }
            } else {
                var publishDate = SimpleDateFormat("dd.MM.yy").parse(startSong.date)
                val publishTime = startSong.time
                listOfSongs.forEach { song ->
                    // Уже опубликованные песни (onAir) не трогаем и не сдвигаем счётчик дат на них
                    if (skipPublished && song.onAir) return@forEach

                    val calendar = Calendar.getInstance(TimeZone.getTimeZone("Europe/Moscow"))
                    calendar.time = publishDate
                    calendar.add(Calendar.DAY_OF_MONTH, 1)
                    publishDate = calendar.time

                    song.fields[SongField.DATE] = SimpleDateFormat("dd.MM.yy").format(publishDate)
                    song.fields[SongField.TIME] = publishTime

                    // specs/357-folder-import-overwrite (FR-140): см. комментарий выше.
                    song.saveToDbLocked()
                }
            }
        }
    }

    override fun compareTo(other: Song): Int = sortString.compareTo(other.sortString)

    override fun toDTO(): SongDTO =
        SongDTO(
            id = id,
            idPrevious = id,
            idNext = id,
            idLeft = id,
            idRight = id,
            rootFolder = rootFolder,
            fileName = fileName,
            idStatus = idStatus,
            status = status,
            tags = tags,
            color = color,
            songName = songName,
            songNameCensored = songNameCensored,
            author = author,
            album = album,
            date = date,
            time = time,
            timecode = convertMillisecondsToDtoTimecode(ms),
            dateTimePublish = dateTimePublish,
            onAir = onAir,
            year = year,
            track = track,
            key = key,
            bpm = bpm,
            resultVersion = resultVersion,
            ms = ms,
            countVoices = countVoicesLoaded,
            firstSongInAlbum = firstSongInAlbum,
            flagBoosty = flagBoosty,
            flagSponsr = flagSponsr,
            flagVk = flagVk,
            flagDzenLyrics = flagDzenLyrics,
            flagDzenKaraoke = flagDzenKaraoke,
            flagDzenChords = flagDzenChords,
            flagDzenMelody = flagDzenMelody,
            flagPlayerDemo = flagPlayerDemo,
            flagVkLyrics = flagVkLyrics,
            flagVkKaraoke = flagVkKaraoke,
            flagVkChords = flagVkChords,
            flagVkMelody = flagVkMelody,
            flagTelegramLyrics = flagTelegramLyrics,
            flagTelegramKaraoke = flagTelegramKaraoke,
            flagTelegramChords = flagTelegramChords,
            flagTelegramMelody = flagTelegramMelody,
            flagPlLyrics = flagPlLyrics,
            flagPlKaraoke = flagPlKaraoke,
            flagPlChords = flagPlChords,
            flagPlMelody = flagPlMelody,
            flagMaxLyrics = flagMaxLyrics,
            flagMaxKaraoke = flagMaxKaraoke,
            flagMaxChords = flagMaxChords,
            flagMaxMelody = flagMaxMelody,
            flagFree = flagFree,
            flagFreeAfterOnAir = flagFreeAfterOnAir,
            processColorPlayerDemo = processColorPlayerDemo,
            idBoosty = idBoosty,
            idBoostyFiles = idBoostyFiles,
            idSponsr = idSponsr,
            versionBoosty = versionBoosty,
            versionBoostyFiles = versionBoostyFiles,
            versionSponsr = versionSponsr,
            indexTabsVariant = indexTabsVariant,
            idVk = idVk,
            idDzenLyrics = idDzenLyrics,
            idDzenKaraoke = idDzenKaraoke,
            idDzenChords = idDzenChords,
            idDzenMelody = idDzenMelody,
            versionDzenLyrics = versionDzenLyrics,
            versionDzenKaraoke = versionDzenKaraoke,
            versionDzenChords = versionDzenChords,
            versionDzenMelody = versionDzenMelody,
            idVkLyrics = idVkLyrics,
            idVkLyricsOID = idVkLyricsOID,
            idVkLyricsID = idVkLyricsID,
            idVkKaraoke = idVkKaraoke,
            idVkKaraokeOID = idVkKaraokeOID,
            idVkKaraokeID = idVkKaraokeID,
            idVkChords = idVkChords,
            idVkChordsOID = idVkChordsOID,
            idVkChordsID = idVkChordsID,
            idVkMelody = idVkMelody,
            idVkMelodyOID = idVkMelodyOID,
            idVkMelodyID = idVkMelodyID,
            versionVkLyrics = versionVkLyrics,
            versionVkKaraoke = versionVkKaraoke,
            versionVkChords = versionVkChords,
            versionVkMelody = versionVkMelody,
            idTelegramLyrics = idTelegramLyrics,
            idTelegramKaraoke = idTelegramKaraoke,
            idTelegramChords = idTelegramChords,
            idTelegramMelody = idTelegramMelody,
            versionTelegramLyrics = versionTelegramLyrics,
            versionTelegramKaraoke = versionTelegramKaraoke,
            versionTelegramChords = versionTelegramChords,
            versionTelegramMelody = versionTelegramMelody,
            idPlLyrics = idPlLyrics,
            idPlKaraoke = idPlKaraoke,
            idPlChords = idPlChords,
            idPlMelody = idPlMelody,
            versionPlLyrics = versionPlLyrics,
            versionPlKaraoke = versionPlKaraoke,
            versionPlChords = versionPlChords,
            versionPlMelody = versionPlMelody,
            idMaxLyrics = idMaxLyrics,
            idMaxKaraoke = idMaxKaraoke,
            idMaxChords = idMaxChords,
            idMaxMelody = idMaxMelody,
            versionMaxLyrics = versionMaxLyrics,
            versionMaxKaraoke = versionMaxKaraoke,
            versionMaxChords = versionMaxChords,
            versionMaxMelody = versionMaxMelody,
            idDzenDemo = idDzenDemo,
            versionDzenDemo = versionDzenDemo,
            idVkDemo = idVkDemo,
            versionVkDemo = versionVkDemo,
            idTelegramDemo = idTelegramDemo,
            versionTelegramDemo = versionTelegramDemo,
            idMaxDemo = idMaxDemo,
            versionMaxDemo = versionMaxDemo,
            rate = rate,
            healthReportText = "-",
            healthReportColor = "#E0E0E0",
            healthReportList = emptyList(),
            formattedTextSong = formattedTextSong,
            formattedTextTabs = formattedTextTabs,
            formattedTextChords = formattedTextChords,
            description = description,
            shortDescription = shortDescription,
            warning = warning,
            rootId = rootId,
            audioParentId = audioParentId,
            audioSimilarityPercent = audioSimilarityPercent,
            audioDeltaMs = audioDeltaMs,
            free = free,
            freeAfterOnAir = freeAfterOnAir,
            idTariff = idTariff,
            songType = songType.dbValue,
            haveSourceText = haveSourceText,
            albumId = albumId ?: 0L,
            // BR-104 (аудит #336, пакет PKG-S2-10): toDTO() больше НЕ ходит в БД за именем
            // альбома. Раньше каждая песня списка давала отдельный SELECT по tbl_albums
            // (N+1 на 18k строк). Имя заполняется пакетно — см. Song.toDTOsWithAlbumNames().
            albumName = "",
            // BR-087: состояние премиум-автопубликации для карточки песни (FR-006…FR-008).
            // Раньше эти поля не отдавались клиенту вовсе, и статус публикации в SongEdit
            // всегда вычислялся как null — блоки статуса и кнопки «Повторить» не показывались.
            newsPremiumPublishPending = newsPremiumPublishPending,
            newsPremiumTelegramSent = newsPremiumTelegramSent,
            newsPremiumVkSent = newsPremiumVkSent,
            premiumAttemptCountTelegram = premiumAttemptCountTelegram,
            premiumAttemptCountVk = premiumAttemptCountVk,
            premiumAutoPublishLastError = premiumAutoPublishLastError,
            telegramAutoPublishState = telegramAutoPublishState,
            vkAutoPublishState = vkAutoPublishState,
        )

    fun copyFieldsFromAnother(
        idAnother: Long,
        listFields: List<SongField>,
    ) {
        loadFromDbById(
            id = idAnother,
            database = this.database,
            storageService = this.storageService,
            storageApiClient = this.storageApiClient,
        )?. let { anotherSong ->
            var wasChange = false
            listFields.forEach { settingField ->
                anotherSong.fields[settingField]?.let { anotherValue ->
                    this.fields[settingField] = anotherValue
                    wasChange = true
                }
            }
            // BR-103 (аудит #336, пакет PKG-S3-22): если копируются поля голосов — набор заменён
            // явно, трёхстороннее слияние с БД не применяется (решение вызывающего приоритетно).
            if (listFields.contains(SongField.SOURCE_TEXT) || listFields.contains(SongField.SOURCE_MARKERS)) {
                voiceFieldsExplicitlyReplaced = true
            }
            // specs/357-folder-import-overwrite (FR-140): copyFieldsFromAnother может жить
            // долго (между loadFromDbById и saveToDb — десятки полей + IO на переименование файлов
            // через copyFile/renameTo). Параллельный SongEdit мог обновить поля. saveToDbLocked()
            // защищает от перезатирания.
            if (wasChange) this.saveToDbLocked()
        }
    }
}

/**
 * Лёгкая проекция строки `tbl_songs` для вычисления состояния/даты публикации.
 *
 * BR-057 (аудит #336, пакет PKG-S3-22): `/api/publications/date` нужна ОДНА дата, а раньше
 * под это грузилась вся таблица песен с маппингом ~100 полей на строку
 * (`Song.loadListFromDb(emptyMap())`) и `firstOrNull` по вычисляемому `state`.
 * Теперь читаются только 4 колонки, а состояние считается тем же
 * [SongStateResolver.resolve], что и в `Song.state` (контракт один).
 */
class PublicationDateCandidate(
    val idStatus: Long,
    val free: Boolean,
    val date: String,
    val time: String,
) {
    val dateTimePublish: Date? get() = parsePublishDateTime(date, time)

    fun stateAt(now: Date): SongState =
        SongStateResolver.resolve(
            idStatus = idStatus,
            free = free,
            dateTimePublish = dateTimePublish,
            now = now,
        )
}

/**
 * Разбор `publish_date` + `publish_time` в момент эфира.
 *
 * Явная таймзона MSK: в контейнере karaoke-app JVM-локаль = UTC (TZ env не применяется к
 * `SimpleDateFormat`), а `publish_date`/`publish_time` в БД интерпретируются как московское
 * время. Без явной таймзоны парсинг даёт UTC-время, и сравнение с «сейчас по Москве» даёт
 * ошибку в 3 часа.
 *
 * Вынесено из `Song.dateTimePublish` (BR-057, аудит #336, пакет PKG-S3-22), чтобы лёгкая
 * проекция [Song.PublicationDateCandidate] считала состояние ровно так же, как `Song.state`.
 */
internal fun parsePublishDateTime(
    date: String,
    time: String,
): Date? {
    if (date == "" || time == "") return null
    return try {
        SimpleDateFormat("dd.MM.yy HH:mm")
            .apply {
                timeZone = TimeZone.getTimeZone("Europe/Moscow")
            }.parse("$date $time")
    } catch (_: Exception) {
        null
    }
}

/**
 * Типизированный результат разбора файлов Sheetsage (BR-079, аудит #336, пакет PKG-S3-22).
 *
 * Заменяет `Map<String, Any>`, где ключи появлялись только при совпадении регулярки, а
 * потребители читали их приведениями `as String` / `as List<String>` (`null as String` → NPE,
 * то есть HTTP 500 вместо пустого значения).
 *
 * @property key тональность (`"C♭ major"` и т.п.), пустая строка — не найдена
 * @property tempo темп (bpm) строкой, пустая строка — не найден
 * @property chords аккорды в формате `"аккорд время длительность_в_битах бит_по_счёту"`
 * @property beattimes времена каждой 1/16 такта
 */
data class SheetsageInfo(
    val key: String = "",
    val tempo: String = "",
    val chords: List<String> = emptyList(),
    val beattimes: List<Double> = emptyList(),
) {
    /** `true`, если не разобрано ничего (нет файлов Sheetsage или они нечитаемы). */
    val isEmpty: Boolean get() = key.isBlank() && tempo.isBlank() && chords.isEmpty() && beattimes.isEmpty()

    /**
     * Представление для JSON-эндпоинта `/api/song/sheetsageinfo`.
     *
     * Ключи с пустым значением не попадают в карту — формат ответа совпадает с прежним
     * (`Map<String, Any>` с теми же именами ключей).
     */
    fun toMap(): Map<String, Any> {
        val result = mutableMapOf<String, Any>()
        if (key.isNotBlank()) result["key"] = key
        if (tempo.isNotBlank()) result["tempo"] = tempo
        if (chords.isNotEmpty()) result["chords"] = chords
        if (beattimes.isNotEmpty()) result["beattimes"] = beattimes
        return result
    }
}
