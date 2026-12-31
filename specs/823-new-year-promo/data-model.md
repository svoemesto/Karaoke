# Data Model (Phase 1): Новогодняя акция

Новых таблиц и колонок не создаётся (спека, Assumptions). Все сущности — существующие;
новая только строка-ключ в `tbl_public_settings` (миграция 65) и маркерные строки в
`tbl_subscriptions` (создаются скриптом начисления).

## 1. Флаг акции `freeAccessUntil` (FR-001…FR-004)

| Поле | Значение |
|---|---|
| Таблица | `tbl_public_settings` (key/value, Postgres) |
| Ключ | `freeAccessUntil` |
| Значение | ISO-8601 local date-time, Europe/Moscow, например `2027-01-12T23:59:00` |
| Пусто / отсутствует / невалидно | акция ВЫКЛЮЧЕНА (fail-safe, FR-004, Edge Cases) |
| Состояния | «включена до даты» (значение > now) / «выключена» (пусто, невалидно, дата ≤ now, ошибка чтения) |
| Управление | webvue3 `/publicsettings` → `PublicSettingsWebController.setProperty` (X-Internal-Secret + nginx allow-list) |
| Публичное чтение | НЕ раскрывается: ключ не в `PUBLIC_KEYS`, не в `SECRET_KEYS` |
| Миграция | `deploy/karaoke-db/65_free_access_until.sql` — INSERT ключа с пустым значением |

Чтение: `CatalogFreeAccess.isActiveNow(database)` — `now < freeAccessUntil`;
ошибка/пусто/невалидно → `false` + AppLog.warn (образец `News.kt:489-512`).

## 2. Бонусное начисление +12 дней (FR-005…FR-007)

Маркерная строка (создаётся скриптом `scripts/bonus_484.sql`, НЕ кодом):

| Поле `tbl_subscriptions` | Значение |
|---|---|
| `site_user_id` | id пользователя с активной подпиской на момент старта |
| `scope` | `'SITE'` |
| `status` | `'CANCELED'` — НЕ PAID (не попадает в `latest` в `tryRenew`) |
| `order_id` | `'bonus-484'` — детерминированный маркер акции |
| `period_days` | 12 |
| `base_price`/`discount`/`final_price` | 0/0/0 |
| `promo_applied` | `'NEW_YEAR_484'` |
| `auto_renew` | false |
| `tariff_id` | NULL |

Целевая колонка начисления: `tbl_site_users.site_premium_until`
= `GREATEST(COALESCE(site_premium_until, now()), now()) + INTERVAL '12 days'`.

Правила выборки (KARAOKE-485):
- только `site_premium_until IS NOT NULL AND site_premium_until > now()` (активные на момент старта);
- идемпотентность: `NOT EXISTS` маркера + UPDATE только по recently-inserted id (CTE RETURNING);
- НЕ меняются: `is_premium`, `is_permanent_premium`, `sponsr_premium_until`,
  `auto_renew`, `yookassa_payment_method_id`, строки продления, даты списков ЮKassa;
- `scope=SONG`-подписки не затрагиваются.

Связи: 1 маркерная строка ↔ 1 пользователь; маркер — единственный учётный след
(метрика answer-488 #2: count маркеров = число получивших бонус).

## 3. Промо-правило «мост 30%» (FR-008, FR-009)

Существующая сущность `PromoRule` (`tbl_promo_rules`), новый тип:

| Поле | Значение |
|---|---|
| `type` | `TYPE_PROMO_PERIOD_PERCENT` (новая константа в `PromoRule.kt`) |
| `paramsJson` | `{"registeredFrom": "<старт акции>", "registeredTo": "2027-01-12T23:59:59", "percent": 30, "firstPurchaseOnly": true}` |
| `validFrom` | 2027-01-13T00:00 МСК (окно применения после акции) |
| `validTo` | конец моста — решение владельца (предложение 2027-01-31T23:59 МСК) |
| `appliesTo` | `'SITE'` |
| `isActive` | true |
| `priority` | по усмотрению админа (существующая сортировка `compareTo`) |

Условие применения в `PriceService.discountPercentFor()`:
`user.createdAt` ∈ [registeredFrom, registeredTo] AND (firstPurchaseOnly →
`Subscription.countPaid(user.id, scope, ...) == 0`) → `percent`, иначе 0.
Окно покупки проверяется штатно `PromoRule.isCurrentlyActive()` (validFrom/validTo).
Ordinal-lock (`withOrdinalLock`, BR-005) не нарушается — правило просто проходит через
штатный `computePrice`.

## 4. Новость анонса (FR-010)

Существующая сущность `News` (`tbl_news`), категория `feature` или `air`, создаётся в
админке. Заголовок/тело — черновик answer-486. Поля кода не меняются; отображение —
штатное (`LatestNewsSection.vue` на главной, `/news`).

## State transitions

- Флаг: `выключен` (пусто/ошибка) → `включен` (admin sets freeAccessUntil > now) →
  `автоматически выключен` (now ≥ freeAccessUntil) → снова `включен` только ручной
  правкой. Промежуточных состояний нет; граница: доступ действует до 23:59 МСК 12.01
  включительно (Edge Cases спеки).
- Начисление: `не начислено` → `начислено` (маркер + сдвиг даты, одна транзакция).
  Повторный запуск скрипта — no-op (маркер существует). Отката нет (решение владельца).