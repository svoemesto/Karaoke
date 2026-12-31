# Implementation Plan: Новогодняя акция — бесплатный доступ всей коллекции до 12 января

**Branch**: `823-new-year-promo` | **Date**: 2026-12-31 | **Spec**: [spec.md](spec.md)

**Input**: Feature specification from `specs/823-new-year-promo/spec.md` (Issue KARAOKE-489, карта KARAOKE-482, решения 483/484/485/486/488).

## Summary

Акция реализует три механики, все — на существующей инфраструктуре проекта (никаких новых таблиц/эндпоинтов, кроме маркерных строк начисления):

1. **Глобальный флаг бесплатного прослушивания** (FR-001…FR-004): ключ `freeAccessUntil` в `tbl_public_settings` (ISO-8601, Europe/Moscow; пусто = выключено). Чтение через новый хелпер `CatalogFreeAccess` (karaoke-web) с fail-safe по образцу News kill-switch (`News.kt:489-512`). OR-вставка ровно в три точки дисъюнкции доступа: `PublicPlayerController.access():174`, `PublicPlayerController.readiness():269`, `PlayerAccessService.evaluate():130-133` (+ новая причина `REASON_CATALOG_FREE` в журнал `infra.player.access`). Экспорт, `canExport`, `scope=SONG`, `isEffectivePremium`, SKIP-гейт — НЕ трогаются.
2. **Одноразовое начисление +12 дней** (FR-005…FR-007): SQL-скрипт по прод-БД с идемпотентным маркером `order_id='bonus-484'` в `tbl_subscriptions` (строки-маркеры `status='CANCELED'`, НЕ PAID — avoids ловушку `latest` в `SubscriptionRenewalScheduler.tryRenew`). Начисление — `GREATEST(COALESCE(site_premium_until, now()), now()) + INTERVAL '12 days'` только для пользователей с активной подпиской на момент старта. fulfillPaid-путь сознательно НЕ используется.
3. **Мост 30% после акции** (FR-008, FR-009): новый тип промо-правила `PromoRule.TYPE_PROMO_PERIOD_PERCENT` с params `{registeredFrom, registeredTo, percent, firstPurchaseOnly}` — скидка применяется, если `SiteUser.createdAt` в окне регистрации акции и это первая покупка; окно покупки задаётся штатными `validFrom/validTo` правила. Админ-опция типа добавляется в `PromotionsTable.vue`.
4. **Анонс и метрики — ноль кода** (FR-010, FR-011): запись новости в админке (черновики текстов — answer-486); метрики — SQL-запросы по существующим таблицам (answer-488), артефакт `specs/823-new-year-promo/metrics.sql`.

## Technical Context

**Language/Version**: Kotlin (Gradle multi-module: `karaoke-app` + `karaoke-web`), JDK 17 target (runtime — eclipse-temurin JRE в Docker); frontend Vue 3 + Vite, Node 22 (`webvue3`, `karaoke-public`).

**Primary Dependencies**: Spring Boot (karaoke-web), сырой JDBC через `KaraokeConnection` (`WORKING_DATABASE`, `Connection.local()/remote()`) — Principle II, JPA/Hibernate запрещены (`tools/check-no-jpa-imports.sh`). Jackson ObjectMapper (paramsJson в `PriceService`).

**Storage**: PostgreSQL — `tbl_public_settings` (key/value настройки прод-сервера), `tbl_subscriptions`, `tbl_site_users`, `tbl_promo_rules`, `tbl_news`, `tbl_events`. Миграция нового ключа — `deploy/karaoke-db/65_free_access_until.sql` (следующий свободный номер после `64_yandex_music_album_meta.sql`).

**Testing**: JUnit 5 в `karaoke-web/src/test` (существующие: `PublicPlayerControllerAccessTest`, `PlayerAccessServiceTest`, `PlayerAccessServiceTest`, `PriceServiceOrdinalLockTest`, `PublicCartCheckoutOrderTest`); для JS-утилит — `node --test` (прецедент `karaoke-public/src/utils/__tests__/`). Интеграционные тесты karaoke-app в CI не полагаются (constitution § Рабочий процесс).

**Target Platform**: прод-сервер (Docker: karaoke-web, karaoke-public, PostgreSQL); admin-машина `nsa-i9` для сборки.

**Project Type**: web-service (public API + SPA) + admin SPA.

**Performance Goals**: хелпер `CatalogFreeAccess` — один tiny indexed-запрос на решение о доступе; без кеша в первой итерации (kill-switch должен действовать немедленно; при инцидентах — мониторинг, решение спеки «лимиты не вводятся»). Кеш TTL — отложенная оптимизация (прецедент spec 249-public-settings-cache), не в скоупе.

**Constraints**: Pass 239+245 (compileKotlin karaoke-app+karaoke-web, ktlintCheck, npm lint+build webvue3/karaoke-public, bootJar, docker build через `deploy/do.sh build_*` с `DOCKER_CONFIG`); gradle с `GRADLE_USER_HOME`; git-коммиты/merge — НЕ делать (решение лида); docker restart — запрещён; секреты не читать/не коммитить.

