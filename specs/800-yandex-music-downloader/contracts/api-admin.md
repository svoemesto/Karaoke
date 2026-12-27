# Contract: Admin API и SSE (webvue3 ↔ karaoke-app)

**Feature**: `800-yandex-music-downloader` | **Date**: 2026-12-27
**База**: `karaoke-app` (admin-машина), префикс `/api` (nginx webvue3 проксирует `/api`
на karaoke-app; админка — local-only). Аутентификация — как у существующих админ-endpoint
(локальный админ-контур, без новой схемы).

## Общие правила

- Формат тела ответа — JSON (`application/json; charset=UTF-8`).
- Ошибки: `{ "error": "<человекочитаемое сообщение>", "code": "<код>" }` с HTTP-статусом.
  Коды: `INVALID_REQUEST` (400), `NOT_FOUND` (404), `TOKEN_REQUIRED` (409),
  `UPSTREAM_UNAVAILABLE` (503).
- Токен, `Authorization`, подписанные URL, ключ расшифровки **никогда** не возвращаются
  в ответах, не логируются и не попадают в БД.
- Все методы, изменяющие состояние, идут через единый `YandexMusicDownloadService`/
  `YandexMusicAlbumService` (single-flight).

## Endpoints

### 1. `GET /api/yandex-music/state`

Сводное состояние для страницы.

**Ответ 200**:
```json
{
  "token": {
    "status": "OK",
    "message": "Токен прочитан",
    "instruction": ""
  },
  "settings": {
    "autoDownload": false,
    "periodicCheck": false,
    "intervalMinutes": 60
  },
  "activeDownloads": 2,
  "knownAlbums": 59,
  "downloadedTracks": 123,
  "lastPeriodicCheckAt": "2026-12-27T09:00:00+03:00"
}
```
- `token.status` ∈ `OK | MISSING | INVALID | UNAUTHORIZED` (см. data-model §3.1).
  При `MISSING/INVALID/UNAUTHORIZED` — понятные `message` и `instruction` (текст
  инструкции для владельца; сам токен не возвращается).
- `activeDownloads` — число активных задач `YANDEX_MUSIC_DOWNLOAD`
  (`CREATING`/`WAITING`/`WORKING`).
- `lastPeriodicCheckAt` — nullable.

### 2. `POST /api/yandex-music/settings`

Тело JSON:
```json
{ "autoDownload": true, "periodicCheck": false, "intervalMinutes": 60 }
```
- `intervalMinutes` — целое ≥ 1 (верхняя граница — разумная, например 7 суток).
- Сохраняет через `KaraokeProperties` (ключи `yandexMusicAutoDownload`,
  `yandexMusicPeriodicCheck`, `yandexMusicPeriodicCheckIntervalMinutes`); применяется
  без перезапуска.
- **Ответ 200**: `{ "settings": { ... } }` (сохранённые значения).
- **400**: неверный интервал/тип. **500/503**: не удалось сохранить свойства.

### 3. `GET /api/yandex-music/authors`

Список watched-авторов с непустым `ymId` (без фильтра `skip`; тот же круг, что у
`checkLastAlbum`/FR-004), для выпадающего списка.

**Ответ 200**:
```json
{ "authors": [ { "id": 12, "author": "Сегодня в Мире", "ymId": "298148" } ] }
```
(Порядок — по имени/существующему `sortOrder`; поля только публичные, без секретов.)

### 4. `POST /api/yandex-music/authors/{id}/check`

«Проверить новые альбомы» для выбранного автора.

- `id` — `tbl_authors.id`; автор должен быть `watched=true`, `ymId!=""` (иначе
  404/400). Фильтр `Author.skip` НЕ применяется (отдельного флага/фильтра нет).
