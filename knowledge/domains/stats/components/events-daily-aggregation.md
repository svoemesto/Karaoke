# Component: events-daily-aggregation

> **Домен**: [stats](../domain.md)
> **Компонента**: `tbl_events_daily` + `EventsDailyAggregationService` / `EventsDailyAggregationScheduler`
> (karaoke-app) — суточная агрегация сырых событий трафика в сводную таблицу «день × тип события».
>
> **Размещение (решение владельца 2027-01-01, «Переноси»)**: джоб живёт в `karaoke-app` (admin-машина),
> а не в `karaoke-web` (прод-тир). Фоновая агрегация открытия из «processing»-контекста не несёт
> прод-поверхность и не ездит прод-деплоями; все остальные скедулеры проекта — в `karaoke-app`.
> Сырые `tbl_events` не синхронизируются LOCAL↔SERVER (`SyncTarget` исключает их), поэтому агрегат
> читает рабочую БД своего процесса — на admin-машине LOCAL (`WORKING_DATABASE` = `Connection.local()`).

## Ответственность | Responsibility

Суточная сводка `tbl_events_daily` (day date, event_type varchar, events int, visitors_human int,
visitors_bot int, PK(day, event_type)) — живёт навсегда и переживает 7-дневное окно сырых
`tbl_events` (FR-001/FR-008, SC-003: ~6 строк/день, <1 МБ/год). Джоб `EventsDailyAggregationScheduler`
в 02:30 UTC (ДО очистки 03:00 UTC, FR-002; `EventsRetentionScheduler` не трогает сводку — SC-005)
пересчитывает окно последних 7 завершившихся дней через один параметризованный upsert
`ON CONFLICT (day, event_type) DO UPDATE` — идемпотентно на уровне БД (FR-003/FR-004, SC-002/SC-006),
без read-then-write (паттерн `ListeningHistory.upsert`). Потребитель сводки — вкладка «тренды»
админ-StatsView: ОТДЕЛЬНАЯ UI-работа вне спеки 825 (здесь — только таблица+джоб+флаг+тесты+knowledge).

## Интерфейсы и Контракты | Interfaces and Contracts

