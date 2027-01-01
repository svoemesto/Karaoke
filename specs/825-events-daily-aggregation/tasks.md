# Tasks: Суточная агрегация событий трафика в tbl_events_daily

**Branch**: `825-events-daily-aggregation` | **Spec**: [spec.md](./spec.md) | **Plan**: [plan.md](./plan.md)
**Tracker**: KARAOKE-490 (claim сделан лидом; повторно не claim). НЕ коммитить в master.

Задачи упорядочены по зависимостям (DDL → сервис → флаг/джоб → тесты → knowledge → проверки →
отчёт). Каждая закрывается коммитом на feature-ветке; проверка — после последней правки блока
(agent-mechanics правило 6).

---

## T1. DDL: deploy/karaoke-db/66_events_daily.sql

Создать номерованный миграционный файл (следующий свободный номер после 65 — максимум каталога
проверен = 65). Конвенция — как 65_free_access_until.sql / 07_public_settings.sql: шапка-комментарий
(номер задачи KARAOKE-490/спека 825, что делает, идемпотентность, кто читает), владелец postgres.

- `CREATE TABLE IF NOT EXISTS public.tbl_events_daily` — `day date NOT NULL`,
  `event_type varchar(255) NOT NULL`, `events integer NOT NULL DEFAULT 0`,
  `visitors_human integer NOT NULL DEFAULT 0`, `visitors_bot integer NOT NULL DEFAULT 0`,
  `PRIMARY KEY (day, event_type)` (FR-001, FR-006, §Key Entities).
- Никаких строк по умолчанию (пустой день → строка НЕ создаётся — это поведение джоба, не DDL).
- **Проверка**: файл существует, парсится psql на рабочей копии (см. T6 ручной прогон), не трогает
  существующие таблицы.
- **Коммит**: `git add deploy/karaoke-db/66_events_daily.sql && git commit` (сообщение без
  обратных кавычек и `$(...)`).

## T2. Сервис агрегации: EventsDailyAggregationService

Новый файл
`karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/services/EventsDailyAggregationService.kt`.

- Чистые функции (без БД, тестируются unit): `dayOf(utcTimestamp)` — UTC-дата из `java.sql.Timestamp`/`Instant`
  (решение D-1); `windowDays(now, 7)` — список завершившихся дней D-7..D-1; `isBotUserAgent(ua)` —
  регистронезависимо `bot|spider|crawl|render` (null → human, UA не null в данных, но безопасно);
  `visitorKey(anonId)` — null/пусто → `(anon:none)` (D-4); `classifyCounts(rowsByDay)` — per-day
  map[eventType] → {events, humanKeys, botKeys} с детерминированным правилом «хотя бы одно
  ботоподобное событие ключа → bot» (D-3).
- `aggregateWindow(database: KaraokeConnection = WORKING_DATABASE, daysBack: Int = 7)`:
  один транзакционный-less прогон: для каждого дня окна `INSERT INTO tbl_events_daily (day, event_type, events, visitors_human, visitors_bot) SELECT <разрез типов> UNION ALL <ALL-строка> ON CONFLICT (day, event_type) DO UPDATE SET events = EXCLUDED.events, visitors_human = EXCLUDED.visitors_human, visitors_bot = EXCLUDED.visitors_bot` (D-5).
  Значения биндятся параметрами JDBC где возможно; имена колонок — литералы `[a-z_]+` (паттерн
  BR-010 из EventsBuffer). Соединение не закрывается, statements через `.use {}`, SQLException →
  лог + false, не проброс.
- ALL-строка: `events` = COUNT(*) дня, `visitors_human`/`visitors_bot` = COUNT(DISTINCT key) по
  правилу D-3 за день целиком (D-2).
