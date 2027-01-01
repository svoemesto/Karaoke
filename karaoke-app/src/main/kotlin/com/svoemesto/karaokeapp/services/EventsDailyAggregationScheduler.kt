package com.svoemesto.karaokeapp.services

import com.svoemesto.karaokeapp.AppLog
import com.svoemesto.karaokeapp.WORKING_DATABASE
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.sql.SQLException
import java.time.Instant

private const val CATEGORY = "com.svoemesto.karaokeapp.services.EventsDailyAggregationScheduler"

/**
 * Ежедневная агрегация сырых событий `tbl_events` в сводную `tbl_events_daily` (KARAOKE-490, спека 825).
 *
 * Живёт в модуле `karaoke-app` (admin-машина), а не в `karaoke-web` (прод-тир): фоновая агрегация
 * открытия из «processing»-контекста не несёт прод-поверхность и не ездит прод-деплоями.
 *
 * Запускается ежедневно в 02:30 UTC (cron `"30 2 * * * *"`, 6 полей Spring) — ДО очистки старых
 * событий `tbl_events` в 03:00 UTC ([EventsRetentionScheduler] в `karaoke-web`, `0 0 3 * * *`),
 * чтобы завершившийся день был агрегирован, даже если сырьё уже удалено предыдущим тиком
 * (FR-002/FR-008; наоборот тоже не ломается: агрегат переживает retention, SC-005).
 *
 * **Что делает** (детали — в [EventsDailyAggregationService]):
 *  - при выключенном флаге `karaoke-app.events.daily-enabled` (`KARAOKE_APP_EVENTS_DAILY_ENABLED`,
 *    default `true`) — no-op (FR-010);
 *  - иначе пересчитывает окно последних 7 завершившихся дней (`aggregateWindow(daysBack = 7)`,
 *    FR-004) одним идемпотентным upsert (`ON CONFLICT (day, event_type) DO UPDATE` — FR-003/FR-004/SC-002):
 *    поздно пришедшие события за уже агрегированный день попадают в сводку при следующем прогоне,
 *    двойного счёта нет (SC-006);
 *  - пустая строка за день без событий не создаётся (решение D-9 спеки 825).
 *
 * **Безопасность** (FR-009):
 *  - SQL-ошибки логируются через `AppLog` (одна строка `event=/code=/cause=`, стек только при
 *    `LOG_STACKTRACES=true`; коды `EVENTS-DAILY-001/002` в реестре log-correlation §1a) — и НЕ
 *    бросаются: исключение из `@Scheduled`-метода позволяет Spring снять задачу (тот же инвариант,
 *    что у `EventsRetentionScheduler`).
 *  - Агрегация читает только `tbl_events`; регистрации/премиум (`tbl_site_users`/`tbl_subscriptions`)
 *    не агрегируются (FR-007), retention-окно сырых событий не меняется (FR-008).
 *
 * @see EventsDailyAggregationService (границы окна по UTC-дате last_update, эвристика бота по UA,
 *      ALL-строка, ключ `(anon:none)`)
 * @see EventsDailyProperties (мастер-флаг в модуле karaoke-app)
 * @see EventsRetentionScheduler (очистка 03:00 UTC в karaoke-web — порядок 02:30 < 03:00)
 * @see deploy/karaoke-db/66_events_daily.sql (схема сводной таблицы, идемпотентный DDL)
 */
@Component
class EventsDailyAggregationScheduler(
    private val properties: EventsDailyProperties,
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
            log.debug("Суточная агрегация tbl_events_daily отключена флагом KARAOKE_APP_EVENTS_DAILY_ENABLED")
            return
        }
        val now = Instant.now()
        try {
            val ok = aggregationService.aggregateWindow(now = now)
            if (!ok) {
                log.warn("Агрегация tbl_events_daily за окно вокруг {} завершилась с ошибкой БД (см. лог сервиса)", now)
            }
        } catch (e: SQLException) {
            AppLog.warn(
                category = CATEGORY,
                code = "EVENTS-DAILY-001",
                event = "events.daily.aggregation.sql_failed",
                fields = mapOf("at" to now),
                error = e,
            )
        } catch (e: Exception) {
            AppLog.warn(
                category = CATEGORY,
                code = "EVENTS-DAILY-002",
                event = "events.daily.aggregation.unexpected_failed",
                fields = mapOf("at" to now),
                error = e,
            )
        }
    }
}