- **`EventsDailyAggregationService.aggregateWindow(now: Instant = Instant.now(), daysBack: Int = 7): Boolean`**
  — вход: момент прогона (для тестов фиксируется) и размер окна завершившихся дней (FR-004, default 7);
  выход: `true` — прогон без SQL-ошибки, `false` — сбой логирован, не брошен (FR-009; шов БД —
  параметр `database: KaraokeConnection = WORKING_DATABASE`, как в `EventsBuffer.executeBatch`,
  соединение не закрывается — аудит #336/BR-006, statements через `.use {}`).
- **`upsertSql(windowStartInclusive: Timestamp, windowEndExclusive: Timestamp): String`** (internal) —
  один SQL на всё окно: `WITH source (day = (last_update AT TIME ZONE 'UTC')::date, event_type, key =
  COALESCE(NULLIF(anon_id,''), '(anon:none)'), is_bot = COALESCE(user_agent ILIKE 4 признака, false))`,
  `keys (day, event_type, key, events_ct, bot_flag = MAX(is_bot::int))`, разрез `by_type` +
  ALL-строка `UNION ALL`, `INSERT ... ON CONFLICT (day, event_type) DO UPDATE SET
  events/visitors_human/visitors_bot = EXCLUDED.*`. Значения биндятся параметрами JDBC (BR-010).
- **`windowDays(now, daysBack)`** — завершившиеся дни от D-daysBack к D-1 (сегодня не входит;
  день = UTC-дата `last_update`, решение D-1: cron джоба 02:30 UTC и cron очистки 03:00 UTC живут в UTC).
- **`isBotUserAgent(userAgent): Boolean`**, **`visitorKey(anonId): String`**, **`dayOfUtcTimestamp(ts): LocalDate`**
  — чистые функции, тестируются unit (FR-005/D-3, D-4).
- **`EventsDailyAggregationScheduler.aggregate()`** — `@Scheduled(cron = "30 2 * * * *")` (6 полей,
  02:30 UTC); при `!properties.eventsDailyEnabled` — no-op с debug-логом (FR-010); тик в try/catch
  (SQLException + Exception), SLF4J warn, исключение НЕ бросается (FR-009 — иначе Spring снимает задачу,
  тот же инвариант, что у `EventsRetentionScheduler`). Флаг читается из `EventsDailyProperties`
  (karaoke-app), а не из web-`KaraokeProperties`.
- **DDL**: `deploy/karaoke-db/66_events_daily.sql` — `CREATE TABLE IF NOT EXISTS public.tbl_events_daily`
  + PK(day, event_type) + индекс `tbl_events_daily_day_index` (OWNER postgres, стиль 03_events.sql/07_public_settings.sql).

## Логика и Алгоритмы | Logic and Algorithms

- **Окно (D-1)**: границы `last_update >= (сегодня − daysBack) 00:00 UTC` и `< сегодня 00:00 UTC`;
  при прогоне 02:30 UTC «вчера» по UTC-дате полностью завершён; cron-очистка 03:00 UTC не мешает (FR-002,
  Edge Case 3: агрегат не зависит от того, что сырьё уже удалено).
- **Эвристика бота (FR-005, D-3)**: `user_agent` регистронезависимо содержит `bot|spider|crawl|render`
  → бот; иначе (включая null/пустой UA) → human. BotScore/VisitorType/`BotDetectionService` в коде НЕ
  реализованы (Pass 474 в [stats domain](../domain.md)) — поэтому UA-признак, а не модель; оговорка
  спеки 825, не недостаток. Совпадает строкой SQL (`ILIKE 4 признака`, COALESCE false для null UA)
  и Kotlin-функцией — одна реализация в двух местах по необходимости (SQL считает на БД, Kotlin — unit).
- **Ключ посетителя (D-4)**: null/пустой `anon_id` → один общий ключ `'(anon:none)'` за день (Edge Case 2,
  согласовано с ключом дедупликации `anon:none` SamplingFilter); реальный anon_id — как есть.
- **Правило отнесения (D-3, US2 AS-1/AS-2, Edge Case 4)**: в группе (day[, event_type], key)
  `bot_flag = MAX(is_bot::int)`; ключ попадает ровно в один счётчик за день — в `visitors_bot` при
  bot_flag = 1, иначе в `visitors_human` (`COUNT(DISTINCT CASE WHEN bot_flag = 0/1 THEN key END)` —
  CASE даёт NULL в противоположной ветке, DISTINCT NULL не считается: без потерь и без пересечения).
  Смешанный anon_id (human-UA в одном типе, bot-UA в другом): в разрезе типа приоритет считается
  внутри типа (детерминировано), в ALL — MAX по дню целиком. Один ключ — один счётчик за строку (day, type).
- **ALL-строка (D-2, FR-006)**: `event_type='ALL'` — уникальные посетители за день целиком
  (`visitors_human`/`visitors_bot` по правилу D-3 по всем строкам дня); `events` — суммарное число строк
  событий дня. Регистрации/премиум НЕ агрегируются (FR-007): SQL не читает `tbl_site_users`/`tbl_subscriptions`
  вообще. Разрез по типам — фактические значения `tbl_events.event_type` (ui/player/engagement/callRest/
  clickToLink + legacy play и любые другие — что есть в данных, то в сводке; ничего не исключаем).
- **Пустой день (D-9, Edge Case 1)**: строка за день без событий НЕ создаётся; отсутствие строки = 0
  для потребителя тренда (тренд не ломается на нулях).
- **Идемпотентность (D-5, SC-002/SC-006)**: upsert на БД — повторный прогон и ручной backfill-цикл
  обновляют строку, не плодят дублей (COUNT по (day, event_type) = 1), значения не растут. Поздно
  пришедшее событие за агрегированный день попадает в сводку при следующем пересчёте окна (окно D-7..D-1
  всегда включает его день).
- **Флаг (FR-010, D-6)**: `karaoke-app.events.daily-enabled` / `KARAOKE_APP_EVENTS_DAILY_ENABLED`
  (bool, default `true`) в `EventsDailyProperties` (`eventsDailyEnabled`, `@Configuration`-бин
  karaoke-app; спека: «по умолчанию — согласованное значение из Assumptions» — Assumptions значение
  не называет, зафиксировано `true`: фича задумана как постоянная замена аналитической слепоты,
  отключение — операторский оверрайд, не дефолт).
- **Сбой БД (FR-009, Edge Case 4)**: ловится в сервисе (false + warn с границами окна) и дублируется
  в джобе (warn с моментом окна) — исключение наружу не выходит, Spring задачу не снимает.

## Зависимости | Dependencies

- → `EventsDailyProperties.eventsDailyEnabled` (флаг, karaoke-app config) и `Connection`/`WORKING_DATABASE`
  (JDBC без ORM, R-07; паттерн биндинга BR-010 из `EventsBuffer`).
- → `tbl_events` — источник (append-only, FR-008; retention 03:00 UTC остаётся 7 дней — НЕ меняется,
  вне скоупа; `tbl_events_daily` в `SyncRegistry` НЕ добавляется — решение о синке за владельцем).
- → `EventsRetentionScheduler` — порядок 02:30 < 03:00 (см. [schedulers](../../processing/components/schedulers.md)).
- → будущий потребитель: [store-stats](../../../system/frontend/store-stats.md) (вкладка «тренды» StatsView — отдельная UI-работа).

## Связанные ADR | Related ADRs

Обязательна только при реальной ссылке на ADR — у компонента прямых ссылок на `knowledge/adr/` нет
(решения D-1…D-10 зафиксированы в спеке `specs/825-events-daily-aggregation/spec.md` и этом файле).