- Сервис запрашивает `direct-albums` (все страницы), при необходимости инициализирует
  baseline (все текущие музыкальные альбомы → известные, без загрузки), обновляет
  известные, при включённом `yandexMusicAutoDownload` и рабочем токене ставит задачи
  загрузки для НОВЫХ альбомов (атомарный single-flight: `pg_advisory_xact_lock` +
  транзакция; проверка известных/baseline — под lock по `author_id`). Альбомы без
  музыкальных треков (`with-tracks`, `track.type == music`) задачу не создают
  (см. `no_music_tracks`).
- **Синхронный** metadata-запрос выполняется в потоке HTTP-запроса с таймаутами
  (connect/read/total; по истечении общего таймаута — 503). Обновляет baseline/known/
  enqueue и возвращает список; очередь `KaraokeProcess` не блокирует (детекция идёт
  вне очереди). Это НЕ фоновый поток и НЕ 202+поллинг.

**Ответ 200**:
```json
{
  "authorId": 12,
  "author": "Сегодня в Мире",
  "baselineInitialized": false,
  "newAlbumIds": [ 123456 ],
  "enqueuedProcessIds": [ 555 ],
  "albums": [
    {
      "albumId": 123456,
      "title": "Новый альбом",
      "year": 2026,
      "releaseDate": "2026-12-20T00:00:00+03:00",
      "metaType": "music",
      "trackCount": 10,
      "known": true,
      "baseline": false,
      "downloadState": "active",
      "processId": 555,
      "message": ""
    }
  ]
}
```
- `downloadState` ∈ `idle | active | downloaded | error`.
- Список `albums` упорядочен по `year` по убыванию, внутри одного года — по
  `albumId` по убыванию.
- Альбомы, входящие в `direct-albums`, но не `music`, в `albums` можно не включать
  (или включать с `metaType` и без кнопки; канон — фильтровать `metaType=music`).
- **400** неверный id; **404** автор не найден/не участвует; **503** metadata API
  недоступен (с диагностикой).

### 5. `POST /api/yandex-music/albums/{albumId}/download`

Скачивание по кнопке «Скачать» у альбома (ретро/новый).

- `albumId` — `album.id` Яндекса (положительный).
- Проверки: токен (иначе **409** `TOKEN_REQUIRED` с инструкцией); metadata альбома
  (`/albums/{id}/with-tracks`): `metaType == "music"` (иначе 400 `NOT_MUSIC_ALBUM`);
  альбом без музыкальных треков (`track.type == music` после фильтра) → канон:
  задача НЕ создаётся, **200** с `{albumId, processId: null, status: "no_music_tracks",
  message: "В альбоме нет музыкальных треков"}`.
- Если активная задача по этому альбому уже есть — возвращается её `processId`
  (атомарный single-flight под `pg_advisory_xact_lock` + транзакция; `albumId`
  сравнивается точным числом из разобранного `process_args`, не подстрокой), новая
  не создаётся.
- Альбом/автор регистрируются в `tbl_yandex_music_known_albums` (для сводки; `baseline`
  не перетирает существующее).

**Ответ 200**:
```json
{ "albumId": 123456, "processId": 555, "status": "queued", "message": "" }
```
`status` ∈ `queued | active | no_music_tracks`.

- **400** неверный id/не музыкальный альбом; **404** альбом не найден в API;
  **409** токен отсутствует/некорректен/401; **503** внешний API недоступен.

### 6. `POST /api/yandex-music/albums/resolve-download`

Скачивание по введённому id или ссылке на альбом.

**Тело JSON**:
```json
{ "ref": "https://music.yandex.ru/album/123456", "authorId": 12 }
```
- `ref` — `123456` или URL, содержащий `/album/<id>` (допустимы `/artist/.../album/<id>`,
  `/album/<id>/track/<trackId>`); id извлекается регулярно; иначе 400.
- `authorId` — опционален; если не передан, автор определяется по `album.artists[0].id` →
  `Author.ymId` (при наличии), иначе `author_id = 0`.
- Дальше — те же проверки и постановка, что в п. 5 (включая канон `no_music_tracks`:
  задача не создаётся).

**Ответ 200**: `{ "albumId": 123456, "processId": 555, "status": "queued", "message": "" }`