- Фильтр типов: никаких типов НЕ исключаем (FR-006 перечисляет ui/player/engagement/callRest/clickToLink, legacy `play` тоже агрегируется — что в данных, то в сводке; строки типов, которых нет, просто не появляются). FR-007 (регистрации/премиум) не агрегируются:tbl_site_users/tbl_subscriptions в SQL джоба не участвуют вообще.
- **Проверка**: компилируется (`:karaoke-web:compileKotlin` в T6), ktlint чист.
- **Коммит**: отдельный.

## T3. Флаг + джоб

- `KaraokeProperties.kt` (karaoke-web, services-пакет): `karaoke-web.events.daily-enabled`
  (`KARAOKE_WEB_EVENTS_DAILY_ENABLED`), bool, default `true` — по образцу `debugDbEnabled`
  (internal backing + val-геттер `eventsDailyEnabled`), KDoc как у retentionDays (D-6).
- `EventsDailyAggregationScheduler.kt` (karaoke-web services): `@Component`, конструктор
  `KaraokeProperties` + сервис, `@Scheduled(cron = "30 2 * * * *")` (6 полей, 02:30 UTC, ДО
  03:00 очистки; D-1/FR-002), флаг: если `!properties.eventsDailyEnabled` — no-op (лог debug),
  иначе `aggregateWindow(7)`. try/catch SQLException+Exception вокруг тика, SLF4J warn с day и
  окном, НЕ пробрасывать (FR-009, D-7; образец EventsRetentionScheduler).
- **Проверка**: compileKotlin + ktlintCheck (T6).
- **Коммит**: отдельный.

## T4. Тесты: EventsDailyAggregationServiceTest (karaoke-web services)

JUnit 5 по образцу SubscriptionRenewalSchedulerTest (без @SpringBootTest; Mockito только где
нужно; CapturingAppender для SLF4J; backtick-имена на русском; у каждого @Test таймаут — правило 7).

Минимум 5 сценариев (FR-003/FR-004/FR-005, Edge Cases спеки):
1. **идемпотентный повторный прогон** — на живой копии (CREATE TABLE IF NOT EXISTS tbl_events_daily,
   вставить N событий дня D, прогнать aggregateWindow, снять показания, прогнать ещё раз → строки
   те же, значения не выросли, дублей нет (COUNT(*) по (day, event_type) = 1)).
2. **пересчёт окна при late-arriving** — после первого прогона добавить «позднее» событие за уже
   агрегированный день D-3, прогнать окно снова → счётчик дня D-3 вырос ровно на это событие,
   другие дни не тронуты (значения прежние).
3. **разделение human/bot** — день с UA «Mozilla ... Chrome» (human), «Baiduspider-render/1.0»
   (bot), «YandexRenderResourcesBot» (bot), «Googlebot/2.1» (bot), «Twitterbot» (bot), «curl/7»
   (НЕ бот — нет признака), null-UA (human) и null-anon_id (один общий ключ) → visitors_human и
   visitors_bot — непересекающиеся множества ключей, суммарно = всем уникам дня, ни один ключ не
   потерян и не в обоих счётчиках.
4. **пустой день** — день без событий в окне → строка за день не создаётся (таблица пуста для
   этого day).
5. **unit без БД**: границы окна (now=2027-01-01T02:30Z → дни 2026-12-25..2026-12-31, 7 дней,
   «сегодня» 2027-01-01 не входит), dayOf(timestamp), isBotUserAgent (4 признака + null/пусто +
   регистронезависимость + «curl» не бот), visitorKey(null/""/uuid), правило D-3 (смешанный ключ →
   ровно один счётчик).
6. **джоб-флаг** (опц., unit): тик при флаге false — сервис не вызывается (мок); тик при true —
   вызывается; сбой сервиса логируется и не пробрасывается (CapturingAppender: warn есть,
   исключения нет).

Интеграционные тесты создают схему/строки в `tbl_events` на localhost:8832 и удаляют за собой
(транзакция с rollback или DELETE своих строк по вставленным id/последнему окну). Тест сначала
красный на текущем коде (сервис не существует — написать после T2/T3, прогнать до коммита T4:
красный=не компилируется/нет метода, зелёный после).

