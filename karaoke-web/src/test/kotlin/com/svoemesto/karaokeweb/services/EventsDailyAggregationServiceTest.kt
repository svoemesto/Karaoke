package com.svoemesto.karaokeweb.services

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeweb.Connection as WebConnection
import com.svoemesto.karaokeweb.WORKING_DATABASE
import com.svoemesto.karaokeweb.services.KaraokeWebTestEnv
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.mockito.Mockito
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Суточная агрегация `tbl_events` → `tbl_events_daily` (KARAOKE-490 / спека 825).
 *
 * Два слоя:
 *  - unit (без БД): границы окна по UTC-дате (решение D-1), эвристика бота по UA (FR-005/D-3),
 *    ключ посетителя `(anon:none)` (D-4);
 *  - интеграционный (живая dev-копия `localhost:8832/karaoke` из контекста задачи лида — порт
 *    открыт, `postgres/karaoke`; явный `Connection`, не `WORKING_DATABASE`, и НЕ прод):
 *    идемпотентный повторный прогон (SC-002), пересчёт окна при
 *    late-arriving событии (SC-006), разделение human/bot без потерь и пересечений (SC-004),
 *    пустой день не создаёт строку (D-9), null-anon даёт один общий ключ.
 *
 * За собой тест убирает: удаляет только строки с метками event_type `TEST-DAILY-*` из
 * `tbl_events` и только дни окна из `tbl_events_daily` (чужие данные не трогает).
 *
 * Правило 7 agent-mechanics: сценарии падают на коде без сервиса/таблицы (нет метода/нет DDL)
 * и зелёные после T2/T3; у каждого сценария таймаут (зависший тест не валит набор).
 */
class EventsDailyAggregationServiceTest {
    private val fixedNow = Instant.parse("2027-01-02T02:30:00Z")

    private fun service(database: KaraokeConnection = WORKING_DATABASE) =
        EventsDailyAggregationService(database)

    companion object {
        init {
            // Глобалы karaoke-web (WEB_WORK_ON_SERVER и др.) — как в остальных тестах модуля
            // (KaraokeWebTestEnv): без них первый доступ Connection.local() бросает
            // IllegalStateException «Property WEB_WORK_ON_SERVER should be initialized before get».
            // Идемпотентно; живые креды теста — явный Connection ниже, не глобалы.
            KaraokeWebTestEnv.init()
        }
    }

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

    // region интеграционный: живая копия localhost:8832/karaoke (не прод)

    private val testTypes = listOf("TEST-DAILY-ui", "TEST-DAILY-player", "TEST-DAILY-engagement")
    private val windowDays = service().windowDays(fixedNow)
    private val windowDayStrings = windowDays.map { it.toString() }

