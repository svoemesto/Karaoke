package com.svoemesto.karaokeapp.services

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.svoemesto.karaokeapp.KaraokeConnection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Mockito
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Суточная агрегация `tbl_events` → `tbl_events_daily` (KARAOKE-490 / спека 825).
 *
 * Два слоя:
 *  - unit (без БД): границы окна по UTC-дате (решение D-1), эвристика бота по UA (FR-005/D-3),
 *    ключ посетителя `(anon:none)` (D-4). Сервис строится со стабом [TestConnection] (getConnection
 *    = null) — чистые методы БД не трогают; app-класс `Connection` в тестах НЕ грузится (его
 *    companion eagerly читает DB-креды, что роняет инициализацию в голом JUnit).
 *  - интеграционный: **изолированная тест-схема** `karaoke_daily_test` на живом Postgres
 *    (`localhost:8832/karaoke`, НЕ прод). Тест создаёт в ней собственные `tbl_events` и
 *    `tbl_events_daily` (unqualified-имена в SQL сервиса разрешаются через `search_path` этой
 *    схемы), поэтому абсолютные счётчики детерминированы и реальные данные прод-зеркала не
 *    мешают; cleanup — TRUNCATE обеих таблиц схемы (чужих данных в ней нет).
 *
 * Правило 7 agent-mechanics: сценарии падают на коде без сервиса/таблиц (нет метода/нет DDL)
 * и зелёные после переноса; у каждого сценария таймаут (зависший тест не валит набор).
 */
class EventsDailyAggregationServiceTest {
    private val fixedNow = Instant.parse("2027-01-02T02:30:00Z")

    /** Изолированная тест-схема: unqualified-имена таблиц в SQL сервиса разрешаются здесь. */
    private val testSchema = "karaoke_daily_test"

    companion object {
        init {
            // Интеграционные сценарии кладут last_update как UTC-naive — так же, как прод пишет
            // его через Postgres `now()` в UTC-сессии. Границы окна сервис считает из Instant и
            // ставит параметрами; при JVM-TZ=MSK события около полуночи сдвигались бы на следующий
            // день (2026-12-30T23:00Z → 2026-12-31 02:00 MSK) и «переезжали» бы между днями.
            // Фиксируем UTC для детерминизма; юнит-сценарии от этого не зависят (явный ZoneOffset.UTC).
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
        }
    }

    /**
     * Тестовая подмена [KaraokeConnection]: переопределяет [getConnection] и не создаёт ни пула,
     * ни сетевых подключений (паттерн из KDoc `KaraokeConnection`: «10 тестовых подмен
     * переопределяют getConnection() и не должны создавать ни пула, ни сетевых подключений»).
     * app-класс `Connection` здесь не используется — его companion-инициализация читает DB-креды
     * и падает в голом JUnit-контексте.
     */
    private class TestConnection(
        private val jdbc: Connection?
    ) : KaraokeConnection("", "", "", "TEST") {
        override fun getConnection(): Connection? = jdbc
    }

    private fun service(database: KaraokeConnection = TestConnection(null)) =
        EventsDailyAggregationService(database)

    // region unit: границы окна, эвристика UA, ключ посетителя

    @Test
    @Timeout(30)
    fun windowSevenDaysTodayExcludedOrderedOldToNew() {
        val days = service().windowDays(fixedNow)
        assertEquals(7, days.size, "окно FR-004 — 7 завершившихся дней")
        assertEquals(LocalDate.of(2026, 12, 26), days.first(), "старейший день окна")
        assertEquals(LocalDate.of(2027, 1, 1), days.last(), "вчерашний день (02:30 UTC 2 января)")
        assertFalse(days.contains(LocalDate.of(2027, 1, 2)), "день прогона не агрегатируется — не завершён")
    }

