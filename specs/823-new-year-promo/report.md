# Report: Новогодняя акция — KARAOKE-489 (спека 823-new-year-promo)

**Дата**: 2026-12-31 | **Ветка**: `823-new-year-promo` | **Issue**: KARAOKE-489 (Plane, claimed, In progress)
**Статус implement**: код и проверки выполнены; коммит/PR/merge — решение лида (НЕ выполнялись).

## 1. Изменённые и созданные файлы

### Код (изменены)
- `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/controllers/PublicPlayerController.kt` — OR-вставка `catalogFreeActive` в `access()` (canWatch) и `readiness()` (watchable); seam-параметр конструктора `catalogFreeAccess`. canExport/SKIP-гейт НЕ тронуты (T010 diff-контроль: экспортные пути не изменены).
- `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/services/PlayerAccessService.kt` — OR в `ownRights`, константа `REASON_CATALOG_FREE`, ветка when причин, seam-параметр; SKIP-гейт выше окна (BR-022 не обходится).
- `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/services/PriceService.kt` — ветка `TYPE_PROMO_PERIOD_PERCENT` в `discountPercentFor` (internal), хелперы `registeredInPromoPeriod`/`parseLocalDateTime`/`asBoolean`, шов `paidSubscriptionCount` (internal open — вместо mockStatic, companion-функция `Subscription.countPaid` без `@JvmStatic` mockStatic не перехватывается).
- `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/PromoRule.kt` — константа `TYPE_PROMO_PERIOD_PERCENT`.
- `webvue3/src/components/Promotions/PromotionsTable.vue` — option `PROMO_PERIOD_PERCENT` в оба select'а + help-строка с примером paramsJson; prettier-формат применён.

### Код (созданы)
- `karaoke-web/src/main/kotlin/com/svoemesto/karaokeweb/services/CatalogFreeAccess.kt` — хелпер флага акции: `isActiveNow(database)` (fail-safe: пусто/бито/ошибка → false + AppLog.warn, category `infra.player.access`, codes FREE-ACCESS-001/002), чистый шов `isActiveAt(rawValue, now)` в companion; БЕЗ кеша (kill-switch действует немедленно).
- `karaoke-web/src/test/kotlin/com/svoemesto/karaokeweb/services/CatalogFreeAccessTest.kt` — 9 тестов (границы, fail-safe, чтение через моки JDBC).
- `karaoke-web/src/test/kotlin/com/svoemesto/karaokeweb/services/PriceServicePromoPeriodTest.kt` — 6 тестов ветки промо (окно регистрации, границы включительны, битые params, firstPurchaseOnly через шов, нулевой percent).
- `deploy/karaoke-db/65_free_access_until.sql` — миграция ключа `freeAccessUntil` (идемпотентна, ON CONFLICT).

### Тесты (расширены)
- `PublicPlayerControllerAccessTest.kt` — +4 теста (акция активна: canWatch/canExport/token; акция выкл: демо; readiness watchable; SKIP при активном флаге) + `KaraokeWebTestEnv.init()` (@BeforeAll static — глобалы WORKING_DATABASE читаются гейтами с KARAOKE-489).
- `PlayerAccessServiceTest.kt` — +3 теста (REASON_CATALOG_FREE; выкл — демо; SKIP — song_skipped) + FakeCatalogFreeAccess.
- `PlayerAccessSkipTest.kt` — +`KaraokeWebTestEnv.init()` (регрессия BR-022: evaluate теперь читает флаг).

### Скрипты и метрики (созданы)
- `specs/823-new-year-promo/scripts/bonus_484.sql` — одноразовое начисление +12 дней: структурный guard FR-007 (маркер `bonus484Completed` + истёкшее окно → RAISE EXCEPTION), `\set ON_ERROR_STOP on`, единая транзакция CTE `ins` (маркеры `status='CANCELED'`, `order_id='bonus-484'`, NOT EXISTS) + UPDATE по recently-inserted id + маркер завершения. fulfillPaid НЕ используется.
- `specs/823-new-year-promo/metrics.sql` — 6 метрик answer-488 по существующим таблицам (регистрации, начисления, прослушивания premium/exclusive, трафик главной, продажи со скидкой моста, конверсия рег→покупка); новых EventType не заведено.

