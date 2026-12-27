# Contract: браузерное расширение `yandex-music-extension/`

**Feature**: `800-yandex-music-downloader` | **Date**: 2026-12-27
**Основание**: FR-030…FR-035, KARAOKE-476, research-472. MV3, plain JavaScript, без
сборки и внешних зависимостей; устанавливается распакованным в Chrome/Яндекс.Браузер.
Не требует запущенного Karaoke и локального сервиса (FR-030/SC-009).

## 1. Состав каталога

```text
yandex-music-extension/
├── manifest.json          # Manifest V3
├── background.js          # service worker: OAuth/токен, API, подпись, оркестрация, отчёт
├── offscreen.html         # документ для Blob URL → chrome.downloads
├── offscreen.js
├── content.js             # кнопки на страницах, извлечение id/видимых треков, SPA-навигация
├── content.css
├── popup.html / popup.js / popup.css   # статус авторизации, инструкция, отчёт
├── common/
│   ├── naming.js          # схема имён (см. file-layout.md) — тот же алгоритм, что в приложении
│   ├── signing.js         # HMAC-SHA256 подпись get-file-info (WebCrypto)
│   ├── crypto.js          # AES-128-CTR расшифровка (WebCrypto)
│   ├── api.js             # вызовы metadata/download API
│   └── storage.js         # chrome.storage.local: токен, статус, скачанные track.id, отчёт
├── tests/                 # Node --test для чистых common-модулей (naming/signing/crypto)
└── icons/                 # минимальные иконки (если требуются браузером)
```

`manifest.json`:
- `manifest_version: 3`, `name`, `version`, `description`;
- `permissions`: `storage`, `downloads`, `offscreen`, `tabs` (для OAuth-вкладки/чтения
  редиректа; допустим content-script fallback);
- `host_permissions`: `https://music.yandex.ru/*`, `https://api.music.yandex.ru/*`,
  `https://api.music.yandex.net/*`, `https://avatars.yandex.net/*`,
  `https://oauth.yandex.ru/*`;
- `background.service_worker: "background.js"` (`type: "module"` или `importScripts`);
- `content_scripts`: matches `https://music.yandex.ru/*` (и при необходимости
  `https://oauth.yandex.ru/*`), `js: ["content.js"]`, `css: ["content.css"]`,
  `run_at: "document_idle"` (для перехвата OAuth-фрагмента — ранний listener/или
  `tabs.onUpdated`);
- `action.default_popup: "popup.html"`;
- `web_accessible_resources` — только если требуется (минимум).

## 2. Авторизация (FR-031)

- OAuth implicit, один раз: `https://oauth.yandex.ru/authorize?response_type=token&client_id=23cabbbdc6cd418abb4b39c32c41195d`
  (публичный client_id Яндекс.Музыки; секрета нет).
- background открывает вкладку OAuth; ловит редирект с `#access_token=...`:
  - `chrome.tabs.onUpdated` (URL вкладки содержит `access_token=`) и/или content script
    на `music.yandex.ru`, читающий `location.hash` и отправляющий токен background;
  - после получения — `chrome.storage.local.set({ ymToken, ymTokenStatus: "ok" })`,
    вкладка закрывается/пользователь возвращается.
- Ручного ввода токена нет. Токен хранится только в `chrome.storage.local`
  (не `storage.sync`), переживает перезапуск браузера.
- При 401: `ymTokenStatus = "reauth"`, очистка/инвалидация токена (или пометка),
  кнопки/попап показывают «Требуется авторизация» и инструкцию повторного входа; после
  повторного OAuth — снова `ok`.
- Значения токена не логируются и не отображаются в UI.

## 3. Данные треков и кнопки на страницах (FR-032)

| Страница | URL | Источник списка треков |
|---|---|---|
| Альбом | `/album/<albumId>` | `GET /albums/{id}/with-tracks` (primary); fallback SSR `preloadedAlbum.volumes` + `POST /tracks` |
| Плейлист | `/playlists/<uuid>` (или `/users/<login>/playlists/<kind>` → редирект) | `GET /playlist/{uuid}` (primary); fallback SSR `preloadedPlaylistByUuid.tracks[].id` + `POST /tracks` |
| Трек | `/album/<albumId>/track/<trackId>` | id из URL; `POST /tracks` / `/tracks/{id}/full-info` |
| Артист | `/artist/<artistId>` | **только видимые на странице** треки: собрать id видимых элементов страницы (популярные треки) → метаданные через API; полный список треков артиста НЕ запрашивать |
| Альбомы артиста | `/artist/<artistId>/albums` | кнопка скачивания у карточек альбомов не обязательна; альбомы открываются отдельно |

