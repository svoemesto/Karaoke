package com.svoemesto.karaokeweb.services

import com.svoemesto.karaokeweb.WORKING_DATABASE
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.sql.SQLException
import java.time.Instant

/**
 * Ежедневная агрегация сырых событий `tbl_events` в сводную `tbl_events_daily` (KARAOKE-490, спека 825).
 *
 * Запускается ежедневно в 02:30 UTC (cron `"30 2 * * * *"`, 6 полей Spring) — ДО очистки старых
 * событий `tbl_events` в 03:00 UTC ([EventsRetentionScheduler], `0 0 3 * * *`), чтобы завершившийся
 * день был агрегирован, даже если сырьё уже удалено предыдущим тиком (FR-002/FR-008; наоборот тоже
 * не ломается: агрегат переживает retention, SC-005).
 *
 * **Что делает** (детали — в [EventsDailyAggregationService]):
 *  - при выключенном флаге `karaoke-web.events.daily-enabled` (`KARAOKE_WEB_EVENTS_DAILY_ENABLED`,
 *    default `true`) — no-op (FR-010);
 *  - иначе пересчитывает окно последних 7 завершившихся дней (`aggregateWindow(daysBack = 7)`,
 *    FR-004) одним идемпотентным upsert (`ON CONFLICT (day, event_type) DO UPDATE` — FR-003/FR-004/SC-002):
 *    поздно пришедшие события за уже агрегированный день попадают в сводку при следующем прогоне,
 *    двойного счёта нет (SC-006);
 *  - пустая строка за день без событий не создаётся (решение D-9 спеки 825).
 *
 * **Безопасность** (FR-009):
 *  - SQL-ошибки логируются SLF4J `log.warn(...)` с границами окна — и НЕ бросаются:
 *    исключение из `@Scheduled`-метода позволяет Spring снять задачу (тот же инвариант, что у
 *    `EventsRetentionScheduler`).
 *  - Агрегация читает только `tbl_events`; регистрации/премиум (`tbl_site_users`/`tbl_subscriptions`)
 *    не агрегируются (FR-007), retention-окно сырых событий не меняется (FR-008).
 *
 * @see EventsDailyAggregationService (границы окна по UTC-дате last_update, эвристика бота по UA,
 *      ALL-строка, ключ `(anon:none)`)
 * @see EventsRetentionScheduler (очистка 03:00 UTC — порядок 02:30 < 03:00)
 * @see deploy/karaoke-db/66_events_daily.sql (схема сводной таблицы, идемпотентный DDL)
 */
@Component
class EventsDailyAggregationScheduler(
    private val properties: KaraokeProperties,
    private val aggregationService: EventsDailyAggregationService =
        EventsDailyAggregationService(WORKING_DATABASE),
) {
    private val log = LoggerFactory.getLogger(EventsDailyAggregationScheduler::class.java)

    /**
     * Ежедневный тик. Cron `"30 2 * * * *"` = 02:30:00 UTC каждый день.
     *
     * Cron format: Spring 6-field (second minute hour day-of-month month day-of-week).
     */
    @Scheduled(cron = "30 2 * * * *")
    fun aggregate() {
        if (!properties.eventsDailyEnabled) {
            log.debug("Суточная агрегация tbl_events_daily отключена флагом KARAOKE_WEB_EVENTS_DAILY_ENABLED")
            return
        }
        val now = Instant.now()
        try {
            val ok = aggregationService.aggregateWindow(now = now)
            if (!ok) {
                log.warn("Агрегация tbl_events_daily за окно вокруг {} завершилась с ошибкой БД (см. лог сервиса)", now)
            }
        } catch (e: SQLException) {
            log.warn("Ошибка SQL при суточной агрегации tbl_events_daily (окно вокруг {}): {}", now, e.message, e)
        } catch (e: Exception) {
            log.warn("Неожиданная ошибка при суточной агрегации tbl_events_daily (окно вокруг {}): {}", now, e.message, e)
        }
    }
}