### Knowledge / SSoT (обновлены)
- `knowledge/domains/karaoke-web/components/public-controllers.md` — новые точки гейта + REASON_CATALOG_FREE.
- `knowledge/domains/karaoke-web/components/services-overview.md` — CatalogFreeAccess (каталог 26 services, контракт).
- `knowledge/domains/monetization/domain.md` — тип `TYPE_PROMO_PERIOD_PERCENT` + бонус-механика (почему CANCELED-маркеры, GREATEST-база, guard).
- `knowledge/product/features/new-year-promo.md` — per-feature документ (FR-009): флаг, скрипт, промо-мост, инварианты, ловушки; запись в индексе `knowledge/product/README.md` (#25).
- `.ssot-map.yml`: правил для затронутых файлов НЕТ (проверено) — SSoT-gate не срабатывает; per-feature документ выполнен по FR-009.

### Артефакты спеки
- `specs/823-new-year-promo/`: plan.md, research.md, data-model.md, quickstart.md, contracts/ (4), tasks.md (24 задачи, все отмечены [X] кроме T018/T024 — закрыты этим отчётом), analysis.md, scripts/, metrics.sql. spec.md НЕ изменялся (md5 e8be3f3e... тот же).

## 2. Результаты проверок (Pass 239+245, T023)

| Проверка | Результат |
|---|---|
| `:karaoke-app:compileKotlin :karaoke-web:compileKotlin` (GRADLE_USER_HOME) | ✅ BUILD SUCCESSFUL |
| `:karaoke-web:ktlintCheck` | ✅ BUILD SUCCESSFUL (нарушения исправлены: wrapping fake-классов, blank lines, цепочки `.`, trailing newlines) |
| Тесты фичи: CatalogFreeAccess (9) + PriceServicePromoPeriod (6) + PlayerAccessService (15) + PublicPlayerControllerAccess (9) | ✅ 39/39 зелёные |
| Регрессия: PlayerAccessSkipTest + PriceServiceOrdinalLockTest | ✅ зелёные |
| Полный `:karaoke-web:test` | ✅ BUILD SUCCESSFUL |
| `webvue3`: npm run lint / build / format:check | ✅ зелёные (prettier-правка PromotionsTable.vue) |
| `karaoke-public`: npm run lint / build / format:check | ✅ зелёные |
| `:karaoke-web:bootJar` + `:karaoke-app:bootJar` (nsa-i9) | ✅ BUILD SUCCESSFUL |
| `deploy/do.sh build_webvue3` / `build_public` (DOCKER_CONFIG) | ❌ **BLOCKED**: registry-зеркало `sm-karaoke.ru:5443` → 401 Unauthorized (нужны credentials зеркала; секреты агентом НЕ читаются). do.sh: «Сборка упала не по сети — повтор не выполняется». Требуется лид/владелец: credentials DOCKER_CONFIG или пропуск docker-шага (Vite-build и bootJar зелёные). |
| Knowledge: check-knowledge-structure.sh (9/9), lint-knowledge.py, check-feature-doc.sh, check-ssot-impact.py | ✅ все зелёные |
| F5 (периметр FR-004): grep PUBLIC_KEYS/SECRET_KEYS | ✅ `freeAccessUntil` НЕ в PUBLIC_KEYS (`:405`) и НЕ в SECRET_KEYS (`:396`); управление только через `/publicsettings` (setProperty, X-Internal-Secret) |
| T010: экспортные пути | ✅ diff-контроль: canExport (:175), playerdata, playerfile не изменены |
| CJK/опечатки в артефактах и коде | ✅ grep по CJK-диапазону — чисто |

## 3. Локальная верификация bonus_484.sql (T012)

На локальной БД (контейнер `karaoke-db`, trust-доступ, БЕЗ чтения секретов; БД восстановлена к исходному состоянию после верификации):

1. Первый прогон при активном окне (`freeAccessUntil=2027-01-12T23:59:00`): 7 маркеров, 7 пользователей продлены ровно на +12 дней (GREATEST-база) — ✅.
2. Повторный прогон после успешного: `RAISE EXCEPTION 'campaign already executed'` + `\set ON_ERROR_STOP on` → exit≠0, данные не изменены (UPDATE 0) — ✅ (структурный guard FR-007).
3. Прогон при истёкшем окне (`freeAccessUntil=2026-12-30`): `RAISE EXCEPTION 'campaign window already passed'` — ✅.
4. Откат: маркеры/ключи удалены, `site_premium_until` 7 пользователей восстановлен по исходным значениям — БД в исходном состоянии.

Прогон на прод-БД — НЕ выполнялся (решение лида/владельца; constitution § Ограничения: прямой DML к проду требует явного согласия).

## 4. Админ-инструкция (T018, по answer-486)

Код анонса НЕ требуется (решение KARAOKE-486 — отдельный баннер-компонент не делается):

1. **Новость в админке**: категория `feature` или `air`.
   - Заголовок: «🎄 Новогодняя акция: вся коллекция — бесплатно до 12 января!»
   - Тело (черновик answer-486): «С 1 января по 12 января включительно вся коллекция Karaoke доступна на прослушивание бесплатно — для всех, без регистрации и подписки. Premium- и exclusive-песни — тоже. Скачивание и экспорт остаются только у подписчиков. Подписчики, активные на момент старта акции, получают +12 дней к подписке автоматически. Зарегистрировавшимся в период акции — скидка 30% на первый период подписки после 12 января.»
   - Видна в LatestNewsSection на главной и в /news (FR-010/SC-007).
2. **Посты Telegram/VK** — публикует владелец вручную (черновик в answer-486).
3. **День старта акции**: админ проставляет `freeAccessUntil` (webvue3 `/publicsettings`, X-Internal-Secret) = дата окончания (например `2027-01-12T23:59:00`), затем запускает `scripts/bonus_484.sql` на прод-БД ОДИН раз (решение лида/владельца).
4. **Мост 13 января**: в админке «Промоакции» создать правило `PROMO_PERIOD_PERCENT`, appliesTo=SITE, params `{"registeredFrom":"<фактический старт>","registeredTo":"2027-01-12T23:59:59","percent":30,"firstPurchaseOnly":true}`, validFrom=`2027-01-13T00:00`, validTo — решение владельца (предложение 2027-01-31 23:59 МСК).
5. **Метрики**: `metrics.sql` выполняется после окончания акции (решение лида); отчёт 13 января и через 2 недели.

## 5. Открытые вопросы (не блокируют)

1. `validTo` моста — предложение 2027-01-31 23:59 МСК; финальное значение задаёт владелец при создании правила.
2. `registeredFrom` промо-правила = фактический старт акции (решение владельца).
3. Прогон `bonus_484.sql` на прод-БД — решение лида/владельца (скрипт подготовлен и верифицирован локально).
4. Docker build (build_webvue3/build_public) — 401 от registry-зеркала; нужны credentials или решение лида.

## 6. Что осталось (решение лида)

- Коммит/PR/merge — НЕ выполнялись (запрет implement-шага); хук after_implement (tracker-implement-done.sh, optional) — после merge.
- Plane workflow шаги 2-4 (add-comment/mark-review/close) — после merge.
- Прогон bonus_484.sql на проде и проставление freeAccessUntil — в день старта акции, по решению лида/владельца.
## 7. дополнение: деплой на прод, публикация, мост, косметическая правка (2026-12-31)

Фактический ход работ после merge (проверено живьём, секреты не печатались):

1. **Деплой на прод** — `deploy/deploy_web.sh` (build → push registry → sync compose →
   pull + restart прод-`karaoke-web`). Прод — отдельный хост `188.127.240.124` со своей БД;
   контейнеры на nsa-i9 — админ-машина. Образ доставлен (digest `f01b14b2…`), контейнер перезапущен.
2. **Прод-БД** (`10.77.0.2:5433` через WireGuard-туннель): миграция 65 применена,
   `freeAccessUntil = 2027-01-12T23:59:00`; бонус +12 дней зачислен 7 активным подписчикам,
   повторный прогон → `RAISE EXCEPTION 'campaign already executed'` (guard жив); анонс-новость
   id 13986 (первая в ленте, `publish_at` в МСК — конвенция приложения); PromoRule id 1
   «Новогодний мост 30%» (регистрация 31.12.2026–12.01.2027, firstPurchaseOnly, окно
   13.01.2027–31.01.2027 23:59 МСК — `valid_to` подтверждён владельцем).
3. **Живая проверка прода** через `sm-karaoke.ru`: exclusive-песня 22412 анониму
   `canWatch=true, canExport=false` + токен; SKIP-песня 11121 `canWatch=false` (BR-022 не
   обойдён); песня альбома 28046 `canWatch=true`; анонс 13986 первый в `/api/public/news`;
   сайт 200.
4. **Публикация поста** — утверждённая редакция из answer-486: Telegram-канал
   `-1001966453155` (`message_id=29356`), VK-группа `219650490` (`post_id=30089`).
   Токены читались внутри контейнера `karaoke-app`, наружу не печатались.
5. **Косметическая правка каталога** (отдельная ветка/PR): каталожные DTO
   (`SongPublicDto.fromSong`, `ZakromaPublicDto.fromZakroma`, NDJSON-стрим, страница песни)
   выставляют `freelyAvailableNow = индивидуальное окно || флаг акции`; флаг считается один
   раз на запрос в `PublicApiController`. Только отображение (зелёная иконка плеера вместо
   «демо/платно» в Закромах/поиске/альбомах/на главной); прослушивание и без правки открыто
   общим гейтом, экспорт и SKIP-гейт не затрагиваются. Тесты: `PublicApiContractsTest`.
   Feature-документ `knowledge/product/features/new-year-promo.md` обновлён (SSoT).
