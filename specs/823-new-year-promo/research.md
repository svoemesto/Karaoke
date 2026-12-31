# Research (Phase 0): Новогодняя акция — KARAOKE-489

Все NEEDS CLARIFICATION из Technical Context закрыты решениями карты KARAOKE-482
(ответы 483/484/485/486/488) и фактами кода (codegraph-проверка 2026-12-31).

## R1. Форма флага акции

**Decision**: ключ `freeAccessUntil` в `tbl_public_settings` (Postgres key/value),
значение — ISO-8601 дата/время в Europe/Moscow (например `2027-01-12T23:59:00`);
пусто / строка отсутствует = акция выключена.

**Rationale** (answer-483 §б): `tbl_settings` больше не существует (переименована в
`tbl_songs`, миграция 28); `tbl_public_settings` — единственная key/value-таблица
настроек, живущая в Postgres и одинаково доступная через `Connection.local()/remote()`
(её комментарий в `deploy/karaoke-db/07_public_settings.sql` прямо это объясняет).
Прецеденты operational-флагов: `newsAutoPublishKillSwitch` (fail-safe чтение,
`News.kt:489-512`), `yandexSmartCaptcha*`.

**Alternatives considered**:
- `KaraokeProperties` (`/sm-karaoke/system/Karaoke.properties`) — ОТВЕРГНУТО: файл
  существует только на админ-машине, karaoke-web на проде его не читает.
- Новая таблица/новая колонка — ОТВЕРГНУТО: спека запрещает новые таблицы;
  `tbl_public_settings` штатна.
- Отдельный публичный эндпоинт даты — ОТВЕРГНУТО для первой итерации: дата раскрывается
  анонсом в новостях (FR-010); ключ НЕ добавляется в `PUBLIC_KEYS`
  (`PublicSettingsWebController.kt:405`) — публичное раскрытие даты не требуется
  решением спеки.

## R2. Чтение флага: хелпер `CatalogFreeAccess`, fail-safe, без кеша

**Decision**: новый сервис `karaoke-web/.../services/CatalogFreeAccess.kt`:
`isActiveNow(database): Boolean` — читает `SELECT value FROM tbl_public_settings
WHERE key = 'freeAccessUntil'`, парсит ISO-8601 (Europe/Moscow), возвращает
`now < freeAccessUntil`. Ошибка чтения / пустое значение / невалидная дата → `false`
+ SLF4J/AppLog warn (образец: `News.isNewsAutoPublishKillSwitchActive`,
`News.kt:489-512` — fail-safe «акция выключена» безопасен). Таймзона Europe/Moscow —
как в `Song.freeAccessWindowEnd` / `SongStateResolver`.

**Rationale**: правило живёт в ОДНОМ месте — три точки гейта (R3) вызывают один хелпер,
решения не разъезжаются. Без кеша: kill-switch (экстренное выключение флага при
инциденте) должен действовать немедленно; запрос — один tiny indexed-поиск по ключу.
TTL-кеш (прецедент spec 249, `PublicSettingsWebController.getCachedProperty`) —
отложенная оптимизация при нагрузке, в скоуп НЕ входит (спека: «мониторинг вместо
лимитов»).

**Alternatives considered**: правка `Song.isFreelyAvailableNow` — ОТВЕРГНУТО
(answer-483 §а): per-song геттер уходит в `SongPublicDto`/`SongStateResolver` и
исказит текст окна конкретной песни; глобальное окно должно жить на уровне решения
о доступе.

## R3. Точки OR-вставки (ровно три) + что НЕ трогаем

**Decision** (answer-483 §а, проверено codegraph на текущем диске):
1. `PublicPlayerController.access()` — `karaoke-web/.../controllers/PublicPlayerController.kt:174`:
   `canWatch = ready && !contentBlocked && (song.isFreelyAvailableNow || catalogFreeActive || premium || subscribed || shareGuest)`.
2. `PublicPlayerController.readiness()` — там же `:269`:
   `watchable = contentReady && (song!!.isFreelyAvailableNow || catalogFreeActive || premium || id in subscribedIds)`.
3. `PlayerAccessService.evaluate()` — `karaoke-web/.../services/PlayerAccessService.kt:130-133`:
   `ownRights = freelyAvailable || catalogFreeActive || premium || subscribed`,
   плюс новая причина `REASON_CATALOG_FREE` в журнал `infra.player.access`
   (по образцу существующих `REASON_SONG_PUBLIC/REASON_PREMIUM/REASON_SUBSCRIPTION`,
   `PlayerAccessService.kt:44-55`).

**НЕ трогаем** (FR-002/FR-008, answer-483 §в):
- `canExport` во всех трёх местах (access:175, playerdata:489, playerfile:519-535) и
  живая `premiumLive`-проверка — экспорт остаётся только у премиума;