- **Проверка**: `:karaoke-web:test` (только этот класс — `--tests "*EventsDailyAggregation*"`),
  все 6+ зелёные, ktlintCheck чист.
- **Коммит**: отдельный.

## T5. Knowledge SSoT (синхронно с кодом, Tier-1)

- `knowledge/domains/stats/domain.md`: в Ubiquitous Language — `tbl_events_daily` (сводная строка =
  день × тип, ALL = уники дня целиком, переживает retention), в Entities — новая сущность, в
  «Структура компонентов (C4 L3)» — ссылка на новый компонент (L2→L3 linking protocol), в
  «Публичные контракты» — будущее чтение сводки (не эндпоинт этой спеки — пометка «отдельная UI-работа»).
- `knowledge/domains/stats/components/events-daily-aggregation.md` — новый L3-компонент по шаблону
  templates/component.md (ответственность, алгоритм окна/upsert/эвристики, инварианты FR-001..010,
  ловушки: день по UTC, (anon:none), детерминированное правило bot-приоритета, флаг, «не бросать»).
- `knowledge/domains/karaoke-web/components/config.md` — строка флага в таблицу дефолтов
  (`karaoke-web.events.daily-enabled` / `KARAOKE_WEB_EVENTS_DAILY_ENABLED` / bool / default `true`),
  в «Кто читает настройки» — EventsDailyAggregationScheduler.
- `knowledge/domains/processing/components/schedulers.md` — 13-я строка сводной таблицы
  (EventsDailyAggregationScheduler, karaoke-web, cron `30 2 * * * *`, агрегация окна 7 дней,
  зависимости: WORKING_DATABASE/KaraokeProperties/EventsDailyAggregationService), обновление
  счётчика «12 штук» → 13, раздел флагов (паттерн no-op при false).
- `knowledge/system/frontend/store-stats.md` — опционально (P4): строка «будущий потребитель
  сводки — вкладка „тренды“ StatsView (отдельная UI-работа, спека 825 не делает)».
- **Проверка**: `python3 tools/lint-knowledge.py` (без baseline → 0 нарушений) +
  `check-knowledge-structure.sh` если есть; cross-links валидны.
- **Коммит**: отдельный (knowledge-блок).

## T6. Проверки (Tier-2 «Обязательная проверка после изменения»)

- `export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")/.gradle}"`
- `./gradlew :karaoke-web:compileKotlin :karaoke-web:ktlintCheck` — exit 0.
- `./gradlew :karaoke-web:test --tests "*EventsDailyAggregation*"` — exit 0, все сценарии зелёные.
- Ручной прогон на живой копии (НЕ прод): `psql -h localhost -p 8832 -U postgres -d karaoke
  -f deploy/karaoke-db/66_events_daily.sql` (идемпотентно), вставить тестовые строки tbl_events
  за вчерашний день, вызвать сервис (или дождаться/дернуть джоб — через временный main/test-runner),
  сверить tbl_events_daily, удалить за собой. Зафиксировать вывод в report.md.
- Не пересобирать репозиторий после успешного коммита (правило 12).

## T7. Артефакты спеки + отчёт лиду

- `specs/825-events-daily-aggregation/report.md` — что сделано, файлы с git-статусом, проверки
  (команды + коды выхода), что осталось/опущено (T-опц: backfill из дампов P4 — НЕ сделан, если не
  хватило бюджета; минимум «повторный запуск без дублей» уже покрыт T2/T4 — ON CONFLICT), решения
  D-1..D-10, рекомендации лиду (ручной прогон на прод-дампе перед деплоем; решение о синке в
  SyncTarget — за владельцем; UI-вкладка «тренды» — отдельная спека).