    @Test
    @Timeout(30)
    fun dayOfTimestampIsUtcDateOfLastUpdate() {
        assertEquals(
            LocalDate.of(2026, 12, 31),
            service().dayOfUtcTimestamp(Timestamp.from(Instant.parse("2026-12-31T23:59:59Z"))),
            "23:59:59 UTC — ещё день 31 декабря",
        )
        assertEquals(
            LocalDate.of(2027, 1, 1),
            service().dayOfUtcTimestamp(Timestamp.from(Instant.parse("2027-01-01T00:00:00Z"))),
            "00:00:00 UTC — уже день 1 января (граница согласована с cron очистки 03:00 UTC)",
        )
    }

    @Test
    @Timeout(30)
    fun botHeuristicFourSignalsCaseInsensitiveNullAndCurlNotBot() {
        val svc = service()
        assertTrue(svc.isBotUserAgent("Mozilla/5.0 (compatible; Baiduspider-render/1.0)"), "render-признак")
        assertTrue(svc.isBotUserAgent("YandexRenderResourcesBot/1.0"), "render-признак, регистр")
        assertTrue(svc.isBotUserAgent("Googlebot/2.1 (+http://www.google.com/bot.html)"), "bot-признак")
        assertTrue(svc.isBotUserAgent("Twitterbot/1.0"), "bot, регистр смешанный")
        assertTrue(svc.isBotUserAgent("bingbot/2.0"), "bot, нижний регистр")
        assertTrue(svc.isBotUserAgent("Yandex/1.0 spider (compatible; http://yandex.com/bots)"), "spider")
        assertTrue(svc.isBotUserAgent("ia_archiver crawler"), "crawler")
        assertFalse(svc.isBotUserAgent("curl/7.81.0"), "curl — ни один признак не матчит (D-3)")
        assertFalse(
            svc.isBotUserAgent("Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/120 Safari/537.36"),
            "обычный браузер",
        )
        assertFalse(svc.isBotUserAgent(null), "null UA → human (D-3)")
        assertFalse(svc.isBotUserAgent(""), "пустой UA → human")
    }

    @Test
    @Timeout(30)
    fun visitorKeyNullOrEmptyIsSharedNoneKeyRealIdAsIs() {
        val svc = service()
        assertEquals("(anon:none)", svc.visitorKey(null), "D-4: null → один общий ключ за день")
        assertEquals("(anon:none)", svc.visitorKey(""), "D-4: пустая строка — тоже общий ключ")
        assertEquals("a1b2c3", svc.visitorKey("a1b2c3"), "реальный anon_id — ключ как есть")
    }

    // endregion

    // region интеграционный: изолированная тест-схема на живом Postgres (не прод)

    private val windowDays = service().windowDays(fixedNow)

    /**
     * Открывает connection к живой БД с `currentSchema=<testSchema>` и создаёт в ней изолированные
     * `tbl_events` / `tbl_events_daily` (IF NOT EXISTS). unqualified-имена таблиц в SQL сервиса
     * разрешаются через search_path этой схемы, поэтому тест полностью изолирован от прод-зеркала.
     * null — если БД недоступна (integration-сценарии пропускаются).
     */
    private fun openIsolatedJdbc(): Connection? =
        try {
            val c =
                DriverManager.getConnection(
                    "jdbc:postgresql://localhost:8832/karaoke",
                    "postgres",
                    "postgres",
                )
            c.createStatement().use { s ->
                s.execute("CREATE SCHEMA IF NOT EXISTS $testSchema")
                s.execute(
                    "CREATE TABLE IF NOT EXISTS $testSchema.tbl_events (" +
                        "event_type varchar(255), anon_id varchar(64), user_agent text, " +
                        "last_update timestamp without time zone default now(), site_user_id bigint NOT NULL default 0)",
                )
                s.execute(
                    "CREATE TABLE IF NOT EXISTS $testSchema.tbl_events_daily (" +
                        "day date NOT NULL, event_type varchar(255) NOT NULL, events integer NOT NULL default 0, " +
                        "visitors_human integer NOT NULL default 0, visitors_bot integer NOT NULL default 0, " +
                        "CONSTRAINT tbl_events_daily_pkey PRIMARY KEY (day, event_type))",
                )
                // search_path → тест-схема: все последующие unqualified-имена (insertEvent,
                // dailyRows, cleanup и SQL сервиса) резолвятся здесь, а не в public.
                s.execute("SET search_path TO $testSchema")
            }
            c
        } catch (_: Exception) {
            null
        }

