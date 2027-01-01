# Vuex store: Stats

> **Домен**: system (frontend)
> **Компонента**: `webvue3/src/components/Stats/store.js` — админ-дашборд статистики.

## Файл

`webvue3/src/components/Stats/store.js` (591 строка, **самый длинный store**)

## State

```javascript
state: {
    statsTarget: 'local',              // 'local' | 'remote'
    statsDays: 30,                      // период для графиков
    summary: null,                       // сводка
    summaryIsLoading: false,
    timeSeries: [],                      // mode: 'all' | 'type' | 'detail'
    timeSeriesMode: 'all',
    timeSeriesIsLoading: false,
    byType: [],                          // разбивка по типам
    channels: [],                        // каналы (TG, VK, ...)
    detailed: [],                        // детали
    breakdownIsLoading: false,
    countries: [],                       // география (api.country.is)
    referrers: [],                       // referrers
    geoIsLoading: false,
    topUsers: [],                        // топ пользователей
    topUsersTotalCount: 0,
    topUsersIsLoading: false,
    userEvents: [],                      // drill-down событий
    userEventsTotalCount: 0,
    userEventsIsLoading: false,
    statsBySong: [],                     // топ песен
    statsBySongIsLoading: false,
    statsBySongTotalCount: 0,
    topListened: [],                     // топ реально слушаемых
    topListenedIsLoading: false,
    topListenedTotalCount: 0,
}
```

## Хелпер

```javascript
function getJson(url) {
  return promisedXMLHttpRequest({ method: 'GET', url, params: {} })
    .then((data) => JSON.parse(data));
}
```

`promisedXMLHttpRequest` **не** сериализует params в query-string для
GET (устоявшийся квирк проекта), поэтому все параметры собираем в URL
вручную.

## Hot paths

