package com.svoemesto.karaokeapp.controllers

import com.fasterxml.jackson.databind.ObjectMapper
import com.svoemesto.karaokeapp.*
import com.svoemesto.karaokeapp.llm.LyricsFinderService
import com.svoemesto.karaokeapp.model.*
import com.svoemesto.karaokeapp.services.APP_WORK_IN_CONTAINER
import com.svoemesto.karaokeapp.services.AutoOneClickSyncScheduler
import com.svoemesto.karaokeapp.services.HealthReportBatchPool
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.SNS
import com.svoemesto.karaokeapp.services.songdeletion.CleanupRunState
import com.svoemesto.karaokeapp.services.songdeletion.SongCleanupExecutor
import com.svoemesto.karaokeapp.services.songdeletion.SongCleanupJournal
import com.svoemesto.karaokeapp.services.songdeletion.SongDeletionPreview
import com.svoemesto.karaokeapp.services.songdeletion.SongDeletionService
import com.svoemesto.karaokeapp.services.songdeletion.SongOneTimeCleanupPlanner
import com.svoemesto.karaokeapp.services.songdeletion.SongOneTimeCleanupService
import com.svoemesto.karaokeapp.services.SongReleaseAnnouncementService
import com.svoemesto.karaokeapp.services.SseNotificationService
import com.svoemesto.karaokeapp.services.StorageApiClient
import com.svoemesto.karaokeapp.services.StorageObjectMigration
import com.svoemesto.karaokeapp.services.StorageMetadataCache
import com.svoemesto.karaokeapp.services.WVP
import com.svoemesto.karaokeapp.services.startOneShotThread
import com.svoemesto.karaokeapp.sync.SyncDirection
import com.svoemesto.karaokeapp.sync.SyncOperation
import com.svoemesto.karaokeapp.sync.SyncRegistry
import com.svoemesto.karaokeapp.sync.SyncTarget
import com.svoemesto.karaokeapp.sync.isAllowed
import com.svoemesto.karaokeapp.sync.isOperationAllowed
import com.svoemesto.karaokeapp.sync.operationPropertyKey
import com.svoemesto.karaokeapp.textfiledictionary.SyncIdsDictionary
import com.svoemesto.karaokeapp.textfiledictionary.TextFileDictionary
import com.svoemesto.karaokeapp.textfilehistory.SongsHistory
import jakarta.servlet.http.HttpServletResponse
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import org.springframework.core.io.FileSystemResource
import org.springframework.core.io.Resource
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.server.ResponseStatusException
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.*
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Timestamp
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.*
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO
import com.svoemesto.karaokeapp.AppLog

/**
 * DTO для family song: сериализуемое представление для API/UI.
 *
 * @see AGENTS.md
 */
data class FamilySongDto(
    val id: Long,
    val songName: String,
    val author: String,
    val album: String,
    val year: Long,
    val diffSeconds: Long,
    val original: Boolean,
    val current: Boolean,
    val idStatus: Long,
)

/**
 * DTO для select family song result: сериализуемое представление для API/UI.
 *
 * Содержит фактически сохранённые значения после применения выбора похожей версии:
 * rootId и idStatus — существующие поля результата; audioParentId, audioSimilarityPercent
 * и audioDeltaMs — три аудиополя текущей песни, синхронизированные с выбранным кандидатом.
 * Поля аудио возвращаются как Long/Int после нормализации и перечитывания записи,
 * а не как эхо неподтверждённого запроса.
 *
 * @see archive/docs/features/songs-table.md
 */
data class SelectFamilySongResultDto(
    val rootId: Long,
    val idStatus: Long,
    val audioParentId: Long,
    val audioSimilarityPercent: Int,
    val audioDeltaMs: Long,
)

/**
 * DTO кандидата картинки альбома (результат поиска обложки): сериализуемое представление для API/UI.
 *
 * @see AGENTS.md
 */
data class AlbumCoverCandidateDto(
    val url: String,
    val source: String,
)

/**
 * DTO результата поиска обложки альбома: сериализуемое представление для API/UI.
 *
 * @see AGENTS.md
 */
data class AlbumCoverSearchResponseDto(
    val ok: Boolean,
    val message: String,
    val candidates: List<AlbumCoverCandidateDto>,
    val defaultQuery: String = "",
)

/**
 * DTO для find audio parent result: сериализуемое представление для API/UI.
 *
 * @see AGENTS.md
 */
data class FindAudioParentResultDto(
    val audioParentId: Long,
    val audioSimilarityPercent: Int,
    val audioDeltaMs: Long,
    val matched: Boolean,
    val reason: String,
)

/**
 * DTO для sync entity info: сериализуемое представление для API/UI.
 *
 * @see AGENTS.md
 */
data class SyncEntityInfoDto(
    val key: String,
    val displayName: String,
    val allowPush: Boolean,
    val allowPull: Boolean,
    val oneClickDirection: String,
    // Флаги операций per-direction (push = Local→Server, pull = Server→Local).
    val pushInsert: Boolean,
    val pushUpdate: Boolean,
    val pushDelete: Boolean,
    val pushMove: Boolean,
    val pullInsert: Boolean,
    val pullUpdate: Boolean,
    val pullDelete: Boolean,
    val pullMove: Boolean,
)

/**
 * DTO для sync run result: сериализуемое представление для API/UI.
 *
 * @see AGENTS.md
 */
data class SyncRunResultDto(
    val created: List<String>,
    val updated: List<String>,
    val deleted: List<String>,
    val moved: List<String>,
)

/**
 * DTO для sync one click result: сериализуемое представление для API/UI.
 *
 * @see AGENTS.md
 */
data class SyncOneClickResultDto(
    val key: String,
    val displayName: String,
    val direction: String,
    val skipped: Boolean,
    val created: List<String>,
    val updated: List<String>,
    val deleted: List<String>,
    val moved: List<String>,
    /** Pass 431 (#155): описание ошибки сущности (null = успех/пропуск). */
    val error: String? = null,
)

/**
 * Контроллер (HTTP/WebSocket endpoints) для api .
 *
 * @see AGENTS.md
 */
@SuppressWarnings("SpellCheckingInspection")
@Controller
@RequestMapping("/api")
class ApiController(
    private val sseNotificationService: SseNotificationService,
    private val storageService: KaraokeStorageService,
    private val storageApiClient: StorageApiClient,
    private val lyricsFinderService: LyricsFinderService,
    private val albumCoverService: AlbumCoverService,
    private val autoOneClickSyncScheduler: AutoOneClickSyncScheduler,
    private val healthReportBatchPool: HealthReportBatchPool,
    private val storageMetadataCache: StorageMetadataCache,
) {
    private val lenientJson = Json { ignoreUnknownKeys = true }

    /** Pass 431 (#155): лог сбоев ручной синхронизации (категория `infra.sync.remote`). */
    private val syncLog: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger("infra.sync.remote")

    /**
     * Лок на путь mp3-файла: один ffmpeg на файл, иначе два параллельных запроса писали
     * в один `.mp3` с `-y` и второй обрезал вывод первого (BR-067).
     */
    private val mp3ConversionLocks = java.util.concurrent.ConcurrentHashMap<String, ReentrantLock>()

    /** Логгер контроллера: polling-эндпоинты и фоновые операции (BR-052/058/061…, PKG-S3-22). */
    private val log: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger(ApiController::class.java)

    // specs/082-fix-import-folder-oom: ограничивает конкурентность фонового поиска текста песни
    // (SearXNG) при массовом импорте из папки — без лимита doCreateFromFolder создавал бы
    // отдельный OS-поток на каждую новую песню без найденного текста одновременно.
    private val lyricsSearchExecutor: ExecutorService = Executors.newFixedThreadPool(4)

    // specs/316-search-timeout-configurable (FR-009, rev 3.1/RC-2): отдельный объект-блокировка для
    // счётчиков minIntervalMs в Пут и B (не синхронизируемся на whole controller, чтобы не блокировать
    // другие endpoints).
    private val lyricsSearchTimeoutLock = Any()

    @GetMapping("/diagnostics") // GET запрос на /api/diagnostics
    @ResponseBody
    fun getDiagnosticsInfo(): Map<String, Any> {
        // Ваши "вшитые" или ожидаемые пути
        val expectedPaths =
            listOf(
                "/sm-karaoke/work",
                "/sm-karaoke/done1",
                "/sm-karaoke/done2",
                "/sm-karaoke/system/demucs/input",
                "/sm-karaoke/system/demucs/output",
                // Добавьте сюда другие важные пути, которые использует ваше приложение
            )

        val info = mutableMapOf<String, Any>()

        // --- НОВОЕ: Проверка SSL/Сертификатов ---
        val sslInfo = mutableMapOf<String, Any>()
        try {
            // 1. Где Java ищет cacerts?
            val javaHome = System.getProperty("java.home")
            sslInfo["java.home"] = javaHome
            val cacertsPathStr = "$javaHome/lib/security/cacerts"
            sslInfo["expected.cacerts.path"] = cacertsPathStr

            val cacertsPath = Paths.get(cacertsPathStr)
            sslInfo["cacerts.path.exists"] = Files.exists(cacertsPath)
            sslInfo["cacerts.path.isReadable"] = Files.isReadable(cacertsPath)

            if (Files.exists(cacertsPath)) {
                // 2. Попробуем загрузить keystore и проверить наличие нашего сертификата
                try {
                    val keystore = KeyStore.getInstance(KeyStore.getDefaultType()) // Обычно "JKS"
                    Files.newInputStream(cacertsPath).use { fis ->
                        // "changeit" - стандартный пароль для cacerts
                        keystore.load(fis, "changeit".toCharArray())
                    }
                    sslInfo["keystore.load.success"] = true
                    sslInfo["keystore.type"] = keystore.type
                    sslInfo["keystore.size"] = keystore.size()

                    // 3. Проверим наличие нашего сертификата (замените на ваш alias)
                    val certAliasToCheck = "www.sm-karaoke.ru" // <-- ВАЖНО: Укажите правильный alias
                    val certFound = keystore.containsAlias(certAliasToCheck)
                    sslInfo["cert.$certAliasToCheck.found"] = certFound

                    if (certFound) {
                        val cert: Certificate = keystore.getCertificate(certAliasToCheck)
                        sslInfo["cert.$certAliasToCheck.type"] = cert.type ?: "Unknown"
                        // Можно добавить отпечаток, но это сложнее
                    }

                    // 4. Проверим пару стандартных сертификатов, чтобы убедиться, что keystore не пуст
                    sslInfo["cert.digicert.found"] = keystore.containsAlias("digicertglobalrootca") // Пример
                    sslInfo["cert.letsencrypt.found"] = keystore.containsAlias("letsencryptauthorityx3") // Пример
                } catch (ke: KeyStoreException) {
                    sslInfo["keystore.error"] = "KeyStoreException: ${ke.message}"
                } catch (ioe: IOException) {
                    sslInfo["keystore.error"] = "IOException (e.g., wrong password): ${ioe.message}"
                } catch (ce: CertificateException) {
                    sslInfo["keystore.error"] = "CertificateException: ${ce.message}"
                } catch (e: Exception) {
                    sslInfo["keystore.error"] = "Unexpected error loading keystore: ${e.message}"
                    sslInfo["keystore.error.type"] = e.javaClass.simpleName
                }
            } else {
                sslInfo["cacerts.path.error"] = "File does not exist"
            }
        } catch (e: Exception) {
            sslInfo["general.error"] = e.message.toString()
            sslInfo["general.error.type"] = e.javaClass.simpleName
        }
        info["ssl.keystore.check"] = sslInfo
        // --- КОНЕЦ НОВОГО ---

        // 1. Информация о системе и JVM
        info["java.version"] = System.getProperty("java.version")
        info["java.home"] = System.getProperty("java.home")
        info["user.dir (working directory)"] = System.getProperty("user.dir")
        info["user.name"] = System.getProperty("user.name")
        info["user.home"] = System.getProperty("user.home")
        info["os.name"] = System.getProperty("os.name")
        info["os.version"] = System.getProperty("os.version")

        // --- НОВОЕ: Информация о локалях и кодировке ---
        info["default.charset"] = Charset.defaultCharset().toString()
        info["file.encoding"] = Charset.defaultCharset().displayName()
        info["sun.jnu.encoding"] = System.getProperty("sun.jnu.encoding")
        info["user.language"] = System.getProperty("user.language")
        info["user.country"] = System.getProperty("user.country") ?: "Not Set"
        info["locale.default"] = Locale.getDefault().toString()
        // --- КОНЕЦ НОВОГО ---

        // 2. Переменные окружения
        val envVars = System.getenv()
        info["env.WORK_IN_CONTAINER"] = envVars["WORK_IN_CONTAINER"] ?: "Not Set"
        info["env.JAVA_HOME"] = envVars["JAVA_HOME"] ?: "Not Set"
        info["env.LANG"] = envVars["LANG"] ?: "Not Set" // НОВОЕ: Проверка LANG
        info["env.LC_ALL"] = envVars["LC_ALL"] ?: "Not Set" // НОВОЕ: Проверка LC_ALL

        // 3. Информация о файлах и путях (с обработкой ошибок)
        val pathsInfo = mutableMapOf<String, Map<String, Any>>()
        for (pathStr in expectedPaths) {
            val pathInfo = mutableMapOf<String, Any>()
            try {
                // --- НОВОЕ: Анализ самой строки пути ---
                pathInfo["string.length"] = pathStr.length
                pathInfo["string.bytes_utf8"] = pathStr.toByteArray(Charsets.UTF_8).contentToString()
                pathInfo["string.bytes_default"] = pathStr.toByteArray().contentToString()
                // --- КОНЕЦ НОВОГО ---

                val path: Path = Paths.get(pathStr) // Эта строка вызвала ошибку
                pathInfo["path_created_successfully"] = true

                // Остальная логика проверки пути...
                pathInfo["exists"] = Files.exists(path)
                pathInfo["isReadable"] = Files.isReadable(path)
                pathInfo["isWritable"] = Files.isWritable(path)
                pathInfo["isDirectory"] = Files.isDirectory(path)

                if (Files.exists(path) && Files.isDirectory(path)) {
                    val files =
                        try {
                            Files
                                .list(path)
                                .limit(10)
                                .map { it.fileName.toString() }
                                .toList()
                        } catch (e: Exception) {
                            listOf("Error listing files: ${e.message}")
                        }
                    pathInfo["first_10_files"] = files
                    pathInfo["total_files_approx"] =
                        try {
                            File(pathStr).list()?.size ?: "Unknown"
                        } catch (e: Exception) {
                            "Error counting: ${e.message}"
                        }
                } else if (Files.exists(path)) {
                    pathInfo["size_bytes"] =
                        try {
                            Files.size(path)
                        } catch (e: Exception) {
                            "Error getting size: ${e.message}"
                        }
                }
            } catch (ipe: InvalidPathException) {
                // --- НОВОЕ: Специальная обработка InvalidPathException ---
                pathInfo["path_created_successfully"] = false
                pathInfo["error.type"] = "InvalidPathException"
                pathInfo["error.message"] = ipe.message.toString()
                pathInfo["error.input"] = ipe.input
                pathInfo["error.index"] = ipe.index
                // --- КОНЕЦ НОВОГО ---
            } catch (e: Exception) {
                pathInfo["path_created_successfully"] = false
                pathInfo["error.type"] = e.javaClass.simpleName
                pathInfo["error.message"] = e.message ?: "No message"
            }
            pathsInfo[pathStr] = pathInfo
        }
        info["paths_check"] = pathsInfo

        // 4. Информация о Classpath
        info["classloader"] = this.javaClass.classLoader.toString()
        try {
            val protectionDomain = this.javaClass.protectionDomain
            val codeSource = protectionDomain.codeSource
            info["jar_location"] = codeSource?.location?.toString() ?: "Unknown or not from JAR"
        } catch (e: Exception) {
            info["jar_location_error"] = e.message.toString()
        }

        return info
    }

    @GetMapping("/cnt")
    @ResponseBody
    fun getCnt(): String {
        val song =
            Song.loadListFromDb(
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
                withoutMarkersAndText = true,
            )
        println("Вызван getCnt. Количество записей в в базе данных: ${song.size}")
        return "Количество записей в в базе данных: ${song.size}"
    }

    @GetMapping("/fls")
    @ResponseBody
    fun getFls(): String {
        val files = getListFiles("/sm-karaoke/work").joinToString(", ")
        println("Вызван getFls. Файлы в папке /sm-karaoke/work: $files")
        return "Вызван getFls. Файлы в папке /sm-karaoke/work: $files"
    }

    @GetMapping("/song/{id}/shortinfo")
    fun getSongShortInfo(
        @PathVariable id: Long,
    ): ResponseEntity<SongShortInfoDto> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok(
            SongShortInfoDto(
                id = song.id,
                author = song.author,
                year = song.year,
                album = song.album,
                songName = song.songName,
            ),
        )
    }

    @GetMapping("/song/{id}/filedrums")
    fun getSongFileDrums(
        @PathVariable id: Long,
    ): ResponseEntity<Resource> {
        Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)?.let { song ->
            val filename = File(song.drumsNameFlac)
            val resource = FileSystemResource(filename)
            if (resource.exists()) {
                return ResponseEntity
                    .ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
                    .body(resource)
            }
        }
        return ResponseEntity.notFound().build()
    }

    @GetMapping("/song/{id}/filebass")
    fun getSongFileBass(
        @PathVariable id: Long,
    ): ResponseEntity<Resource> {
        Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)?.let { song ->
            val filename = File(song.bassNameFlac)
            val resource = FileSystemResource(filename)
            if (resource.exists()) {
                return ResponseEntity
                    .ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
                    .body(resource)
            }
        }
        return ResponseEntity.notFound().build()
    }

    @GetMapping("/song/{id}/filevoice")
    fun getSongFileVocal(
        @PathVariable id: Long,
    ): ResponseEntity<Resource> {
        Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)?.let { song ->
            val filename = File(song.vocalsNameFlac)
            val resource = FileSystemResource(filename)
            if (resource.exists()) {
                return ResponseEntity
                    .ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
                    .body(resource)
            }
        }
        return ResponseEntity.notFound().build()
    }

    @GetMapping("/song/{id}/fileminus")
    fun getSongFileMusic(
        @PathVariable id: Long,
    ): ResponseEntity<Resource> {
        Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)?.let { song ->
            val filename = File(song.accompanimentNameFlac)
            val resource = FileSystemResource(filename)
            if (resource.exists()) {
                return ResponseEntity
                    .ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
                    .body(resource)
            }
        }
        return ResponseEntity.notFound().build()
    }

    @GetMapping("/song/{id}/filesong")
    fun getSongFileSong(
        @PathVariable id: Long,
    ): ResponseEntity<Resource> {
        Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)?.let { song ->
            val filename = File(song.fileAbsolutePath)
            val resource = FileSystemResource(filename)
            if (resource.exists()) {
                return ResponseEntity
                    .ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment")
                    .body(resource)
            }
        }
        return ResponseEntity.notFound().build()
    }

    // Получение списка id песен, изменившихся с указанного момента
    @PostMapping("/songs/changed")
    @ResponseBody
    fun getChangedSongsIds(
        @RequestParam time: Long,
    ): List<Long> {
        val result: MutableList<Long> = mutableListOf()

        val connection = WORKING_DATABASE.getConnection()
        if (connection == null) {
            println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${WORKING_DATABASE.name}")
            return emptyList()
        }
        var rs: ResultSet? = null
        val sql = "select id from tbl_songs where EXTRACT(EPOCH FROM last_update at time zone 'UTC-3')*1000 > ?;"
        val statement = connection.prepareStatement(sql)
        statement.setLong(1, time)
        try {
            rs = statement.executeQuery()
            while (rs.next()) {
                result.add(rs.getLong("id"))
            }
//            if (result.isNotEmpty()) {
//                println("time = $time, ids = $result");
//            }

            return result
        } catch (e: SQLException) {
            // BR-052 (аудит #336, пакет PKG-S3-22): раньше исключение глушилось
            // (`printStackTrace` + пустой список), и polling-клиент получал 200 «изменений нет»,
            // молча пропуская правки. Теперь — лог через SLF4J с контекстом и 5xx.
            log.error("songs/changed: ошибка выборки изменённых песен (time={})", time, e)
            throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Не удалось получить изменения песен", e)
        } finally {
            try {
                rs?.close()
                statement?.close()
            } catch (e: SQLException) {
                AppLog.warn(
                    category = CATEGORY,
                    code = "API-CLOSE-001",
                    event = "api.jdbc.close.failed",
                    fields = mapOf("endpoint" to "songs/changed"),
                    error = e,
                )
            }
        }
    }

    // Получение списка id процессов, изменившихся с указанного момента
    @PostMapping("/processes/changed")
    @ResponseBody
    fun getChangedProcessesIds(
        @RequestParam time: Long,
    ): List<Long> {
        val result: MutableList<Long> = mutableListOf()

        val connection = WORKING_DATABASE.getConnection()
        if (connection == null) {
            println("[${Timestamp.from(Instant.now())}] Невозможно установить соединение с базой данных ${WORKING_DATABASE.name}")
            return emptyList()
        }
        var rs: ResultSet? = null
        val sql = "select id from tbl_processes where EXTRACT(EPOCH FROM last_update at time zone 'UTC-3')*1000 > ?;"
        val statement = connection.prepareStatement(sql)
        statement.setLong(1, time)
        try {
            rs = statement.executeQuery()
            while (rs.next()) {
                result.add(rs.getLong("id"))
            }
//            if (result.isNotEmpty()) {
//                println("time = $time, ids = $result");
//            }

            return result
        } catch (e: SQLException) {
            // BR-052: см. getChangedSongsIds — молчаливая «пустота» теряла изменения.
            log.error("processes/changed: ошибка выборки изменённых заданий (time={})", time, e)
            throw ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "Не удалось получить изменения заданий", e)
        } finally {
            try {
                rs?.close()
                statement?.close()
            } catch (e: SQLException) {
                AppLog.warn(
                    category = CATEGORY,
                    code = "API-CLOSE-001",
                    event = "api.jdbc.close.failed",
                    fields = mapOf("endpoint" to "processes/changed"),
                    error = e,
                )
            }
        }
    }

    // Копирование полей
    @PostMapping("/song/copyfieldsfromanother")
    @ResponseBody
    fun copyFieldsFromAnother(
        @RequestParam id: Long,
        @RequestParam idAnother: Long,
        @RequestParam fields: String,
    ): ResponseEntity<String> {
        // BR-048 (аудит #336, пакет PKG-S2-10): список полей больше не принимается
        // «как есть». `ID` и прочие идентифицирующие/путевые поля и неизвестные имена
        // отклоняются целиком, иначе copyFieldsFromAnother записывал чужой id в
        // fields[ID], а следующий saveToDbLocked() делал UPDATE чужой строки tbl_songs.
        val decision = SongCopyFieldsPolicy.decide(fields)
        if (!decision.isValid) {
            return ResponseEntity
                .badRequest()
                .body("Недопустимый список полей: ${decision.rejected.joinToString(";")}")
        }
        if (id == idAnother) {
            return ResponseEntity.badRequest().body("id и idAnother совпадают")
        }
        Song
            .loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                song.copyFieldsFromAnother(idAnother, decision.accepted)
            }
        return ResponseEntity.ok("OK")
    }

    // Поиск "оригинала" текущей песни (по кнопке на форме, для песен в статусе NONE) - при успехе копирует
    // текст/маркеры и возвращает true, иначе запускает поиск текста в Интернете и возвращает false
    @PostMapping("/song/findoriginal")
    @ResponseBody
    fun doFindOriginalForSong(
        @RequestParam id: Long,
    ): Boolean {
        val song =
            Song.loadFromDbById(id, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return false
        val original =
            findDuplicateOriginal(
                song,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        return if (original != null) {
            applyDuplicateOriginal(song, original)
            true
        } else {
            getLyricsSearch(song = song, lyricsFinderService = lyricsFinderService, engine = resolveLyricsSearchEngine())
            false
        }
    }

    // Список песен из той же "семьи" (совпадение id/root_id с текущей песней), с разницей длительности
    @PostMapping("/song/familysongs")
    @ResponseBody
    fun getFamilySongs(
        @RequestParam id: Long,
    ): List<FamilySongDto> {
        val song =
            Song.loadFromDbById(id, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return emptyList()
        val familyIds = findFamilySongIds(song, database = WORKING_DATABASE)
        val familySettings =
            Song.loadListFromDbByIds(
                familyIds,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val currentMs = song.ms
        val originalId = if (song.rootId != 0L) song.rootId else song.id
        return (familySettings.values + song)
            .map { s ->
                val diffMs = s.ms - currentMs
                val diffSeconds = Math.round(diffMs / 1000.0)
                FamilySongDto(
                    id = s.id,
                    songName = s.songName,
                    author = s.author,
                    album = s.album,
                    year = s.year,
                    diffSeconds = diffSeconds,
                    original = s.id == originalId,
                    current = s.id == song.id,
                    idStatus = s.idStatus,
                )
            }.sortedBy { it.year }
    }

    // Ручной поиск "оригинала" по (части) названия - без учёта пунктуации и с "ё"="е" (модалка "Похожие версии песни")
    @PostMapping("/song/searchoriginal")
    @ResponseBody
    fun searchOriginalCandidates(
        @RequestParam id: Long,
        @RequestParam search: String,
    ): List<FamilySongDto> {
        val song =
            Song.loadFromDbById(id, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return emptyList()
        val ids = searchSongsByNormalizedName(song, search, database = WORKING_DATABASE)
        if (ids.isEmpty()) return emptyList()
        val candidates =
            Song.loadListFromDbByIds(
                ids,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val currentMs = song.ms
        val originalId = if (song.rootId != 0L) song.rootId else song.id
        return candidates.values
            .map { s ->
                val diffMs = s.ms - currentMs
                val diffSeconds = Math.round(diffMs / 1000.0)
                FamilySongDto(
                    id = s.id,
                    songName = s.songName,
                    author = s.author,
                    album = s.album,
                    year = s.year,
                    diffSeconds = diffSeconds,
                    original = s.id == originalId,
                    current = s.id == song.id,
                    idStatus = s.idStatus,
                )
            }.sortedBy { it.year }
    }

    // Выбор песни из модалки "Похожие версии песни" - копирует текст/маркеры, безусловно проставляет
    // root_id (осознанный выбор пользователя) и условно статус (только если он ещё NONE/0 -> TEXT_CREATE/1).
    // Дополнительно сохраняет три аудиополя (audioParentId, audioSimilarityPercent, audioDeltaMs),
    // связанные с выбранным кандидатом. Параметр audioSimilarityPercent nullable: отсутствие обеих
    // метрик (audioSimilarityPercent и deltaMs) означает выбор без сверки и приводит к записи 0/0;
    // частичная пара (только одна из двух метрик) отклоняется 400 Bad Request до изменения записи.
    // Подробнее — archive/docs/features/songs-table.md (FR-009).
    @PostMapping("/song/selectfamilysong")
    @ResponseBody
    fun selectFamilySong(
        @RequestParam id: Long,
        @RequestParam idAnother: Long,
        @RequestParam(required = false) deltaMs: Long?,
        @RequestParam(required = false) audioSimilarityPercent: Int?,
    ): SelectFamilySongResultDto? {
        if (id == idAnother) {
            throw IllegalArgumentException("Выбор текущей песни недопустим: id == idAnother ($id)")
        }
        // Валидация парности nullable-метрик: либо обе, либо ни одной. Дельта=0 разрешена как
        // успешный результат сверки, но без процента считается частичной парой.
        val hasPercent = audioSimilarityPercent != null
        val hasDelta = deltaMs != null
        if (hasPercent != hasDelta) {
            throw IllegalArgumentException(
                "Метрики сверки должны передаваться парой: либо обе, либо ни одной.",
            )
        }
        if (hasPercent && (audioSimilarityPercent < 0 || audioSimilarityPercent > 100)) {
            throw IllegalArgumentException(
                "audioSimilarityPercent должен быть в диапазоне 0..100, получено $audioSimilarityPercent",
            )
        }
        val song =
            Song.loadFromDbById(id, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return null
        val another =
            Song.loadFromDbById(
                idAnother,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
                ?: return null
        // Ручной режим: явно передаём audioParentId = another.id и согласованные метрики (или 0/0).
        val resolvedPercent = audioSimilarityPercent ?: 0
        val resolvedDelta = deltaMs ?: 0L
        applyFamilySongSelection(
            song = song,
            another = another,
            deltaMs = deltaMs,
            audioParentId = another.id,
            audioSimilarityPercent = resolvedPercent,
            audioDeltaMs = resolvedDelta,
        )
        // Пост-сохранительная проверка: helper уже выполнил saveToDb(); перечитываем и убеждаемся,
        // что три аудиополя действительно записаны. Иначе возвращаем ошибку вместо ложного успеха.
        val reloaded =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
                ?: throw IllegalStateException("Не удалось перечитать запись id=$id после сохранения")
        if (reloaded.audioParentId != another.id ||
            reloaded.audioSimilarityPercent != resolvedPercent ||
            reloaded.audioDeltaMs != resolvedDelta
        ) {
            throw IllegalStateException(
                "Аудиополя не подтверждены после сохранения: " +
                    "parent=${reloaded.audioParentId} (ожидалось ${another.id}), " +
                    "percent=${reloaded.audioSimilarityPercent} (ожидалось $resolvedPercent), " +
                    "deltaMs=${reloaded.audioDeltaMs} (ожидалось $resolvedDelta)",
            )
        }
        return SelectFamilySongResultDto(
            rootId = song.rootId,
            idStatus = song.idStatus,
            audioParentId = reloaded.audioParentId,
            audioSimilarityPercent = reloaded.audioSimilarityPercent,
            audioDeltaMs = reloaded.audioDeltaMs,
        )
    }

    // Акустическая сверка текущей песни с кандидатом в оригинал (модалка "Похожие версии песни",
    // кнопки "Сверить"/"Сверить все"). Кросс-корреляция огибающих вокальных стемов - см. WaveformCompare.
    @PostMapping("/song/comparewaveform")
    @ResponseBody
    fun compareWaveform(
        @RequestParam id: Long,
        @RequestParam idAnother: Long,
    ): WaveformCompareResultDto {
        val song =
            Song.loadFromDbById(id, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return WaveformCompareResultDto(idAnother, 0, 0, "", false, "Текущая песня не найдена")
        val another =
            Song.loadFromDbById(
                idAnother,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
                ?: return WaveformCompareResultDto(idAnother, 0, 0, "", false, "Кандидат не найден")
        return WaveformCompare.compareWaveforms(song, another)
    }

    // Поиск и сохранение "аудио-родителя" - независимо от кураторского root_id: акустически
    // сравнивает песню со всеми кандидатами (семья + текстовый поиск по названию, как в модалке
    // "Похожие версии песни" / "Сверить все") и запоминает id наиболее похожей, % схожести и
    // сдвиг в мс (порог 95%, см. AUDIO_PARENT_THRESHOLD). НЕ трогает root_id/текст/маркеры/статус -
    // задел на будущую автоматизацию добавления новых песен.
    @PostMapping("/song/findaudioparent")
    @ResponseBody
    fun findAudioParent(
        @RequestParam id: Long,
    ): FindAudioParentResultDto? {
        val song =
            Song.loadFromDbById(id, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return null
        val result = findAudioParentByWaveform(song, WORKING_DATABASE, storageService, storageApiClient)
        return FindAudioParentResultDto(
            audioParentId = song.audioParentId,
            audioSimilarityPercent = song.audioSimilarityPercent,
            audioDeltaMs = song.audioDeltaMs,
            matched = result.matched,
            reason = result.reason,
        )
    }

    // Получение исходного текста для голоса
    @PostMapping("/song/voicesourcetext")
    @ResponseBody
    fun getSongSourceText(
        @RequestParam id: Long,
        @RequestParam voiceId: Int,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                song.getSourceText(voiceId)
            } ?: ""
        return text
    }

    // diffbeats + 1
    @PostMapping("/song/diffbeatsinc")
    @ResponseBody
    fun diffBeatsIncrement(
        @RequestParam id: Long,
    ): Long {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        return song?.let {
            song.fields[SongField.DIFFBEATS] = (song.diffBeats + 1).toString()
            song.saveToDb()
            song.diffBeats
        } ?: -1
    }

    // diffbeats -+ 1
    @PostMapping("/song/diffbeatsdec")
    @ResponseBody
    fun diffBeatsDecrement(
        @RequestParam id: Long,
    ): Long {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        return song?.let {
            if (song.diffBeats > 0) {
                song.fields[SongField.DIFFBEATS] = (song.diffBeats - 1).toString()
                song.saveToDb()
            }
            song.diffBeats
        } ?: -1
    }

    // Получение sheetsageinfo
    @PostMapping("/song/sheetsageinfo")
    @ResponseBody
    fun getSheetsageinfo(
        @RequestParam id: Long,
    ): Map<String, Any> {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val sheetsageinfo =
            song?.let {
                song.sheetsageInfo.toMap()
            } ?: emptyMap()
        return sheetsageinfo
    }

    // Получение sheetsageinfo - tempo
    @PostMapping("/song/sheetsageinfobpm")
    @ResponseBody
    fun getSheetsageinfoBpm(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        // BR-051 (аудит #336, пакет PKG-S3-22): `sheetsageInfo` — пустая map у песни без
        // файлов Sheetsage, поэтому `null as String` давал NPE → HTTP 500. Контракт API —
        // пустая строка (UI проверяет `if (bpm !== '')`), поэтому читаем безопасно.
        return sheetsageString(song?.sheetsageInfo, "tempo")
    }

    // Получение sheetsageinfo - key
    @PostMapping("/song/sheetsageinfokey")
    @ResponseBody
    fun getSheetsageinfoKey(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        // BR-051: см. getSheetsageinfoBpm — безопасное чтение вместо `as String`.
        return sheetsageString(song?.sheetsageInfo, "key")
    }

    // Получение sheetsageinfo - chords
    @PostMapping("/song/sheetsageinfochords")
    @ResponseBody
    fun getSheetsageinfoChords(
        @RequestParam id: Long,
    ): List<String> {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        // BR-051: `as List<String>` на пустой/чужой структуре давал ClassCastException/NPE.
        return sheetsageStringList(song?.sheetsageInfo, "chords")
    }

    // Получение sheetsageinfo - beattimes
    @PostMapping("/song/sheetsageinfobeattimes")
    @ResponseBody
    fun getSheetsageinfoBeattimes(
        @RequestParam id: Long,
    ): List<Double> {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        // BR-051: `as List<Double>` на пустой/чужой структуре давал ClassCastException/NPE.
        return sheetsageDoubleList(song?.sheetsageInfo, "beattimes")
    }

    // Получение слогов для голоса
    @PostMapping("/song/voicesourcesyllables")
    @ResponseBody
    fun getSongSourceSyllables(
        @RequestParam id: Long,
        @RequestParam voiceId: Int,
    ): List<String> {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val syllables =
            song?.let {
                song.getSourceSyllables(voiceId)
            } ?: emptyList()
        return syllables
    }

    // Получение маркеров для голоса
    @PostMapping("/song/voicesourcemarkers")
    @ResponseBody
    fun getSongSourceMarkers(
        @RequestParam id: Long,
        @RequestParam voiceId: Int,
    ): List<SourceMarker> {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val markers =
            song?.let {
                song.getSourceMarkers(voiceId)
            } ?: emptyList()
        return markers
    }

    // Получение форматированного текста
    @PostMapping("/song/textformatted")
    @ResponseBody
    fun getSongTextFormatted(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
//            song.getTextFormatted()
                song.formattedTextSong
            } ?: ""
        return text
    }

    // Получение форматированного текста с нотами
    @PostMapping("/song/notesformatted")
    @ResponseBody
    fun getSongFormattedNotes(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
//            song.getFormattedNotes()
                song.formattedTextTabs
            } ?: ""
        return text
    }

    // Получение форматированного текста с аккордами
    @PostMapping("/song/chordsformatted")
    @ResponseBody
    fun getSongFormattedChords(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
//            song.getFormattedChords()
                song.formattedTextChords
            } ?: ""
        return text
    }

    // Получение текста заголовка для boosty
    @PostMapping("/song/textboostyhead")
    @ResponseBody
    fun getSongTextBoostyHead(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getTextBoostyHead()
                text
            } ?: ""
        return text
    }

    // Получение текста тела для boosty
    @PostMapping("/song/textboostybody")
    @ResponseBody
    fun getSongTextBoostyBody(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getTextBoostyBody()
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для sponsr
    @PostMapping("/song/textsponsrhead")
    @ResponseBody
    fun getSongTextSponsrHead(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getTextBoostyHead()
                text
            } ?: ""
        return text
    }

    // Получение текста тела для sponsr
    @PostMapping("/song/textsponsrbody")
    @ResponseBody
    fun getSongTextSponsrBody(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getTextSponsrBody()
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для boostyFiles
    @PostMapping("/song/textboostyfileshead")
    @ResponseBody
    fun getSongTextBoostyFilesHead(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getTextBoostyFilesHead()
                text
            } ?: ""
        return text
    }

    // Получение текста тела VkGroup
    @PostMapping("/song/textvkbody")
    @ResponseBody
    fun getSongTextVkBody(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getVKGroupDescription()
                text
            } ?: ""
        return text
    }

    // Получение текста тела VkGroup
    @PostMapping("/song/textvkbodysponsr")
    @ResponseBody
    fun getSongTextVkBodySponsr(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getVKGroupDescriptionSponsr()
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Dzen Karaoke
    @PostMapping("/song/textdzenkaraokeheader")
    @ResponseBody
    fun getSongTextDzenKaraokeHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionHeader(SongVersion.KARAOKE, 140)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Dzen Karaoke
    @PostMapping("/song/textdzenkaraokewoheader")
    @ResponseBody
    fun getSongTextDzenKaraokeWOHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionWOHeaderWithTimecodes(SongVersion.KARAOKE, 5000)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Dzen Lyrics
    @PostMapping("/song/textdzenlyricsheader")
    @ResponseBody
    fun getSongTextDzenLyricsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionHeader(SongVersion.LYRICS, 140)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Dzen Lyrics
    @PostMapping("/song/textdzenlyricswoheader")
    @ResponseBody
    fun getSongTextDzenLyricsWOHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionWOHeaderWithTimecodes(SongVersion.LYRICS, 5000)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Dzen Chords
    @PostMapping("/song/textdzenchordsheader")
    @ResponseBody
    fun getSongTextDzenChordsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionHeader(SongVersion.CHORDS, 140)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Dzen Tabs
    @PostMapping("/song/textdzentabsheader")
    @ResponseBody
    fun getSongTextDzenTabsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionHeader(SongVersion.TABS, 140)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Dzen Chords
    @PostMapping("/song/textdzenchordswoheader")
    @ResponseBody
    fun getSongTextDzenChordsWOHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionWOHeaderWithTimecodes(SongVersion.CHORDS, 5000)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Dzen Tabs
    @PostMapping("/song/textdzentabswoheader")
    @ResponseBody
    fun getSongTextDzenTabsWOHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionWOHeaderWithTimecodes(SongVersion.TABS, 5000)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Dzen Demo
    @PostMapping("/song/textdzendemoheader")
    @ResponseBody
    fun getSongTextDzenDemoHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionDemoHeader(140)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Dzen Demo
    @PostMapping("/song/textdzendemowoheader")
    @ResponseBody
    fun getSongTextDzenDemoWOHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionWOHeaderWithTimecodesDemo(5000)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Platforma Karaoke
    @PostMapping("/song/textplkaraokeheader")
    @ResponseBody
    fun getSongTextPlKaraokeHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionHeader(SongVersion.KARAOKE, 100)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Platforma Karaoke
    @PostMapping("/song/textplkaraokewoheader")
    @ResponseBody
    fun getSongTextPlKaraokeWOHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionWOHeaderWithTimecodes(SongVersion.KARAOKE, 5000, 100)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Platforma Lyrics
    @PostMapping("/song/textpllyricsheader")
    @ResponseBody
    fun getSongTextPlLyricsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionHeader(SongVersion.LYRICS, 100)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Platforma Lyrics
    @PostMapping("/song/textpllyricswoheader")
    @ResponseBody
    fun getSongTextPlLyricsWOHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionWOHeaderWithTimecodes(SongVersion.LYRICS, 5000, 100)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Platforma Chords
    @PostMapping("/song/textplchordsheader")
    @ResponseBody
    fun getSongTextPlChordsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionHeader(SongVersion.CHORDS, 100)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Platforma Tabs
    @PostMapping("/song/textpltabsheader")
    @ResponseBody
    fun getSongTextPlTabsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionHeader(SongVersion.TABS, 100)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Platforma Chords
    @PostMapping("/song/textplchordswoheader")
    @ResponseBody
    fun getSongTextPlChordsWOHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionWOHeaderWithTimecodes(SongVersion.CHORDS, 5000, 100)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Platforma Tabs
    @PostMapping("/song/textpltabswoheader")
    @ResponseBody
    fun getSongTextPlTabsWOHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionWOHeaderWithTimecodes(SongVersion.TABS, 5000, 100)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Vk Karaoke
    @PostMapping("/song/textvkkaraokeheader")
    @ResponseBody
    fun getSongTextVkKaraokeHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                // specs/544-song-artifact-cleanup (FR-008): SongRenderContext больше не
                // конструируется ради побочного эффекта — он перезаписывал .srt-файлы,
                // а результат конструирования здесь не использовался.
                val text = it.getDescriptionVkHeader(SongVersion.KARAOKE)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Vk Karaoke
    @PostMapping("/song/textvkkaraoke")
    @ResponseBody
    fun getSongTextVkKaraoke(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionVk(SongVersion.KARAOKE)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Vk Lyrics
    @PostMapping("/song/textvklyricsheader")
    @ResponseBody
    fun getSongTextVkLyricsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionVkHeader(SongVersion.LYRICS)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Vk Lyrics
    @PostMapping("/song/textvklyrics")
    @ResponseBody
    fun getSongTextVkLyrics(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionVk(SongVersion.LYRICS)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Vk Chords
    @PostMapping("/song/textvkchordsheader")
    @ResponseBody
    fun getSongTextVkChordsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionVkHeader(SongVersion.CHORDS)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Vk Tabs
    @PostMapping("/song/textvktabsheader")
    @ResponseBody
    fun getSongTextVkTabsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionVkHeader(SongVersion.TABS)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Vk Chords
    @PostMapping("/song/textvkchords")
    @ResponseBody
    fun getSongTextVkChords(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionVk(SongVersion.CHORDS)
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Vk Tabs
    @PostMapping("/song/textvktabs")
    @ResponseBody
    fun getSongTextVkTabs(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionVk(SongVersion.TABS)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Vk Demo
    @PostMapping("/song/textvkdemoheader")
    @ResponseBody
    fun getSongTextVkDemoHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionVkDemoHeader()
                text
            } ?: ""
        return text
    }

    // Получение текста тела для Vk Demo
    @PostMapping("/song/textvkdemo")
    @ResponseBody
    fun getSongTextVkDemo(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionVkDemo()
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Telegram Karaoke
    @PostMapping("/song/texttelegramkaraokeheader")
    @ResponseBody
    fun getSongTextTelegramKaraokeHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionTelegramHeader(SongVersion.KARAOKE)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Telegram Lyrics
    @PostMapping("/song/texttelegramlyricsheader")
    @ResponseBody
    fun getSongTextTelegramLyricsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionTelegramHeader(SongVersion.LYRICS)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Telegram Chords
    @PostMapping("/song/texttelegramchordsheader")
    @ResponseBody
    fun getSongTextTelegramChordsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionTelegramHeader(SongVersion.CHORDS)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Telegram Tabs
    @PostMapping("/song/texttelegramtabsheader")
    @ResponseBody
    fun getSongTextTelegramTabsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionTelegramHeader(SongVersion.TABS)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Telegram Demo
    @PostMapping("/song/texttelegramdemoheader")
    @ResponseBody
    fun getSongTextTelegramDemoHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionTelegramDemoHeader()
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Max Karaoke
    @PostMapping("/song/textmaxkaraokeheader")
    @ResponseBody
    fun getSongTextMaxKaraokeHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionMaxHeader(SongVersion.KARAOKE)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Max Lyrics
    @PostMapping("/song/textmaxlyricsheader")
    @ResponseBody
    fun getSongTextMaxLyricsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionMaxHeader(SongVersion.LYRICS)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Max Chords
    @PostMapping("/song/textmaxchordsheader")
    @ResponseBody
    fun getSongTextMaxChordsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionMaxHeader(SongVersion.CHORDS)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Max Tabs
    @PostMapping("/song/textmaxtabsheader")
    @ResponseBody
    fun getSongTextMaxTabsHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionMaxHeader(SongVersion.TABS)
                text
            } ?: ""
        return text
    }

    // Получение текста заголовка для Max Demo
    @PostMapping("/song/textmaxdemoheader")
    @ResponseBody
    fun getSongTextMaxDemoHeader(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val text =
            song?.let {
                val text = it.getDescriptionMaxDemoHeader()
                text
            } ?: ""
        return text
    }

    // Получение indexTabsVariant
    @PostMapping("/song/indextabsvariant")
    @ResponseBody
    fun getSongIndexTabsVariant(
        @RequestParam id: Long,
    ): Int {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        return song?.indexTabsVariant ?: 0
    }

    // Получение списка авторов
    @PostMapping("/songs/authors")
    @ResponseBody
    fun authors(): Map<String, Any> =
        mapOf(
            "authors" to Song.loadListAuthors(database = WORKING_DATABASE),
        )

    // Получение списка словарей
    @PostMapping("/songs/dicts")
    @ResponseBody
    fun dicts(): Map<String, Any> =
        mapOf(
            "dicts" to
                TEXT_FILE_DICTS.keys
                    .toMutableList()
                    .sorted()
                    .toList(),
        )

    // Получение списка статусов процессов
    @PostMapping("/processes/countwaiting")
    @ResponseBody
    fun getCountWaiting(): Long = KaraokeProcess.getCountWaiting(database = WORKING_DATABASE)

    // Получение списка статусов процессов
    @PostMapping("/processes/statuses")
    @ResponseBody
    fun processesStatuses(): Map<String, Any> =
        mapOf(
            "statuses" to KaraokeProcessStatuses.entries.toTypedArray(),
        )

    // Получение списка типов процессов
    @PostMapping("/processes/types")
    @ResponseBody
    fun processesTypes(): Map<String, Any> =
        mapOf(
            "authors" to KaraokeProcessStatuses.entries.toTypedArray(),
        )

    // Получение списка песен по списку id
    @PostMapping("/songs/ids")
    @ResponseBody
    fun apisSongsByIds(
        @RequestParam ids: List<Long>,
    ): List<SongDTO> =
        Song
            .loadListFromDb(
                mapOf(Pair("ids", ids.joinToString(","))),
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
                withoutMarkersAndText = true,
            ).map {
                it.toDTO()
            }

    // Получение списка процессов по списку id
    @PostMapping("/processes/ids")
    @ResponseBody
    fun apisProcessesByIds(
        @RequestParam ids: List<Long>,
    ): List<KaraokeProcessDTO> =
        KaraokeProcess.loadList(mapOf(Pair("ids", ids.joinToString(","))), database = WORKING_DATABASE).map {
            it.toDTO()
        }

    // список publications
    @PostMapping("/publications")
    @ResponseBody
    fun publications(
        @RequestParam(required = false) filterDateFrom: String?,
        @RequestParam(required = false) filterDateTo: String?,
        @RequestParam(required = false) filterCond: String?,
    ): Map<String, Any> {
        val args: MutableMap<String, String> = mutableMapOf()
        filterDateFrom?.let { if (filterDateFrom != "") args["publish_date_from"] = filterDateFrom }
        filterDateTo?.let { if (filterDateTo != "") args["filter_date_to"] = filterDateTo }
        filterCond?.let { if (filterCond != "") args["filter_cond"] = filterCond }

        return mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "publications" to
                Publication
                    .getPublicationList(
                        args,
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    ).map {
                        it.toDTO()
                    },
        )
    }

    // список unpublications
    @PostMapping("/unpublications")
    @ResponseBody
    fun unpublications(): Map<String, Any> =
        mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "publications" to
                Publication
                    .getUnPublicationList(
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    ).map { publication ->
                        publication.map { it.toDTO() }
                    },
        )

    // список skipedpublications
    @PostMapping("/skipedpublications")
    @ResponseBody
    fun skipedPublications(): Map<String, Any> =
        mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "publications" to
                Publication
                    .getSkipedPublicationList(
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    ).map { publish ->
                        publish.map { it.toDTO() }
                    },
        )

    // список publications
    @PostMapping("/publications2")
    @ResponseBody
    fun publications2(
        @RequestParam(required = false) filterDateFrom: String?,
        @RequestParam(required = false) filterDateTo: String?,
        @RequestParam(required = false) filterCond: String?,
    ): Map<String, Any> {
        val args: MutableMap<String, String> = mutableMapOf()
        filterDateFrom?.let { if (filterDateFrom != "") args["publish_date_from"] = filterDateFrom }
        filterDateTo?.let { if (filterDateTo != "") args["filter_date_to"] = filterDateTo }
        filterCond?.let { if (filterCond != "") args["filter_cond"] = filterCond }

        return mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "publications" to
                CrossSong.publications(
                    Publication.getSongListForPublications(
                        args,
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    ),
                ),
        )
    }

    // список unpublications
    @PostMapping("/unpublications2")
    @ResponseBody
    fun unpublications2(): Map<String, Any> =
        mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "publications" to
                CrossSong.unpublications(
                    Publication.getSongListForUnpublications(
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    ),
                ),
        )

    @PostMapping("/publicationsdigest")
    @ResponseBody
    fun publicationsDigest(
        @RequestParam(required = false) filterDateFrom: String?,
        @RequestParam(required = false) filterDateTo: String?,
        @RequestParam(required = false) filterCond: String?,
    ): ResponseEntity<Map<String, Any>> {
        // BR-411 (аудит #336, пакет PKG-S2-17, OpenProject #380): формат даты проверяется
        // явно и отвечает 400. Раньше невалидная строка (например `NaN.NaN.N`, которую
        // присылал фронт после клика по кнопке EXCLUSIVE) доходила до
        // `SimpleDateFormat.parse` в Publication и валила запрос в HTTP 500 —
        // глобального @ControllerAdvice в приложении нет, поэтому пользователь видел
        // «ошибка сервера» вместо причины. Ошибка формата — ошибка клиента (400).
        val dateParams = listOf("filterDateFrom" to filterDateFrom, "filterDateTo" to filterDateTo)
        for ((paramName, paramValue) in dateParams) {
            if (!paramValue.isNullOrBlank() && parsePublishFilterDate(paramValue) == null) {
                return ResponseEntity.badRequest().body(
                    mapOf(
                        "error" to "Некорректная дата в параметре $paramName: ожидается dd.MM.yy",
                        "parameter" to paramName,
                    ),
                )
            }
        }
        val args: MutableMap<String, String> = mutableMapOf()
        filterDateFrom?.let { if (filterDateFrom != "") args["filter_date_from"] = filterDateFrom }
        filterDateTo?.let { if (filterDateTo != "") args["filter_date_to"] = filterDateTo }
        filterCond?.let { if (filterCond != "") args["filter_cond"] = filterCond }
        val listOfSongs =
            Publication.getSongListForPublications(
                args,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val publications =
            when (filterCond) {
                "unpublish", "undone" -> {
                    CrossSong.unpublications(listOfSongs)
                }
                "skiped" -> {
                    CrossSong.skiped(listOfSongs)
                }
                else -> {
                    CrossSong.publications(listOfSongs)
                }
            }
        return ResponseEntity.ok(
            mapOf(
                "workInContainer" to APP_WORK_IN_CONTAINER,
                "publicationsDigest" to publications,
            ),
        )
    }

    @PostMapping("/processesdigests")
    @ResponseBody
    fun apisProcessesDigest(
        @RequestParam(required = false) filterId: String?,
        @RequestParam(required = false) filterThreadId: String?,
        @RequestParam(required = false) filterName: String?,
        @RequestParam(required = false) filterStatus: String?,
        @RequestParam(required = false) filterOrder: String?,
        @RequestParam(required = false) filterPriority: String?,
        @RequestParam(required = false) filterDescription: String?,
        @RequestParam(required = false) filterSongId: String?,
        @RequestParam(required = false) filterType: String?,
        @RequestParam(required = false) filterLimit: String?,
        @RequestParam(required = false) filterNotail: String?,
    ): ResponseEntity<Map<String, Any>> {
        val args: MutableMap<String, String> = mutableMapOf()
        filterId?.let { if (filterId != "") args["id"] = filterId }
        filterThreadId?.let { if (filterThreadId != "") args["thread_id"] = filterThreadId }
        filterName?.let { if (filterName != "") args["process_name"] = filterName }
        filterStatus?.let { if (filterStatus != "") args["process_status"] = filterStatus }
        filterOrder?.let { if (filterOrder != "") args["process_order"] = filterOrder }
        filterPriority?.let { if (filterPriority != "") args["process_priority"] = filterPriority }
        filterDescription?.let { if (filterDescription != "") args["process_description"] = filterDescription }
        filterSongId?.let { if (filterSongId != "") args["song_id"] = filterSongId }
        filterType?.let { if (filterType != "") args["process_type"] = filterType }
        // BR-034 (аудит #336, пакет PKG-S3-22): нечисловой/отрицательный `filterLimit`
        // раньше доходил до `toInt()`/`result[i]` в `KaraokeProcess.loadList` и валил
        // запрос в HTTP 500. Это ошибка клиента, а не сервера → 400 с причиной.
        filterLimit?.takeIf { it != "" }?.let {
            val parsed = it.trim().toIntOrNull()
            if (parsed == null || parsed < 0) {
                return ResponseEntity.badRequest().body(
                    mapOf("error" to "Некорректный filterLimit: ожидается неотрицательное целое число"),
                )
            }
            args["filter_limit"] = parsed.toString()
        }
        filterNotail?.let { if (filterNotail != "") args["filter_notail"] = filterNotail }

        return ResponseEntity.ok(
            mapOf(
                "workInContainer" to APP_WORK_IN_CONTAINER,
                "processesDigests" to KaraokeProcess.loadList(args, WORKING_DATABASE).map { it.toDTO() },
                "statuses" to KaraokeProcessStatuses.entries.toTypedArray(),
                "types" to KaraokeProcessTypes.entries.toTypedArray(),
            ),
        )
    }

    @PostMapping("/songshistory")
    @ResponseBody
    fun apisSongsHistory(): Map<String, Any> {
        val history = SongsHistory().toDTO()
        return mapOf(
            "history" to history,
        )
    }

    // Получение списка песен
    @PostMapping("/songsdigests")
    @ResponseBody
    fun apisSongsDigests(
        @RequestParam(required = false) filterId: String?,
        @RequestParam(required = false) filterSongName: String?,
        @RequestParam(required = false) filterAuthor: String?,
        @RequestParam(required = false) filterYear: String?,
        @RequestParam(required = false) filterAlbum: String?,
        @RequestParam(required = false) filterTrack: String?,
        @RequestParam(required = false) filterTags: String?,
        @RequestParam(required = false) filterDate: String?,
        @RequestParam(required = false) filterTime: String?,
        @RequestParam(required = false) filterStatus: String?,
        @RequestParam(required = false) flagBoosty: String?,
        @RequestParam(required = false) flagSponsr: String?,
        @RequestParam(required = false) flagVk: String?,
        @RequestParam(required = false) flagDzenLyrics: String?,
        @RequestParam(required = false) flagDzenKaraoke: String?,
        @RequestParam(required = false) flagDzenChords: String?,
        @RequestParam(required = false) flagDzenMelody: String?,
        @RequestParam(required = false) flagVkLyrics: String?,
        @RequestParam(required = false) flagVkKaraoke: String?,
        @RequestParam(required = false) flagVkChords: String?,
        @RequestParam(required = false) flagVkMelody: String?,
        @RequestParam(required = false) flagTelegramLyrics: String?,
        @RequestParam(required = false) flagTelegramKaraoke: String?,
        @RequestParam(required = false) flagTelegramChords: String?,
        @RequestParam(required = false) flagTelegramMelody: String?,
        @RequestParam(required = false) flagPlLyrics: String?,
        @RequestParam(required = false) flagPlKaraoke: String?,
        @RequestParam(required = false) flagPlChords: String?,
        @RequestParam(required = false) flagPlMelody: String?,
        @RequestParam(required = false) flagMaxLyrics: String?,
        @RequestParam(required = false) flagMaxKaraoke: String?,
        @RequestParam(required = false) flagMaxChords: String?,
        @RequestParam(required = false) flagMaxMelody: String?,
        @RequestParam(required = false) flagFree: String?,
        @RequestParam(required = false) filterResultVersion: String?,
        @RequestParam(required = false) filterCountVoices: String?,
        @RequestParam(required = false) filterVersionBoosty: String?,
        @RequestParam(required = false) filterVersionBoostyFiles: String?,
        @RequestParam(required = false) filterVersionSponsr: String?,
        @RequestParam(required = false) filterVersionDzenKaraoke: String?,
        @RequestParam(required = false) filterVersionVkKaraoke: String?,
        @RequestParam(required = false) filterVersionTelegramKaraoke: String?,
        @RequestParam(required = false) filterVersionPlKaraoke: String?,
        @RequestParam(required = false) filterVersionMaxKaraoke: String?,
        @RequestParam(required = false) filterRate: String?,
        @RequestParam(required = false) filterStatusProcessLyrics: String?,
        @RequestParam(required = false) filterStatusProcessKaraoke: String?,
        @RequestParam(required = false) filterStatusProcessDemo: String?,
        @RequestParam(required = false) filterIsSync: String?,
        @RequestParam(required = false) filterRootId: String?,
        @RequestParam(required = false) filterAudioParentId: String?,
        @RequestParam(required = false) filterSongType: String?,
        // filterAssignmentStatus/target — фильтр по назначенному заданию онлайн-редактора ("unassigned"
        // или dbValue из SongAssignmentStatus). Song по-прежнему всегда грузятся из WORKING_DATABASE
        // (как раньше) — target относится ТОЛЬКО к тому, где искать назначения (local/remote).
        @RequestParam(required = false) filterAssignmentStatus: String?,
        @RequestParam(required = false) target: String?,
    ): Map<String, Any> {
        val args: MutableMap<String, String> = mutableMapOf()
        filterId?.let { if (filterId != "") args["id"] = filterId }
        filterSongName?.let { if (filterSongName != "") args["song_name"] = filterSongName }
        filterAuthor?.let { if (filterAuthor != "") args["song_author"] = filterAuthor }
        filterAlbum?.let { if (filterAlbum != "") args["song_album"] = filterAlbum }
        filterDate?.let { if (filterDate != "") args["publish_date"] = filterDate }
        filterTime?.let { if (filterTime != "") args["publish_time"] = filterTime }
        filterYear?.let { if (filterYear != "") args["song_year"] = filterYear }
        filterTrack?.let { if (filterTrack != "") args["song_track"] = filterTrack }
        filterTags?.let { if (filterTags != "") args["tags"] = filterTags }
        filterStatus?.let { if (filterStatus != "") args["id_status"] = filterStatus }
        flagBoosty?.let { if (flagBoosty != "") args["flag_boosty"] = flagBoosty }
        flagSponsr?.let { if (flagSponsr != "") args["flag_sponsr"] = flagSponsr }
        flagVk?.let { if (flagVk != "") args["flag_vk"] = flagVk }
        flagDzenLyrics?.let { if (flagDzenLyrics != "") args["flag_dzen_lyrics"] = flagDzenLyrics }
        flagDzenKaraoke?.let { if (flagDzenKaraoke != "") args["flag_dzen_karaoke"] = flagDzenKaraoke }
        flagDzenChords?.let { if (flagDzenChords != "") args["flag_dzen_chords"] = flagDzenChords }
        flagDzenMelody?.let { if (flagDzenMelody != "") args["flag_dzen_melody"] = flagDzenMelody }
        flagVkLyrics?.let { if (flagVkLyrics != "") args["flag_vk_lyrics"] = flagVkLyrics }
        flagVkKaraoke?.let { if (flagVkKaraoke != "") args["flag_vk_karaoke"] = flagVkKaraoke }
        flagVkChords?.let { if (flagVkChords != "") args["flag_vk_chords"] = flagVkChords }
        flagVkMelody?.let { if (flagVkMelody != "") args["flag_vk_melody"] = flagVkMelody }
        flagTelegramLyrics?.let { if (flagTelegramLyrics != "") args["flag_telegram_lyrics"] = flagTelegramLyrics }
        flagTelegramKaraoke?.let { if (flagTelegramKaraoke != "") args["flag_telegram_karaoke"] = flagTelegramKaraoke }
        flagTelegramChords?.let { if (flagTelegramChords != "") args["flag_telegram_chords"] = flagTelegramChords }
        flagTelegramMelody?.let { if (flagTelegramMelody != "") args["flag_telegram_melody"] = flagTelegramMelody }
        flagPlLyrics?.let { if (flagPlLyrics != "") args["flag_pl_lyrics"] = flagPlLyrics }
        flagPlKaraoke?.let { if (flagPlKaraoke != "") args["flag_pl_karaoke"] = flagPlKaraoke }
        flagPlChords?.let { if (flagPlChords != "") args["flag_pl_chords"] = flagPlChords }
        flagPlMelody?.let { if (flagPlMelody != "") args["flag_pl_melody"] = flagPlMelody }
        flagMaxLyrics?.let { if (flagMaxLyrics != "") args["flag_max_lyrics"] = flagMaxLyrics }
        flagMaxKaraoke?.let { if (flagMaxKaraoke != "") args["flag_max_karaoke"] = flagMaxKaraoke }
        flagMaxChords?.let { if (flagMaxChords != "") args["flag_max_chords"] = flagMaxChords }
        flagMaxMelody?.let { if (flagMaxMelody != "") args["flag_max_melody"] = flagMaxMelody }
        flagFree?.let { if (flagFree != "") args["flag_free"] = flagFree }
        filterResultVersion?.let { if (filterResultVersion != "") args["filter_result_version"] = filterResultVersion }
        filterCountVoices?.let { if (filterCountVoices != "") args["filter_count_voices"] = filterCountVoices }
        filterVersionBoosty?.let { if (filterVersionBoosty != "") args["filter_version_boosty"] = filterVersionBoosty }
        filterVersionBoostyFiles?.let { if (filterVersionBoostyFiles != "") args["filter_version_boosty_files"] = filterVersionBoostyFiles }
        filterVersionSponsr?.let { if (filterVersionSponsr != "") args["filter_version_sponsr"] = filterVersionSponsr }
        filterVersionDzenKaraoke?.let { if (filterVersionDzenKaraoke != "") args["filter_version_dzen_karaoke"] = filterVersionDzenKaraoke }
        filterVersionVkKaraoke?.let { if (filterVersionVkKaraoke != "") args["filter_version_vk_karaoke"] = filterVersionVkKaraoke }
        filterVersionTelegramKaraoke?.let {
            if (filterVersionTelegramKaraoke !=
                ""
            ) {
                args["filter_version_telegram_karaoke"] = filterVersionTelegramKaraoke
            }
        }
        filterVersionPlKaraoke?.let { if (filterVersionPlKaraoke != "") args["filter_version_pl_karaoke"] = filterVersionPlKaraoke }
        filterVersionMaxKaraoke?.let { if (filterVersionMaxKaraoke != "") args["filter_version_max_karaoke"] = filterVersionMaxKaraoke }
        filterRate?.let { if (filterRate != "") args["filter_rate"] = filterRate }
        filterStatusProcessLyrics?.let {
            if (filterStatusProcessLyrics !=
                ""
            ) {
                args["filter_status_process_lyrics"] = filterStatusProcessLyrics
            }
        }
        filterStatusProcessKaraoke?.let {
            if (filterStatusProcessKaraoke !=
                ""
            ) {
                args["filter_status_process_karaoke"] = filterStatusProcessKaraoke
            }
        }
        filterStatusProcessDemo?.let { if (filterStatusProcessDemo != "") args["filter_status_process_demo"] = filterStatusProcessDemo }
        filterIsSync?.let { if (filterIsSync != "") args["is_sync"] = filterIsSync }
        filterRootId?.let { if (filterRootId != "") args["filter_root_id"] = filterRootId }
        filterAudioParentId?.let { if (filterAudioParentId != "") args["filter_audio_parent_id"] = filterAudioParentId }
        filterSongType?.let { if (filterSongType != "") args["song_type"] = filterSongType }

        SongsHistory().add(args)

        var songList =
            Song.loadListFromDb(
                args,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
                withoutMarkersAndText = true,
            )
        if (!filterAssignmentStatus.isNullOrBlank()) {
            val remoteAssignmentDb = if (target == "remote") Connection.remote() else null
            try {
                val assignmentDb = remoteAssignmentDb ?: WORKING_DATABASE
                val statuses =
                    SongAssignment.composeStatusesForSongIds(
                        songList.map { it.id },
                        assignmentDb,
                        storageService,
                        storageApiClient,
                    )
                songList =
                    if (filterAssignmentStatus == "unassigned") {
                        songList.filter { statuses[it.id] == null }
                    } else {
                        songList.filter { statuses[it.id]?.second?.dbValue == filterAssignmentStatus }
                    }
            } finally {
                try {
                    remoteAssignmentDb?.getConnection()?.close()
                } catch (_: Exception) {
                }
            }
        }
        // BR-104: имена альбомов — пакетно (один SELECT), а не по одному на песню.
        val lst =
            Song
                .toDTOsWithAlbumNames(
                    songs = songList,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                ).map { it.toDtoDigest() }
        var totalMs = 0L
        for (i in lst.indices) {
            if (i > 0) lst[i].idPrevious = lst[i - 1].id
            if (i < lst.size - 1) lst[i].idNext = lst[i + 1].id
            totalMs += lst[i].ms
        }

        return mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "songsDigests" to lst,
            "authors" to Song.loadListAuthors(database = WORKING_DATABASE),
            "albums" to Song.loadListAlbums(WORKING_DATABASE),
            "totalDuration" to convertMillisecondsToDtoTimecode(totalMs),
        )
    }

    // Получение списка песен
    @PostMapping("/songs")
    @ResponseBody
    fun apisSongs(
        @RequestParam(required = false) filterId: String?,
        @RequestParam(required = false) filterSongname: String?,
        @RequestParam(required = false) filterAuthor: String?,
        @RequestParam(required = false) filterYear: String?,
        @RequestParam(required = false) filterAlbum: String?,
        @RequestParam(required = false) filterTrack: String?,
        @RequestParam(required = false) filterTags: String?,
        @RequestParam(required = false) filterDate: String?,
        @RequestParam(required = false) filterTime: String?,
        @RequestParam(required = false) filterStatus: String?,
        @RequestParam(required = false) flagBoosty: String?,
        @RequestParam(required = false) flagSponsr: String?,
        @RequestParam(required = false) flagVk: String?,
        @RequestParam(required = false) flagDzenLyrics: String?,
        @RequestParam(required = false) flagDzenKaraoke: String?,
        @RequestParam(required = false) flagDzenChords: String?,
        @RequestParam(required = false) flagDzenMelody: String?,
        @RequestParam(required = false) flagVkLyrics: String?,
        @RequestParam(required = false) flagVkKaraoke: String?,
        @RequestParam(required = false) flagVkChords: String?,
        @RequestParam(required = false) flagVkMelody: String?,
        @RequestParam(required = false) flagTelegramLyrics: String?,
        @RequestParam(required = false) flagTelegramKaraoke: String?,
        @RequestParam(required = false) flagTelegramChords: String?,
        @RequestParam(required = false) flagTelegramMelody: String?,
        @RequestParam(required = false) flagPlLyrics: String?,
        @RequestParam(required = false) flagPlKaraoke: String?,
        @RequestParam(required = false) flagPlChords: String?,
        @RequestParam(required = false) flagPlMelody: String?,
        @RequestParam(required = false) flagMaxLyrics: String?,
        @RequestParam(required = false) flagMaxKaraoke: String?,
        @RequestParam(required = false) flagMaxChords: String?,
        @RequestParam(required = false) flagMaxMelody: String?,
        @RequestParam(required = false) flagFree: String?,
        @RequestParam(required = false) filterResultVersion: String?,
        @RequestParam(required = false) filterVersionBoosty: String?,
        @RequestParam(required = false) filterVersionBoostyFiles: String?,
        @RequestParam(required = false) filterVersionSponsr: String?,
        @RequestParam(required = false) filterVersionDzenKaraoke: String?,
        @RequestParam(required = false) filterVersionVkKaraoke: String?,
        @RequestParam(required = false) filterVersionTelegramKaraoke: String?,
        @RequestParam(required = false) filterVersionPlKaraoke: String?,
        @RequestParam(required = false) filterVersionMaxKaraoke: String?,
        @RequestParam(required = false) filterRate: String?,
        @RequestParam(required = false) filterStatusProcessLyrics: String?,
        @RequestParam(required = false) filterStatusProcessKaraoke: String?,
        @RequestParam(required = false) filterStatusProcessDemo: String?,
        @RequestParam(required = false) filterRootId: String?,
        @RequestParam(required = false) filterAudioParentId: String?,
        @RequestParam(required = false) pageSize: Int = 30,
    ): Map<String, Any> {
        val args: MutableMap<String, String> = mutableMapOf()
        filterId?.let { if (filterId != "") args["id"] = filterId }
        filterSongname?.let { if (filterSongname != "") args["song_name"] = filterSongname }
        filterAuthor?.let { if (filterAuthor != "") args["song_author"] = filterAuthor }
        filterAlbum?.let { if (filterAlbum != "") args["song_album"] = filterAlbum }
        filterDate?.let { if (filterDate != "") args["publish_date"] = filterDate }
        filterTime?.let { if (filterTime != "") args["publish_time"] = filterTime }
        filterYear?.let { if (filterYear != "") args["song_year"] = filterYear }
        filterTrack?.let { if (filterTrack != "") args["song_track"] = filterTrack }
        filterTags?.let { if (filterTags != "") args["tags"] = filterTags }
        filterStatus?.let { if (filterStatus != "") args["id_status"] = filterStatus }
        flagBoosty?.let { if (flagBoosty != "") args["flag_boosty"] = flagBoosty }
        flagSponsr?.let { if (flagSponsr != "") args["flag_sponsr"] = flagSponsr }
        flagVk?.let { if (flagVk != "") args["flag_vk"] = flagVk }
        flagDzenLyrics?.let { if (flagDzenLyrics != "") args["flag_dzen_lyrics"] = flagDzenLyrics }
        flagDzenKaraoke?.let { if (flagDzenKaraoke != "") args["flag_dzen_karaoke"] = flagDzenKaraoke }
        flagDzenChords?.let { if (flagDzenChords != "") args["flag_dzen_chords"] = flagDzenChords }
        flagDzenMelody?.let { if (flagDzenMelody != "") args["flag_dzen_melody"] = flagDzenMelody }
        flagVkLyrics?.let { if (flagVkLyrics != "") args["flag_vk_lyrics"] = flagVkLyrics }
        flagVkKaraoke?.let { if (flagVkKaraoke != "") args["flag_vk_karaoke"] = flagVkKaraoke }
        flagVkChords?.let { if (flagVkChords != "") args["flag_vk_chords"] = flagVkChords }
        flagVkMelody?.let { if (flagVkMelody != "") args["flag_vk_melody"] = flagVkMelody }
        flagTelegramLyrics?.let { if (flagTelegramLyrics != "") args["flag_telegram_lyrics"] = flagTelegramLyrics }
        flagTelegramKaraoke?.let { if (flagTelegramKaraoke != "") args["flag_telegram_karaoke"] = flagTelegramKaraoke }
        flagTelegramChords?.let { if (flagTelegramChords != "") args["flag_telegram_chords"] = flagTelegramChords }
        flagTelegramMelody?.let { if (flagTelegramMelody != "") args["flag_telegram_melody"] = flagTelegramMelody }
        flagPlLyrics?.let { if (flagPlLyrics != "") args["flag_pl_lyrics"] = flagPlLyrics }
        flagPlKaraoke?.let { if (flagPlKaraoke != "") args["flag_pl_karaoke"] = flagPlKaraoke }
        flagPlChords?.let { if (flagPlChords != "") args["flag_pl_chords"] = flagPlChords }
        flagPlMelody?.let { if (flagPlMelody != "") args["flag_pl_melody"] = flagPlMelody }
        flagMaxLyrics?.let { if (flagMaxLyrics != "") args["flag_max_lyrics"] = flagMaxLyrics }
        flagMaxKaraoke?.let { if (flagMaxKaraoke != "") args["flag_max_karaoke"] = flagMaxKaraoke }
        flagMaxChords?.let { if (flagMaxChords != "") args["flag_max_chords"] = flagMaxChords }
        flagMaxMelody?.let { if (flagMaxMelody != "") args["flag_max_melody"] = flagMaxMelody }
        flagFree?.let { if (flagFree != "") args["flag_free"] = flagFree }
        filterResultVersion?.let { if (filterResultVersion != "") args["filter_result_version"] = filterResultVersion }
        filterVersionBoosty?.let { if (filterVersionBoosty != "") args["filter_version_boosty"] = filterVersionBoosty }
        filterVersionBoostyFiles?.let { if (filterVersionBoostyFiles != "") args["filter_version_boosty_files"] = filterVersionBoostyFiles }
        filterVersionSponsr?.let { if (filterVersionSponsr != "") args["filter_version_sponsr"] = filterVersionSponsr }
        filterVersionDzenKaraoke?.let { if (filterVersionDzenKaraoke != "") args["filter_version_dzen_karaoke"] = filterVersionDzenKaraoke }
        filterVersionVkKaraoke?.let { if (filterVersionVkKaraoke != "") args["filter_version_vk_karaoke"] = filterVersionVkKaraoke }
        filterVersionTelegramKaraoke?.let {
            if (filterVersionTelegramKaraoke !=
                ""
            ) {
                args["filter_version_telegram_karaoke"] = filterVersionTelegramKaraoke
            }
        }
        filterVersionPlKaraoke?.let { if (filterVersionPlKaraoke != "") args["filter_version_pl_karaoke"] = filterVersionPlKaraoke }
        filterVersionMaxKaraoke?.let { if (filterVersionMaxKaraoke != "") args["filter_version_max_karaoke"] = filterVersionMaxKaraoke }
        filterRate?.let { if (filterRate != "") args["filter_rate"] = filterRate }
        filterStatusProcessLyrics?.let {
            if (filterStatusProcessLyrics !=
                ""
            ) {
                args["filter_status_process_lyrics"] = filterStatusProcessLyrics
            }
        }
        filterStatusProcessKaraoke?.let {
            if (filterStatusProcessKaraoke !=
                ""
            ) {
                args["filter_status_process_karaoke"] = filterStatusProcessKaraoke
            }
        }
        filterStatusProcessDemo?.let { if (filterStatusProcessDemo != "") args["filter_status_process_demo"] = filterStatusProcessDemo }
        filterRootId?.let { if (filterRootId != "") args["filter_root_id"] = filterRootId }
        filterAudioParentId?.let { if (filterAudioParentId != "") args["filter_audio_parent_id"] = filterAudioParentId }

        SongsHistory().add(args)

        val lst =
            Song
                .toDTOsWithAlbumNames(
                    songs =
                        Song.loadListFromDb(
                            args,
                            database = WORKING_DATABASE,
                            storageService = storageService,
                            storageApiClient = storageApiClient,
                            withoutMarkersAndText = true,
                        ),
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
        for (i in lst.indices) {
            if (i > 0) lst[i].idPrevious = lst[i - 1].id
            if (i < lst.size - 1) lst[i].idNext = lst[i + 1].id
        }

        return mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "pages" to lst.chunked(pageSize),
            "authors" to Song.loadListAuthors(database = WORKING_DATABASE),
            "albums" to Song.loadListAlbums(WORKING_DATABASE),
        )
    }

    // Получение списка процессов
    @PostMapping("/processes")
    @ResponseBody
    fun apisProcesses(
        @RequestParam(required = false) filterId: String?,
        @RequestParam(required = false) filterThreadId: String?,
        @RequestParam(required = false) filterName: String?,
        @RequestParam(required = false) filterStatus: String?,
        @RequestParam(required = false) filterOrder: String?,
        @RequestParam(required = false) filterPriority: String?,
        @RequestParam(required = false) filterDescription: String?,
        @RequestParam(required = false) filterSongId: String?,
        @RequestParam(required = false) filterType: String?,
        @RequestParam(required = false) filterLimit: String?,
        @RequestParam(required = false) pageSize: Int = 30,
    ): Map<String, Any> {
        val args: MutableMap<String, String> = mutableMapOf()
        filterId?.let { if (filterId != "") args["id"] = filterId }
        filterThreadId?.let { if (filterThreadId != "") args["thread_id"] = filterThreadId }
        filterName?.let { if (filterName != "") args["process_name"] = filterName }
        filterStatus?.let { if (filterStatus != "") args["process_status"] = filterStatus }
        filterOrder?.let { if (filterOrder != "") args["process_order"] = filterOrder }
        filterPriority?.let { if (filterPriority != "") args["process_priority"] = filterPriority }
        filterDescription?.let { if (filterDescription != "") args["process_description"] = filterDescription }
        filterSongId?.let { if (filterSongId != "") args["song_id"] = filterSongId }
        filterType?.let { if (filterType != "") args["process_type"] = filterType }
        filterLimit?.let { if (filterLimit != "") args["filter_limit"] = filterLimit }

        return mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "pages" to KaraokeProcess.loadList(args, WORKING_DATABASE).map { it.toDTO() }.chunked(pageSize),
            "statuses" to KaraokeProcessStatuses.entries.toTypedArray(),
            "types" to KaraokeProcessTypes.entries.toTypedArray(),
        )
    }

    // Видео проигрыватель: Lyrics
    @PostMapping("/song/playlyrics")
    @ResponseBody
    fun doPlayLyrics(
        @RequestParam id: Long,
    ): Boolean {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
            song.playLyrics()
        }
        return true
    }

    // Видео проигрыватель: Karaoke
    @PostMapping("/song/playkaraoke")
    @ResponseBody
    fun doPlayKaraoke(
        @RequestParam id: Long,
    ): Boolean {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
            song.playKaraoke()
        }
        return true
    }

    // Видео проигрыватель: Render MP4 (из онлайн-плеера)
    @PostMapping("/song/playrendermp4")
    @ResponseBody
    fun doPlayRenderMp4(
        @RequestParam id: Long,
        @RequestParam(required = false) version: String?,
    ): Boolean {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
            val renderVersion =
                try {
                    com.svoemesto.karaokeapp.services.RenderVersion
                        .valueOf(version ?: "KARAOKE")
                } catch (_: Exception) {
                    com.svoemesto.karaokeapp.services.RenderVersion.KARAOKE
                }
            song.playRenderMp4ForVersion(renderVersion)
        }
        return true
    }

    // Видео проигрыватель: Chords
    @PostMapping("/song/playchords")
    @ResponseBody
    fun doPlayChords(
        @RequestParam id: Long,
    ): Boolean {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
            song.playChords()
        }
        return true
    }

    // Видео проигрыватель: Tabs
    @PostMapping("/song/playtabs")
    @ResponseBody
    fun doPlayTabs(
        @RequestParam id: Long,
    ): Boolean {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
            song.playTabs()
        }
        return true
    }

    // Получение песни
    @PostMapping("/song")
    @ResponseBody
    fun apisSong(
        @RequestParam id: String,
    ): Any? {
        val settCurrId = id.toLong()
        val currSett =
            Song
                .loadFromDbById(
                    id.toLong(),
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )?.toDTO()
        if (currSett != null) {
            val lst =
                Song.loadListFromDb(
                    args = mapOf("song_author" to currSett.author),
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    withoutMarkersAndText = true,
                )
            for (i in lst.indices) {
                if (lst[i].id == settCurrId) {
                    if (i > 0) currSett.idPrevious = lst[i - 1].id
                    if (i < lst.size - 1) currSett.idNext = lst[i + 1].id
                    break
                }
            }
            currSett.dateTimePublish?.let {
                val leftTime = "%02d".format(currSett.time.split(":")[0].toLong() - 1) + ":00"
                val rightTime = "%02d".format(currSett.time.split(":")[0].toLong() + 1) + ":00"
                val leftSett =
                    Song.loadListFromDb(
                        args = mapOf("publish_date" to currSett.date, "publish_time" to leftTime),
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                        withoutMarkersAndText = true,
                    )
                val rightSett =
                    Song.loadListFromDb(
                        args = mapOf("publish_date" to currSett.date, "publish_time" to rightTime),
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                        withoutMarkersAndText = true,
                    )
                if (leftSett.isNotEmpty()) currSett.idLeft = leftSett[0].id
                if (rightSett.isNotEmpty()) currSett.idRight = rightSett[0].id
            }

            return currSett
        }

        return Song
            .loadFromDbById(
                id.toLong(),
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.toDTO()
    }

    /**
     * Результат [songs2Update] — помимо старого `albumLinkValid` (см. FR-008 specs/011-album-song-rename)
     * несёт [fileNameRenameError], если переименование файла (специфично для параметра `fileName`,
     * specs/124-filename-sanitization-rename) было отклонено (коллизия/пустое имя после санитайзинга/
     * активная фоновая обработка песни). Остальные поля из запроса при этом всё равно применяются и
     * сохраняются как обычно — отклоняется только сама смена имени файла.
     *
     * @see archive/docs/features/premium-stems.md
     */
    data class SongUpdateResultDto(
        val albumLinkValid: Boolean,
        val fileNameRenameError: String? = null,
    )

    // Сообщает karaoke-web, что free-статус хотя бы одной песни мог измениться — счётчик "В открытом
    // доступе"/"По подписке" (StatBySong, specs/143-song-free-access-window) кешируется на час,
    // без этого сигнала админ увидел бы обновление только в начале следующего часа. НЕ пересчитывает
    // ничего сама — только взводит dirty-флаг (InternalStatsController.markDirty), сам пересчёт —
    // на стороне karaoke-web в течение минуты (StatsCacheScheduler.refreshIfDirty). Best-effort по
    // образцу ackStemJobRawFileConsumed (StemJobProcessing.kt): если karaoke-web недоступен —
    // счётчик просто обновится по обычному часовому крону, как раньше.

    /**
     * Тело фонового потока с гарантированным репортом сбоя (BR-061, аудит #336, пакет PKG-S3-22).
     *
     * Раньше тела некоторых `startOneShotThread`-потоков не были обёрнуты вовсе (или ловили
     * только `Exception`): `Throwable`/`Error` (OOM, `NoClassDefFoundError`) убивал поток молча —
     * кнопка отрабатывала, SSE-тост не приходил, оператор не знал, что операция не выполнена.
     */
    private fun runBackgroundReported(
        head: String,
        block: () -> Unit,
    ) {
        try {
            block()
        } catch (t: Throwable) {
            AppLog.error(
                category = CATEGORY,
                code = "API-BG-001",
                event = "api.background.interrupted",
                fields = mapOf("operation" to head),
                error = t,
            )
            try {
                SNS.send(
                    SseNotification.error(
                        Message(
                            type = "error",
                            head = head,
                            body = "Прервано ошибкой: ${t::class.simpleName}: ${t.message}",
                        ),
                    ),
                )
            } catch (_: Throwable) {
                // репорт — best-effort: падать во вторичном канале бессмысленно
            }
        }
    }

    /**
     * Разбор даты периода `dd.MM.yy` с явной ошибкой клиента (BR-065, пакет PKG-S3-22):
     * невалидная дата — 400 с пояснением, а не `DateTimeParseException` → 500.
     */
    private fun parsePeriodDateOr400(
        value: String,
        formatter: DateTimeFormatter,
    ): LocalDate =
        parsePeriodDate(value, formatter)
            ?: throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Некорректная дата '$value': ожидается формат dd.MM.yy",
            )

    private fun notifyStatsDirty() {
        val baseUrl = Karaoke.stemJobsWebInternalUrl.trim().trimEnd('/')
        if (baseUrl.isBlank()) return
        try {
            val connection = URL("$baseUrl/api/internal/stats/mark-dirty").openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.setRequestProperty("X-Internal-Secret", Karaoke.stemJobsInternalSecret)
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.doOutput = false
            val responseCode = connection.responseCode // инициирует запрос
            // BR-058 (аудит #336, пакет PKG-S3-22): раньше код ответа не проверялся, а любое
            // исключение глушилось `println` — 500/401 от karaoke-web были неотличимы от
            // успеха, счётчик «В открытом доступе» оставался устаревшим до часового крона.
            // Теперь не-2xx виден в логе с кодом и хостом (штатный крон-фолбэк сохраняется).
            if (responseCode !in 200..299) {
                log.warn("notifyStatsDirty: {} ответил {} — инвалидация статистики не применена", baseUrl, responseCode)
            }
            connection.disconnect()
        } catch (e: Exception) {
            log.warn("notifyStatsDirty: не удалось инвалидировать статистику на {}: {}", baseUrl, e.toString())
        }
    }

    // Синхронизация не сообщает, какие именно поля изменились у затронутых записей (Principle II —
    // recordhash-диф, не field-диф) — точное обнаружение "именно free изменился" при синхронизации
    // потребовало бы отдельного построчного сравнения. Упрощение (по решению пользователя): любой
    // push (LOCAL→SERVER — только это направление доставляет изменение туда, где его видит
    // karaoke-web) с непустым списком created/updated по таблице "songs" считается потенциально
    // затрагивающим free-статус — лишний пересчёт раз в синхронизацию дешевле точного диффа.
    private fun notifyStatsDirtyIfSongsPushed(
        targetKey: String,
        direction: SyncDirection,
        affectedCount: Int,
    ) {
        if (targetKey == "songs" && direction == SyncDirection.LOCAL_TO_SERVER && affectedCount > 0) {
            notifyStatsDirty()
        }
    }

    // Обновление песни
    //
    // specs/302-fix-censored-name-loss: рефактор через SongUpdateMapper (FR-011).
    // Сигнатура принимает ВСЕ параметры через единый `Map<String, String>` — это
    // устраняет корневую причину бага #52 (Spring Web молча отбрасывал неизвестные
    // query-параметры, поэтому добавление `songNameCensored` в SongEdit.vue не
    // доходило до бэкенда). Все спец-случаи (fileName, albumId, songType)
    // и baseline-логика инкапсулированы в SongUpdateMapper.apply.
    @PostMapping("/song/update")
    @ResponseBody
    fun songs2Update(
        @RequestParam all: Map<String, String>,
    ): SongUpdateResultDto {
        // id обязателен (без него не знаем какую песню обновлять).
        val songId: Long =
            all["id"]?.toLongOrNull()
                ?: throw org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "Missing required param 'id'"
                )
        val song =
            Song.loadFromDbById(
                songId,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        if (song == null) {
            throw org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.NOT_FOUND,
                "Song $songId not found"
            )
        }

        // Делегируем применение параметров мапперу (Phase A-E внутри).
        val applyResult =
            SongUpdateMapper.apply(
                song = song,
                params = all,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )

        song.saveToDb()
        // specs/544-song-artifact-cleanup (FR-006): sidecar-файл состояния не пишется.

        // specs/143-song-free-access-window + specs/286-author-song-counts-cache +
        // specs/369-free-after-onair-flag: уведомляем karaoke-web только если
        // free/freeAfterOnAir/idStatus реально изменились (влияют на
        // «В открытом доступе» / авто-новости на главной странице).
        if (applyResult.freeChanged || applyResult.freeAfterOnAirChanged || applyResult.idStatusChanged) {
            notifyStatsDirty()
        }

        return SongUpdateResultDto(
            albumLinkValid = applyResult.albumLinkValid,
            fileNameRenameError = applyResult.fileNameRenameError,
        )
    }

    // Получение процесса
    @PostMapping("/process")
    @ResponseBody
    fun apisProcess(
        @RequestParam id: String,
    ): Any? = KaraokeProcess.load(id.toLong(), WORKING_DATABASE)?.toDTO()

    // Обновление процесса
    @PostMapping("/process/update")
    @ResponseBody
    fun processes2Update(
        @RequestParam(required = false) id: Int,
        @RequestParam(required = false) name: String,
        @RequestParam(required = false) status: String,
        @RequestParam(required = false) order: Int,
        @RequestParam(required = false) priority: Int,
        @RequestParam(required = false) command: String,
        @RequestParam(required = false) description: String,
        @RequestParam(required = false) type: String,
    ): Boolean {
        val processId: Long = id.toLong()
        val processes = KaraokeProcess.load(processId, WORKING_DATABASE)
        processes?.let { process ->
            name.let { process.name = it }
            status.let { process.status = it }
            order.let { process.order = it }
            priority.let { process.priority = it }
            command.let { process.command = it }
            description.let { process.description = it }
            type.let { process.type = it }
            process.save()
        }

        return true
    }

    // Получение данных для редактирования сабов
    @PostMapping("/song/voices")
    @ResponseBody
    fun getSongVoices(
        @RequestParam id: Long,
    ): Map<String, Any> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )

        song?.let {
            val result: MutableList<Map<String, Any>> = mutableListOf()
            for (voice in 0 until song.countVoices) {
                result.add(
                    mapOf(
                        "text" to song.getSourceText(voice),
                        "markers" to song.getSourceMarkers(voice),
                        "syllables" to song.getSourceSyllables(voice),
                        "voice" to voice,
                    ),
                )
            }
            return mapOf("voices" to result)
        }

        return emptyMap()
    }

    @PostMapping("/song/picturealbum")
    @ResponseBody
    fun getPictureAlbum(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
            val pic = it.pictureAlbum ?: return ""
            return "/api/picture/file?file=${java.net.URLEncoder.encode(pic.storageFileName, java.nio.charset.StandardCharsets.UTF_8)}"
        }
        return ""
    }

    @PostMapping("/song/pictureauthor")
    @ResponseBody
    fun getPictureAuthor(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
            val pic = it.pictureAuthor ?: return ""
            return "/api/picture/file?file=${java.net.URLEncoder.encode(pic.storageFileName, java.nio.charset.StandardCharsets.UTF_8)}"
        }
        return ""
    }

    // Поиск обложки альбома (Яндекс.Музыка → SearXNG-фолбэк), см. AlbumCoverFinder.kt
    @PostMapping("/song/searchalbumcover")
    @ResponseBody
    fun searchAlbumCover(
        @RequestParam id: Long,
        @RequestParam(required = false) query: String?,
        @RequestParam(required = false) skipYandex: Boolean?,
        @RequestParam(required = false) engine: String?,
    ): AlbumCoverSearchResponseDto {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return AlbumCoverSearchResponseDto(ok = false, message = "Песня не найдена", candidates = emptyList())

        val authorYmId =
            Author
                .getAuthorByName(
                    author = song.author,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )?.ymId

        val defaultQuery = albumCoverService.defaultSearchQuery(song.author, song.album)
        val resolvedEngine = resolveAlbumCoverSearchEngine(engine)

        return when (
            val outcome =
                albumCoverService.search(
                    authorYmId = authorYmId,
                    author = song.author,
                    album = song.album,
                    skipYandex = skipYandex ?: false,
                    customQuery = query,
                    engine = resolvedEngine,
                )
        ) {
            is AlbumCoverSearchOutcome.Found -> {
                val candidates =
                    outcome.candidates.map { candidate ->
                        AlbumCoverCandidateDto(
                            url =
                                "/api/song/albumcoverproxy?url=${java.net.URLEncoder.encode(
                                    candidate.sourceUrl,
                                    java.nio.charset.StandardCharsets.UTF_8,
                                )}",
                            source = candidate.source.name,
                        )
                    }
                AlbumCoverSearchResponseDto(ok = true, message = outcome.note, candidates = candidates, defaultQuery = defaultQuery)
            }
            is AlbumCoverSearchOutcome.NotFound ->
                AlbumCoverSearchResponseDto(ok = false, message = outcome.reason, candidates = emptyList(), defaultQuery = defaultQuery)
        }
    }

    // Same-origin прокси для внешних картинок-кандидатов — нужен, чтобы фронтовый кроппер мог
    // читать пиксели через <canvas> без "tainted canvas" (внешние домены не шлют CORS-заголовки).
    // Используется только из admin-контекста (karaoke-app), не выносить в karaoke-web/публичные модули.
    @GetMapping("/song/albumcoverproxy")
    fun getAlbumCoverProxy(
        @RequestParam url: String,
    ): ResponseEntity<ByteArray> {
        // BR-049 (аудит #336, пакет PKG-S2-10): прокси — это SSRF-примитив, если ходить
        // по произвольному url. Разрешены только http(s), порты 80/443 и ПУБЛИЧНЫЕ
        // адреса; loopback/приватные/link-local диапазоны отклоняются ДО сетевого вызова.
        AlbumCoverUrlPolicy.rejectionReason(url)?.let { reason ->
            println("[albumcoverproxy] отклонён url: $reason")
            return ResponseEntity.badRequest().build()
        }
        val bytes = downloadImageBytes(url) ?: return ResponseEntity.notFound().build()
        if (!AlbumCoverUrlPolicy.looksLikeImage(bytes)) {
            println("[albumcoverproxy] ответ не является изображением (сигнатура не распознана)")
            return ResponseEntity.status(org.springframework.http.HttpStatus.UNSUPPORTED_MEDIA_TYPE).build()
        }
        val contentType =
            when {
                bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> MediaType.IMAGE_JPEG
                bytes.size >= 4 && bytes.copyOfRange(0, 4).contentEquals("GIF8".toByteArray()) -> MediaType.IMAGE_GIF
                else -> MediaType.IMAGE_PNG
            }
        return ResponseEntity.ok().contentType(contentType).body(bytes)
    }

    // Сохранение выбранной/скадрированной картинки альбома как LogoAlbum.png в папке альбома +
    // инвалидация кэша Pictures/MinIO. Фронт присылает уже скадрированный к 1:1 и смасштабированный
    // до 400x400 PNG (см. AlbumCoverModal.vue); бэкенд defensively досаживает размер на всякий случай.
    @PostMapping("/song/savealbumcover")
    @ResponseBody
    fun saveAlbumCover(
        @RequestParam id: Long,
        @RequestParam imageBase64: String,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return ""

        val decodedBytes =
            try {
                Base64.getDecoder().decode(imageBase64)
            } catch (e: Exception) {
                println("saveAlbumCover: не удалось декодировать base64: ${e.message}")
                return ""
            }

        val finalImage = cropCenterSquareAndResize(decodedBytes, targetSize = 400) ?: return ""

        val targetPath = "${song.rootFolder}/LogoAlbum.png"
        try {
            val file = File(targetPath)
            ImageIO.write(finalImage, "png", file)
            runCommand(listOf("chmod", "666", targetPath))
        } catch (e: Exception) {
            println("saveAlbumCover: не удалось сохранить файл '$targetPath': ${e.message}")
            return ""
        }

        val iosFull = ByteArrayOutputStream()
        ImageIO.write(finalImage, "png", iosFull)
        val finalBase64 = Base64.getEncoder().encodeToString(iosFull.toByteArray())

        // Инвалидация кэша: если запись Pictures с таким именем уже существует — обновляем её
        // (а не создаём новую, чтобы не плодить дубли, см. docs/architecture-notes-archive.md).
        // Если записи ещё нет — song.ensurePictureAlbum() создаст её из только что записанного файла.
        // BR-074 (аудит #336, пакет PKG-S3-22): геттер song.pictureAlbum больше не создаёт запись
        // (чистое чтение) — создание перенесено в явный write-путь.
        val existingPicture =
            Pictures.getPictureByName(
                name = song.pictureNameAlbum,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val picture =
            if (existingPicture != null) {
                existingPicture.full = finalBase64
                existingPicture.save()
                existingPicture
            } else {
                song.ensurePictureAlbum()
            }

        return picture?.let {
            "/api/picture/file?file=${java.net.URLEncoder.encode(it.storageFileName, java.nio.charset.StandardCharsets.UTF_8)}"
        } ?: ""
    }

    // Получаем дату начала для публикаций — узкий контракт из пяти токенов
    // (STATE_DONE / STATE_TODAY / STATE_ON_AIR / STATE_EXCLUSIVE / STATE_IN_WORK) см.
    // specs/155-song-state-colors/contracts/publications-date-filter.md. Старые STATE_WO_* /
    // STATUS_* токены больше не обслуживаются.
    @PostMapping("/publications/date")
    @ResponseBody
    fun getPublicationsDateFrom(
        @RequestParam param: String,
    ): String {
        val target = paramToSongState(param) ?: return ""
        val currentCalendar = Calendar.getInstance()
        val currentDateTime = currentCalendar.time

        val formatter = SimpleDateFormat("dd/MM/yyyy")
        val currentDate = formatter.parse(formatter.format(currentDateTime))

        // BR-057 (аудит #336, пакет PKG-S3-22): раньше ради одной даты грузилась ВСЯ таблица
        // песен с маппингом ~100 полей на строку (`Song.loadListFromDb(emptyMap())`), а затем
        // искался `firstOrNull { it.state == target }`. Теперь — лёгкая проекция из 4 колонок
        // (`Song.loadPublicationDateCandidates`) с тем же `SongStateResolver`, что и `Song.state`.
        val nowMoscow = Calendar.getInstance(TimeZone.getTimeZone("Europe/Moscow")).time
        val candidates =
            Song.loadPublicationDateCandidates(
                database = WORKING_DATABASE,
                inWork = target == SongState.IN_WORK,
            )
        candidates
            .firstOrNull { it.stateAt(nowMoscow) == target }
            ?.let { return it.date }
        // Для состояний без жёсткой привязки к дате (EXCLUSIVE, IN_WORK) актуальная дата может
        // не существовать — возвращаем пустую строку, чтобы UI обработал «нет даты» без арифметики.
        return when (target) {
            SongState.EXCLUSIVE, SongState.IN_WORK -> ""
            else -> {
                candidates
                    .firstOrNull {
                        val dt = it.dateTimePublish
                        dt != null && formatter.parse(formatter.format(dt)) == currentDate
                    }?.date ?: ""
            }
        }
    }

    companion object {
        /** Категория логов (KARAOKE-387). */
        const val CATEGORY = "com.svoemesto.karaokeapp.controllers.ApiController"

        /**
         * Размер пачки для батч-загрузки песен через `WHERE id IN (...)` — тот же порядок величины,
         * что `SongSyncTarget.rowChunkSize` (25). Строки `tbl_songs` тяжёлые (source_text,
         * result_text, source_markers), поэтому больший чанк рискует упереться в heap/socketTimeout.
         *
         * @see specs/244-songs-createkaraokeall-batch/spec.md FR-002
         */
        private const val SELECT_CHUNK_SIZE = 25

        /**
         * Порог `idStatus`, начиная с которого песня НЕ ставится в очередь «Точные маркеры»
         * (`FORCED_ALIGN_MARKERS`): маркеры уже расставлены, фоновая разметка затёрла бы
         * подтверждённую (см. `alignment-ml/README.md`, specs/022-song-status-lifecycle).
         *
         * BR-059 (аудит #336, пакет PKG-S3-22): условие и текст сообщения оператору обязаны
         * браться из одной константы — раньше в тексте стояло «>= 3», а код проверял `< 4`.
         */
        internal const val FORCED_ALIGN_MAX_ID_STATUS = 4

        /**
         * Максимальная длина периода для `/api/songs/smartcopyperodbyday`, дней (BR-065).
         * Один день периода — это отдельный `SELECT` + до пяти `createProcess`, поэтому
         * «случайный» диапазон в годы превращался в десятки тысяч запросов в одном HTTP-вызове.
         */
        internal const val SMART_COPY_MAX_PERIOD_DAYS = 31

        /** Таймаут ffmpeg-конвертации стема в MP3 по умолчанию, секунды (BR-067). */
        internal const val DEFAULT_MP3_CONVERT_TIMEOUT_SECONDS = 120L

        /**
         * Безопасное чтение строкового значения из `Song.sheetsageInfo` (BR-051, пакет PKG-S3-22).
         *
         * BR-079 (аудит #336): `Song.sheetsageInfo` теперь возвращает типизированный
         * [com.svoemesto.karaokeapp.model.SheetsageInfo], а не `Map<String, Any>`, где ключ мог
         * отсутствовать — `null as String` давал `NullPointerException` → HTTP 500, хотя
         * контракт API и UI (`if (bpm !== '')`) ждут пустую строку.
         */
        internal fun sheetsageString(
            info: com.svoemesto.karaokeapp.model.SheetsageInfo?,
            key: String,
        ): String =
            when (key) {
                "tempo" -> info?.tempo ?: ""
                "key" -> info?.key ?: ""
                else -> ""
            }

        /** Список строк из `Song.sheetsageInfo`; отсутствие — пустой список (BR-051/BR-079). */
        internal fun sheetsageStringList(
            info: com.svoemesto.karaokeapp.model.SheetsageInfo?,
            key: String,
        ): List<String> = if (key == "chords") info?.chords ?: emptyList() else emptyList()

        /** Список `Double` из `Song.sheetsageInfo`; отсутствие — пустой список (BR-051/BR-079). */
        internal fun sheetsageDoubleList(
            info: com.svoemesto.karaokeapp.model.SheetsageInfo?,
            key: String,
        ): List<Double> = if (key == "beattimes") info?.beattimes ?: emptyList() else emptyList()

        /**
         * Текст SSE-сообщения для «Точных маркеров» (BR-059, пакет PKG-S3-22).
         *
         * Порог берётся из [FORCED_ALIGN_MAX_ID_STATUS] — той же константы, что и условие
         * `song.idStatus < FORCED_ALIGN_MAX_ID_STATUS`, поэтому текст не может разойтись с кодом
         * (раньше в сообщении стояло «>= 3», а пропускались песни со статусом 4+).
         */
        internal fun forcedAlignSummary(
            queued: Int,
            skipped: Int,
        ): String =
            if (queued > 0) {
                "Поставлено в очередь: $queued. Пропущено (статус >= $FORCED_ALIGN_MAX_ID_STATUS): $skipped"
            } else {
                "Ни одна песня не подошла (статус >= $FORCED_ALIGN_MAX_ID_STATUS у всех выбранных)"
            }

        /**
         * Разбор даты периода `dd.MM.yy`; `null` — некорректный формат (BR-065, пакет PKG-S3-22).
         * Контроллер превращает `null` в 400 с пояснением (раньше `LocalDate.parse` давал 500).
         */
        internal fun parsePeriodDate(
            value: String,
            formatter: DateTimeFormatter,
        ): LocalDate? =
            try {
                LocalDate.parse(value, formatter)
            } catch (_: Exception) {
                null
            }

        /**
         * Маппинг токенов endpoint `/api/publications/date` → целевой [SongState]. Чистая
         * функция (без БД), чтобы unit-тест [com.svoemesto.karaokeapp.controllers.PublicationsDateFilterTest]
         * мог проверять контракт без поднятия Spring.
         */
        @JvmStatic
        fun paramToSongState(param: String): SongState? =
            when (param) {
                "STATE_DONE" -> SongState.DONE
                "STATE_TODAY" -> SongState.TODAY
                "STATE_ON_AIR" -> SongState.ON_AIR
                "STATE_EXCLUSIVE" -> SongState.EXCLUSIVE
                "STATE_IN_WORK" -> SongState.IN_WORK
                else -> null
            }
    }

    // Сохраняем маркеры для войса
    @PostMapping("/song/savesourcemarkers")
    @ResponseBody
    fun saveSourceMarkers(
        @RequestParam id: Long,
        @RequestParam voice: Int,
        @RequestParam(required = false) sourceMarkers: String = "",
    ): Boolean {
        if (sourceMarkers.trim() == "") return false
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return false
        val markers =
            try {
                Json.decodeFromString(ListSerializer(SourceMarker.serializer()), sourceMarkers)
            } catch (e: Exception) {
                println("Ошибка при парсинге маркеров для песни $id: ${e.message}")
                return false
            }
        // specs/547: текст и маркеры одного голоса — одним сохранением (research R4).
        song.setSourceTextAndMarkers(voice = voice, text = song.getSourceText(voice), markers = markers)
        // specs/544-song-artifact-cleanup (FR-008): файлы субтитров больше не
        // создаются — разметка голосов живёт в БД (sourceMarkers) и доступна для
        // экспорта по запросу (Song.convertMarkersToSrt остаётся чистой функцией).
        return true
    }

    // Сохраняем исходный текст для войса
    @PostMapping("/song/savesourcetext")
    @ResponseBody
    fun saveSourceText(
        @RequestParam id: Long,
        @RequestParam voice: Int,
        @RequestParam(required = false) sourceText: String = "",
    ): Boolean {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return false
        // specs/547: текст и маркеры — одним сохранением, затем пересборка подписей слогов.
        song.setSourceTextAndMarkers(voice = voice, text = sourceText, markers = song.getSourceMarkers(voice))
        song.updateMarkersFromSourceText(voice)
        return true
    }

    /**
     * Сохраняет текст и маркеры одного голоса (specs/547-drop-empty-song-voices, US1).
     *
     * Текст и маркеры пишутся **одним** сохранением: иначе после удаления пустого голоса второй
     * вызов вернул бы его обратно (research R4). Ответ несёт новый индекс сохранённого голоса,
     * потому что нормализация могла удалить голоса и сдвинуть нумерацию (FR-010).
     *
     * @return `{ok: true, voice: <индекс после сохранения>, countVoices: <N>}`;
     *         `voice = -1`, если сохранённый голос удалён как пустой;
     *         `{ok: false, error: song_not_found|bad_markers|bad_voice}` при ошибке
     *
     * @see specs/547-drop-empty-song-voices/contracts/save-voice-endpoint.md
     * @see knowledge/product/features/drop-empty-song-voices.md
     */
    @PostMapping("/song/savesourcetextmarkers")
    @ResponseBody
    fun saveSourceTextAndMarkers(
        @RequestParam id: Long,
        @RequestParam voice: Int,
        @RequestParam sourceText: String,
        @RequestParam sourceMarkers: String,
        @RequestParam indexTabsVariant: Int,
    ): Map<String, Any> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return mapOf("ok" to false, "error" to "song_not_found")

        if (voice < 0 || voice > song.countVoices) return mapOf("ok" to false, "error" to "bad_voice")

        val markers =
            try {
                Json.decodeFromString(ListSerializer(SourceMarker.serializer()), sourceMarkers)
            } catch (e: Exception) {
                // specs/547 (FR-012): битые маркеры не записываем — правки остаются в редакторе.
                println("Ошибка при парсинге маркеров для песни $id: ${e.message}")
                return mapOf("ok" to false, "error" to "bad_markers")
            }

        // Вариант строя — в то же сохранение, без отдельного saveToDb().
        song.fields[SongField.INDEX_TABS_VARIANT] = indexTabsVariant.toString()
        song.setSourceTextAndMarkers(voice = voice, text = sourceText, markers = markers)
        // specs/544-song-artifact-cleanup (FR-008): файл субтитров не создаётся.

        // mapVoice() == null означает «сохранённый голос удалён как пустой» → -1 (контракт).
        val newVoice = song.lastVoiceNormalization?.let { it.mapVoice(voice) ?: -1 } ?: voice
        return mapOf(
            "ok" to true,
            "voice" to newVoice,
            "countVoices" to song.countVoices,
        )
    }

    // Создаём караоке
    @PostMapping("/song/createkaraoke")
    @ResponseBody
    fun getSongCreateKaraoke(
        @RequestParam id: Long,
        @RequestParam(required = false) priorLyrics: String? = "0",
        @RequestParam(required = false) priorKaraoke: String? = "1",
        @RequestParam(required = false) priorChords: String? = "",
        @RequestParam(required = false) priorMelody: String? = "",
        @RequestParam(required = false) priorDemo: String? = "",
        @RequestParam(required = false) threadId: String? = "0",
    ): Boolean {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )

        var type = "danger"
        val head = "Создание караоке"
        var body = "Что-то пошло не так"
        var result = false
        song?.let {
            val createLyrics = priorLyrics != "" && priorLyrics != null
            val createKaraoke = priorKaraoke != "" && priorKaraoke != null
            val createChords = priorChords != "" && priorChords != null
            val createMelody = priorMelody != "" && priorMelody != null
            val createDemo = priorDemo != "" && priorDemo != null

            if (createLyrics) {
                KaraokeProcess.createProcess(
                    song,
                    KaraokeProcessTypes.RENDER_MP4_LYRICS,
                    true,
                    priorLyrics.toInt(),
                    threadId =
                        threadId?.toInt() ?: 0,
                    context = mapOf("version" to com.svoemesto.karaokeapp.services.RenderVersion.LYRICS.name),
                )
            }
            if (createKaraoke) {
                KaraokeProcess.createProcess(
                    song,
                    KaraokeProcessTypes.RENDER_MP4_KARAOKE,
                    true,
                    priorKaraoke.toInt(),
                    threadId =
                        threadId?.toInt() ?: 0,
                    context = mapOf("version" to com.svoemesto.karaokeapp.services.RenderVersion.KARAOKE.name),
                )
            }
            if (createChords) {
                KaraokeProcess.createProcess(
                    song,
                    KaraokeProcessTypes.RENDER_MP4_CHORDS,
                    true,
                    priorChords.toInt(),
                    threadId =
                        threadId?.toInt() ?: 0,
                    context = mapOf("version" to com.svoemesto.karaokeapp.services.RenderVersion.CHORDS.name),
                )
            }
            if (createMelody) {
                KaraokeProcess.createProcess(
                    song,
                    KaraokeProcessTypes.RENDER_MP4_TABS,
                    true,
                    priorMelody.toInt(),
                    threadId =
                        threadId?.toInt() ?: 0,
                    context = mapOf("version" to com.svoemesto.karaokeapp.services.RenderVersion.TABS.name),
                )
            }
            if (createDemo) {
                KaraokeProcess.createProcess(
                    song,
                    KaraokeProcessTypes.RENDER_MP4_DEMO,
                    true,
                    priorDemo.toInt(),
                    threadId =
                        threadId?.toInt() ?: 0,
                    context = mapOf("version" to com.svoemesto.karaokeapp.services.RenderVersion.DEMO.name),
                )
            }

            type = "info"
            body = "Создание караоке для песни «${it.songName}» прошло успешно."
            result = true
        }
        SNS.send(SseNotification.message(Message(type = type, head = head, body = body)))
        return result
    }

    /**
     * Батч-загрузка песен по списку ID пачками по [SELECT_CHUNK_SIZE] — `WHERE id IN (...)` вместо
     * N отдельных `SELECT ... WHERE id=?`. Возвращает `Map<id, Song>` для O(1) lookup по ID;
     * отсутствующие в БД ID просто не попадают в результат (вызывающий код обрабатывает null).
     *
     * @see specs/244-songs-createkaraokeall-batch/spec.md FR-001, FR-003
     */
    private fun loadSongsBatch(
        ids: List<Long>,
        database: KaraokeConnection,
        storageService: KaraokeStorageService,
        storageApiClient: StorageApiClient,
    ): Map<Long, Song> {
        if (ids.isEmpty()) return emptyMap()
        return ids
            .chunked(SELECT_CHUNK_SIZE)
            .flatMap { chunk ->
                Song
                    .loadListFromDbByIds(
                        ids = chunk,
                        database = database,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    ).values
            }.associateBy { it.id }
    }

    /**
     * Массовое создание процессов рендера караоке для списка песен (admin-only, вызывается из
     * webvue3-таблицы Songs). Песни грузятся ОДНИМ батчем ([loadSongsBatch], `ceil(N/25)` SQL
     * вместо N per-id `SELECT` — Constitution § II «пакетно WHERE id IN»), дубликаты ID
     * отсекаются `distinct()`, чтобы не плодить дублирующие INSERT в `tbl_processes`.
     * Side-effect [KaraokeProcess.createProcess] остаётся per-song (1..5 процессов на песню
     * в зависимости от `prior*`), SSE-уведомление — одно на весь вызов.
     *
     * @see specs/244-songs-createkaraokeall-batch/spec.md FR-001..FR-007
     */
    @PostMapping("/songs/createkaraokeall")
    @ResponseBody
    fun getSongsCreateKaraokeAll(
        @RequestParam songsIds: String,
        @RequestParam(required = false) priorLyrics: String? = "10",
        @RequestParam(required = false) priorKaraoke: String? = "10",
        @RequestParam(required = false) priorChords: String? = "",
        @RequestParam(required = false) priorMelody: String? = "",
        @RequestParam(required = false) priorDemo: String? = "",
        @RequestParam(required = false) threadId: String? = "0",
    ) {
        var result = false
        songsIds.let {
            val ids =
                songsIds
                    .split(";")
                    .map { it }
                    .filter { it != "" }
                    .map { it.toLong() }
                    .distinct()
            val songsById =
                loadSongsBatch(
                    ids = ids,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            var created = 0
            ids.forEach { id ->
                val song = songsById[id]
                song?.let {
                    val createLyrics = priorLyrics != "" && priorLyrics != null
                    val createKaraoke = priorKaraoke != "" && priorKaraoke != null
                    val createChords = priorChords != "" && priorChords != null
                    val createMelody = priorMelody != "" && priorMelody != null
                    val createDemo = priorDemo != "" && priorDemo != null

                    if (createLyrics) {
                        KaraokeProcess.createProcess(
                            song,
                            KaraokeProcessTypes.RENDER_MP4_LYRICS,
                            true,
                            priorLyrics.toInt(),
                            threadId =
                                threadId?.toInt() ?: 0,
                            context = mapOf("version" to com.svoemesto.karaokeapp.services.RenderVersion.LYRICS.name),
                        )
                        created++
                    }
                    if (createKaraoke) {
                        KaraokeProcess.createProcess(
                            song,
                            KaraokeProcessTypes.RENDER_MP4_KARAOKE,
                            true,
                            priorKaraoke.toInt(),
                            threadId =
                                threadId?.toInt() ?: 0,
                            context = mapOf("version" to com.svoemesto.karaokeapp.services.RenderVersion.KARAOKE.name),
                        )
                        created++
                    }
                    if (createChords) {
                        KaraokeProcess.createProcess(
                            song,
                            KaraokeProcessTypes.RENDER_MP4_CHORDS,
                            true,
                            priorChords.toInt(),
                            threadId =
                                threadId?.toInt() ?: 0,
                            context = mapOf("version" to com.svoemesto.karaokeapp.services.RenderVersion.CHORDS.name),
                        )
                        created++
                    }
                    if (createMelody) {
                        KaraokeProcess.createProcess(
                            song,
                            KaraokeProcessTypes.RENDER_MP4_TABS,
                            true,
                            priorMelody.toInt(),
                            threadId =
                                threadId?.toInt() ?: 0,
                            context = mapOf("version" to com.svoemesto.karaokeapp.services.RenderVersion.TABS.name),
                        )
                        created++
                    }
                    if (createDemo) {
                        KaraokeProcess.createProcess(
                            song,
                            KaraokeProcessTypes.RENDER_MP4_DEMO,
                            true,
                            priorDemo.toInt(),
                            threadId =
                                threadId?.toInt() ?: 0,
                            context = mapOf("version" to com.svoemesto.karaokeapp.services.RenderVersion.DEMO.name),
                        )
                        created++
                    }
                }
            }
            // BR-053: «успех» — только если реально создан хотя бы один процесс
            // (раньше хватало непустого списка id).
            result = created > 0
        }
        if (result) {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Создание караоке для всех",
                        body = "Создание караоке для всех прошло успешно",
                    ),
                ),
            )
        } else {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "warning",
                        head = "Создание караоке для всех",
                        body = "Что-то пошло не так",
                    ),
                ),
            )
        }
    }

    // DEMUCS2 для песни
    @PostMapping("/song/demucs2")
    @ResponseBody
    fun doProcessDemucs2(
        @RequestParam id: Long,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam(required = false) threadId: String? = "0",
    ) {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
//            if (it.getAudioAspectRate() != "48000") KaraokeProcess.createProcess(song, KaraokeProcessTypes.RECODE_48000, true, prior)
            KaraokeProcess.createProcess(song, KaraokeProcessTypes.DEMUCS2, true, prior, threadId = threadId?.toInt() ?: 0)
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Создание DEMUCS2",
                        body = "Создание DEMUCS2 прошло успешно",
                    ),
                ),
            )
            return
        }
        SNS.send(
            SseNotification.message(
                Message(
                    type = "warning",
                    head = "Создание DEMUCS2",
                    body = "Что-то пошло не так",
                ),
            ),
        )
    }

    // DEMUCS2 для всех
    @PostMapping("/songs/createdemucs2all")
    @ResponseBody
    fun getSongsCreateDemucs2All(
        @RequestParam songsIds: String,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam(required = false) threadId: String? = "0",
    ) {
        // BR-053/BR-055 (аудит #336, пакет PKG-S3-22): песни грузятся ОДНИМ батчем
        // ([loadSongsBatch], `ceil(N/25)` SQL вместо N per-id `SELECT`), дубликаты ID
        // отсекаются `distinct()`, а «успех» считается по фактически поставленным
        // процессам (`queued`), а не по факту непустого списка id: раньше для
        // несуществующих id уходило SSE «прошло успешно» при пустой очереди.
        val ids =
            songsIds
                .split(";")
                .filter { it != "" }
                .map { it.toLong() }
                .distinct()
        val songsById =
            loadSongsBatch(
                ids = ids,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        var queued = 0
        ids.forEach { id ->
            val song = songsById[id]
            song?.let {
                KaraokeProcess.createProcess(song, KaraokeProcessTypes.DEMUCS2, true, prior, threadId = threadId?.toInt() ?: 0)
                queued++
            }
        }
        val result = queued > 0
        val skipped = ids.size - queued
        if (result) {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Создание DEMUCS2",
                        body =
                            "Поставлено в очередь: $queued" +
                                if (skipped > 0) ". Пропущено (песня не найдена): $skipped" else "",
                    ),
                ),
            )
        } else {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "warning",
                        head = "Создание DEMUCS2",
                        body = "Что-то пошло не так",
                    ),
                ),
            )
        }
    }

    // Точные маркеры (forced-alignment) для песни - фоновый аналог кнопки «Точные маркеры» в
    // SubsEdit (см. Utils.executeForcedAlignMarkers), обрабатывает все голоса песни разом. Нельзя
    // ставить в очередь для песен со статусом idStatus>=4 (маркеры уже расставлены, см.
    // alignment-ml/README.md, specs/022-song-status-lifecycle) - иначе фоновый процесс молча
    // затёр бы уже подтверждённую разметку.
    @PostMapping("/song/forcedalignmarkers")
    @ResponseBody
    fun doProcessForcedAlignMarkers(
        @RequestParam id: Long,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam(required = false) threadId: String? = "0",
        @RequestParam(required = false) useFinetunedModel: Boolean?,
    ) {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        if (song != null && song.idStatus < 4) {
            val effectiveUseFinetuned = useFinetunedModel ?: KaraokeProperties.getBoolean("alignmentUseFinetunedModel")
            KaraokeProcess.createProcess(
                song,
                KaraokeProcessTypes.FORCED_ALIGN_MARKERS,
                true,
                prior,
                threadId = threadId?.toInt() ?: 0,
                context = mapOf("useFinetunedModel" to effectiveUseFinetuned.toString()),
            )
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Точные маркеры",
                        body = "Создание процесса «Точные маркеры» прошло успешно",
                    ),
                ),
            )
            return
        }
        SNS.send(
            SseNotification.message(
                Message(
                    type = "warning",
                    head = "Точные маркеры",
                    body =
                        if (song == null) {
                            "Что-то пошло не так"
                        } else {
                            "Песня уже имеет статус ${song.idStatus} (маркеры расставлены) - процесс не создан"
                        },
                ),
            ),
        )
    }

    // Точные маркеры (forced-alignment) для всех песен (из текущей выборки) - песни со статусом
    // idStatus>=4 молча пропускаются (см. комментарий у doProcessForcedAlignMarkers выше).
    @PostMapping("/songs/createforcedalignmarkersall")
    @ResponseBody
    fun getSongsCreateForcedAlignMarkersAll(
        @RequestParam songsIds: String,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam(required = false) threadId: String? = "0",
        @RequestParam(required = false) useFinetunedModel: Boolean?,
    ) {
        val effectiveUseFinetuned = useFinetunedModel ?: KaraokeProperties.getBoolean("alignmentUseFinetunedModel")
        var queued = 0
        var skipped = 0
        val ids =
            songsIds
                .split(";")
                .map { it }
                .filter { it != "" }
                .map { it.toLong() }
        // BR-055: одна батч-загрузка вместо N per-id `SELECT`.
        val songsById =
            loadSongsBatch(
                ids = ids.distinct(),
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        ids.distinct().forEach { id ->
            val song = songsById[id]
            if (song != null && song.idStatus < FORCED_ALIGN_MAX_ID_STATUS) {
                KaraokeProcess.createProcess(
                    song,
                    KaraokeProcessTypes.FORCED_ALIGN_MARKERS,
                    true,
                    prior,
                    threadId = threadId?.toInt() ?: 0,
                    context = mapOf("useFinetunedModel" to effectiveUseFinetuned.toString()),
                )
                queued++
            } else {
                skipped++
            }
        }
        if (queued > 0) {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Точные маркеры",
                        // BR-059: текст строится из ТОЙ ЖЕ константы, что и условие выше
                        // (`song.idStatus < FORCED_ALIGN_MAX_ID_STATUS`), а не из «>= 3».
                        body = forcedAlignSummary(queued, skipped),
                    ),
                ),
            )
        } else {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "warning",
                        head = "Точные маркеры",
                        body = forcedAlignSummary(queued, skipped),
                    ),
                ),
            )
        }
    }

    // DEMUCS5 для песни
    @PostMapping("/song/demucs5")
    @ResponseBody
    fun doProcessDemucs5(
        @RequestParam id: Long,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam(required = false) threadId: String? = "0",
    ) {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
//            if (it.getAudioAspectRate() != "48000") KaraokeProcess.createProcess(song, KaraokeProcessTypes.RECODE_48000, true, prior)
            KaraokeProcess.createProcess(song, KaraokeProcessTypes.DEMUCS5, true, prior, threadId = threadId?.toInt() ?: 0)
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Создание DEMUCS5",
                        body = "Создание DEMUCS5 прошло успешно",
                    ),
                ),
            )
            return
        }
        SNS.send(
            SseNotification.message(
                Message(
                    type = "warning",
                    head = "Создание DEMUCS5",
                    body = "Что-то пошло не так",
                ),
            ),
        )
    }

    // DEMUCS5 для всех
    @PostMapping("/songs/createdemucs5all")
    @ResponseBody
    fun getSongsCreateDemucs5All(
        @RequestParam songsIds: String,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam(required = false) threadId: String? = "0",
    ) {
        // BR-053/BR-055: батч-загрузка + счётчик фактически поставленных процессов
        // (см. getSongsCreateDemucs2All — тот же контракт для всех batch-endpoint'ов).
        val ids =
            songsIds
                .split(";")
                .filter { it != "" }
                .map { it.toLong() }
                .distinct()
        val songsById =
            loadSongsBatch(
                ids = ids,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        var queued = 0
        ids.forEach { id ->
            val song = songsById[id]
            song?.let {
//                    if (it.getAudioAspectRate() != "48000") KaraokeProcess.createProcess(song, KaraokeProcessTypes.RECODE_48000, true, prior)
                KaraokeProcess.createProcess(song, KaraokeProcessTypes.DEMUCS5, true, prior, threadId = threadId?.toInt() ?: 0)
                queued++
            }
        }
        val result = queued > 0
        val skipped = ids.size - queued
        if (result) {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Создание DEMUCS5",
                        body =
                            "Поставлено в очередь: $queued" +
                                if (skipped > 0) ". Пропущено (песня не найдена): $skipped" else "",
                    ),
                ),
            )
        } else {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "warning",
                        head = "Создание DEMUCS5",
                        body = "Что-то пошло не так",
                    ),
                ),
            )
        }
    }

    // SHEETSAGE для песни
    @PostMapping("/song/sheetsage")
    @ResponseBody
    fun doProcessSheetsage(
        @RequestParam id: Long,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam(required = false) threadId: String? = "0",
    ) {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
            if (File(it.pathToFileSheetsageMIDI).exists()) return
            KaraokeProcess.createProcess(song, KaraokeProcessTypes.SHEETSAGE, true, prior, threadId = threadId?.toInt() ?: 0)
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Создание SHEETSAGE",
                        body = "Создание SHEETSAGE прошло успешно",
                    ),
                ),
            )
            return
        }
        SNS.send(
            SseNotification.message(
                Message(
                    type = "warning",
                    head = "Создание SHEETSAGE",
                    body = "Что-то пошло не так",
                ),
            ),
        )
    }

    // SHEETSAGE для всех
    @PostMapping("/songs/sheetsageall")
    @ResponseBody
    fun getSongsCreateSheetsageAll(
        @RequestParam songsIds: String,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam(required = false) threadId: String? = "0",
    ) {
        // BR-053/BR-055: батч-загрузка + счётчик фактически поставленных процессов.
        val ids =
            songsIds
                .split(";")
                .filter { it != "" }
                .map { it.toLong() }
                .distinct()
        val songsById =
            loadSongsBatch(
                ids = ids,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        var queued = 0
        var noMidi = 0
        ids.forEach { id ->
            val song = songsById[id]
            song?.let {
                if (File(it.pathToFileSheetsageMIDI).exists()) {
                    noMidi++
                } else {
                    KaraokeProcess.createProcess(
                        song,
                        KaraokeProcessTypes.SHEETSAGE,
                        true,
                        prior,
                        threadId = threadId?.toInt() ?: 0,
                    )
                    queued++
                }
            }
        }
        val result = queued > 0
        val skipped = ids.size - queued
        if (result) {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Создание SHEETSAGE",
                        body =
                            "Поставлено в очередь: $queued" +
                                if (skipped > 0) {
                                    ". Пропущено: $skipped (нет песни или MIDI уже есть: $noMidi)"
                                } else {
                                    ""
                                },
                    ),
                ),
            )
        } else {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "warning",
                        head = "Создание SHEETSAGE",
                        body = "Что-то пошло не так",
                    ),
                ),
            )
        }
    }

    // Удаляем песню
    //
    // KARAOKE-429 (спека 739): контракт ответа — `contracts/song-delete-api.md` § 3.
    // Раньше эндпоинт отвечал `200` с пустым телом при ЛЮБОМ исходе, включая отказ
    // БД (Song.deleteFromDb возвращал Unit и глотал исключения) — это и есть
    // «ложный успех» (SC-003): карточка песни закрывалась, песня оставалась в базе.
    //
    // Теперь ответ структурированный: `deleted` / `already_deleted` /
    // `partially_deleted` / `not_found` / `db_error` / `process_running` /
    // `not_owned`; ошибки — с кодом 4xx/5xx, а не 200.
    @PostMapping("/song/delete")
    @ResponseBody
    fun doDeleteSong(
        @RequestParam id: Long,
        @RequestParam(required = false, defaultValue = "true") confirm: Boolean,
    ): ResponseEntity<Map<String, Any?>> {
        if (!songDeleteEnabled()) return songDeleteDisabledResponse()
        if (!confirm) {
            return ResponseEntity
                .status(409)
                .body(mapOf("ok" to false, "error" to "not_confirmed", "message" to "Удаление не подтверждено."))
        }
        val service = SongDeletionService()
        val outcome = service.delete(id, initiator = "admin")
        return when (outcome) {
            is SongDeletionService.Outcome.Deleted ->
                ResponseEntity.ok(
                    mapOf(
                        "ok" to true,
                        "status" to if (outcome.deletedServer) "deleted" else "partially_deleted",
                        "songId" to outcome.songId,
                        "deletedLocal" to outcome.deletedLocal,
                        "deletedServer" to outcome.deletedServer,
                        "runId" to outcome.runId,
                        "serverError" to outcome.serverError,
                        "message" to
                            if (outcome.deletedServer) {
                                "Песня удалена, уборка запущена в фоне"
                            } else {
                                "Песня удалена локально; удаление на серверной БД — в очереди на добор"
                            },
                    ),
                )
            is SongDeletionService.Outcome.AlreadyDeleted ->
                ResponseEntity.ok(
                    mapOf(
                        "ok" to true,
                        "status" to "already_deleted",
                        "songId" to outcome.songId,
                        "deletedLocal" to true,
                        "deletedServer" to true,
                        "runId" to null,
                    ),
                )
            is SongDeletionService.Outcome.NotFound ->
                ResponseEntity
                    .status(404)
                    .body(mapOf("ok" to false, "error" to "song_not_found", "message" to "Песня не найдена."))
            is SongDeletionService.Outcome.Blocked ->
                ResponseEntity
                    .status(409)
                    .body(mapOf("ok" to false, "error" to outcome.reason, "message" to outcome.message))
            is SongDeletionService.Outcome.DbError ->
                ResponseEntity
                    .status(500)
                    .body(mapOf("ok" to false, "error" to "db_error", "message" to outcome.message))
        }
    }

    /**
     * KARAOKE-429 (FR-023…FR-026): предпросмотр удаления — что именно будет удалено.
     *
     * Числа считаются тем же правилом владения, что и уборка (SC-004: расхождение 0).
     */
    @PostMapping("/song/deletepreview")
    @ResponseBody
    fun doDeleteSongPreview(
        @RequestParam id: Long,
    ): ResponseEntity<Map<String, Any?>> {
        if (!songDeleteEnabled()) return songDeleteDisabledResponse()
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
                ?: return ResponseEntity
                    .status(404)
                    .body(mapOf("ok" to false, "error" to "song_not_found", "message" to "Песня не найдена."))
        val service = SongDeletionService()
        val ownership = service.ownershipProblem(song)
        val blockedReason =
            when {
                ownership != null -> ownership.first
                KaraokeProcess.hasActiveProcess(id, WORKING_DATABASE) -> "process_running"
                else -> null
            }
        val preview = SongDeletionPreview().preview(song, blockedReason)
        return ResponseEntity.ok(
            mapOf(
                "ok" to true,
                "songId" to preview.songId,
                "songName" to preview.songName,
                "author" to preview.author,
                "year" to preview.year,
                "album" to preview.album,
                "rootFolder" to preview.rootFolder,
                "filesCount" to preview.filesCount,
                "filesBytes" to preview.filesBytes,
                "filesMb" to preview.filesMb,
                "localStorageObjects" to preview.localStorageObjects,
                "remoteStorageObjects" to preview.remoteStorageObjects,
                "storageBytes" to preview.storageBytes,
                "albumWillBeDeleted" to preview.albumWillBeDeleted,
                "albumPictureWillBeDeleted" to preview.albumPictureWillBeDeleted,
                "albumFolderWillBeDeleted" to preview.albumFolderWillBeDeleted,
                "albumFolderReason" to preview.albumFolderReason,
                "albumFolderLeftoverFiles" to preview.albumFolderLeftoverFiles,
                "descendantsCount" to preview.descendantsCount,
                "newsCount" to preview.newsCount,
                "linksCount" to preview.linksCount,
                "playlistItemsCount" to preview.playlistItemsCount,
                "assignmentsCount" to preview.assignmentsCount,
                "draftsCount" to preview.draftsCount,
                "historyCount" to preview.historyCount,
                "blocked" to preview.blocked,
                "blockReason" to preview.blockReason,
            ),
        )
    }

    /**
     * KARAOKE-429 (FR-036): список прогонов уборки.
     */
    @GetMapping("/song/cleanup/runs")
    @ResponseBody
    fun listSongCleanupRuns(
        @RequestParam(required = false) songId: Long?,
        @RequestParam(required = false, defaultValue = "50") limit: Int,
        @RequestParam(required = false, defaultValue = "0") offset: Int,
    ): ResponseEntity<Map<String, Any?>> {
        if (!songDeleteEnabled()) return songDeleteDisabledResponse()
        val runs = SongCleanupJournal.listRuns(songId, limit, offset, WORKING_DATABASE)
        return ResponseEntity.ok(
            mapOf(
                "ok" to true,
                "total" to runs.size,
                "runs" to runs.map { runSummaryDto(it) },
            ),
        )
    }

    /**
     * KARAOKE-429 (FR-034…FR-036): прогон уборки и его записи журнала.
     */
    @GetMapping("/song/cleanup/runs/{runId}")
    @ResponseBody
    fun getSongCleanupRun(
        @PathVariable runId: Long,
    ): ResponseEntity<Map<String, Any?>> {
        if (!songDeleteEnabled()) return songDeleteDisabledResponse()
        val run =
            SongCleanupJournal.runSummary(runId, WORKING_DATABASE)
                ?: return ResponseEntity
                    .status(404)
                    .body(
                        mapOf(
                            "ok" to false,
                            "error" to "run_not_found",
                            "message" to "Прогон не найден.",
                        ),
                    )
        val entries = SongCleanupJournal.listEntries(runId, WORKING_DATABASE)
        return ResponseEntity.ok(
            mapOf(
                "ok" to true,
                "run" to runSummaryDto(run),
                "entries" to entries.map { entryDto(it) },
            ),
        )
    }

    /**
     * KARAOKE-429 (FR-033): ручной добор остатка тем же прогоном.
     */
    @PostMapping("/song/cleanup/runs/{runId}/resume")
    @ResponseBody
    fun resumeSongCleanupRun(
        @PathVariable runId: Long,
    ): ResponseEntity<Map<String, Any?>> {
        if (!songDeleteEnabled()) return songDeleteDisabledResponse()
        val run =
            SongCleanupJournal.runSummary(runId, WORKING_DATABASE)
                ?: return ResponseEntity
                    .status(404)
                    .body(
                        mapOf(
                            "ok" to false,
                            "error" to "run_not_found",
                            "message" to "Прогон не найден.",
                        ),
                    )
        if (run.state == CleanupRunState.RUNNING) {
            return ResponseEntity
                .status(409)
                .body(mapOf("ok" to false, "error" to "run_running", "message" to "Прогон уже выполняется."))
        }
        if (run.state == CleanupRunState.DONE) {
            // Уборка завершена, но остаться могла строка песни в серверной БД:
            // фаза B удаления отвечает отдельно от уборки (FR-045). Раньше здесь
            // был отказ 409 `run_done`, из-за чего остаток нельзя было добрать
            // вручную — только ждать штатный sync-движок. Теперь прогон даёт
            // добор именно того, что осталось: строки в серверной БД.
            val serverDeleted = SongDeletionService().retryServerDeletion(run.songId)
            return ResponseEntity.ok(
                mapOf(
                    "ok" to true,
                    "runId" to runId,
                    "state" to run.state.name,
                    "serverDeleted" to serverDeleted,
                    "message" to
                        if (serverDeleted) {
                            "Строка песни удалена из серверной БД."
                        } else {
                            "Серверная БД недоступна — строка песни осталась в ней."
                        },
                ),
            )
        }
        // Добор: серверная БД (если она была недоступна) и сама уборка.
        SongDeletionService().retryServerDeletion(run.songId)
        SongCleanupJournal.updateRunState(runId, CleanupRunState.APPROVED, WORKING_DATABASE)
        val executor = SongCleanupExecutor()
        executor.execute(runId = runId, songId = run.songId, initiator = run.initiator)
        return ResponseEntity.ok(
            mapOf(
                "ok" to true,
                "runId" to runId,
                "state" to (SongCleanupJournal.currentState(runId, WORKING_DATABASE)?.name ?: "RUNNING"),
                "message" to "Прогон добран",
            ),
        )
    }

    /**
     * KARAOKE-429 (FR-039…FR-042): перечень кандидатов разовой уборки с размерами
     * и отпечатком набора. Ничего не удаляет — только читает.
     */
    @PostMapping("/song/cleanup/one-time/plan")
    @ResponseBody
    fun planSongOneTimeCleanup(
        @RequestParam(required = false, defaultValue = "true") includeStorage: Boolean,
        @RequestParam(required = false, defaultValue = "true") includeFiles: Boolean,
    ): ResponseEntity<Map<String, Any?>> {
        if (!songDeleteEnabled()) return songDeleteDisabledResponse()
        val plan = SongOneTimeCleanupPlanner().plan(includeStorage, includeFiles)
        return ResponseEntity.ok(
            mapOf(
                "ok" to true,
                "fingerprint" to plan.fingerprint,
                "total_bytes" to plan.totalBytes,
                "live_songs" to plan.liveSongsCount,
                "generated_at" to plan.generatedAt,
                "candidates" to
                    plan.candidates.map { candidate ->
                        mapOf(
                            "kind" to candidate.reason.name,
                            "location" to candidate.location.name,
                            "path" to candidate.pathOrKey,
                            "bytes" to candidate.sizeBytes,
                            "reason" to candidate.detail,
                        )
                    },
            ),
        )
    }

    /**
     * KARAOKE-429 (FR-040, FR-043): применение разовой уборки строго по
     * утверждённому отпечатку. Без отпечатка — 400 `not_confirmed`; при изменившемся
     * составе набора — 409 `one_time_set_changed` (уборка не выполняется).
     */
    @PostMapping("/song/cleanup/one-time/apply")
    @ResponseBody
    fun applySongOneTimeCleanup(
        @RequestParam(required = false) fingerprint: String?,
    ): ResponseEntity<Map<String, Any?>> {
        if (!songDeleteEnabled()) return songDeleteDisabledResponse()
        if (fingerprint.isNullOrBlank()) {
            return ResponseEntity
                .status(400)
                .body(mapOf("ok" to false, "error" to "not_confirmed", "message" to "Требуется отпечаток утверждённого набора."))
        }
        val result = SongOneTimeCleanupService().apply(fingerprint, initiator = "owner")
        if (!result.applied) {
            val status = if (result.reason == "not_confirmed") 400 else 409
            return ResponseEntity
                .status(status)
                .body(
                    mapOf(
                        "ok" to false,
                        "error" to (result.reason ?: "one_time_failed"),
                        "message" to "Уборка не выполнена: требуется новое утверждение набора.",
                    ),
                )
        }
        return ResponseEntity.ok(
            mapOf(
                "ok" to true,
                "run_id" to result.runId,
                "deleted" to result.deletedCount,
                "failed" to result.failedCount,
                "bytes_deleted" to result.bytesDeleted,
            ),
        )
    }

    /**
     * KARAOKE-429 (FR-043, SC-007): сводка по последнему проходу разовой уборки.
     */
    @GetMapping("/song/cleanup/one-time/status")
    @ResponseBody
    fun songOneTimeCleanupStatus(): ResponseEntity<Map<String, Any?>> {
        if (!songDeleteEnabled()) return songDeleteDisabledResponse()
        val service = SongOneTimeCleanupService()
        val run =
            service.status()
                ?: return ResponseEntity
                    .status(404)
                    .body(
                        mapOf(
                            "ok" to false,
                            "error" to "no_runs",
                            "message" to "Проходов разовой уборки ещё не было.",
                        ),
                    )
        return ResponseEntity.ok(
            mapOf(
                "ok" to true,
                "run_id" to run.runId,
                "state" to run.state.name,
                "entries" to (run.filesTotal + run.objectsTotal),
                "bytes_deleted" to run.bytesDeleted,
                "total_bytes_deleted" to service.totalBytesDeleted(),
                "finished_at" to run.finishedAt,
            ),
        )
    }

    /**
     * KARAOKE-429 (FR-027): фича выключена флагом — все эндпоинты отвечают 503 и
     * ничего не удаляют. Откат фичи = установка `songDeleteEnabled = false`.
     */
    private fun songDeleteEnabled(): Boolean = KaraokeProperties.getBoolean("songDeleteEnabled")

    /** Ответ «фича выключена» (503). */
    private fun songDeleteDisabledResponse(): ResponseEntity<Map<String, Any?>> =
        ResponseEntity
            .status(503)
            .body(
                mapOf(
                    "ok" to false,
                    "error" to "song_delete_disabled",
                    "message" to "Удаление песни выключено настройкой songDeleteEnabled.",
                ),
            )

    /** DTO сводки прогона (контракт § 4). */
    private fun runSummaryDto(run: SongCleanupJournal.RunSummary): Map<String, Any?> =
        mapOf(
            "runId" to run.runId,
            "songId" to run.songId,
            "songName" to run.songName,
            "runKind" to run.runKind.name,
            "state" to run.state.name,
            "initiator" to run.initiator,
            "startedAt" to run.startedAt,
            "finishedAt" to run.finishedAt,
            "filesTotal" to run.filesTotal,
            "filesDeleted" to run.filesDeleted,
            "filesKept" to run.filesKept,
            "filesFailed" to run.filesFailed,
            "objectsTotal" to run.objectsTotal,
            "objectsDeleted" to run.objectsDeleted,
            "objectsKept" to run.objectsKept,
            "objectsFailed" to run.objectsFailed,
            "bytesDeleted" to run.bytesDeleted,
            "error" to run.error,
        )

    /** DTO записи журнала (контракт § 5): ровно семь полей FR-035. */
    private fun entryDto(entry: SongCleanupJournal.Entry): Map<String, Any?> =
        mapOf(
            "id" to entry.id,
            "runId" to entry.runId,
            "kind" to entry.kind.name,
            "location" to entry.location.name,
            "pathOrKey" to entry.pathOrKey,
            "sizeBytes" to entry.sizeBytes,
            "result" to entry.result.name,
            "reason" to entry.reason,
            "attempt" to entry.attempt,
            "createdAt" to entry.createdAt,
            "initiator" to entry.initiator,
        )

//    // Создаём MP3 KARAOKE для песни
//    @PostMapping("/song/mp3karaoke")
//    @ResponseBody
//    fun doMP3Karaoke(@RequestParam id: Long, @RequestParam(required = false) prior: Int = -1, @RequestParam(required = false) threadId: String? = "0") {
//        val song = Song.loadFromDbById(id = id, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
//        song?.doMP3Karaoke(prior, threadId = threadId?.toInt() ?: 0)
//        SNS.send(SseNotification.message(Message(
//            type = "info",
//            head = "Создание MP3 KARAOKE",
//            body = "Создание MP3 KARAOKE прошло успешно"
//        )))
//    }
//
//    // Создаём MP3 KARAOKE для всех
//    @PostMapping("/songs/createmp3karaokeall")
//    @ResponseBody
//    fun getSongsCreateMP3KaraokeAll(@RequestParam songsIds: String, @RequestParam(required = false) prior: Int = -1, @RequestParam(required = false) threadId: String? = "0") {
//        var result = false
//        songsIds.let {
//            val ids = songsIds.split(";").map { it }.filter { it != "" }.map { it.toLong() }
//            ids.forEach { id ->
//                val song = Song.loadFromDbById(id = id, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
//                song?.doMP3Karaoke(prior, threadId = threadId?.toInt() ?: 0)
//                result = true
//            }
//        }
//        if (result) {
//            SNS.send(SseNotification.message(Message(
//                type = "info",
//                head = "Создание MP3 KARAOKE",
//                body = "Создание MP3 KARAOKE прошло успешно"
//            )))
//        } else {
//            SNS.send(SseNotification.message(Message(
//                type = "warning",
//                head = "Создание MP3 KARAOKE",
//                body = "Что-то пошло не так"
//            )))
//        }
//    }
//
//    // Создаём MP3 LYRICS для песни
//    @PostMapping("/song/mp3lyrics")
//    @ResponseBody
//    fun doMP3Lyrics(@RequestParam id: Long, @RequestParam(required = false) prior: Int = -1, @RequestParam(required = false) threadId: String? = "0") {
//        val song = Song.loadFromDbById(id = id, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
//        song?.doMP3Lyrics(prior, threadId = threadId?.toInt() ?: 0)
//        SNS.send(SseNotification.message(Message(
//            type = "info",
//            head = "Создание MP3 LYRICS",
//            body = "Создание MP3 LYRICS прошло успешно"
//        )))
//    }
//
//    // Создаём MP3 LYRICS для всех
//    @PostMapping("/songs/createmp3lyricsall")
//    @ResponseBody
//    fun getSongsCreateMP3LyricsAll(@RequestParam songsIds: String, @RequestParam(required = false) prior: Int = -1, @RequestParam(required = false) threadId: String? = "0") {
//        var result = false
//        songsIds.let {
//            val ids = songsIds.split(";").map { it }.filter { it != "" }.map { it.toLong() }
//            ids.forEach { id ->
//                val song = Song.loadFromDbById(id = id, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
//                song?.doMP3Lyrics(prior, threadId = threadId?.toInt() ?: 0)
//                result = true
//            }
//        }
//        if (result) {
//            SNS.send(SseNotification.message(Message(
//                type = "info",
//                head = "Создание MP3 LYRICS",
//                body = "Создание MP3 LYRICS прошло успешно"
//            )))
//        } else {
//            SNS.send(SseNotification.message(Message(
//                type = "warning",
//                head = "Создание MP3 LYRICS",
//                body = "Что-то пошло не так"
//            )))
//        }
//    }

    // Создаём SYMLINKs для песни
    @PostMapping("/song/symlink")
    @ResponseBody
    fun doSymlink(
        @RequestParam id: Long,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam(required = false) threadId: String? = "0",
    ) {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.doSymlink(prior, threadId = threadId?.toInt() ?: 0)
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Создание SYMLINK",
                    body = "Создание SYMLINK прошло успешно",
                ),
            ),
        )
    }

    // Создаём картинку BoostyTeaser для песни
    @PostMapping("/song/createpictureboostyteaser")
    @ResponseBody
    fun doCreatePictureBoostyTeaser(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createBoostyTeaserPicture(song)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание картинки BoostyTeaser",
                            body = "Создание картинки BoostyTeaser прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём картинку SponsrTeaser для песни
    @PostMapping("/song/createpicturesponsrteaser")
    @ResponseBody
    fun doCreatePictureSponsrTeaser(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createSponsrTeaserPicture(song)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание картинки SponsrTeaser",
                            body = "Создание картинки SponsrTeaser прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём картинку BoostyFiles для песни
    @PostMapping("/song/createpictureboostyfiles")
    @ResponseBody
    fun doCreatePictureBoostyFiles(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createBoostyFilesPicture(song)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание картинки BoostyFiles",
                            body = "Создание картинки BoostyFiles прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём картинку VK для песни
    @PostMapping("/song/createpicturevk")
    @ResponseBody
    fun doCreatePictureVK(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createVKPicture(song)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание картинки VK",
                            body = "Создание картинки VK прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём картинку VKlink для песни
    @PostMapping("/song/createpicturevklink")
    @ResponseBody
    fun doCreatePictureVKlink(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createVKLinkPicture(song)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание картинки VKlink",
                            body = "Создание картинки VKlink прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём картинку LYRICS для песни
    @PostMapping("/song/createpicturelyrics")
    @ResponseBody
    fun doCreatePictureLyrics(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createSongPicture(song, SongVersion.LYRICS)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание картинки LYRICS",
                            body = "Создание картинки LYRICS прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём картинку KARAOKE для песни
    @PostMapping("/song/createpicturekaraoke")
    @ResponseBody
    fun doCreatePictureKaraoke(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createSongPicture(song, SongVersion.KARAOKE)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание картинки KARAOKE",
                            body = "Создание картинки KARAOKE прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём картинку CHORDS для песни
    @PostMapping("/song/createpicturechords")
    @ResponseBody
    fun doCreatePictureChords(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createSongPicture(song, SongVersion.CHORDS)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание картинки CHORDS",
                            body = "Создание картинки CHORDS прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём картинку TABS для песни
    @PostMapping("/song/createpicturetabs")
    @ResponseBody
    fun doCreatePictureTabs(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createSongPicture(song, SongVersion.TABS)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание картинки TABS",
                            body = "Создание картинки TABS прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём текстовый файл LYRICS для песни
    @PostMapping("/song/createdescriptionfilelyrics")
    @ResponseBody
    fun doCreateDescriptionFileLyrics(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createSongDescriptionFile(song, SongVersion.LYRICS)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание текстового файла LYRICS",
                            body = "Создание текстового файла LYRICS прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём текстовый файл KARAOKE для песни
    @PostMapping("/song/createdescriptionfilekaraoke")
    @ResponseBody
    fun doCreateDescriptionFileKaraoke(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createSongDescriptionFile(song, SongVersion.KARAOKE)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание текстового файла KARAOKE",
                            body = "Создание текстового файла KARAOKE прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём текстовый файл CHORDS для песни
    @PostMapping("/song/createdescriptionfilechords")
    @ResponseBody
    fun doCreateDescriptionFileChords(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createSongDescriptionFile(song, SongVersion.CHORDS)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание текстового файла CHORDS",
                            body = "Создание текстового файла CHORDS прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём текстовый файл TABS для песни
    @PostMapping("/song/createdescriptionfiletabs")
    @ResponseBody
    fun doCreateDescriptionFileTabs(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                createSongDescriptionFile(song, SongVersion.TABS)
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Создание текстового файла TABS",
                            body = "Создание текстового файла TABS прошло успешно",
                        ),
                    ),
                )
            }
    }

    // Создаём SYMLINKs для всех
    @PostMapping("/songs/createsymlinksall")
    @ResponseBody
    fun getSongsCreateSymlinksAll(
        @RequestParam songsIds: String,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam(required = false) threadId: String? = "0",
    ) {
        var result = false
        songsIds.let {
            val ids =
                songsIds
                    .split(";")
                    .map { it }
                    .filter { it != "" }
                    .map { it.toLong() }
            ids.forEach { id ->
                val song =
                    Song.loadFromDbById(
                        id = id,
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    )
                song?.doSymlink(prior, threadId = threadId?.toInt() ?: 0)
                result = true
            }
        }
        if (result) {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Создание SYMLINKs",
                        body = "Создание SYMLINKs прошло успешно",
                    ),
                ),
            )
        } else {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "warning",
                        head = "Создание SYMLINKs",
                        body = "Что-то пошло не так",
                    ),
                ),
            )
        }
    }

    // SmartCopyAll
    @PostMapping("/songs/smartcopyall")
    @ResponseBody
    fun getSmartCopyAll(
        @RequestParam songsIds: String,
        @RequestParam(required = false) prior: Int = -1,
        @RequestParam smartCopySongVersion: String,
        @RequestParam smartCopySongResolution: String,
        @RequestParam(required = false) smartCopyCreateSubfoldersAuthors: Boolean?,
        @RequestParam(required = false) smartCopyRenameTemplate: String?,
        @RequestParam smartCopyPath: String,
        @RequestParam(required = false) threadId: String? = "0",
    ) {
        var result = false
        val versions =
            if (smartCopySongVersion == "ALL") {
                SongVersion.entries
            } else {
                listOf(
                    if (SongVersion.entries
                            .map {
                                it.name
                            }.contains(smartCopySongVersion)
                    ) {
                        SongVersion.valueOf(smartCopySongVersion)
                    } else {
                        SongVersion.KARAOKE
                    },
                )
            }

        songsIds.let {
            val ids =
                songsIds
                    .split(";")
                    .map { it }
                    .filter { it != "" }
                    .map { it.toLong() }
            ids.forEach { id ->
                val song =
                    Song.loadFromDbById(
                        id = id,
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    )
                song?.let {
                    doSmartCopyForVersions(
                        song = it,
                        versions = versions,
                        prior = prior,
                        scResolution = smartCopySongResolution,
                        scCreateSubfoldersAuthors = smartCopyCreateSubfoldersAuthors ?: false,
                        scRenameTemplate = smartCopyRenameTemplate ?: "",
                        scPath = smartCopyPath,
                        threadId = threadId?.toInt() ?: 0,
                    )
                }
                result = true
            }
        }
        sendSmartCopyResultNotification(result)
    }

    // Общая часть getSmartCopyAll/getSmartCopyPeriodByDay: копирование одного набора Song во всех версиях
    private fun doSmartCopyForVersions(
        song: Song,
        versions: List<SongVersion>,
        prior: Int,
        scResolution: String,
        scCreateSubfoldersAuthors: Boolean,
        scRenameTemplate: String,
        scPath: String,
        threadId: Int,
    ) {
        // BR-109 (аудит #336, пакет PKG-S2-10): scPath/scRenameTemplate приходят из запроса
        // без аутентификации и раньше уходили в Files.createDirectories + chmod 777 + cp.
        // Валидируем каталог экспорта и шаблон ДО постановки задач (fail-closed, 400).
        val safePath =
            SmartCopyPathPolicy.validateExportRoot(scPath)
                ?: throw org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST,
                    "smartCopyPath запрещён политикой путей: '$scPath'",
                )
        val safeTemplate =
            if (scRenameTemplate.isBlank()) {
                ""
            } else {
                SmartCopyPathPolicy.sanitizeDestinationTemplate(scRenameTemplate)
                    ?: throw org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.BAD_REQUEST,
                        "smartCopyRenameTemplate запрещён политикой имён: '$scRenameTemplate'",
                    )
            }
        versions.forEach { scVersion ->
            song.doSmartCopy(
                prior = prior,
                scVersion = scVersion,
                scResolution = scResolution,
                scCreateSubfoldersAuthors = scCreateSubfoldersAuthors,
                scRenameTemplate = safeTemplate,
                scPath = safePath,
                threadId = threadId,
            )
        }
    }

    private fun sendSmartCopyResultNotification(success: Boolean) {
        if (success) {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Создание Smart Copy",
                        body = "Создание Smart Copy прошло успешно",
                    ),
                ),
            )
        } else {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "warning",
                        head = "Создание Smart Copy",
                        body = "Что-то пошло не так",
                    ),
                ),
            )
        }
    }

    // SmartCopyAll
    @PostMapping("/songs/smartcopyperodbyday")
    @ResponseBody
    fun getSmartCopyPeriodByDay(
        @RequestParam periodStart: String,
        @RequestParam periodEnd: String,
        @RequestParam smartCopyPathPrefix: String,
    ) {
        val prior: Int = -1
        val versions = SongVersion.entries
        val smartCopySongResolution = "1080p"
        val smartCopyCreateSubfoldersAuthors = false
        val smartCopyRenameTemplate = ""
        val threadId = KaraokeProcess.THREAD_LANE_LIGHT_BACKGROUND

        var result = false

        val formatterDDMMYY = DateTimeFormatter.ofPattern("dd.MM.yy")
        val formatterYYYYDDMM = DateTimeFormatter.ofPattern("yyyy-MM-dd")

        // BR-065 (аудит #336, пакет PKG-S3-22): диапазон дат больше не «бесконечный».
        // Раньше цикл `while (!currentDate.isAfter(endDate))` крутился без проверки
        // `start <= end` и без предела: опечатка в годе (`31.12.29` вместо `31.12.25`) давала
        // ~1460 итераций с отдельным `Song.loadListFromDb` на день, `01.01.01–31.12.99` —
        // ~36 000 запросов в одном HTTP-запросе (nginx-таймаут 600 с, поток Tomcat занят),
        // а невалидная дата давала `DateTimeParseException` → 500 без пояснения.
        // Теперь: невалидный формат — 400, `start > end` — 400, длиннее
        // SMART_COPY_MAX_PERIOD_DAYS — 400 (длинные периоды — отдельной операцией).
        val startDate = parsePeriodDateOr400(periodStart, formatterDDMMYY)
        val endDate = parsePeriodDateOr400(periodEnd, formatterDDMMYY)
        val periodDays = ChronoUnit.DAYS.between(startDate, endDate) + 1
        if (periodDays < 1) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Начало периода ($periodStart) позже окончания ($periodEnd)",
            )
        }
        if (periodDays > SMART_COPY_MAX_PERIOD_DAYS) {
            throw ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Период слишком длинный: $periodDays дн., максимум $SMART_COPY_MAX_PERIOD_DAYS",
            )
        }

        var currentDate = startDate
        while (!currentDate.isAfter(endDate)) {
            val filterString = currentDate.format(formatterDDMMYY)
            val dayFolder = currentDate.format(formatterYYYYDDMM)
            val smartCopyPath = "$smartCopyPathPrefix/$dayFolder"

            val songList =
                Song.loadListFromDb(
                    args = mapOf("publish_date" to filterString),
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            songList.forEach { song ->
                doSmartCopyForVersions(
                    song = song,
                    versions = versions,
                    prior = prior,
                    scResolution = smartCopySongResolution,
                    scCreateSubfoldersAuthors = smartCopyCreateSubfoldersAuthors,
                    scRenameTemplate = smartCopyRenameTemplate,
                    scPath = smartCopyPath,
                    threadId = threadId,
                )
                result = true
            }

            // Переходим к следующему дню
            currentDate = currentDate.plusDays(1)
        }

        sendSmartCopyResultNotification(result)
    }

    @PostMapping("/song/findsongtext")
    @ResponseBody
    fun getFindSongText(
        @RequestParam id: Long,
    ): List<FindSongResult> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        return song?.let {
            findSongText(song = song)
        } ?: emptyList()
    }

    // Ищем и возвращаем текст
    @PostMapping("/song/searchsongtext")
    @ResponseBody
    fun getSearchSongText(
        @RequestParam id: Long,
    ): String {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        return song?.let {
            findSongText(song = song, countInResult = 1).firstOrNull()?.findedText ?: ""
        } ?: ""
    }

    // Ищем тексты для всех
    // specs/316-search-timeout-configurable (R-002, FR-007): между последовательными
    // getLyricsSearch вызовами вставляется пауза Thread.sleep(timeout * 1000L), кроме
    // последней итерации. timeout — query-param (секунды), иначе сохранённое значение
    // из KaraokeProperties.lyricsSearchTimeoutSeconds (default 10).
    @PostMapping("/songs/searchsongtextall")
    @ResponseBody
    fun getSearchSongTextAll(
        @RequestParam songsIds: String,
        @RequestParam(required = false) engine: String?,
        @RequestParam(required = false) forceResearch: Boolean = false,
        @RequestParam(required = false) timeout: Int? = null,
    ): Boolean {
        val resolvedEngine = resolveLyricsSearchEngine(engine)
        // specs/316-search-timeout-configurable (R-002, FR-007): effective timeout =
        // query-param, иначе сохранённое значение из KaraokeProperties (default 10).
        val effectiveTimeout =
            timeout?.coerceAtLeast(1)
                ?: Karaoke.lyricsSearchTimeoutSeconds

        // specs/316-search-timeout-configurable (FR-009, rev 3): замер minIntervalMs
        // между двумя подряд успешными getLyricsSearch (упавшие запросы не учитываются).
        val cycleStart = System.currentTimeMillis()
        var lastSuccessTime: Long? = null
        // BR-064: время последнего фактического запроса — пауза отсчитывается от него,
        // а не от индекса в списке (пропущенные песни не должны «съедать» интервал).
        var lastRequestTime: Long? = null
        var minIntervalMs: Long? = null
        var successfulCount = 0
        // BR-068: причины неудачных поисков — в SSE-сводку (а не только в лог).
        val failedReasons = mutableListOf<String>()

        var result = false
        val ids =
            songsIds
                .split(";")
                .map { it }
                .filter { it != "" }
                .map { it.toLong() }
        ids.forEach { id ->
            val song =
                Song.loadFromDbById(
                    id = id,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            var songSearchSucceeded = false
            var requestStart = System.currentTimeMillis()
            song?.let {
                println("song.haveSourceText = ${song.haveSourceText}")
                // BR-064 (аудит #336, пакет PKG-S2-10): спать только ПЕРЕД фактическим
                // запросом. Раньше Thread.sleep стоял вне этой ветки и выполнялся на
                // каждой итерации, включая песни, для которых getLyricsSearch не звался:
                // 100 песен = ~16 минут синхронного HTTP-запроса и 504 от nginx.
                if (LyricsSearchPacing.shouldRequest(song.haveSourceText, ids.size)) {
                    val waitMs =
                        LyricsSearchPacing.delayBeforeRequest(
                            lastRequestAtMs = lastRequestTime,
                            nowMs = System.currentTimeMillis(),
                            intervalMs = effectiveTimeout * 1000L,
                        )
                    if (waitMs > 0) Thread.sleep(waitMs)
                    requestStart = System.currentTimeMillis()
                    lastRequestTime = requestStart
                    try {
                        getLyricsSearch(
                            song = song,
                            lyricsFinderService = lyricsFinderService,
                            engine = resolvedEngine,
                            forceResearch = forceResearch,
                        )
                        songSearchSucceeded = true
                    } catch (e: Exception) {
                        // FR-009 (rev 3): упавший запрос — НЕ учитывается в minIntervalMs.
                        // BR-068 (аудит #336, пакет PKG-S3-22): раньше здесь был ПУСТОЙ catch —
                        // причина неудачи (Playwright/сеть/таймаут/4xx-5xx) не попадала никуда,
                        // и оператор видел только `successfulCount < count` без объяснения.
                        // Счётчик успехов/minIntervalMs не меняются — добавлена только диагностика.
                        failedReasons.add("id=${song.id}: ${e::class.simpleName}: ${e.message}")
                        log.warn(
                            "searchsongtextall: поиск текста для песни id={} (движок {}) не удался: {}",
                            song.id,
                            resolvedEngine,
                            e.toString(),
                        )
                    }
                }
            }
            result = true

            // FR-009 (rev 3): обновить minIntervalMs при успехе.
            if (songSearchSucceeded) {
                if (lastSuccessTime != null) {
                    val delta = requestStart - lastSuccessTime!!
                    if (minIntervalMs == null || delta < minIntervalMs!!) minIntervalMs = delta
                }
                lastSuccessTime = requestStart
                successfulCount++
            }
        }

        // specs/316-search-timeout-configurable (FR-010, rev 3): backend-лог + SSE notification.
        val totalDurationMs = System.currentTimeMillis() - cycleStart
        println("[lyrics-search-summary] path=A count=${ids.size} successful=$successfulCount minIntervalMs=${minIntervalMs ?: "null"} totalDurationMs=$totalDurationMs")
        if (failedReasons.isNotEmpty()) {
            log.warn(
                "searchsongtextall: неудачных поисков {}: {}",
                failedReasons.size,
                failedReasons.take(10).joinToString("; "),
            )
        }
        sseNotificationService.send(
            SseNotification(
                SseNotificationType.MASS_SEARCH_SUMMARY,
                mapOf(
                    "path" to "A",
                    "count" to ids.size,
                    "successfulCount" to successfulCount,
                    "minIntervalMs" to minIntervalMs,
                    "totalDurationMs" to totalDurationMs,
                    // BR-068: явный признак неудач и первая причина — UI показывает
                    // «поиск не удался: …» вместо молчаливого «successfulCount < count».
                    "failedCount" to failedReasons.size,
                    "failedReason" to failedReasons.firstOrNull(),
                ),
            ),
        )
        return result
    }

    // Пакетная автопривязка оригинала по аудио-сверке для всех песен со статусом 1 (TEXT_CREATE) и
    // ненулевым root_id: для каждой находим наиболее похожий по аудио вариант из "семьи" (порог threshold%,
    // по умолчанию 95%), применяем его (текст/маркеры со сдвигом) как выбор в модалке "Похожие версии
    // песни", сохраняем (пересчёт производных полей + .srt) и переводим песню в статус 2 (TEXT_CHECK).
    // Тяжёлая операция (ffmpeg-декод на каждого кандидата) — уходит в фоновый поток, прогресс/итог
    // печатается в консоль и присылается тостом по SSE. Параметр threshold остаётся параметризованным:
    // куратор MAY явно передать ?threshold=<N> для иного значения.
    @PostMapping("/songs/autoassignoriginalall")
    @ResponseBody
    fun autoAssignOriginalAll(
        @RequestParam(required = false) author: String? = null,
        @RequestParam(required = false) threshold: Int = 95,
    ): Boolean = autoAssignOriginalAll(author, threshold, WORKING_DATABASE)

    /**
     * Тело [autoAssignOriginalAll] с явной БД — шов для тестов (BR-060, аудит #336).
     *
     * Фоновая задача одноразовая: её поток закрывает своё thread-local соединение в
     * `finally` (см. `startOneShotThread`) — иначе после каждого клика по кнопке остаётся
     * открытый физический канал к PostgreSQL.
     */
    internal fun autoAssignOriginalAll(
        author: String?,
        threshold: Int,
        database: KaraokeConnection,
    ): Boolean {
        val authorFilter = author?.trim()?.takeIf { it.isNotEmpty() }
        startOneShotThread(database, "auto-assign-original-all") {
            runBackgroundReported("Автопривязка оригинала") {
                val ids = mutableListOf<Long>()
                try {
                    val connection = database.getConnection()
                    if (connection != null) {
                        // Колонка автора в tbl_songs — song_author (не author); сравнение регистронезависимо.
                        val sql =
                            "SELECT id FROM tbl_songs WHERE id_status = 1 AND root_id <> 0" +
                                (if (authorFilter != null) " AND LOWER(song_author) = LOWER(?)" else "") +
                                " ORDER BY id"
                        connection.prepareStatement(sql).use { ps ->
                            if (authorFilter != null) ps.setString(1, authorFilter)
                            ps.executeQuery().use { rs ->
                                while (rs.next()) ids.add(rs.getLong("id"))
                            }
                        }
                    }
                } catch (e: Exception) {
                    println("Автопривязка оригинала: ошибка выборки песен — ${e.message}")
                }

                val scope = if (authorFilter != null) "автор «$authorFilter»" else "все авторы"
                println("Автопривязка оригинала ($scope): найдено песен со статусом 1 и root_id<>0: ${ids.size} (порог $threshold%)")
                var matched = 0
                var skipped = 0
                ids.forEachIndexed { index, id ->
                    try {
                        val song =
                            Song.loadFromDbById(
                                id = id,
                                database = database,
                                storageService = storageService,
                                storageApiClient = storageApiClient,
                            )
                        if (song == null) {
                            skipped++
                            println("  [${index + 1}/${ids.size}] id=$id — пропущено (не удалось загрузить)")
                            return@forEachIndexed
                        }
                        val result = autoAssignOriginalByWaveform(song, database, storageService, storageApiClient, threshold)
                        if (result.matched) matched++ else skipped++
                        println("  [${index + 1}/${ids.size}] ${songLogLabel(song)} — ${result.reason}")
                    } catch (e: Exception) {
                        skipped++
                        println("  [${index + 1}/${ids.size}] id=$id — ошибка: ${e.message}")
                    }
                }
                println("Автопривязка оригинала: завершено. Обработано ${ids.size}, привязано $matched, пропущено $skipped.")

                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Автопривязка оригинала ($scope)",
                            body = "Обработано ${ids.size}, привязано $matched, пропущено $skipped (порог $threshold%)",
                        ),
                    ),
                )
            }
        }
        return true
    }

    @PostMapping("/song/setpublishdatetimetoauthor")
    @ResponseBody
    fun doSetPublishDateTimeToAuthor(
        @RequestParam id: Long,
        @RequestParam(required = false) skipPublished: Boolean = false,
    ) {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        song?.let {
            Song.setPublishDateTimeToAuthor(song, skipPublished = skipPublished)
        }
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Даты публикации",
                    body = "Изменение дат публикаций для автора прошло успешно",
                ),
            ),
        )
    }

    // Заменяем символы в тексте
    @PostMapping("/replacesymbolsinsong")
    @ResponseBody
    fun getReplaceSymbolsInSong(
        @RequestParam(required = true) txt: String,
    ): String = replaceSymbolsInSong(txt)

    // Действия со словарями
    @PostMapping("/utils/tfd")
    @ResponseBody
    fun doTextFileDictionary(
        @RequestParam(required = true) dictName: String,
        @RequestParam(required = true) dictValue: String,
        @RequestParam(required = true) dictAction: String,
    ) {
        // ВАЖНО: результат doAction проверяется. Раньше он игнорировался, и
        // уведомление «прошло успешно» уходило ВСЕГДА — в том числе когда словарь
        // не зарегистрирован в TEXT_FILE_DICTS и doAction молча вернул false.
        // Пользователь видел «готово», а в tbl_dictionaries ничего не менялось.
        val done = TextFileDictionary.doAction(dictName, dictAction, listOf(dictValue))
        if (done) {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "info",
                        head = "Действия со словарями",
                        body = "Действие «$dictAction», словарь «$dictName», слово «$dictValue» прошло успешно",
                    ),
                ),
            )
        } else {
            SNS.send(
                SseNotification.message(
                    Message(
                        type = "error",
                        head = "Действия со словарями",
                        body =
                            "Действие «$dictAction» НЕ выполнено: словарь «$dictName» не найден " +
                                "или не поддерживает это действие. Слово «$dictValue» НЕ сохранено.",
                    ),
                ),
            )
        }
    }

    // Разовый импорт значений словарей из старых текстовых файлов (/sm-karaoke/system/*.txt) в
    // tbl_dictionaries. Идемпотентно — повторный вызов не создаёт дублей (UNIQUE-индекс).
    @PostMapping("/dictionaries/importfromfiles")
    @ResponseBody
    fun doImportDictionariesFromFiles(): Map<String, Int> {
        val filesByDictName =
            mapOf(
                "Слова с Ё" to YO_FILE_PATH,
                "Censored" to CENSORED_FILE_PATH,
                "Sync Ids" to SYNCIDS_FILE_PATH,
            )
        val result =
            filesByDictName.mapValues { (dictName, filePath) ->
                Dictionary.importFromFile(dictName = dictName, filePath = filePath, database = WORKING_DATABASE)
            }
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Импорт словарей",
                    body = "Импортировано новых значений: " + result.entries.joinToString(", ") { "${it.key} — ${it.value}" },
                ),
            ),
        )
        return result
    }

    // Обновляем одну картинку в RemoteDatabase
    @PostMapping("/utils/updateremotepicturefromlocaldatabase")
    @ResponseBody
    fun doUpdateRemotePictureFromLocalDatabase(
        @RequestParam(required = true) id: Long,
    ): List<List<String>> {
        val (listCreate, listUpdate, listDelete) = updateRemotePictureFromLocalDatabase(id)
        if (listCreate.size + listUpdate.size + listDelete.size != 0) {
            SNS.send(SseNotification.crud(listOf(listCreate, listUpdate, listDelete)))
        }
        return listOf(listCreate, listUpdate, listDelete)
    }

    // Обновляем одну песню в RemoteDatabase
    @PostMapping("/utils/updateremotesongfromlocaldatabase")
    @ResponseBody
    fun doUpdateRemoteSongFromLocalDatabase(
        @RequestParam(required = true) id: Long,
    ): List<List<String>> {
        val (listCreate, listUpdate, listDelete) = updateRemoteSongFromLocalDatabase(id)
        if (listCreate.size + listUpdate.size + listDelete.size != 0) {
            SNS.send(SseNotification.crud(listOf(listCreate, listUpdate, listDelete)))
        }
        return listOf(listCreate, listUpdate, listDelete)
    }

    // Добавляем одну песню в SYNC-таблицу
    @PostMapping("/utils/tosync")
    @ResponseBody
    fun doSetSongToSyncRemoteTable(
        @RequestParam(required = true) id: Long,
    ) {
        setSongToSyncRemoteTable(id)
        val body = "Запись ${Song.loadFromDbById(
            id = id,
            database = WORKING_DATABASE,
            storageService = storageService,
            storageApiClient = storageApiClient,
        )?.fileName} добавлена в SYNC-таблицу"
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "SYNC",
                    body = body,
                ),
            ),
        )
        println(body)
    }

    // Обновляем RemoteDatabase
    @PostMapping("/utils/updateremotedatabasefromlocaldatabase")
    @ResponseBody
    fun doUpdateRemoteDatabaseFromLocalDatabase(
        @RequestParam(required = false) updateSongs: Boolean = true,
        @RequestParam(required = false) updatePictures: Boolean = true,
        @RequestParam(required = false) updateAuthors: Boolean = true,
    ): List<List<String>> {
        val (listCreate, listUpdate, listDelete) =
            updateRemoteDatabaseFromLocalDatabase(
                updateSongs = updateSongs,
                updatePictures = updatePictures,
                updateAuthors = updateAuthors,
            )
        if (listCreate.size + listUpdate.size + listDelete.size != 0) {
            SNS.send(SseNotification.crud(listOf(listCreate, listUpdate, listDelete)))
        }
        return listOf(listCreate, listUpdate, listDelete)
    }

    // Обновляем LocalDatabase
    @PostMapping("/utils/updatelocaldatabasefromremotedatabase")
    @ResponseBody
    fun doUpdateLocalDatabaseFromRemoteDatabase(
        @RequestParam(required = false) updateSongs: Boolean = true,
        @RequestParam(required = false) updatePictures: Boolean = true,
        @RequestParam(required = false) updateAuthors: Boolean = true,
    ): List<List<String>> {
        val (listCreate, listUpdate, listDelete) =
            updateLocalDatabaseFromRemoteDatabase(
                updateSongs = updateSongs,
                updatePictures = updatePictures,
                updateAuthors = updateAuthors,
            )
        if (listCreate.size + listUpdate.size + listDelete.size != 0) {
            SNS.send(SseNotification.crud(listOf(listCreate, listUpdate, listDelete)))
        }
        return listOf(listCreate, listUpdate, listDelete)
    }

    // Универсальная синхронизация LOCAL<->SERVER (webvue3, раздел "Синхронизация") — по любой
    // сущности SyncRegistry (Song/Pictures/Authors/SiteUsers/Events), в любую сторону, с проверкой
    // разрешения через sync_<key>_push/pull_allowed (см. KaraokeProperties.kt).
    private fun syncEntityInfo(target: SyncTarget<*>): SyncEntityInfoDto =
        SyncEntityInfoDto(
            key = target.key,
            displayName = target.displayName,
            allowPush = target.isAllowed(SyncDirection.LOCAL_TO_SERVER),
            allowPull = target.isAllowed(SyncDirection.SERVER_TO_LOCAL),
            oneClickDirection = target.oneClickDirection.name,
            pushInsert = target.isOperationAllowed(SyncDirection.LOCAL_TO_SERVER, SyncOperation.INSERT),
            pushUpdate = target.isOperationAllowed(SyncDirection.LOCAL_TO_SERVER, SyncOperation.UPDATE),
            pushDelete = target.isOperationAllowed(SyncDirection.LOCAL_TO_SERVER, SyncOperation.DELETE),
            pushMove = target.isOperationAllowed(SyncDirection.LOCAL_TO_SERVER, SyncOperation.MOVE),
            pullInsert = target.isOperationAllowed(SyncDirection.SERVER_TO_LOCAL, SyncOperation.INSERT),
            pullUpdate = target.isOperationAllowed(SyncDirection.SERVER_TO_LOCAL, SyncOperation.UPDATE),
            pullDelete = target.isOperationAllowed(SyncDirection.SERVER_TO_LOCAL, SyncOperation.DELETE),
            pullMove = target.isOperationAllowed(SyncDirection.SERVER_TO_LOCAL, SyncOperation.MOVE),
        )

    @GetMapping("/sync/entities")
    @ResponseBody
    fun getSyncEntities(): List<SyncEntityInfoDto> = SyncRegistry.all.map { syncEntityInfo(it) }

    // Переключение одного флага операции (сущность × направление × операция). Наименование ключа
    // KaraokeProperty инкапсулировано в бэкенде (operationPropertyKey) — фронт шлёт только семантику.
    @PostMapping("/sync/setflag")
    @ResponseBody
    fun postSyncSetFlag(
        @RequestParam(required = true) key: String,
        @RequestParam(required = true) direction: String,
        @RequestParam(required = true) operation: String,
        @RequestParam(required = true) value: Boolean,
    ): ResponseEntity<Any> {
        val target =
            SyncRegistry.byKey(key)
                ?: return ResponseEntity.badRequest().body(mapOf("error" to "unknown_key"))
        val syncDirection =
            when (direction) {
                "PUSH" -> SyncDirection.LOCAL_TO_SERVER
                "PULL" -> SyncDirection.SERVER_TO_LOCAL
                else -> return ResponseEntity.badRequest().body(mapOf("error" to "unknown_direction"))
            }
        val op =
            when (operation) {
                "INSERT" -> SyncOperation.INSERT
                "UPDATE" -> SyncOperation.UPDATE
                "DELETE" -> SyncOperation.DELETE
                "MOVE" -> SyncOperation.MOVE
                else -> return ResponseEntity.badRequest().body(mapOf("error" to "unknown_operation"))
            }
        KaraokeProperties.set(target.operationPropertyKey(syncDirection, op), value)
        return ResponseEntity.ok(syncEntityInfo(target))
    }

    @PostMapping("/sync/run")
    @ResponseBody
    fun postSyncRun(
        @RequestParam(required = true) key: String,
        @RequestParam(required = true) direction: String,
        @RequestParam(required = false) id: Long? = null,
    ): ResponseEntity<Any> {
        val target =
            SyncRegistry.byKey(key)
                ?: return ResponseEntity.badRequest().body(mapOf("error" to "unknown_key"))
        val syncDirection =
            when (direction) {
                "PUSH" -> SyncDirection.LOCAL_TO_SERVER
                "PULL" -> SyncDirection.SERVER_TO_LOCAL
                else -> return ResponseEntity.badRequest().body(mapOf("error" to "unknown_direction"))
            }
        if (!target.isAllowed(syncDirection)) {
            return ResponseEntity.status(403).body(
                mapOf(
                    "error" to "sync_not_allowed",
                    "message" to "Синхронизация «${target.displayName}» в этом направлении запрещена настройками",
                ),
            )
        }
        val result = runEntitySync(key = target.key, direction = syncDirection, id = id)
        // BR-251: цель не подтвердила чанк — не выдаём ложный успех и не трогаем источник.
        if (result.error) {
            return ResponseEntity.status(502).body(
                mapOf(
                    "error" to "sync_target_not_confirmed",
                    "message" to "Цель не подтвердила изменения; операция прервана, источник не очищался.",
                ),
            )
        }
        val (created, updated, deleted, moved) = result
        if (created.size + updated.size + deleted.size + moved.size != 0) {
            SNS.send(SseNotification.crud(listOf(created, updated, deleted)))
        }
        notifyStatsDirtyIfSongsPushed(target.key, syncDirection, created.size + updated.size)
        return ResponseEntity.ok(SyncRunResultDto(created, updated, deleted, moved))
    }

    @PostMapping("/sync/oneclick")
    @ResponseBody
    fun postSyncOneClick(): ResponseEntity<Any> {
        // Задача #124: проверка VPN перед подключением к БД прода
        if (isVpnActive()) {
            return ResponseEntity
                .status(403)
                .body(
                    mapOf(
                        "error" to "vpn_active",
                        "message" to "Обнаружен активный VPN. Перед синхронизацией с БД прода выключите VPN, иначе подключение не удастся.",
                    ),
                )
        }

        // spec 235: FR-007 + FR-015. Ручной клик и автозапуск не должны
        // выполняться одновременно — общий AtomicBoolean running в
        // AutoOneClickSyncScheduler. CAS(false, true) — non-blocking
        // (см. research.md §3). При неудаче — 409 Conflict.
        if (!autoOneClickSyncScheduler.running.compareAndSet(false, true)) {
            return ResponseEntity
                .status(409)
                .body(
                    mapOf(
                        "error" to "sync_in_progress",
                        "message" to "Автосинхронизация уже выполняется в фоне, дождитесь завершения",
                    ),
                )
        }
        try {
            val results =
                SyncRegistry.all.map { target ->
                    val direction = target.oneClickDirection
                    if (!target.isAllowed(direction)) {
                        SyncOneClickResultDto(
                            key = target.key,
                            displayName = target.displayName,
                            direction = direction.name,
                            skipped = true,
                            created = emptyList(),
                            updated = emptyList(),
                            deleted = emptyList(),
                            moved = emptyList(),
                        )
                    } else {
                        try {
                            val (created, updated, deleted, moved) = runEntitySync(key = target.key, direction = direction)
                            if (created.size + updated.size + deleted.size + moved.size != 0) {
                                SNS.send(SseNotification.crud(listOf(created, updated, deleted)))
                            }
                            notifyStatsDirtyIfSongsPushed(target.key, direction, created.size + updated.size)
                            SyncOneClickResultDto(
                                key = target.key,
                                displayName = target.displayName,
                                direction = direction.name,
                                skipped = false,
                                created = created,
                                updated = updated,
                                deleted = deleted,
                                moved = moved,
                            )
                        } catch (t: Throwable) {
                            // Pass 431 (#155): изоляция per-target, как в AutoOneClickSyncScheduler
                            // (FR-012 спеки #235) — одна упавшая сущность не валит весь клик в HTTP 500.
                            syncLog.warn(
                                "[postSyncOneClick] target={} failed: {}",
                                target.key,
                                "${t::class.simpleName}: ${t.message ?: "(no message)"}",
                            )
                            SyncOneClickResultDto(
                                key = target.key,
                                displayName = target.displayName,
                                direction = direction.name,
                                skipped = false,
                                created = emptyList(),
                                updated = emptyList(),
                                deleted = emptyList(),
                                moved = emptyList(),
                                error = "${t::class.simpleName}: ${t.message ?: "(no message)"}",
                            )
                        }
                    }
                }
            return ResponseEntity.ok(results)
        } finally {
            autoOneClickSyncScheduler.running.set(false)
        }
    }

    // Добавление файлов из папки
    // specs/316-search-timeout-configurable (R-002a, FR-007 путь B): rate-limit submit'ов
    // фонового поиска текста (пул lyricsSearchExecutor, 4 потока). timeout — query-param
    // (секунды), иначе сохранённое значение из KaraokeProperties.lyricsSearchTimeoutSeconds.
    @PostMapping("/utils/createfromfolder")
    @ResponseBody
    fun doCreateFromFolder(
        @RequestParam(required = true) folder: String,
        @RequestParam(required = false) timeout: Int? = null,
    ) {
        val importResult =
            Song.createFromPath(
                folder,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val createdList = importResult.addedSongs
        // specs/316-search-timeout-configurable (R-002a, FR-007 путь B): effective timeout =
        // query-param (Р-3) или сохранённое значение из KaraokeProperties (default 10).
        val searchTimeout =
            timeout?.coerceAtLeast(1)
                ?: Karaoke.lyricsSearchTimeoutSeconds

        // specs/316-search-timeout-configurable (FR-009, rev 3.1/RC-1,RC-2): замер minIntervalMs для пути B
        // (упавшие запросы не учитываются). Счётчики обновляются из потоков executor'а (4 потока) —
        // synchronized на lyricsSearchTimeoutLock (отдельный объект, не whole controller). Futures собираются,
        // чтобы дождаться завершения всех поисков ДО summary (RC-1: summary печатался до завершения).
        val cycleStart = System.currentTimeMillis()
        var lastSuccessTime: Long? = null
        var minIntervalMs: Long? = null
        var successfulCount = 0
        val futures = mutableListOf<Future<*>>()
        createdList.forEachIndexed { songIndex, newSong ->
            try {
                // Текст из sidecar-файла `.songtext` уже лежит в песне: не ищем его
                // в интернете и не перетираем родителем/дублем.
                var textResolved = newSong.haveSourceText

                if (!textResolved) {
                    val original =
                        findDuplicateOriginal(
                            newSong,
                            database = WORKING_DATABASE,
                            storageService = storageService,
                            storageApiClient = storageApiClient,
                        )
                    if (original != null) {
                        applyDuplicateOriginal(newSong, original)
                        textResolved = true
                    }
                }

                if (!textResolved) {
                    // Поиск аудио-родителя (по звучанию) - независимо от результата обычного поиска по названию.
                    // Если найден (сходство >= AUDIO_PARENT_THRESHOLD, т.е. >= 95%) и уже полностью "готов"
                    // (idStatus >= 6) - его маркеры точнее/полнее, применяем их со сдвигом и переводим песню
                    // в статус 5 (MARKERS_CHECK, предфинальная вычитка куратором) — перекрывая более слабый
                    // статус 1 обычного родителя. Статус 6 (READY) НЕ ставится автоматически: акустическая
                    // сверка не гарантирует идеального совпадения таймлайнов (FR-003 spec.md).
                    val audioParentResult =
                        findAudioParentByWaveform(
                            newSong,
                            database = WORKING_DATABASE,
                            storageService = storageService,
                            storageApiClient = storageApiClient,
                        )
                    if (audioParentResult.matched && audioParentResult.bestId != null && audioParentResult.deltaMs != null) {
                        val audioParent =
                            Song.loadFromDbById(
                                id = audioParentResult.bestId,
                                database = WORKING_DATABASE,
                                storageService = storageService,
                                storageApiClient = storageApiClient,
                            )
                        if (audioParent != null && audioParent.idStatus >= 6) {
                            applyAudioParentMarkers(newSong, audioParent, audioParentResult.deltaMs)
                            textResolved = true
                        }
                    }
                }

                // Поиск текста на Яндекс.Музыке (см. YandexLyricsFinder.kt) - только если текст ещё не
                // получен ни родителем, ни аудио-родителем. Синхронно (не в фоне): один Playwright-прогон,
                // не гонка нескольких потоков над одним newSong, как и предыдущие два шага.
                if (!textResolved) {
                    val yandexLyricsResult =
                        try {
                            findYandexSongLyrics(newSong.author, newSong.songName)
                        } catch (e: Exception) {
                            println(
                                "[${Timestamp.from(
                                    Instant.now(),
                                )}] doCreateFromFolder - ошибка поиска текста на Яндекс.Музыке для песни id=${newSong.id}: ${e.message}",
                            )
                            null
                        }
                    if (yandexLyricsResult is YandexLyricsSearchOutcome.Found && yandexLyricsResult.text.isNotBlank()) {
                        // specs/278-fix-key-loss-on-lyrics-search: между Song.createFromPath()
                        // (ставит в очередь KEY_BPM_FROM_FILE / DEMUCS2 сразу после создания песни)
                        // и этим saveToDb() проходит 10-60 сек Playwright-поиска текста. За это время
                        // параллельный процесс может успеть обновить song_tone/song_bpm/url'ы стемов
                        // через свой собственный экземпляр Song.saveToDb(). Перезагружаем объект из БД,
                        // чтобы getDiff() увидел актуальное состояние и НЕ включил эти поля в UPDATE
                        // (иначе — перезатирание пустыми значениями из stale in-memory объекта).
                        val songToSave =
                            Song.loadFromDbById(
                                id = newSong.id,
                                database = WORKING_DATABASE,
                                storageService = storageService,
                                storageApiClient = storageApiClient,
                            ) ?: newSong
                        songToSave.sourceText = yandexLyricsResult.text
                        if (songToSave.idStatus == 0L) songToSave.fields[SongField.ID_STATUS] = "1"
                        // specs/357-folder-import-overwrite (FR-140): HTTP-путь applyFoundLyricsIfMissing —
                        // Yandex.Sync HTTP-вызов, десятки секунд между load и save. Параллельный
                        // SongEdit мог обновить поля. saveToDbLocked() защищает.
                        songToSave.saveToDbLocked()
                        textResolved = true
                    }
                }

                // Фоновый интернет-поиск текста (SearXNG) - только если текст так и не был получен ни одним
                // из предыдущих способов (заодно исключает гонку нескольких фоновых потоков над одним newSong).
                // Через ограниченный по конкурентности lyricsSearchExecutor (не kotlin.concurrent.thread) -
                // на массовом импорте не должно запускаться по одному потоку на каждую песню без текста.
                if (!textResolved) {
                    // specs/316-search-timeout-configurable (R-002a): пауза ПЕРЕД submit (кроме последнего).
                    if (songIndex < createdList.size - 1 && searchTimeout > 0) {
                        Thread.sleep(searchTimeout * 1000L)
                    }
                    var songSearchSucceeded = false
                    val future =
                        lyricsSearchExecutor.submit {
                            try {
                                getLyricsSearch(
                                    song = newSong,
                                    lyricsFinderService = lyricsFinderService,
                                    engine = resolveLyricsSearchEngine(),
                                )
                                songSearchSucceeded = true
                            } catch (e: Exception) {
                                println(
                                    "[${Timestamp.from(
                                        Instant.now(),
                                    )}] doCreateFromFolder - ошибка фонового поиска текста для песни id=${newSong.id}: ${e.message}",
                                )
                            } finally {
                                // FR-009 (rev 3.1/RC-2): обновить minIntervalMs при успехе (после завершения).
                                // Завершения в 4-поточном пуле идут НЕ по порядку submit'ов — метку берём
                                // ВНУТРИ synchronized: completedAt монотонен по построению (один поток за раз).
                                // Thread-safe: synchronized на отдельном lyricsSearchTimeoutLock (не whole controller).
                                if (songSearchSucceeded) {
                                    synchronized(lyricsSearchTimeoutLock) {
                                        val completedAt = System.currentTimeMillis()
                                        if (lastSuccessTime != null) {
                                            val delta = completedAt - lastSuccessTime!!
                                            if (minIntervalMs == null || delta < minIntervalMs!!) minIntervalMs = delta
                                        }
                                        lastSuccessTime = completedAt
                                        successfulCount++
                                    }
                                }
                            }
                        }
                    futures.add(future)
                }

                // Repair-All-эквивалент для только что созданной песни: записи tbl_pictures для автора/альбома
                // (если их ещё нет, + загрузка full/preview в хранилище) и самопродолжающийся каскад
                // HealthReport (стемы mp3, превью автора/альбома, загрузка всех файлов в локальное/удалённое
                // хранилище) - тот же вызов, что делает кнопка Repair All на карточке песни.
                // BR-074 (аудит #336, пакет PKG-S3-22): геттеры song.pictureAuthor/pictureAlbum
                // больше не создают записи tbl_pictures (чистое чтение) — создание перенесено
                // в явный write-путь ensurePictureAuthor()/ensurePictureAlbum().
                newSong.ensurePictureAuthor()
                newSong.ensurePictureAlbum()
                HealthReport.startRepairAll(newSong, WORKING_DATABASE, storageService, storageApiClient)
            } catch (e: Exception) {
                println(
                    "[${Timestamp.from(Instant.now())}] doCreateFromFolder - ошибка постобработки песни id=${newSong.id}: ${e.message}",
                )
            }
        }
        // specs/316-search-timeout-configurable (FR-010, rev 3.1/RC-1): дожидаемся завершения ВСЕХ
        // фоновых поисков (futures) ПОСЛЕ цикла сабмитов — иначе summary (successful/minIntervalMs)
        // печатался бы до того, как executor завершил работу.
        futures.forEach { it.get() }
        // specs/316-search-timeout-configurable (FR-010, rev 3): backend-лог + SSE notification.
        val totalDurationMs = System.currentTimeMillis() - cycleStart
        println("[lyrics-search-summary] path=B count=${createdList.size} successful=$successfulCount minIntervalMs=${minIntervalMs ?: "null"} totalDurationMs=$totalDurationMs")
        sseNotificationService.send(
            SseNotification(
                SseNotificationType.MASS_SEARCH_SUMMARY,
                mapOf(
                    "path" to "B",
                    "count" to createdList.size,
                    "successfulCount" to successfulCount,
                    "minIntervalMs" to minIntervalMs,
                    "totalDurationMs" to totalDurationMs,
                ),
            ),
        )
        val result = createdList.size
        val skipped = importResult.skippedFilesCount
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Добавление файлов из папки",
                    body = "Добавлено файлов из папки «$folder»: $result (пропущено: $skipped)",
                ),
            ),
        )
    }

    // Создание картинок Dzen для папки
    @PostMapping("/utils/createdzenpicturesforfolder")
    @ResponseBody
    fun doCreateDzenPicturesForFolder(
        @RequestParam(required = true) folder: String,
    ) {
        createDzenPicture(folder)
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Создание картинок Dzen для папки",
                    body = "Создание картинок Dzen для папки «$folder» прошло успешно",
                ),
            ),
        )
    }

    @PostMapping("/utils/collectstore")
    @ResponseBody
    fun doCollectStore(
        @RequestParam(required = false) songsIds: String = "",
        @RequestParam(required = false) priorLyrics: Int = 10,
        @RequestParam(required = false) priorKaraoke: Int = 10,
        @RequestParam(required = false) threadId: String? = "0",
    ): Any {
        val songList =
            if (songsIds == "") {
                Song.loadListFromDb(
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    withoutMarkersAndText = true,
                )
            } else {
                val ids =
                    songsIds
                        .split(";")
                        .map { it }
                        .filter { it != "" }
                        .map { it.toLong() }
                val result: MutableList<Song> = mutableListOf()
                ids.forEach { id ->
                    val song =
                        Song.loadFromDbById(
                            id = id,
                            database = WORKING_DATABASE,
                            storageService = storageService,
                            storageApiClient = storageApiClient,
                        )
                    song?.let { result.add(it) }
                }
                result.toList()
            }

        val (countCopy, countCode) =
            collectDoneFilesToStoreFolderAndCreate720pForAllUncreated(
                songList = songList,
                priorLyrics = priorLyrics,
                priorKaraoke = priorKaraoke,
                threadId = threadId?.toInt() ?: 0,
            )
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Обновление хранилища",
                    body = "Скопировано песен в хранилище: $countCopy, создано заданий на кодирование: $countCode",
                ),
            ),
        )
        return listOf(countCopy, countCode)
    }

    // Обновить пустые BPM и KEY из фалов CSV
    @PostMapping("/utils/updatebpmandkey")
    @ResponseBody
    fun doUpdateBpmAndKey() {
        val result = updateBpmAndKey(database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Обновление BPM и KEY из фалов CSV",
                    body = "Обновлено пустых BPM и KEY из фалов CSV: $result",
                ),
            ),
        )
    }

    // Обновить пустые BPM и KEY из фалов LV
    @PostMapping("/utils/updatebpmandkeylv")
    @ResponseBody
    fun doUpdateBpmAndKeyLV() {
        val (resultSuccess, resultFailed) =
            updateBpmAndKeyLV(
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Обновление BPM и KEY из файлов LV",
                    body =
                        "Обновлено пустых BPM и KEY из файлов LV: $resultSuccess" +
                            if (resultFailed == 0) "" else ", Не удалось обновить файлов: $resultFailed",
                ),
            ),
        )
    }

    // Найти и пометить дубликаты песен автора
    @PostMapping("/utils/markdublicates")
    @ResponseBody
    fun doMarkDublicates(
        @RequestParam(required = true) author: String,
    ) {
        val result =
            findAndFillDublicates(author, database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Нахождение дубликатов",
                    body = "Найдено и обработано дубликатов: $result",
                ),
            ),
        )
    }

    // Разовый backfill персистентных флагов готовности плеера (deploy/karaoke-db/26_player_readiness_flags.sql)
    // для уже существующих песен — новые колонки создаются с DEFAULT false. author не передаётся
    // (или пустой) → обработка всех авторов (по образцу autoAssignOriginalAll ниже). Тяжёлая операция
    // (полный HealthReport-скан на каждую песню) — уходит в фоновый поток, итог приходит тостом по SSE.
    @PostMapping("/utils/recalcplayerreadiness")
    @ResponseBody
    fun doRecalcPlayerReadiness(
        @RequestParam(required = false) author: String? = null,
    ): Boolean {
        val authorFilter = author?.trim()?.takeIf { it.isNotEmpty() }
        // Одноразовый фоновый поток: соединение потока закрывается в `finally`
        // (BR-060, аудит #336) — иначе каждый клик по кнопке оставлял открытый канал к БД.
        startOneShotThread(WORKING_DATABASE, "recalc-player-readiness") {
            val scope = if (authorFilter != null) "автор «$authorFilter»" else "все авторы"
            println("Пересчёт готовности плеера ($scope): начало")
            // specs/100-fix-recalc-readiness-progress-resilience: без этого try/catch необработанное
            // исключение в этом потоке (например, из SNS.send) тихо убивает фоновый поток — ни строки
            // "завершено", ни тоста, ни ошибки в логе; администратор не может отличить "ещё считает"
            // от "давно упало".
            try {
                val result =
                    HealthReport.recalculatePlayerReadiness(
                        authorFilter,
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    )
                // BR-287 (аудит #336, пакет PKG-S3-26): успех и пропуски разделены —
                // раньше SSE всегда показывал «Проверено песен: <всего>», даже если
                // сотни песен упали.
                println(
                    "Пересчёт готовности плеера ($scope): завершено, проверено песен: " +
                        "${result.processed}, с ошибками: ${result.failed}",
                )
                SNS.send(
                    if (result.failed > 0) {
                        SseNotification.error(
                            Message(
                                type = "error",
                                head = "Пересчёт готовности плеера ($scope)",
                                body = "Проверено песен: ${result.processed}, с ошибками: ${result.failed}",
                            ),
                        )
                    } else {
                        SseNotification.message(
                            Message(
                                type = "info",
                                head = "Пересчёт готовности плеера ($scope)",
                                body = "Проверено песен: ${result.processed}",
                            ),
                        )
                    },
                )
            } catch (e: Throwable) {
                log.error("Пересчёт готовности плеера ($scope): аварийно прерван", e)
                try {
                    SNS.send(
                        SseNotification.error(
                            Message(
                                type = "error",
                                head = "Пересчёт готовности плеера ($scope)",
                                body = "Прервано ошибкой: ${e.message}",
                            ),
                        ),
                    )
                } catch (_: Exception) {
                }
            }
        }
        return true
    }

    // Разовый backfill флага «доступна для новости» (specs/101-song-news-flag, FR-012 spec.md) —
    // выставляет Song.newsAvailableAnnounced=true (через обычный saveToDb(), не raw SQL) для песен,
    // уже удовлетворяющих Song.isContentReady на момент включения фичи, БЕЗ создания новости — иначе
    // первая же обычная синхронизация такой песни создала бы новость «доступна» из ничего. Нужно
    // выполнить ОТДЕЛЬНО на LOCAL и на REMOTE (target) ДО очистки tbl_news/удаления
    // tbl_song_news_announced (см. quickstart.md, Шаг 0-1) — иначе серверное «до»-значение флага
    // останется false и следующая обычная синхронизация уже готовой песни создаст новость из ничего
    // (см. research.md фичи 101, п.3). Тяжёлая операция — уходит в фоновый поток, по образцу
    // doRecalcPlayerReadiness выше, итог приходит тостом по SSE.
    @PostMapping("/utils/backfillnewsavailable")
    @ResponseBody
    fun doBackfillNewsAvailable(
        @RequestParam(required = false) target: String? = null,
    ): Boolean {
        val database = if (target == "remote") Connection.remote() else Connection.local()
        // Одноразовый фоновый поток: соединение потока закрывается в `finally`
        // (BR-060, аудит #336).
        startOneShotThread(database, "backfill-news-available") {
            println("Backfill флага «доступна для новости» (${database.name}): начало")
            try {
                val result =
                    SongReleaseAnnouncementService.backfillNewsAvailableFlag(
                        database = database,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    )
                println("Backfill флага «доступна для новости» (${database.name}): завершено, затронуто песен: $result")
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Backfill флага «доступна» (${database.name})",
                            body = "Затронуто песен: $result",
                        ),
                    ),
                )
            } catch (e: Throwable) {
                log.error("Backfill флага «доступна для новости» (${database.name}): аварийно прерван", e)
                try {
                    SNS.send(
                        SseNotification.error(
                            Message(
                                type = "error",
                                head = "Backfill флага «доступна» (${database.name})",
                                body = "Прервано ошибкой: ${e.message}",
                            ),
                        ),
                    )
                } catch (_: Exception) {
                }
            }
        }
        return true
    }

    // Разовый backfill ПОЛНОГО complete-набора флагов публикации (specs/124-news-flags-backfill) —
    // проставляет готовым песням на LOCAL: newsAvailableAnnounced=true, newsPremiumPublishPending=false,
    // newsPremiumTelegramSent=true, newsPremiumVkSent=true, premiumAutoPublishState="COMPLETE",
    // premiumAutoPublishLastError="", premiumAttemptCount=0. Без этого первая же правка oldSong.saveToDb()
    // после развёртывания feature 122 триггерила бы в markNewsAvailableIfReady Block 2 переход
    // newsPremiumPublishPending false→true + state=RUNNING — а за ним PremiumAutoPublishScheduler
    // запустил бы автопубликацию в TG+VK для 15000 песен разом (лавина). Backfill явно помечает
    // «уже-опубликовано и завершено», минуя state=RUNNING. Действует только на LOCAL (target=remote
    // принимается для симметрии с соседним /backfillnewsavailable, но НЕ рекомендуется — флаги должны
    // приехать на PROD через обычный sync LOCAL→PROD с активным kill-switch'ом newsAutoPublishKillSwitch,
    // иначе синхронизация создаст лавину auto-новостей). `dryRun=true` → без записи, только отчёт.
    // Тяжёлая операция — уходит в фоновый поток, итог приходит тостом по SSE (с многострочным body).
    @PostMapping("/utils/backfillpublishflags")
    @ResponseBody
    fun doBackfillPublishFlags(
        @RequestParam(required = false) target: String? = null,
        @RequestParam(required = false, defaultValue = "false") dryRun: Boolean = false,
    ): Boolean {
        val database = if (target == "remote") Connection.remote() else Connection.local()
        // Одноразовый фоновый поток: соединение потока закрывается в `finally`
        // (BR-060, аудит #336).
        startOneShotThread(database, "backfill-publish-flags") {
            println("Backfill флагов публикации (${database.name}, dryRun=$dryRun): начало")
            try {
                val report =
                    SongReleaseAnnouncementService.backfillPublishFlags(
                        database = database,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                        dryRun = dryRun,
                    )
                println("Backfill флагов публикации (${database.name}, dryRun=$dryRun): ${report.toBody().replace("\n", " | ")}")
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Backfill флагов публикации (${database.name})",
                            body = report.toBody(),
                        ),
                    ),
                )
            } catch (e: Throwable) {
                log.error("Backfill флагов публикации (${database.name}, dryRun=$dryRun): аварийно прерван", e)
                try {
                    SNS.send(
                        SseNotification.error(
                            Message(
                                type = "error",
                                head = "Backfill флагов публикации (${database.name})",
                                body = "Прервано ошибкой: ${e.message}",
                            ),
                        ),
                    )
                } catch (_: Exception) {
                }
            }
        }
        return true
    }

    // Массовая очистка результатов поиска текста для уже готовых песен (статус ≥3) — backfill
    // для песен, ставших готовыми ДО появления автоочистки в Song.saveToDb() (см. HealthReport.kt,
    // specs/015-search-engine-selection). Тяжёлая операция — уходит в фоновый поток, по образцу
    // doRecalcPlayerReadiness выше, итог приходит тостом по SSE.
    @PostMapping("/utils/deletesearchresultsforreadysongs")
    @ResponseBody
    fun doDeleteSearchResultsForReadySongs(): Boolean {
        // Одноразовый фоновый поток: соединение потока закрывается в `finally`
        // (BR-060, аудит #336).
        startOneShotThread(WORKING_DATABASE, "delete-search-results-ready-songs") {
            runBackgroundReported("Удаление результатов поиска готовых песен") {
                println("Удаление результатов поиска готовых песен: начало")
                val result =
                    HealthReport.deleteSearchResultsForReadySongs(
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    )
                println("Удаление результатов поиска готовых песен: завершено, обработано песен: $result")
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Удаление результатов поиска готовых песен",
                            body = "Обработано песен: $result",
                        ),
                    ),
                )
            }
        }
        return true
    }

    // Удалить дубликаты
    @PostMapping("/utils/deldublicates")
    @ResponseBody
    fun doDelDublicates() {
        val result = delDublicates(database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Удаление дубликатов",
                    body = "Удалено дубликатов: $result",
                ),
            ),
        )
    }

    // Очистить информацию о пре-дубликатах
    @PostMapping("/utils/clearpredublicates")
    @ResponseBody
    fun doClearPreDublicates() {
        val result = clearPreDublicates(database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Очистка пре-дубликатов",
                    body = "Очищено пре-дубликатов: $result",
                ),
            ),
        )
    }

    // Выполнить Custom Function
    @PostMapping("/utils/customfunction")
    @ResponseBody
    fun doCustomFunction() {
        val result =
            customFunction(storageService = storageService, storageApiClient = storageApiClient, lyricsFinderService = lyricsFinderService)
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Custom Function",
                    body = "CustomFunction выполнена с результатом: «$result»",
                ),
            ),
        )
    }

    // specs/283-admin-find-parent: фоновый поиск ТОЛЬКО текстового родителя для песен одного автора
    // с root_id=0. Аналог doCustomFunction, но с фильтром по автору и без аудио-фазы.
    // Параметр crossAuthor управляет допустимостью подбора кандидата среди других авторов (default false).
    // Возвращает "OK" если запущено в фоне, "ALREADY_RUNNING" если уже идёт.
    @PostMapping("/utils/findparentforauthor")
    @ResponseBody
    fun doFindParentForAuthor(
        @RequestParam(required = true) author: String,
        @RequestParam(required = false, defaultValue = "false") crossAuthor: Boolean,
    ): String {
        val authorTrimmed = author.trim()
        if (authorTrimmed.isEmpty()) {
            throw IllegalArgumentException("author must not be blank")
        }
        return findParentForAuthor(
            author = authorTrimmed,
            crossAuthor = crossAuthor,
            storageService = storageService,
            storageApiClient = storageApiClient,
        )
    }

    // specs/283-admin-find-parent: фоновый поиск аудио-родителя (только в семье, по root_id транзитивно)
    // для песен одного автора с root_id <> 0. Аналог фазы 2 customFunction, но пакетно по одному автору
    // и без подмешивания кандидатов из searchSongsByNormalizedName.
    // Возвращает "OK" если запущено в фоне, "ALREADY_RUNNING" если уже идёт.
    @PostMapping("/utils/findaudioparentforauthor")
    @ResponseBody
    fun doFindAudioParentForAuthor(
        @RequestParam(required = true) author: String,
    ): String {
        val authorTrimmed = author.trim()
        if (authorTrimmed.isEmpty()) {
            throw IllegalArgumentException("author must not be blank")
        }
        return findAudioParentForAuthor(
            author = authorTrimmed,
            storageService = storageService,
            storageApiClient = storageApiClient,
        )
    }

    // specs/413-sync-audio-descendants (#141): массовая синхронизация аудио-потомков.
    // Перебирает всех потомков (audio_parent_id <> 0, id_status < 6), группирует по родителю
    // и обрабатывает каждого уникального родителя один раз (последовательно, в фоне).
    // Возвращает "OK" если запущено в фоне, "ALREADY_RUNNING" если проход уже идёт.
    // @see specs/413-sync-audio-descendants/contracts/http-endpoint-syncaudioparents.md
    @PostMapping("/utils/syncaudioparents")
    @ResponseBody
    fun doSyncAudioParents(): String = SyncAudioDescendants.syncAll()

    // specs/277-song-name-censored: фоновый реckan tbl_songs.song_name_censored по словарю «Censored».
    // Возвращает "OK" если запущено в фоне, "ALREADY_RUNNING" если уже идёт (см. Utils.rescanAllCensoredNames).
    @PostMapping("/utils/rescanallcensorednames")
    @ResponseBody
    fun doRescanAllCensoredNames(): String =
        rescanAllCensoredNames(
            storageService = storageService,
            storageApiClient = storageApiClient,
            lyricsFinderService = lyricsFinderService,
        )

    // Экспорт манифеста для дообучения forced-alignment модели (см. alignment-ml/, ExportAlignmentDataset.kt)
    @PostMapping("/utils/exportalignmentdataset")
    @ResponseBody
    fun doExportAlignmentDataset() {
        val result = exportAlignmentDataset(storageService = storageService, storageApiClient = storageApiClient)
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "Экспорт датасета для forced-alignment",
                    body = result,
                ),
            ),
        )
    }

    // Pass 435 (#159): backfill etag/size для строк кеша tbl_storage_metadata_cache
    // (exists=true, но etag/size пусты). Фон, прогресс в логах, итог — SSE.
    @PostMapping("/utils/backfillcacheetagsize")
    @ResponseBody
    fun doBackfillCacheEtagSize(): String =
        backfillCacheEtagSize(
            storageService = storageService,
            storageApiClient = storageApiClient,
            remoteBreaker = HealthReport.remoteStorageCircuitBreaker,
        )

    // Актуализация VKLinkPictureWeb
//    @PostMapping("/utils/actualizevklinkpictureweb")
//    @ResponseBody
//    fun doActualizeVKLinkPictureWeb() {
//        var cntSkip = 0
//        var cntDelete = 0
//        var cntCreate = 0
//
//        Song.loadListFromDb(database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient, withoutMarkersAndText = true).forEach { song ->
//            when (createVKLinkPictureWeb(song, false)) {
//                "delete" -> cntDelete++
//                "skip" -> cntSkip++
//                else -> cntCreate++
//            }
//        }
//
//        SNS.send(SseNotification.message(Message(
//            type = "info",
//            head = "Актуализация VKLinkPictureWeb",
//            body = "Актуализация VKLinkPictureWeb выполнена с результатом: создано картинок - $cntCreate, удалено картинок - $cntDelete, пропущено картинок - $cntSkip"
//        )))
//    }

//    @PostMapping("/utils/checklastalbumym")
//    @ResponseBody
//    fun doCheckLastAlbumYm() {
//        val result = checkLastAlbumYm()
//        SNS.send(SseNotification.message(Message(
//            type = "info",
//            head = "Поиск новых альбомов",
//            body = result
//        )))
//
//    }

    @PostMapping("/processes/deletedone")
    @ResponseBody
    fun doProcessDeleteDone() {
        KaraokeProcess.deleteDone(WORKING_DATABASE)
    }

    @PostMapping("/processes/workerstatus")
    @ResponseBody
    fun getProcessWorkerStatus(): Map<String, Any> =
        mapOf("isWork" to KaraokeProcessWorker.isWork, "stopAfterThreadIsDone" to KaraokeProcessWorker.stopAfterThreadIsDone)

    @PostMapping("/processes/workerstartstop")
    @ResponseBody
    fun getProcessWorkerStartStop() {
        if (KaraokeProcessWorker.isWork) {
            KaraokeProcessWorker.stop()
        } else {
            KaraokeProcessWorker.start(database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
        }
    }

    // Принудительная (жёсткая) остановка очереди — по двойному клику на задизейбленную кнопку старт/стоп
    // во время мягкого ожидания: убивает docker-контейнеры выполняющихся заданий, возвращает их в WAITING.
    @PostMapping("/processes/workerforcestop")
    @ResponseBody
    fun getProcessWorkerForceStop() {
        KaraokeProcessWorker.forceStop()
    }

    @GetMapping("/subscribe")
    fun subscribeSse(
        @RequestParam(required = false) tabId: String?,
        response: HttpServletResponse,
    ): SseEmitter {
        response.setHeader("Cache-Control", "no-store")
        response.setHeader("Cache-Control", "no-cache")
        response.setHeader("Content-Type", MediaType.TEXT_EVENT_STREAM_VALUE)
        response.setHeader("X-Accel-Buffering", "no")

        // Каждая вкладка браузера присылает свой tabId (см. getTabId() в webvue3/src/lib/utils.js) -
        // так у каждой вкладки своё независимое SSE-соединение и она получает все broadcast-события.
        // Fallback на случайный UUID - для старых клиентов без tabId в запросе.
        val realTabId = if (tabId.isNullOrBlank()) UUID.randomUUID().toString() else tabId

        return sseNotificationService.subscribe(1L, realTabId)
    }

    // Получаем properties
    @PostMapping("/properties/getproperties")
    @ResponseBody
    fun getProperties(): Map<String, Any> = mapOf("properties" to KaraokeProperties.getDTOs())

    /**
     * Список провайдеров DSH для секции «LLM» админки (specs/796-llm-provider-config,
     * KARAOKE-467; contracts/backend-api.md § 2). Фасад запрашивается НАЖИВУ (stateless,
     * БЕЗ кеша — FR-013): недоступность фасада — штатный сценарий ручного fallback,
     * эндпоинт всегда отвечает 200. Значения ключей провайдеров не возвращаются
     * (FR-004/SC-003: фасад отдаёт только keyConfigured-флаг). Сбой фасада попадает
     * в журнал бэкенда (SC-005: инциденты диагностируемы).
     *
     * @see knowledge/product/features/llm-provider-config.md
     */
    @GetMapping("/llm/providers")
    @ResponseBody
    fun getLlmProviders(): Map<String, Any?> {
        val facadeUrl = KaraokeProperties.getString("llmFacadeUrl").trim()
        val facadeToken = KaraokeProperties.getString("llmFacadeToken")

        var providers: List<Map<String, Any?>> = emptyList()
        var facadeError: String? = null
        if (facadeUrl.isEmpty()) {
            facadeError = "фасад не настроен:llmFacadeUrl пуст — пресет DSH недоступен, работает ручной fallback (lmStudioUrl)"
        } else {
            try {
                val client =
                    OkHttpClient
                        .Builder()
                        .connectTimeout(5, TimeUnit.SECONDS)
                        .readTimeout(5, TimeUnit.SECONDS)
                        .callTimeout(5, TimeUnit.SECONDS)
                        .build()
                val requestBuilder = Request.Builder().url(facadeUrl.trimEnd('/') + "/models")
                if (facadeToken.isNotBlank()) {
                    requestBuilder.addHeader("X-Facade-Token", facadeToken)
                }
                val bodyString =
                    client.newCall(requestBuilder.build()).execute().use { response ->
                        if (!response.isSuccessful) {
                            throw IllegalStateException("фасад ответил HTTP ${response.code}")
                        }
                        response.body?.string() ?: throw IllegalStateException("пустое тело ответа фасада")
                    }
                val parsed = lenientJson.decodeFromString(LlmFacadeModelsResponseDto.serializer(), bodyString)
                providers =
                    parsed.providers.map { p ->
                        mapOf(
                            "key" to p.key,
                            "displayName" to p.displayName,
                            "protocol" to p.protocol,
                            "baseURL" to p.baseURL,
                            "keyConfigured" to p.keyConfigured,
                            "models" to
                                p.models.map { m ->
                                    mapOf(
                                        "id" to m.id,
                                        "name" to m.name,
                                        "contextWindow" to m.contextWindow,
                                        "maxTokens" to m.maxTokens,
                                        "input" to m.input,
                                    )
                                },
                        )
                    }
            } catch (e: Exception) {
                facadeError = "фасад недоступен: ${e.message ?: e.javaClass.simpleName}"
                log.warn("LLM-фасад недоступен ({}): {}", facadeUrl, facadeError)
            }
        }

        val current: Map<String, Any?> =
            mapOf(
                "llmProvider" to KaraokeProperties.getString("llmProvider"),
                "llmModel" to KaraokeProperties.getString("llmModel"),
            )
        val fallbackConfigured = KaraokeProperties.getString("lmStudioUrl").isNotBlank()

        val facadePayload: Map<String, Any?> =
            mapOf(
                "available" to (facadeError == null),
                "providers" to providers,
                "error" to facadeError,
            )
        val response: Map<String, Any?> =
            mapOf(
                "facade" to facadePayload,
                "current" to current,
                "fallbackConfigured" to fallbackConfigured,
            )
        return response
    }

    // specs/316-search-timeout-configurable (R-008, FR-002/FR-004): read/write таймаута
    // для UI-диалога. Значение живёт в KaraokeProperties (backend), НЕ в web-storage.
    @GetMapping("/lyrics-search-timeout")
    @ResponseBody
    fun getLyricsSearchTimeout(): Map<String, Int> {
        val value = Karaoke.lyricsSearchTimeoutSeconds
        return mapOf("value" to value)
    }

    @PostMapping("/lyrics-search-timeout")
    @ResponseBody
    fun setLyricsSearchTimeout(@RequestParam("value") value: Int): Map<String, Any> {
        val validated = if (value >= 1) value else 10
        KaraokeProperties.set("lyricsSearchTimeoutSeconds", validated)
        return mapOf("status" to "ok", "value" to validated)
    }

    // Получаем property
    @PostMapping("/properties/getproperty")
    @ResponseBody
    fun getProperty(
        @RequestParam key: String,
    ): Map<String, Any> = mapOf("property" to KaraokeProperties.getDTO(key))

    // Изменяем property
    @PostMapping("/properties/setproperty")
    @ResponseBody
    fun setProperty(
        @RequestParam key: String,
        @RequestParam stringValue: String,
    ): ResponseEntity<Map<String, Any>> {
        // specs/358-rows-per-page FR-006: серверная валидация диапазона 1..1000
        // для ключей с шаблоном `ui.*.rows_per_page` (UI-настройка количества строк
        // в admin-таблицах webvue3).
        if (key.startsWith("ui.") && key.endsWith(".rows_per_page")) {
            val parsed = stringValue.toIntOrNull()
            if (parsed == null || parsed < 1 || parsed > 1000) {
                return ResponseEntity
                    .status(400)
                    .body(mapOf("error" to "value must be integer in 1..1000"))
            }
        }
        // BR-245: значение разбирается по ТИПУ свойства. Нечисло для числового
        // свойства — 400 с причиной (было 500 из NumberFormatException), опечатка
        // в boolean больше не превращается молча в `false`, а неизвестный ключ —
        // 404 вместо тихого no-op (было 200 + «установлено», хотя ничего не
        // менялось).
        // BR-249: неудачная запись файла — 5xx, а не 200 (значение осталось бы
        // только в памяти и исчезло при рестарте).
        val saved =
            try {
                KaraokeProperties.setFromString(key, stringValue)
            } catch (e: KaraokePropertyValueException) {
                return ResponseEntity
                    .status(400)
                    .body(
                        mapOf(
                            "error" to (e.message ?: "неверное значение свойства"),
                            "key" to e.key,
                            "expectedType" to e.expectedType,
                        ),
                    )
            } catch (e: KaraokePropertyUnknownKeyException) {
                return ResponseEntity
                    .status(404)
                    .body(mapOf("error" to (e.message ?: "неизвестное свойство"), "key" to e.key))
            }
        if (!saved) {
            return ResponseEntity
                .status(500)
                .body(mapOf("error" to "Не удалось сохранить свойство «$key» на диск", "key" to key))
        }
        if (key == "resourceLimitsEnabled" || key.startsWith("cpuLimitPercent")) {
            applyLiveCpuLimitToRunningProcesses()
        }
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "SET PROPERTY",
                    body = "Свойство «$key» установлено в значение «$stringValue»",
                ),
            ),
        )
        return ResponseEntity.ok(getProperty(key))
    }

    // Изменяем property к значению по умолчанию
    @PostMapping("/properties/setpropertydefault")
    @ResponseBody
    fun setPropertyDefault(
        @RequestParam key: String,
    ) {
        KaraokeProperties.setDefault(key)
        SNS.send(
            SseNotification.message(
                Message(
                    type = "info",
                    head = "SET PROPERTY",
                    body = "Свойство «$key» установлено в значение по умолчанию",
                ),
            ),
        )
    }

    @PostMapping("/propertiesdigests")
    @ResponseBody
    fun apisPropertiesDigest(
        @RequestParam(required = false) filterKey: String?,
        @RequestParam(required = false) filterValue: String?,
        @RequestParam(required = false) filterDefaultValue: String?,
        @RequestParam(required = false) filterDescription: String?,
        @RequestParam(required = false) filterType: String?,
    ): Map<String, Any> {
        val args: MutableMap<String, String> = mutableMapOf()
        filterKey?.let { if (filterKey != "") args["key"] = filterKey }
        filterValue?.let { if (filterValue != "") args["value"] = filterValue }
        filterDefaultValue?.let { if (filterDefaultValue != "") args["default_value"] = filterDefaultValue }
        filterDescription?.let { if (filterDescription != "") args["description"] = filterDescription }
        filterType?.let { if (filterType != "") args["type"] = filterType }

        return mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "propertiesDigests" to KaraokeProperties.loadList(args),
            "types" to KaraokeProperties.types(),
        )
    }

    @PostMapping("/authors/updateauthor")
    @ResponseBody
    fun apisUpdateAuthor(
        @RequestParam(required = true) id: Long,
        // BR-367/BR-377 (аудит #336, пакет PKG-S3-31): контракт — ЧАСТИЧНОЕ обновление.
        // Обязателен только `id`; каждый переданный параметр применяется, неприсланные
        // поля сохраняют прежние значения. Раньше всё, кроме `id`, было `required = true`,
        // поэтому клиент, шлющий только изменённые поля (diff — BR-377), получал
        // HTTP 400 MissingServletRequestParameterException на каждом таком сохранении.
        // Инвариант «не перезаписывать чужие изменения» (knowledge:
        // knowledge/system/frontend/webvue3-audit-invariants.md, § 9) требует именно
        // частичного обновления, поэтому опциональность — контракт, а не послабление.
        @RequestParam(required = false) author: String?,
        @RequestParam(required = false) ymId: String?,
        @RequestParam(required = false) vkId: String?,
        @RequestParam(required = false) lastAlbumYm: String?,
        @RequestParam(required = false) lastAlbumVk: String?,
        @RequestParam(required = false) lastAlbumProcessed: String?,
        @RequestParam(required = false) watched: Boolean?,
        @RequestParam(required = false) skip: Boolean?,
        @RequestParam(required = false) aliases: String?,
        @RequestParam(required = false) isSpecialOrder: Boolean?,
        @RequestParam(required = false) description: String?,
        @RequestParam(required = false) shortDescription: String?,
        @RequestParam(required = false) warning: String?,
        // specs/307-special-authors-zakroma-order: sortOrder (явный порядок в сетке Закромов).
        // По аналогии с другими optional-полями: nullable, чтобы фронт мог не передавать
        // параметр при редактировании других полей (обратная совместимость со старыми клиентами).
        @RequestParam(required = false) sortOrder: Int?,
    ): Long {
        Author
            .getAuthorById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let {
                // KARAOKE-428: ключ обложки автора — `$автор/$автор.author.png`.
                // Смена имени меняет ключ — прежние ключи снимаем ДО изменения.
                val oldAuthorName = it.author
                author?.let { v -> it.author = v }
                ymId?.let { v -> it.ymId = v }
                vkId?.let { v -> it.vkId = v }
                lastAlbumYm?.let { v -> it.lastAlbumYm = v }
                lastAlbumVk?.let { v -> it.lastAlbumVk = v }
                lastAlbumProcessed?.let { v -> it.lastAlbumProcessed = v }
                watched?.let { v -> it.watched = v }
                skip?.let { v -> it.skip = v }
                aliases?.let { a -> it.aliases = a }
                isSpecialOrder?.let { v -> it.isSpecialOrder = v }
                description?.let { v -> it.description = v }
                shortDescription?.let { v -> it.shortDescription = v }
                warning?.let { v -> it.warning = v }
                // specs/307-special-authors-zakroma-order: sortOrder — целое число, опционально
                // отрицательное. Если фронт не передал параметр — оставляем прежнее значение.
                sortOrder?.let { v -> it.sortOrder = v }
                it.save()
                if (!oldAuthorName.isNullOrBlank() && it.author != oldAuthorName) {
                    StorageObjectMigration.moveAll(
                        oldKeys = Pictures.authorCoverKeys(oldAuthorName),
                        newKeys = Pictures.authorCoverKeys(it.author),
                        description = "обложка автора «${it.author}»",
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    )
                }
                return id
            }
        return 0L
    }

    /**
     * Создать картинку автора из локального `LogoAuthor.png`, если записи в `tbl_pictures` ещё нет.
     *
     * Нужно для авторов, импортированных без картинки: клик по пустой ячейке в таблице
     * авторов больше не отправляет `/api/picture?id=0`, а сначала досоздаёт запись.
     */
    @PostMapping("/authors/ensurepicture")
    @ResponseBody
    fun apisEnsureAuthorPicture(
        @RequestParam(required = true) authorId: Long,
    ): ResponseEntity<Map<String, Any?>> {
        val author =
            Author.getAuthorById(
                id = authorId,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
                ?: return ResponseEntity
                    .status(404)
                    .body(mapOf("ok" to false, "error" to "author_not_found", "message" to "Автор не найден."))
        val song =
            Song
                .loadListFromDb(
                    args = mapOf("author" to author.author, "limit" to "1"),
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    withoutMarkersAndText = true,
                ).firstOrNull()
                ?: return ResponseEntity
                    .status(404)
                    .body(
                        mapOf(
                            "ok" to false,
                            "error" to "author_songs_not_found",
                            "message" to "У автора нет песен — картинку создать не из чего.",
                        ),
                    )
        val picture =
            try {
                song.ensurePictureAuthor()
            } catch (e: Exception) {
                return ResponseEntity
                    .status(500)
                    .body(
                        mapOf(
                            "ok" to false,
                            "error" to "picture_create_error",
                            "message" to "Не удалось создать картинку автора: ${e.message ?: e.javaClass.simpleName}",
                        ),
                    )
            } ?: return ResponseEntity
                .status(404)
                .body(
                    mapOf(
                        "ok" to false,
                        "error" to "picture_not_created",
                        "message" to "Не удалось создать картинку автора: нет файла LogoAuthor.png или он не является изображением.",
                    ),
                )
        return ResponseEntity.ok(
            mapOf(
                "ok" to true,
                "pictureId" to picture.id,
                "picture" to picture.toDTO(),
            ),
        )
    }

    @PostMapping("/authors/authorsdigests")
    @ResponseBody
    fun apisAuthorsDigest(
        @RequestParam(required = false) filterId: String?,
        @RequestParam(required = false) filterAuthor: String?,
        @RequestParam(required = false) filterYmId: String?,
        @RequestParam(required = false) filterVkId: String?,
        @RequestParam(required = false) filterLastAlbumYm: String?,
        @RequestParam(required = false) filterLastAlbumVk: String?,
        @RequestParam(required = false) filterLastAlbumProcessed: String?,
        @RequestParam(required = false) filterWatched: String?,
        @RequestParam(required = false) filterHaveNewAlbum: String?,
        @RequestParam(required = false) filterSkip: String?,
    ): Map<String, Any> {
        val args: MutableMap<String, String> = mutableMapOf()
        filterId?.let { if (filterId != "") args["id"] = filterId }
        filterAuthor?.let { if (filterAuthor != "") args["author"] = filterAuthor }
        filterYmId?.let { if (filterYmId != "") args["ym_id"] = filterYmId }
        filterVkId?.let { if (filterVkId != "") args["vk_id"] = filterVkId }
        filterLastAlbumYm?.let { if (filterLastAlbumYm != "") args["last_album_ym"] = filterLastAlbumYm }
        filterLastAlbumVk?.let { if (filterLastAlbumVk != "") args["last_album_vk"] = filterLastAlbumVk }
        filterLastAlbumProcessed?.let { if (filterLastAlbumProcessed != "") args["last_album_processed"] = filterLastAlbumProcessed }
        filterWatched?.let { if (filterWatched != "") args["watched"] = filterWatched }
        filterHaveNewAlbum?.let { if (filterHaveNewAlbum != "") args["haveNewAlbum"] = filterHaveNewAlbum }
        filterSkip?.let { if (filterSkip != "") args["skip"] = filterSkip }
        val authorsList =
            Author
                .loadList(
                    whereArgs = args,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    ignoreUseInList = true,
                ).let { authors ->
                    // BR-186 (аудит #336, пакет `PKG-S3-24`): картинки всех авторов
                    // читаются ОДНИМ запросом (`WHERE picture_name IN (…)`), а не
                    // отдельным SELECT'ом на каждого автора (был N+1).
                    Author.toDTOsWithPictures(
                        authors = authors,
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    )
                }.sorted()

        return mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "authorsDigests" to authorsList,
        )
    }

    /**
     * Количество авторов с `haveNewAlbum = true` — бейдж пункта меню «Авторы» в webvue3
     * (App.vue → polling `loadAuthorsWithNewAlbumCount` каждые 20 сек).
     *
     * Использует `Author.countWithNewAlbum` (raw `SELECT COUNT(*)` по `tbl_authors`) — см. спеку.
     * Возвращает plain `int` (как `/api/songeditor/submittedcount` и `/api/chat/unreadcount`).
     *
     * @see specs/176-authors-new-albums-badge/contracts/api-authors-withnewalbumcount.md
     */
    @PostMapping("/authors/withnewalbumcount")
    @ResponseBody
    fun apisAuthorsWithNewAlbumCount(): Int = Author.countWithNewAlbum(WORKING_DATABASE)

    @PostMapping("/albums/albumsdigests")
    @ResponseBody
    fun apisAlbumsDigest(
        @RequestParam(required = false) filterId: String?,
        @RequestParam(required = false) filterAuthorId: String?,
        @RequestParam(required = false) filterAuthorName: String?,
        @RequestParam(required = false) filterYear: String?,
        @RequestParam(required = false) filterName: String?,
        @RequestParam(required = false) filterAlbumType: String?,
        @RequestParam(required = false) filterSongsCountMin: String?,
    ): Map<String, Any> {
        val args: MutableMap<String, String> = mutableMapOf()
        filterId?.let { if (filterId != "") args["id"] = filterId }
        filterAuthorId?.let { if (filterAuthorId != "") args["author_id"] = filterAuthorId }
        // Автор фильтруется по точному имени (как и в Author.getWhereList) — при отсутствии
        // совпадения форсируем заведомо пустой результат, а не игнорируем фильтр молча.
        filterAuthorName?.let {
            if (it != "") {
                val author = Author.getAuthorByName(it, WORKING_DATABASE, storageService, storageApiClient)
                args["author_id"] = author?.id?.toString() ?: "-1"
            }
        }
        filterYear?.let { if (filterYear != "") args["year"] = filterYear }
        // Частичный поиск (LOWER(name) LIKE) — не точное совпадение, см. Album.getWhereList.
        filterName?.let { if (filterName != "") args["name_search"] = filterName }
        filterAlbumType?.let { if (filterAlbumType != "") args["album_type"] = filterAlbumType }
        // Минимальное число песен в альбоме. Считаем в Kotlin ПОСЛЕ batch-подсчёта
        // (см. Album.countSongsByAlbumIds) — subquery HAVING в WHERE тут не нужен, фильтр
        // работает в связке с другими и резко сужает выборку уже на клиенте.
        val minSongsCount = filterSongsCountMin?.takeIf { it.isNotBlank() }?.toIntOrNull() ?: 0
        val albums =
            Album
                .loadList(
                    whereArgs = args,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    ignoreUseInList = true,
                )
        // Батч-подсчёт песен по альбомам одним SQL-запросом (см. Album.countSongsByAlbumIds).
        // Без N+1 на 5000+ альбомах. Альбомы без песен в map не попадут — дефолтим на 0.
        val songsCountByAlbumId =
            Album.countSongsByAlbumIds(albums.map { it.id }, WORKING_DATABASE)
        // Album.toDigestDTOs — пакетная версия toDTO() (батчит автора/картинки), не .map{it.toDTO()}
        // по одному альбому — иначе N+1 на 2000+ альбомах (см. KDoc Album.toDigestDTOs).
        val albumsList =
            Album
                .toDigestDTOs(albums, WORKING_DATABASE, storageService, storageApiClient)
                .map { it.copy(songsCount = songsCountByAlbumId[it.id] ?: 0) }
                .filter { minSongsCount <= 0 || it.songsCount >= minSongsCount }
                .sorted()

        return mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "albumsDigests" to albumsList,
        )
    }

    /**
     * Облегчённая версия [apisAlbumsDigest] — без автора/картинок/счётчика песен (без единого
     * дополнительного запроса сверх основного списка альбомов, см. [Album.toLiteDTOs]).
     * Используется пикером «Альбом (ссылка)» в `SongEdit.vue` — там нужны только id/authorId/
     * year/name, чтобы отфильтровать альбомы по автору песни на клиенте и подписать `<option>`;
     * загрузка полного [apisAlbumsDigest] (нужен таблице "Альбомы" — там реально нужны 2 картинки
     * на строку) для этого избыточна.
     *
     * @see archive/docs/features/dual-db-sync.md
     */
    @PostMapping("/albums/albumsdigestslite")
    @ResponseBody
    fun apisAlbumsDigestLite(): Map<String, Any> {
        val albums =
            Album.loadList(
                whereArgs = emptyMap(),
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
                ignoreUseInList = true,
            )
        return mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "albumsDigests" to Album.toLiteDTOs(albums).sorted(),
        )
    }

    /**
     * Возвращает id «репрезентативной» песни альбома для контекста [AlbumCoverModal] (модалка
     * обложки альбома, вызываемая из `webvue3/src/components/Albums/AlbumsTable.vue` по клику
     * на preview `(альбом)` или на название альбома). Модалка привязана к конкретной песне
     * через `currentSongId` — ей нужен `Song.rootFolder` для чтения/записи `LogoAlbum.png`
     * и `Song.album`/`Song.author` для дефолтного поискового запроса.
     *
     * Поиск: `MIN(id)` среди песен альбома (единственный стабильный критерий — в `tbl_songs`
     * нет колонки `first_song_in_album`, см. KDoc [Album.getFirstSongId]). Если у альбома нет
     * ни одной песни — возвращает `0L` (UI должен блокировать клик в этом случае — см.
     * `AlbumsTable.vue::canEditCover`).
     *
     * Не участвует в LOCAL↔SERVER sync (read-only lookup, не меняет данные).
     *
     * @return id песни альбома или `0L`, если у альбома нет песен
     * @see specs/014-album-cell-album-cover-modal/contracts/api.md
     */
    @PostMapping("/albums/firstsongid")
    @ResponseBody
    fun apisGetFirstSongIdByAlbumId(
        @RequestParam(required = true) albumId: Long,
    ): Long = Album.getFirstSongId(albumId, WORKING_DATABASE) ?: 0L

    @PostMapping("/albums/createalbum")
    @ResponseBody
    fun apisCreateAlbum(
        @RequestParam(required = true) authorId: Long,
        @RequestParam(required = true) year: Int,
        @RequestParam(required = true) name: String,
        @RequestParam(required = false) albumType: String?,
        @RequestParam(required = false) sortOrder: Int?,
        @RequestParam(required = false) description: String?,
        @RequestParam(required = false) shortDescription: String?,
        @RequestParam(required = false) warning: String?,
    ): Long {
        val newAlbum = Album(database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
        newAlbum.authorId = authorId
        newAlbum.year = year
        newAlbum.name = name
        albumType?.let { newAlbum.albumType = it }
        sortOrder?.let { newAlbum.sortOrder = it }
        description?.let { newAlbum.description = it }
        shortDescription?.let { newAlbum.shortDescription = it }
        warning?.let { newAlbum.warning = it }
        return Album.createNewAlbum(newAlbum, WORKING_DATABASE)?.id ?: 0L
    }

    @PostMapping("/albums/updatealbum")
    @ResponseBody
    fun apisUpdateAlbum(
        @RequestParam(required = true) id: Long,
        @RequestParam(required = true) authorId: Long,
        @RequestParam(required = true) year: Int,
        @RequestParam(required = true) name: String,
        @RequestParam(required = true) albumType: String,
        @RequestParam(required = true) sortOrder: Int,
        @RequestParam(required = false) description: String?,
        @RequestParam(required = false) shortDescription: String?,
        @RequestParam(required = false) warning: String?,
    ): Long {
        val albumBefore =
            Album
                .getAlbumById(
                    id = id,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                ) ?: return 0L

        // KARAOKE-428: ключ обложки альбома — `$автор/$год - $альбом/$автор - $год - $альбом.album.png`.
        // Смена имени, автора или года альбома меняет ключ, и обложка оставалась под старым
        // путём. Прежние ключи снимаем ДО изменения, новые — ПОСЛЕ.
        val oldAuthorName =
            Author
                .getAuthorById(
                    id = albumBefore.authorId,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )?.author
        val oldCoverKeys =
            if (oldAuthorName.isNullOrBlank()) {
                emptyList()
            } else {
                Pictures.albumCoverKeys(oldAuthorName, albumBefore.year, albumBefore.name)
            }

        albumBefore.authorId = authorId
        albumBefore.year = year
        albumBefore.name = name
        albumBefore.albumType = albumType
        albumBefore.sortOrder = sortOrder
        description?.let { v -> albumBefore.description = v }
        shortDescription?.let { v -> albumBefore.shortDescription = v }
        warning?.let { v -> albumBefore.warning = v }
        albumBefore.save()

        if (oldCoverKeys.isNotEmpty()) {
            val newAuthorName =
                Author
                    .getAuthorById(
                        id = authorId,
                        database = WORKING_DATABASE,
                        storageService = storageService,
                        storageApiClient = storageApiClient,
                    )?.author
            if (!newAuthorName.isNullOrBlank()) {
                StorageObjectMigration.moveAll(
                    oldKeys = oldCoverKeys,
                    newKeys = Pictures.albumCoverKeys(newAuthorName, year, name),
                    description = "обложка альбома «$name»",
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            }
        }
        return id
    }

    @PostMapping("/albums/deletealbum")
    @ResponseBody
    fun apisDeleteAlbum(
        @RequestParam(required = true) id: Long,
    ): ResponseEntity<Map<String, Any?>> {
        if (!songDeleteEnabled()) return songDeleteDisabledResponse()
        return when (val outcome = SongDeletionService().deleteAlbum(id, initiator = "admin")) {
            is SongDeletionService.AlbumOutcome.Deleted ->
                ResponseEntity.ok(
                    mapOf(
                        "ok" to true,
                        "status" to "deleted",
                        "albumId" to outcome.albumId,
                        "deletedSongs" to outcome.deletedSongs,
                        "message" to "Альбом и его песни удалены",
                    ),
                )
            is SongDeletionService.AlbumOutcome.NotFound ->
                ResponseEntity
                    .status(404)
                    .body(mapOf("ok" to false, "error" to "album_not_found", "message" to "Альбом не найден."))
            is SongDeletionService.AlbumOutcome.Blocked ->
                ResponseEntity
                    .status(409)
                    .body(
                        mapOf(
                            "ok" to false,
                            "error" to outcome.reason,
                            "songId" to outcome.songId,
                            "message" to outcome.message,
                        ),
                    )
            is SongDeletionService.AlbumOutcome.DbError ->
                ResponseEntity
                    .status(500)
                    .body(
                        mapOf(
                            "ok" to false,
                            "error" to "db_error",
                            "deletedSongs" to outcome.deletedSongs,
                            "message" to outcome.message,
                        ),
                    )
        }
    }

    // Переупорядочивание альбомов автора (drag-and-drop в webvue3, модалка "Альбомы автора").
    // ids — все альбомы автора в желаемом порядке отображения, sortOrder = их индекс в списке.
    @PostMapping("/albums/reorderalbums")
    @ResponseBody
    fun apisReorderAlbums(
        @RequestParam ids: List<Long>,
    ): Boolean {
        Album.reorderAlbums(
            orderedIds = ids,
            database = WORKING_DATABASE,
            storageService = storageService,
            storageApiClient = storageApiClient,
        )
        return true
    }

    @PostMapping("/songs/coauthors/list")
    @ResponseBody
    fun apisSongCoAuthorsList(
        @RequestParam(required = true) songId: Long,
    ): Map<String, Any> {
        val coAuthorAuthorIds =
            SongCoAuthor
                .getCoAuthorsBySongId(
                    songId = songId,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                ).map { it.authorId }
        val coAuthors =
            Author
                .getAuthorsByIds(
                    ids = coAuthorAuthorIds,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                ).values
                .map { it.toDTO() }
        return mapOf("coAuthors" to coAuthors)
    }

    // FR-009/FR-011 (specs/011-album-song-rename): произвольное число соавторов песни, отдельно
    // от главного автора (Song.author, свободный текст) — не влияет на группировку/URL/альбом.
    @PostMapping("/songs/coauthors/add")
    @ResponseBody
    fun apisSongCoAuthorsAdd(
        @RequestParam(required = true) songId: Long,
        @RequestParam(required = true) authorId: Long,
    ): Boolean {
        val song =
            Song.loadFromDbById(
                songId,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return false
        val author =
            Author.getAuthorById(authorId, WORKING_DATABASE, storageService, storageApiClient) ?: return false
        // Edge case (spec.md): соавтор не должен дублировать уже указанного главного автора песни.
        if (author.author.equals(song.author, ignoreCase = true)) return false
        val alreadyExists =
            SongCoAuthor
                .getCoAuthorsBySongId(songId, WORKING_DATABASE, storageService, storageApiClient)
                .any { it.authorId == authorId }
        if (alreadyExists) return true
        val newCoAuthor =
            SongCoAuthor(database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
        newCoAuthor.songId = songId
        newCoAuthor.authorId = authorId
        return SongCoAuthor.createNew(newCoAuthor, WORKING_DATABASE) != null
    }

    @PostMapping("/songs/coauthors/remove")
    @ResponseBody
    fun apisSongCoAuthorsRemove(
        @RequestParam(required = true) songId: Long,
        @RequestParam(required = true) authorId: Long,
    ): Boolean {
        val toDelete =
            SongCoAuthor
                .getCoAuthorsBySongId(songId, WORKING_DATABASE, storageService, storageApiClient)
                .firstOrNull { it.authorId == authorId } ?: return false
        return SongCoAuthor.delete(id = toDelete.id, database = WORKING_DATABASE)
    }

    // Одноразовый бэкфилл Album из song_author/song_year/song_album существующих песен
    // (specs/011-album-song-rename, FR-005/SC-003). Безопасно перезапускать — идемпотентно
    // (обрабатывает только album_id IS NULL).
    @PostMapping("/utils/backfillalbumsfromsongs")
    @ResponseBody
    fun doBackfillAlbumsFromSongs(): Boolean {
        // Одноразовый фоновый поток: соединение потока закрывается в `finally`
        // (BR-060, аудит #336).
        startOneShotThread(WORKING_DATABASE, "backfill-albums-from-songs") {
            runBackgroundReported("Бэкфилл альбомов из песен") {
                println("Бэкфилл альбомов из песен: начало")
                val result = AlbumBackfill.run(database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                println("Бэкфилл альбомов из песен: завершено — $result")
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Бэкфилл альбомов из песен",
                            body =
                                "Групп обработано: ${result.groupsProcessed}, альбомов создано: ${result.albumsCreated}, " +
                                    "переиспользовано: ${result.albumsReused}, песен привязано: ${result.songsLinked}",
                        ),
                    ),
                )
            }
        }
        return true
    }

    // Одноразовая миграция sortOrder альбомов с "внутри (автор,год)" на сквозной по автору
    // (см. Album.normalizeSortOrderAcrossYears). Безопасно перезапускать — идемпотентно.
    @PostMapping("/utils/normalizealbumsortorder")
    @ResponseBody
    fun doNormalizeAlbumSortOrder(): Boolean {
        // Одноразовый фоновый поток: соединение потока закрывается в `finally`
        // (BR-060, аудит #336).
        startOneShotThread(WORKING_DATABASE, "normalize-album-sort-order") {
            runBackgroundReported("Нормализация порядка альбомов") {
                println("Нормализация sortOrder альбомов: начало")
                val updated = Album.normalizeSortOrderAcrossYears(database = WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                println("Нормализация sortOrder альбомов: завершено — обновлено $updated")
                SNS.send(
                    SseNotification.message(
                        Message(
                            type = "info",
                            head = "Нормализация порядка альбомов",
                            body = "Обновлено записей: $updated",
                        ),
                    ),
                )
            }
        }
        return true
    }

    data class FileDTO(
        val name: String,
        val path: String,
        val extension: String,
        val nameWithoutExtension: String,
        val parent: String,
        val length: Long,
        val isDirectory: Boolean,
    ) : Comparable<FileDTO> {
        override fun compareTo(other: FileDTO): Int {
            var result = other.isDirectory.compareTo(isDirectory)
            if (result != 0) return result
            result = name.compareTo(other.name)
            if (result != 0) return result
            return path.compareTo(other.path)
        }
    }

    @PostMapping("/files")
    @ResponseBody
    fun getFiles(
        @RequestParam path: String,
        @RequestParam(required = false) extensions: String?,
    ): ResponseEntity<List<FileDTO>> {
        // BR-070 (аудит #336, пакет PKG-S3-22): раньше несуществующий путь (опечатка в
        // файловом диалоге) МОЛЧА подменялся на `/`, и админ видел листинг корня ФС как
        // «содержимое папки» — и мог выбрать чужой каталог для импорта/копирования.
        // Теперь явная ошибка клиента; листинг корня — только при пустом `path`.
        val requested = path.trim()
        val directory = if (requested.isEmpty()) File("/") else File(requested)
        if (!directory.exists()) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND, "Путь не найден: ${directory.path}")
        }
        if (!directory.isDirectory) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Это не каталог: ${directory.path}")
        }

        val files =
            directory
                .listFiles()
                ?.mapNotNull { file ->
                    val needToAdd =
                        file.isDirectory ||
                            (extensions.isNullOrBlank() || file.extension.lowercase() in extensions.split(";").map { it.lowercase() })
                    if (needToAdd) {
                        FileDTO(
                            name = file.name,
                            path = file.absolutePath,
                            extension = file.extension,
                            nameWithoutExtension = file.nameWithoutExtension,
                            parent = file.parent,
                            length = file.length(),
                            isDirectory = file.isDirectory,
                        )
                    } else {
                        null
                    }
                }?.sorted() ?: emptyList()
        return ResponseEntity.ok(files)
    }

    @PostMapping("/pictures/updatepicture")
    @ResponseBody
    fun apisUpdatePicture(
        @RequestParam(required = true) id: Long,
        @RequestParam(required = false) name: String?,
        @RequestParam(required = false) full: String?,
        @RequestParam(required = false) @Suppress("unused") preview: String?,
    ): Long {
        Pictures
            .getPictureById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { pic ->
                name?.let { pic.name = it }
                full?.let { pic.full = it }
//            preview?.let { pic.preview = it }
                pic.save()
                return id
            }
        return 0L
    }

    @PostMapping("/pictures/picturesdigests")
    @ResponseBody
    fun apisPicturesDigest(
        @RequestParam(required = false) filterId: String?,
        @RequestParam(required = false) filterName: String?,
    ): Map<String, Any> {
        val args: MutableMap<String, String> = mutableMapOf()
        filterId?.let { if (filterId != "") args["id"] = filterId }
        filterName?.let { if (filterName != "") args["picture_name"] = filterName }
        val picturesDigests =
            Pictures
                .loadList(
                    whereArgs = args,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    ignoreUseInList = false,
                ).map {
                    it.toDTO()
                }
        return mapOf(
            "workInContainer" to APP_WORK_IN_CONTAINER,
            "picturesDigests" to picturesDigests,
        )
    }

    @PostMapping("/picture")
    @ResponseBody
    fun apisPicture(
        @RequestParam id: String,
    ): ResponseEntity<Any> {
        val pictureId = id.trim().toLongOrNull()
        if (pictureId == null || pictureId <= 0L) {
            return ResponseEntity
                .status(404)
                .body(mapOf("ok" to false, "error" to "picture_not_found", "message" to "Картинка не найдена."))
        }
        val picture =
            Pictures.getPictureById(
                id = pictureId,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        return picture?.let { ResponseEntity.ok(it.toDTO()) }
            ?: ResponseEntity
                .status(404)
                .body(mapOf("ok" to false, "error" to "picture_not_found", "message" to "Картинка не найдена."))
    }

    @PostMapping("/picture/delete")
    @ResponseBody
    fun doDeletePicture(
        @RequestParam id: Long,
    ) {
        Pictures.delete(id = id, database = WORKING_DATABASE)
    }

    @PostMapping("/picture/savetodisk")
    @ResponseBody
    fun doSavePictureToDisk(
        @RequestParam id: Long,
    ) {
        Pictures
            .getPictureById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.saveToDisk()
    }

    @PostMapping("/picture/loadfromdisk")
    @ResponseBody
    fun doLoadPictureFromDisk(
        @RequestParam pathToFile: String,
    ): String {
        if (!File(pathToFile).exists()) return ""
        try {
            val pictureBites = File(pathToFile).inputStream().readAllBytes()
            val bi = ImageIO.read(ByteArrayInputStream(pictureBites))
            val iosFull = ByteArrayOutputStream()
            ImageIO.write(bi, "png", iosFull)
            return Base64.getEncoder().encodeToString(iosFull.toByteArray())
        } catch (e: Exception) {
            println(e)
        }
        return ""
    }

    @GetMapping("/picture/file")
    fun getPictureFile(
        @RequestParam file: String,
    ): ResponseEntity<ByteArray> {
        val bucket = "karaoke"
        if (storageService.fileExists(bucket, file)) {
            val bytes = storageService.downloadFile(bucket, file).use { it.readBytes() }
            return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(bytes)
        }
        val isAuthor = file.endsWith(".preview.author.png")
        val isAlbum = file.endsWith(".preview.album.png")
        if (!isAuthor && !isAlbum) return ResponseEntity.notFound().build()
        val fullFile =
            if (isAuthor) {
                file.replace(".preview.author.png", ".author.png")
            } else {
                file.replace(".preview.album.png", ".album.png")
            }
        if (!storageService.fileExists(bucket, fullFile)) return ResponseEntity.notFound().build()
        val fullBytes = storageService.downloadFile(bucket, fullFile).use { it.readBytes() }
        val bi = ImageIO.read(ByteArrayInputStream(fullBytes))
        val (newW, newH) = if (isAuthor) 125 to 50 else 50 to 50
        val previewBi = resizeBufferedImage(bi, newW = newW, newH = newH)
        val out = ByteArrayOutputStream()
        ImageIO.write(previewBi, "png", out)
        val previewBytes = out.toByteArray()
        storageService.uploadFile(bucket, file, ByteArrayInputStream(previewBytes), previewBytes.size.toLong())
        return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(previewBytes)
    }

    @PostMapping("/getwebvueprop")
    @ResponseBody
    fun getWebvueProperty(
        @RequestParam(required = true) key: String,
        @RequestParam(required = false) default: String?,
    ): String {
        val result = WVP.get(key = key, default = (default ?: ""))
        return result
    }

    @PostMapping("/setwebvueprop")
    @ResponseBody
    fun setWebvueProperty(
        @RequestParam(required = true) key: String,
        @RequestParam(required = true) value: String,
    ) {
        WVP.set(key = key, value = value)
    }

    @PostMapping("/getdict")
    @ResponseBody
    fun getDict(
        @RequestParam(required = true) dict: String,
    ): List<String> = TextFileDictionary.loadList(dict)

    @PostMapping("/getfreetimeslots")
    @ResponseBody
    fun getFreeTS(): List<String> = getFreeTimeSlots()

    @PostMapping("/songs/addsyncforall")
    @ResponseBody
    fun addSyncForAll(
        @RequestParam songsIds: String,
    ): List<String> {
        val ids =
            songsIds
                .split(";")
                .map { it }
                .filter { it != "" }
                .map { it.toLong() }
        val listSync = setSongToSyncRemoteTable(ids)

        if (listSync.isNotEmpty()) {
            SNS.send(SseNotification.sync(listOf(listSync)))
        }
        SyncIdsDictionary().clear()
        return listSync
    }

    @PostMapping("/song/keyBpmFinder")
    @ResponseBody
    fun createKeyBpmFinderProcess(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                KaraokeProcess.createProcess(
                    song = song,
                    action = KaraokeProcessTypes.KEY_BPM_FROM_FILE,
                    doWait = true,
                    prior = -1,
                    threadId = 1,
                )
            }
    }

    // Рендер видео mp4 из онлайн-плеера — интеграция в очередь KaraokeProcess.
    // Строго админская функция. Прогресс — через SSE ( tbl_processes ).
    @PostMapping("/song/renderMp4Preview")
    @ResponseBody
    fun createRenderMp4PreviewProcess(
        @RequestParam id: Long,
        @RequestParam(required = false) width: Int?,
        @RequestParam(required = false) height: Int?,
        @RequestParam(required = false) fps: Int?,
        @RequestParam(required = false) version: String?,
    ): Map<String, Any> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return mapOf("ok" to false, "message" to "Песня не найдена: id=$id")

        val renderVersion =
            try {
                com.svoemesto.karaokeapp.services.RenderVersion
                    .valueOf(version ?: "KARAOKE")
            } catch (_: Exception) {
                com.svoemesto.karaokeapp.services.RenderVersion.KARAOKE
            }

        val processId =
            KaraokeProcess.createProcess(
                song = song,
                action =
                    when (renderVersion) {
                        com.svoemesto.karaokeapp.services.RenderVersion.LYRICS -> KaraokeProcessTypes.RENDER_MP4_LYRICS
                        com.svoemesto.karaokeapp.services.RenderVersion.KARAOKE -> KaraokeProcessTypes.RENDER_MP4_KARAOKE
                        com.svoemesto.karaokeapp.services.RenderVersion.CHORDS -> KaraokeProcessTypes.RENDER_MP4_CHORDS
                        com.svoemesto.karaokeapp.services.RenderVersion.TABS -> KaraokeProcessTypes.RENDER_MP4_TABS
                        com.svoemesto.karaokeapp.services.RenderVersion.DEMO -> KaraokeProcessTypes.RENDER_MP4_DEMO
                    },
                doWait = true,
                prior = 1,
                threadId = 0,
                context =
                    mapOf(
                        "width" to (width ?: if (renderVersion == com.svoemesto.karaokeapp.services.RenderVersion.DEMO) 1280 else 1920),
                        "height" to (height ?: if (renderVersion == com.svoemesto.karaokeapp.services.RenderVersion.DEMO) 720 else 1080),
                        "fps" to (fps ?: if (renderVersion == com.svoemesto.karaokeapp.services.RenderVersion.DEMO) 30 else 60),
                        "version" to renderVersion.name,
                    ),
            )
        return if (processId > 0) {
            mapOf(
                "ok" to true,
                "processId" to processId,
                "message" to "Рендер MP4 (${renderVersion.name}) поставлен в очередь (processId=$processId)",
            )
        } else {
            mapOf("ok" to false, "message" to "Не удалось поставить в очередь (возможно, уже выполняется)")
        }
    }

    // Фаза 2 автопубликации в Telegram (specs/113-telegram-demo-publish): ручной триггер того же
    // пути, что scheduler (FR-015). Кнопка «Опубликовать сейчас» в SongEdit.vue вызывает этот
    // endpoint для немедленной публикации или «опоздавшей» песни (прошедшая date/time).
    // В отличие от scheduler'а, endpoint игнорирует прошедшую дату (allowPastDate=true) —
    // админ явно инициировал публикацию. Возвращает JSON {success, state, messageId, error}
    // (контракт specs/113-telegram-demo-publish/contracts/telegram-auto-publish.md §1).
    // Endpoint доступен всегда (даже при telegramAutoPublishEnabled=false) — это ручной
    // триггер, не плановый бот. Паттерн /api/** = permitAll (SecurityConfig), как у
    // renderMp4Preview — отдельный adminKey в проекте не используется.
    @PostMapping("/song/publishToTelegramNow")
    @ResponseBody
    fun publishToTelegramNow(
        @RequestParam id: Long,
    ): Map<String, Any> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return mapOf(
                "success" to false as Any,
                "state" to "scheduled" as Any,
                "messageId" to null as Any,
                "error" to "Песня не найдена: id=$id" as Any,
            )

        // FR-016: если уже опубликовано — отказ (кнопка должна быть скрыта во фронте).
        // Это оптимистичная проверка по загруженному объекту: она даёт понятное сообщение, но
        // НЕ защищает от гонки (BR-062, аудит #336). Защита — атомарный захват публикации в
        // TelegramAutoPublishService.acquirePublishClaim (SELECT … FOR NO KEY UPDATE): если
        // параллельный поток уже публикует или опубликовал, сервис вернёт PUBLISHING/PUBLISHED
        // без второго sendVideo.
        if (song.idTelegramDemo.isNotEmpty()) {
            return mapOf(
                "success" to false as Any,
                "state" to "published" as Any,
                "messageId" to song.idTelegramDemo as Any,
                "error" to "Song $id is already published (idTelegramDemo=${song.idTelegramDemo}); clear idTelegramDemo first to re-publish" as Any,
            )
        }

        val result =
            com.svoemesto.karaokeapp.services.TelegramAutoPublishService.publishToTelegram(
                song,
                allowPastDate = true,
            )
        val response: MutableMap<String, Any> = mutableMapOf()
        response["success"] = result.state == com.svoemesto.karaokeapp.services.TelegramAutoPublishState.PUBLISHED ||
            result.state == com.svoemesto.karaokeapp.services.TelegramAutoPublishState.RENDERING ||
            result.state == com.svoemesto.karaokeapp.services.TelegramAutoPublishState.PUBLISHING
        response["state"] = result.state.code
        response["messageId"] = result.messageId ?: ""
        response["error"] = result.error ?: ""
        return response
    }

    // specs/121-vk-news-auto-publish: принудительная публикация песни в группу ВКонтакте
    // (кнопки «Опубликовать во ВК (air)» / «Опубликовать во ВК (premium)» в webvue3, FR-016/FR-026).
    // По образцу publishToTelegramNow выше. Endpoint доступен всегда (даже при
    // vkAutoPublishEnabled=false) — ручной триггер. Паттерн /api/** = permitAll (SecurityConfig).
    // Контракт: specs/121-vk-news-auto-publish/contracts/vk-api-contract.md §6. FR-027 — расширяемо.
    @PostMapping("/song/publishToVkNow")
    @ResponseBody
    fun publishToVkNow(
        @RequestParam id: Long,
        @RequestParam(required = false, defaultValue = "air") type: String,
    ): Map<String, Any> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return mapOf(
                "success" to false as Any,
                "state" to "scheduled" as Any,
                "postId" to null as Any,
                "error" to "Песня не найдена: id=$id" as Any,
            )

        // FR-008/FR-016: общая идемпотентность по idVk (один пост на песню, независимо от типа).
        if (song.idVk.isNotEmpty()) {
            return mapOf(
                "success" to false as Any,
                "state" to "published" as Any,
                "postId" to song.idVk as Any,
                "error" to "Song $id is already published (idVk=${song.idVk}); clear idVk first to re-publish" as Any,
            )
        }

        val pubType =
            com.svoemesto.karaokeapp.model.PublicationType
                .fromCode(type) ?: com.svoemesto.karaokeapp.model.PublicationType.AIR
        val result =
            com.svoemesto.karaokeapp.services.VkAutoPublishService
                .publishToVk(song, pubType)
        val response: MutableMap<String, Any> = mutableMapOf()
        response["success"] = result.state == com.svoemesto.karaokeapp.services.VkAutoPublishState.PUBLISHED ||
            result.state == com.svoemesto.karaokeapp.services.VkAutoPublishState.RENDERING ||
            result.state == com.svoemesto.karaokeapp.services.VkAutoPublishState.PUBLISHING
        response["state"] = result.state.code
        response["postId"] = result.postId ?: ""
        response["error"] = result.error ?: ""
        return response
    }

    /**
     * BR-063 (аудит #336, пакет PKG-S2-10): сохранить флаги премиум-публикации ПОСЛЕ
     * сетевого вызова, не перезатирая чужие изменения.
     *
     * `stale` загружен до `sendVideo` (10–30 с). Пишем на свежую строку, перенося только
     * флаги публикации: `getDiff` тогда не содержит `id_telegram_demo`/`id_vk` и других
     * полей, которые успел обновить scheduler/SongEdit.
     *
     * @return true, если запись выполнена.
     */
    private fun savePublicationFlagsAfterNetwork(stale: Song): Boolean {
        val fresh =
            Song.loadFromDbById(
                id = stale.id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return false
        SongPublicationFlagsPolicy.copyFlags(from = stale, to = fresh)
        val saved = fresh.saveToDbLocked()
        // Ответ эндпоинта читает флаги из исходного объекта — синхронизируем его.
        SongPublicationFlagsPolicy.copyFlags(from = fresh, to = stale)
        return saved
    }

    // specs/122-premium-auto-publish: ручная премиум-публикация в Telegram. Endpoint доступен
    // всегда (даже при premiumAutoPublishEnabled=false) — позволяет админу форсировать публикацию
    // повторно после сброса флага или для тестов. В отличие от /api/song/publishToTelegramNow,
    // здесь persistMessageId=false (не записывает idTelegramDemo, чтобы тот же слот заполнила
    // будущая AIR-публикация).
    @PostMapping("/song/publishPremiumTelegram")
    @ResponseBody
    fun publishPremiumTelegram(
        @RequestParam id: Long,
    ): Map<String, Any> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return mapOf(
                "success" to false as Any,
                "state" to "scheduled" as Any,
                "messageId" to null as Any,
                "error" to "Песня не найдена: id=$id" as Any,
            )

        // Идемпотентность: если air-публикация уже произошла — skip (премиум-период заведомо позади).
        if (song.idTelegramDemo.isNotEmpty()) {
            return mapOf(
                "success" to false as Any,
                "state" to "published" as Any,
                "messageId" to song.idTelegramDemo as Any,
                "error" to "Song $id already has air-publication (idTelegramDemo=${song.idTelegramDemo}); premium is no-op" as Any,
            )
        }

        // specs/122 fix: ВАЖНО — выставить newsPremiumPublishPending=true и related flags ПЕРЕД
        // публикацией (а не после). Это сигнал для TelegramAutoPublishScheduler.resumeRenderingSongs,
        // что этот рендер был запущен для PREMIUM-публикации. Без этого scheduler-резюм после
        // завершения render'а вызвал бы publishFile с дефолтным publicationType=AIR+persistMessageId=true
        // и СЛОМАЛ идею — записал бы id в idTelegramDemo, не оставив слот для будущей AIR-публикации
        // при выходе песни в эфир. PremiumAutoPublishScheduler тоже смотрит на эти флаги для skip'а
        // и для закрытия задачи после успеха обоих каналов.
        if (!song.newsPremiumPublishPending &&
            (song.premiumAutoPublishState.isBlank() || song.premiumAutoPublishState == "RUNNING")
        ) {
            song.newsPremiumPublishPending = true
            song.premiumAutoPublishState = "RUNNING"
            song.premiumAttemptCount = 0
            song.premiumAutoPublishLastError = ""
            song.saveToDbLocked()
        }

        val result =
            com.svoemesto.karaokeapp.services.TelegramAutoPublishService.publishToTelegram(
                song = song,
                allowPastDate = true,
                publicationType = com.svoemesto.karaokeapp.model.PublicationType.PREMIUM,
                persistMessageId = false,
            )
        // Помечаем флаг задачи как снятый, если публикация завершилась (успех/рендер/фейл), чтобы
        // при ручном вызове scheduler на следующем тике не начинал повторно. PREMIUM-опубликованная
        // песня — задача завершена.
        if (result.state == com.svoemesto.karaokeapp.services.TelegramAutoPublishState.PUBLISHED ||
            result.state == com.svoemesto.karaokeapp.services.TelegramAutoPublishState.RENDERING ||
            result.state == com.svoemesto.karaokeapp.services.TelegramAutoPublishState.SEND_FAILED
        ) {
            song.newsPremiumTelegramSent = song.newsPremiumTelegramSent ||
                result.state == com.svoemesto.karaokeapp.services.TelegramAutoPublishState.PUBLISHED
            if (song.idTelegramDemo.isEmpty() &&
                song.idVk.isEmpty() &&
                song.newsPremiumTelegramSent &&
                song.newsPremiumVkSent
            ) {
                song.newsPremiumPublishPending = false
                if (song.premiumAutoPublishState != "FAILED") {
                    song.premiumAutoPublishState = "COMPLETE"
                }
            }
            // BR-063 (аудит #336, пакет PKG-S2-10): сетевой вызов длился секунды, объект
            // `song` устарел. Полный saveToDb() перезаписывал чужие изменения (терялся
            // idTelegramDemo/idVk от air-публикации). Пишем только флаги публикации на
            // свежую строку.
            savePublicationFlagsAfterNetwork(song)
        }

        val response: MutableMap<String, Any> = mutableMapOf()
        response["success"] = result.state == com.svoemesto.karaokeapp.services.TelegramAutoPublishState.PUBLISHED ||
            result.state == com.svoemesto.karaokeapp.services.TelegramAutoPublishState.RENDERING ||
            result.state == com.svoemesto.karaokeapp.services.TelegramAutoPublishState.PUBLISHING
        response["state"] = result.state.code
        response["messageId"] = result.messageId ?: ""
        response["error"] = result.error ?: ""
        response["newsPremiumPublishPending"] = song.newsPremiumPublishPending as Any
        response["newsPremiumTelegramSent"] = song.newsPremiumTelegramSent as Any
        response["newsPremiumVkSent"] = song.newsPremiumVkSent as Any
        response["premiumAutoPublishState"] = song.premiumAutoPublishState as Any
        return response
    }

    // specs/122-premium-auto-publish: ручная премиум-публикация в VK.
    // persistPostId=false, persistMessageId-equivalent для VK.
    @PostMapping("/song/publishPremiumVk")
    @ResponseBody
    fun publishPremiumVk(
        @RequestParam id: Long,
    ): Map<String, Any> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return mapOf(
                "success" to false as Any,
                "state" to "scheduled" as Any,
                "postId" to null as Any,
                "error" to "Песня не найдена: id=$id" as Any,
            )

        if (song.idVk.isNotEmpty()) {
            return mapOf(
                "success" to false as Any,
                "state" to "published" as Any,
                "postId" to song.idVk as Any,
                "error" to "Song $id already has air-publication (idVk=${song.idVk}); premium is no-op" as Any,
            )
        }

        // specs/122 fix: выставить newsPremiumPublishPending=true ДО публикации — чтобы
        // VkAutoPublishScheduler.resumeRenderingSongs знал, что этот рендер для PREMIUM
        // и не вызвал onRenderCompleted с дефолтным AIR+persistPostId=true.
        if (!song.newsPremiumPublishPending &&
            (song.premiumAutoPublishState.isBlank() || song.premiumAutoPublishState == "RUNNING")
        ) {
            song.newsPremiumPublishPending = true
            song.premiumAutoPublishState = "RUNNING"
            song.premiumAttemptCount = 0
            song.premiumAutoPublishLastError = ""
            song.saveToDbLocked()
        }

        val result =
            com.svoemesto.karaokeapp.services.VkAutoPublishService.publishToVk(
                song = song,
                type = com.svoemesto.karaokeapp.model.PublicationType.PREMIUM,
                persistPostId = false,
            )

        if (result.state == com.svoemesto.karaokeapp.services.VkAutoPublishState.PUBLISHED ||
            result.state == com.svoemesto.karaokeapp.services.VkAutoPublishState.RENDERING ||
            result.state == com.svoemesto.karaokeapp.services.VkAutoPublishState.SEND_FAILED
        ) {
            song.newsPremiumVkSent = song.newsPremiumVkSent ||
                result.state == com.svoemesto.karaokeapp.services.VkAutoPublishState.PUBLISHED
            if (song.idTelegramDemo.isEmpty() &&
                song.idVk.isEmpty() &&
                song.newsPremiumTelegramSent &&
                song.newsPremiumVkSent
            ) {
                song.newsPremiumPublishPending = false
                if (song.premiumAutoPublishState != "FAILED") {
                    song.premiumAutoPublishState = "COMPLETE"
                }
            }
            // BR-063 (аудит #336, пакет PKG-S2-10): сетевой вызов длился секунды, объект
            // `song` устарел. Полный saveToDb() перезаписывал чужие изменения (терялся
            // idTelegramDemo/idVk от air-публикации). Пишем только флаги публикации на
            // свежую строку.
            savePublicationFlagsAfterNetwork(song)
        }

        val response: MutableMap<String, Any> = mutableMapOf()
        response["success"] = result.state == com.svoemesto.karaokeapp.services.VkAutoPublishState.PUBLISHED ||
            result.state == com.svoemesto.karaokeapp.services.VkAutoPublishState.RENDERING ||
            result.state == com.svoemesto.karaokeapp.services.VkAutoPublishState.PUBLISHING
        response["state"] = result.state.code
        response["postId"] = result.postId ?: ""
        response["error"] = result.error ?: ""
        response["newsPremiumPublishPending"] = song.newsPremiumPublishPending as Any
        response["newsPremiumTelegramSent"] = song.newsPremiumTelegramSent as Any
        response["newsPremiumVkSent"] = song.newsPremiumVkSent as Any
        response["premiumAutoPublishState"] = song.premiumAutoPublishState as Any
        return response
    }

    // specs/121 fix 02.08.2026: User-token через Implicit Flow.
    //
    // VkApiClient.video.save требует user-token с правом `video` (community-token НЕ подходит,
    // error_code=5 "invalid token type"). Получить такой токен можно через Implicit Flow
    // Standalone-приложения VK:
    //
    //   1) Владелец группы создаёт Standalone-приложение:
    //      https://vk.com/apps?act=manage → Создать приложение → Standalone → Категория "Другое".
    //      Запоминает App ID (число). В настройках приложения задаёт Redirect URI —
    //      например, "https://sm-karaoke.ru/api/utils/vkOAuthCallback".
    //
    //   2) Сохраняет App ID в Karaoke.properties:
    //      - vkAppId = <число>
    //      - vkRedirectUri = "https://sm-karaoke.ru/api/utils/vkOAuthCallback"
    //
    //   3) Запрашивает у эндпоинта /api/utils/vkOAuthUrl готовую ссылку для авторизации
    //      (scope=video,photos,wall,offline) и открывает её в браузере.
    //
    //   4) VK редиректит на Redirect URI с фрагментом #access_token=...&user_id=...
    //      Владелец копирует фрагмент access_token и POST-ит на /api/utils/vkSaveUserToken.
    //
    //   5) Эндпоинт /api/utils/vkSaveUserToken сохраняет токен в Karaoke.properties
    //      (ключ `vkUserAccessToken`). После этого VkApiClient.video.save использует его.
    //
    // Этот двухшаговый flow безопасен (Implicit Flow с клиентским JS не хранит секрет
    // на сервере; Standalone-приложение использует client_id, без client_secret). Срок жизни
    // токена — бесконечный (благодаря scope=offline), но VK может отозвать при смене пароля.

    /**
     * DEPRECATED (specs/151-vk-id-personal-token). Используйте `/api/public/utils/vkIdOAuthUrl`
     * на проде — он автоматически вызовет `/api/utils/vkIdSaveTokens` на admin-машине.
     *
     * Старый `oauth.vk.ru` Implicit Flow заблокирован VK (05.08.2026). Возвращаем HTTP 410 Gone.
     */
    @GetMapping("/utils/vkOAuthUrl")
    @ResponseBody
    fun getVkOAuthUrl(): Map<String, Any> =
        mapOf(
            "deprecated" to true as Any,
            "use" to "/api/public/utils/vkIdOAuthUrl" as Any,
            "message" to "Этот endpoint устарел (oauth.vk.ru заблокирован). Используйте /api/public/utils/vkIdOAuthUrl (VK ID)." as Any,
        )

    /**
     * Сохраняет user-token (полученный после Implicit Flow) в Karaoke.properties
     * (ключ `vkUserAccessToken`). Сразу проверяет валидность токена через users.get —
     * если VK вернёт массив response с user_id, токен подходит и записывается.
     */
    @PostMapping("/utils/vkSaveUserToken")
    @ResponseBody
    fun saveVkUserToken(
        @RequestParam token: String,
    ): Map<String, Any> {
        if (token.isBlank()) {
            return mapOf(
                "success" to false as Any,
                "error" to "token is empty" as Any,
            )
        }
        // Проверяем валидность через users.get (если токен битый — VK вернёт ошибку).
        val apiVersion = KaraokeProperties.getString("vkApiVersion").ifBlank { "5.199" }
        val checkUrl =
            "https://api.vk.ru/method/users.get?access_token=" +
                java.net.URLEncoder.encode(token, "UTF-8") +
                "&v=$apiVersion"
        return try {
            val conn = java.net.URL(checkUrl).openConnection()
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            val response =
                conn
                    .getInputStream()
                    .bufferedReader()
                    .use { it.readText() }
            val parsed =
                com.svoemesto.karaokeapp.services.VkApiClient
                    .decodeUserCheck(response)
            if (parsed.error != null) {
                return mapOf(
                    "success" to false as Any,
                    "error" to "VK rejected token: ${parsed.error.errorCode} ${parsed.error.errorMsg}" as Any,
                )
            }
            val firstUser = parsed.response?.firstOrNull()
            if (firstUser == null) {
                return mapOf(
                    "success" to false as Any,
                    "error" to "VK вернул пустой массив пользователей (token битый?)" as Any,
                )
            }
            // Токен валиден — сохраняем в Karaoke.properties.
            KaraokeProperties.set("vkUserAccessToken", token)
            return mapOf(
                "success" to true as Any,
                "userId" to firstUser.id as Any,
                "userFirstName" to (firstUser.firstName ?: "") as Any,
                "userLastName" to (firstUser.lastName ?: "") as Any,
                "message" to
                    "Токен сохранён в vkUserAccessToken. Теперь VkApiClient.video.save и photos.* будут использовать его." as Any,
            )
        } catch (e: Exception) {
            return mapOf(
                "success" to false as Any,
                "error" to "Ошибка проверки токена: ${e.message}" as Any,
            )
        }
    }

    /**
     * DEPRECATED (specs/151-vk-id-personal-token). Используйте `/api/public/utils/vkIdOAuthCallback`.
     *
     * Старый `oauth.vk.ru` callback заблокирован VK (05.08.2026). Возвращаем HTTP 410 Gone.
     */
    @GetMapping("/utils/vkOAuthCallback", produces = ["text/html; charset=UTF-8"])
    @ResponseBody
    fun vkOAuthCallback(
        @RequestParam(required = false) code: String?,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) error: String?,
    ): String =
        "<html><body style=\"font-family:sans-serif;padding:40px;max-width:900px\">" +
            "<h2>DEPRECATED</h2>" +
            "<p>Этот endpoint устарел (oauth.vk.ru заблокирован).</p>" +
            "<p>Используйте <code>/api/public/utils/vkIdOAuthUrl</code> для получения нового токена через VK ID.</p>" +
            "<p>Подробнее — <code>specs/151-vk-id-personal-token</code>.</p>" +
            "</body></html>"

    /**
     * DEPRECATED (specs/151-vk-id-personal-token). Используйте `/api/public/utils/vkIdOAuthUrl`
     * на проде.
     *
     * Старый `oauth.vk.ru` Auth Code Flow заблокирован VK (05.08.2026). Возвращаем HTTP 410 Gone.
     */
    @GetMapping("/utils/vkOAuthCodeUrl")
    @ResponseBody
    fun getVkOAuthCodeUrl(): Map<String, Any> =
        mapOf(
            "deprecated" to true as Any,
            "use" to "/api/public/utils/vkIdOAuthUrl" as Any,
            "message" to "Этот endpoint устарел (oauth.vk.ru заблокирован). Используйте /api/public/utils/vkIdOAuthUrl (VK ID)." as Any,
        )

    // specs/151-vk-id-personal-token: миграция с oauth.vk.ru (заблокирован Security Error
    // 05.08.2026) на id.vk.ru. Ниже — 3 endpoint'а для работы с VK ID flow:
    // 1) /api/utils/vkIdSaveTokens — сохранение токенов (вызывается автоматически из
    //    PublicVkIdAuthController на проде после обмена code → tokens).
    // 2) /api/utils/vkIdTokenStatus — состояние токена (для мониторинга).
    // 3) /api/utils/vkIdRefreshNow — принудительный refresh (для ручного управления).
    // Scheduled refresh — в VkIdTokenRefreshScheduler (каждый час).
    // @see archive/docs/features/vk-id-auth.md

    /**
     * Сохраняет VK ID токены в Karaoke.properties (FR-003).
     *
     * Вызывается автоматически из `PublicVkIdAuthController.vkIdOAuthCallback` на проде
     * после успешного обмена `code → tokens`. Проверяет валидность `accessToken` через
     * `users.get` перед сохранением (как в `vkSaveUserToken`).
     *
     * Сохраняет:
     * - `vkIdAccessToken`
     * - `vkIdRefreshToken`
     * - `vkIdAccessTokenExpiresAt = now + expiresIn`
     * - `vkIdIdToken` (если есть)
     * - `vkIdRefreshNeeded = false`
     * - `vkIdRefreshLastError = ""`
     *
     * @param accessToken access_token от VK ID.
     * @param refreshToken refresh_token от VK ID.
     * @param expiresIn срок жизни access_token в секундах.
     * @param idToken id_token (JWT) — опционально.
     * @return JSON `{success, userId, firstName, lastName, expiresAt, message}` или
     *   `{success: false, error}`.
     */
    @PostMapping("/utils/vkIdSaveTokens")
    @ResponseBody
    fun saveVkIdTokens(
        @RequestParam accessToken: String,
        @RequestParam(required = false) refreshToken: String = "",
        @RequestParam(required = false) expiresIn: Long = 3600L,
        @RequestParam(required = false) idToken: String = "",
    ): Map<String, Any> {
        if (accessToken.isBlank()) {
            return mapOf("success" to false as Any, "error" to "accessToken is empty" as Any)
        }
        // Проверяем валидность через users.get (по образцу saveVkUserToken).
        val apiVersion = KaraokeProperties.getString("vkApiVersion").ifBlank { "5.199" }
        val checkUrl =
            "https://api.vk.ru/method/users.get?access_token=" +
                java.net.URLEncoder.encode(accessToken, "UTF-8") +
                "&v=$apiVersion"
        return try {
            val conn = java.net.URL(checkUrl).openConnection()
            conn.connectTimeout = 10_000
            conn.readTimeout = 15_000
            val response =
                conn
                    .getInputStream()
                    .bufferedReader()
                    .use { it.readText() }
            val parsed =
                com.svoemesto.karaokeapp.services.VkApiClient
                    .decodeUserCheck(response)
            if (parsed.error != null) {
                return mapOf(
                    "success" to false as Any,
                    "error" to "VK rejected VK ID token: ${parsed.error.errorCode} ${parsed.error.errorMsg}" as Any,
                )
            }
            val firstUser = parsed.response?.firstOrNull()
            if (firstUser == null) {
                return mapOf(
                    "success" to false as Any,
                    "error" to "VK вернул пустой массив пользователей (token битый?)" as Any,
                )
            }
            // Сохраняем токены.
            KaraokeProperties.set("vkIdAccessToken", accessToken)
            if (refreshToken.isNotBlank()) {
                KaraokeProperties.set("vkIdRefreshToken", refreshToken)
            }
            val expiresAt =
                java.time.Instant
                    .now()
                    .plusSeconds(expiresIn)
                    .toString()
            KaraokeProperties.set("vkIdAccessTokenExpiresAt", expiresAt)
            if (idToken.isNotBlank()) {
                KaraokeProperties.set("vkIdIdToken", idToken)
            }
            KaraokeProperties.set("vkIdRefreshNeeded", false)
            KaraokeProperties.set("vkIdRefreshLastError", "")
            mapOf(
                "success" to true as Any,
                "userId" to firstUser.id as Any,
                "userFirstName" to (firstUser.firstName ?: "") as Any,
                "userLastName" to (firstUser.lastName ?: "") as Any,
                "expiresAt" to expiresAt as Any,
                "message" to
                    "Токены VK ID сохранены в Karaoke.properties (vkIdAccessToken / vkIdRefreshToken). " +
                    "VkApiClient начнёт использовать их для photos.* и video.save." as Any,
            )
        } catch (e: Exception) {
            mapOf(
                "success" to false as Any,
                "error" to "Ошибка проверки/сохранения токена: ${e.message ?: e.javaClass.simpleName}" as Any,
            )
        }
    }

    /**
     * Возвращает состояние VK ID токена (FR-008). Для мониторинга и UI-индикаторов.
     *
     * @return JSON `{hasClientId, hasClientSecret, hasAccessToken, hasRefreshToken,
     *   expiresAt, refreshNeeded, lastError}`.
     */
    @GetMapping("/utils/vkIdTokenStatus")
    @ResponseBody
    fun getVkIdTokenStatus(): Map<String, Any> =
        mapOf(
            "hasClientId" to (KaraokeProperties.getLong("vkIdClientId") > 0) as Any,
            "hasClientSecret" to (KaraokeProperties.getString("vkIdClientSecret").isNotBlank()) as Any,
            "hasAccessToken" to (KaraokeProperties.getString("vkIdAccessToken").isNotBlank()) as Any,
            "hasRefreshToken" to (KaraokeProperties.getString("vkIdRefreshToken").isNotBlank()) as Any,
            "expiresAt" to (KaraokeProperties.getString("vkIdAccessTokenExpiresAt")) as Any,
            "refreshNeeded" to (KaraokeProperties.getBoolean("vkIdRefreshNeeded")) as Any,
            "lastError" to (KaraokeProperties.getString("vkIdRefreshLastError")) as Any,
        )

    /**
     * Принудительно вызывает refresh access_token через refresh_token (FR-009).
     *
     * Полезно для отладки и ручного управления. Scheduled refresh работает в фоне
     * (см. VkIdTokenRefreshScheduler), но иногда нужен ручной refresh.
     *
     * При успехе — обновляет токены в Karaoke.properties.
     * При ошибке — устанавливает `vkIdRefreshNeeded=true`, `vkIdRefreshLastError`.
     *
     * @return JSON `{success, expiresAt?, error?, refreshNeeded?}`.
     */
    @PostMapping("/utils/vkIdRefreshNow")
    @ResponseBody
    fun vkIdRefreshNow(): Map<String, Any> =
        try {
            val result =
                com.svoemesto.karaokeapp.services
                    .VkApiClient
                    .shared
                    .refreshVkIdAccessToken()
            val expiresAt =
                java.time.Instant
                    .now()
                    .plusSeconds(result.expiresIn)
                    .toString()
            KaraokeProperties.set("vkIdAccessToken", result.accessToken)
            KaraokeProperties.set("vkIdRefreshToken", result.refreshToken)
            KaraokeProperties.set("vkIdAccessTokenExpiresAt", expiresAt)
            KaraokeProperties.set("vkIdRefreshNeeded", false)
            KaraokeProperties.set("vkIdRefreshLastError", "")
            if (result.idToken != null) {
                KaraokeProperties.set("vkIdIdToken", result.idToken)
            }
            mapOf(
                "success" to true as Any,
                "expiresAt" to expiresAt as Any,
                "message" to "VK ID access_token обновлён" as Any,
            )
        } catch (e: com.svoemesto.karaokeapp.services.VkIdRefreshFailedException) {
            KaraokeProperties.set("vkIdRefreshNeeded", true)
            KaraokeProperties.set("vkIdRefreshLastError", "${e.errorCode}: ${e.errorMsg}")
            mapOf(
                "success" to false as Any,
                "error" to "${e.errorCode}: ${e.errorMsg}" as Any,
                "refreshNeeded" to true as Any,
            )
        } catch (e: IllegalStateException) {
            mapOf(
                "success" to false as Any,
                "error" to (e.message ?: e.javaClass.simpleName) as Any,
            )
        } catch (e: Exception) {
            mapOf(
                "success" to false as Any,
                "error" to "Неизвестная ошибка: ${e.message ?: e.javaClass.simpleName}" as Any,
            )
        }

    // specs/121-vk-news-auto-publish: редактор шаблонов постов ВК (FR-025). Возвращает все шаблоны
    // и список плейсхолдеров для UI редактора в webvue3 (VkTemplatesEditor.vue).
    // Контракт: specs/121-vk-news-auto-publish/contracts/vk-api-contract.md §6.
    @GetMapping("/vk/templates")
    @ResponseBody
    fun getVkTemplates(): Map<String, Any> {
        val templates =
            com.svoemesto.karaokeapp.model.PublicationType.entries.map { pt ->
                val key = "vkTemplate${pt.name.lowercase().replaceFirstChar { it.uppercase() }}"
                mapOf(
                    "type" to pt.code,
                    "key" to key,
                    "value" to KaraokeProperties.getString(key),
                    "description" to (KaraokeProperties.getDTO(key).description),
                )
            }
        return mapOf(
            "templates" to templates,
            "placeholders" to
                com.svoemesto.karaokeapp.services.VkTemplateService
                    .placeholders(),
        )
    }

    // specs/121-vk-news-auto-publish: сохранение шаблона поста ВК (FR-025, FR-015 — без перезапуска).
    @PostMapping("/vk/templates")
    @ResponseBody
    fun saveVkTemplate(
        @RequestParam key: String,
        @RequestParam value: String,
    ): Map<String, Any> {
        val allowedKeys =
            com.svoemesto.karaokeapp.model.PublicationType.entries
                .map { pt -> "vkTemplate${pt.name.lowercase().replaceFirstChar { it.uppercase() }}" }
                .toSet()
        if (key !in allowedKeys) {
            return mapOf(
                "success" to false as Any,
                "error" to "unknown key: $key (allowed: ${allowedKeys.joinToString(", ")})" as Any,
            )
        }
        KaraokeProperties.set(key, value)
        return mapOf("success" to true as Any, "key" to key as Any)
    }

    // specs/121-vk-news-auto-publish: preview шаблона на тестовой песне (FR-025, для редактора).
    // Принимает value шаблона (не сохранённого — для live-preview) и songId, возвращает отрендеренный
    // текст через VkTemplateService.render.
    @PostMapping("/vk/templates/preview")
    @ResponseBody
    fun previewVkTemplate(
        @RequestParam value: String,
        @RequestParam id: Long,
    ): Map<String, Any> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return mapOf(
                "success" to false as Any,
                "error" to "Песня не найдена: id=$id" as Any,
            )
        val rendered =
            com.svoemesto.karaokeapp.services.VkTemplateService
                .render(value, song, null)
        return mapOf(
            "success" to true as Any,
            "preview" to rendered as Any,
            "truncated" to (rendered.length >= com.svoemesto.karaokeapp.services.VkTemplateService.VK_POST_MAX_LENGTH) as Any,
            "length" to rendered.length as Any,
            "maxLength" to com.svoemesto.karaokeapp.services.VkTemplateService.VK_POST_MAX_LENGTH as Any,
        )
    }

    // specs/121-vk-news-auto-publish: дефолтные шаблоны (FR-025, для кнопки «Сбросить к дефолту»).
    @GetMapping("/vk/templates/defaults")
    @ResponseBody
    fun getVkTemplateDefaults(): Map<String, Any> {
        val defaults =
            com.svoemesto.karaokeapp.model.PublicationType.entries.associate { pt ->
                val key = "vkTemplate${pt.name.lowercase().replaceFirstChar { it.uppercase() }}"
                val default =
                    when (pt) {
                        com.svoemesto.karaokeapp.model.PublicationType.AIR ->
                            com.svoemesto.karaokeapp.services.VkTemplateService.DEFAULT_AIR_TEMPLATE
                        com.svoemesto.karaokeapp.model.PublicationType.PREMIUM ->
                            com.svoemesto.karaokeapp.services.VkTemplateService.DEFAULT_PREMIUM_TEMPLATE
                    }
                key to default
            }
        return mapOf("defaults" to defaults)
    }

    // specs/121-vk-news-auto-publish: Telegram-шаблоны (caption) — управляются через общий
    // редактор шаблонов публикаций (frontend) на странице «Шаблоны публикаций».
    // Эндпойнты симметричны VK-аналогам (/vk/templates).
    @GetMapping("/telegram/templates")
    @ResponseBody
    fun getTelegramTemplates(): Map<String, Any> {
        val templates =
            com.svoemesto.karaokeapp.model.PublicationType.entries.map { pt ->
                val key = "telegramTemplate${pt.name.lowercase().replaceFirstChar { it.uppercase() }}"
                mapOf(
                    "type" to pt.code,
                    "key" to key,
                    "value" to KaraokeProperties.getString(key),
                    "description" to (KaraokeProperties.getDTO(key).description),
                )
            }
        return mapOf(
            "templates" to templates,
            "placeholders" to
                com.svoemesto.karaokeapp.services.TelegramTemplateService
                    .placeholders(),
        )
    }

    @PostMapping("/telegram/templates")
    @ResponseBody
    fun saveTelegramTemplate(
        @RequestParam key: String,
        @RequestParam value: String,
    ): Map<String, Any> {
        val allowedKeys =
            com.svoemesto.karaokeapp.model.PublicationType.entries
                .map { pt -> "telegramTemplate${pt.name.lowercase().replaceFirstChar { it.uppercase() }}" }
                .toSet()
        if (key !in allowedKeys) {
            return mapOf(
                "success" to false as Any,
                "error" to "unknown key: $key (allowed: ${allowedKeys.joinToString(", ")})" as Any,
            )
        }
        KaraokeProperties.set(key, value)
        return mapOf("success" to true as Any, "key" to key as Any)
    }

    @PostMapping("/telegram/templates/preview")
    @ResponseBody
    fun previewTelegramTemplate(
        @RequestParam value: String,
        @RequestParam id: Long,
    ): Map<String, Any> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return mapOf(
                "success" to false as Any,
                "error" to "Песня не найдена: id=$id" as Any,
            )
        val rendered =
            com.svoemesto.karaokeapp.services.TelegramTemplateService
                .render(value, song)
        return mapOf(
            "success" to true as Any,
            "preview" to rendered as Any,
            "truncated" to (rendered.length >= com.svoemesto.karaokeapp.services.TelegramTemplateService.TELEGRAM_CAPTION_MAX_LENGTH) as Any,
            "length" to rendered.length as Any,
            "maxLength" to com.svoemesto.karaokeapp.services.TelegramTemplateService.TELEGRAM_CAPTION_MAX_LENGTH as Any,
        )
    }

    @GetMapping("/telegram/templates/defaults")
    @ResponseBody
    fun getTelegramTemplateDefaults(): Map<String, Any> {
        val defaults =
            com.svoemesto.karaokeapp.model.PublicationType.entries.associate { pt ->
                val key = "telegramTemplate${pt.name.lowercase().replaceFirstChar { it.uppercase() }}"
                val default =
                    when (pt) {
                        com.svoemesto.karaokeapp.model.PublicationType.AIR ->
                            com.svoemesto.karaokeapp.services.TelegramTemplateService.DEFAULT_AIR_TEMPLATE
                        com.svoemesto.karaokeapp.model.PublicationType.PREMIUM ->
                            com.svoemesto.karaokeapp.services.TelegramTemplateService.DEFAULT_PREMIUM_TEMPLATE
                    }
                key to default
            }
        return mapOf("defaults" to defaults)
    }

    // Статус рендера MP4
    @PostMapping("/song/renderMp4Status")
    @ResponseBody
    fun getRenderMp4Status(
        @RequestParam id: Long,
        @RequestParam(required = false) version: String?,
    ): Map<String, Any> {
        val processType =
            try {
                when (
                    com.svoemesto.karaokeapp.services.RenderVersion
                        .valueOf(version ?: "KARAOKE")
                ) {
                    com.svoemesto.karaokeapp.services.RenderVersion.LYRICS -> KaraokeProcessTypes.RENDER_MP4_LYRICS
                    com.svoemesto.karaokeapp.services.RenderVersion.KARAOKE -> KaraokeProcessTypes.RENDER_MP4_KARAOKE
                    com.svoemesto.karaokeapp.services.RenderVersion.CHORDS -> KaraokeProcessTypes.RENDER_MP4_CHORDS
                    com.svoemesto.karaokeapp.services.RenderVersion.TABS -> KaraokeProcessTypes.RENDER_MP4_TABS
                    com.svoemesto.karaokeapp.services.RenderVersion.DEMO -> KaraokeProcessTypes.RENDER_MP4_DEMO
                }
            } catch (_: Exception) {
                KaraokeProcessTypes.RENDER_MP4_KARAOKE
            }
        val processes =
            KaraokeProcess.loadList(
                mapOf("song_id" to id.toString(), "process_type" to processType.name),
                WORKING_DATABASE,
            )
        val latest = processes.maxByOrNull { it.id }
        return if (latest != null) {
            mapOf(
                "ok" to true,
                "processId" to latest.id,
                "status" to latest.status,
                "percentage" to latest.percentage,
                "description" to latest.description,
                "start" to (latest.startStr ?: ""),
                "end" to (latest.endStr ?: ""),
            )
        } else {
            mapOf("ok" to true, "status" to "NONE")
        }
    }

    // Скачивание отрендеренного MP4
    @GetMapping("/song/renderMp4Download")
    fun downloadRenderedMp4(
        @RequestParam id: Long,
    ): ResponseEntity<Resource> {
        val file = File("$PATH_TO_TEMP_RENDERMP4_FOLDER/$id/output.mp4")
        if (!file.exists()) return ResponseEntity.notFound().build()
        return ResponseEntity
            .ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"song_$id.mp4\"")
            .body(FileSystemResource(file))
    }

    // Получение healthReportList
    @PostMapping("/song/healthReportList")
    @ResponseBody
    fun getHealthReportList(
        @RequestParam id: Long,
    ): List<HealthReportDTO> =
        HealthReport
            .recomputeAndBroadcast(
                songId = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ).errorsOnly()
            .map { it.toDTO() }

    // specs/118 #397: batch-версия healthReportList — web шлёт все песни страницы одним
    // запросом, backend через StorageMetadataCache.cacheFillerExecutor (corePoolSize=0,
    // maxPoolSize=4) обрабатывает их чанками. Не нагружает браузер 50 одновременными
    // HTTP-запросами.
    //
    // HTTP response — СРАЗУ (минимальный: queued + activeSongIds). Сама обработка
    // submit'ится в cacheFillerExecutor (НЕ в CompletableFuture.runAsync — это
    // использует ForkJoinPool.commonPool, который не лимитирован и создаёт
    // worker'ов сколько угодно → exhaust Postgres connections).
    //
    // Результат по каждой песне прилетает через SSE-событие HEALTH_REPORTS (см.
    // HealthReport.recomputeAndBroadcast и onFillComplete в
    // StorageMetadataCache.getFileExistsAsync).
    @PostMapping("/song/healthReportList/batch")
    @ResponseBody
    fun getHealthReportListBatch(
        @RequestParam(name = "ids", required = false, defaultValue = "") idsRaw: String,
    ): Map<String, Int> {
        // ids приходит как semicolon-separated строка (конвенция проекта).
        val ids: List<Long> =
            idsRaw
                .split(";")
                .mapNotNull { it.trim().toLongOrNull() }
        // Submit'им в cacheFillerExecutor — он уже ограничен maxPoolSize=4 и
        // использует connection через свою thread-local. Executor сам управляет
        // concurrency (4 параллельных worker'а, остальные ждут в очереди).
        for (id in ids) {
            StorageMetadataCache.submitBack(
                Runnable {
                    try {
                        HealthReport.recomputeAndBroadcast(
                            songId = id,
                            database = WORKING_DATABASE,
                            storageService = storageService,
                            storageApiClient = storageApiClient,
                        )
                    } catch (e: Exception) {
                        println(
                            "[getHealthReportListBatch] recomputeAndBroadcast failed for song $id: ${e.message}",
                        )
                    }
                },
            )
        }
        return mapOf(
            "queued" to ids.size,
            "activeSongIds" to StorageMetadataCache.getActiveSongIds().size,
        )
    }

    // Асинхронный батч-запрос healthReportList (OpenProject #128, specs/128-async-health-report-list).
    // Принимает список id одной строкой с разделителем `;` (конвенция проекта — см.
    // KaraokeProcessAdminController.kt:185 и webvue3/src/components/Processes/store.js).
    // Мгновенно возвращает 202 Accepted, не дожидаясь результата. Каждый songId
    // ставится в приоритетный пул HealthReportBatchPool; готовые отчёты приходят
    // на веб через SSE-канал HEALTH_REPORTS (та же payload, что у синхронного
    // /song/healthReportList — фронт уже умеет).
    //
    // NB: на master параллельно существует /song/healthReportList/batch (specs/118 #397),
    // использующий StorageMetadataCache.cacheFillerExecutor. Оба endpoint'а
    // работают независимо: master-версия через cacheFillerExecutor (4 worker'а,
    // batched chunk), эта — через HealthReportBatchPool (10 worker'ов,
    // приоритетная очередь с move-to-front). Владелец решит, что убирать.
    @PostMapping("/song/healthReportListBatch")
    @ResponseBody
    fun healthReportListBatch(
        @RequestParam songIds: String,
    ): ResponseEntity<Void> {
        val ids = HealthReportBatchPool.parseSongIds(songIds)
        if (ids.isNotEmpty()) {
            healthReportBatchPool.enqueue(ids)
        }
        return ResponseEntity.accepted().build()
    }

    // Каскадное «Исправить всё»: помечает песню как «в авто-ремонте» и выполняет всё решаемое сейчас.
    // Дальнейшие шаги цепочки (upload в локальное/удалённое хранилище после создания файла на диске)
    // ставятся автоматически из пост-хука воркера по мере завершения предыдущих задач.
    @PostMapping("/song/repairAll")
    @ResponseBody
    fun repairAll(
        @RequestParam id: Long,
    ) {
        Song
            .loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )?.let { song ->
                HealthReport.startRepairAll(
                    song = song,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            }
    }

    // Спека #449 (#182): полный прогрев persistent-кеша хранилища.
    // Обходит ВСЕ песни (StorageCacheReset.storageFileNamesForSong), строит map из
    // листинга MinIO (etag/size из LIST) и bulk-upsert'ит строки LOCAL+REMOTE.
    // В отличие от backfill (#435/#448) — заполняет и exists=false (чего нет).
    @PostMapping("/utils/warmstoragecache")
    @ResponseBody
    fun warmStorageCacheEndpoint(): String =
        warmStorageCache(
            database = WORKING_DATABASE,
            storageService = storageService,
            storageApiClient = storageApiClient,
        )

    // Спека #446 (FR-001): сброс persistent-кеша хранилища для списка песен.
    // Для каждой песни вычисляются ВСЕ её storage-имена (StorageCacheReset.storageFileNamesForSong)
    // и удаляются строки кеша по обоим источникам (LOCAL+REMOTE). Идемпотентно.
    // Следующий health-report перечитает реальный MinIO (или поставит WAITING → фон).
    @PostMapping("/song/resetStorageCache")
    @ResponseBody
    fun resetStorageCache(
        @RequestParam(name = "ids", required = false, defaultValue = "") idsRaw: String,
    ): Map<String, Any> {
        val ids = idsRaw.split(";").mapNotNull { it.trim().toLongOrNull() }
        var songs = 0
        val keys = mutableListOf<Triple<String, String, String>>()
        ids.forEach { songId ->
            Song
                .loadFromDbById(
                    id = songId,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )?.let { song ->
                    songs++
                    val bucket = song.storageBucketName
                    StorageCacheReset.storageFileNamesForSong(song).forEach { fileName ->
                        keys.add(Triple(StorageMetadataCache.SOURCE_LOCAL, bucket, fileName))
                        keys.add(Triple(StorageMetadataCache.SOURCE_REMOTE, bucket, fileName))
                    }
                }
        }
        val rowsDeleted = storageMetadataCache.refreshKeys(keys)
        return mapOf(
            "songs" to songs,
            "keys" to keys.size,
            "rowsDeleted" to rowsDeleted,
        )
    }

    /**
     * BR-285 (аудит #336, пакет PKG-S3-26): одиночное «выполнить действие» отчёта.
     *
     * Раньше `solutionActions` выполнялись СИНХРОННО в потоке HTTP-запроса Tomcat, а
     * среди них есть блокирующие операции MinIO (`downloadFile` — десятки МБ). Это
     * нарушало инвариант storage-домена № 4 («MinIO-операции НЕ выполняются в
     * HTTP-handler-треде для пользовательских запросов»).
     *
     * Теперь действие уходит в `repairExecutor` (как каскадное «Исправить всё»),
     * эндпоинт отвечает `202 Accepted`, фактический результат приходит по SSE
     * (`HEALTH_REPORTS` + сообщение об ошибке при сбое).
     */
    @PostMapping("/song/executeHealthReportActions")
    @ResponseBody
    fun executeHealthReportActions(
        @RequestParam id: Long,
        @RequestParam healthReportStatusName: String,
        @RequestParam healthReportTypeName: String,
        @RequestParam description: String,
    ): ResponseEntity<Void> {
        val song =
            Song.loadFromDbById(
                id = id,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            ) ?: return ResponseEntity.notFound().build()
        val healthReportDTO =
            HealthReportDTO(
                songId = id,
                healthReportTypeName = healthReportTypeName,
                healthReportStatusName = healthReportStatusName,
                description = description,
            )
        HealthReport.executeHealthReportActionsAsync(
            song = song,
            dto = healthReportDTO,
            database = WORKING_DATABASE,
            storageService = storageService,
            storageApiClient = storageApiClient,
        )
        return ResponseEntity.accepted().build()
    }

    // Получение SearchAsyncListBySongId
    @PostMapping("/song/searchasync")
    @ResponseBody
    fun getSearchAsyncList(
        @RequestParam songId: Long,
    ): List<SearchAsyncDTO> {
        val result =
            SearchAsync
                .getSearchAsyncListBySongId(
                    songId = songId,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                ).map { it.toDTO() }
        return result
    }

    // Получение SearchResultListBySearchAsyncId
    @PostMapping("/song/searchresult")
    @ResponseBody
    fun getSearchResultList(
        @RequestParam searchAsyncId: Long,
    ): List<SearchResultDTO> {
        val result =
            SearchResult
                .getSearchResultListBySearchAsyncId(
                    searchAsyncId = searchAsyncId,
                    database = WORKING_DATABASE,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                ).map { it.toDTO() }
        return result
    }

    // Удаление результатов поиска текста песни без запуска нового поиска
    // (specs/015-search-engine-selection, кнопка «Удалить результаты поиска» в SearchText.vue)
    @PostMapping("/song/deletesearchresults")
    @ResponseBody
    fun deleteSearchResults(
        @RequestParam songId: Long,
    ): Boolean {
        SearchResult.deleteBySongId(songId, WORKING_DATABASE, storageService, storageApiClient)
        SearchAsync.deleteBySongId(songId, WORKING_DATABASE, storageService, storageApiClient)
        return true
    }

    /**
     * Ручная попытка извлечения текста песни для конкретной записи результата поиска
     * (FR-020..FR-024, спека specs/287-stop-lyrics-after-first). Используется кнопкой
     * «Получить текст по ссылке» в модалке «Поиск текста песни в интернете».
     *
     * Контракт (см. contracts/api-endpoints.md):
     * - request: `searchResultId: Long` (required)
     * - response 200 OK: обновлённый SearchResultDTO (с text/html/lastError)
     * - response 404 Not Found: если запись не найдена
     * - идемпотентность: если text уже непустой, HTTP-запрос НЕ делается (FR-022)
     *
     * @see specs/287-stop-lyrics-after-first/spec.md
     * @see specs/287-stop-lyrics-after-first/contracts/api-endpoints.md
     */
    @PostMapping("/song/extractlyricsbysearchresultid")
    @ResponseBody
    fun extractLyricsBySearchResultId(
        @RequestParam searchResultId: Long,
    ): ResponseEntity<SearchResultDTO> {
        val updated =
            com.svoemesto.karaokeapp.extractLyricsBySearchResultId(
                searchResultId = searchResultId,
                lyricsFinderService = lyricsFinderService,
                database = WORKING_DATABASE,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        // BR-069 (аудит #336, пакет PKG-S3-22): контракт обещает 404, если запись результата
        // поиска не найдена, а nullable-тип давал 200 с ПУСТЫМ телом — клиент делал
        // `JSON.parse('')` и показывал общую ошибку вместо «запись не найдена».
        return updated?.toDTO()?.let { ResponseEntity.ok(it) }
            ?: ResponseEntity.notFound().build()
    }

    @PostMapping("/authymstart")
    @ResponseBody
    fun authYMstart() {
        createNewAuthContext()
    }

    @PostMapping("/authymstart2")
    @ResponseBody
    fun authYMstart2() {
        createNewAuthContext2()
    }

    @PostMapping("/authymstop")
    @ResponseBody
    fun authYMstop() {
        completeAuth()
    }

    /**
     * Конвертация стема FLAC → MP3 (ленивая, при первом обращении к mp3-эндпоинту).
     *
     * BR-067 (аудит #336, пакет PKG-S3-22):
     * - stdout/stderr (`redirectErrorStream(true)`) **вычитываются** до EOF — иначе ffmpeg
     *   упирается в заполненный pipe-буфер (64 КБ) и `waitFor()` висит навсегда вместе с
     *   HTTP-потоком Tomcat;
     * - ожидание — `awaitProcessExit` (таймаут + `destroyForcibly()`), а не бесконечный `waitFor()`;
     * - конвертация одного и того же файла сериализуется общим локом по пути, а результат
     *   пишется во временный файл + `ATOMIC_MOVE`: два параллельных запроса больше не пишут
     *   в один и тот же `.mp3` с `-y` (второй обрезал вывод первого);
     * - ненулевой код возврата — `null` с `WARN` в лог (раньше причина пропадала).
     */
    private fun convertFlacToMp3(flacPath: String): File? {
        val flacFile = File(flacPath)
        if (!flacFile.exists()) return null
        val mp3File = File(flacPath.removeSuffix(".flac") + ".mp3")
        if (mp3File.exists()) return mp3File
        val lock = mp3ConversionLocks.computeIfAbsent(mp3File.absolutePath) { ReentrantLock() }
        lock.lock()
        try {
            if (mp3File.exists()) return mp3File
            val command =
                listOf(
                    "ffmpeg", "-loglevel", "error",
                    "-i", flacPath,
                    "-codec:a", "libmp3lame", "-qscale:a", "2", "-y",
                    mp3File.absolutePath,
                )
            // Слитый stdout/stderr направляем в ВРЕМЕННЫЙ ФАЙЛ, а не в pipe: pipe-буфер
            // (64 КБ) заполняется, ffmpeg блокируется на записи, а `waitFor()` — навсегда.
            // Отдельный поток-читатель здесь не годится: в `ApiController` одноразовые потоки
            // обязаны идти через `startOneShotThread` (иначе утечка thread-local соединения, см.
            // `OneShotThreadWiringTest`), а этот поток — не жизненный цикл, а чтение вывода.
            val logFile = Files.createTempFile("ffmpeg-mp3-", ".log").toFile()
            val exitCode: Int
            var logText = ""
            try {
                val process =
                    ProcessBuilder(command)
                        .redirectErrorStream(true)
                        .redirectOutput(logFile)
                        .start()
                exitCode =
                    try {
                        awaitProcessExit(process, command, timeoutSeconds = mp3ConversionTimeoutSeconds())
                    } catch (e: ProcessExitException) {
                        log.warn("convertFlacToMp3: {} не сконвертирован: {}", flacPath, e.message)
                        return null
                    } finally {
                        process.destroyForcibly()
                    }
            } finally {
                logText = if (logFile.exists()) logFile.readText() else ""
                logFile.delete()
            }
            if (exitCode != 0) {
                log.warn(
                    "convertFlacToMp3: ffmpeg вернул {} для '{}': {}",
                    exitCode,
                    flacPath,
                    outputTail(logText),
                )
                return null
            }
            return mp3File.takeIf { it.exists() && it.length() > 0 }
        } finally {
            lock.unlock()
        }
    }

    /** Таймаут конвертации одного стема, секунды (`KARAOKE_MP3_CONVERT_TIMEOUT_SECONDS`). */
    private fun mp3ConversionTimeoutSeconds(): Long =
        System
            .getenv("KARAOKE_MP3_CONVERT_TIMEOUT_SECONDS")
            ?.toLongOrNull()
            ?.takeIf { it > 0 }
            ?: DEFAULT_MP3_CONVERT_TIMEOUT_SECONDS

    // Lazily seeds MinIO with a copy of the stem mp3 (idempotent). karaoke-web (public site,
    // runs on a different host with no access to local disk / the Demucs pipeline) reads stems
    // for the hidden public player exclusively from here — this is the only path that keeps them
    // in sync, since visiting the admin player is what triggers convertFlacToMp3() in the first place.
    // Storage key follows the same template HealthReport.kt uses for every KaraokeFileType with a
    // REMOTE_STORAGE location: "${song.storageFileName}${suffix}.${extention}" — suffix already
    // carries its own leading dot (e.g. ".accompaniment"), NOT a dash.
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
        // проставляем только для файлов, входящих в гейт готовности (accompaniment/vocal); bass/drums
        // не влияют на готовность и не отслеживаются этим флагом.
        when (fileType) {
            KaraokeFileType.MP3_ACCOMPANIMENT ->
                if (!song.stemAccompanimentReady) {
                    song.stemAccompanimentReady = true
                    // specs/357-folder-import-overwrite (FR-140): MP3 upload — между load и save
                    // file IO (uploadFile), секунды. Параллельный SongEdit мог обновить флаги.
                    // saveToDbLocked() защищает.
                    song.saveToDbLocked()
                }
            KaraokeFileType.MP3_VOCAL ->
                if (!song.stemVocalReady) {
                    song.stemVocalReady = true
                    // specs/357-folder-import-overwrite (FR-140): см. выше.
                    song.saveToDbLocked()
                }
            else -> {}
        }
    }

    @GetMapping("/song/{id}/fileminus.mp3")
    fun getSongFileMusicMp3(
        @PathVariable id: Long,
    ): ResponseEntity<Resource> {
        Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)?.let { song ->
            convertFlacToMp3(song.accompanimentNameFlac)?.let { mp3File ->
                pushMp3ToStorage(mp3File, song, KaraokeFileType.MP3_ACCOMPANIMENT)
                return ResponseEntity
                    .ok()
                    .header(HttpHeaders.CONTENT_TYPE, "audio/mpeg")
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .body(FileSystemResource(mp3File))
            }
        }
        return ResponseEntity.notFound().build()
    }

    @GetMapping("/song/{id}/filevoice.mp3")
    fun getSongFileVocalMp3(
        @PathVariable id: Long,
    ): ResponseEntity<Resource> {
        Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)?.let { song ->
            convertFlacToMp3(song.vocalsNameFlac)?.let { mp3File ->
                pushMp3ToStorage(mp3File, song, KaraokeFileType.MP3_VOCAL)
                return ResponseEntity
                    .ok()
                    .header(HttpHeaders.CONTENT_TYPE, "audio/mpeg")
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .body(FileSystemResource(mp3File))
            }
        }
        return ResponseEntity.notFound().build()
    }

    @GetMapping("/song/{id}/filebass.mp3")
    fun getSongFileBassMp3(
        @PathVariable id: Long,
    ): ResponseEntity<Resource> {
        Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)?.let { song ->
            convertFlacToMp3(song.bassNameFlac)?.let { mp3File ->
                pushMp3ToStorage(mp3File, song, KaraokeFileType.MP3_BASS)
                return ResponseEntity
                    .ok()
                    .header(HttpHeaders.CONTENT_TYPE, "audio/mpeg")
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .body(FileSystemResource(mp3File))
            }
        }
        return ResponseEntity.notFound().build()
    }

    @GetMapping("/song/{id}/filedrums.mp3")
    fun getSongFileDrumsMp3(
        @PathVariable id: Long,
    ): ResponseEntity<Resource> {
        Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)?.let { song ->
            convertFlacToMp3(song.drumsNameFlac)?.let { mp3File ->
                pushMp3ToStorage(mp3File, song, KaraokeFileType.MP3_DRUMS)
                return ResponseEntity
                    .ok()
                    .header(HttpHeaders.CONTENT_TYPE, "audio/mpeg")
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .body(FileSystemResource(mp3File))
            }
        }
        return ResponseEntity.notFound().build()
    }

    // assignmentId (опционально) — превью НЕОДОБРЕННОГО черновика онлайн-редактора (tbl_song_assignment_drafts):
    // до approve() правки живут только в drafts, tbl_songs их не видит. Задание покрывает ВСЮ песню —
    // черновик несёт ВСЕ голоса разом, подменяем весь sourceMarkersList целиком. assignment должен
    // принадлежать именно этой песне (id) — иначе подмена игнорируется (fail-safe, без утечки чужого черновика).
    // target (опционально, только вместе с assignmentId) — где реально читать задание/черновик: реальный
    // рабочий цикл онлайн-редактора часто идёт целиком на REMOTE (см. SongEditorController), а local ещё
    // не синкнут — без этого параметра подстановка молча не находила черновик и превью показывало пустой
    // текст. Song (метаданные, аудио с локального диска) всегда из WORKING_DATABASE — id совпадает.
    @GetMapping("/song/{id}/playerdata")
    @ResponseBody
    fun getSongPlayerData(
        @PathVariable id: Long,
        @RequestParam(required = false) assignmentId: Long?,
        @RequestParam(required = false) target: String?,
    ): ResponseEntity<Map<String, Any?>> {
        val song =
            Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return ResponseEntity.notFound().build()

        var markersList = song.sourceMarkersList
        if (assignmentId != null) {
            val remoteDb = if (target == "remote") Connection.remote() else null
            try {
                val assignmentDb = remoteDb ?: WORKING_DATABASE
                val assignment = SongAssignment.getById(assignmentId, assignmentDb, storageService, storageApiClient)
                val draft =
                    assignment
                        ?.takeIf { it.songId == id }
                        ?.let { SongAssignmentDraft.getByAssignment(it.id, assignmentDb, storageService, storageApiClient) }
                if (draft != null) {
                    val draftMarkersPerVoice = draft.editedMarkersPerVoice(lenientJson)
                    if (draftMarkersPerVoice.any { it.isNotEmpty() }) markersList = draftMarkersPerVoice
                }
            } finally {
                try {
                    remoteDb?.getConnection()?.close()
                } catch (_: Exception) {
                }
            }
        }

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
                "audioAccompanimentUrl" to "/api/song/$id/fileminus.mp3",
                "audioVocalsUrl" to "/api/song/$id/filevoice.mp3",
                "audioBassUrl" to if (File(song.bassNameFlac).exists()) "/api/song/$id/filebass.mp3" else null,
                "audioDrumsUrl" to if (File(song.drumsNameFlac).exists()) "/api/song/$id/filedrums.mp3" else null,
                "albumImageUrl" to
                    song.pictureAlbum?.storageFileName?.let {
                        "/api/picture/file?file=${java.net.URLEncoder.encode(it, java.nio.charset.StandardCharsets.UTF_8)}"
                    },
                "artistImageUrl" to
                    song.pictureAuthor?.storageFileName?.let {
                        "/api/picture/file?file=${java.net.URLEncoder.encode(it, java.nio.charset.StandardCharsets.UTF_8)}"
                    },
                "exportBaseName" to "${song.fileName} [id-$id]".rightFileName(),
            )
        return ResponseEntity.ok(data)
    }

    // Demo fragment bounds for a song (admin: opens player in DEMO mode like public non-premium user).
    @GetMapping("/song/{id}/demobounds")
    @ResponseBody
    fun getDemoBounds(
        @PathVariable id: Long,
    ): ResponseEntity<Map<String, Double?>> {
        val song =
            Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: return ResponseEntity.notFound().build()
        return ResponseEntity.ok(
            mapOf(
                "start" to song.demoFragmentStartSeconds,
                "end" to song.demoFragmentEndSeconds,
                "fadeIn" to song.demoFragmentFadeInSeconds,
            ),
        )
    }

    // Generates a .smkaraoke container (ZIP): manifest.json + audio MP3s + images from MinIO.
    // Media files are STORED (no recompression); manifest is DEFLATED.
    // Optional fields (tracks/images) are present only if the source files actually exist.
    @GetMapping("/song/{id}/playerfile")
    fun getSongPlayerFile(
        @PathVariable id: Long,
        response: HttpServletResponse,
    ) {
        val song =
            Song.loadFromDbById(id, WORKING_DATABASE, storageService = storageService, storageApiClient = storageApiClient)
                ?: run {
                    response.status = 404
                    return
                }

        val bucket = "karaoke"
        val tracks = mutableMapOf<String, String>()
        val images = mutableMapOf<String, String>()

        // BR-066 (аудит #336, пакет PKG-S3-22): архив пишется СРАЗУ в ответ, а не собирается
        // в `ByteArrayOutputStream` + `toByteArray()`. Раньше пик памяти был ≈ 2× размер
        // архива на запрос (четыре стема целиком + картинки + сам архив + копия при отправке),
        // а `zip` не закрывался в `finally`. Заголовки выставляются ДО записи тела — иначе
        // после первого байта их уже не изменить.
        val downloadName = "${song.fileName} [id-$id].smkaraoke".rightFileName()
        // RFC 5987 encoding so browsers use the Cyrillic filename instead of the URL path ("playerfile")
        val encodedName =
            java.net.URLEncoder
                .encode(downloadName, "UTF-8")
                .replace("+", "%20")
        response.contentType = "application/x-smkaraoke"
        response.setHeader(
            HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename=\"song-$id.smkaraoke\"; filename*=UTF-8''$encodedName",
        )
        val zip = ZipOutputStream(response.outputStream)
        try {
            convertFlacToMp3(song.accompanimentNameFlac)?.let { mp3 ->
                smkaraokeAddStored(zip, "audio/accompaniment.mp3", mp3.readBytes())
                tracks["accompaniment"] = "audio/accompaniment.mp3"
            }
            convertFlacToMp3(song.vocalsNameFlac)?.let { mp3 ->
                smkaraokeAddStored(zip, "audio/vocals.mp3", mp3.readBytes())
                tracks["vocals"] = "audio/vocals.mp3"
            }
            convertFlacToMp3(song.bassNameFlac)?.let { mp3 ->
                smkaraokeAddStored(zip, "audio/bass.mp3", mp3.readBytes())
                tracks["bass"] = "audio/bass.mp3"
            }
            convertFlacToMp3(song.drumsNameFlac)?.let { mp3 ->
                smkaraokeAddStored(zip, "audio/drums.mp3", mp3.readBytes())
                tracks["drums"] = "audio/drums.mp3"
            }
            song.pictureAlbum?.let { pic ->
                if (storageService.fileExists(bucket, pic.storageFileName)) {
                    val bytes = storageService.downloadFile(bucket, pic.storageFileName).use { it.readBytes() }
                    smkaraokeAddStored(zip, "images/album.png", bytes)
                    images["album"] = "images/album.png"
                }
            }
            song.pictureAuthor?.let { pic ->
                if (storageService.fileExists(bucket, pic.storageFileName)) {
                    val bytes = storageService.downloadFile(bucket, pic.storageFileName).use { it.readBytes() }
                    smkaraokeAddStored(zip, "images/artist.png", bytes)
                    images["artist"] = "images/artist.png"
                }
            }

            // Embed app icon so OS file managers can associate a custom icon after type registration
            val iconBytes = javaClass.classLoader?.getResourceAsStream("smkaraoke-icon.ico")?.readBytes()
            if (iconBytes != null) smkaraokeAddStored(zip, "icon.ico", iconBytes)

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
                    "icon" to if (iconBytes != null) "icon.ico" else null,
                    "exportBaseName" to "${song.fileName} [id-$id]".rightFileName(),
                )
            val manifestBytes = ObjectMapper().writeValueAsBytes(manifest)
            val manifestEntry = ZipEntry("manifest.json").apply { method = ZipEntry.DEFLATED }
            zip.putNextEntry(manifestEntry)
            zip.write(manifestBytes)
            zip.closeEntry()
            zip.finish()
            response.outputStream.flush()
        } catch (e: Exception) {
            // Ответ уже частично записан — код ответа изменить нельзя, но сбой не должен
            // уходить в пустоту: логируем. `zip` закрывается в `finally`.
            log.warn("playerfile: сборка контейнера для песни id={} прервана: {}", id, e.toString())
            throw e
        } finally {
            try {
                zip.close()
            } catch (_: Exception) {
                // поток ответа уже мог быть закрыт клиентом
            }
        }
    }

    private fun smkaraokeAddStored(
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

// DTO ответа хост-фасада GET /models (specs/796-llm-provider-config,
// contracts/facade-api.md § 1; contracts/backend-api.md § 2). Значения ключей
// провайдеров в форме отсутствуют по построению — только keyConfigured-флаг
// (FR-004/SC-003).
@Serializable
data class LlmFacadeModelDto(
    val id: String = "",
    val name: String? = null,
    val contextWindow: Long? = null,
    val maxTokens: Long? = null,
    val input: List<String>? = null,
)

@Serializable
data class LlmFacadeProviderDto(
    val key: String = "",
    val displayName: String = "",
    val protocol: String = "unknown",
    val baseURL: String? = null,
    val keyConfigured: Boolean = false,
    val models: List<LlmFacadeModelDto> = emptyList(),
)

@Serializable
data class LlmFacadeModelsResponseDto(
    val providers: List<LlmFacadeProviderDto> = emptyList(),
)