- SKIP-гейт (BR-022, `PlayerAccessService.kt:105-127`) — остаётся ВЫШЕ акционного окна;
- `scope=SONG`-подписки (`Subscription.isSubscribedToSong`, батч `subscribedSongIds`);
- `SiteUser.isEffectivePremium` / `PlayerRightsProvider.isPremium` — источник истины
  премиума не меняется;
- per-song бесплатность (`Song.free`, `freeAfterOnAir`, `FREE_ACCESS_WINDOW_MONTHS`,
  `SongStateResolver`, `SongPublicDto`);
- `PremiumAutoPublishScheduler`.

**Rationale**: без точки 3 флаг протёк бы только в решение, но не в выдачу байт
(стемы/playerdata/playerfile перепроверяются заново в `evaluate()`); после даты токены
перестают давать полный доступ симметрично.

## R4. Скрипт начисления +12 дней — идемпотентная форма (исправление answer-484)

**Decision**: одноразовый SQL-скрипт `specs/823-new-year-promo/scripts/bonus_484.sql`
по прод-БД, ОДИН транзакционный блок вида:

```sql
WITH ins AS (
  INSERT INTO tbl_subscriptions (site_user_id, scope, tariff_id, period_days,
    base_price, discount, final_price, promo_applied, status, auto_renew, order_id, created_at)
  SELECT u.id, 'SITE', NULL, 12, 0, 0, 0, 'NEW_YEAR_484', 'CANCELED', false, 'bonus-484', now()
  FROM tbl_site_users u
  WHERE u.site_premium_until IS NOT NULL AND u.site_premium_until > now()
    AND NOT EXISTS (SELECT 1 FROM tbl_subscriptions s
                    WHERE s.site_user_id = u.id AND s.scope = 'SITE' AND s.order_id = 'bonus-484')
  RETURNING site_user_id
)
UPDATE tbl_site_users t
SET site_premium_until = GREATEST(COALESCE(t.site_premium_until, now()), now()) + INTERVAL '12 days'
FROM ins WHERE t.id = ins.site_user_id;
```

**Rationale**:
- Маркер `order_id='bonus-484'`, `status='CANCELED'` — НЕ PAID-строка: не попадает в
  фильтр `latest` в `SubscriptionRenewalScheduler.tryRenew` (`:166-170`), поэтому
  автопродление пользователя не ломается (КРИТИЧЕСКАЯ ловушка answer-484 §в:
  PAID-строка с `autoRenew=false` молча останавливает штатное автопродление;
  строка с `autoRenew=true` + копия payment_method_id → продление с final_price=0 →
  отказ ЮKassa / вечный retry).
- fulfillPaid-путь НЕ используется: обязана создать/перевести в PAID строку → та же
  ловушка; premium уже выдан через `site_premium_until`.
- Строки продления и `auto_renew`/`yookassa_payment_method_id` существующих подписок
  не меняются (FR-006); Idempotence-Key ЮKassa завязан на строки продления — чужая
  строка ломает reuse-логику (`PaymentOrderReuse.decide`).
- `GREATEST(COALESCE(site_premium_until, now()), now())` — та же формула базы, что в
  `SubscriptionFulfillmentService.applyFulfillment` (`:147-172`): хвост оплаченного
  срока сохраняется.

**Исправление относительно буквального скрипта answer-484 §г**: в варианте «два шага»
(отдельный INSERT маркеров + отдельный UPDATE по EXISTS-маркерам) повторный запуск
СКРИПТА НЕ идемпотентен: шаг 1 блокируется NOT EXISTS, но шаг 2 снова находит маркеры
и продлевает ещё на 12 дней (SC-002 нарушается). Форма «INSERT…RETURNING в CTE +
UPDATE только по recently-inserted id» делает повторный запуск честным no-op:
маркеры не вставляются → UPDATE не находит строк. Идемпотентность FR-005/SC-002
выполнена на уровне скрипта, а не только маркера.

**Структурный guard FR-007 (решение лида, ревью анализа F1, 2026-12-31)**: CTE-форма
no-op для уже начисливших, но поздний прогон (после старта) структурно не блокировал —
новый подписчик акции попадал бы под фильтр `site_premium_until > now()`. Поэтому скрипт
дополняется guard'ом до транзакции: (1) маркер завершения кампании `bonus484Completed='true'`
в `tbl_public_settings` (PK по key; НЕ строка `order_id='bonus-484-complete'` в
tbl_subscriptions — site_user_id имеет FK, sentinel-строка невозможна) → RAISE
EXCEPTION 'campaign already executed'; (2) истёкшее окно `freeAccessUntil ≤ now` →
RAISE EXCEPTION (FR-007: бонус только активным на момент старта). По успешном прогоне
маркер завершения вставляется в той же транзакции. FR-007 закрыт структурно; спека не
менялась.

**Кого захватывает** (answer-484 §д, решение владельца KARAOKE-485): только
`site_premium_until IS NOT NULL AND > now()` — активные на момент старта; истёкшие
(зона грейс-шедулера) — нет; оформившие во время акции — нет (единственный прогон на
старте); sponsr/permanent premium не пересекаются (OR-логика `isEffectivePremium`).

