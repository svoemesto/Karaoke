package com.svoemesto.karaokeapp.model

import com.svoemesto.karaokeapp.Connection
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.SNS
import com.svoemesto.karaokeapp.services.StorageApiClient
import com.svoemesto.karaokeapp.KaraokeProperties
import org.postgresql.util.PSQLException
import org.slf4j.LoggerFactory
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.sql.Timestamp
import java.sql.Types
import java.util.concurrent.ConcurrentHashMap
import kotlin.reflect.KClass
import kotlin.reflect.KMutableProperty
import kotlin.reflect.full.findAnnotation
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.jvm.isAccessible
import com.svoemesto.karaokeapp.DbAvailability
import com.svoemesto.karaokeapp.AppLog

/**
 * Базовый интерфейс для всех персистентных сущностей Karaoke
 * (Song, Author, Picture, KaraokeProcess, и др.).
 *
 * Реализует:
 * 1. **Reflection-based persistence** — поля класса напрямую мапятся
 *    на колонки БД через reflection ([getDiff], [loadById]). Нет
 *    явного SQL-mapper'а.
 * 2. **Diff-based save** — [save] загружает текущее состояние из БД,
 *    вычисляет field-level [RecordDiff], генерирует `UPDATE` только
 *    для изменённых колонок.
 * 3. **SSE-уведомления** — после `save()` рассылается
 *    `SseNotification.recordChange` всем подписанным UI-вкладкам.
 * 4. **Sync-готовность** — наличие колонки `recordhash` (md5 от
 *    канонизированной строки) позволяет участвовать в
 *    двух-БД sync LOCAL↔SERVER.
 *
 * **Требования к таблице БД**:
 * - Должна иметь `id BIGINT PRIMARY KEY` (auto-generated).
 * - Должна иметь `recordhash VARCHAR(32) NOT NULL`.
 * - Триггер `tg_<table>_recordhash` поддерживает `recordhash` на
 *   INSERT/UPDATE/DELETE.
 *
 * **Ловушки (см. DEVELOPMENT.md):**
 * - `loadList` бросает NPE на `SQL NULL`, если Kotlin-поле объявлено
 *   non-null. **Nullable-колонки → nullable-поля в Kotlin**.
 * - `save()` НЕ пробрасывает UNIQUE-конфликты и другие SQLException (логирует
 *   в `try/catch` вокруг `executeUpdate()`. Для сущностей с UNIQUE-индексом
 *   проверяйте конфликт ДО [save] в контроллере.
 * - На больших таблицах (18k+ записей) `save()` с diff может быть
 *   медленным из-за reflection — для batch-операций используйте
 *   прямой SQL.
 *
 * @property database подключение к БД (local/remote/virtual) — DI через конструктор.
 * @property storageService MinIO-клиент — DI через конструктор.
 * @property storageApiClient HTTP-клиент для remote-операций — DI через конструктор.
 * @property id первичный ключ (`0L` означает «новая запись, ещё не в БД»).
 * @see archive/docs/features/dual-db-sync.md
 * @see archive/docs/architecture-notes.md «reflection-loader и nullable-колонки»
 */
interface KaraokeDbTable {
    val database: KaraokeConnection
    val storageService: KaraokeStorageService
    val storageApiClient: StorageApiClient
    var id: Long

    /**
     * Имя таблицы в БД (например, `"tbl_songs"`, `"tbl_authors"`).
     * Используется reflection-загрузчиком и sync-механизмом.
     */
    fun getTableName(): String

