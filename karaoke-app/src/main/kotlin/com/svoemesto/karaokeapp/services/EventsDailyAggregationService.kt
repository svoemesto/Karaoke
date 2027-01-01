package com.svoemesto.karaokeapp.services

import com.svoemesto.karaokeapp.AppLog
import com.svoemesto.karaokeapp.KaraokeConnection
import com.svoemesto.karaokeapp.WORKING_DATABASE
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Суточная агрегация сырых событий `tbl_events` в сводную `tbl_events_daily` (KARAOKE-490, спека 825).
 *
 * Живёт в модуле `karaoke-app` (admin-машина): фоновая агрегация открытия из «processing»-контекста
 * не выносится на прод-тир `karaoke-web`. Сырые `tbl_events` не синхронизируются LOCAL↔SERVER
 * ([SyncTarget] исключает их), поэтому агрегат читает рабочую БД своего процесса — на admin-машине
 * LOCAL (`WORKING_DATABASE` = `Connection.local()`).
 *
 * Таблица-потребитель живёт навсегда и переживает 7-дневное окно сырых событий (FR-001/FR-008):
 * агрегат ДОПОЛНЯЕТ сырьё, retention `tbl_events` не меняется (см.
 * `EventsRetentionScheduler` в `karaoke-web` — DELETE в 03:00 UTC не трогает `tbl_events_daily`).
 *
 * **День** — UTC-дата `tbl_events.last_update` (решение D-1): и cron джоба (02:30 UTC), и cron
 * очистки (03:00 UTC), и `default now()` колонки живут в UTC. «Завершившийся день» при прогоне
 * в 02:30 UTC = вчерашний день по UTC-дате; окно по умолчанию — последние 7 завершившихся дней
 * D-7..D-1 (FR-004), чтобы поздно пришедшие события за уже агрегированный день попадали в сводку
 * при следующем прогоне (SC-006).
 *
 * **Эвристика бота** (FR-005, решение D-3; BotScore/VisitorType в коде НЕ реализованы — Pass 474
 * в knowledge/domains/stats/domain.md, поэтому UA-признак, а не модель): `user_agent`
 * регистронезависимо содержит `bot`/`spider`/`crawl`/`render` → бот; иначе (включая null/пустой
 * UA) → human. Ключ посетителя — `anon_id`, null/пустой → один общий ключ `'(anon:none)'` за день
 * (D-4, согласовано с ключом дедупликации `anon:none` SamplingFilter). Смешанный anon_id
 * (есть и bot- и human-строки в группе) попадает ровно в один счётчик за день: приоритет bot.
 *
 * **Идемпотентность** (FR-003, SC-002) — на уровне БД, не read-then-write (паттерн
 * ListeningHistory.upsert): один `INSERT ... SELECT ... UNION ALL (ALL-строка) ...
 * ON CONFLICT (day, event_type) DO UPDATE SET events/visitors_human/visitors_bot = EXCLUDED.*`.
 * Повторный прогон за тот же день обновляет строку, не плодит дублей и не удваивает счётчики.
 *
 * **ALL-строка** (D-2): `event_type='ALL'` — уникальные посетители за день целиком; `events` =
 * суммарное число строк событий дня. Разрез по типам — фактические значения `tbl_events.event_type`
 * (FR-006: ui/player/engagement/callRest/clickToLink + legacy play — что есть в данных, то в
 * сводке; ничего не исключаем). Регистрации/премиум НЕ агрегируются (FR-007): SQL не читает
 * tbl_site_users/tbl_subscriptions вовсе.
 *
 * Пустой день строки не создаёт (D-9): за день без событий в `tbl_events_daily` нет строки,
 * отсутствие строки = 0 для потребителя тренда.
 *
 * @see EventsDailyAggregationScheduler (cron 30 2 * * * *, флаг KARAOKE_APP_EVENTS_DAILY_ENABLED)
 * @see EventsDailyProperties (мастер-флаг в модуле karaoke-app)
 * @see deploy/karaoke-db/66_events_daily.sql (схема таблицы)
 */
