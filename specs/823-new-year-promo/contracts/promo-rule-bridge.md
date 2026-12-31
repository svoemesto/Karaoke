# Contract: промо-правило «мост 30%» (FR-008, FR-009)

## Новый тип PromoRule

Константа в `karaoke-app/.../model/PromoRule.kt` (рядом с существующими):

```kotlin
// Скидка % пользователям, зарегистрированным в указанном окне, на ПЕРВУЮ покупку
// (firstPurchaseOnly). Окно применения покупки — validFrom/validTo правила.
const val TYPE_PROMO_PERIOD_PERCENT = "PROMO_PERIOD_PERCENT"
```

## paramsJson

```json
{
  "registeredFrom": "2026-12-31T00:00:00",
  "registeredTo":   "2027-01-12T23:59:59",
  "percent": 30,
  "firstPurchaseOnly": true
}
```

- `registeredFrom` — фактический старт акции (решение владельца при создании правила);
- `registeredTo` — 2027-01-12 23:59 МСК (граница акции, включительно);
- `firstPurchaseOnly` — только первый период подписки (FR-008):
  условие `Subscription.countPaid(user.id, tariff.scope, ...) == 0`.

## Поля правила

| Поле | Значение |
|---|---|
| `type` | `PROMO_PERIOD_PERCENT` |
| `appliesTo` | `SITE` |
| `validFrom` | 2027-01-13T00:00 МСК |
| `validTo` | конец моста — решение владельца (предложение 2027-01-31T23:59 МСК) |
| `isActive` | true |
| `priority` | штатная сортировка (`compareTo` по -priority, id) |

## Логика применения (PriceService.discountPercentFor)

Новая ветка `when (rule.type)`:

```kotlin
PromoRule.TYPE_PROMO_PERIOD_PERCENT -> {
    val from = parseIso(p["registeredFrom"])   // Europe/Moscow
    val to   = parseIso(p["registeredTo"])
    val registeredInWindow = from != null && to != null &&
        !user.createdAt.toInstant().isBefore(from) && !user.createdAt.toInstant().isAfter(to)
    val firstOnly = asBoolean(p["firstPurchaseOnly"], true)
    val firstPurchase = !firstOnly ||
        Subscription.countPaid(user.id, tariff.scope, database, storageService, storageApiClient) == 0
    if (registeredInWindow && firstPurchase) asDouble(p["percent"]) else 0.0
}
```

Окно покупки проверяется штатно до входа в ветку: `PromoRule.loadActive` →
`isCurrentlyActive()` (validFrom/validTo, :89-95). После окна промо — обычная цена
(FR-009). Ordinal-lock BR-005 не нарушается: правило проходит через штатный
`computePrice`/`computeCartPrice`; personalDiscount суммируется поверх (штатно).

## Админ-UI (webvue3)

`PromotionsTable.vue`: добавить `<option value="PROMO_PERIOD_PERCENT">` в оба select'а
типа (~:37-39, ~:75-77) + help-строку с примером paramsJson (по образцу существующих
строк help для NEW_USER_PERCENT/HAPPY_HOUR). CRUD — штатный
`/api/promorules/{list,create,update,delete}` (`Promotions/store.js`, target-aware).

## Поведенческие контракты (tests)

| Сценарий | Ожидание |
|---|---|
| Зарегистрирован в окне акции, покупка после 13.01 (в окне промо), первая | final = base * 0.7, promoApplied = имя правила |
| Зарегистрирован вне окна, покупка в окне промо | обычная цена |
| Зарегистрирован в окне, но не первая покупка (firstPurchaseOnly) | обычная цена |
| Покупка после validTo | обычная цена |
| Параллельные оформления | ordinal-lock не нарушается (штатный тест PriceServiceOrdinalLockTest остаётся зелёным) |