- Виртуальный DOM: id берутся из API/SSR, а не только из DOM; DOM используется для
  кнопок и для определения видимых треков на странице артиста.
- Кнопка «Скачать» — у каждого музыкального трека (`track.type === "music"`); кнопка
  «Скачать всё» — для списка текущей страницы (трек=один, альбом, плейлист, артист —
  только видимые).
- Подкасты/аудиокниги (`album.metaType !== "music"`, `track.type !== "music"`) — кнопок
  нет, в пакет не попадают.
- SPA: кнопки инъектируются идемпотентно (data-атрибут), повторно после навигации
  (MutationObserver + перехват `pushState`/`replaceState`/`popstate`); не ломать вёрстку
  страницы.

## 4. Скачивание (FR-033)

- Запрос `get-file-info` из background/offscreen с OAuth-токеном, HMAC-подписью и
  десктопным заголовком (см. `contracts/yandex-music-api.md`).
- Проверка lossless: `quality=lossless` и `codec ∈ {flac, flac-mp4}`; иначе — пропуск с
  причиной (preview/lossy не сохранять).
- Скачивание `urls[]`; расшифровка AES-128-CTR в WebCrypto (нулевой IV) для `encraw`;
  проверка сигнатуры/контейнера (FLAC/MP4/ID3/ненулевой размер) — без ffprobe.
- Итоговый файл через `chrome.downloads.download`:
  - `filename: "YandexMusic/<автор>/<год> - <альбом>/<год> (<NN>) [<автор>] - <Название>.<ext>"`
    (относительно папки загрузок браузера; схема — `contracts/file-layout.md`);
  - `saveAs: false` (без системного диалога выбора папки);
  - `conflictAction`: для пакетной загрузки — не перезаписывать уже скачанные (они
    отфильтрованы по `track.id`); для одиночной повторной загрузки — `overwrite`.
- Передача бинарных данных: background/offscreen создаёт `Blob` из расшифрованных и
  проверенных байт, `URL.createObjectURL(blob)` (в offscreen-документе, т.к. service
  worker MV3 не имеет DOM/Blob URL), затем `chrome.downloads.download({url: blobUrl,
  filename, saveAs: false, conflictAction})`; после завершения — revoke/очистка.
- Обложка `cover.jpg` — в папку альбома (`YandexMusic/<автор>/<год> - <альбом>/cover.jpg`)
  по `coverUri`; если уже есть (в текущем пакете/повторно) — не дублировать; ошибка
  обложки — предупреждение в отчёт.
- Окончание загрузки отслеживается через `chrome.downloads.onChanged`
  (`state === "complete"` / `"interrupted"`); только после `complete` `track.id`
  добавляется в множество скачанных (иначе — ошибка в отчёт).

## 5. Дедупликация (FR-034)

- `chrome.storage.local`:
  - `ymDownloadedTrackIds`: объект/массив `track.id` успешно скачанных;
  - `ymToken`, `ymTokenStatus`;
  - `ymLastReport` — итог последнего пакета (успех/пропуск с причиной/ошибка с причиной).
- «Скачать всё»: пропустить треки, чей `track.id` уже в `ymDownloadedTrackIds`.
- Кнопка отдельного трека: позволяет повторную загрузку (не блокируется этим
  множеством; `conflictAction: overwrite`).
- Если пользователь сменил системную папку загрузок — `chrome.downloads` всё равно
  пишет в `Downloads/YandexMusic/...` относительно новой папки загрузок.

## 6. Ошибки (FR-035)

| Ситуация | Поведение |
|---|---|
| 401 | Остановить пакет, `ymTokenStatus = "reauth"`, показать инструкцию переавторизации |
| 429/5xx/сеть | Ограниченные повторы с экспоненциальным backoff (например, до 4 попыток), затем ошибка трека; пакет продолжается |
| Истёкшая ссылка (4xx/5xx на URL) | Повторный `get-file-info` (ограниченно), другое зеркало; затем ошибка трека |
| Недоступный трек / нет lossless | Пропуск с причиной в отчёт; пакет продолжается |
| Подкаст/аудиокнига | Пропуск (не показывается/не скачивается) |
| Сбой одного трека | Не отменяет остальные; итог в отчёте |

Отчёт доступен в popup (последний пакет) и кратко на странице (тост/панель статуса).

## 7. Взаимодействие с Karaoke

- Никаких запросов к локальному серверу/Karaoke, никаких зависимостей от его БД/файлов.
- Скачивание работает при выключенном Karaoke (SC-009).
- Секреты/токены не покидают браузер пользователя; исходный код расширения не содержит
  токенов.
