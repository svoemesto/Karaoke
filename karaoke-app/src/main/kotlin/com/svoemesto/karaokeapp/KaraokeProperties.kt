@file:Suppress("ktlint:standard:max-line-length")

package com.svoemesto.karaokeapp

import com.svoemesto.karaokeapp.mlt.MltObjectType
import com.svoemesto.karaokeapp.mlt.MltShape
import com.svoemesto.karaokeapp.mlt.MltText
import com.svoemesto.karaokeapp.mlt.setting
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.awt.Color
import java.awt.Font
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.*
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

const val PATH_TO_KARAOKE_PROPERTIES_FILE = "/sm-karaoke/system/Karaoke.properties"

/**
 * Класс Karaoke Properties.
 *
 * @see archive/docs/features/async-process-queue.md
 */
class KaraokeProperties {
    companion object {
        /**
         * BR-244/P-05-01: один писатель на файл. Писателей несколько и в разных потоках
         * (админский `/api/properties/setproperty`, `TelegramUpdatesConsumer`, очередь
         * `KaraokeProcessWorker`, `VkIdTokenRefreshScheduler`), а `set()` менял общий `HashMap`
         * и сразу переписывал весь файл по общему пути `Karaoke.properties.tmp`. Итог — тихая
         * потеря настройки, `NoSuchFileException` на `Files.move` и порча файла при чтении
         * карты во время её изменения. Блокировка охватывает «изменить карту → закодировать →
         * записать»; `set()` внутри уже держит её, поэтому `savePropertiesMap()` вызывается
         * из-под неё же (ReentrantLock это допускает).
         */
        private val propertiesWriteLock = ReentrantLock()

        /**
         * BR-249: категория для ошибок записи файла настроек. Зарегистрирована в
         * `knowledge/domains/monitoring/components/log-categories.md`
         * (`infra.settings.write`).
         */
        private val log: org.slf4j.Logger = org.slf4j.LoggerFactory.getLogger("infra.settings.write")

        fun pathToFile(): String = PATH_TO_KARAOKE_PROPERTIES_FILE

        /**
         * BR-248: «предпринята ли попытка загрузки» — флаг, который читается и пишется
         * из разных потоков. Без `volatile` компилятор и JVM имели право не увидеть
         * запись `true` в одном потоке и выполнить загрузку повторно в другом.
         *
         * Флаг ставится ПОСЛЕ наполнения карты. Запись в `volatile`-поле после
         * заполнения карты работает как «release barrier»: читатель, увидевший
         * `true` (volatile-чтение = «acquire barrier»), гарантированно увидит и
         * полностью заполненную карту. Раньше флаг ставился ДО наполнения, и
         * читатель мог увидеть «загрузка выполнена» при полупустой карте.
         *
         * Нужна, чтобы при НЕудачной загрузке (битый файл) `get()` не перечитывал
         * файл на каждое обращение к любому свойству: раньше исключение разбора
         * молча проглатывалось, карта оставалась пустой, и `get()`
         * (`if (karaokePropertiesMap.isEmpty())`) запускал загрузку заново при
         * каждом чтении — то есть на битом файле каждое чтение свойства тянуло
         * чтение файла с диска.
         */
        @Volatile
        private var propertiesLoadAttempted = false

        @OptIn(ExperimentalSerializationApi::class)
        fun loadPropertiesMap() {
            // BR-248: двойная проверка — быстрый путь (volatile-чтение без
            // блокировки) и медленный путь (под блокировкой — повторная проверка).
            if (propertiesLoadAttempted) return
            propertiesWriteLock.withLock {
                loadPropertiesMapLocked()
            }
        }

        private fun loadPropertiesMapLocked() {
            if (propertiesLoadAttempted) return

            val file = File(pathToFile())
            if (!file.exists()) {
                listKaraokeProperties.forEach { karaokePropertiesMap[it.key] = it.defaultValue }
                propertiesLoadAttempted = true
                savePropertiesMap()
                return
            }

            // BR-250: разбор — ПОСТРОЧНО. Одна битая строка не должна отбрасывать
            // весь файл (остальные ~150 настроек терялись бы молча). Битые строки
            // пропускаются с предупреждением (ключ/номер строки), рабочие — грузятся.
            val parsed = readPropertiesFileTolerant(file)
            val loaded =
                parsed.values.ifEmpty {
                    // Ни одной рабочей строки — пробуем резервную копию (как раньше).
                    readPropertiesFile(backupFileFor(file))?.also {
                        // Основной файл не разобрался, а резервная копия — да. Работаем на копии,
                        // но говорим об этом громко: молчаливый откат к дефолтам (как было раньше)
                        // означает тихую потерю ВСЕХ настроек, включая выставленные оператором.
                        println(
                            "KaraokeProperties: файл ${file.name} не разобрался, значения взяты из резервной " +
                                "копии ${backupFileFor(file).name}. Проверьте основной файл.",
                        )
                    }
                }

            if (loaded == null) {
                println(
                    "KaraokeProperties: не удалось прочитать ни ${file.name}, ни его резервную копию — работаем " +
                        "на дефолтах. Файл будет перезаписан только при следующем изменении настройки.",
                )
                // BR-250: дефолты всех зарегистрированных ключей заполняются ДО
                // первой записи — иначе первая же запись свойства создавала бы файл
                // только из одного изменённого ключа, а остальные настройки (в т.ч.
                // заданные оператором вручную) были бы стёрты навсегда.
                listKaraokeProperties.forEach { karaokePropertiesMap[it.key] = it.defaultValue }
                propertiesLoadAttempted = true
                return
            }
            loaded.forEach { (key, value) -> karaokePropertiesMap[key] = value }
            propertiesLoadAttempted = true
        }

        /**
         * BR-249: результат записи файла должен быть НАБЛЮДАЕМ.
         *
         * Раньше `savePropertiesMap()` ловил `Exception` и печатал одну строку в
         * stdout, а `set()` возвращал `Unit`. Поэтому `POST /api/properties/setproperty`
         * отвечал `200 OK` и рассылал SSE «Свойство установлено», даже если файл
         * НЕ записан (нет каталога, read-only ФС, нет места, ошибка `Files.move`).
         * Значение оставалось только в памяти и исчезало при рестарте — причём без
         * единого признака в ответе.
         *
         * Теперь метод возвращает `Boolean`: `false` — файл не записан. Ошибка
         * пишется в SLF4J **со стеком** (категория `infra.settings.write`).
         */
        fun savePropertiesMap(): Boolean =
            propertiesWriteLock.withLock {
                try {
                    // BR-247: права 600 выставляются внутри writePropertiesFileAtomic — на
                    // временный файл ДО атомарного move, чтобы файл с секретами ни мгновения
                    // не был доступен на чтение всем. Внешний `chmod 666` после записи убран.
                    writePropertiesFileAtomic(File(pathToFile()), encodePropertiesMap(karaokePropertiesMap))
                    true
                } catch (e: Exception) {
                    log.error("KaraokeProperties: не удалось сохранить файл ${pathToFile()}", e)
                    false
                }
            }

        fun getString(key: String): String = get(key)?.let { it as String } ?: ""

        // specs/674-kortege-execution: defaultValue у числовых свойств — Int (24, 60…),
        // поэтому `it as Long` падал ClassCastException на первом же чтении Long-свойства
        // (janitor: `queue.tuple.temp_ttl_hours`). Приводим Number/String, а не кастуем.
        fun getLong(key: String): Long =
            when (val value = get(key)) {
                is Number -> value.toLong()
                is String -> value.toLongOrNull() ?: 0L
                else -> 0L
            }

        fun getInt(key: String): Int =
            when (val value = get(key)) {
                is Number -> value.toInt()
                is String -> value.toIntOrNull() ?: 0
                else -> 0
            }

        fun getDouble(key: String): Double = get(key)?.let { it as Double } ?: 0.0

        fun getBoolean(key: String): Boolean = get(key)?.let { it as Boolean } ?: false

        fun get(key: String): Any? {
            if (karaokePropertiesMap.isEmpty()) loadPropertiesMap()
            return if (karaokePropertiesMap.containsKey(key = key)) {
                karaokePropertiesMap[key]
            } else {
                listKaraokeProperties.firstOrNull { it.key == key }?.defaultValue
            }
        }

        fun types(): List<String> =
            listOf(
                "Long",
                "Int",
                "Double",
                "Boolean",
                "String",
            )

        fun getDTO(key: String): KaraokePropertyDTO {
            val value = get(key) ?: return KaraokePropertyDTO()
            val defaultValue = listKaraokeProperties.firstOrNull { it.key == key }?.defaultValue ?: return KaraokePropertyDTO()
            val type: String =
                when (defaultValue) {
                    is Long -> "Long"
                    is Int -> "Int"
                    is Double -> "Double"
                    is Boolean -> "Boolean"
                    else -> "String"
                }
            return KaraokePropertyDTO(
                key = key,
                value = value.toString(),
                defaultValue = defaultValue.toString(),
                description = listKaraokeProperties.firstOrNull { it.key == key }?.description ?: "",
                type = type,
            )
        }

        fun getDTOs(): List<KaraokePropertyDTO> = listKaraokeProperties.map { getDTO(it.key) }

        fun loadList(args: Map<String, String> = emptyMap()): List<KaraokePropertyDTO> {
            var lst = getDTOs()
            if (args.containsKey("key")) lst = lst.filter { it.key.contains(args["key"]!!) }
            if (args.containsKey("value")) lst = lst.filter { it.value.contains(args["value"]!!) }
            if (args.containsKey("default_value")) lst = lst.filter { it.defaultValue.contains(args["default_value"]!!) }
            if (args.containsKey("description")) lst = lst.filter { it.description.contains(args["description"]!!) }
            if (args.containsKey("type")) lst = lst.filter { it.type.contains(args["type"]!!) }
            return lst
        }

        /**
         * BR-249: `set()` теперь возвращает признак успеха ЗАПИСИ на диск.
         *
         * `false` — значение не сохранено (ошибка ФС/каталога/`Files.move`).
         * В этом случае значение откатывается в карте: иначе карта в памяти и файл
         * на диске разошлись бы, и после рестарта настройка «откатилась» бы
         * молча.
         */
        fun set(
            key: String,
            value: Any,
        ): Boolean =
            propertiesWriteLock.withLock {
                val valueInMap = get(key)
                if (valueInMap == null || valueInMap == value) {
                    return@withLock true
                }
                val previousValue = valueInMap
                karaokePropertiesMap[key] = value
                val saved = savePropertiesMap()
                if (!saved) {
                    // Откат: в памяти значение не должно пережить неудачную запись.
                    karaokePropertiesMap[key] = previousValue
                    log.error(
                        "KaraokeProperties: свойство «$key» не сохранено — значение в памяти откачено",
                    )
                }
                saved
            }

        /**
         * BR-245: разбор строкового значения по ТИПУ свойства.
         *
         * Раньше `stringValue.toLong()`/`toInt()`/`toDouble()` бросали
         * `NumberFormatException` (→ 500 на `/api/properties/setproperty`), а
         * `toBoolean()` тихо превращал ЛЮБУЮ строку в `false` (кроме «true») —
         * опечатка в значении молча выключала фичу.
         *
         * Теперь: число разбирается через `toXxxOrNull()` (нечисло → 400 с
         * причиной), boolean — явным списком `true/false/1/0/yes/no/on/off`
         * (иначе → 400 с причиной), неизвестный ключ → 404.
         *
         * @throws KaraokePropertyValueException значение не соответствует типу.
         * @throws KaraokePropertyUnknownKeyException ключ не зарегистрирован.
         */
        fun setFromString(
            key: String,
            stringValue: String,
        ): Boolean {
            val property =
                listKaraokeProperties.firstOrNull { it.key == key }
                    ?: throw KaraokePropertyUnknownKeyException(key)
            val defaultValue = property.defaultValue
            val value: Any =
                when (defaultValue) {
                    is Long ->
                        stringValue.trim().toLongOrNull()
                            ?: throw KaraokePropertyValueException(key, stringValue, "Long")
                    is Int ->
                        stringValue.trim().toIntOrNull()
                            ?: throw KaraokePropertyValueException(key, stringValue, "Int")
                    is Double ->
                        stringValue.trim().toDoubleOrNull()
                            ?: throw KaraokePropertyValueException(key, stringValue, "Double")
                    is Boolean -> parseBooleanStrict(key, stringValue)
                    else -> stringValue
                }
            return set(key, value)
        }

        /**
         * BR-245: явный разбор boolean. `String.toBoolean()` возвращает `true`
         * только для строки «true» (регистр-зависимо), а всё остальное — `false`.
         * Опечатка («tru», «да», «1») молча выключала фичу.
         */
        private fun parseBooleanStrict(
            key: String,
            stringValue: String,
        ): Boolean =
            when (stringValue.trim().lowercase()) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> throw KaraokePropertyValueException(key, stringValue, "Boolean")
            }

        fun setDefault(key: String) {
            val defaultValue = listKaraokeProperties.firstOrNull { it.key == key }?.defaultValue
            if (defaultValue !== null) set(key, defaultValue)
        }
    }
}