    /**
     * Сохранить текущее состояние сущности в БД.
     *
     * Алгоритм:
     * 1. Если `id == 0L` — новая запись: [createDbInstance] вставляет
     *    строку через `INSERT ... RETURNING id`, обновляет in-memory `id`.
     * 2. Если `id != 0L` — загружается актуальное состояние через
     *    [loadById], вычисляется [getDiff] (сравнение текущего и
     *    актуального состояний), генерируется `UPDATE` только для
     *    изменённых полей.
     * 3. После `UPDATE` рассылается SSE [SseNotification.recordChange]
     *    с [RecordDiff] — UI (`webvue3`) обновляет представление.
     *
     * **Ловушка**: исключения из `executeUpdate()` логируются и НЕ
     * пробрасываются. UNIQUE-конфликты проглатываются. Для сущностей
     * с UNIQUE-индексом проверяйте конфликт ДО [save] в контроллере.
     *
     * @see getDiff
     * @see createDbInstance
     * @see archive/docs/features/dual-db-sync.md
     */
    fun save() {
        if (id == 0L) {
            createDbInstance(this, database = database)
            return
        }

        val savedEntity =
            loadById(
                clazz = this::class,
                args = listOf(),
                tableName = this.getTableName(),
                id = id,
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
            )
        val diff = getDiff(this, savedEntity)
        if (diff.isEmpty()) return
        val messageRecordChange =
            SseNotification.recordChange(
                RecordChangeMessage(
                    tableName = this.getTableName(),
                    recordId = id,
                    diffs = diff,
                    databaseName = database.name,
                    record = this.toDTO(),
                ),
            )

        val setStr = diff.filter { it.recordDiffRealField }.joinToString(", ") { "${it.recordDiffName} = ?" }

        if (setStr != "") {
            val sql = "UPDATE ${this.getTableName()} SET $setStr WHERE id = ?"

            val connection = database.getConnection()
            if (connection == null) {
                // BR-187 (аудит #336): SLF4J вместо println — по конвенции ADR local-0005.
                log.error("Невозможно установить соединение с базой данных {} (сохранение {})", database.name, getTableName())
                return
            }
            val ps = connection.prepareStatement(sql)

            var index = 1
            diff.filter { it.recordDiffRealField }.forEach {
                try {
                    bindRecordDiffValue(ps, index, it)
                } catch (e: Exception) {
                    val errorMessage =
                        "Не удалось сохранить запись в БД. Поле «${it.recordDiffName}» имеет значение " +
                            "«${it.recordDiffValueNew}», несовместимое с форматом данных этого поля в БД. " +
                            "Оригинальный текст ошибки: «${e.message}»"
                    // BR-187: SLF4J вместо println (ADR local-0005) — с объектом исключения.
                    AppLog.error(
                        category = CATEGORY,
                        code = "DB-SAVE-001",
                        event = "db.save.failed",
                        fields = mapOf("table" to getTableName(), "reason" to errorMessage),
                        error = e,
                    )
                }
                index++
            }
            ps.setLong(index, id)
            try {
                ps.executeUpdate()
            } catch (e: Exception) {
                // BR-176 (аудит #336): раньше ошибка только логировалась, и вызывающий
                // получал «успех» (ложный 200 в админке). ADR local-0002 требует
                // пробрасывать ошибки БД, а не подменять их пустым результатом.
                AppLog.error(
                    category = CATEGORY,
                    code = "DB-SAVE-002",
                    event = "db.save.failed",
                    fields = mapOf("table" to getTableName(), "id" to id),
                    error = e,
                )
                throw IllegalStateException(
                    "Не удалось сохранить запись в таблице '${getTableName()}' (id=$id): ${e.message}",
                    e,
                )
            } finally {
                try {
                    ps.close()
                } catch (_: Exception) {
                }
            }

            try {
                SNS.send(messageRecordChange)
            } catch (e: Exception) {
                AppLog.warn(
                    category = CATEGORY,
                    code = "DB-SSE-001",
                    event = "db.sse.failed",
                    fields = mapOf("table" to getTableName()),
                    error = e,
                )
            }
            val saved =
                loadById(
                    clazz = this::class,
                    args = listOf(),
                    tableName = this.getTableName(),
                    id = id,
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                )
            val diffNew = getDiff(saved, this)
            if (diffNew.isNotEmpty()) {
                val messageRecordChangeNew =
                    SseNotification.recordChange(
                        RecordChangeMessage(
                            tableName = this.getTableName(),
                            recordId = id,
                            diffs = diffNew,
                            databaseName = database.name,
                            record = saved?.toDTO(),
                        ),
                    )
                try {
                    SNS.send(messageRecordChangeNew)
                } catch (e: Exception) {
                    // BR-187: SLF4J вместо println (ADR local-0005).
                    AppLog.warn(
                        category = CATEGORY,
                        code = "DB-SSE-001",
                        event = "db.sse.failed",
                        fields = mapOf("table" to getTableName()),
                        error = e,
                    )
                }
            }
        }
    }

    fun toDTO(): KaraokeDbTableDto

