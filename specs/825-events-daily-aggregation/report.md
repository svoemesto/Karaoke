# Report: суточная агрегация событий трафика в tbl_events_daily (KARAOKE-490 / спека 825)

**Дата**: 2027-01-01 | **Ветка**: `825-events-daily-aggregation` (номер 825 зарезервирован seq/825; master не трогался — ни одного коммита вне feature-ветки; merge-pr.sh не запускал — делает лид после ревью).
**Статус**: реализовано, проверено, закоммичено порциями. P4 backfill из дампов — НЕ сделан (см. «Остаток»).

## Что сделано (пункты задания лида)

1. **DDL** `deploy/karaoke-db/66_events_daily.sql` (номер 66 — следующий свободный после 65; максимум каталога проверен = 65). `tbl_events_daily (day date NOT NULL, event_type varchar(255) NOT NULL, events int NOT NULL DEFAULT 0, visitors_human int NOT NULL DEFAULT 0, visitors_bot int NOT NULL DEFAULT 0, PK(day, event_type))` + индекс по day + владелец postgres + `CREATE TABLE IF NOT EXISTS` (идемпотентно, стиль 03/07/65). Строка `event_type='ALL'` — уники за день целиком (D-2, FR-006).
2. **Джоб** `EventsDailyAggregationScheduler` (`karaoke-web/.../services/`, cron `30 2 * * * *` = 02:30 UTC, до очистки 03:00 UTC — FR-002/SC-005, Edge Case 3). Логика — `EventsDailyAggregationService.aggregateWindow(now, daysBack=7)`: один параметризованный `INSERT ... SELECT ... UNION ALL (ALL-строка) ... ON CONFLICT (day, event_type) DO UPDATE` на всё окно (FR-003/FR-004, идемпотентность на БД, паттерн ListeningHistory.upsert, не read-then-write). Эвристика бота: `user_agent` ILIKE `%bot%/%spider%/%crawl%/%render%` регистронезависимо, null/пустой UA → human (FR-005, D-3); ключ посетителя null/пустой → один общий `(anon:none)` (D-4); правило отнесения детерминированное — `bot_flag = MAX(is_bot)` по ключу, COUNT(DISTINCT CASE...) → ровно один счётчик за день, без потерь/пересечений (US2 AS-1/AS-2, SC-004); ALL-строка — уники дня целиком + суммарные events (D-2); пустой день строку не создаёт (D-9, Edge Case 1); день = UTC-дата `last_update` (D-1; cron джоба/очистки/`default now()` — UTC, граница согласована); регистрации/премиум НЕ агрегируются (FR-007 — SQL не читает tbl_site_users/tbl_subscriptions вообще).
3. **Флаг** `karaoke-web.events.daily-enabled` / `KARAOKE_WEB_EVENTS_DAILY_ENABLED` (bool, default `true`) в web-`KaraokeProperties` (`eventsDailyEnabled`, паттерн `debugDbEnabled`/`eventsRetentionDays`, KDoc с env-именем; FR-010). При флаге off — no-op с debug-логом (D-6; «согласованное значение по умолчанию» спека не называла явно — зафиксировано true с причиной в plan.md; блокирующее противоречие отсутствовало, решение дефолтом задокументировано).
4. **FR-007** — воронка прямым запросом к постоянным таблицам: агрегат их не читает (см. SQL сервиса) — отдельной реализации не требуется (прямое требование спеки).
5. **P4 backfill из дампов** — НЕ реализован (см. «Остаток»). Минимум «повторный запуск без дублей» покрыт ON CONFLICT (D-5) и тестом 1/2 (идемпотентность + пересчёт окна).
6. **Тесты** `EventsDailyAggregationServiceTest` (JUnit 5 по образцу SubscriptionRenewalSchedulerTest модуля, без @SpringBootTest, CapturingAppender для SLF4J, таймауты у каждого сценария): unit — границы окна (D-1), день из timestamp, 4 бот-признака + null/пустой UA/curl, visitorKey (anon:none); интеграция на живой копии `localhost:8832/karaoke` (явный Connection postgres/karaoke, не WORKING_DATABASE; CREATE TABLE IF NOT EXISTS своей таблицы, уборка по меткам TEST-DAILY-* за собой, skip при недоступной БД) — идемпотентный повторный прогон (SC-002), late-arriving событие за D-3 (SC-006), разделение human/bot без потерь (SC-004, 6 ключей uH1/uH2/uB1/uB2/uMix/(anon:none)), пустой день (D-9), джоб: флаг off → сервис не вызывается (FR-010), on+сбой → warn-лог, исключение наружу не бросается (FR-009).
7. **knowledge/** синхронно: новый L3 `knowledge/domains/stats/components/events-daily-aggregation.md` (зарегистрирован в domain.md «Структура компонентов» — Linking Protocol L3→L2), магические коды ('ALL', '(anon:none)', 4 бот-признака, фактические event_type) в `stats/components/dictionaries.md` (правило Magic Codes), `stats/domain.md` (UBL/Entities/фичи/архитектура/БД/DDL + уточнение Pass 474: UA-эвристика реализована только для сводки, BotScore/VisitorType по-прежнему нет), `karaoke-web/components/config.md` (флаг в таблице дефолтов + «Кто читает»), `processing/components/schedulers.md` (13-й джоб в сводной/интерфейсов/зависимостей/код-таблице; счётчики 12→13 в 3 местах), `system/frontend/store-stats.md` (будущий потребитель «тренды», P4-уровень — только упоминание, UI-работы нет). `python3 tools/lint-knowledge.py` → «All documentation passes», `tools/check-knowledge-structure.sh` → 9/9; 634→ больше cross-links, проверено линтами.

## Файлы (git-статус на момент отчёта)

```
?? -> закоммичены на 825-events-daily-aggregation (5 коммитов, см. git log ниже)
deploy/karaoke-db/66_events_daily.sql                       DDL (T1)
karaoke-web/src/main/.../EventsDailyAggregationService.kt   сервис (T2)
karaoke-web/src/main/.../EventsDailyAggregationScheduler.kt джоб (T3)
karaoke-web/src/main/.../KaraokeProperties.kt               флаг (T3)
karaoke-web/src/test/.../EventsDailyAggregationServiceTest.kt тесты 9/9 (T4)
knowledge/domains/stats/components/events-daily-aggregation.md  новый L3 (T5)
knowledge/domains/stats/components/dictionaries.md          магические коды (T5)
knowledge/domains/stats/domain.md                           UBL/Entities/структура/фичи/архитектура (T5)
knowledge/domains/karaoke-web/components/config.md          флаг + читатель (T5)
knowledge/domains/processing/components/schedulers.md       13-й джоб, счётчики (T5)
knowledge/system/frontend/store-stats.md                    будущий потребитель трендов (T5)
specs/825-events-daily-aggregation/{plan.md,tasks.md}      артефакты спеки (T0)
specs/825-events-daily-aggregation/report.md                этот файл
 ЧУЖОЕ (не трогал, не моё): specs/822-db-read-retry-connection-failure/report.md — лежит untracked от другой работы (правило 5 чужой зоны).
```

## Проверки (команды + коды выхода)

1. `export GRADLE_USER_HOME=.../.gradle` (от корня репозитория, R-372); `./gradlew :karaoke-web:compileKotlin :karaoke-web:ktlintCheck` после T2/T3 — **exit 0** (после правок chain-method-continuation формы чейнов ресивером на своей строке, канон TypographUtils.kt:104-106).
2. `./gradlew :karaoke-web:test --tests "*EventsDailyAggregation*"` — **BUILD SUCCESSFUL**, JUnit XML `tests=9 failures=0 errors=0` (факт из артефакта сборки, не из вывода gradle). Прогон с `--rerun-tasks` после последней правки — зелёный; compileTestKotlin после каждой правки теста — exit 0.
3. `./gradlew :karaoke-web:compileKotlin :karaoke-web:ktlintCheck :karaoke-web:test --tests "*EventsDailyAggregation*" --rerun-tasks` (полный цикл после последней правки теста) — **BUILD SUCCESSFUL in 1m33s**, 9/0/0.
4. `python3 tools/lint-knowledge.py` — «All documentation passes architectural style and structural checks», exit 0; `bash tools/check-knowledge-structure.sh` — 9/9 OK (frontmatter 16/16).
5. Ручной прогон на живой копии (не прод): интеграционные тесты 2-5 сами выполняют DDL `CREATE TABLE IF NOT EXISTS tbl_events_daily` на localhost:8832 (порт открыт, `nc -z` в начале сессии), наполняют `tbl_events` метками TEST-DAILY-* и удаляют за собой — поведение агрегата подтверждено исполнением, не рассуждением (правило 9). Отдельный psql-прогон не выполнялся (psql в PATH отсутствует — `which psql` exit 1; фактический факт, не блокер: тот же SQL проверен JDBC-путём теста).
6. pre-commit guard'ы коммитов (5 раз): gradle-user-home/docker-config/container-restart/frontend-build/R-04/R-05/R-07/R-11/Pass379/BR-558/BR-533/BR-630/KARAOKE-387/BR-631/спека733/FR-018/BR-523/ktlint/lychee/... — Passed; «Block direct commits to master/main» — Passed (ветка feature; прямых коммитов в master нет, `--no-verify` не использовал — причина записи патча pre-commit решена `PRE_COMMIT_HOME` внутрь workspace'а, read-only кэш `/home/nsa/.cache/pre-commit` обойдён настройкой окружения, не отключением проверок).
7. ktlint main+test — Passed в guard'ах обоих код-коммитов и в финальном цикле.

## Решения (D-1..D-10, зафиксированы в plan.md; спека — контракт, FR/SC не менялись)

D-1 день по UTC-дате last_update (cron джоба/очистки и `default now()` в UTC; MSK-оговорка спеки — про отображение, не про границу окна); D-2 ALL-строка (уники дня + суммарные events); D-3 эвристика бота 4 признака регистронезависимо, null→human; D-4 (anon:none) общий ключ; D-5 идемпотентность ON CONFLICT на БД (не read-then-write); D-6 флаг default true (спека не назвала значение — зафиксировано с причиной); D-7 джоб не бросает (try/catch, SLF4J warn — инвариант retention); D-8 чтение сырых tbl_events напрямую JDBC (sampling не влияет: FR-008 «агрегат дополняет сырьё»; SamplingFilter касается только CALL_REST-пути записи); D-9 пустой день → нет строки; D-10 вне скоупа (retention 7 дней, recordhash, UI «тренды», SyncTarget, REINDEX, backfill).

## Остаток / опущено

- **P4 backfill из дампов (FR-011) — НЕ сделан.** Причина: бюджет (правило 8 agent-mechanics: сначала минимальный артефакт — он есть и проверен; backfill предложен «если время позволяет»). Минимум спеки «повторный запуск без дублей» покрыт ON CONFLICT (D-5) + тестами 1-2 (идемпотентность, пересчёт окна). Рекомендация лиду: отдельная спека/задача, тот же сервис-вызов `aggregateWindow(now, daysBack)` в цикле дней дампа (25.10 → дни 18-25 окт; 12.11 → 5-12 ноя; разрыв 26.10-04.11 невосполним — согласовано со спекой) + таблица `audit-336`/дефолт флага на время заливки.
- Значение флага по умолчанию не названо в Assumptions спеки — зафиксировано `true` (решение записано, владельцу вопрос не задавался — «не ходи к владельцу» из задания; не блокирующее противоречие).
- UI-вкладка «тренды», синк в SyncTarget, изменение retention, удаление recordhash — вне скоупа (границы задания), не трогал.

## Рекомендации лиду

1. Перед деплоем — ручной прогон `66_events_daily.sql` на прод-дампе (идемпотентно) и один тик джоба на копии с реальным объёмом окна (порядок 02:30 < 03:00 уже в коде; SC-005 покрыт порядком и тестом).
2. Решение о `tbl_events_daily` в SyncTarget — за владельцем (отдельно; в SyncRegistry не добавлял).
3. UI-вкладка «тренды» (чтение `tbl_events_daily WHERE day BETWEEN ? AND ?` по индексу) — отдельная спека; knowledge (store-stats) уже указывает будущего потребителя — контракт вкладок (таймаут 15s, поколение запросов, allSettled) переиспользуется без изменений.
4. После merge: 4 шага Plane-workflow (add-comment с этим report.md → mark-review → close владельцем) — по AGENTS.md Tier-1; claim уже сделан лидом, повторно не claim'ил.
5. P4 backfill — см. выше (отдельная задача, основа готова: тот же upsert идемпотентен для повторного запуска заливки).