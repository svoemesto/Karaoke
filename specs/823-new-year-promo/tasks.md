# Tasks: Новогодняя акция — бесплатный доступ всей коллекции до 12 января

**Input**: Design documents from `specs/823-new-year-promo/` (plan.md, spec.md, research.md, data-model.md, contracts/, quickstart.md)

**Prerequisites**: plan.md ✅, spec.md ✅, research.md ✅, data-model.md ✅, contracts/ ✅, quickstart.md ✅

**Tests**: Включены — спека содержит Acceptance Scenarios по каждому US, лид требует tests по FR/SC.

**Organization**: задачи сгруппированы по user stories; порядок фаз задан лидом (ревью плана PASS): миграция 65 → CatalogFreeAccess + тесты → OR в 3 точки гейта + тесты → PromoRule-тип + PriceService + админ + тесты → скрипты → knowledge SSoT → обязательная проверка Pass 239+245.

**Git**: коммиты/push/merge НЕ выполняются (решение лида после ревью). Все проверки — локальные, без docker restart, gradle с `GRADLE_USER_HOME`, docker build только через `deploy/do.sh build_*` с `DOCKER_CONFIG`.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: можно выполнять параллельно (разные файлы, нет зависимости от незавершённых задач)
- **[Story]**: US1…US5 из spec.md
- Точные пути файлов указаны в каждой задаче

---

## Phase 1: Setup (Shared Infrastructure)

**Purpose**: подготовка исполняемого контекста (выполняется один раз, до кода).

- [X] T001 [P] Подтвердить состояние: ветка `823-new-year-promo` активна, KARAOKE-489 claimed (Plane workflow шаг 1 выполнен 2026-12-31; повторная проверка `./tools/tracker.sh get-issue 489`)
- [X] T002 [P] Считать `.ssot-map.yml` и определить затронутые правила knowledge/ (караоке-web контроллеры/сервисы, monetization PromoRule) — вход для T017-T019

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: хелпер флага акции — общий prerequisite для US1 (все три точки гейта вызывают его).

**⚠️ CRITICAL**: без T003-T004 US1 не начинается.

- [X] T003 [US1] Создать миграцию `deploy/karaoke-db/65_free_access_until.sql`: INSERT ключа `freeAccessUntil` в `tbl_public_settings` с пустым значением по умолчанию, идемпотентно (style `07_public_settings.sql`; номер 65 свободен — проверено: последний 64_yandex_music_album_meta.sql). Контракт: contracts/public-settings-flag.md
- [X] T004 [P] [US1] Написать тест `karaoke-web/src/test/kotlin/com/svoemesto/karaokeweb/services/CatalogFreeAccessTest.kt`: парсинг ISO-8601 Europe/Moscow; граница (до freeAccessUntil — true, в момент/после — false); пусто/отсутствие/битая дата/ошибка БД → false (fail-safe). Тесты пишутся ПЕРВЫМИ и падают до реализации T005
- [X] T005 [US1] Реализовать хелпер `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/services/CatalogFreeAccess.kt`: `isActiveNow(database): Boolean` — prepareStatement `SELECT value FROM tbl_public_settings WHERE key='freeAccessUntil'` через `database.getConnection()`, `use {}`; парсинг Europe/Moscow; fail-safe → false + AppLog.warn (образец `News.isNewsAutoPublishKillSwitchActive`, News.kt:489-512; category infra.player.access, code FREE-ACCESS-001, reason=cause/text, без стектрейса — BR/KARAOKE-730). KDoc + `@see knowledge/product/features/new-year-promo.md` (FR-006). БЕЗ кеша (research.md R2). Зависит: T004 (контракт тестов)

**Checkpoint**: Foundation ready — хелпер и миграция готовы, US1 стартует.

---

## Phase 3: User Story 1 — Бесплатное прослушивание всей коллекции для всех (Priority: P1) 🎯 MVP

**Goal**: в период акции (до 2027-01-12 23:59 МСК) вся коллекция, включая premium-only/exclusive, доступна на прослушивание всем (анонимы и зарегистрированные); экспорт остаётся только у подписчиков (FR-001…FR-004).