    fun getSqlToInsert(): String {
        val fieldsValues: MutableList<Pair<String, Any>> = mutableListOf()
        if (this.id > 0) fieldsValues.add(Pair("id", this.id))
        val kClass: KClass<out KaraokeDbTable> = this::class
        for (member in kClass.members) {
            if (member is kotlin.reflect.KProperty<*>) {
                val property = member
                val karaokeDbTableFieldAnnotation = property.findAnnotation<KaraokeDbTableField>()
                if (karaokeDbTableFieldAnnotation != null && !karaokeDbTableFieldAnnotation.isId) {
                    property.getter.call(this)?.let { fieldsValues.add(Pair(karaokeDbTableFieldAnnotation.name, it)) }
                }
            }
        }
        return "INSERT INTO ${getTableName()} (${fieldsValues.joinToString(", ") { it.first }}) OVERRIDING SYSTEM VALUE VALUES(${
            fieldsValues.joinToString(
                ", ",
            ) { if (it.second is Long) "${it.second}" else "'${it.second.toString().replace("'", "''")}'" }
        })"
    }

    companion object {
        /** Логгер по конвенции ADR local-0005 (SLF4J, не println). */
        private val log = LoggerFactory.getLogger(KaraokeDbTable::class.java)

        /**
         * SQLState нарушения уникальности (`unique_violation`) — PostgreSQL.
         *
         * BR-181 (аудит #336): по нему [createDbInstance] отличает ожидаемую гонку
         * (запись уже создана другим потоком) от прочих ошибок вставки.
         */
        const val UNIQUE_VIOLATION_SQL_STATE = "23505"

        /**
         * Запись in-memory кеша для результата SQL к `information_schema.columns`.
         * Неизменяемая (`val`-only) — после создания не мутируется, что позволяет безопасно
         * делиться ссылкой между потоками через [ConcurrentHashMap].
         *
         * @property columnNames список имён колонок таблицы (порядок — как вернул PostgreSQL).
         * @property expiresAtMs абсолютный момент истечения записи в миллисекундах
         *   (`System.currentTimeMillis() + TTL`). После этого момента запись считается
         *   просроченной и при следующем обращении будет заменена свежим SQL.
         *
         * @see specs/243-db-table-schema-cache
         */
        private data class SchemaCacheEntry(
            val columnNames: List<String>,
            val expiresAtMs: Long,
        )

        /**
         * Потокобезопасный in-memory кеш результатов SQL к `information_schema.columns`.
         * Ключ — пара `(tableName, databaseName)`, value — [SchemaCacheEntry].
         *
         * Жизненный цикл — процесс-локальный: при перезапуске `karaoke-app` кеш пуст,
         * что соответствует FR-004. Управляется через [columns] (cache miss → SQL → put)
         * и [invalidateSchemaCache] (принудительный сброс). Фоновой очистки просроченных
         * записей нет — записи удаляются по факту обращения или через явный `invalidate`.
         *
         * @see specs/243-db-table-schema-cache
         */
        private val schemaCache = ConcurrentHashMap<Pair<String, String>, SchemaCacheEntry>()

        /**
         * TTL записей [schemaCache] в миллисекундах (1 час). Единственная точка тюнинга —
         * при изменении здесь меняется поведение для всех вызовов [columns].
         */
        private const val SCHEMA_CACHE_TTL_MS = 3_600_000L

        /**
         * Проверяет, разрешён ли schema-cache свойством `karaoke.db.schema_cache.enabled`
         * в [KaraokeProperties]. Дефолт свойства — `true` (зарегистрировано в `KaraokeProperties.kt`).
         *
         * Если `KaraokeProperties` по какой-то причине недоступен (ранняя инициализация,
         * проблемы с файлом) — функция возвращает `true` через `try/catch`. Безопасный
         * дефолт = кеш работает (минимизируем SQL round-trip'ы в типовом сценарии).
         *
         * @return `true` если кеш разрешён; `false` если явно отключён в свойствах.
         *
         * @see specs/243-db-table-schema-cache FR-007
         */
        /** KARAOKE-387: категория логов (как раньше — полное имя класса). */
        private const val CATEGORY = "com.svoemesto.karaokeapp.model.KaraokeDbTable"

        private fun isSchemaCacheEnabled(): Boolean =
            try {
                KaraokeProperties.getBoolean("karaoke.db.schema_cache.enabled")
            } catch (_: Throwable) {
                true
            }

        /**
         * Выполняет SQL к `information_schema.columns` для таблицы [tableName] в БД [database]
         * и возвращает список имён колонок. **Без кеша** — используется только из [columns]
         * при cache miss или при отключённом кеше.
         *
         * Выделено в отдельный метод (FR-006) для тестируемости и читаемости: основная логика
         * кеширования живёт в [columns], эта функция отвечает только за SQL и обработку ошибок.
         *
         * Возвращает `emptyList()` если соединение с БД отсутствует или SQL бросил
         * `SQLException` (ошибка логируется через SLF4J — BR-187). Пустой результат НЕ
         * считается валидным для кеширования (FR-003 — этим занимается вызывающий код).
         *
         * @param tableName имя таблицы в `public`-схеме (например, `"tbl_songs"`).
         * @param database подключение к БД (`local`/`remote`/`virtual`).
         * @return список имён колонок или пустой список при ошибке.
         *
         * @see specs/243-db-table-schema-cache
         */
        private fun columnsFromDb(
            tableName: String,
            database: KaraokeConnection,
        ): List<String> {
            val sql = "SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '$tableName'"
            val connection = database.getConnection()
            if (connection == null) {
                // BR-187: SLF4J вместо println (ADR local-0005).
                log.error("Невозможно установить соединение с базой данных {} (схема {})", database.name, tableName)
                return emptyList()
            }
            var statement: Statement? = null
            var rs: ResultSet? = null

            try {
                statement = connection.createStatement()

                rs = statement.executeQuery(sql)
                val result: MutableList<String> = mutableListOf()
                while (rs.next()) {
                    result.add(rs.getString("column_name"))
                }
                return result
            } catch (e: SQLException) {
                // BR-187: SLF4J + объект исключения (ADR local-0005) — стек больше не теряется.
                AppLog.warn(
                    category = CATEGORY,
                    code = "DB-SCHEMA-001",
                    event = "db.schema.failed",
                    fields = mapOf("table" to tableName, "sqlState" to e.sqlState),
                    error = e,
                )
            } finally {
                try {
                    rs?.close()
                    statement?.close()
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "DB-CLOSE-002",
                        event = "db.close.failed",
                        fields = mapOf("table" to tableName, "stage" to "schema"),
                        error = e,
                    )
                }
            }
            return emptyList()
        }

        /**
         * Возвращает список имён колонок таблицы [tableName] в БД [database].
         *
         * Перед SQL к `information_schema.columns` проверяет [schemaCache] (FR-001):
         * - Если запись для пары `(tableName, database.name)` есть и `expiresAtMs > now` —
         *   возвращает её без сетевого round-trip (cache hit).
         * - Если записи нет или она просрочена — идёт в БД через [columnsFromDb],
         *   и (если результат не пустой) сохраняет в кеш (FR-002, FR-003).
         *
         * Если свойство `karaoke.db.schema_cache.enabled = false` в [KaraokeProperties]
         * (FR-007) — кеш не используется, каждый вызов идёт в БД (старое поведение для отладки).
         *
         * Используется из [loadList] при `ignoreUseInList = false` для построения SELECT-проекции
         * с фильтрацией колонок по `@KaraokeDbTableField(useInList = false)`.
         *
         * @param tableName имя таблицы в `public`-схеме.
         * @param database подключение к БД.
         * @return список имён колонок; пустой список при ошибке БД.
         *
         * @see specs/243-db-table-schema-cache
         * @see loadList
         */
        private fun columns(
            tableName: String,
            database: KaraokeConnection,
        ): List<String> {
            if (!isSchemaCacheEnabled()) {
                return columnsFromDb(tableName, database)
            }

            val key = tableName to database.name
            val now = System.currentTimeMillis()

            schemaCache[key]?.let { entry ->
                if (entry.expiresAtMs > now) {
                    return entry.columnNames
                }
                schemaCache.remove(key, entry)
            }

            val fresh = columnsFromDb(tableName, database)
            if (fresh.isNotEmpty()) {
                schemaCache[key] =
                    SchemaCacheEntry(
                        columnNames = fresh,
                        expiresAtMs = now + SCHEMA_CACHE_TTL_MS,
                    )
            }
            return fresh
        }

        /**
         * Сбрасывает [schemaCache] (US2). Полезно после миграций схемы
         * (`ALTER TABLE ADD/DROP COLUMN`), когда закэшированный список колонок
         * устарел, а TTL ещё не истёк.
         *
         * Четыре режима вызова (FR-005):
         * - `invalidateSchemaCache()` — полная очистка (все таблицы, все БД).
         * - `invalidateSchemaCache(tableName = "tbl_songs")` — все записи для таблицы
         *   `tbl_songs` во всех БД.
         * - `invalidateSchemaCache(database = someDb)` — все записи для БД `someDb`
         *   по всем таблицам.
         * - `invalidateSchemaCache("tbl_songs", someDb)` — ровно одна запись для пары
         *   `(tbl_songs, someDb.name)`.
         *
         * **NB**: режимы с фильтрацией по одному критерию используют
         * `ConcurrentHashMap.keys.removeAll { ... }` — это работает через iterator'а
         * view и при параллельной модификации кеша может бросить
         * `ConcurrentModificationException`. Типичный вызов — в пост-миграционном хуке
         * или тесте, без параллельных `loadList`. При сомнениях используйте полную
         * очистку `invalidateSchemaCache()`.
         *
         * Примеры:
         * ```kotlin
         * // После миграции схемы — сбросить кеш по конкретной таблице
         * KaraokeDbTable.invalidateSchemaCache(tableName = "tbl_songs")
         *
         * // Сбросить кеш для конкретной БД (например, после sync)
         * KaraokeDbTable.invalidateSchemaCache(database = LOCAL_DATABASE)
         *
         * // В тесте — полная очистка
         * KaraokeDbTable.invalidateSchemaCache()
         * ```
         *
         * @param tableName имя таблицы для фильтрации; `null` = все таблицы.
         * @param database подключение к БД для фильтрации; `null` = все БД.
         *
         * @see specs/243-db-table-schema-cache
         * @see columns
         */
        @Suppress("unused")
        fun invalidateSchemaCache(
            tableName: String? = null,
            database: KaraokeConnection? = null,
        ) {
            when {
                tableName != null && database != null ->
                    schemaCache.remove(tableName to database.name)
                tableName != null ->
                    schemaCache.keys.removeAll { it.first == tableName }
                database != null ->
                    schemaCache.keys.removeAll { it.second == database.name }
                else ->
                    schemaCache.clear()
            }
        }

        /**
         * Загрузить список записей с параметризованным `WHERE` (BR-028/100/175/182/237).
         *
         * Значения из [where] биндятся в `PreparedStatement` (`?`), а не склеиваются
         * в SQL, поэтому пользовательский ввод не может изменить структуру запроса.
         * Исторический путь со списком готовых строк ([whereList]) оставлен для
         * вызывающих, которые ещё не переведены на [SqlWhere].
         *
         * @param throwOnError `true` — SQL-ошибка (или отсутствие соединения) ПРОБРАСЫВАЕТСЯ
         *   как [SQLException] вместо пустого списка (BR-184). Нужен в путях
         *   «create-or-get»: пустой список при сбое БД неотличим от «строк нет»,
         *   и вызывающий создал бы дубликат сущности. По умолчанию `false` —
         *   историческое «мягкое» поведение для остальных вызывающих.
         *
         * @see SqlWhere
         * @see SqlWhereBuilder
         */
        fun loadList(
            clazz: KClass<*>,
            tableName: String,
            where: SqlWhere,
            limit: Int = 0,
            offset: Int = 0,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
            sync: Boolean = false,
            ignoreUseInList: Boolean = false,
            throwOnError: Boolean = false,
            orderBy: String? = null,
        ): List<KaraokeDbTable> =
            DbAvailability.withRetryOnConnectionFailure(database, "loadList:$tableName") {
                loadListInternal(
                    clazz = clazz,
                    tableName = tableName,
                    where = where,
                    limit = limit,
                    offset = offset,
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    sync = sync,
                    ignoreUseInList = ignoreUseInList,
                    throwOnError = throwOnError,
                    orderBy = orderBy,
                )
            }

        fun loadList(
            clazz: KClass<*>,
            tableName: String,
            whereList: List<String>,
            limit: Int = 0,
            offset: Int = 0,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
            sync: Boolean = false,
            ignoreUseInList: Boolean = false,
            throwOnError: Boolean = false,
            orderBy: String? = null,
        ): List<KaraokeDbTable> =
            DbAvailability.withRetryOnConnectionFailure(database, "loadList:$tableName") {
                loadListInternal(
                    clazz = clazz,
                    tableName = tableName,
                    where = SqlWhere(whereList, emptyList()),
                    limit = limit,
                    offset = offset,
                    database = database,
                    storageService = storageService,
                    storageApiClient = storageApiClient,
                    sync = sync,
                    ignoreUseInList = ignoreUseInList,
                    throwOnError = throwOnError,
                    orderBy = orderBy,
                )
            }

        @Suppress("LongMethod", "CyclomaticComplexMethod")
        private fun loadListInternal(
            clazz: KClass<*>,
            tableName: String,
            where: SqlWhere,
            limit: Int,
            offset: Int,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
            sync: Boolean,
            ignoreUseInList: Boolean,
            throwOnError: Boolean = false,
            orderBy: String? = null,
        ): List<KaraokeDbTable> {
            val connection = database.getConnection()
            if (connection == null) {
                // BR-187: SLF4J вместо println (ADR local-0005).
                AppLog.error(CATEGORY, "DB-UNAVAILABLE-002", "db.unavailable", mapOf("target" to database.name, "operation" to "loadList", "table" to tableName))
                // BR-184: «нет соединения» — это ошибка, а не «строк нет». В строгих
                // вызывающих пустой список приводил к созданию дубликата сущности.
                if (throwOnError) throw SQLException("db.unavailable: нет соединения с БД (${database.name})")
                return emptyList()
            }
            var statement: Statement? = null
            var preparedStatement: PreparedStatement? = null
            var rs: ResultSet? = null
            var sql: String

            try {
                val notInSelectList: MutableList<String> = mutableListOf()
                if (!ignoreUseInList) {
                    (clazz.primaryConstructor?.call(database as Connection, storageService, storageApiClient) as? KaraokeDbTable)?.let { tmpEntry ->
                        for (property in tmpEntry::class.members) {
                            (property.findAnnotation<KaraokeDbTableField>())?.let { karaokeDbTableFieldAnnotation ->
                                if (property is KMutableProperty<*>) {
                                    val fieldName = karaokeDbTableFieldAnnotation.name
                                    if (!karaokeDbTableFieldAnnotation.useInList) notInSelectList.add(fieldName)
                                }
                            }
                        }
                    }
                }

                val sqlSelect =
                    if (notInSelectList.isNotEmpty()) {
                        "SELECT ${
                            columns(tableName, database)
                                .filter { it !in notInSelectList }
                                .joinToString(", ") { "$tableName${if (sync) "_sync" else ""}.$it" }
                        }"
                    } else {
                        "SELECT $tableName${if (sync) "_sync" else ""}.*"
                    }
                val sqlFrom = "FROM $tableName${if (sync) "_sync" else ""}"
                sql = "$sqlSelect $sqlFrom"

                if (!where.isEmpty) sql += " WHERE ${where.joinToString(" AND ")}"
                // BR-221 (аудит #336, OpenProject #409): детерминированный порядок для
                // серверной пагинации. Без ORDER BY строки приходят в произвольном
                // порядке, и страницы перекрываются/пропускают записи.
                // ВНИМАНИЕ: значение — КОНСТАНТА из кода, не пользовательский ввод.
                if (!orderBy.isNullOrBlank()) sql += " ORDER BY $orderBy"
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
                val result: MutableList<KaraokeDbTable> = mutableListOf()
                // Пары «таблица/поле», для которых уже сообщили про NULL в NOT NULL-колонке —
                // чтобы лог не засорялся на каждой строке с аномалией.
                val nullAssignedFields: MutableSet<String> = mutableSetOf()
                while (rs.next()) {
                    val constructor = clazz.primaryConstructor
                    if (constructor != null) {
                        val entity = constructor.call(database as Connection, storageService, storageApiClient) as? KaraokeDbTable
                        if (entity != null) {
                            val kClass: KClass<out KaraokeDbTable> = entity::class

                            for (member in kClass.members) {
                                if (member is kotlin.reflect.KProperty<*>) {
                                    val property = member
                                    val karaokeDbTableFieldAnnotation = property.findAnnotation<KaraokeDbTableField>()
                                    if (karaokeDbTableFieldAnnotation != null) {
                                        if (property is KMutableProperty<*>) {
                                            val fieldName = karaokeDbTableFieldAnnotation.name

                                            if (!karaokeDbTableFieldAnnotation.useInList) notInSelectList.add(fieldName)
//                                            val fieldValue = property.getter.call(entity)
                                            property.setter.isAccessible = true
                                            try {
                                                // getInt()/getLong() возвращают 0 на SQL NULL (примитивы не могут
                                                // представить null) — для nullable Kotlin-полей (Int?/Long?) это
                                                // молча подменяет реальный null на 0, из-за чего save() потом видит
                                                // ложный diff (0 vs null) и падает на попытке записать "null" в
                                                // числовую колонку (см. баг с Subscription.idSong=null у SITE-
                                                // подписок — вся строка тихо переставала обновляться). Для полей,
                                                // не допускающих null в Kotlin, поведение не меняется.
                                                val newValue =
                                                    when (property.returnType.classifier) {
                                                        String::class -> rs.getString(fieldName)
                                                        Int::class ->
                                                            rs.getInt(fieldName).let {
                                                                if (rs.wasNull() &&
                                                                    property.returnType.isMarkedNullable
                                                                ) {
                                                                    null
                                                                } else {
                                                                    it
                                                                }
                                                            }
                                                        Long::class ->
                                                            rs.getLong(fieldName).let {
                                                                if (rs.wasNull() &&
                                                                    property.returnType.isMarkedNullable
                                                                ) {
                                                                    null
                                                                } else {
                                                                    it
                                                                }
                                                            }
                                                        Double::class ->
                                                            rs.getDouble(fieldName).let {
                                                                if (rs.wasNull() &&
                                                                    property.returnType.isMarkedNullable
                                                                ) {
                                                                    null
                                                                } else {
                                                                    it
                                                                }
                                                            }
                                                        Boolean::class ->
                                                            rs.getBoolean(fieldName).let {
                                                                if (rs.wasNull() &&
                                                                    property.returnType.isMarkedNullable
                                                                ) {
                                                                    null
                                                                } else {
                                                                    it
                                                                }
                                                            }
                                                        Timestamp::class -> rs.getTimestamp(fieldName)
                                                        Float::class ->
                                                            rs.getFloat(fieldName).let {
                                                                if (rs.wasNull() &&
                                                                    property.returnType.isMarkedNullable
                                                                ) {
                                                                    null
                                                                } else {
                                                                    it
                                                                }
                                                            }
                                                        else -> rs.getString(fieldName)
                                                    }
                                                // SQL NULL в поле, объявленном в Kotlin как non-null: сеттер НЕ
                                                // вызываем — остаётся значение по умолчанию из конструктора.
                                                // Раньше здесь бросался NPE («Parameter specified as non-null is
                                                // null: method …setLastAlbumProcessed, parameter <set-?>») на
                                                // ЛЮБОЙ строке с NULL в таком поле. Этот NPE не PSQLException —
                                                // catch (_: PSQLException) его не брал, поэтому падала загрузка
                                                // ВСЕЙ таблицы, а с ней — весь target синхронизации: автор с
                                                // last_album_processed=NULL ронял и авторов, и альбомы (FK
                                                // albums.author_id), и песни (FK songs.album_id) — инцидент
                                                // 2026-11-14 (KARAOKE-429, прод: 34 песни не доехали).
                                                if (shouldAssignColumnValue(
                                                        newValue,
                                                        property.returnType.isMarkedNullable,
                                                    )
                                                ) {
                                                    property.setter.call(entity, newValue)
                                                } else {
                                                    // Аномалия данных (NULL в NOT NULL-колонке) — один раз на
                                                    // пару «таблица/поле», чтобы не заспамить лог на каждой строке.
                                                    if (nullAssignedFields.add("$tableName.$fieldName")) {
                                                        AppLog.warn(
                                                            category = CATEGORY,
                                                            code = "DB-READ-003",
                                                            event = "db.read.null.in.not.null.column",
                                                            fields = mapOf("table" to tableName, "field" to fieldName),
                                                        )
                                                    }
                                                }
                                            } catch (_: PSQLException) {
                                                // Колонка не попала в SELECT (useInList=false) — пропускаем поле.
                                            } catch (e: Exception) {
                                                // Одна «плохая» строка/поле не должна ронять загрузку ВСЕЙ
                                                // таблицы: иначе один битый рекорд отключает target целиком.
                                                AppLog.warn(
                                                    category = CATEGORY,
                                                    code = "DB-READ-004",
                                                    event = "db.read.field.failed",
                                                    fields = mapOf("table" to tableName, "field" to fieldName),
                                                    error = e,
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            result.add(entity)
                        }
                    }
                }

                return result
            } catch (e: SQLException) {
                // KARAOKE-481: ошибки уровня соединения (SQLState класс `08`,
                // 57P01/02/03, сокетные/EOF-исключения в цепочке cause) пробрасываются
                // наверх НЕЗАВИСИМО от throwOnError — так обёртка
                // DbAvailability.withRetryOnConnectionFailure (KARAOKE-386) делает
                // один прозрачный повтор (DB-RETRY-001) на свежем соединении, а сбой
                // соединения не неотличим от «строк нет» (BR-184). Дефект до правки:
                // нестрогой режим глотал ошибку, логировал DB-READ-001 и возвращал
                // emptyList() — повтор не выполнялся (замер 2026-12-31: 59 ошибок
                // чтения за неделю, 0 событий DB-RETRY-001).
                // Ошибки SQL-логики (23505, 42601 и т.п.) не трогаются: не повторяются
                // и не маскируются (FR-003).
                if (DbAvailability.isConnectionFailure(e)) {
                    // BR-274/specs/236: помечаем соединение битым — следующий
                    // getConnection() в этом потоке откроет новый канал.
                    database.markConnectionBroken()
                    throw e
                }
                // BR-187: SLF4J + объект исключения (ADR local-0005).
                AppLog.warn(
                    category = CATEGORY,
                    code = "DB-READ-001",
                    event = "db.read.failed",
                    fields = mapOf("table" to tableName, "sqlState" to e.sqlState),
                    error = e,
                )
                // BR-184: в строгом режиме сбой чтения НЕ выглядит как «строк нет».
                if (throwOnError) throw e
            } finally {
                try {
                    rs?.close() // close result set
                    statement?.close() // close statement
                    preparedStatement?.close() // close prepared statement
                } catch (e: SQLException) {
                    // BR-187: SLF4J вместо printStackTrace (ADR local-0005).
                    AppLog.warn(
                        category = CATEGORY,
                        code = "DB-CLOSE-002",
                        event = "db.close.failed",
                        fields = mapOf("table" to tableName, "stage" to "read"),
                        error = e,
                    )
                }
            }
            return emptyList()
        }

        fun loadById(
            clazz: KClass<*>,
            args: List<Any?> = emptyList(),
            tableName: String,
            id: Long,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
            sync: Boolean = false,
        ): KaraokeDbTable? =
            loadList(
                clazz = clazz,
                tableName = tableName,
                whereList = listOf("$tableName${if (sync) "_sync" else ""}.id=$id"),
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
                sync = sync,
                ignoreUseInList = true,
            ).firstOrNull()

        fun loadByIds(
            clazz: KClass<*>,
            tableName: String,
            ids: List<Long>,
            database: KaraokeConnection,
            storageService: KaraokeStorageService,
            storageApiClient: StorageApiClient,
            sync: Boolean = false,
        ): List<KaraokeDbTable> {
            if (ids.isEmpty()) return emptyList()
            return loadList(
                clazz = clazz,
                tableName = tableName,
                whereList = listOf("$tableName${if (sync) "_sync" else ""}.id IN (${ids.joinToString(",")})"),
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
                sync = sync,
                ignoreUseInList = true,
            )
        }

        fun createDbInstance(
            entity: KaraokeDbTable,
            database: KaraokeConnection,
        ): KaraokeDbTable? {
            val sql = entity.getSqlToInsert()

            val connection = database.getConnection()
            if (connection == null) {
                // BR-187: SLF4J вместо println (ADR local-0005).
                log.error("Невозможно установить соединение с базой данных {} (вставка {})", database.name, entity.getTableName())
                return null
            }
            val ps = connection.prepareStatement(sql)
            try {
                ps.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS)
            } catch (e: Exception) {
                // BR-181 (аудит #336): SQLState теперь в журнале — «тихий null» из-за
                // нарушения UNIQUE больше не выглядит как штатный результат. Для
                // нарушения уникальности (23505) это ожидаемая гонка (проигравший
                // INSERT), для остальных — ошибка, и она видна в логе.
                val sqlState = (e as? SQLException)?.sqlState
                if (sqlState == UNIQUE_VIOLATION_SQL_STATE) {
                    log.info(
                        "createDbInstance: запись в {} уже существует (UNIQUE-нарушение) — ожидаемая гонка",
                        entity.getTableName(),
                    )
                } else {
                    log.error(
                        "createDbInstance: сбой вставки в {} (sqlState={}): {}",
                        entity.getTableName(),
                        sqlState,
                        e.message,
                        e,
                    )
                }
                // Проверяем последнее значение сиквенса и айдишника таблицы. Важно: каждый executeQuery —
                // на СВОЁМ Statement, иначе второй executeQuery на том же Statement закрывает ResultSet
                // первого (по контракту JDBC) и lastId всегда читался бы как 0 — самолечение дрейфа
                // сиквенса (после SERVER_TO_LOCAL sync с OVERRIDING SYSTEM VALUE) никогда не срабатывало.
                val lastId =
                    connection.createStatement().use { st ->
                        st.executeQuery("select max(id) as last_value from ${entity.getTableName()};").use { rs ->
                            if (rs.next()) rs.getLong("last_value") else 0
                        }
                    }
                val lastSeq =
                    connection.createStatement().use { st ->
                        st.executeQuery("select last_value from ${entity.getTableName()}_id_seq;").use { rs ->
                            if (rs.next()) rs.getLong("last_value") else 0
                        }
                    }
                if (lastSeq < lastId) {
                    connection.createStatement().use {
                        it.execute("alter sequence ${entity.getTableName()}_id_seq restart with ${lastId + 1};")
                    }
                    ps.executeUpdate(sql, Statement.RETURN_GENERATED_KEYS)
                }
            }
            val rs = ps.generatedKeys

            val result =
                if (rs.next() && entity.id <= 0) {
                    entity.id = rs.getLong(1)
                    entity
                } else {
                    null
                }

            ps.close()
            result?.let {
                val messageRecordAdd =
                    SseNotification.recordAdd(
                        RecordAddMessage(
                            tableName = entity.getTableName(),
                            recordId = result.id,
                            databaseName = database.name,
                            record = result.toDTO(),
                        ),
                    )
                SNS.send(messageRecordAdd)
            }

            return result
        }

        fun getListHashes(
            tableName: String,
            database: KaraokeConnection,
            whereText: String = "",
        ): List<RecordHash>? =
            DbAvailability.withRetryOnConnectionFailure(database, "getListHashes:$tableName") {
                getListHashesOnce(tableName, database, whereText)
            }

        private fun getListHashesOnce(
            tableName: String,
            database: KaraokeConnection,
            whereText: String = "",
        ): List<RecordHash>? {
            var result: MutableList<RecordHash>? = mutableListOf()
            val sql = "SELECT id, recordhash FROM $tableName $whereText"

            val connection = database.getConnection()
            if (connection == null) {
                // BR-187: SLF4J вместо println (ADR local-0005).
                AppLog.error(CATEGORY, "DB-UNAVAILABLE-002", "db.unavailable", mapOf("target" to database.name, "operation" to "getListHashes", "table" to tableName))
                return null
            }
            var statement: Statement? = null
            var rs: ResultSet? = null

            try {
                statement = connection.createStatement()

                // BR-187: SLF4J вместо println (ADR local-0005).
                log.debug("Запрос хешей для таблицы {}", tableName)
                rs = statement.executeQuery(sql)
                var cnt = 0
                while (rs.next()) {
                    cnt++
                    result!!.add(RecordHash(id = rs.getLong("id"), recordhash = rs.getString("recordhash")))
                }
                log.debug("Получено хешей для таблицы {}: {}", tableName, cnt)
            } catch (e: SQLException) {
                // BR-187: SLF4J + объект исключения (ADR local-0005).
                AppLog.warn(
                    category = CATEGORY,
                    code = "DB-HASHES-001",
                    event = "db.hashes.failed",
                    fields = mapOf("table" to tableName, "sqlState" to e.sqlState),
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
                        code = "DB-CLOSE-002",
                        event = "db.close.failed",
                        fields = mapOf("table" to tableName, "stage" to "hashes"),
                        error = e,
                    )
                }
            }
            return result
        }

        @Suppress("unused")
        fun getTotalCount(
            tableName: String,
            database: KaraokeConnection,
        ): Int =
            DbAvailability.withRetryOnConnectionFailure(database, "getTotalCount:$tableName") {
                getTotalCountOnce(tableName, database)
            }

        private fun getTotalCountOnce(
            tableName: String,
            database: KaraokeConnection,
        ): Int {
            val sql = "SELECT COUNT(*) AS total_count FROM $tableName;"
            val connection = database.getConnection()
            if (connection == null) {
                // BR-187: SLF4J вместо println (ADR local-0005).
                AppLog.error(CATEGORY, "DB-UNAVAILABLE-002", "db.unavailable", mapOf("target" to database.name, "operation" to "getTotalCount", "table" to tableName))
                return -1
            }
            var statement: Statement? = null
            var rs: ResultSet? = null

            try {
                statement = connection.createStatement()
                rs = statement.executeQuery(sql)
                while (rs.next()) {
                    return rs.getInt("total_count")
                }
            } catch (e: SQLException) {
                // BR-187: SLF4J + объект исключения (ADR local-0005).
                AppLog.warn(
                    category = CATEGORY,
                    code = "DB-COUNT-001",
                    event = "db.count.failed",
                    fields = mapOf("table" to tableName, "sqlState" to e.sqlState),
                    error = e,
                )
            } finally {
                try {
                    rs?.close() // close result set
                    statement?.close() // close statement
                } catch (e: SQLException) {
                    AppLog.warn(
                        category = CATEGORY,
                        code = "DB-CLOSE-002",
                        event = "db.close.failed",
                        fields = mapOf("table" to tableName, "stage" to "count"),
                        error = e,
                    )
                }
            }
            return -1
        }

        fun getDiff(
            entityA: KaraokeDbTable?,
            entityB: KaraokeDbTable?,
        ): List<RecordDiff> {
            val result: MutableList<RecordDiff> = mutableListOf()
            if (entityA != null && entityB != null) {
                val kClassEntityA: KClass<out KaraokeDbTable> = entityA::class
                // Pass 451: сортируем по имени колонки (annotation.name) для детерминированного
                // порядка UPDATE-колонок. Без сортировки порядок зависел от reflection
                // (kClassEntityA.members) — JVM НЕ гарантирует порядок. Это могло приводить к
                // нестабильному recordhash и race-condition в two-DB sync.
                val sortedMembers =
                    kClassEntityA.members
                        .filterIsInstance<kotlin.reflect.KProperty<*>>()
                        .sortedBy { it.findAnnotation<KaraokeDbTableField>()?.name ?: "" }
                for (property in sortedMembers) {
                    val karaokeDbTableFieldAnnotation = property.findAnnotation<KaraokeDbTableField>()
                    if (karaokeDbTableFieldAnnotation != null) {
                        if (karaokeDbTableFieldAnnotation.useInDiff) {
                            val fieldValueA = property.getter.call(entityA)
                            val fieldValueB = property.getter.call(entityB)
                            if (fieldValueA != fieldValueB) {
                                result.add(RecordDiff(karaokeDbTableFieldAnnotation.name, fieldValueA, fieldValueB))
                            }
                        }
                    }
                }
            }
            return result
        }

        fun delete(
            tableName: String,
            id: Long,
            database: KaraokeConnection,
            sync: Boolean = false,
        ): Boolean {
            val connection = database.getConnection()
            if (connection == null) {
                // BR-187: SLF4J вместо println (ADR local-0005).
                log.error("Невозможно установить соединение с базой данных {} (удаление {})", database.name, tableName)
                return false
            }
            try {
                val sql = "DELETE FROM $tableName${if (sync) "_sync" else ""} WHERE id = ?"
                val ps = connection.prepareStatement(sql)
                ps.setLong(1, id)
                ps.executeUpdate()
                ps.close()
                return true
            } catch (e: Exception) {
                // BR-187: SLF4J + объект исключения (ADR local-0005).
                AppLog.warn(
                    category = CATEGORY,
                    code = "DB-DELETE-001",
                    event = "db.delete.failed",
                    fields = mapOf("table" to tableName, "id" to id),
                    error = e,
                )
            }
            return false
        }

        // Батч-удаление по списку id (используется «Удалить все одобренные» в ЛК и в админке —
        // editor-tasks US-4/US-5). Один SQL round-trip вместо N; на PostgreSQL `id = ANY(?)` через
        // createArrayOf("BIGINT", ...) — стандартный паттерн для batch DELETE, эквивалент
        // `id IN (1,2,3)` без склейки-строк и без N+1. Возвращает количество ФАКТИЧЕСКИ удалённых строк
        // (PostgreSQL `executeUpdate()`). Пустой список → 0 без SQL.
        //
        // @see archive/docs/features/editor-tasks.md
        fun deleteIn(
            tableName: String,
            ids: List<Long>,
            database: KaraokeConnection,
            sync: Boolean = false,
        ): Int {
            if (ids.isEmpty()) return 0
            val connection = database.getConnection()
            if (connection == null) {
                // BR-187: SLF4J вместо println (ADR local-0005).
                log.error("Невозможно установить соединение с базой данных {} (батч-удаление {})", database.name, tableName)
                return 0
            }
            return try {
                val sql = "DELETE FROM $tableName${if (sync) "_sync" else ""} WHERE id = ANY(?)"
                val ps = connection.prepareStatement(sql)
                ps.setArray(1, connection.createArrayOf("BIGINT", ids.toTypedArray()))
                val n = ps.executeUpdate()
                ps.close()
                n
            } catch (e: Exception) {
                // BR-187: SLF4J + объект исключения (ADR local-0005).
                AppLog.warn(
                    category = CATEGORY,
                    code = "DB-DELETE-002",
                    event = "db.delete.failed",
                    fields = mapOf("table" to tableName, "count" to ids.size),
                    error = e,
                )
                0
            }
        }
    }
}

/**
 * Биндит значение [RecordDiff] в `PreparedStatement` (BR-176, аудит #336).
 *
 * Раньше `null` уходил в ветку `else -> ps.setString(index, null.toString())`,
 * то есть в SQL писалась строка `'null'`. Для `timestamp`/`boolean`-колонки
 * PostgreSQL отвечал `invalid input syntax for type timestamp: "null"`,
 * `executeUpdate()` падал, исключение гасилось — и терялся весь пакет правок
 * одного `save()` (UPDATE собирается одним `SET`). Тип NULL берётся по
 * прежнему значению колонки (`RecordDiff.recordDiffValueOld`).
 */
internal fun bindRecordDiffValue(
    ps: PreparedStatement,
    index: Int,
    diff: RecordDiff,
) {
    val value = diff.recordDiffValueNew
    if (value == null) {
        ps.setNull(index, sqlTypeForNull(diff.recordDiffValueOld))
        return
    }
    when (value) {
        is String -> ps.setString(index, value)
        is Long -> ps.setLong(index, value)
        is Int -> ps.setInt(index, value)
        is Double -> ps.setDouble(index, value)
        is Float -> ps.setFloat(index, value)
        is Timestamp -> ps.setTimestamp(index, value)
        is Boolean -> ps.setBoolean(index, value)
        else -> ps.setString(index, value.toString())
    }
}

/**
 * Решение по одному полю при чтении строки: вызывать ли Kotlin-сеттер.
 *
 * SQL NULL в колонке, объявленной в Kotlin как non-null, сеттеру передать НЕЛЬЗЯ —
 * `property.setter.call(entity, null)` бросает NPE («Parameter specified as
 * non-null is null: method …setLastAlbumProcessed, parameter <set-?>»). Такой NPE
 * не является `PSQLException`, поэтому прежний `catch (_: PSQLException)` его не
 * перехватывал — падала загрузка ВСЕЙ таблицы, а с ней весь target синхронизации
 * (инцидент 2026-11-14, KARAOKE-429: автор с `last_album_processed=NULL` ронял
 * и авторов, и альбомы, и песни на проде).
 *
 * @param value значение из ResultSet (`null` = SQL NULL)
 * @param isMarkedNullable объявлено ли Kotlin-поле nullable
 * @return true — значение можно передать сеттеру; false — сеттер пропускается,
 *   остаётся значение по умолчанию из конструктора
 */
internal fun shouldAssignColumnValue(
    value: Any?,
    isMarkedNullable: Boolean,
): Boolean = value != null || isMarkedNullable

/** SQL-тип для null-значения по типу прежнего значения колонки (BR-176). */
internal fun sqlTypeForNull(oldValue: Any?): Int =
    when (oldValue) {
        is Timestamp -> Types.TIMESTAMP
        is Boolean -> Types.BOOLEAN
        is Long -> Types.BIGINT
        is Int -> Types.INTEGER
        is Double -> Types.DOUBLE
        is Float -> Types.REAL
        is String -> Types.VARCHAR
        else -> Types.NULL
    }
