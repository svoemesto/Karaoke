# Quickstart (Phase 1): проверка акции end-to-end

Практическое руководство проверки — без полных тел кода (детали: [contracts/](contracts/),
[data-model.md](data-model.md)).

## Предусловия

- Ветка `823-new-year-promo`, Claim KARAOKE-489 выполнен ( Plane workflow).
- Сборочное окружение: `GRADLE_USER_HOME="${GRADLE_USER_HOME:-<repo-root>/.gradle}"`,
  `DOCKER_CONFIG="${DOCKER_CONFIG:-<repo-root>/.docker}"` (AGENTS.md Pass 372/373).
- Для живых проверок — локальный контейнер karaoke-web через `deploy/do.sh`
  (НЕ `docker restart`; очередь заданий — Pass 380).

## 1. Обязательная проверка после изменения (AGENTS.md Pass 239+245)

```bash
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")/.gradle}"
./gradlew :karaoke-app:compileKotlin :karaoke-web:compileKotlin --parallel
./gradlew :karaoke-web:ktlintCheck
cd webvue3 && npm run lint && npm run build && npm run format:check && cd ..
cd karaoke-public && npm run lint && npm run build && npm run format:check && cd ..
./gradlew :karaoke-web:bootJar --parallel   # + :karaoke-app:bootJar на nsa-i9
cd deploy && bash do.sh build_webvue3 && bash do.sh build_public && cd ..
```

Ожидаемый результат: все зелёные; ни одного нового ktlint/ESLint-нарушения.

## 2. Тесты по FR/SC (юнит, karaoke-web)

```bash
./gradlew :karaoke-web:test --tests '*CatalogFreeAccess*' --tests '*PriceServicePromoPeriod*' --tests '*PlayerAccessService*' --tests '*PublicPlayerControllerAccess*'
```

Ключевые сценарии (contracts/player-access-gates.md, contracts/promo-rule-bridge.md):
- US1/FR-001: активный флаг → анониму canWatch=true на premium-only;
- US1/FR-002: canExport=false у анонима, playerfile → 403;
- US1/FR-003 + Edge: флаг истёк/пусто/битый → fail-safe false, обычные правила;
- US2/SC-002: идемпотентность скрипта — проверка на локальной БД (два прогона bonus_484.sql:
  второй no-op) — manual/локально, прод не трогается;
- US3/FR-008-009: ветка PROMO_PERIOD_PERCENT — в окне/вне окна/не первая покупка.

## 3. Миграция и флаг (локально)

```bash
psql "$LOCAL_DB" -f deploy/karaoke-db/65_free_access_until.sql
# включить акцию локально:
psql "$LOCAL_DB" -c "UPDATE tbl_public_settings SET value='2027-01-12T23:59:00' WHERE key='freeAccessUntil'"
# выключить (kill-switch):
psql "$LOCAL_DB" -c "UPDATE tbl_public_settings SET value='' WHERE key='freeAccessUntil'"
```

Ожидаемый результат: до установки даты — обычные правила; после — бесплатный доступ;
после очистки — немедленно обычные правила (без кеша, R2).

## 4. Живая проверка на локальном контейнере

1. Пересобрать и запустить karaoke-web через `deploy/do.sh` (согласие/очередь — Pass 380).
2. Аноним: `GET /api/public/player/<premium-only-id>/access` → `canWatch=true`,
   `canExport=false`, token есть.
3. Списки/поиск: `POST /api/public/player/readiness?ids=...` → `watchable=true`.
4. Стемы: `GET .../stems?token=...` → байты отдаются (evaluate.full, reason=REASON_CATALOG_FREE
   в журнале infra.player.access).
5. Экспорт: playerfile без премиума → 403 premium_required (FR-002/SC-008).
6. SKIP-песня при активном флаге → отказ (BR-022 не обходится).

## 5. Скрипт начисления (локальная БД, manual)

```bash
psql "$LOCAL_DB" -f specs/823-new-year-promo/scripts/bonus_484.sql   # прогон 1
psql "$LOCAL_DB" -f specs/823-new-year-promo/scripts/bonus_484.sql   # прогон 2 — no-op
psql "$LOCAL_DB" -c "SELECT count(*) FROM tbl_subscriptions WHERE order_id='bonus-484'"
```

Ожидаемый результат: прогон 1 — маркеры для активных подписчиков, `site_premium_until`
+12 дней от GREATEST-базы; прогон 2 — 0 изменений (SC-002); автопродление
(SubscriptionRenewalScheduler) не затронут (FR-006/SC-003).

## 6. Промо-правило (админка)

1. webvue3 → Акции → создать правило: type=PROMO_PERIOD_PERCENT, appliesTo=SITE,
   validFrom=2027-01-13T00:00, validTo=<конец моста>, paramsJson из
   contracts/promo-rule-bridge.md.
2. Пользователь с `created_at` в окне акции, первая покупка после 13.01 →
   цена −30% (`promoApplied` = имя правила); вне окна / не первая → обычная цена.

## 7. Анонс и метрики

- Новость в админке (категория feature/air, черновик answer-486) → видна в
  LatestNewsSection на главной и в /news (FR-010/SC-007).
- Метрики: `specs/823-new-year-promo/metrics.sql` — запросы answer-488; выполняется
  после окончания акции (решение лида), новые счётчики не заводятся (FR-011).