/** Файл резервной копии рядом с основным: `<имя>.bak`. */
internal fun backupFileFor(target: File): File = File(target.parentFile, "${target.name}.bak")

/**
 * Кодирует карту свойств в формат файла: одна строка на параметр, каждая строка —
 * Base64 от JSON `{key, value}`. Чистая функция — под тестом.
 */
internal fun encodePropertiesMap(map: Map<String, Any>): String =
    map
        .map { (key, value) ->
            Base64.getEncoder().encodeToString(
                Json
                    .encodeToString(
                        KaraokePropertySerializable.serializer(),
                        KaraokePropertySerializable.create(key = key, value = value),
                    ).toByteArray(),
            )
        }.joinToString("\n")

/**
 * Разбирает содержимое файла в карту. Бросает исключение, если строка не разбирается:
 * решение «попробовать резервную копию или работать на дефолтах» принимает вызывающий
 * ([KaraokeProperties.loadPropertiesMap]), а не этот разбор.
 */
@OptIn(ExperimentalSerializationApi::class)
internal fun decodePropertiesMap(content: String): Map<String, Any> =
    content
        .split("\n")
        .filter { it != "" }
        .associate { line ->
            val kps =
                Json.decodeFromStream(
                    KaraokePropertySerializable.serializer(),
                    ByteArrayInputStream(Base64.getDecoder().decode(line)),
                )
            kps.key to kps.value()
        }

/**
 * Читает и разбирает файл свойств. `null` — файла нет или он не разбирается
 * (исключение наружу не выпускается: вызывающий сам решает, что делать).
 */
internal fun readPropertiesFile(file: File): Map<String, Any>? =
    if (!file.exists()) {
        null
    } else {
        try {
            decodePropertiesMap(file.readText())
        } catch (_: Exception) {
            null
        }
    }

/**
 * BR-250: построчный разбор файла свойств.
 *
 * Раньше `decodePropertiesMap` использовал `associate { … }` — ОДНА битая строка
 * (не Base64, не JSON, обрезанная при аварийной записи) отбрасывала ВЕСЬ файл:
 * все ~150 настроек, включая выставленные оператором, молча откатывались к
 * дефолтам, а первая же последующая запись затирала их дефолтами.
 *
 * Теперь битые строки пропускаются по одной, с предупреждением (номер строки и
 * причина), рабочие строки грузятся. Результат: одна испорченная строка стоит
 * одного параметра, а не всех.
 *
 * @return карта разобранных значений (может быть пустой, если биты ВСЕ строки).
 */
@OptIn(ExperimentalSerializationApi::class)
internal fun readPropertiesFileTolerant(file: File): TolerantParseResult {
    if (!file.exists()) return TolerantParseResult(emptyMap(), 0, emptyList())
    val lines =
        try {
            file.readText().split("\n")
        } catch (e: Exception) {
            return TolerantParseResult(emptyMap(), 0, listOf("файл не прочитан: ${e.message}"))
        }
    val values = mutableMapOf<String, Any>()
    val problems = mutableListOf<String>()
    var broken = 0
    lines.forEachIndexed { index, line ->
        if (line.isBlank()) return@forEachIndexed
        try {
            val kps =
                Json.decodeFromStream(
                    KaraokePropertySerializable.serializer(),
                    ByteArrayInputStream(Base64.getDecoder().decode(line.trim())),
                )
            values[kps.key] = kps.value()
        } catch (e: Exception) {
            broken++
            problems.add("строка ${index + 1}: ${e::class.simpleName}: ${e.message}")
        }
    }
    return TolerantParseResult(values, broken, problems)
}

/**
 * BR-250: результат построчного разбора файла свойств.
 *
 * @property values разобранные значения (пропущены битые строки).
 * @property brokenCount сколько строк не разобралось.
 * @property problems список причин (номер строки + сообщение) — для лога.
 */
internal data class TolerantParseResult(
    val values: Map<String, Any>,
    val brokenCount: Int,
    val problems: List<String>,
)

/**
 * Пишет [content] в [target] АТОМАРНО и со снятием копии предыдущей версии.
 *
 * Зачем (Pass 468). Раньше было `File(target).writeText(...)` — запись «на месте»:
 * файл сначала усекается, потом пишется. Падение процесса в этот момент (SIGKILL,
 * OOM-kill контейнера, отключение питания) оставляло ЧАСТИЧНО записанный файл, а
 * `loadPropertiesMap` молча проглатывал ошибку разбора — и все ~150 параметров,
 * включая настроенные оператором, откатывались к дефолтам, после чего перезаписывались
 * ими же. Один провал записи превращался в безвозвратную потерю настроек.
 *
 * Теперь: содержимое пишется во временный файл рядом и переименовывается поверх
 * (`ATOMIC_MOVE` — на одной ФС это атомарная операция), а перед заменой снимается
 * копия предыдущей версии в `<имя>.bak` для отката.
 */
private val propertiesFileWriteLock = Any()

internal fun writePropertiesFileAtomic(
    target: File,
    content: String,
) {
    // BR-244: низкоуровневая запись тоже сериализуется — функция вызывается и напрямую
    // (тесты/скрипты), а не только из `savePropertiesMap()` под `propertiesWriteLock`.
    synchronized(propertiesFileWriteLock) {
        writePropertiesFileAtomicLocked(target, content)
    }
}

