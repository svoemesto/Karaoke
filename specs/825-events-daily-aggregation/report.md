# Report: суточная агрегация событий трафика в tbl_events_daily (KARAOKE-490 / спека 825)

**Дата**: 2027-01-01 | **Ветки**: `825-events-daily-aggregation` (исходная реализация в karaoke-web, PR #180, смержен `a20b9183`) и `826-events-daily-aggregation-app` (перенос в karaoke-app, этот PR).
**Статус**: реализовано, проверено, закоммичено порциями. P4 backfill из дампов — НЕ сделан (см. «Остаток»).

## Перенос в karaoke-app (решение владельца 2027-01-01, «Переноси»)

Исходная реализация (PR #180) разместила джоб в `karaoke-web`. Владелец указал, что это неверно:
`karaoke-web` — прод-тир (собирается и ездит прод-деплоями), а фоновая агрегация открытия из
«processing»-контекста должна жить на админ-машине рядом с остальными скедулерами проекта (все
`*Scheduler` — в `karaoke-app`). Перенос:

- `EventsDailyAggregationService.kt`, `EventsDailyAggregationScheduler.kt` → `karaoke-app/.../services/`
  (пакет `com.svoemesto.karaokeapp.*`, `WORKING_DATABASE` = `Connection.local()` — локальная БД, где
  живёт поток событий этого стека; `tbl_events` не синхронизируется LOCAL↔SERVER, `SyncTarget` исключает).
- Флаг: `KARAOKE_WEB_EVENTS_DAILY_ENABLED` / `karaoke-web.events.daily-enabled` (web-`KaraokeProperties`)
  → **`KARAOKE_APP_EVENTS_DAILY_ENABLED` / `karaoke-app.events.daily-enabled`** в новом `@Configuration`-бине
  `EventsDailyProperties` (karaoke-app). Web-`KaraokeProperties` откачен.
- DDL `deploy/karaoke-db/66_events_daily.sql` — схема БД, от модуля не зависит (не двигался).
- Активация: пересборка админского образа `karaoke-app` + рестарт локального контейнера (по согласию);
  `karaoke-web` и прод не участвуют.

## Что сделано

1. **DDL** `deploy/karaoke-db/66_events_daily.sql` (номер 66 — следующий свободный после 65): `tbl_events_daily
   (day date NOT NULL, event_type varchar(255) NOT NULL, events int NOT NULL DEFAULT 0, visitors_human int
   NOT NULL DEFAULT 0, visitors_bot int NOT NULL DEFAULT 0, PK(day, event_type))` + индекс по day + владелец
   postgres + `CREATE TABLE IF NOT EXISTS` (идемпотентно). Строка `event_type='ALL'` — уники за день целиком (D-2, FR-006).
2. **Джоб** `EventsDailyAggregationScheduler` (`karaoke-app/.../services/`, cron `30 2 * * * *` = 02:30 UTC,
   до очистки 03:00 UTC — FR-002/SC-005). Логика — `EventsDailyAggregationService.aggregateWindow(now, daysBack=7)`:
   один параметризованный `INSERT ... SELECT ... UNION ALL (ALL-строка) ... ON CONFLICT (day, event_type) DO UPDATE`
   на всё окно (FR-003/FR-004, идемпотентность на БД, паттерн ListeningHistory.upsert). Эвристика бота: `user_agent`
   ILIKE `%bot%/%spider%/%crawl%/%render%` регистронезависимо, null/пустой UA → human (FR-005, D-3); ключ посетителя
   null/пустой → общий `(anon:none)` (D-4); правило отнесения детерминированное — `bot_flag = MAX(is_bot)` по ключу →
   ровно один счётчик за день, без потерь/пересечений (US2 AS-1/AS-2, SC-004); ALL-строка — уники дня целиком + суммарные
   events (D-2); пустой день строку не создаёт (D-9); день = UTC-дата `last_update` (D-1); регистрации/премиум НЕ
   агрегируются (FR-007 — SQL не читает tbl_site_users/tbl_subscriptions вообще).
3. **Флаг** `karaoke-app.events.daily-enabled` / `KARAOKE_APP_EVENTS_DAILY_ENABLED` (bool, default `true`) в
   `EventsDailyProperties` (`@Configuration`-бин karaoke-app, FR-010). При флаге off — no-op с debug-логом (D-6).
4. **FR-007** — воронка прямым запросом к постоянным таблицам: агрегат их не читает (покрыто кодом + тестом).
5. **P4 backfill из дампов** — НЕ реализован (бюджет; минимум «повторный запуск без дублей» покрыт ON CONFLICT + тестами).
6. **Тесты** `EventsDailyAggregationServiceTest` (`karaoke-app/src/test/.../services/`, JUnit 5):
   - unit (без БД): границы окна (D-1), день из timestamp, 4 бот-признака + null/пустой UA/curl, visitorKey (D-4);
   - интеграционный: **изолированная тест-схема** `karaoke_daily_test` на живом Postgres `localhost:8832/karaoke`
     (НЕ прод) — тест создаёт в ней собственные `tbl_events`/`tbl_events_daily`, `search_path` → схема, поэтому
     абсолютные счётчики детерминированы и реальные данные прод-зеркала не мешают; JVM-TZ зафиксирован в UTC
     (иначе события около полуночи сдвигались бы между днями при MSK); cleanup — TRUNCATE обеих таблиц схемы.
     Сценарии: идемпотентный повторный прогон (SC-002), late-arriving событие (SC-006), разделение human/bot
     без потерь (SC-004, 6 ключей), пустой день (D-9), джоб флаг off → сервис не вызывается (FR-010), on+сбой →
     warn-лог, исключение наружу не бросается (FR-009).
   - **Важная находка при переносе**: исходные веб-интеграционные тесты использовали пароль `karaoke`, который
     неверен для TCP-аутентификации (внутри контейнера psql игнорирует пароль — peer/trust, поэтому ошибка не
     проявлялась). `connectionOrSkip()` ловил исключение и **молча скипал** интеграционные сценарии — они никогда
     не исполнялись, и SQL агрегации ни разу не был проверен на живом Postgres. При переносе пароль исправлен на
     `postgres` (реальный локальный), добавлена изолированная схема и UTC — интеграционные сценарии теперь РЕАЛЬНО
     исполняются против живого Postgres.
7. **knowledge/** синхронно с переносом: `stats/components/events-daily-aggregation.md` (модуль karaoke-app,
   флаг `KARAOKE_APP_EVENTS_DAILY_ENABLED`, bean `EventsDailyProperties`, обоснование размещения),
   `processing/components/schedulers.md` (13-й джоб → karaoke-app, флаг), `karaoke-web/components/config.md`
   (строка флага убрана, отсылка к app), `stats/domain.md` (модуль/флаг), `stats/components/dictionaries.md`
   (магические коды — без изменения модуля). Линты: `lint-knowledge.py` — «All documentation passes»,
   `check-knowledge-structure.sh` — 9/9, `check-knowledge-cross-links.sh` — 1330 валидных, `check-doc-references.py` — без битых ссылок.

## Файлы (этот PR, ветка 826)

```
karaoke-app/src/main/.../services/EventsDailyAggregationService.kt   сервис (перенос из web)
karaoke-app/src/main/.../services/EventsDailyAggregationScheduler.kt джоб (перенос из web)
karaoke-app/src/main/.../services/EventsDailyProperties.kt           флаг (новый бин app)
karaoke-app/src/test/.../services/EventsDailyAggregationServiceTest.kt тесты 9/9 (изолированная схема + UTC)
karaoke-web/src/main/.../services/EventsDailyAggregationService.kt   УДАЛЁН (перенос)
karaoke-web/src/main/.../services/EventsDailyAggregationScheduler.kt УДАЛЁН (перенос)
karaoke-web/src/main/.../services/KaraokeProperties.kt               флаг откачен
karaoke-web/src/test/.../services/EventsDailyAggregationServiceTest.kt УДАЛЁН (перенос)
knowledge/domains/stats/components/events-daily-aggregation.md       модуль/флаг/размещение
knowledge/domains/processing/components/schedulers.md                13-й джоб → app
knowledge/domains/karaoke-web/components/config.md                   строка флага убрана
knowledge/domains/stats/domain.md                                    модуль/флаг
specs/825-events-daily-aggregation/spec.md                           FR-010 + допущение о размещении
specs/825-events-daily-aggregation/report.md                         этот файл
```

## Проверки (команды + выходы)

1. `export GRADLE_USER_HOME=<repo>/.gradle` (R-372); `./gradlew :karaoke-app:compileKotlin :karaoke-app:ktlintCheck` — **exit 0** (ktlintFormat нормализовал формат тест-файла).
2. `./gradlew :karaoke-app:test --tests "*EventsDailyAggregation*" --rerun-tasks` — **BUILD SUCCESSFUL**, JUnit XML `tests=9 failures=0 errors=0`. Интеграционные сценарии исполняются против живого Postgres (изолированная схема `karaoke_daily_test`, UTC) — подтверждено: при неверном пароле тесты падали на `PSQLException: password authentication failed`, при верном — зелёные с реальными агрегатами.
3. `./gradlew :karaoke-web:compileKotlin :karaoke-web:ktlintCheck` — **BUILD SUCCESSFUL** (web чист после удаления файлов и отката флага).
4. knowledge-линты (4) — все зелёные (см. п.7).
5. pre-commit guard'ы коммитов — Passed (ветка feature; прямых коммитов в master нет).

## Решения (D-1…D-10 + перенос)

D-1 день по UTC-дате last_update; D-2 ALL-строка; D-3 эвристика бота 4 признака, null→human; D-4 `(anon:none)`;
D-5 идемпотентность ON CONFLICT на БД; D-6 флаг default true; D-7 джоб не бросает; D-8 чтение сырых tbl_events
напрямую JDBC; D-9 пустой день → нет строки; D-10 вне скоупа (retention 7 дней, recordhash, UI «тренды», SyncTarget,
REINDEX, backfill). **Перенос**: модуль karaoke-app (решение владельца), флаг `KARAOKE_APP_EVENTS_DAILY_ENABLED`,
бин `EventsDailyProperties`; тесты — изолированная схема + UTC + исправленный пароль (реальная интеграционная
проверка SQL на живом Postgres).

## Остаток / опущено

- **P4 backfill из дампов (FR-011) — НЕ сделан.** Минимум «повторный запуск без дублей» покрыт ON CONFLICT + тестами.
  Рекомендация: отдельная задача, основа готова (тот же идемпотентный upsert); дампы 25.10 (18–25 окт) и 12.11 (5–12 ноя),
  разрыв 26.10–04.11 невосполним.
- UI-вкладка «тренды», синк в SyncTarget, изменение retention, удаление recordhash — вне скоупа, не трогалось.

## Рекомендации лиду / владельцу

1. Перед деплоем — применить `66_events_daily.sql` на целевую БД (идемпотентно) и пересобрать/перезапустить
   `karaoke-app` (админ-машина, по согласию); `karaoke-web` и прод не участвуют.
2. Решение о `tbl_events_daily` в SyncTarget — за владельцем (не добавлял).
3. UI-вкладка «тренды» — отдельная спека; контракт вкладок store переиспользуется.
4. После merge — 4 шага Plane-workflow с этим report.md (claim уже сделан, повторно не claim'ил).
5. P4 backfill — отдельная задача (основа готова).