- Сводный отчёт в peer-mail лиду (send_message): что сделано, изменённые файлы (git-статус),
  результаты проверок, остаток (backfill P4), рекомендации.

## Сверка spec ↔ plan ↔ tasks (speckit-analyze, 2027-01-01)

| Спека | Где закрыто | Статус |
|---|---|---|
| FR-001 сводная таблица переживает retention | T1 (DDL), T2 (upsert не удаляет), D-5 | ✔ |
| FR-002 ежедневная агрегация завершившегося дня ДО очистки | T3 (cron `30 2 * * * *` 02:30 UTC < 03:00 UTC), D-1 | ✔ |
| FR-003 идемпотентность (не дублирует/не удваивает) | T2 (ON CONFLICT DO UPDATE), T4 сценарий 1, SC-002 | ✔ |
| FR-004 пересчёт окна последних 7 дней (late-arriving) | T2 (window 7 дней), T4 сценарий 2, SC-006 | ✔ |
| FR-005 visitors_human/visitors_bot по UA-эвристике, непересекающиеся | T2 (isBotUserAgent/visitorKey/D-3), T4 сценарий 3+5, SC-004 | ✔ |
| FR-006 events по типам + ALL-строка | T2 (разрез типов + UNION ALL ALL), D-2, T4 сценарии 1/4 | ✔ |
| FR-007 регистрации/премиум НЕ агрегируются | T2 (SQL не трогает tbl_site_users/tbl_subscriptions) | ✔ |
| FR-008 сырьё не меняется, retention остаётся | T3 (только чтение tbl_events), границы | ✔ |
| FR-009 сбой логируется, джоб не отключается | T3 (try/catch, CapturingAppender-сценарий 6) | ✔ |
| FR-010 флаг KARAOKE_WEB_EVENTS_DAILY_ENABLED (bool, default согласован) | T3 (KaraokeProperties + no-op в джобе), D-6 | ✔ |
| FR-011 (P4) backfill задним числом | T-опц в T4/T7: минимум «повторный запуск без дублей» покрыт ON CONFLICT (T2); сам backfill из дампов — НЕ делается, отчёт в report.md | ⚠ опц. |
| SC-001 тренд ≥12 мес | D-1 (сводка копится навсегда, retention не касается таблицы) | ✔ (свойство, не код) |
| SC-002 повторный прогон не удваивает | T4 сценарий 1 | ✔ |
| SC-003 ~6 строк/день, <1 МБ/год | T1 (5 колонок, PK; рост 6 строк/день — в DDL-комментарии), план | ✔ |
| SC-004 боты не завышают human | T4 сценарий 3 (детерминированное правило D-3) | ✔ |
| SC-005 агрегация не ломает очистку | T3 (джоб не трогает EventsRetentionScheduler; порядок 02:30<03:00), D-1 | ✔ |
| Edge Case пустой день / null anon_id / смешанный UA / сбой БД / граница дня | T4 сценарии 4, 3/5, 5, 6; D-1/D-3/D-4/D-7/D-9 | ✔ |

Дыры анализа, закрытые при сверке: (1) в tasks не было явного маппинга SC-0xx → сценарии —
добавлен этой таблицей; (2) FR-011 (P4) явно помечен «не делается в этом бюджете, минимум
идемпотентности покрыт» — чтобы report.md мог сослаться; (3) план D-10 «вне скоупа» ↔ границы T7
согласованы (одна и та же формулировка, не два разных списка).

## Границы (не делать)

- НЕ менять EventsRetentionScheduler/окно 7 дней; НЕ трогать recordhash; НЕ делать UI-вкладку
  «тренды»; НЕ добавлять tbl_events_daily в SyncTarget; НЕ запускать merge-pr.sh; НЕ коммитить в
  master; НЕ ходить к владельцу (решения зафиксированы в спеке; блокирующее противоречие — в
  report.md с дефолтом D-6 и продолжение работы).