**Alternatives considered**: cron/@Scheduled — ОТВЕРГНУТО (одноразовая операция,
шедулеры без persistence queue); админ-endpoint массового продления — в коде отсутствует
(`SubscriptionsController` только `digest`); fulfillPaid с явным согласием владельца на
остановку автопродления — ОТВЕРГНУТО (требует отдельного решения владельца).

## R5. Скидка 30% — новый тип PromoRule + validFrom/validTo

**Decision**: новый тип `PromoRule.TYPE_PROMO_PERIOD_PERCENT` (константа в
`karaoke-app/.../model/PromoRule.kt`, рядом с существующими TYPE_*), ветка в
`PriceService.discountPercentFor()` (`:204-250`), params:
`{"registeredFrom": "2026-12-31T00:00:00", "registeredTo": "2027-01-12T23:59:59",
"percent": 30, "firstPurchaseOnly": true}`.
Условие: `user.createdAt` в [registeredFrom, registeredTo] И (если firstPurchaseOnly)
`Subscription.countPaid(user.id, tariff.scope, ...) == 0` (первый период, FR-008).
Окно применения — штатные `validFrom/validTo` правила
(`PromoRule.isCurrentlyActive`, `:89-95`): validFrom = 2027-01-13T00:00 МСК,
validTo = дата конца моста (решение владельца при создании правила в админке;
предложение плана — 2027-01-31T23:59 МСК). `appliesTo = 'SITE'`.

**Rationale**: существующие типы не покрывают условие «зарегистрирован В ПЕРИОД акции»
(`NEW_USER_PERCENT` считает возраст от регистрации, `FLAT_PERCENT` — без условий);
новый тип — минимальное расширение штатной механики paramsJson/type/validFrom/validTo,
переиспользование `computePrice`/ordinal-lock (BR-005) и админ-CRUD
(`/api/promorules/*`, `webvue3 Promotions/store.js`). `user.createdAt` уже доступен в
`discountPercentFor` (используется в ветке NEW_USER_PERCENT, `:220`).

**Админ-UI**: `webvue3/src/components/Promotions/PromotionsTable.vue` — добавить опцию
типа в 2 select'а (строки ~37-39 и ~75-77) + help-строку с примером paramsJson.

**Alternatives considered**: `NEW_USER_PERCENT` с большим окном часов — ОТВЕРГНУТО
(семантика «младше N часов» ≠ «в периоде акции»); персональная скидка админом
(`personalDiscountPercent`) построчно — ОТВЕРГНУТО (массовость, ручная работа).

## R6. Анонс (FR-010) — ноль кода

**Decision**: запись новости в админке webvue3 (категория `feature`/`air`), заголовок и
тело по черновику answer-486. Посты Telegram/VK публикует владелец вручную.
Отдельный баннер-компонент НЕ делается (решение KARAOKE-486: при дедлайне «сегодня» —
правка кода, не рекомендована).

## R7. Метрики (FR-011) — SQL по существующим таблицам

**Decision**: артефакт `specs/823-new-year-promo/metrics.sql` с запросами answer-488:
регистрации (`tbl_site_users.created_at`), начисления бонусов (count маркеров
`order_id='bonus-484'`), прослушивания (`tbl_events`, event_type='player'), трафик
главной (callRest/main), продажи (`tbl_subscriptions` PAID + promoApplied после 13.01),
конверсия рег→покупка. Новые EventType/счётчики НЕ заводятся; `/api/admin/stats/funnel`
в коде отсутствует (WARN Pass 474).

## R8. Управление флагом административно (FR-004)

**Decision**: запись через штатный `PublicSettingsWebController.setProperty`
(webvue3 `/publicsettings`, `PublicSettingsView.vue`/`PublicSettingsTable.vue`,
`X-Internal-Secret` + nginx allow-list админ-машины — спека 564,
`knowledge/product/features/public-settings-perimeter.md`). Ключ `freeAccessUntil` —
обычный operational-ключ: НЕ в `SECRET_KEYS`, НЕ в `PUBLIC_KEYS`. Миграция
`deploy/karaoke-db/65_free_access_until.sql` вставляет ключ с пустым значением по
умолчанию (style `07_public_settings.sql`).

## Открытые вопросы (не блокируют план; решения — при создании правила/запуске)

1. Точная дата старта акции = фактический день запуска реализации (спека, Assumptions);
   `registeredFrom` в params промо-правила ставится по факту старта.
2. `validTo` моста (конец окна скидки) — предложение 2027-01-31 23:59 МСК; финальное
   значение задаёт владелец при создании правила в админке.
3. Запуск `bonus_484.sql` на прод-БД — прямое DDL/DML к продакшен-БД по constitution
   требует явного согласия пользователя; выполнение — по решению лида/владельца
   (в задачи implement входит подготовка скрипта, не его прогон на проде).