**Scale/Scope**: ~300 подписчиков (раньше ~3 платящих/мес слушали premium); батч-readiness на список песен; правки в 4 Kotlin-файлах + 1 Vue-компонент + 1 SQL-миграция + 1 SQL-скрипт + tests + knowledge/.

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

| Principle | Статус | Обоснование |
|---|---|---|
| I. Self-contained автопайплайн | ✅ | Акция не трогает ProcessBuilder/ML-пайплайн. |
| II. Сырой JDBC | ✅ | Все чтения/записи — через `KaraokeConnection`/prepareStatement; ни одного JPA-импорта (guard `check-no-jpa-imports.sh`). |
| III. SyncRegistry | ✅ (условно) | Прямой UPDATE `tbl_site_users` поддержан триггером `update_tbl_site_users_recordhash` (answer-484 §а); SyncRegistry-сущности не меняются. |
| IV. Async-очередь | ✅ | Не затрагивается. |
| V. Два фронта | ✅ | `webvue3` (админ: publicsettings, promotions) и `karaoke-public` (публичный сайт) не смешиваются; правки фронта минимальны (только опция типа промо в админке). |
| VI. Code Standards | ✅ | KDoc + `@see knowledge/product/features/new-year-promo.md` на публичном хелпере `CatalogFreeAccess` (FR-006); ktlint/ESLint baseline (FR-007); per-feature документ создаётся в том же PR (FR-009). |
| VII. Cross-Machine | ✅ | Локальные AI-конфиги не трогаются. |
| VIII. Секреты | ✅ | Новый ключ `freeAccessUntil` — не секрет, не в SECRET_KEYS; SQL-скрипт не содержит секретов; `.env` не читается. |
| IX. Knowledge-first | ✅ | Pre-flight выполнен и зафиксирован в spec.md § Knowledge References (5 grep-запросов, домены monetization/publishing/identity/karaoke-web/processing/stats); codegraph использован ПОСЛЕ pre-flight. |
| IX.3 Subagent isolation | ✅ | Один субагент, одна ветка `823-new-year-promo`, worktree не требуется (нет параллельных PR-веток). |

**Gate: PASS** — нарушений нет, Complexity Tracking пуст.

**Post-Phase-1 re-check**: дизайн (хелпер + OR-точки + скрипт + PromoRule-тип) не вводит новых принципов-нарушений; все артефакты соответствующих доменов (`knowledge/domains/monetization`, `karaoke-web`, `identity`) обновляются по `.ssot-map.yml` (FR-009 / Knowledge SSoT gate).

## Project Structure

### Documentation (this feature)

```text
specs/823-new-year-promo/
├── spec.md              # контракт (создан на specify)
├── plan.md              # этот файл
├── research.md          # Phase 0
├── data-model.md        # Phase 1
├── quickstart.md        # Phase 1
├── contracts/           # Phase 1
│   ├── public-settings-flag.md
│   ├── player-access-gates.md
│   ├── bonus-script.md
│   └── promo-rule-bridge.md
├── metrics.sql          # SQL-метрики акции (FR-011, answer-488)
├── scripts/
│   └── bonus_484.sql    # одноразовое начисление +12 дней (FR-005)
├── tasks.md             # Phase 2 (speckit-tasks)
└── report.md            # отчёт после implement
```

### Source Code (repository root)

```text
karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/
├── services/
│   ├── CatalogFreeAccess.kt        # НОВЫЙ: чтение freeAccessUntil, fail-safe
│   ├── PlayerAccessService.kt      # OR в evaluate():130-133 + REASON_CATALOG_FREE
│   └── PriceService.kt             # новый тип TYPE_PROMO_PERIOD_PERCENT в discountPercentFor()
└── controllers/
    └── PublicPlayerController.kt   # OR в access():174 и readiness():269

karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/
└── model/
    └── PromoRule.kt                # константа TYPE_PROMO_PERIOD_PERCENT

karaoke-web/src/test/kotlin/com/svoemesto/karaokeweb/
├── services/
│   ├── CatalogFreeAccessTest.kt    # НОВЫЙ: парсинг/fail-safe/границы
│   └── PriceServicePromoPeriodTest.kt  # НОВЫЙ: ветка нового типа
└── controllers/
    └── PublicPlayerControllerAccessTest.kt  # доп. сценарии акции

webvue3/src/components/Promotions/
└── PromotionsTable.vue             # опция нового типа (2 select'а + help-текст)

deploy/karaoke-db/
└── 65_free_access_until.sql        # НОВАЯ миграция: ключ по умолчанию пустой

knowledge/
├── domains/karaoke-web/components/public-controllers*.md  # гейт + хелпер
├── domains/monetization/domain.md                          # новый тип PromoRule
└── product/features/new-year-promo.md                      # НОВЫЙ per-feature doc (FR-009)
```

**Structure Decision**: правки в существующую multi-module структуру (karaoke-app модель + karaoke-web сервисы/контроллеры + webvue3 админ). Новых модулей, таблиц и эндпоинтов не создаётся; новые файлы — только хелпер, миграция, скрипт начисления, tests и документация.

## Complexity Tracking

> Violations: none — таблица пуста (Constitution Check PASS до и после Phase 1).