private fun writePropertiesFileAtomicLocked(
    target: File,
    content: String,
) {
    val dir = target.parentFile ?: File(".")
    // BR-244: временный файл уникален на вызов. Общий `<имя>.tmp` означал, что два писателя
    // (в т.ч. из разных процессов) затирали друг другу содержимое, а второй `Files.move`
    // падал на уже несуществующем файле — настройка оставалась только в памяти.
    val tmp = Files.createTempFile(dir.toPath(), "${target.name}.", ".tmp")
    try {
        if (target.exists()) {
            val backup = backupFileFor(target)
            // BR-247: .bak — копия того же файла с токенами/паролями. Раньше он создавался
            // с umask-овыми 644 (читаем всем). Теперь копия пишется во временный файл,
            // получает 600 и только потом публикуется под именем .bak, поэтому окна
            // «резервная копия уже существует, но ещё читаема всем» нет.
            val backupTmp = Files.createTempFile(dir.toPath(), "${backup.name}.", ".tmp")
            try {
                Files.copy(target.toPath(), backupTmp, StandardCopyOption.REPLACE_EXISTING)
                setSecretFilePermissions(backupTmp.toFile().path)
                Files.move(
                    backupTmp,
                    backup.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } finally {
                Files.deleteIfExists(backupTmp)
            }
        }
        tmp.toFile().writeText(content)
        // BR-247: 600 на временный файл ДО move — права переносятся на целевой путь вместе
        // с inode, поэтому окна «файл уже под именем Karaoke.properties, но ещё 644» нет.
        setSecretFilePermissions(tmp.toFile().path)
        Files.move(
            tmp,
            target.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE,
        )
    } catch (e: Throwable) {
        Files.deleteIfExists(tmp)
        throw e
    }
}

val karaokePropertiesMap: MutableMap<String, Any> = mutableMapOf()

/**
 * BR-245: значение свойства не соответствует его типу.
 *
 * Раньше `stringValue.toLong()` бросал `NumberFormatException` → 500 на
 * `/api/properties/setproperty`, а `toBoolean()` тихо превращал опечатку в
 * `false`. Теперь — типизированное исключение, из которого контроллер делает
 * 400 с причиной.
 */
class KaraokePropertyValueException(
    val key: String,
    val value: String,
    val expectedType: String,
) : RuntimeException(
        "Свойство «$key» ожидает значение типа $expectedType, получено «$value»",
    )

/**
 * BR-245: ключ свойства не зарегистрирован в `listKaraokeProperties`.
 *
 * Раньше `setFromString` для неизвестного ключа делал `if (defaultValue !== null)`
 * → тихий no-op: HTTP отвечал 200, SSE рассылал «Свойство установлено», а
 * ничего не менялось. Теперь — 404 с явной причиной.
 */
class KaraokePropertyUnknownKeyException(
    val key: String,
) : RuntimeException("Свойство «$key» не зарегистрировано")

/**
 * BR-249: запись файла настроек не удалась.
 *
 * Значение осталось только в памяти и исчезло бы при рестарте. Контроллер
 * отвечает 5xx, а не 200.
 */
class KaraokePropertySaveFailedException(
    val key: String,
    cause: Throwable? = null,
) : RuntimeException("Не удалось сохранить свойство «$key»", cause)

val listKaraokeProperties =
    listOf(
        KaraokeProperty(key = "checkSearchAsync", defaultValue = false, description = "Мониторинг SearchAsync"),
        // Выбор движка поиска (specs/015-search-engine-selection) — строка с именем константы
        // enum'а (LyricsSearchEngine/AlbumCoverSearchEngine, см. UtilsAI.kt/AlbumCoverFinder.kt).
        // Нативного enum-типа у KaraokeProperties нет (см. types()) — парсится на границе
        // использования, с фолбэком на дефолт при некорректном значении.
        KaraokeProperty(
            key = "lyricsSearchEngine",
            defaultValue = "FOURGET",
            description = "Движок поиска текстов песен по умолчанию: YANDEX_SYNC / YANDEX_ASYNC / SEARXNG / FOURGET",
        ),
        KaraokeProperty(
            key = "albumCoverSearchEngine",
            defaultValue = "SEARXNG",
            description = "Движок поиска обложек альбомов по умолчанию: SEARXNG / FOURGET",
        ),
        KaraokeProperty(
            key = "albumCoverSearchScrapers",
            defaultValue = "ddg;yahoo_japan;brave;google_cse",
            description = "Список scrapers для fourget (image-поиск, движок FOURGET) при поиске обложек альбомов, через ';'. Перебираются по порядку; первый ответ, прошедший порог albumCoverSearchMinResults, используется. По умолчанию 'ddg;yahoo_japan;brave;google_cse' — порядок проверен на admin-машине 2026-09-26 на 5 студийных альбомах из библиотеки (релевантность считалась по вхождению автора/альбома в название картинки): ddg и yahoo_japan — 24 из 25 релевантных в топ-5, brave — 21 из 22, google_cse — 20 из 25. Сознательно НЕ включены: baidu (1 из 25 — мемы), pinterest (3 из 20), ftm (поиск мемов по назначению). Учтите: ddg и brave для web-поиска не работают, но для image-поиска это отдельный эндпоинт и там они рабочие.",
        ),
        KaraokeProperty(
            key = "albumCoverSearchMinResults",
            defaultValue = 2,
            description = "Минимальное количество картинок-кандидатов от scraper'а, чтобы считать его ответ успешным (иначе пробуем следующий scraper из albumCoverSearchScrapers). По умолчанию 2 — оператору нужен выбор хотя бы из двух вариантов в галерее. Значения <1 поднимаются до 1: при 0 пустая выдача считалась бы успешной и перебор scrapers не срабатывал бы вовсе.",
        ),
        KaraokeProperty(
            key = "lyricsSearchScrapers",
            defaultValue = "google_cse;yahoo_japan;brave;yep",
            description = "Список scrapers для fourget (web-поиск) при поиске текстов песен, через ';'. Перебираются по порядку; первый ответ, прошедший post-filter и порог lyricsSearchMinResults, используется. По умолчанию 'google_cse;yahoo_japan;brave;yep' — порядок проверен на admin-машине 2026-09-26: google_cse и yahoo_japan дали результат на 6 из 6 контрольных запросов (текстовый сайт на 1-й позиции), тогда как brave и yep деградировали (пустая выдача либо нерелевантные результаты, обходящие порог по количеству).",
        ),
        KaraokeProperty(
            key = "lyricsSearchMinResults",
            defaultValue = 2,
            description = "Минимальное количество URL от scraper'а (после post-filter), чтобы считать его ответ успешным. Меньше — пробуем следующий scraper. По умолчанию 2. Значения <1 поднимаются до 1: иначе пустая выдача считалась бы успешной и перебор scrapers не срабатывал бы вовсе.",
        ),
        KaraokeProperty(
            key = "lyricsSearchTimeoutSeconds",
            defaultValue = 10,
            description = "ПАУЗА между последовательными поисковыми запросами текста, сек (specs/316-search-timeout-configurable). Это НЕ таймаут одного запроса: в пакетном поиске между итерациями делается Thread.sleep. Меньше 1 поднимается до 1. Для пакетного поиска значение можно задать параметром timeout запроса.",
        ),
        KaraokeProperty(
            key = "lyricsSearchUselessUrlPatterns",
            defaultValue = "/login;/signup;/register;/auth;/wp-login.php;/wp-admin;/administrator;/sitemap.xml;/sitemap;/sitemap_index.xml;/robots.txt;/feed;/rss;/rss.xml;/atom.xml;/search;.pdf;.doc;.docx;.xls;.xlsx;.zip;.rar;.7z;.tar;.gz;.mp3;.mp4;.wav;.avi;.mov;.jpg;.jpeg;.png;.gif;.webp;.svg;?utm_source=;?utm_medium=;?utm_campaign=;?utm_term=;?utm_content=;fbclid=;gclid=;yclid=;msclkid=;_ga=;ref=",
            description = "Паттерны для post-filter «мусорных» URL (служебные path, расширения файлов, tracking-маркеры) через ';'. Каждый паттерн — substring, проверяется case-insensitive в URL. По умолчанию — стартовый набор из FR-004 спеки 294.",
        ),
        KaraokeProperty(
            key = "requestAsyncUrl",
            defaultValue = "https://searchapi.api.cloud.yandex.net/v2/web/searchAsync",
            description = "URL асинхронного запроса поиска",
        ),
        KaraokeProperty(
            key = "requestAsyncOperationsUrlPrefix",
            defaultValue = "https://operation.api.cloud.yandex.net/operations/",
            description = "Префикс URL-а запроса проверки готовности асинхронного запроса",
        ),
        KaraokeProperty(
            key = "requestSyncUrl",
            defaultValue = "https://searchapi.api.cloud.yandex.net/v2/web/search",
            description = "URL синхронного запроса поиска",
        ),
        KaraokeProperty(key = "yandexCloudFolderId", defaultValue = "", description = "Yandex Cloud Folder ID"),
        KaraokeProperty(
            key = "iamTokenFilePath",
            defaultValue = "/sm-karaoke/system/yandex/iam_token.txt",
            description = "Путь к файлу IAM Token",
        ),
        KaraokeProperty(key = "requestIamToken", defaultValue = "", description = "IAM Token запроса поиска"),
        KaraokeProperty(key = "requestIamTokenLastTimeMs", defaultValue = 0L, description = "Время последнего получения IAM Token-а"),
        KaraokeProperty(key = "requestIamTokenTimeoutMs", defaultValue = 3_600_000L, description = "Таймаут для получения IAM Token-а"),
        KaraokeProperty(
            key = "requestResultTimeoutMs",
            defaultValue = 300_000L,
            description = "Таймаут для проверки готовности асинхронного запроса",
        ),
        KaraokeProperty(
            key = "requestNewSongLastTimeMs",
            defaultValue = 0L,
            description = "Время последнего запроса поиска новой песни (миллисекунды)",
        ),
        KaraokeProperty(key = "requestNewSongLastTimeCode", defaultValue = "", description = "Время последнего запроса поиска новой песни"),
        KaraokeProperty(
            key = "requestNewSongLastSuccessTimeMs",
            defaultValue = 0L,
            description = "Время последнего удачного запроса поиска новой песни (миллисекунды)",
        ),
        KaraokeProperty(
            key = "requestNewSongLastSuccessTimeCode",
            defaultValue = "",
            description = "Время последнего удачного запроса поиска новой песни",
        ),
        KaraokeProperty(
            key = "requestNewSongLastSuccessAuthor",
            defaultValue = "",
            description = "Автор последнего удачного запроса поиска новой песни",
        ),
        KaraokeProperty(key = "requestNewSongLastAuthor", defaultValue = "", description = "Автор последнего запроса поиска новой песни"),
        KaraokeProperty(
            key = "requestNewSongTimeoutIncreaseMs",
            defaultValue = 600_000L,
            description = "На сколько увеличивать задержку между запросами в случае неудачи",
        ),
        KaraokeProperty(
            key = "requestNewSongTimeoutMs",
            defaultValue = 600_000L,
            description = "Задержка между запросами поиска новых песен автора (миллисекунды)",
        ),
        KaraokeProperty(
            key = "requestNewSongTimeoutMin",
            defaultValue = 10L,
            description = "Задержка между запросами поиска новых песен автора (минуты)",
        ),
        KaraokeProperty(key = "autoSave", defaultValue = true, description = "Автосохранение"),
        KaraokeProperty(
            key = "showChordsIfEmpty",
            defaultValue = false,
            description = "Показывать кнопки версии аккордов, даже если версии нет",
        ),
        KaraokeProperty(
            key = "showMelodyIfEmpty",
            defaultValue = false,
            description = "Показывать кнопки версии мелодии, даже если версии нет",
        ),
        KaraokeProperty(
            key = "autoUpdateRemoteSettings",
            defaultValue = false,
            description = "Автообновление записи в удаленной БД при сохранении",
        ),
        KaraokeProperty(key = "monitoringRemoteSettingsSync", defaultValue = false, description = "Мониторинг sync-записей в удаленной БД"),
        KaraokeProperty(key = "checkLastAlbum", defaultValue = false, description = "Искать альбомы авторов в Яндекс.Музыке"),
        // KARAOKE-480 (спека 800, FR-011/FR-027/FR-029): настройки скачивания Яндекс.Музыки.
        // Дефолты: авто-скачивание выкл, периодическая проверка выкл, интервал 60 минут.
        KaraokeProperty(
            key = "yandexMusicAutoDownload",
            defaultValue = false,
            description = "Авто-скачивание новых альбомов наблюдаемых авторов из Яндекс.Музыки (lossless)",
        ),
        KaraokeProperty(
            key = "yandexMusicPeriodicCheck",
            defaultValue = false,
            description = "Отдельная периодическая проверка новых альбомов Яндекс.Музыки (не заменяет checkLastAlbum)",
        ),
        KaraokeProperty(
            key = "yandexMusicPeriodicCheckIntervalMinutes",
            defaultValue = 60,
            description = "Интервал отдельной периодической проверки новых альбомов Яндекс.Музыки, минуты (>=1)",
        ),
        KaraokeProperty(
            key = "vpnHomeCountry",
            defaultValue = "RU",
            description = "Список кодов стран сервера без ВПН (ISO 3166-1 alpha-2) через запятую/пробел, например DE,RU. Используется для определения активности ВПН.",
        ),
        KaraokeProperty(
            key = "vpnCheckCacheTtlSeconds",
            defaultValue = 300,
            description = "Сколько секунд держать в кэше определённую страну внешнего IP (isVpnActive). Кэшируется только САМ ФАКТ страны, а решение «ВПН активен» считается заново из актуального vpnHomeCountry — поэтому правка списка стран действует сразу, без ожидания TTL. 0 или меньше — кэш выключен, страна определяется при каждом вызове. По умолчанию 300: самих вызовов немного (в KaraokeProcessWorker он ограничен requestNewSongTimeoutMs, в AutoOneClickSyncScheduler — раз в минуту), но этого хватает, чтобы исчерпать суточную квоту резервного ipapi.co: ~1000 запросов/сутки против 1440 при вызове раз в минуту, и тогда при отказе основного api.country.is детект ВПН ломается (fail-open). TTL 300 с даёт ~288/сутки. Неудачное определение НЕ кэшируется, чтобы fail-open не «залипал» на весь TTL. Кэш — общий PollingCache (санкционированный паттерн, см. knowledge/domains/caching).",
        ),
        KaraokeProperty(
            key = "sponsrSubscribersUrl",
            defaultValue = "",
            description = "URL страницы списка подписчиков в кабинете автора Sponsr (пусто = скрейпинг выключен, см. SponsrSyncService)",
        ),
        KaraokeProperty(
            key = "sponsrSyncWindowDays",
            defaultValue = 35L,
            description = "На сколько дней вперёд продлевать sponsr_premium_until при успешной синхронизации",
        ),
        KaraokeProperty(
            key = "stemJobsWebInternalUrl",
            defaultValue = "",
            description = "Базовый URL karaoke-web (прод) для internal-эндпоинтов «Создать минусовку» (пусто = поллер выключен, см. StemJobPollScheduler)",
        ),
        KaraokeProperty(
            key = "stemJobsInternalSecret",
            defaultValue = "",
            description = "Общий секрет заголовка X-Internal-Secret с karaoke-web (STEMJOBS_INTERNAL_SECRET) для «Создать минусовку»",
        ),
        KaraokeProperty(
            key = "syncInternalSecret",
            defaultValue = "",
            description = "Общий секрет заголовка X-Internal-Secret с karaoke-web (SYNC_INTERNAL_SECRET) для эндпоинта двуx-БД синхронизации POST /changerecords. Пусто = секрет не настроен: запросы уйдут без корректного ключа и будут отклонены сервером (fail-safe)",
        ),
        KaraokeProperty(
            key = "autoSaveDelayMs",
            defaultValue = 1000L,
            description = "Время (в миллисекундах) задержки перед автосохранением",
        ),
        KaraokeProperty(key = "allowUpdateRemote", defaultValue = false, description = "Разрешить обновлять REMOTE"),
        KaraokeProperty(key = "allowUpdateLocal", defaultValue = false, description = "Разрешить обновлять LOCAL"),
        // Кеш списка колонок information_schema в KaraokeDbTable.loadList (spec 243). Дефолт true —
        // кеш прозрачен для всех 41 caller'а loadList, TTL=1ч, отключается явно при отладке
        // schema-related багов. См. KaraokeDbTable.invalidateSchemaCache(...) для принудительного сброса.
        KaraokeProperty(
            key = "karaoke.db.schema_cache.enabled",
            defaultValue = true,
            description = "Кешировать список колонок information_schema в KaraokeDbTable.loadList (TTL=1ч). false = каждый loadList идёт в БД (отладка schema-related багов).",
        ),
        // Кеш для /api/public/authors-tiles (spec 248). Дефолт true — кеш прозрачен
        // для всех вызовов endpoint'а, TTL=30 мин, инвалидация через StatBySong.consumeDirty().
        // false — отключает кеш (полезно при отладке данных плашек авторов).
        KaraokeProperty(
            key = "karaoke.public.authors-tiles-cache.enabled",
            defaultValue = true,
            description = "Кеш для /api/public/authors-tiles (TTL=30 мин). false = каждый запрос идёт в БД (отладка данных плашек).",
        ),
        // BR-246: три ключа, которые читает `karaoke-web`, но которые НЕ были
        // зарегистрированы в `listKaraokeProperties`. Для незарегистрированного
        // ключа `get()` возвращает `null`, и типизированные геттеры отдавали
        // НУЛЕВОЕ значение языка вместо документированного дефолта:
        //   - `karaoke.public.public-settings-cache.enabled` → getBoolean → false
        //     (кеш публичных настроек выключен ВСЕГДА, каждый публичный запрос
        //     идёт в БД, хотя дефолт по specs/249 FR-003 — true);
        //   - `karaoke.web.events.batch-max-buffer-size` → getInt → 0 →
        //     coerceAtLeast(1) → размер буфера 1 вместо дефолта 500 (specs/274);
        //   - `karaoke.web.events.batch-enabled` → getBoolean → false, и его нельзя
        //     было включить ни через админку, ни через `/api/properties/setproperty`
        //     (setFromString для неизвестного ключа был тихим no-op).
        KaraokeProperty(
            key = "karaoke.public.public-settings-cache.enabled",
            defaultValue = true,
            description = "Кеш публичных настроек (PublicSettingsWebController). Дефолт true (specs/249 FR-003). false = каждый публичный запрос идёт в БД.",
        ),
        KaraokeProperty(
            key = "karaoke.web.events.batch-enabled",
            defaultValue = false,
            description = "Батчинг вставки событий в tbl_site_events (specs/274 FR-002). Дефолт false — opt-in: sync INSERT как раньше.",
        ),
        KaraokeProperty(
            key = "karaoke.web.events.batch-max-buffer-size",
            defaultValue = 500,
            description = "Максимальный размер буфера батчинга событий (specs/274). Дефолт 500, минимум 1.",
        ),
        KaraokeProperty(
            key = "editorAssignmentDefaultTarget",
            defaultValue = "remote",
            description = "БД по умолчанию для заданий онлайн-редактора и списка редакторов: 'local' или 'remote' (сервер)",
        ),
        KaraokeProperty(
            key = "autoOneClickSyncEnabled",
            defaultValue = true,
            description = "Автозапуск «Синхронизации в 1 клик» каждые autoOneClickSyncIntervalMs мс (spec 235). true = автозапуск включён, false = выключен (ручной клик продолжает работать)",
        ),
        KaraokeProperty(
            key = "autoOneClickSyncIntervalMs",
            defaultValue = 10_800_000L,
            description = "Интервал автозапуска «Синхронизации в 1 клик» в миллисекундах (spec 235, по умолчанию 3 часа = 10800000). Минимум 60000 (1 минута) — принудительно в коде scheduler'а",
        ),
        KaraokeProperty(
            key = "autoOneClickSyncInitialDelayMs",
            defaultValue = 300_000L,
            description = "Задержка перед первым автозапуском «Синхронизации в 1 клик» после старта karaoke-app в миллисекундах (spec 235, по умолчанию 5 минут = 300000)",
        ),
        KaraokeProperty(key = "allowAddSync", defaultValue = false, description = "Разрешить добавлять SYNC"),
        // Разрешения универсальной синхронизации (webvue3 "Синхронизация", /api/sync/*) — по одному
        // флагу на (сущность SyncRegistry × направление push/pull × операция insert/update/delete/move).
        // Раздельно от allowUpdateRemote/allowUpdateLocal выше (те управляют только старыми 6 кнопками на
        // Home и автопушем Song при сохранении). insert/update/delete — операции над ЦЕЛЬЮ; move —
        // режим «перемещение»: после переноса удалить перенесённые строки из ИСТОЧНИКА (см. Utils.kt).
        // Дефолт всех — false (синхронизация выключена), КРОМЕ events/pull (перелив статистики с сервера
        // на LOCAL с очисткой сервера): insert/update/move = true, delete = false.
        KaraokeProperty(
            key = "sync_sharelinks_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Временные ссылки — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_sharelinks_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Временные ссылки — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_sharelinks_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Временные ссылки — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_sharelinks_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Временные ссылки — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_sharelinks_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Временные ссылки — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_sharelinks_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Временные ссылки — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_sharelinks_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Временные ссылки — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_sharelinks_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Временные ссылки — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_songs_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Песни — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_songs_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Песни — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_songs_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Песни — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_songs_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Песни — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_songs_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Песни — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_songs_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Песни — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_songs_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Песни — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_songs_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Песни — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_pictures_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Картинки — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_pictures_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Картинки — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_pictures_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Картинки — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_pictures_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Картинки — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_pictures_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Картинки — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_pictures_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Картинки — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_pictures_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Картинки — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_pictures_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Картинки — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_authors_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Авторы — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_authors_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Авторы — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_authors_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Авторы — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_authors_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Авторы — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_authors_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Авторы — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_authors_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Авторы — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_authors_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Авторы — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_authors_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Авторы — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_albums_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Альбомы — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_albums_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Альбомы — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_albums_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Альбомы — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_albums_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Альбомы — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_albums_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Альбомы — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_albums_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Альбомы — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_albums_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Альбомы — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_albums_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Альбомы — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_songcoauthors_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Соавторы песен — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_songcoauthors_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Соавторы песен — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_songcoauthors_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Соавторы песен — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_songcoauthors_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Соавторы песен — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_songcoauthors_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Соавторы песен — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_songcoauthors_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Соавторы песен — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_songcoauthors_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Соавторы песен — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_songcoauthors_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Соавторы песен — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_dictionaries_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Словари — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_dictionaries_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Словари — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_dictionaries_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Словари — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_dictionaries_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Словари — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_dictionaries_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Словари — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_dictionaries_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Словари — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_dictionaries_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Словари — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_dictionaries_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Словари — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_news_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Новости — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_news_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Новости — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_news_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Новости — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_news_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Новости — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_news_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Новости — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_news_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Новости — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_news_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Новости — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_news_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Новости — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_siteusers_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Пользователи сайта — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_siteusers_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Пользователи сайта — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_siteusers_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Пользователи сайта — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_siteusers_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Пользователи сайта — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_siteusers_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Пользователи сайта — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_siteusers_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Пользователи сайта — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_siteusers_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Пользователи сайта — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_siteusers_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Пользователи сайта — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_siteplaylists_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Плейлисты сайта — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_siteplaylists_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Плейлисты сайта — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_siteplaylists_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Плейлисты сайта — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_siteplaylists_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Плейлисты сайта — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_siteplaylists_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Плейлисты сайта — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_siteplaylists_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Плейлисты сайта — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_siteplaylists_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Плейлисты сайта — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_siteplaylists_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Плейлисты сайта — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_siteplaylistitems_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Элементы плейлистов — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_siteplaylistitems_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Элементы плейлистов — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_siteplaylistitems_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Элементы плейлистов — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_siteplaylistitems_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Элементы плейлистов — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_siteplaylistitems_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Элементы плейлистов — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_siteplaylistitems_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Элементы плейлистов — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_siteplaylistitems_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Элементы плейлистов — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_siteplaylistitems_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Элементы плейлистов — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_listeninghistory_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: История прослушиваний — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_listeninghistory_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: История прослушиваний — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_listeninghistory_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: История прослушиваний — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_listeninghistory_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: История прослушиваний — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_listeninghistory_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: История прослушиваний — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_listeninghistory_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: История прослушиваний — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_listeninghistory_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: История прослушиваний — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_listeninghistory_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: История прослушиваний — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_songassignments_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Задания редактора — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_songassignments_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Задания редактора — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_songassignments_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Задания редактора — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_songassignments_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Задания редактора — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_songassignments_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Задания редактора — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_songassignments_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Задания редактора — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_songassignments_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Задания редактора — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_songassignments_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Задания редактора — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_songassignmentdrafts_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Черновики редактора — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_songassignmentdrafts_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Черновики редактора — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_songassignmentdrafts_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Черновики редактора — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_songassignmentdrafts_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Черновики редактора — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_songassignmentdrafts_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Черновики редактора — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_songassignmentdrafts_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Черновики редактора — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_songassignmentdrafts_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Черновики редактора — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_songassignmentdrafts_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Черновики редактора — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_events_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Статистика — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_events_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Статистика — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_events_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Статистика — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_events_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Статистика — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_events_pull_insert_allowed",
            defaultValue = true,
            description = "Синхронизация: Статистика — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_events_pull_update_allowed",
            defaultValue = true,
            description = "Синхронизация: Статистика — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_events_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Статистика — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_events_pull_move_allowed",
            defaultValue = true,
            description = "Синхронизация: Статистика — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_pricetariffs_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Тарифы — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_pricetariffs_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Тарифы — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_pricetariffs_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Тарифы — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_pricetariffs_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Тарифы — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_pricetariffs_pull_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Тарифы — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_pricetariffs_pull_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Тарифы — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_pricetariffs_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Тарифы — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_pricetariffs_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Тарифы — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_subscriptions_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Подписки — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_subscriptions_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Подписки — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_subscriptions_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Подписки — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_subscriptions_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Подписки — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_subscriptions_pull_insert_allowed",
            defaultValue = true,
            description = "Синхронизация: Подписки — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_subscriptions_pull_update_allowed",
            defaultValue = true,
            description = "Синхронизация: Подписки — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_subscriptions_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Подписки — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_subscriptions_pull_move_allowed",
            defaultValue = true,
            description = "Синхронизация: Подписки — pull, Перемещение",
        ),
        // Чат создаётся почти всегда на PROD (пользователи пишут через karaoke-web) — pull включён по
        // умолчанию (insert новых сообщений + update отметки is_read), как у subscriptions/siteusers.
        // pull_move ЗАПРЕЩЁН намеренно — MOVE удаляет строку из источника (PROD) после переноса, а для
        // чата это означало бы стирание переписки с сервера, где живут реальные пользователи.
        KaraokeProperty(
            key = "sync_chatmessages_push_insert_allowed",
            defaultValue = false,
            description = "Синхронизация: Чат — push, Добавление",
        ),
        KaraokeProperty(
            key = "sync_chatmessages_push_update_allowed",
            defaultValue = false,
            description = "Синхронизация: Чат — push, Изменение",
        ),
        KaraokeProperty(
            key = "sync_chatmessages_push_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Чат — push, Удаление",
        ),
        KaraokeProperty(
            key = "sync_chatmessages_push_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Чат — push, Перемещение",
        ),
        KaraokeProperty(
            key = "sync_chatmessages_pull_insert_allowed",
            defaultValue = true,
            description = "Синхронизация: Чат — pull, Добавление",
        ),
        KaraokeProperty(
            key = "sync_chatmessages_pull_update_allowed",
            defaultValue = true,
            description = "Синхронизация: Чат — pull, Изменение",
        ),
        KaraokeProperty(
            key = "sync_chatmessages_pull_delete_allowed",
            defaultValue = false,
            description = "Синхронизация: Чат — pull, Удаление",
        ),
        KaraokeProperty(
            key = "sync_chatmessages_pull_move_allowed",
            defaultValue = false,
            description = "Синхронизация: Чат — pull, Перемещение",
        ),
        KaraokeProperty(
            key = "backgroundFolderPath",
            defaultValue = "/sm-karaoke/system/SpaceBox4096",
            description = "Путь к папке с фонами",
        ),
        KaraokeProperty(key = "createLogotype", defaultValue = true, description = "Создавать логотип"),
        KaraokeProperty(key = "createMicrophone", defaultValue = false, description = "Создавать микрофон"),
        KaraokeProperty(key = "createHeader", defaultValue = true, description = "Создавать заголовок"),
        KaraokeProperty(key = "createAudioDrums", defaultValue = true, description = "Создавать аудио ударных"),
        KaraokeProperty(key = "createAudioBass", defaultValue = true, description = "Создавать аудио баса"),
        KaraokeProperty(key = "createAudioVocal", defaultValue = true, description = "Создавать аудио вокала"),
        KaraokeProperty(key = "createAudioMusic", defaultValue = true, description = "Создавать аудио музыки"),
        KaraokeProperty(key = "createAudioSong", defaultValue = true, description = "Создавать аудио песни"),
        KaraokeProperty(key = "createFader", defaultValue = true, description = "Создавать фэйдер"),
        KaraokeProperty(key = "createFillsSongtext", defaultValue = true, description = "Создавать заливки текста"),
        KaraokeProperty(key = "createFillsChords", defaultValue = true, description = "Создавать заливки аккорда"),
        KaraokeProperty(key = "paintHorizon", defaultValue = true, description = "Раскрашивать горизонт"),
        KaraokeProperty(key = "createHorizon", defaultValue = true, description = "Создавать горизонт"),
        KaraokeProperty(key = "createProgress", defaultValue = true, description = "Создавать прогрессометр"),
        KaraokeProperty(key = "createBackground", defaultValue = true, description = "Создавать фон"),
        KaraokeProperty(key = "createWatermark", defaultValue = true, description = "Создавать водяной знак"),
        KaraokeProperty(key = "createCounters", defaultValue = true, description = "Создавать счётчики"),
        KaraokeProperty(key = "createBeats", defaultValue = true, description = "Создавать такты"),
        KaraokeProperty(key = "createSongtext", defaultValue = true, description = "Создавать текст песни"),
        KaraokeProperty(
            key = "timeOffsetStartFillingLineMs",
            defaultValue = 170L,
            description = "Время (в миллисекундах) задержки звука от начала анимации",
        ),
        KaraokeProperty(
            key = "timeOffsetBluetoothSpeakerMs",
            defaultValue = 300L,
            description = "Время (в миллисекундах) задержки звука от начала анимации для Bluetooth",
        ),
        KaraokeProperty(
            key = "timeSplashScreenLengthMs",
            defaultValue = 5000L,
            description = "Время показа в миллисекундах начальной заставки",
        ),
        KaraokeProperty(key = "timeBoostyLengthMs", defaultValue = 3000L, description = "Время показа в миллисекундах boosty"),
        KaraokeProperty(
            key = "transferMinimumMsBetweenLinesToScroll",
            defaultValue = 200L,
            description = "Минимальное время (в миллисекундах) между линиями, меньше которого заливка последнего титра будет во время смещения линии",
        ),
        KaraokeProperty(
            key = "songtextStartOffsetXpx",
            defaultValue = 20L,
            description = "Отступ начала заливки от первого символа в строке (в пикселах)",
        ),
        KaraokeProperty(
            key = "songtextStartPositionXpercent",
            defaultValue = 5.0,
            description = "Начальная позиция по Х текста песни на экране (в % от ширины экрана)",
        ),
        KaraokeProperty(key = "horizonOffsetPx", defaultValue = -7L, description = "Смещение горизонта (в пикселах)"),
        KaraokeProperty(
            key = "countersColors",
            defaultValue =
                listOf(
                    Color(0, 255, 0, 255),
                    Color(255, 255, 0, 255),
                    Color(255, 255, 0, 255),
                    Color(255, 0, 0, 255),
                    Color(255, 0, 0, 255),
                ).setting(),
            description = "Цвета каунтеров",
        ),
        KaraokeProperty(
            key = "horizonColors",
            defaultValue =
                listOf(
                    Color(255, 255, 255, 255),
                    Color(255, 255, 0, 255),
                    Color(85, 255, 255, 255),
                ).setting(),
            description = "Цвета горизонта для групп",
        ),
        KaraokeProperty(
            key = "separLineColor",
            defaultValue = Color(255, 255, 255, 60).setting(),
            description = "Цвет линии разделителя слогов",
        ),
        KaraokeProperty(
            key = "tabsLineColor",
            defaultValue = Color(85, 200, 200, 255).setting(),
            description = "Цвет линий табулатуры нот",
        ),
        KaraokeProperty(key = "horizonColor", defaultValue = Color(0, 255, 0, 255).setting(), description = "Цвет горизонта"),
        KaraokeProperty(key = "flashColor", defaultValue = Color(255, 0, 0, 255).setting(), description = "Цвет флеша горизонта"),
        KaraokeProperty(
            key = "voices",
            defaultValue =
                "" +
                    "songtextTextMltFont|[NAME]|${MltText(
                        font = Font(MAIN_FONT_NAME,0,80),
                        shapeColor = Color(255,255,255,255),
                        shapeOutlineColor = Color(0,0,0,255) ,
                        shapeOutline = 0,
                        fontUnderline = 0,
                    ).setting()}" +
                    "|[GROUP]|" +
                    "songtextTextMltFont|[NAME]|${MltText(
                        font = Font(MAIN_FONT_NAME,2,80),
                        shapeColor = Color(255,255,155,255),
                        shapeOutlineColor = Color(0,0,0,255) ,
                        shapeOutline = 0,
                        fontUnderline = 0,
                    ).setting()}" +
                    "|[GROUP]|" +
                    "songtextTextMltFont|[NAME]|${MltText(
                        font = Font(MAIN_FONT_NAME,0,80),
                        shapeColor = Color(155,255,255,255),
                        shapeOutlineColor = Color(0,0,0,255) ,
                        shapeOutline = 0,
                        fontUnderline = 0,
                    ).setting()}" +
                    "|[GROUP]|" +
                    "songtextTextMltFont|[NAME]|${MltText(
                        font = Font(MAIN_FONT_NAME,2,80),
                        shapeColor = Color(155,255,155,255),
                        shapeOutlineColor = Color(0,0,0,255) ,
                        shapeOutline = 0,
                        fontUnderline = 0,
                    ).setting()}" +
                    "|[GROUP]|" +
                    "songtextTextMltFont|[NAME]|${MltText(
                        font = Font(MAIN_FONT_NAME,2,80),
                        shapeColor = Color(127,127,127,255),
                        shapeOutlineColor = Color(0,0,0,255) ,
                        shapeOutline = 0,
                        fontUnderline = 1,
                    ).setting()}" +
                    "|[GROUP]|" +
                    "songtextTextMltFont|[NAME]|${MltText(
                        font = Font(MAIN_FONT_NAME,2,80),
                        shapeColor = Color(255,127,127,255),
                        shapeOutlineColor = Color(0,0,0,255) ,
                        shapeOutline = 0,
                        fontUnderline = 0,
                    ).setting()}" +
                    "|[GROUP]|" +
                    "songtextTextMltFont|[NAME]|${MltText(
                        font = Font(MAIN_FONT_NAME,2,80),
                        shapeColor = Color(255,255,255,255),
                        shapeOutlineColor = Color(0,0,0,255) ,
                        shapeOutline = 0,
                        fontUnderline = 0,
                    ).setting()}" +
                    "|[GROUP]|" +
                    "songtextTextMltFont|[NAME]|${MltText(
                        font = Font(MAIN_FONT_NAME,0,80),
                        shapeColor = Color(255,255,155,255),
                        shapeOutlineColor = Color(0,0,0,255) ,
                        shapeOutline = 0,
                        fontUnderline = 0,
                    ).setting()}" +
                    "|[GROUP]|" +
                    "songtextTextMltFont|[NAME]|${MltText(
                        font = Font(MAIN_FONT_NAME,2,80),
                        shapeColor = Color(155,255,255,255),
                        shapeOutlineColor = Color(0,0,0,255) ,
                        shapeOutline = 0,
                        fontUnderline = 0,
                    ).setting()}" +
                    "|[VOICEFIELDS]|" + "evenColor|[NAME]|${Color(255,128,0,255).setting()}" + "|[FIELD]|" + "evenOpacity|[NAME]|1.0" +
                    "|[FIELD]|" +
                    "oddColor|[NAME]|${Color(255,128,0,255).setting()}" +
                    "|[FIELD]|" +
                    "oddOpacity|[NAME]|1.0" +
                    "",
            description = "Настройки текста для голосов - групп",
        ),
        KaraokeProperty(key = "frameWidthPx", defaultValue = 1920, description = "Ширина экрана в пикселах"),
        KaraokeProperty(key = "frameHeightPx", defaultValue = 1080, description = "Высота экрана в пикселах"),
        KaraokeProperty(key = "frameFps", defaultValue = 60.0, description = "Frames per seconds"),
        KaraokeProperty(
            key = "chordsFont",
            defaultValue =
                MltText(
                    font = Font(CHORDS_FONT_NAME, 0, 80),
                    shapeColor = Color(255, 127, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Фонт аккордов",
        ),
        KaraokeProperty(
            key = "chordsHeightCoefficient",
            defaultValue = 0.72,
            description = "Коэффициэнт размера шрифта аккорда относительно размера шрифта текста песни",
        ),
        KaraokeProperty(
            key = "melodyNoteFont",
            defaultValue =
                MltText(
                    font = Font(MELODY_NOTE_FONT_NAME, 0, 80),
                    shapeColor = Color(255, 127, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Фонт ноты",
        ),
        KaraokeProperty(
            key = "chordsHeightOffsetCoefficient",
            defaultValue = 0.72,
            description = "Коэффициэнт оффсета размера шрифта аккорда относительно размера шрифта текста песни",
        ),
        KaraokeProperty(
            key = "melodyNoteHeightCoefficient",
            defaultValue = 0.72,
            description = "Коэффициэнт размера шрифта ноты относительно размера шрифта текста песни",
        ),
        KaraokeProperty(
            key = "melodyNoteHeightOffsetCoefficient",
            defaultValue = 0.72,
            description = "Коэффициэнт оффсета размера шрифта ноты относительно размера шрифта текста песни",
        ),
        KaraokeProperty(
            key = "melodyOctaveFont",
            defaultValue =
                MltText(
                    font = Font(MELODY_OCTAVE_FONT_NAME, 0, 80),
                    shapeColor = Color(127, 127, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Фонт октавы",
        ),
        KaraokeProperty(
            key = "melodyOctaveHeightCoefficient",
            defaultValue = 0.52,
            description = "Коэффициэнт размера шрифта октавы относительно размера шрифта текста песни",
        ),
        KaraokeProperty(
            key = "melodyTabsFont",
            defaultValue =
                MltText(
                    font = Font(MELODY_NOTE_FONT_NAME, 0, 80),
                    shapeColor = Color(255, 127, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Фонт номера лада в табулатуре",
        ),
        KaraokeProperty(
            key = "melodyTabsHeightCoefficient",
            defaultValue = 0.60,
            description = "Коэффициэнт размера шрифта номера лада в табулатуре относительно размера шрифта текста песни",
        ),
        KaraokeProperty(
            key = "melodyTabsHeightOffsetCoefficient",
            defaultValue = 0.50,
            description = "Коэффициэнт оффсета размера шрифта номера лада в табулатуре относительно размера шрифта текста песни",
        ),
        KaraokeProperty(
            key = "melodyOpenStringFont",
            defaultValue =
                MltText(
                    font = Font(MELODY_NOTE_FONT_NAME, 0, 80),
                    shapeColor = Color(255, 188, 188, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Фонт открытой струны в табулатуре",
        ),
        KaraokeProperty(
            key = "melodyOpenStringHeightCoefficient",
            defaultValue = 0.30,
            description = "Коэффициэнт размера шрифта открытой струны в табулатуре относительно размера шрифта текста песни",
        ),
        KaraokeProperty(
            key = "chordsCapoFont",
            defaultValue =
                MltText(
                    font = Font(CHORDS_CAPO_FONT_NAME, 0, 35),
                    shapeColor = Color(255, 127, 127, 255),
                    shapeOutlineColor = Color(255, 127, 127, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Фонт каподастра",
        ),
        KaraokeProperty(
            key = "headerSongnameFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 80),
                    shapeColor = Color(255, 255, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заголовок - Название песни - шрифт",
        ),
        KaraokeProperty(
            key = "headerSongnameMaxX",
            defaultValue = 1200L,
            description = "Максимальная позиция по X до которой должна быть надпись названия песни, чтобы не перекрывать логотип",
        ),
        KaraokeProperty(
            key = "headerAuthorFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 30),
                    shapeColor = Color(255, 255, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заголовок - Автор - шрифт",
        ),
        KaraokeProperty(
            key = "headerAuthorNameFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 30),
                    shapeColor = Color(85, 255, 255, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заголовок - Автор (название) - шрифт",
        ),
        KaraokeProperty(key = "headerAuthorName", defaultValue = "Исполнитель: ", description = "Заголовок - Автор (название) - текст"),
        KaraokeProperty(
            key = "headerAlbumFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 30),
                    shapeColor = Color(255, 255, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заголовок - Название альбома - шрифт",
        ),
        KaraokeProperty(
            key = "headerAlbumNameFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 30),
                    shapeColor = Color(85, 255, 255, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заголовок - Название альбома (название) - шрифт",
        ),
        KaraokeProperty(
            key = "headerAlbumName",
            defaultValue = "Альбом: ",
            description = "Заголовок - Название альбома (название) - текст",
        ),
        KaraokeProperty(
            key = "headerToneFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 30),
                    shapeColor = Color(255, 255, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заголовок - Тональность - шрифт",
        ),
        KaraokeProperty(
            key = "headerToneNameFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 30),
                    shapeColor = Color(85, 255, 255, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заголовок - Тональность (название) - шрифт",
        ),
        KaraokeProperty(key = "headerToneName", defaultValue = "Тональность: ", description = "Заголовок - Тональность (название) - текст"),
        KaraokeProperty(
            key = "headerBpmFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 30),
                    shapeColor = Color(255, 255, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заголовок - Темп - шрифт",
        ),
        KaraokeProperty(
            key = "headerBpmNameFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 30),
                    shapeColor = Color(85, 255, 255, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заголовок - Темп (название) - шрифт",
        ),
        KaraokeProperty(key = "headerBpmName", defaultValue = "Темп: ", description = "Заголовок - Темп (название) - текст"),
        KaraokeProperty(
            key = "progressFont",
            defaultValue =
                MltText(
                    font = Font("Tahoma", 0, 20),
                    shapeColor = Color(255, 255, 255, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Прогрессометр - шрифт",
        ),
        KaraokeProperty(key = "progressSymbol", defaultValue = "▲", description = "Прогрессометр - указатель"),
        KaraokeProperty(
            key = "boostyFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 100),
                    shapeColor = Color(255, 255, 255, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Бусти - шрифт",
        ),
        KaraokeProperty(
            key = "boostyText",
            defaultValue = "Поддержи создание караоке\nна https://boosty.to/svoemesto\n\nГруппа ВКонтакте:\nhttps://vk.ru/svoemestokaraoke\n\nВсе ссылки - в описании.",
            description = "Текст Бусти",
        ),
        KaraokeProperty(
            key = "watermarkFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 10),
                    shapeColor = Color(255, 255, 255, 127),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Водяной знак - шрифт",
        ),
        KaraokeProperty(key = "watermarkText", defaultValue = "https://github.com/svoemesto/Karaoke", description = "Текст водяного знака"),
        KaraokeProperty(
            key = "splashstartSongNameFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 10),
                    shapeColor = Color(255, 255, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заставка - Название песни - шрифт",
        ),
        KaraokeProperty(
            key = "splashstartSongVersionFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 150),
                    shapeColor = Color(85, 255, 255, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заставка - Версия песни - шрифт",
        ),
        KaraokeProperty(
            key = "splashstartCommentFont",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 60),
                    shapeColor = Color(85, 255, 255, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заставка - Комментарий - шрифт",
        ),
        KaraokeProperty(
            key = "splashstartChordDescriptionFont",
            defaultValue =
                MltText(
                    font = Font("Fira Sans Extra Condensed Medium", 0, 40),
                    shapeColor = Color(255, 127, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Заставка - Подпись аккордов - шрифт",
        ),
        KaraokeProperty(
            key = "shortSubtitleMs",
            defaultValue = 750L,
            description = "Время в миллисекундах. Если субтитр длится дольше этого времени - закраска увеличивается",
        ),
        KaraokeProperty(key = "chordLayoutW", defaultValue = 800, description = "Ширина табулатуры аккорда в пикселях"),
        KaraokeProperty(key = "chordLayoutH", defaultValue = 800, description = "Высота табулатуры аккорда  в пикселях"),
        KaraokeProperty(key = "shortLineMs", defaultValue = 200L, description = "Время в миллисекундах. Короткая линия."),
        KaraokeProperty(key = "maxCountChordsInFingerboard", defaultValue = 100, description = "Максимально кол-во аккордов на доске"),
        KaraokeProperty(key = "shortLineFontScaleCoeff", defaultValue = 0.75, description = "Коэффициент короткой линии"),
        KaraokeProperty(
            key = "chordLayoutChordNameMltText",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 10),
                    shapeColor = Color(255, 255, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Табулатура аккорда - Название аккорда - фонт",
        ),
        KaraokeProperty(
            key = "chordLayoutFretsNumbersMltText",
            defaultValue =
                MltText(
                    font = Font(MAIN_FONT_NAME, 0, 10),
                    shapeColor = Color(127, 127, 127, 255),
                    shapeOutlineColor = Color(0, 0, 0, 255),
                    shapeOutline = 0,
                    fontUnderline = 0,
                ).setting(),
            description = "Табулатура аккорда - Номер струны - фонт",
        ),
        KaraokeProperty(
            key = "chordLayoutFretsRectangleMltShape",
            defaultValue =
                MltShape(
                    type = MltObjectType.RECTANGLE,
                    shapeColor = Color(255, 255, 255, 127),
                    shapeOutlineColor = Color(255, 255, 255, 255),
                    shapeOutline = 2,
                ).setting(),
            description = "Табулатура аккорда - Frets - Shape",
        ),
        KaraokeProperty(
            key = "chordLayoutNutsRectangleMltShape",
            defaultValue =
                MltShape(
                    type = MltObjectType.RECTANGLE,
                    shapeColor = Color(255, 255, 255, 255),
                    shapeOutlineColor = Color(255, 255, 255, 255),
                    shapeOutline = 2,
                ).setting(),
            description = "Табулатура аккорда - Nuts - Shape",
        ),
        KaraokeProperty(
            key = "chordLayoutCapoRectangleMltShape",
            defaultValue =
                MltShape(
                    type = MltObjectType.RECTANGLE,
                    shapeColor = Color(255, 0, 0, 255),
                    shapeOutlineColor = Color(255, 0, 0, 255),
                    shapeOutline = 2,
                ).setting(),
            description = "Табулатура аккорда - Capo - Shape",
        ),
        KaraokeProperty(
            key = "chordLayoutBackgroundRectangleMltShape",
            defaultValue =
                MltShape(
                    type = MltObjectType.RECTANGLE,
                    shapeColor = Color(0, 0, 0, 255),
                    shapeOutlineColor = Color(255, 255, 255, 20),
                    shapeOutline = 2,
                ).setting(),
            description = "Табулатура аккорда - Background - Shape",
        ),
        KaraokeProperty(
            key = "chordLayoutMutedRectangleMltShape",
            defaultValue =
                MltShape(
                    type = MltObjectType.RECTANGLE,
                    shapeColor = Color(255, 0, 0, 200),
                    shapeOutlineColor = Color(255, 0, 0, 0),
                    shapeOutline = 0,
                ).setting(),
            description = "Табулатура аккорда - Muted - Shape",
        ),
        KaraokeProperty(
            key = "chordLayoutFingerCircleMltShape",
            defaultValue =
                MltShape(
                    type = MltObjectType.CIRCLE,
                    shapeColor = Color(255, 0, 0, 255),
                    shapeOutlineColor = Color(255, 255, 255, 255),
                    shapeOutline = 2,
                ).setting(),
            description = "Табулатура аккорда - Finger - Shape",
        ),
        KaraokeProperty(
            key = "yandexSmartCaptchaClientKey",
            defaultValue = "",
            description = "Yandex SmartCaptcha — клиентский ключ (публичный, для формы регистрации на сайте)",
        ),
        KaraokeProperty(
            key = "yandexSmartCaptchaServerKey",
            defaultValue = "",
            description = "Yandex SmartCaptcha — серверный ключ (секретный, для валидации на бэкенде)",
        ),
        // Ограничение CPU тяжёлых заданий (KaraokeProcess) — глобальный переключатель + процент на тип задания.
        // 100 = без ограничения (поведение как раньше). Применяется только в момент старта задания, не влияет
        // на уже запущенные. См. Utils.kt: hostCpuCoreCount/dockerCpusFlag/cpulimitPrefix/cpuLimitPercentForType.
        KaraokeProperty(
            key = "resourceLimitsEnabled",
            defaultValue = false,
            description = "Ограничивать CPU тяжёлых заданий (иначе — безлимит)",
        ),
        KaraokeProperty(key = "cpuLimitPercentMeltLyrics", defaultValue = 100L, description = "Лимит CPU (%) для MELT_LYRICS"),
        KaraokeProperty(key = "cpuLimitPercentMeltKaraoke", defaultValue = 100L, description = "Лимит CPU (%) для MELT_KARAOKE"),
        KaraokeProperty(key = "cpuLimitPercentMeltChords", defaultValue = 100L, description = "Лимит CPU (%) для MELT_CHORDS"),
        KaraokeProperty(key = "cpuLimitPercentMeltTabs", defaultValue = 100L, description = "Лимит CPU (%) для MELT_TABS"),
        KaraokeProperty(key = "cpuLimitPercentDemucs2", defaultValue = 100L, description = "Лимит CPU (%) для DEMUCS2"),
        KaraokeProperty(key = "cpuLimitPercentDemucs5", defaultValue = 100L, description = "Лимит CPU (%) для DEMUCS5"),
        KaraokeProperty(
            key = "cpuLimitPercentKeyBpmFinder",
            defaultValue = 100L,
            description = "Лимит CPU (%) для Key/BPM Finder (docker-шаг)",
        ),
        KaraokeProperty(key = "cpuLimitPercentSheetsage", defaultValue = 100L, description = "Лимит CPU (%) для SHEETSAGE"),
        KaraokeProperty(key = "cpuLimitPercentSheetsage2", defaultValue = 100L, description = "Лимит CPU (%) для SHEETSAGE2"),
        KaraokeProperty(key = "cpuLimitPercentFf720Kar", defaultValue = 100L, description = "Лимит CPU (%) для FF_720_KAR"),
        KaraokeProperty(key = "cpuLimitPercentFf720Lyr", defaultValue = 100L, description = "Лимит CPU (%) для FF_720_LYR"),
        KaraokeProperty(key = "cpuLimitPercentRenderMp4", defaultValue = 100L, description = "Лимит CPU (%) для RENDER_MP4 (ffmpeg mux)"),
        // Автоматизация публикации в Telegram-канал (см. TelegramApiClient/TelegramUpdatesConsumer).
        // Фаза 1 — автоотлов ссылки на вышедший (отложенный, созданный вручную) пост через long-polling
        // getUpdates. Работа из России: Telegram периодически недоступен без VPN — telegramProxyUrl задаёт
        // HTTP-прокси (VLESS/xray) для авто-fallback "напрямую → прокси"
        KaraokeProperty(key = "telegramBotToken", defaultValue = "", description = "Telegram: токен бота-администратора канала"),
        KaraokeProperty(
            key = "telegramChannelUsername",
            defaultValue = "svoemestokaraoke",
            description = "Telegram: username канала (без @)",
        ),
        KaraokeProperty(key = "telegramChannelChatId", defaultValue = "", description = "Telegram: числовой chat_id канала (-100...)"),
        KaraokeProperty(
            key = "telegramBotApiBaseUrl",
            defaultValue = "https://api.telegram.org",
            description = "Telegram: базовый URL Bot API (Фаза 2 — локальный Local Bot API server, напр. http://localhost:8081)",
        ),
        KaraokeProperty(
            key = "telegramUpdatesOffset",
            defaultValue = 0L,
            description = "Telegram: курсор (offset) long-polling getUpdates — не редактировать вручную",
        ),
        KaraokeProperty(
            key = "telegramPollingEnabled",
            defaultValue = false,
            description = "Telegram: включить фоновый отлов вышедших постов (getUpdates)",
        ),
        KaraokeProperty(
            key = "telegramFallbackMatchWindowMin",
            defaultValue = 10L,
            description = "Telegram: окно (мин) для проверки времени поста относительно графика эфира",
        ),
        KaraokeProperty(
            key = "telegramProxyUrl",
            defaultValue = "",
            description = "Telegram: HTTP-прокси (VLESS/xray) для доступа при недоступности напрямую, напр. http://telegram-xray:1082. Пусто = только напрямую",
        ),
        KaraokeProperty(
            key = "telegramDirectTimeoutMs",
            defaultValue = 10_000L,
            description = "Telegram: таймаут прямого запроса перед переключением на прокси",
        ),
        KaraokeProperty(
            key = "telegramProxyModeTtlMs",
            defaultValue = 60_000L,
            description = "Telegram: как часто перепроверять восстановление прямого доступа, пока используется прокси",
        ),
        // Фаза 2 автопубликации: VLESS-конфиг прокси — задаётся прямо в коде через KaraokeProperties.
        // При старте karaoke-app генерирует /sm-karaoke/system/telegram-proxy/config.json из этих полей
        // и делает docker restart karaoke-telegram-proxy. Если telegramVlessEnabled=false — файл
        // не трогается (можно редактировать вручную), VLESS-свойства игнорируются.
        KaraokeProperty(
            key = "telegramVlessEnabled",
            defaultValue = false,
            description = "Telegram: включить генерацию VLESS-конфига xray из свойств (иначе используется существующий config.json на диске)",
        ),
        KaraokeProperty(
            key = "telegramVlessAddress",
            defaultValue = "",
            description = "Telegram VLESS: адрес удалённого xray-сервера (напр. 87.58.202.244)",
        ),
        KaraokeProperty(
            key = "telegramVlessPort",
            defaultValue = 443L,
            description = "Telegram VLESS: порт удалённого xray-сервера",
        ),
        KaraokeProperty(
            key = "telegramVlessUuid",
            defaultValue = "",
            description = "Telegram VLESS: UUID пользователя (xray vnext.users[].id)",
        ),
        KaraokeProperty(
            key = "telegramVlessFlow",
            defaultValue = "",
            description = "Telegram VLESS: flow (пусто для xhttp/tcp; xtls-rprx-vision для XTLS-direct)",
        ),
        KaraokeProperty(
            key = "telegramVlessNetwork",
            defaultValue = "tcp",
            description = "Telegram VLESS: transport network (tcp, ws, grpc, xhttp)",
        ),
        KaraokeProperty(
            key = "telegramVlessSecurity",
            defaultValue = "none",
            description = "Telegram VLESS: stream security (none, tls, reality)",
        ),
        KaraokeProperty(
            key = "telegramVlessPath",
            defaultValue = "/",
            description = "Telegram VLESS: path для ws/grpc/xhttp",
        ),
        KaraokeProperty(
            key = "telegramVlessHost",
            defaultValue = "",
            description = "Telegram VLESS: Host header для ws/grpc/xhttp (пусто = не задавать)",
        ),
        KaraokeProperty(
            key = "telegramVlessSni",
            defaultValue = "",
            description = "Telegram VLESS: SNI для tls/reality",
        ),
        KaraokeProperty(
            key = "telegramVlessAlpn",
            defaultValue = "h2,http/1.1",
            description = "Telegram VLESS: ALPN (через запятую; для tls/reality)",
        ),
        KaraokeProperty(
            key = "telegramVlessFingerprint",
            defaultValue = "chrome",
            description = "Telegram VLESS: uTLS fingerprint (для tls/reality)",
        ),
        KaraokeProperty(
            key = "telegramVlessPadding",
            defaultValue = "100-1000",
            description = "Telegram VLESS: xPaddingBytes для xhttp (формат min-max)",
        ),
        KaraokeProperty(
            key = "telegramProxyConfigPath",
            defaultValue = "/sm-karaoke/system/telegram-proxy/config.json",
            description = "Путь к xray config.json на хосте (монтируется в karaoke-telegram-proxy)",
        ),
        KaraokeProperty(
            key = "telegramProxyContainerName",
            defaultValue = "karaoke-telegram-proxy",
            description = "Имя docker-контейнера xray для docker restart",
        ),
        // Фаза 2 автоматизации публикации в Telegram (specs/113-telegram-demo-publish) — плановый бот
        // автопубликации демо-версии песни по наступлению её date/time. В отличие от Фазы 1
        // (telegramPollingEnabled — отлов уже вышедших постов), Фаза 2 САМА публикует демо-MP4 в канал
        // через sendVideo. telegramAutoPublishChannelId — тот же канал, что и Фаза 1, но явно задан
        // (не выводится из chat_id пришедшего channel_post).
        KaraokeProperty(
            key = "telegramAutoPublishEnabled",
            defaultValue = false,
            description = "Telegram Фаза 2: включить плановый бот автопубликации демо-MP4 (sendVideo). Endpoint /api/song/publishToTelegramNow работает независимо от этого флага",
        ),
        KaraokeProperty(
            key = "telegramAutoPublishChannelId",
            defaultValue = "",
            description = "Telegram Фаза 2: ID/username канала для sendVideo (напр. -1001234567890 или @svoemestokaraoke). Пусто = бот не публикует",
        ),
        KaraokeProperty(
            key = "telegramAutoPublishWindowMinutes",
            defaultValue = 59L,
            description = "Telegram Фаза 2: ширина скользящего окна тика (минуты), 1-1440. Бот публикует песни, чья date/time попала в [now - window, now]. Увеличено до 59 мин (02.08.2026) — иначе при простаивающем scheduler'е песни с publish_time=14:00 пропускаются в первом же тике после рестарта. Потом уменьшим обратно до 5-15 мин, когда scheduler станет стабильным.",
        ),
        KaraokeProperty(
            key = "telegramAutoPublishMaxFileSizeMb",
            defaultValue = 50L,
            description =
                "Telegram Фаза 2: лимит размера MP4 (МБ) для sendVideo. Стандартный Bot API — 50; " +
                    "локальный Bot API server — больше. При превышении ставит перерендер RENDER_MP4_DEMO с уменьшенными параметрами",
        ),
        // Автопубликация новостей в группу ВКонтакте (specs/121-vk-news-auto-publish).
        // Бот работает на admin-машине в karaoke-app (как Telegram-Фаза 2), на проде не разворачивается.
        // Читает tbl_news (категория air, publish_at <= now()) после sync LOCAL↔SERVER, публикует пост
        // в группу ВК через wall.post + video.save (демо-MP4). Идемпотентность по Song.idVk (tbl_songs.id_vk).
        // Два типа публикаций: air (авто) и premium (ручной, кнопка в карточке песни). Каждый тип — свой
        // шаблон (vkTemplateAir / vkTemplatePremium) с плейсхолдерами {author}, {songName}, {songNameCensored}, {year}, {album}, {link}, {id}, {newsBody}, {descriptionHeader}, {descriptionFooter}, {description}, {descriptionWithTimecodes}.
        // @see archive/docs/features/vk-news-auto-publish.md
        KaraokeProperty(
            key = "vkAutoPublishEnabled",
            defaultValue = false,
            description = "ВК: включить плановый бот автопубликации новостей категории air в группу ВК. Endpoint /api/song/publishToVkNow работает независимо от этого флага",
        ),
        KaraokeProperty(
            key = "vkGroupId",
            defaultValue = "",
            description = "ВК: ID группы (без минуса, напр. 123456). Бот добавляет '-' для owner_id. Пусто = бот не публикует",
        ),
        KaraokeProperty(
            key = "vkAccessToken",
            defaultValue = "",
            description =
                "ВК: Community access token (секрет, в git НЕ попадает). " +
                    "Получается из настроек группы: Управление → Работа с API → Ключи доступа. " +
                    "Используется для: wall.post от имени сообщества (✓ работает). " +
                    "НЕ работает для: video.save, photos.*, docs.* (только user-token с правом video/photos).",
        ),
        // specs/121 (фактически fix 02.08.2026): user-token с правом video/photos, полученный через
        // Implicit Flow Standalone-приложения (см. /api/utils/vkOAuthUrl).
        KaraokeProperty(
            key = "vkUserAccessToken",
            defaultValue = "",
            description =
                "ВК: User access token (секрет, в git НЕ попадает) с scopes `video,photos,wall,offline`. " +
                    "Получается через Implicit Flow Standalone-приложения VK (инструкция: `archive/docs/features/vk-news-auto-publish.md`, " +
                    "раздел \"User-token через Implicit Flow\"). Используется для: video.save и photos.*. " +
                    "Пусто = Vk-публикация работает только для премиум-выпусков (только текст через community-token).",
        ),
        KaraokeProperty(
            key = "vkAppId",
            defaultValue = 0L,
            description =
                "ВК: ID Standalone-приложения (целое число). " +
                    "Получается при создании Standalone-приложения: https://vk.com/apps?act=manage → " +
                    "Создать приложение → Standalone → Категория \"Другое\". Используется для Implicit Flow.",
        ),
        KaraokeProperty(
            key = "vkRedirectUri",
            defaultValue = "",
            description =
                "ВК: полный URL редиректа для OAuth (Implicit Flow / Code Flow). " +
                    "Например: \"https://sm-karaoke.ru/api/utils/vkOAuthCallback\". " +
                    "Должен быть задан в настройках приложения (https://oauth.vk.ru → \"Доверенный Redirect URL\").",
        ),
        // specs/121 fix 02.08.2026 + 21:00: client_secret Web-приложения (для Authorization Code Flow —
        // Implicit Flow на Web заблокирован VK и возвращает Security Error).
        KaraokeProperty(
            key = "vkClientSecret",
            defaultValue = "",
            description =
                "ВК: client_secret Web-приложения (секрет, в git НЕ попадает). " +
                    "Виден на https://oauth.vk.ru/ → \"Защищённый ключ\" (для Standalone) или " +
                    "\"Сервисный ключ доступа\" (для Web). Используется для Authorization Code Flow: " +
                    "обмен code → access_token через POST https://oauth.vk.ru/access_token.",
        ),
        KaraokeProperty(
            key = "vkApiVersion",
            defaultValue = "5.199",
            description = "ВК: версия VK API (стабильная, напр. 5.199)",
        ),
        // specs/151-vk-id-personal-token: миграция с oauth.vk.ru (заблокирован Security Error
        // 05.08.2026) на id.vk.ru. VK ID выдаёт refresh_token для автообновления access_token
        // (~1 час). Конфигурация приложения задаётся админом при регистрации Web-приложения
        // на https://id.vk.com/about/business/go/. Токены — после OAuth flow через
        // /api/utils/vkIdSaveTokens (admin) или /api/public/utils/vkIdOAuthCallback (прод).
        KaraokeProperty(
            key = "vkIdClientId",
            defaultValue = 0L,
            description =
                "VK ID (id.vk.ru): client_id Web-приложения (целое число, напр. 54704235). " +
                    "Получается при регистрации Web-приложения на https://id.vk.com/about/business/go/. " +
                    "Используется для Authorization Code Flow с PKCE. specs/151.",
        ),
        KaraokeProperty(
            key = "vkIdClientSecret",
            defaultValue = "",
            description =
                "VK ID (id.vk.ru): client_secret Web-приложения (секрет, в git НЕ попадает). " +
                    "Получается при регистрации Web-приложения (показывается 1 раз). " +
                    "Используется для обмена code → access_token через POST https://id.vk.ru/oauth2/token. specs/151.",
        ),
        KaraokeProperty(
            key = "vkIdRedirectUri",
            defaultValue = "",
            description =
                "VK ID (id.vk.ru): redirect URI (полный URL, должен ТОЧНО совпадать с " +
                    "зарегистрированным в кабинете VK ID). " +
                    "По умолчанию: https://sm-karaoke.ru/api/public/utils/vkIdOAuthCallback. specs/151.",
        ),
        KaraokeProperty(
            key = "vkIdAccessToken",
            defaultValue = "",
            description =
                "VK ID (id.vk.ru): access_token (секрет, в git НЕ попадает) с scopes " +
                    "vkid.personal_info+photos+wall+video, живёт ~1 час. " +
                    "Получается автоматически через /api/public/utils/vkIdOAuthUrl → " +
                    "/api/public/utils/vkIdOAuthCallback. VkApiClient.userAccessToken() читает " +
                    "этот ключ (или vkUserAccessToken как fallback). specs/151.",
        ),
        KaraokeProperty(
            key = "vkIdRefreshToken",
            defaultValue = "",
            description =
                "VK ID (id.vk.ru): refresh_token (секрет, в git НЕ попадает), живёт ~1 год. " +
                    "Используется VkIdTokenRefreshScheduler (каждый час) для обновления access_token " +
                    "через POST https://id.vk.ru/oauth2/token (grant_type=refresh_token). specs/151.",
        ),
        KaraokeProperty(
            key = "vkIdAccessTokenExpiresAt",
            defaultValue = "",
            description =
                "VK ID (id.vk.ru): ISO datetime истечения vkIdAccessToken (например, " +
                    "\"2026-08-05T12:34:56Z\"). VkIdTokenRefreshScheduler проверяет это значение " +
                    "и обновляет токен если до истечения < 30 минут. specs/151.",
        ),
        KaraokeProperty(
            key = "vkIdIdToken",
            defaultValue = "",
            description =
                "VK ID (id.vk.ru): id_token (JWT) с информацией о пользователе (OIDC). " +
                    "Сохраняется, но не валидируется в первой версии. specs/151.",
        ),
        KaraokeProperty(
            key = "vkIdRefreshNeeded",
            defaultValue = false,
            description =
                "VK ID (id.vk.ru): флаг «требуется повторная авторизация» — true когда " +
                    "refresh_token истёк или отозван. UI-индикатор для админа " +
                    "(\"нужно снова открыть /api/public/utils/vkIdOAuthUrl\"). specs/151.",
        ),
        KaraokeProperty(
            key = "vkIdRefreshLastError",
            defaultValue = "",
            description =
                "VK ID (id.vk.ru): текст последней ошибки refresh (для UI-индикатора и логов). " +
                    "Очищается при успешном refresh. specs/151.",
        ),
        KaraokeProperty(
            key = "vkProxyUrl",
            defaultValue = "",
            description = "ВК: HTTP-прокси (host:port) для доступа к VK API, если admin-машина за firewall. Пусто = прямой доступ. По образцу telegramProxyUrl",
        ),
        KaraokeProperty(
            key = "vkProxyModeTtlMs",
            defaultValue = 60000L,
            description = "ВК: TTL окна прокси-режима (мс), после которого бот пробует вернуться на прямой доступ. По образцу telegramProxyModeTtlMs",
        ),
        KaraokeProperty(
            key = "vkAutoPublishWindowMinutes",
            defaultValue = 5L,
            description = "ВК: ширина окна тика (минуты). Оставлено для консистентности с Telegram; источник триггера — tbl_news.publish_at, не дата песни",
        ),
        KaraokeProperty(
            key = "vkAutoPublishMaxVideoSizeMb",
            defaultValue = 50L,
            description = "ВК: лимит размера демо-MP4 (МБ) для video.save. При превышении ставит перерендер RENDER_MP4_DEMO с уменьшенными параметрами",
        ),
        KaraokeProperty(
            key = "vkAutoPublishRateLimitPerHour",
            defaultValue = 3L,
            description = "ВК: max постов в час (FR-006). Бот считает свои посты за последний час и переносит остаток на следующий тик",
        ),
        KaraokeProperty(
            key = "vkTemplateAir",
            defaultValue = "",
            description = "ВК: шаблон поста типа 'в эфире' (air, авто) с плейсхолдерами. Многострочная строка. Пусто = дефолт в коде (VkTemplateService)",
        ),
        KaraokeProperty(
            key = "vkTemplatePremium",
            defaultValue = "",
            description =
                "ВК: шаблон поста типа 'премиум-выпуск' (premium, ручной) с плейсхолдерами. " +
                    "Пусто = дефолт в коде (VkTemplateService) — на 02.08.2026 дефолт БЕЗ маркера {demoVideo}: " +
                    "video.save API требует user-token с правом video (есть только community-token), " +
                    "поэтому premium-публикация сейчас идёт без видео (только текст + ссылка). " +
                    "Для публикации с видео: добавить {demoVideo} и получить user-token с правом video через support VK.",
        ),
        // Предварительная подготовка превью перед публикацией в ВК (specs/130-vk-preview-generation).
        // Бот синхронно прогревает публичный URL изображения до создания поста, чтобы VK-бот получил
        // готовый PNG без задержки первой генерации. Гипотеза: текущие публикации без превью связаны с
        // тем, что бот ВК не дожидается ответа первой генерации `/api/public/song-vk-image/{id}`.
        // @see archive/docs/features/vk-news-auto-publish.md
        KaraokeProperty(
            key = "vkPreviewWarmupEnabled",
            defaultValue = true,
            description = "ВК: включить предварительный прогрев изображения перед wall.post. false = пропустить шаг (аварийный откат к старому flow)",
        ),
        KaraokeProperty(
            key = "vkPreviewWarmupUrl",
            defaultValue = "https://sm-karaoke.ru/api/public/song-vk-image/",
            description = "ВК: базовый URL endpoint'а прогрева превью (без токенов). Запрос: GET {url}{songId}",
        ),
        KaraokeProperty(
            key = "vkPreviewWarmupTimeoutMs",
            defaultValue = 30000L,
            description = "ВК: тайм-аут одного запроса прогрева (мс)",
        ),
        KaraokeProperty(
            key = "vkPreviewWarmupMaxAttempts",
            defaultValue = 2L,
            description = "ВК: число попыток прогрева (ретрай только transient-ошибок и 5xx)",
        ),
        // Надёжное превью публикации ВК через прикрепление обложки фото (specs/138-vk-photo-preview-attachment).
        // Бот загружает PNG-обложку песни через photos.getWallUploadServer + photos.saveWallPhoto
        // (user-token, scope photos) и прикрепляет её к посту через attachments=photo<owner>_<id>.
        // При сбое photos.* методов — fallback на docs.* (community-token). При полном сбое —
        // деградация (пост без превью). См. archive/docs/features/vk-news-auto-publish.md.
        KaraokeProperty(
            key = "vkPhotoAttachEnabled",
            defaultValue = true,
            description = "ВК: включить загрузку фото через photos.* методы. false = пропустить шаг, fallback сразу на docs.* (или деградация)",
        ),
        KaraokeProperty(
            key = "vkDocAttachEnabled",
            defaultValue = true,
            description = "ВК: включить fallback на docs.* методы (community-token) при сбое photos.*. false = при сбое photos.* сразу деградация (пост без превью)",
        ),
        KaraokeProperty(
            key = "vkPreviewImageWidth",
            defaultValue = 1200,
            description = "ВК: ширина PNG-превью песни (px), стандарт Open Graph. Используется endpoint /api/public/song-vk-image/{id} (karaoke-web)",
        ),
        KaraokeProperty(
            key = "vkPreviewImageHeight",
            defaultValue = 630,
            description = "ВК: высота PNG-превью песни (px), стандарт Open Graph. Используется endpoint /api/public/song-vk-image/{id} (karaoke-web)",
        ),
        KaraokeProperty(
            key = "telegramTemplateAir",
            defaultValue = "",
            description = "Telegram: шаблон caption типа 'в эфире' (air, авто) с плейсхолдерами {author}, {songName}, {songNameCensored}, {year}, {album}, {link}, {id}, {descriptionHeader}, {descriptionFooter}, {description}, {descriptionWithTimecodes}. Лимит 1024 символа. Пусто = дефолт в коде (TelegramTemplateService)",
        ),
        KaraokeProperty(
            key = "telegramTemplatePremium",
            defaultValue = "",
            description = "Telegram: шаблон caption типа 'премиум-выпуск' (premium) с плейсхолдерами. Лимит 1024. Пусто = дефолт в коде (TelegramTemplateService)",
        ),
        // Мониторинг ключевых моментов проекта (светофор в хедере webvue3, MonitoringService/MonitorRegistry).
        // monitorDismissed - служебное поле (JSON key->contentHash прочитанных алертов), не редактировать вручную.
        KaraokeProperty(key = "monitorDismissed", defaultValue = "{}", description = "Мониторинг: прочитанные алерты (служебное, JSON)"),
        KaraokeProperty(
            key = "monitorProdDownCriticalMinutes",
            defaultValue = 5L,
            description = "Мониторинг: через сколько минут недоступности прод-сервера предупреждение становится критическим",
        ),
        // Авто-расстановка маркеров через Whisper ASR (SubsEdit "Авто-маркеры") — см. WhisperAsrService.
        KaraokeProperty(
            key = "whisperAsrUrl",
            defaultValue = "",
            description = "Whisper ASR: полный URL /v1/audio/transcriptions (напр. http://<admin-host>:8015/v1/audio/transcriptions). Пусто = функция выключена",
        ),
        KaraokeProperty(
            key = "whisperApiKey",
            defaultValue = "",
            description = "Whisper ASR: Bearer-токен (WHISPER_API_KEY в docker-compose whisper-сервера)",
        ),
        KaraokeProperty(
            key = "whisperLanguage",
            defaultValue = "ru",
            description = "Whisper ASR: код языка для распознавания",
        ),
        KaraokeProperty(
            key = "whisperTimeoutMs",
            defaultValue = 300_000L,
            description = "Whisper ASR: таймаут HTTP-запроса распознавания (миллисекунды)",
        ),
        // Forced-alignment сервис (alignment-ml/serve.py) — точная расстановка маркеров по уже
        // известному тексту, взамен Whisper ASR (см. AlignmentServiceClient).
        KaraokeProperty(
            key = "alignmentServiceUrl",
            defaultValue = "",
            description = "Forced-alignment: полный URL /align (напр. http://<admin-host>:8017/align, см. alignment-ml/serve.py). Пусто = функция выключена",
        ),
        KaraokeProperty(
            key = "alignmentServiceTimeoutMs",
            defaultValue = 300_000L,
            description = "Forced-alignment: таймаут HTTP-запроса (миллисекунды)",
        ),
        KaraokeProperty(
            key = "alignmentUseFinetunedModel",
            defaultValue = false,
            description =
                "Forced-alignment: по умолчанию использовать дообученный чекпоинт (train.py) вместо " +
                    "baseline MMS_FA - требует ALIGN_MODEL_PATH на сервере serve.py. Переопределяется на " +
                    "конкретный запуск флажком в модалке «Точные маркеры» в SubsEdit",
        ),
        // LM Studio (OpenAI-совместимый /v1/chat/completions) на хост-машине админа - LLM для
        // поиска текстов песен (ScraperAgent) и AI-редактора текста (TextCorrectorAgent, SubsEdit
        // "AI-редактор текста"). Заменяет собой прежний путь через LangChain4j + Ollama.
        // ВАЖНО: при включённом в LM Studio "Обслуживание по локальной сети" сервер слушает
        // конкретный LAN-адрес хоста (видно в Developer -> Local Server -> "Reachable at"), а НЕ
        // 0.0.0.0 - поэтому host.docker.internal туда не достучится, нужен именно этот LAN IP.
        KaraokeProperty(
            key = "lmStudioUrl",
            defaultValue = "",
            description =
                "LM Studio: полный URL /v1/chat/completions. Берите адрес из LM Studio -> Developer -> " +
                    "Local Server -> \"Reachable at\" (обычно LAN IP хоста, не host.docker.internal). Пусто = функция выключена. " +
                    "Fallback: используется, когда пресет DSH (llmProvider/llmModel) не выбран (FR-008); " +
                    "также служит ручным fallback-вводом произвольного OpenAI-compatible провайдера (FR-007)",
        ),
        KaraokeProperty(
            key = "lmStudioModel",
            defaultValue = "",
            description = "LM Studio: id модели, загруженной в LM Studio (см. вкладку Local Server / список /v1/models)",
        ),
        KaraokeProperty(
            key = "lmStudioApiKey",
            defaultValue = "",
            description = "LM Studio: Bearer-токен, если в LM Studio включена проверка ключа (обычно не требуется)",
        ),
        KaraokeProperty(
            key = "lmStudioTimeoutMs",
            defaultValue = 120_000L,
            description =
                "LM Studio: таймаут HTTP-запроса (миллисекунды). Также общий таймаут вызовов " +
                    "хост-фасада LLM (llmProvider/llmModel)",
        ),
        // Настраиваемый LLM-провайдер (specs/796-llm-provider-config, KARAOKE-467): «Пресет DSH» —
        // пара провайдер+модель из конфигурации DSH админ-машины; запросы идут через хост-фасад
        // (llm-facade/, bridge-адрес) с ключами из DSH-credentials (в Karaoke НЕ дублируются, FR-004).
        // Пустые llmProvider/llmModel → работает fallback lmStudio* как прежде (FR-008/SC-006).
        KaraokeProperty(
            key = "llmProvider",
            defaultValue = "",
            description =
                "LLM: route key провайдера DSH («Пресет DSH») из списка хост-фасада (/api/llm/providers). " +
                    "Пусто = пресет не выбран, работает fallback lmStudio*",
        ),
        KaraokeProperty(
            key = "llmModel",
            defaultValue = "",
            description = "LLM: id модели провайдера DSH (из списка хост-фасада). Пусто = пресет не выбран",
        ),
        KaraokeProperty(
            key = "llmFacadeUrl",
            defaultValue = "",
            description =
                "LLM: базовый URL хост-фасада DSH-провайдеров (bridge-адрес, например http://172.18.0.1:8096). " +
                    "Пусто = пресет недоступен; при выбранном пресете — ошибка, НЕ скрытый fallback на lmStudio* (FR-009)",
        ),
        KaraokeProperty(
            key = "llmFacadeToken",
            defaultValue = "",
            description =
                "LLM: shared secret заголовка X-Facade-Token хост-фасада (секрет, BR-247: хранится в " +
                    "Karaoke.properties файл 600, не в БД; в UI не отображается открыто). Значение НЕ коммитится",
        ),
        // Автоматическая премиум-публикация при становлении песни доступной (specs/122-premium-auto-publish).
        // Отдельный плановый тик (PremiumAutoPublishScheduler) ищет песни с newsPremiumPublishPending=true
        // в player_readiness_flags (выставляется в Song.markNewsAvailableIfReady при first-time
        // newsAvailableAnnounced=false→true) и публикует их в Telegram (PREMIUM-шаблон) и VK (PREMIUM-шаблон)
        // БЕЗ сохранения id в песню — чтобы этот же slot заняла будущая air-публикация при выходе в эфир.
        // Идемпотентность — newsPremiumTelegramSent / newsPremiumVkSent (отдельные по каналам).
        KaraokeProperty(
            key = "premiumAutoPublishEnabled",
            defaultValue = false,
            description = "Премиум-публикация: включить плановый бот автопубликации премиум-выпусков в Telegram+VK. Endpoint /api/song/publishPremium работает независимо от этого флага",
        ),
        KaraokeProperty(
            key = "premiumAutoPublishMaxAttempts",
            defaultValue = 3L,
            description = "Премиум-публикация: максимум попыток на канал перед тем как пометить задачу FAILED (premiumAutoPublishState=FAILED, newsPremiumPublishPending=false). 0/отрицательное = 3",
        ),
        KaraokeProperty(
            key = "songSaveLockedTimeoutMs",
            defaultValue = 5000L,
            description =
                "Таймаут (мс) для SELECT FOR NO KEY UPDATE в Song.saveToDbLocked() (specs/299). " +
                    "При превышении — PSQLException с SQL state 55P03 (lock timeout), saveToDbLocked возвращает false. " +
                    "Default 5000 (5 сек) — оптимальный баланс между deadlock-устойчивостью и пользовательским опытом.",
        ),
        // specs/358-rows-per-page: количество строк на странице для admin-таблиц.
        // Глобально per-table (НЕ per-user) — все админы видят одно значение.
        KaraokeProperty(key = "ui.songs.rows_per_page", defaultValue = 50, description = "Количество строк на странице в таблице «Песни»"),
        KaraokeProperty(key = "ui.authors.rows_per_page", defaultValue = 30, description = "Количество строк на странице в таблице «Авторы»"),
        KaraokeProperty(key = "ui.albums.rows_per_page", defaultValue = 30, description = "Количество строк на странице в таблице «Альбомы»"),
        KaraokeProperty(key = "ui.pictures.rows_per_page", defaultValue = 30, description = "Количество строк на странице в таблице «Картинки»"),
        KaraokeProperty(key = "ui.site_users.rows_per_page", defaultValue = 30, description = "Количество строк на странице в таблице «Пользователи сайта»"),
        KaraokeProperty(key = "ui.subscriptions.rows_per_page", defaultValue = 25, description = "Количество строк на странице в таблице «Подписки»"),
        KaraokeProperty(key = "ui.share_links.rows_per_page", defaultValue = 25, description = "Количество строк на странице в таблице «Шаринг-ссылки»"),
        KaraokeProperty(key = "ui.dictionaries.rows_per_page", defaultValue = 30, description = "Количество строк на странице в таблице «Справочники»"),
        KaraokeProperty(key = "ui.properties.rows_per_page", defaultValue = 50, description = "Количество строк на странице в таблице «Свойства»"),
        KaraokeProperty(key = "ui.site_playlists.rows_per_page", defaultValue = 30, description = "Количество строк на странице в таблице «Плейлисты сайта»"),
        KaraokeProperty(key = "ui.listening_history.rows_per_page", defaultValue = 500, description = "Количество строк на странице в таблице «История прослушиваний» (передаётся как pageSize в /api/listeninghistory/digest)"),
        KaraokeProperty(key = "ui.processes.rows_per_page", defaultValue = 50, description = "Количество строк на странице в таблице «Процессы» (передаётся как limit в /api/admin/processes)"),
        KaraokeProperty(key = "ui.news.rows_per_page", defaultValue = 30, description = "Количество строк на странице в таблице «Новости»"),
        // specs/674-kortege-execution: кортежное исполнение и проверка целостности.
        KaraokeProperty(
            key = "queue.tuple.temp_ttl_hours",
            defaultValue = 24,
            description = "TTL (часы) осиротевших временных каталогов кортежа для janitor (674, FR-005)",
        ),
        KaraokeProperty(
            key = "queue.tuple.janitor_interval_minutes",
            defaultValue = 60,
            description = "Интервал запуска janitor временных каталогов кортежа, минуты (674, FR-005)",
        ),
        KaraokeProperty(
            key = "queue.integrity.enabled",
            defaultValue = false,
            description =
                "Ежедневная проверка целостности артефактов (report-only; 674, FR-014). " +
                    "Расписание — Spring-свойство karaoke.integrity.cron, по умолчанию 0 0 4 * * *",
        ),
        // specs/544-song-artifact-cleanup: флаги автоуборки артефактов песни (FR-011).
        // cleanupEnabled=false по умолчанию — поведение идентично сегодняшнему, пока
        // владелец не включит уборку осознанно. cleanupDryRun=true по умолчанию — даже
        // при включённой уборке сначала только сообщаем, что было бы удалено.
        KaraokeProperty(
            key = "cleanupEnabled",
            defaultValue = false,
            description =
                "Автоуборка артефактов песни (specs/544): удаление после этапов жизненного цикла. " +
                    "false (дефолт) — поведение идентично прежнему, ничего не удаляется",
        ),
        KaraokeProperty(
            key = "cleanupDryRun",
            defaultValue = true,
            description =
                "Автоуборка артефактов песни: сухой прогон. true (дефолт) — логируем, " +
                    "что было бы удалено, и не удаляем ничего",
        ),
        KaraokeProperty(
            key = "cleanupJournalDir",
            defaultValue = "/sm-karaoke/system/cleanup-logs",
            description =
                "Каталог журнала удалений (TSV: путь, размер, класс, результат, дата, " +
                    "кто утвердил, runId)",
        ),
        KaraokeProperty(
            key = "cleanupPlanVolumeTolerancePercent",
            defaultValue = 10,
            description =
                "Допустимое расхождение (в процентах) между объёмом класса в отчёте сухого " +
                    "прогона и ожидаемым объёмом из реестра классов; больше — предупреждение в отчёте",
        ),
        // KARAOKE-429 (спека 739): удаление песни с каскадной уборкой.
        // Флаг — предохранитель, а не декорация: при false все эндпоинты фичи
        // отвечают 503 song_delete_disabled и НИЧЕГО не удаляют. Дефолт false —
        // поведение системы при выключенном флаге идентично текущему; операции
        // необратимы, поэтому включать фичу должен владелец (ADR local-0001).
        KaraokeProperty(
            key = "songDeleteEnabled",
            defaultValue = false,
            description =
                "Удаление песни с каскадной уборкой (specs/739): удаление строки песни " +
                    "в LOCAL и SERVER-БД и фоновая уборка её файлов и объектов. " +
                    "false (дефолт) — эндпоинты фичи отвечают 503 song_delete_disabled, " +
                    "ничего не удаляется",
        ),
    )
