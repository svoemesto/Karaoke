# Implementation Plan: Суточная агрегация событий трафика в tbl_events_daily

**Branch**: `825-events-daily-aggregation` | **Date**: 2027-01-01 | **Spec**: [spec.md](./spec.md)
**Tracker**: KARAOKE-490 (Plane), status In progress, assignee ai-agent — claim уже сделан лидом, повторно не claim.
**Input**: Feature specification from `specs/825-events-daily-aggregation/spec.md` (утверждена владельцем «Делаем», 2027-01-01).

## Summary

Новая сводная таблица `tbl_events_daily` (day date, event_type varchar, events int,
visitors_human int, visitors_bot int, PK(day, event_type)) переживает 7-дневное окно сырых
`tbl_events` (FR-001). Ежедневный джоб в `karaoke-web` в 02:30 UTC (ДО очистки 03:00 UTC,
FR-002/FR-008) агрегирует завершившийся день и пересчитывает окно последних 7 завершившихся
дней через `INSERT ... ON CONFLICT (day, event_type) DO UPDATE` (FR-003/FR-004) — идемпотентно
на уровне БД, не read-then-write (паттерн ListeningHistory.upsert). Эвристика бота по
user_agent (`%bot%`/`%spider%`/`%crawl%`/`%render%`, регистронезависимо) раскладывает
уникальные `anon_id` на два непересекающихся счётчика (FR-005); null/пустой anon_id — один
общий «без-ID» посетитель за день (Edge Case, ключ дедупликации `anon:none` из SamplingFilter).
Строка `event_type='ALL'` — уникальные посетители за день целиком плюс суммарное число строк
событий дня (в `events`). Типы в разрезе — фактические значения `tbl_events.event_type`
(`ui`, `player`, `engagement`, `callRest`, `clickToLink`, legacy `play` — что есть в данных,
то и агрегируется; FR-006). Регистрации/премиум НЕ агрегируются — воронка прямым запросом к
`tbl_site_users`/`tbl_subscriptions` (FR-007, вне скоупа агрегата). Включение — флаг
`KARAOKE_WEB_EVENTS_DAILY_ENABLED` (`karaoke-web.events.daily-enabled`, bool, default `true`)
в web-`KaraokeProperties` по образцу `eventsRetentionDays` (FR-010). Сбой джоба логируется
SLF4J, исключение не бросается (иначе Spring снимет задачу — тот же инвариант, что у
`EventsRetentionScheduler`, FR-009). Потребитель сводки (вкладка «тренды» админ-StatsView) —
отдельная UI-работа, вне скоупа; в knowledge только фиксируем будущего потребителя.