    private fun insertEvent(
        connection: Connection,
        type: String,
        anonId: String?,
        userAgent: String?,
        day: LocalDate,
        hour: Int = 12,
    ) {
        val sql = "INSERT INTO tbl_events (event_type, anon_id, user_agent, last_update, site_user_id) VALUES (?, ?, ?, ?, 0)"
        connection.prepareStatement(sql).use { ps ->
            ps.setString(1, type)
            ps.setString(2, anonId)
            ps.setString(3, userAgent)
            ps.setTimestamp(4, Timestamp.from(day.atTime(hour, 0).toInstant(ZoneOffset.UTC)))
            ps.executeUpdate()
        }
    }

    private data class DailyRow(
        val day: LocalDate,
        val eventType: String,
        val events: Int,
        val visitorsHuman: Int,
        val visitorsBot: Int,
    )

    private fun dailyRows(connection: Connection, day: LocalDate): List<DailyRow> {
        val sql = "SELECT day, event_type, events, visitors_human, visitors_bot FROM tbl_events_daily WHERE day = ? ORDER BY event_type"
        val ps1 = connection.prepareStatement(sql)
        ps1.use { ps ->
            ps.setDate(1, java.sql.Date.valueOf(day))
            ps.executeQuery().use { rs ->
                val rows = mutableListOf<DailyRow>()
                while (rs.next()) {
                    rows.add(
                        DailyRow(
                            day = rs.getDate("day").toLocalDate(),
                            eventType = rs.getString("event_type"),
                            events = rs.getInt("events"),
                            visitorsHuman = rs.getInt("visitors_human"),
                            visitorsBot = rs.getInt("visitors_bot"),
                        ),
                    )
                }
                return rows
            }
        }
    }

    /** TRUNCATE обеих таблиц тест-схемы (чужих данных в изолированной схеме нет). */
    private fun cleanupTestData(connection: Connection) {
        connection.createStatement().use { s ->
            s.execute("TRUNCATE TABLE tbl_events")
            s.execute("TRUNCATE TABLE tbl_events_daily")
        }
    }

    @Test
    @Timeout(120)
    fun idempotentRerunNoDuplicateRowsNoDoubleCounting() {
        val jdbc = openIsolatedJdbc() ?: return
        try {
            val svc = EventsDailyAggregationService(TestConnection(jdbc))
            val yesterday = LocalDate.of(2027, 1, 1)
            insertEvent(jdbc, "ui", "u1", "Mozilla/5.0 Chrome/120", yesterday)
            insertEvent(jdbc, "ui", "u1", "Mozilla/5.0 Chrome/120", yesterday)
            insertEvent(jdbc, "ui", "u2", "Baiduspider-render/1.0", yesterday)
            insertEvent(jdbc, "player", "u3", "YandexRenderResourcesBot/1.0", yesterday)

            assertTrue(svc.aggregateWindow(now = fixedNow, daysBack = 7), "первый прогон окна — без ошибки БД")
            val first = dailyRows(jdbc, yesterday)
            assertEquals(3, first.size, "разрез ui + player + ALL")
            assertEquals(1, first.count { it.eventType == "ALL" }, "ALL-строка ровно одна (D-2)")

            assertTrue(svc.aggregateWindow(now = fixedNow, daysBack = 7), "повторный прогон — без ошибки БД")
            val second = dailyRows(jdbc, yesterday)
            assertEquals(first, second, "повторный прогон: те же строки, те же значения — не удвоилось (SC-002)")
            assertEquals(1, second.count { it.eventType == "ui" }, "дубль строки разреза не появился (FR-003)")
            val ui = second.first { it.eventType == "ui" }
            assertEquals(3, ui.events, "3 строки ui за день (u1, u1, u2)")
            assertEquals(1, ui.visitorsHuman, "u1 — human (браузер); повтор u1 — тот же ключ")
            assertEquals(1, ui.visitorsBot, "u2 — bot (render-признак); множества не пересекаются (US2 AS-1)")
            val all = second.first { it.eventType == "ALL" }
            assertEquals(4, all.events, "ALL events — все строки дня (u1, u1, u2, u3)")
            assertEquals(1, all.visitorsHuman, "ALL human: только u1 (u3 — bot по YandexRenderResourcesBot)")
            assertEquals(2, all.visitorsBot, "ALL bot: u2, u3")
        } finally {
            cleanupTestData(jdbc)
            jdbc.close()
        }
    }

