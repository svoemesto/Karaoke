# Contract: гейты плеера в период акции (FR-001…FR-004, FR-008)

## Изменяемые точки (ровно три OR-вставки)

### 1. `GET /api/public/player/{id}/access` — `PublicPlayerController.access()` (:150-226)

Было (:174):
```kotlin
val canWatch = ready && !contentBlocked && (song.isFreelyAvailableNow || premium || subscribed || shareGuest)
```
Стало:
```kotlin
val catalogFreeActive = CatalogFreeAccess.isActiveNow(WORKING_DATABASE)
val canWatch = ready && !contentBlocked && (song.isFreelyAvailableNow || catalogFreeActive || premium || subscribed || shareGuest)
```
Ответ (`ready, isPremiumUser, canWatch, canExport, isDemo, demoFadeInSeconds, token`) —
форма НЕ меняется. В период акции `canWatch=true` для анонима на premium-only песне,
`canExport` остаётся `false` (премиум-слагаемое independently, :175).
SKIP-гейт (:173) остаётся выше: contentBlocked не обходится акцией.

### 2. `POST /api/public/player/readiness` — `readiness()` (:250-273)

Было (:269):
```kotlin
val watchable = contentReady && (song!!.isFreelyAvailableNow || premium || id in subscribedIds)
```
Стало: то же с `|| catalogFreeActive`. Ответ `items[id] = {ready, watchable, contentReady}` — форма не меняется.

### 3. Перепроверка в момент отдачи байт — `PlayerAccessService.evaluate()` (:87-217)

Было (:130-133):
```kotlin
val ownRights = freelyAvailable || premium || subscribed
```
Стало:
```kotlin
val catalogFreeActive = CatalogFreeAccess.isActiveNow(database)
val ownRights = freelyAvailable || catalogFreeActive || premium || subscribed
```
+ новая причина журнала: `REASON_CATALOG_FREE` (константа рядом с
`REASON_SONG_PUBLIC/REASON_PREMIUM/REASON_SUBSCRIPTION`, :44-55), пишется в
`infra.player.access` при full-доступе по акционному основанию.
SKIP-гейт (:105-127) — выше акционного окна, не меняется. Демо-ветка при истёкшем
праве (:197-212) — после даты токен не даёт полный доступ (симметрично ответ-483).

## НЕ меняются (FR-002)

- `canExport`: access:175 (`canWatch && premium && !shareGuest`), playerdata:489
  (`isPremiumUser(request) && !shareGuest`), playerfile:519-535 (живая
  `premiumLive`-проверка, 403 `premium_required`).
- `PlayerRightsProvider.isPremium` / `SiteUser.isEffectivePremium` — источник истины
  премиума; акция его не выдаёт и не меняет.
- `scope=SONG`-ветки (`isSubscribedToSong`, `subscribedSongIds`).
- Per-song `Song.isFreelyAvailableNow` и всё, что уходит в `SongPublicDto`/`SongStateResolver`.

## Поведенческие контракты (tests)

| Сценарий | Ожидание |
|---|---|
| Флаг активен, аноним, premium-only песня | access.canWatch=true, token=direct; readiness.watchable=true; evaluate.full=true, reason=REASON_CATALOG_FREE |
| Флаг активен, аноним, экспорт | canExport=false; playerfile → 403 premium_required |
| Флаг пуст / невалидная дата / ошибка БД | canWatch по обычным правилам (fail-safe false) |
| Флаг истёк (now ≥ freeAccessUntil) | обычные правила: 403/демо для не-премиума |
| SKIP-песня при активном флаге | отказ (contentBlocked/skipped) — акция не обходит BR-022 |
| Граница 12.01 23:59 МСК | до — бесплатно; после — обычные правила (без зазора) |