- **`/api/stats/summary`** — сводка.
- **`/api/stats/timeseries`** — временной ряд.
- **`/api/stats/by-type`** / **`/api/stats/channels`** — разбивки.
- **`/api/stats/countries`** — география (см. [GeoIp](../../domains/integration/components/external-api-clients.md#geoipservice)).
- **`/api/stats/top-users`** / **`/api/stats/top-listened`** / **`/api/stats/by-song`**.

## Контракт загрузки вкладок (spec 478, OP #184)

Админ-дашборд грузит данные **лениво по активной вкладке**
(`StatsView.loadDataForActiveTab`), поэтому контракт действий store важен:

- Действия вкладок возвращают `Promise<Boolean>`: `true` — данные загружены,
  `false` — ошибка/таймаут. `StatsView` взводит 60s TTL (`setLastLoadedAt`)
  **только при `true`** — неудачная загрузка не «замораживает» пустую вкладку
  на минуту.
- `getJson(url, timeoutMs = 15_000)` — потолок ожидания ответа. Без него
  зависший endpoint (холодный GeoIP в `/api/stats/countries`) держал вкладку
  в вечной загрузке: XHR не завершается → `catch` не срабатывает → флаг
  `isLoading` не сбрасывается.
- Композитные загрузки (`by-type`+`channels`+`by-detail`, `countries`+`referrers`)
  выполняются через `Promise.allSettled` и **независимо**: таймаут одного
  endpoint'а не стирает данные остальных.
- Кнопка «Обновить» вызывает `loadDataForActiveTab(activeTab, { force: true })`
  и игнорирует TTL.

Backend-сторона: `GeoIpService.resolveMany(..., timeBudgetMs)` ограничивает
время на внешние GeoIP-резолвы (150 IP подряд + пауза 80 мс давали 25+ секунд
на вкладке «География»).

Приёмка: `webvue3/scripts/check-stats-tabs.mjs` — обход 8 вкладок.

## Top listened (топ реально слушаемых)

`topListened` — **топ песен, которые реально слушают в онлайн-плеере**
(≥75% или до конца). Отличается от `statsBySong` (которое — по
event-ам).

## Domain Invariants

1. **`statsTarget`** — `local` | `remote` (см. SiteUsers / Sync
   аналогично).
2. **`statsDays`** — период для графиков.
3. **Top listened** считается на backend (сложная аналитика,
   `ListeningHistory` ≥75% play count).

## Связь

- **Потребитель сводки (будущий, НЕ этой спеки)**: вкладка «тренды» StatsView — чтение
  `tbl_events_daily` за 12+ месяцев (SC-001): day-диапазон `WHERE day BETWEEN ? AND ? ORDER BY day`
  (индекс `tbl_events_daily_day_index`, DDL 66_events_daily.sql). Реализация вкладки —
  отдельная UI-работа (спека 825 фиксирует только таблицу+джоб+флаг+тесты+knowledge;
  клиентская сторона store (Vuex `statsDays`, поколение запросов `statsRequestGuard`) готова
  к новому endpoint'у без изменений контракта загрузки вкладок (15s timeout, allSettled)).
- **Stats** ([stats domain](../../domains/stats/domain.md)) — backend.

## Поколение запросов и инвалидация TTL-кеша вкладок (пакет PKG-S2-18)

Аудит #336 (BR-459, BR-460, BR-487) закрыл класс «неверные цифры под новой меткой».

1. **Поколение запроса.** Раньше ответы коммитились безусловно: смена `statsTarget`
   или `statsDays` запускала новую загрузку, но позже приходил ответ прежнего запроса и
   снова записывал данные другой БД/периода, а 60-секундный TTL «замораживал» подмену.
   Теперь каждый action начинает поколение через `statsRequestGuard` (`request-guard.js`)
   и применяет ответ, только если оно последнее; устаревший ответ возвращает `false` и
   не сбрасывает `isLoading` (им владеет новый запрос).
2. **Топ песен по подпискам.** `loadMonetizationTopSongs` был объявлен, но нигде не
   вызывался, поэтому блок «Топ песен по подпискам» всегда показывал «Пока нет
   оплаченных подписок». Action добавлен в `tabEndpoints[1]` (вкладка «Монетизация»)
   и возвращает `Promise<Boolean>` — TTL вкладки взводится по факту загрузки.
3. **Инвалидация кеша.** `lastLoadedAt` сбрасывался только у активной вкладки. Смена
   `target` инвалидирует **все** вкладки (`invalidateAllTabs`), смена `days` — только
   day-dependent (`invalidateDayDependentTabs`, вкладки 0/2/3). Иначе вкладка, открытая
   менее 60 с назад, показывала цифры прежней БД/периода.

### Известные ловушки кеша

- TTL — не корень проблемы: даже с корректным поколением ответа кеш активной вкладки
  при смене глобального фильтра должен сбрасываться у всех вкладок. Поколение защищает
  от гонки, инвалидация — от «свежего» устаревшего снимка.
- `statsRequestGuard` — module-level состояние одного экземпляра store. В тестах его
  нужно сбрасывать (`reset()`), иначе поколения перетекают между кейсами.
- Частичный успех вкладки (`settled.some(...)`) по-прежнему взводит TTL на всю вкладку;
  это отдельное решение (связано с BR-465) и **за владельцем**.

- **Stats** ([stats domain](../../domains/stats/domain.md)) — backend.
- **GeoIp** ([external-api-clients](../../domains/integration/components/external-api-clients.md#geoipservice)) —
  countries.
- **ListeningHistory** ([entities-catalog.md#listeninghistory](../../domains/catalog/components/entities-catalog.md#listeninghistory)) —
  top listened.

## Changelog

- **Pass 478** (2026-09-27, spec `478-fix-admin-stats-tabs`, OP #184): фикс
  регресса ленивой загрузки вкладок. Действия вкладок возвращают
  `Promise<Boolean>`; `getJson` получил таймаут 15s; композитные загрузки
  (`loadStatsBreakdown`, `loadStatsGeo`) — `Promise.allSettled` с независимой
  обработкой; TTL взводится только при успехе. См. «Контракт загрузки вкладок».
- **Pass 362** (2026-09-10): `state.lastLoadedAt` (Object<Number, Number>)
  добавлен для 60s TTL-кеша на фронте. Singleton (Vuex) — timestamps
  сохраняются между mount/unmount компонента `StatsView`. Используется
  в `loadDataForActiveTab` (см. спеку 362 — fix `Element not found` в
  apexcharts). Геттер `getLastLoadedAt: (state) => (tab) => state.lastLoadedAt[tab] || 0`,
  мутация `setLastLoadedAt(state, { tab, ts })`. Issue #79 (OpenProject).
- **Pass 386** (2026-09-09): Initial. Автор: agent (Karaoke).