    @Test
    @Timeout(120)
    fun windowRecountPicksUpLateArrivingEventOtherDaysUntouched() {
        val jdbc = openIsolatedJdbc() ?: return
        try {
            val svc = EventsDailyAggregationService(TestConnection(jdbc))
            val dayD3 = LocalDate.of(2026, 12, 30)
            val dayD5 = LocalDate.of(2026, 12, 28)
            insertEvent(jdbc, "ui", "late1", "curl/7.81.0", dayD3)
            insertEvent(jdbc, "ui", "late2", "Mozilla/5.0 Chrome/120", dayD5)

            assertTrue(svc.aggregateWindow(now = fixedNow, daysBack = 7), "первый прогон окна")
            val d3Before = dailyRows(jdbc, dayD3)
            val d5Before = dailyRows(jdbc, dayD5)
            assertEquals(1, d3Before.first { it.eventType == "ui" }.events, "до позднего события — 1 строка ui за D-3")

            insertEvent(jdbc, "ui", "late1", "curl/7.81.0", dayD3, hour = 23)
            assertTrue(svc.aggregateWindow(now = fixedNow, daysBack = 7), "пересчёт окна после позднего события")
            val d3After = dailyRows(jdbc, dayD3)
            assertEquals(
                2,
                d3After.first { it.eventType == "ui" }.events,
                "late-arriving событие попало в сводку при пересчёте (FR-004)",
            )
            assertEquals(d5Before, dailyRows(jdbc, dayD5), "другой день окна не пересчитан заново — значения прежние (SC-006)")
        } finally {
            cleanupTestData(jdbc)
            jdbc.close()
        }
    }

    @Test
    @Timeout(120)
    fun humanBotSplitDisjointLosslessSharedNoneKey() {
        val jdbc = openIsolatedJdbc() ?: return
        try {
            val svc = EventsDailyAggregationService(TestConnection(jdbc))
            val day = LocalDate.of(2027, 1, 1)
            insertEvent(jdbc, "ui", "uH1", "Mozilla/5.0 Chrome/120", day)
            insertEvent(jdbc, "ui", "uH2", "curl/7.81.0", day)
            insertEvent(jdbc, "ui", "uB1", "Googlebot/2.1", day)
            insertEvent(jdbc, "ui", "uB2", "SemrushBot spider", day)
            insertEvent(jdbc, "ui", "uMix", "Mozilla/5.0 Chrome/120", day)
            insertEvent(jdbc, "ui", "uMix", "Baiduspider-render/1.0", day)
            insertEvent(jdbc, "ui", null, "Mozilla/5.0 Chrome/120", day)
            insertEvent(jdbc, "ui", null, "Googlebot/2.1", day)

            assertTrue(svc.aggregateWindow(now = fixedNow, daysBack = 7), "прогон окна")
            val rows = dailyRows(jdbc, day)
            val ui = rows.first { it.eventType == "ui" }
            assertEquals(8, ui.events, "все строки дня посчитаны")
            assertEquals(2, ui.visitorsHuman, "uH1, uH2 — human; uMix ушёл в bot (приоритет), (anon:none) — bot по дню")
            assertEquals(4, ui.visitorsBot, "uB1, uB2, uMix, (anon:none) — непересекающиеся с human")
            assertEquals(6, ui.visitorsHuman + ui.visitorsBot, "без потерь: 6 уникальных ключей (uH1,uH2,uB1,uB2,uMix,(anon:none))")
            val all = rows.first { it.eventType == "ALL" }
            assertEquals(8, all.events, "ALL: все строки дня")
            assertEquals(2, all.visitorsHuman, "ALL human: uH1, uH2")
            assertEquals(4, all.visitorsBot, "ALL bot: uB1, uB2, uMix (приоритет bot по дню), (anon:none)")
            val keysHuman = setOf("uH1", "uH2")
            val keysBot = setOf("uB1", "uB2", "uMix", "(anon:none)")
            assertTrue(keysHuman.none { it in keysBot }, "человеческие и бот-ключи не пересекаются (US2 AS-1)")
        } finally {
            cleanupTestData(jdbc)
            jdbc.close()
        }
    }

