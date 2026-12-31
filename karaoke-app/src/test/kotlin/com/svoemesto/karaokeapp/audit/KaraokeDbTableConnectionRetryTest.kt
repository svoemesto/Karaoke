package com.svoemesto.karaokeapp.audit

import com.svoemesto.karaokeapp.DatabaseUnavailableException
import com.svoemesto.karaokeapp.DbAvailability
import com.svoemesto.karaokeapp.FakeKaraokeConnection
import com.svoemesto.karaokeapp.model.Author
import com.svoemesto.karaokeapp.model.KaraokeDbTable
import com.svoemesto.karaokeapp.services.KSS_APP
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.SAC_APP
import com.svoemesto.karaokeapp.services.StorageApiClient
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.ArgumentMatchers
import org.mockito.Mockito
import java.sql.Connection
import java.sql.SQLException
import java.util.concurrent.TimeUnit

/**
 * KARAOKE-481: прозрачный повтор чтения при обрыве соединения БД.
 *
 * Дефект: в логах karaoke-app периодически возникают
 * `DB-READ-001` (sqlState 08006, `EOFException` / `Connection reset`) при чтении
 * таблиц. Причина — молча обрывающийся туннель до прод-БД
 * (WireGuard → nginx L4 :5433, `proxy_timeout 300s`). Обёртка
 * [DbAvailability.withRetryOnConnectionFailure] (KARAOKE-386) навешана на
 * `loadList` и должна делать один прозрачный повтор, но в нестрогом режиме
 * (`throwOnError=false`, дефолт) [KaraokeDbTable.loadListInternal] проглатывал
 * `SQLException` и возвращал `emptyList()` — обёртка не видела исключения,
 * повтор не выполнялся (замер: 59 ошибок чтения за неделю, 0 событий
 * `DB-RETRY-001`), а сбой соединения был неотличим от «строк нет» (BR-184).
 *
 * Контракт после правки:
 * - ошибка уровня соединения (SQLState `08*`) пробрасывается наверх независимо
 *   от `throwOnError` → обёртка делает один повтор; после исчерпания попыток —
 *   [DatabaseUnavailableException];
 * - ошибки SQL-логики (`23505`) в нестрогом режиме по-прежнему НЕ повторяются
 *   и не пробрасываются (WARN + `emptyList()`);
 * - перед пробросом соединение помечается битым (`markConnectionBroken`),
 *   чтобы следующий `getConnection()` открыл новый канал (BR-274).
 *
 * Офлайн: живая БД не нужна — JDBC замокан.
 */
class KaraokeDbTableConnectionRetryTest {
    // KSS_APP/SAC_APP — lateinit-глобалы приложения (KaraokeAppService). В тестовой среде
    // Spring-контекста нет, поэтому подменяем их моками.
    private val storageService: KaraokeStorageService = Mockito.mock(KaraokeStorageService::class.java)
    private val storageApiClient: StorageApiClient = Mockito.mock(StorageApiClient::class.java)

    init {
        KSS_APP = storageService
        SAC_APP = storageApiClient
    }

    /** FakeKaraokeConnection со счётчиком markConnectionBroken (BR-274). */
    private class PoisonTrackingConnection(
        jdbc: Connection
    ) : FakeKaraokeConnection(jdbcConnection = jdbc) {
        var brokenMarks = 0

        override fun markConnectionBroken() {
            brokenMarks++
            super.markConnectionBroken()
        }
    }

    /**
     * Мок-JDBC, у которого `createStatement()` бросает заданное исключение —
     * имитация обрыва соединения на первом же обращении (мёртвый сокет).
     */
    private class JdbcThrowingOnCreateStatement(
        private val error: SQLException,
    ) {
        val connection: Connection = Mockito.mock(Connection::class.java)

        init {
            Mockito
                .`when`(connection.createStatement())
                .thenThrow(error)
            Mockito
                .`when`(connection.prepareStatement(ArgumentMatchers.anyString()))
                .thenThrow(error)
        }
    }

    private fun loadAuthors(database: FakeKaraokeConnection): List<Author> =
        KaraokeDbTable
            .loadList(
                clazz = Author::class,
                tableName = "tbl_authors",
                whereList = emptyList(),
                database = database,
                storageService = storageService,
                storageApiClient = storageApiClient,
                // ignoreUseInList=true — SELECT без списка колонок, тест не зависит от
                // information_schema.
                ignoreUseInList = true,
                // throwOnError=false — дефолт нестрогого режима: именно этот путь
                // раньше проглатывал ошибку соединения.
            ).filterIsInstance<Author>()

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `обрыв соединения не глотается — обёртка делает прозрачный повтор`() {
        val jdbc =
            JdbcThrowingOnCreateStatement(
                SQLException("Ошибка ввода/вывода при отправке бэкенду", "08006"),
            )
        val database = PoisonTrackingConnection(jdbc.connection)

        val thrown =
            runCatching { loadAuthors(database) }.exceptionOrNull()

        // До правки: emptyList() без исключения (ошибка проглочена). После:
        // оба уровня обёртки исчерпаны → DatabaseUnavailableException.
        val failure = assertInstanceOf(DatabaseUnavailableException::class.java, thrown)
        assertEquals(DbAvailability.CODE_UNAVAILABLE, failure.code)
        assertEquals(
            2,
            database.getConnectionCalls.get(),
            "ровно одна попытка + один прозрачный повтор (BR-274: повтор на новом соединении)",
        )
        assertTrue(
            database.brokenMarks >= 1,
            "соединение помечено битым перед повтором (markConnectionBroken)",
        )
    }

    @Test
    @Timeout(value = 10, unit = TimeUnit.SECONDS)
    fun `ошибка SQL-логики не повторяется и не пробрасывается`() {
        val jdbc =
            JdbcThrowingOnCreateStatement(
                SQLException("duplicate key", "23505"),
            )
        val database = FakeKaraokeConnection(jdbcConnection = jdbc.connection)

        val result = loadAuthors(database)

        assertTrue(result.isEmpty(), "нестрогой режим: пустой список, без исключения")
        assertEquals(1, database.getConnectionCalls.get(), "повтора нет — ошибки данных не маскируем")
    }
}