class EventsDailyAggregationService(
    private val database: KaraokeConnection = WORKING_DATABASE,
) {
    private val log = LoggerFactory.getLogger(EventsDailyAggregationService::class.java)

    /** Признаки ботоподобного user agent (регистронезависимо), FR-005. */
    private val botPatterns = listOf("bot", "spider", "crawl", "render")

    /**
     * UTC-дата события из `tbl_events.last_update` (решение D-1).
     *
     * `last_update` — `timestamp without time zone`, пишется `default now()` (UTC в Postgres).
     */
    fun dayOfUtcTimestamp(timestamp: Timestamp): LocalDate =
        timestamp.toInstant().atZone(ZoneOffset.UTC).toLocalDate()

    /**
     * Завершившиеся дни окна: `daysBack` последних полных дней перед `now` (по умолчанию 7,
     * FR-004). «Сегодня» (день, в котором живёт `now`) НЕ входит: в 02:30 UTC он ещё не завершён.
     *
     * @return список дней от самого старого к самому новому (D-7..D-1).
     */
    fun windowDays(now: Instant, daysBack: Int = DEFAULT_WINDOW_DAYS): List<LocalDate> {
        val today = now.atZone(ZoneOffset.UTC).toLocalDate()
        val count = daysBack.coerceAtLeast(1)
        return (1..count).map { today.minusDays(it.toLong()) }.reversed()
    }

    /** Ботоподобен ли user agent (FR-005, D-3). null/пустой UA → human. */
    fun isBotUserAgent(userAgent: String?): Boolean =
        userAgent.isNullOrBlank().not() && botPatterns.any { userAgent.contains(it, ignoreCase = true) }

    /**
     * Ключ посетителя для дедупликации за день (D-4): null/пустой anon_id → общий `(anon:none)`.
     */
    fun visitorKey(anonId: String?): String =
        if (anonId.isNullOrBlank()) ANON_NONE_KEY else anonId

    companion object {
        const val CATEGORY = "com.svoemesto.karaokeapp.services.EventsDailyAggregationService"
        const val TABLE_NAME = "tbl_events_daily"
        const val SOURCE_TABLE_NAME = "tbl_events"
        const val ALL_EVENT_TYPE = "ALL"
        const val ANON_NONE_KEY = "(anon:none)"
        const val DEFAULT_WINDOW_DAYS = 7

        /**
         * Один upsert-SQL на всё окно: разрез по типам + ALL-строка, ON CONFLICT DO UPDATE.
         *
         * Параметризованы границы окна (имена колонок — литералы `[a-z_]+`, паттерн BR-010 из
         * EventsBuffer; значения биндятся JDBC). Соединение НЕ закрывается (аудит #336, BR-006:
         * thread-local кеш потока), statement закрывается через `.use {}`.
         *
         * @return `true` если upsert выполнен (пустой день → 0 строк вставлено, это НЕ ошибка),
         * `false` при SQL-ошибке (логируется, не бросается — FR-009).
         */
        internal fun upsertSql(windowStartInclusive: Timestamp, windowEndExclusive: Timestamp): String {
            val startPlaceholder = "?"
            val endPlaceholder = "?"
            return """
                WITH source AS (
                    SELECT (last_update AT TIME ZONE 'UTC')::date AS day,
                           event_type,
                           COALESCE(NULLIF(anon_id, ''), '$ANON_NONE_KEY') AS key,
                           COALESCE((user_agent ILIKE '%bot%' OR user_agent ILIKE '%spider%' OR
                                     user_agent ILIKE '%crawl%' OR user_agent ILIKE '%render%'), false) AS is_bot
                    FROM $SOURCE_TABLE_NAME
                    WHERE last_update >= $startPlaceholder AND last_update < $endPlaceholder
                ),
                keys AS (
                    SELECT day, event_type, key,
                           COUNT(*) AS events_ct,
                           MAX(CASE WHEN is_bot THEN 1 ELSE 0 END) AS bot_flag
                    FROM source
                    GROUP BY day, event_type, key
                ),
                by_type AS (
                    SELECT day, event_type, SUM(events_ct) AS events,
                           COUNT(DISTINCT CASE WHEN bot_flag = 0 THEN key END) AS visitors_human,
                           COUNT(DISTINCT CASE WHEN bot_flag = 1 THEN key END) AS visitors_bot
                    FROM keys
                    GROUP BY day, event_type
                ),
                by_day AS (
                    SELECT day, SUM(events_ct) AS events,
                           COUNT(DISTINCT CASE WHEN bot_flag = 0 THEN key END) AS visitors_human,
                           COUNT(DISTINCT CASE WHEN bot_flag = 1 THEN key END) AS visitors_bot
                    FROM (SELECT day, key, SUM(events_ct) AS events_ct, MAX(bot_flag) AS bot_flag
                          FROM keys GROUP BY day, key) k
                    GROUP BY day
                )
                INSERT INTO $TABLE_NAME (day, event_type, events, visitors_human, visitors_bot)
                    SELECT day, event_type, events, visitors_human, visitors_bot FROM by_type
                    UNION ALL
                    SELECT day, '$ALL_EVENT_TYPE', events, visitors_human, visitors_bot FROM by_day
                    ON CONFLICT (day, event_type) DO UPDATE SET
                        events = EXCLUDED.events,
                        visitors_human = EXCLUDED.visitors_human,
                        visitors_bot = EXCLUDED.visitors_bot
                """.trimIndent()
        }
    }

    /**
     * Агрегирует окно последних завершившихся дней (FR-002/FR-004) в `tbl_events_daily`.
     *
     * Границы окна: `last_update >= (сегодня - daysBack дней) 00:00 UTC` и `< сегодня 00:00 UTC`
     * (день прогона не входит). Повторный прогон идемпотентен (FR-003, SC-002).
     *
     * @param now момент прогона (для тестов — фиксированный; по умолчанию сейчас).
     * @param daysBack размер окна завершившихся дней (FR-004, default 7).
     * @return `true` если прогон выполнен без SQL-ошибки; сбой логируется и не бросается (FR-009).
     */
    fun aggregateWindow(
        now: Instant = Instant.now(),
        daysBack: Int = DEFAULT_WINDOW_DAYS,
    ): Boolean {
        val windowStart =
            Timestamp.from(
                now
                    .atZone(ZoneOffset.UTC)
                    .toLocalDate()
                    .minusDays(daysBack.toLong())
                    .atStartOfDay(ZoneOffset.UTC)
                    .toInstant(),
            )
        val windowEnd =
            Timestamp.from(
                now
                    .atZone(ZoneOffset.UTC)
                    .toLocalDate()
                    .atStartOfDay(ZoneOffset.UTC)
                    .toInstant(),
            )
        val connection = database.getConnection()
        if (connection == null) {
            log.warn("Невозможно установить соединение с БД для агрегации tbl_events_daily (окно {}..{})", windowStart, windowEnd)
            return false
        }
        val sql = upsertSql(windowStart, windowEnd)
        try {
            connection.prepareStatement(sql).use { ps ->
                ps.setTimestamp(1, windowStart)
                ps.setTimestamp(2, windowEnd)
                val updated = ps.executeUpdate()
                log.info(
                    "tbl_events_daily: агрегировано окно {}..{} ({} строк upsert, daysBack={})",
                    windowStart, windowEnd, updated, daysBack,
                )
            }
            return true
        } catch (e: SQLException) {
            AppLog.warn(
                category = CATEGORY,
                code = "EVENTS-DAILY-001",
                event = "events.daily.aggregation.sql_failed",
                fields = mapOf("windowStart" to windowStart, "windowEnd" to windowEnd, "daysBack" to daysBack),
                error = e,
            )
            return false
        } catch (e: Exception) {
            AppLog.warn(
                category = CATEGORY,
                code = "EVENTS-DAILY-002",
                event = "events.daily.aggregation.unexpected_failed",
                fields = mapOf("windowStart" to windowStart, "windowEnd" to windowEnd, "daysBack" to daysBack),
                error = e,
            )
            return false
        }
    }
}