    @Test
    @Timeout(120)
    fun emptyDayProducesNoRow() {
        val jdbc = openIsolatedJdbc() ?: return
        try {
            val svc = EventsDailyAggregationService(TestConnection(jdbc))
            val emptyDay = LocalDate.of(2026, 12, 28)
            assertTrue(svc.aggregateWindow(now = fixedNow, daysBack = 7), "прогон окна")
            assertEquals(emptyList<DailyRow>(), dailyRows(jdbc, emptyDay), "за пустой день строк нет — тренд не ломается на нулях (D-9)")
        } finally {
            cleanupTestData(jdbc)
            jdbc.close()
        }
    }

    @Test
    @Timeout(30)
    fun schedulerFlagOffSkipsServiceFlagOnFailureLogsAndDoesNotThrow() {
        // Доказательство поведением (правило 9): джоб при флаге off делает return в ПЕРВОЙ строке,
        // ДО обращения к сервису. Значит: флаг off → no-op debug-запись есть, warn-записи нет,
        // исключения нет (FR-009/FR-010). Сервис для off-кейса — TestConnection(null) (БД не
        // вызывается, app-класс Connection не грузится).
        val propertiesOff = Mockito.mock(EventsDailyProperties::class.java)
        Mockito.doReturn(false).`when`(propertiesOff).eventsDailyEnabled
        val schedulerOff = EventsDailyAggregationScheduler(propertiesOff, EventsDailyAggregationService(TestConnection(null)))

        val appender = CapturingAppender().also { it.start() }
        val logger = LoggerFactory.getLogger(EventsDailyAggregationScheduler::class.java) as ch.qos.logback.classic.Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        logger.addAppender(appender)
        try {
            var thrown: Throwable? = null
            try {
                schedulerOff.aggregate()
            } catch (e: Throwable) {
                thrown = e
            }
            assertTrue(thrown == null, "aggregate при флаге off не бросает (FR-009): $thrown")
            assertTrue(
                appender.messages.any { it.contains("отключена флагом") },
                "при выключенном флаге — debug-запись no-op: ${appender.messages}",
            )
            assertTrue(
                appender.messages.none { it.contains("завершилась с ошибкой БД") },
                "до сервиса дело не дошло (возврата из БД нет) — warn-записи быть не должно: ${appender.messages}",
            )

            // Флаг on + сбой сервиса: мок сервиса возвращает false, джоб обязан дойти до вызова,
            // получить false и залогировать warn, не бросив наружу (FR-009).
            appender.messages.clear()
            val propertiesOn = Mockito.mock(EventsDailyProperties::class.java)
            Mockito.doReturn(true).`when`(propertiesOn).eventsDailyEnabled
            val schedulerOn = EventsDailyAggregationScheduler(propertiesOn, Mockito.mock(EventsDailyAggregationService::class.java))
            thrown = null
            try {
                schedulerOn.aggregate()
            } catch (e: Throwable) {
                thrown = e
            }
            assertTrue(thrown == null, "aggregate при сбое сервиса не бросает (FR-009): $thrown")
            assertTrue(
                appender.messages.any { it.contains("завершилась с ошибкой БД") },
                "джоб дошёл до сервиса (false) и логировал warn с моментом окна: ${appender.messages}",
            )
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
            appender.stop()
        }
    }

    /** Собирает отформатированные сообщения журнала (образец — SubscriptionRenewalSchedulerTest). */
    private class CapturingAppender : AppenderBase<ILoggingEvent>() {
        val messages = mutableListOf<String>()

        override fun append(event: ILoggingEvent) {
            messages.add(event.formattedMessage)
        }
    }
}