**Independent Test**: анонимный посетитель открывает premium-only песню в период акции — canWatch=true, плеер работает, token выдаётся; экспорт — 403; вне периода/при пустом флаге — обычные правила (quickstart.md §2-4).

### Tests for User Story 1

- [X] T006 [P] [US1] Расширить `karaoke-web/src/test/kotlin/com/svoemesto/karaokeweb/controllers/PublicPlayerControllerAccessTest.kt`: сценарии contracts/player-access-gates.md — активный флаг + аноним на premium-only (canWatch=true, canExport=false, token=direct); readiness watchable=true; флаг пуст/бит → fail-safe обычные правила; SKIP-песня при активном флаге → отказ (BR-022 не обходится)
- [X] T007 [P] [US1] Расширить `karaoke-web/src/test/kotlin/com/svoemesto/karaokeweb/services/PlayerAccessServiceTest.kt`: evaluate.full=true с reason=REASON_CATALOG_FREE при активном флаге; после даты — полный доступ не выдаётся (симметрично ответ-483); SKIP-гейт выше окна

### Implementation for User Story 1

- [X] T008 [US1] OR-вставка в `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/controllers/PublicPlayerController.kt`: access() строка 174 — `(song.isFreelyAvailableNow || catalogFreeActive || premium || subscribed || shareGuest)`; readiness() строка 269 — то же в `watchable`. `catalogFreeActive = CatalogFreeAccess.isActiveNow(WORKING_DATABASE)` вычисляется один раз на запрос. Форма ответов не меняется. canExport (строка 175) НЕ трогается. Зависит: T005
- [X] T009 [US1] OR-вставка в `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/services/PlayerAccessService.kt`: evaluate() строки 130-133 — `ownRights = freelyAvailable || catalogFreeActive || premium || subscribed`; новая константа `REASON_CATALOG_FREE` (рядом с REASON_SONG_PUBLIC/REASON_PREMIUM/REASON_SUBSCRIPTION, строки 44-55) + ветка в when причин (:136-141). SKIP-гейт (:105-127) и демо-ветка не меняются. Зависит: T005
- [X] T010 [US1] Проверить, что экспортные пути НЕ изменены: access:175, playerdata (~:489), playerfile (~:519-535, живая premiumLive-проверка) — diff-контроль по contracts/player-access-gates.md § «НЕ меняются»

**Checkpoint**: US1 полностью функциональна и тестируется независимо (MVP).

---

## Phase 4: User Story 2 — +12 бонусных дней имеющимся подписчикам (Priority: P2)

**Goal**: одноразовое начисление +12 дней к `site_premium_until` всем активным на момент старта подписчикам; идемпотентно; автопродление не ломается (FR-005…FR-007).

**Independent Test**: прогон скрипта на локальной БД: `site_premium_until` +12 дней от GREATEST-базы у активных; повторный прогон — no-op (0 строк, dates не изменились); строки продления/auto_renew не тронуты (quickstart.md §5).

### Implementation for User Story 2

- [X] T011 [US2] Создать скрипт `specs/823-new-year-promo/scripts/bonus_484.sql` по contracts/bonus-script.md: (1) структурный guard FR-007 ДО транзакции — RAISE EXCEPTION 'campaign already executed' при маркере завершения `bonus484Completed='true'` в `tbl_public_settings` ИЛИ при истёкшем окне `freeAccessUntil ≤ now`; (2) единая транзакция BEGIN/COMMIT; CTE `ins` = INSERT маркеров (`scope='SITE'`, `status='CANCELED'`, `order_id='bonus-484'`, `promo_applied='NEW_YEAR_484'`, period_days=12, цены 0, auto_renew=false, tariff_id NULL) с фильтрами `site_premium_until IS NOT NULL AND > now()` + NOT EXISTS маркера, `RETURNING site_user_id`; UPDATE `tbl_site_users` только по recently-inserted id с `GREATEST(COALESCE(site_premium_until, now()), now()) + INTERVAL '12 days'`; (3) маркер завершения `bonus484Completed='true'` в той же транзакции (ON CONFLICT DO NOTHING). fulfillPaid-путь НЕ используется (ловушка tryRenew/latest). Заголовок: одноразовый, запуск ОДИН раз на прод по решению лида/владельца (конституция § Ограничения — прямой DML к проду требует согласия; агент прогон на проде НЕ делает)
- [X] T012 [US2] Локальная верификация идемпотентности на ДВУХ уровнях: (а) два прогона `bonus_484.sql` на локальной БД (psql) — второй прогон после успешного → RAISE EXCEPTION 'campaign already executed' (guard, маркер bonus484Completed); (б) уровень NOT EXISTS-маркеров — прогон при отсутствующем маркере завершения и пустом окне не задваивает dates уже начисливших; прогон при истёкшем freeAccessUntil → EXCEPTION «campaign window already passed»; контроль count маркеров = число активных подписчиков; manual-результат фиксируется в report.md. Зависит: T011
- [X] T013 [P] [US5] Создать `specs/823-new-year-promo/metrics.sql` (FR-011, answer-488): запросы — регистрации (`tbl_site_users.created_at` в границах), начисления (count `order_id='bonus-484'`), прослушивания (`tbl_events` event_type='player' + join tbl_songs premium/exclusive), трафик главной (callRest/main), продажи PAID + promoApplied после 2027-01-13, конверсия рег→покупка; границы периода параметризованы; новых EventType не заводятся