Knowledge-first pre-flight выполнен по MUST #0 (AGENTS.md Tier-1): прочитаны
`knowledge/README.md`, `knowledge/domains/README.md`, `knowledge/domains/stats/domain.md`
(Поправка Pass 474 — BotScore/VisitorType НЕ реализованы, реальная модель `WebEvent`,
типы — `EventType.dbValue`), `knowledge/domains/processing/components/schedulers.md`
(12 задач, `EventsRetentionScheduler` cron `0 0 3 * * *`, паттерн «не бросать исключение»,
`fixedDelay` vs `cron`, SpEL не работает для KaraokeProperties — хардкод cron),
`knowledge/domains/karaoke-web/components/config.md` (таблица дефолтов `karaoke-web.events.*`,
env relaxed-binding → `KARAOKE_WEB_EVENTS_*`, паттерн `@Value` + internal + coerceAtLeast),
`knowledge/domains/karaoke-web/components/main-controller.md` (поток `/registerevent`,
EventsBuffer.buildInsert — параметризованный INSERT в `tbl_events`, колонки),
`knowledge/system/frontend/store-stats.md` (StatsView/ленивые вкладки — будущий потребитель),
`knowledge/system/agent-mechanics.md` (12 правил: правка только read→edit/write, тест сначала
красный, проверка после последней правки, коммит без обратных кавычек и `$(...)`).
Grep-журнал по `knowledge/`: `events_daily|daily-aggregation|агрегац` → 0 совпадений
(нового компонента в SSoT нет — надо добавить); `EventsRetentionScheduler` → 5 файлов
(schedulers, config, services-overview, internal-controllers, karaoke-web/domain);
`user_agent` → schedulers/services-overview (tbl_events.referer маскирование). Решение о
форме агрегата — из спеки + кода, без выдумывания (прецедент spec #339).

## Decisions (зафиксированы в спеке; не выдуманы)

1. **D-1 день по UTC-дате `last_update`**, не по MSK-сессии Postgres. Обоснование: cron
   очистки `0 0 3 * * *` и джоб `30 2 * * * *` — оба UTC; `last_update` пишется `default now()`
   (UTC в Postgres), очистка режет `last_update < cutoff` по UTC `Instant.now()`. «Завершившийся
   день» в 02:30 UTC = вчерашний день по UTC-дате, окно = D-7..D-1 включительно (7 завершившихся
   дней). Это ровно то, что спека называет «дата last_update в часовом поясе сервера»:
   серверный cron и now() живут в UTC; MSK-оговорка спеки относится к отображению, не к границе
   окна. Граница очистки согласована (Edge Case 3): агрегация 02:30 идёт до DELETE 03:00.
2. **D-2 ALL-строка**: `events` = суммарное число строк событий дня (всех типов), `visitors_*` =
   уникальные `anon_id` за день целиком (без разреза по типу). Разрез по типам — строки с
   конкретным event_type (FR-006), ALL — «уники за день целиком» (спека §Key Entities).
3. **D-3 правило отнесения смешанного anon_id детерминировано**: бот, если ХОТЯ БЫ одно событие
   дня с этим anon_id имеет ботоподобный UA (приоритет bot > human); один anon_id попадает ровно
   в один счётчик за день (US2 AS-2, Edge Case 4).
4. **D-4 null/пустой anon_id** → один общий ключ `(anon:none)` за день (Edge Case 2, согласовано
   с ключом дедупликации `anon:none` SamplingFilter) — не теряется, не плодит уников.
5. **D-5 идемпотентность на БД**: один `INSERT ... SELECT ... GROUP BY day, event_type UNION ALL
   ALL-строка ... ON CONFLICT (day, event_type) DO UPDATE SET events/visitors_human/visitors_bot
   = EXCLUDED.*` (паттерн ListeningHistory.upsert, BR ON CONFLICT в коде). Повторный прогон не
   удваивает и не дублирует (SC-002).
6. **D-6 флаг**: `karaoke-web.events.daily-enabled` / `KARAOKE_WEB_EVENTS_DAILY_ENABLED`, bool,
   default `true` (спека FR-010: «по умолчанию — согласованное значение, зафиксированное в
   Assumptions»; Assumptions явно значение не называют — фиксирую `true`: фича задумана как
   постоянная замена «слепоты», отключение — операторский оверрайд, не дефолт).
7. **D-7 джоб не бросает и не отключает Spring**: try/catch SQLException+Exception, SLF4J warn
   с day и окном (FR-009, образец EventsRetentionScheduler).
8. **D-8 агрегация читает сырые `tbl_events` напрямую JDBC** (не через SamplingFilter: sampling
   1/N касается только `CALL_REST`-пути записи, агрегат обязан считать ВСЕ строки, FR-008
   «агрегат дополняет, а не заменяет сырьё»).
9. **D-9 пустой день** → строка за день НЕ создаётся (Edge Case 1, вариант «не создаётся»;
   тренд не ломается — отсутствие строки = 0, потребитель трактует пусто как ноль).
10. **D-10 вне скоупа** (из спеки, не трогаем): retention-окно tbl_events (остаётся 7 дней),
    удаление индекса recordhash, UI-вкладка «тренды», sync tbl_events_daily в SyncTarget,
    REINDEX CONCURRENTLY, заполнение задним числом из дампов (P4, делается последним, если
    останется бюджет — минимум «повторный запуск без дублей» через тот же ON CONFLICT).

## Technical Context

**Language/Version**: Kotlin 1.9/JDK 17, Spring Boot 3 (karaoke-web), JDBC без ORM (R-07 запрет
JPA), PostgreSQL. Стиль — CONTRIBUTING.md, ktlint.

**Where (файлы)**:
- `deploy/karaoke-db/66_events_daily.sql` — DDL (следующий свободный номер после
  `65_free_access_until.sql`; максимум каталога проверен = 65). `CREATE TABLE IF NOT EXISTS
  public.tbl_events_daily (day date NOT NULL, event_type varchar(255) NOT NULL, events integer
  NOT NULL DEFAULT 0, visitors_human integer NOT NULL DEFAULT 0, visitors_bot integer NOT NULL
  DEFAULT 0, CONSTRAINT tbl_events_daily_pkey PRIMARY KEY (day, event_type))` + комментарий-шапка
  по конвенции 65/07 (номер задачи, идемпотентность, кто читает). Владелец postgres (как 03_events).
- `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/services/EventsDailyAggregationService.kt`
  — чистая логика: границы окна (UTC-даты), классификация UA (bot/human), ключ посетителя,
  сборка одного upsert-SQL (два SELECT: разрез типов + ALL), исполнение через
  `KaraokeConnection` (шов `database: KaraokeConnection = WORKING_DATABASE`, паттерн EventsBuffer
  executeSingle: соединение НЕ закрываем, statements через `.use {}`).
- `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/services/EventsDailyAggregationScheduler.kt`
  — `@Component`, конструктор `KaraokeProperties`, `@Scheduled(cron = "30 2 * * * *")` (6 полей,
  Spring), флаг `properties.eventsDailyEnabled`, вызов сервиса на окно 7 дней, SLF4J, без проброса
  исключений. Регистрируется автоматически через `@EnableScheduling` в `KaraokeWebApplication`
  (компонент-скан пакета `com.svoemesto.karaokeweb`).
- `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/services/KaraokeProperties.kt` — флаг
  `karaoke-web.events.daily-enabled` (`KARAOKE_WEB_EVENTS_DAILY_ENABLED`, default `true`) по
  образцу `debugDbEnabled` (Boolean internal + val-геттер).
- `karaoke-web/src/test/kotlin/com/svoemesto/karaokeweb/services/EventsDailyAggregationServiceTest.kt`
  — JUnit 5 (как SubscriptionRenewalSchedulerTest: без @SpringBootTest, Mockito где нужно,
  CapturingAppender для SLF4J). Минимум: идемпотентный повторный прогон (двойной вызов
  upsert-SQL на живой БД — счётчики не растут), пересчёт окна при late-arriving (добавили событие
  за агрегированный день → пересчёт отражает), разделение human/bot (UA с bot/spider/crawl/render
  и без — distinct anon_id раскладываются без пересечения/потерь), пустой день (нет строк за
  день → таблица не пополняется), null anon_id → один «(anon:none)».
  Интеграционная часть: тест создаёт `tbl_events_daily` (`CREATE TABLE IF NOT EXISTS`) и
  вставляет/удаляет свои строки в `tbl_events` на рабочей БД `localhost:8832/karaoke`
  (порт открыт; подключение `Connection.local()` — тот же паттерн, что у джоба), убирает за собой.
  Unit-часть (без БД): классификация UA, границы окна (UTC), ключ посетителя, день из timestamp.
- `knowledge/domains/stats/domain.md` — новая сводная таблица в Ubiquitous Language/Entities,
  строка в «Структура компонентов» (L2→L3).
- `knowledge/domains/stats/components/events-daily-aggregation.md` — новый L3-компонент
  (шаблон templates/component.md), связан из domain.md.
- `knowledge/domains/karaoke-web/components/config.md` — строка флага в таблицу дефолтов (L3).
- `knowledge/domains/processing/components/schedulers.md` — 13-я строка таблицы (джоб 02:30 UTC,
  паттерн, зависимости), обновление счётчика «12 штук» → 13.
- `knowledge/system/frontend/store-stats.md` — будущий потребитель «тренды» (опционально,
  P4-уровень: только упоминание, без UI-работы).

**Testing**: `./gradlew :karaoke-web:compileKotlin :karaoke-web:ktlintCheck` (Tier-2 после
изменения), затем `:karaoke-web:test` с `GRADLE_USER_HOME` от корня репозитория
(`export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")/.gradle}"`).
Тест сначала красный на текущем коде (правило 7 agent-mechanics), у каждого @Test — таймаут.

**Target Platform**: karaoke-web (прод-сервер), PostgreSQL рабочая БД `karaoke` (localhost:8832
dev-копия; прод — через деплой DDL, не руками).

**Performance Goals**: окно 7 дней × ~350K строк/день с sampling — один агрегированный SELECT
по индексу `tbl_events_last_update_index` (уже есть, 03_events.sql:39); рост сводки ~6 строк/день
(SC-003, <1 МБ/год). Джоб 02:30 не блокирует очистку 03:00 (SC-005): короткий SELECT+upsert,
без долгих транзакций (autocommit, statement.close в finally).

**Constraints**:
- НЕ трогать retention-очистку tbl_events (FR-008); НЕ удалять recordhash; НЕ делать UI-вкладку;
  НЕ синхронизировать tbl_events_daily в SyncTarget; НЕ коммитить в master (ветка 825); НЕ самому
  merge-pr.sh (лид после ревью).
- DDL — только номерованный файл deploy/karaoke-db/66_*.sql; схему прод-БД руками не менять.
- Изменения кода → синхронное обновление knowledge/ (Tier-1 Knowledge SSoT, 9 структурных
  проверок + lint-knowledge.py без эмодзи, обязательные заголовки).
- Правка только read→edit/write (agent-mechanics правило 1); коммит без обратных кавычек и
  `$(...)` (правило 12).
- Спека — контракт: FR/SC не меняются без слова владельца. Найденное блокирующее противоречие —
  в report.md с разумным дефолтом (D-6 уже зафиксирован как такое решение: default флага).

## Work estimates (упорядочено в tasks.md)

1. DDL 66_events_daily.sql (таблица + PK + комментарий). Коммит.
2. EventsDailyAggregationService (границы окна, классификация, ключ, upsert-SQL, исполнение).
   Коммит.
3. KaraokeProperties флаг + EventsDailyAggregationScheduler (cron 30 2, флаг, без проброса).
   Коммит.
4. Тесты (5 сценариев минимум). Коммит.
5. knowledge/ (stats/domain.md + новый L3-компонент + config.md + schedulers.md + store-stats.md
   опц.). Коммит.
6. Проверки: compileKotlin + ktlintCheck (+ test). Прогон на живой копии: ручной прогон джоба
   против localhost:8832 с тестовыми строками (не прод).
7. report.md + сводный отчёт лиду.