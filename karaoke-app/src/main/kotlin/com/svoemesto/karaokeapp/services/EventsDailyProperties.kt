package com.svoemesto.karaokeapp.services

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Configuration

/**
 * Мастер-флаг суточной агрегации `tbl_events` → `tbl_events_daily` (KARAOKE-490, спека 825).
 *
 * Джоб [EventsDailyAggregationScheduler] живёт в модуле `karaoke-app` (admin-машина), а не в
 * `karaoke-web` (прод-тир): фоновая пакетная работа открытия из «processing»-контекста не должна
 * нести прод-поверхность и ездить прод-деплоями. Сырые `tbl_events` не синхронизируются
 * LOCAL↔SERVER ([SyncTarget] исключает их), поэтому агрегат читает рабочую БД своего процесса —
 * на admin-машине это LOCAL (`WORKING_DATABASE` = `Connection.local()`), поток событий которой
 * пишется веб-аналитикой этого же админ-стека.
 *
 * Значение биндится через Spring `@Value` (стандартная конвенция проекта); переменная окружения
 * `KARAOKE_APP_EVENTS_DAILY_ENABLED`, property `karaoke-app.events.daily-enabled`, default `true`.
 * При `false` джоб делает no-op (FR-010 спеки 825).
 *
 * @see EventsDailyAggregationScheduler
 * @see EventsDailyAggregationService
 */
@Configuration
class EventsDailyProperties {
    @Value("\${karaoke-app.events.daily-enabled:true}")
    @Suppress("ktlint:standard:backing-property-naming")
    private val eventsDailyEnabledInternal: Boolean = true

    /** Включена ли суточная агрегация `tbl_events` → `tbl_events_daily` ([EventsDailyAggregationScheduler]). */
    val eventsDailyEnabled: Boolean
        get() = eventsDailyEnabledInternal
}