**Checkpoint**: US2 готова к запуску (скрипт + метрики); независима от US1.

---

## Phase 5: User Story 3 — Мост после акции: 30% скидка для зарегистрированных в период акции (Priority: P3)

**Goal**: скидка 30% на первый период подписки для пользователей, зарегистрированных в период акции, в окне промо после 13 января (FR-008, FR-009).

**Independent Test**: пользователь с created_at в окне акции оформляет первую подписку после 13.01 (в окне validFrom/validTo) — цена −30%, promoApplied=имя правила; вне окна регистрации / не первая покупка / после validTo — обычная цена (quickstart.md §6).

### Tests for User Story 3

- [X] T014 [P] [US3] Написать тест `karaoke-web/src/test/kotlin/com/svoemesto/karaokeweb/services/PriceServicePromoPeriodTest.kt`: ветка TYPE_PROMO_PERIOD_PERCENT — в окне регистрации + первая покупка → 30%; вне окна → 0; firstPurchaseOnly + countPaid>0 → 0; правило вне validFrom/validTo не активно (isCurrentlyActive); personalDiscount суммируется поверх штатно. Тесты ПЕРВЫЕ, падают до T015

### Implementation for User Story 3

- [X] T015 [US3] Добавить константу `TYPE_PROMO_PERIOD_PERCENT = "PROMO_PERIOD_PERCENT"` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/PromoRule.kt` (companion object, рядом с существующими TYPE_*; KDoc-комментарий по образцу остальных). Зависит: T014 (контракт)
- [X] T016 [US3] Новая ветка в `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/services/PriceService.kt` `discountPercentFor()` (:204-250): params `registeredFrom/registeredTo/percent/firstPurchaseOnly`; условие `user.createdAt` ∈ [registeredFrom, registeredTo] (Europe/Moscow, парсинг ISO-8601) И (firstPurchaseOnly → `Subscription.countPaid(user.id, tariff.scope, ...) == 0`) → percent, иначе 0.0. Окно покупки проверяется штатно loadActive/isCurrentlyActive. Ordinal-lock BR-005 не нарушается. Зависит: T015
- [X] T017 [US3] Добавить опцию типа в `webvue3/src/components/Promotions/PromotionsTable.vue`: `<option value="PROMO_PERIOD_PERCENT">` в оба select'а (~:37-39 и ~:75-77) + help-строка с примером paramsJson (по образцу help для NEW_USER_PERCENT/HAPPY_HOUR). CRUD штатный (`/api/promorules/*`, Promotions/store.js — не менять)

**Checkpoint**: US3 готова; правило создаётся админом (validFrom=2027-01-13T00:00 МСК, validTo=<конец моста> — решение владельца при создании; предложение 2027-01-31 23:59 МСК; registeredFrom — по факту старта акции). Фиксируется в report.md как открытый вопрос владельца.

---

## Phase 6: User Story 4 — Анонс акции (Priority: P4)

**Goal**: анонс через новости сайта — админ-действие, ноль кода (FR-010, answer-486).

**Independent Test**: запись новости появляется в LatestNewsSection на главной и в /news.

- [X] T018 [US4] Зафиксировать в `specs/823-new-year-promo/report.md` админ-инструкцию: категория `feature`/`air`, заголовок/тело по черновику answer-486, публикация TG/VK — вручную владельцем; кода не требуется (отдельный баннер-компонент НЕ делается — решение KARAOKE-486)

---

## Phase 7: User Story 5 — Метрики акции (Priority: P5)

**Goal**: SQL-отчёты по существующим таблицам, ноль кода (FR-011, answer-488).

**Independent Test**: отчёт собирает числа по specified запросам и сравнивает с baseline (30 дней до старта).

- Cross-ref: метрики покрываются артефактом T013 (`specs/823-new-year-promo/metrics.sql`, создан в Phase 4); выполнение запросов — после окончания акции, решение лида. Отдельной задачи кода у US5 нет.

---

## Phase 8: Polish & Cross-Cutting Concerns (Knowledge SSoT + проверки)

**Purpose**: синхронизация knowledge/ (Knowledge SSoT gate, .ssot-map.yml) и обязательная проверка Pass 239+245.

- [X] T019 [P] Обновить `knowledge/domains/karaoke-web/components/public-controllers*.md`: новые точки гейта (catalogFreeActive в access/readiness/evaluate, REASON_CATALOG_FREE) + хелпер CatalogFreeAccess; проверить правило .ssot-map.yml для контроллеров/сервисов karaoke-web
- [X] T020 [P] Обновить `knowledge/domains/monetization/domain.md`: новый тип PromoRule TYPE_PROMO_PERIOD_PERCENT (params, firstPurchaseOnly) + бонусная механика (маркер bonus-484, GREATEST-база, почему не fulfillPaid)
- [X] T021 Создать per-feature документ `knowledge/product/features/new-year-promo.md` (FR-009): флаг freeAccessUntil, скрипт начисления, промо-мост, границы, kill-switch; @see-ссылка из KDoc хелпера
- [X] T022 [P] Прогнать структурные проверки knowledge: `tools/check-ssot-impact.py`, `tools/check-knowledge-structure.sh`, `tools/lint-knowledge.py` — ноль новых violations (baseline не нарушать)
- [X] T023 Обязательная проверка Pass 239+245 (AGENTS.md), с `GRADLE_USER_HOME="${GRADLE_USER_HOME:-<repo-root>/.gradle}"`:
  1. `./gradlew :karaoke-app:compileKotlin :karaoke-web:compileKotlin --parallel`
  2. `./gradlew :karaoke-web:ktlintCheck`
  3. `./gradlew :karaoke-web:test --tests '*CatalogFreeAccess*' --tests '*PriceServicePromoPeriod*' --tests '*PlayerAccessService*' --tests '*PublicPlayerControllerAccess*'`
  4. `cd webvue3 && npm run lint && npm run build && npm run format:check`; `cd karaoke-public && npm run lint && npm run build && npm run format:check`
  5. `./gradlew :karaoke-web:bootJar --parallel` (+ `:karaoke-app:bootJar` на nsa-i9)
  6. `cd deploy && DOCKER_CONFIG="${DOCKER_CONFIG:-<repo-root>/.docker}" bash do.sh build_webvue3 && bash do.sh build_public`
  7. Периметр FR-004 (F5): grep-проверка, что ключ `freeAccessUntil` НЕ добавлен в PUBLIC_KEYS/SECRET_KEYS (`karaoke-web/.../controllers/PublicSettingsWebController.kt:396,405`) и редактируется только через `/publicsettings` (setProperty, X-Internal-Secret); результат — в report.md
  БЕЗ docker restart/stop/start; БЕЗ коммита
- [X] T024 Написать `specs/823-new-year-promo/report.md`: изменённые файлы, результаты всех проверок, открытые вопросы (validTo моста, registeredFrom по факту старта, прогон bonus_484.sql на проде — решение лида/владельца), что осталось (коммит/PR/merge — решение лида)

---

## Dependencies & Execution Order

### Phase Dependencies

- **Phase 1 (Setup)**: без зависимостей — старт сразу.
- **Phase 2 (Foundational)**: T003 миграция ∥ T004 тесты; T005 хелпер ← T004. BLOCKS US1.
- **Phase 3 (US1)**: T008/T009 ← T005; T006/T007 (тесты) [P] — пишутся до/параллельно правкам, фиксируют контракт; T010 diff-контроль ← T008+T009.
- **Phase 4 (US2)**: T011 скрипт → T012 локальная верификация; T013 metrics.sql [P] — независим. US2 не зависит от US1.
- **Phase 5 (US3)**: T014 тесты → T015 константа → T016 ветка PriceService; T017 админ-UI [P]. US3 не зависит от US1/US2.
- **Phase 6 (US4)**: T018 — админ-инструкция в отчёте, ноль кода.
- **Phase 8 (Polish)**: T019/T020/T021 [P] между собой; T022 ← T019-T021; T023 ← все код-задачи (T003-T017); T024 ← T022+T023.

### User Story Dependencies

- **US1 (P1)**: после Phase 2 (хелпер + миграция). Independently testable — MVP.
- **US2 (P2)**: независима от US1 (SQL-скрипт, не код-путь fulfilled).
- **US3 (P3)**: независима от US1/US2 (PriceService/PromoRule — другой контур).
- **US4 (P4)**: ноль кода; **US5 (P5)**: metrics.sql (T013).

### Parallel Opportunities

- T001 ∥ T002 (Setup).
- T003 ∥ T004 (Foundational: разные файлы).
- T006 ∥ T007 (разные тест-файлы); T008 ∥ T009 (разные файлы контроллер/сервис — но оба ← T005).
- T013 ∥ T011 (metrics.sql ∥ bonus-скрипт).
- T014 ∥ T017 (тест ∥ админ-UI); T019 ∥ T020 ∥ T021 (разные knowledge-файлы).
- US2 и US3 выполняемы параллельно US1 (разные файлы/контуры).

### Parallel Example: User Story 1

```bash
# Тесты US1 параллельно (после хелпера T005):
Task: "PublicPlayerControllerAccessTest — сценарии акции" (T006)
Task: "PlayerAccessServiceTest — REASON_CATALOG_FREE" (T007)
# Правки гейта (разные файлы, оба зависят от T005):
Task: "PublicPlayerController.kt — OR в access():174 и readiness():269" (T008)
Task: "PlayerAccessService.kt — OR в evaluate():130-133 + REASON_CATALOG_FREE" (T009)
```

---

## Implementation Strategy

### MVP First (User Story 1 Only)

1. Phase 1 Setup → Phase 2 Foundational (T003-T005) — CRITICAL.
2. Phase 3 US1 (T006-T010).
3. **STOP and VALIDATE**: независимая проверка US1 (юнит-тесты + quickstart §2-4).
4. Далее US2/US3/US4/US5 инкрементивно — каждый adds value без поломки предыдущих.

### Incremental Delivery

1. Setup + Foundational → foundation ready.
2. US1 → MVP (бесплатный доступ) → проверка.
3. US2 (бонус) → проверка на локальной БД.
4. US3 (мост 30%) → проверка цен.
5. US4/US5 (анонс/метрики) — админ/SQL, ноль кода.
6. Phase 8: knowledge SSoT + Pass 239+245 + report.md.

---

## Notes

- [P] = разные файлы, без зависимостей от незавершённых задач.
- [Story] label = traceability к spec.md (US1-US5).
- Тесты пишутся ПЕРЕД реализацией в своих фазах и должны падать до правок (TDD-порядок).
- БЕЗ git-коммитов в этом цикле: коммит/PR/merge — решение лида (AGENTS.md Hard Gate Git; merge только через tools/merge-pr.sh).
- БЕЗ docker restart; gradle/npm — по Hard Gates Pass 372-375.
- Прогон bonus_484.sql на прод-БД — НЕ задача implement (прямой DML к проду требует явного согласия пользователя; выполнение решает лид/владелец).
- Открытые вопросы владельца (фиксируются в tasks/report, не блокируют): validTo моста (предложение 2027-01-31 23:59 МСК), registeredFrom = фактический старт акции.