Ошибки — как в п. 5 + **400** `INVALID_ALBUM_REF`.

### 7. `GET /api/yandex-music/downloads`

Сводка статусов/прогресса/ошибок по альбомам (для страницы и оператора).

**Ответ 200**:
```json
{
  "albums": [
    {
      "albumId": 123456,
      "title": "Новый альбом",
      "authorId": 12,
      "authorName": "Сегодня в Мире",
      "year": 2026,
      "status": "WORKING",
      "processId": 555,
      "percentage": 40,
      "downloaded": 4,
      "skipped": 0,
      "failed": 0,
      "total": 10,
      "lastError": "",
      "updatedAt": "2026-12-27T09:10:00+03:00"
    }
  ]
}
```
- `status` — агрегат: `IDLE | QUEUED | WORKING | DONE | ERROR | PARTIAL` (из активных/
  последних процессов `YANDEX_MUSIC_DOWNLOAD` + реестра треков; при отсутствии процесса —
  по реестру).
- `downloaded/skipped/failed/total` — из `tbl_yandex_music_tracks` по `album_id` и
  метаданных альбома (total — число музыкальных треков, если известно).
  `status=DOWNLOADING` (активный claim) не входит в `downloaded`; он отображается как
  активная работа/не завершённый трек.
- `lastError` — последняя причина ошибки/пропуска (без секретов).
- Поддерживается необязательный query `authorId` для фильтра.

## SSE

Новый тип уведомления: `SseNotificationType.YANDEX_MUSIC_DOWNLOAD` (значение
`"yandexMusicDownload"`), доставляется существующим каналом `/api/subscribe` (как
`PROCESS_WORKER_STATE`/`MESSAGE`).

**Payload (data)**:
```json
{
  "albumId": 123456,
  "authorId": 12,
  "authorName": "Сегодня в Мире",
  "albumTitle": "Новый альбом",
  "status": "DONE",
  "downloaded": 9,
  "skipped": 1,
  "failed": 0,
  "total": 10,
  "message": "Трек 777: нет lossless-версии"
}
```
- Отправляется при завершении задачи альбома (`DONE`/`ERROR`).
- Существующее `MESSAGE` «Новый альбом» не изменяется (FR-022).
- webvue3 `App.vue`: case `YANDEX_MUSIC_DOWNLOAD` → обновление Vuex-стора страницы
  «Яндекс.Музыка» и показ информационного/ошибочного уведомления; страница также
  периодически опрашивает `/api/yandex-music/downloads` пока есть активные задачи.

## Поведение триггера `checkLastAlbum` (не HTTP-контракт админки)

Существующий `checkLastAlbum` остаётся отдельным триггером: тумблер
`Karaoke.checkLastAlbum`, таймаут/бэкофф (`requestNewSongTimeoutMs` и связанные поля),
выбор автора `getAuthorForRequest` (watched + непустой `ymId`, ротация по
`lastAlbumYm == lastAlbumProcessed`), поля `lastAlbumYm`/`lastAlbumProcessed`, SSE
`MESSAGE` «Новый альбом». Обнаружение новых альбомов для загрузки в этой ветке идёт
через тот же HTTP API `direct-albums` (без Playwright/HTML); `lastAlbumYm` обновляется
названием самого свежего музыкального альбома из API, коды результата (`1`/`0`/`-1`/
`-2`/`-3`) и бэкофф сохраняются. Подробности — `research.md` R-010.

## Примечания

- Все сетевые вызовы к Яндексу — из karaoke-app (сервер), не из браузера админки
  (кроме расширения).
- `POST .../check` — синхронный ответ со списком (для типичного автора ≤ 59–100
  альбомов), с таймаутами и ошибкой 503 при недоступности metadata API; фоновый
  поток/202 не используются.
- Детализированные причины по каждому треку оператор видит в сводке/очереди
  (`process_description` + реестр/`lastError`), полный список причин — в реестре.