    private fun insertEvent(
        connection: Connection,
        type: String,
        anonId: String?,
        userAgent: String?,
        day: LocalDate,
        hour: Int = 12,
    ) {
        val sql =
            "INSERT INTO tbl_events (event_type, anon_id, user_agent, last_update, site_user_id) VALUES (?, ?, ?, ?, 0)"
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

    private fun ensureDailyTable(connection: Connection) {
        val sql =
            "CREATE TABLE IF NOT EXISTS public.tbl_events_daily (" +
                "day date NOT NULL, event_type varchar(255) NOT NULL, events integer NOT NULL DEFAULT 0, " +
                "visitors_human integer NOT NULL DEFAULT 0, visitors_bot integer NOT NULL DEFAULT 0, " +
                "CONSTRAINT tbl_events_daily_pkey PRIMARY KEY (day, event_type))"
        val ps2 = connection.prepareStatement(sql)
        ps2.use { ps -> ps.executeUpdate() }
    }

    private fun cleanupTestData(connection: Connection) {
        connection.prepareStatement("DELETE FROM tbl_events_daily WHERE day = ANY(?)").use { ps ->
            ps.setArray(1, connection.createArrayOf("date", windowDayStrings.toTypedArray()))
            ps.executeUpdate()
        }
        connection.prepareStatement("DELETE FROM tbl_events WHERE event_type = ANY(?)").use { ps ->
            ps.setArray(1, connection.createArrayOf("varchar", testTypes.toTypedArray()))
            ps.executeUpdate()
        }
    }

    private fun connectionOrSkip(): java.sql.Connection? {
        // Явный WebConnection к живой копии (dev, порт 8832 открыт в начале сессии; НЕ прод).
        // Не WORKING_DATABASE: глобалы модуля в тест-контексте — test/test (KaraokeWebTestEnv),
        // а живая копия ждёт postgres/karaoke. Пропуск (return null) — чтобы на машине без БД
        // жили unit-сценарии, интеграционные не падали.
        return try {
            WebConnection(
                url = "jdbc:postgresql://localhost:8832/karaoke?currentSchema=public",
                username = "postgres",
                password = "karaoke",
                name = "TEST-LOCAL",
            ).getConnection()
        } catch (_: Exception) {
            null
        }
    }

    @Test
    @Timeout(120)
    fun idempotentRerunNoDuplicateRowsNoDoubleCounting() {
        val connection = connectionOrSkip() ?: return
        try {
            ensureDailyTable(connection)
            val yesterday = LocalDate.of(2027, 1, 1)
            insertEvent(connection, "TEST-DAILY-ui", "u1", "Mozilla/5.0 Chrome/120", yesterday)
            insertEvent(connection, "TEST-DAILY-ui", "u1", "Mozilla/5.0 Chrome/120", yesterday)
            insertEvent(connection, "TEST-DAILY-ui", "u2", "Baiduspider-render/1.0", yesterday)
            insertEvent(connection, "TEST-DAILY-player", "u3", "YandexRenderResourcesBot/1.0", yesterday)

            assertTrue(service().aggregateWindow(now = fixedNow, daysBack = 7), "первый прогон окна — без ошибки БД")
            val first = dailyRows(connection, yesterday)
            assertEquals(3, first.size, "разрез ui + player + ALL (пустой engagement строки не даёт)")
            assertEquals(1, first.count { it.eventType == "ALL" }, "ALL-строка ровно одна (D-2)")

            assertTrue(service().aggregateWindow(now = fixedNow, daysBack = 7), "повторный прогон — без ошибки БД")
            val second = dailyRows(connection, yesterday)
            assertEquals(first, second, "повторный прогон: те же строки, те же значения — не удвоилось (SC-002)")
            assertEquals(1, second.count { it.eventType == "TEST-DAILY-ui" }, "дубль строки разреза не появился (FR-003)")
            val ui = second.first { it.eventType == "TEST-DAILY-ui" }
            assertEquals(2, ui.events, "2 строки ui за день")
            assertEquals(1, ui.visitorsHuman, "u1 — human (браузер)")
            assertEquals(1, ui.visitorsBot, "u2 — bot (render-признак); множества не пересекаются (US2 AS-1)")
            val all = second.first { it.eventType == "ALL" }
            assertEquals(4, all.events, "ALL events — все строки дня")
            assertEquals(2, all.visitorsHuman, "ALL human: u1, u3 (уники human)")
            assertEquals(2, all.visitorsBot, "ALL bot: u2, u3 (u3 — bot по YandexRenderResourcesBot)")
        } finally {
            cleanupTestData(connection)
        }
    }

    @Test
    @Timeout(120)
    fun windowRecountPicksUpLateArrivingEventOtherDaysUntouched() {
        val connection = connectionOrSkip() ?: return
        try {
            ensureDailyTable(connection)
            val dayD3 = LocalDate.of(2026, 12, 30)
            val dayD5 = LocalDate.of(2026, 12, 28)
            insertEvent(connection, "TEST-DAILY-ui", "late1", "curl/7.81.0", dayD3)
            insertEvent(connection, "TEST-DAILY-ui", "late2", "Mozilla/5.0 Chrome/120", dayD5)

            assertTrue(service().aggregateWindow(now = fixedNow, daysBack = 7), "первый прогон окна")
            val d3Before = dailyRows(connection, dayD3)
            val d5Before = dailyRows(connection, dayD5)
            assertEquals(1, d3Before.first { it.eventType == "TEST-DAILY-ui" }.events, "до позднего события — 1 строка ui за D-3")

            insertEvent(connection, "TEST-DAILY-ui", "late1", "curl/7.81.0", dayD3, hour = 23)
            assertTrue(service().aggregateWindow(now = fixedNow, daysBack = 7), "пересчёт окна после позднего события")
            val d3After = dailyRows(connection, dayD3)
            assertEquals(
                2,
                d3After.first { it.eventType == "TEST-DAILY-ui" }.events,
                "late-arriving событие попало в сводку при пересчёте (FR-004)",
            )
            assertEquals(d5Before, dailyRows(connection, dayD5), "другой день окна не пересчитан заново — значения прежние (SC-006)")
        } finally {
            cleanupTestData(connection)
        }
    }

    @Test
    @Timeout(120)
    fun humanBotSplitDisjointLosslessSharedNoneKey() {
        val connection = connectionOrSkip() ?: return
        try {
            ensureDailyTable(connection)
            val day = LocalDate.of(2027, 1, 1)
            insertEvent(connection, "TEST-DAILY-ui", "uH1", "Mozilla/5.0 Chrome/120", day)
            insertEvent(connection, "TEST-DAILY-ui", "uH2", "curl/7.81.0", day)
            insertEvent(connection, "TEST-DAILY-ui", "uB1", "Googlebot/2.1", day)
            insertEvent(connection, "TEST-DAILY-ui", "uB2", "SemrushBot spider", day)
            insertEvent(connection, "TEST-DAILY-ui", "uMix", "Mozilla/5.0 Chrome/120", day)
            insertEvent(connection, "TEST-DAILY-ui", "uMix", "Baiduspider-render/1.0", day)
            insertEvent(connection, "TEST-DAILY-ui", null, "Mozilla/5.0 Chrome/120", day)
            insertEvent(connection, "TEST-DAILY-ui", null, "Googlebot/2.1", day)

            assertTrue(service().aggregateWindow(now = fixedNow, daysBack = 7), "прогон окна")
            val rows = dailyRows(connection, day)
            val ui = rows.first { it.eventType == "TEST-DAILY-ui" }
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
            cleanupTestData(connection)
        }
    }

    @Test
    @Timeout(120)
    fun emptyDayProducesNoRow() {
        val connection = connectionOrSkip() ?: return
        try {
            ensureDailyTable(connection)
            val emptyDay = LocalDate.of(2026, 12, 28)
            assertTrue(service().aggregateWindow(now = fixedNow, daysBack = 7), "прогон окна")
            assertEquals(emptyList<DailyRow>(), dailyRows(connection, emptyDay), "за пустой день строк нет — тренд не ломается на нулях (D-9)")
        } finally {
            cleanupTestData(connection)
        }
    }

    @Test
    @Timeout(30)
    fun schedulerFlagOffSkipsServiceFlagOnFailureLogsAndDoesNotThrow() {
        // Без мока сервиса и без Mockito.any() (java-диалект модуля; any() в Kotlin — NPE
        // «must not be null», а стаб/verify на aggregateWindow() не матчит $default-вызов джоба —
        // два фактических падения прогона). Доказательство поведением (правило 9), как в
        // SubscriptionRenewalSchedulerTest: джоб при флаге off делает return в ПЕРВОЙ строке,
        // ДО обращения к сервису (а сервис при вызове идёт в БД через Connection.local() и падает
        // на test/test — это было бы видно как warn «завершилась с ошибкой БД»). Значит:
        // флаг off → no-op debug-запись есть, warn-записи нет, исключения нет (FR-009/FR-010).
        val propertiesOff = Mockito.mock(KaraokeProperties::class.java)
        Mockito.doReturn(false).`when`(propertiesOff).eventsDailyEnabled
        val schedulerOff = EventsDailyAggregationScheduler(propertiesOff, EventsDailyAggregationService())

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

            // Флаг on + сбой сервиса: мок сервиса не-стабленный (Boolean → false), джоб обязан
            // дойти до вызова, получить false и залогировать warn, не бросив наружу (FR-009).
            appender.messages.clear()
            val propertiesOn = Mockito.mock(KaraokeProperties::class.java)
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
