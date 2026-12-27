# Contract: внешний API Яндекс.Музыки и токен

**Feature**: `800-yandex-music-downloader` | **Date**: 2026-12-27
**Основание**: research-470/471/472/473, KARAOKE-475…479. Внутреннее API Яндекса —
неофициальное, может меняться; при сбое задачи завершаются видимой ошибкой.

## 1. Metadata API (anonymous)

Base metadata: `https://api.music.yandex.ru` — host, на котором research-472 проверял
метаданные и который использует веб-клиент. Download API (`get-file-info`) проверен на
`https://api.music.yandex.net` (research-470/473; этот же host — `base_url` открытой
библиотеки). Это один внутренний API Яндекс.Музыки, но живьём проверялись разные
host/пути; план фиксирует проверенные пары «metadata → api.music.yandex.ru»,
«download → api.music.yandex.net» и не полагается на их взаимозаменяемость без
отдельной проверки.

Токен не требуется. Заголовки: `User-Agent: Yandex-Music-API` (для API-вызовов из
приложения), допустим `X-Yandex-Music-Client: YandexMusicWebNext/1.0.0` (как веб-клиент) —
главное, не зависеть от браузера.

### 1.1. `GET /artists/{artistId}/direct-albums`

Query: `sort-by=year&page={n}&page-size=100` (пагинация по `result.pager.total`;
`page` с 0; при необходимости все страницы). `artistId = Author.ymId`.

Ответ 200 (форма):
```json
{
  "result": {
    "pager": { "page": 0, "perPage": 100, "total": 59 },
    "albums": [
      {
        "id": 19694266,
        "title": "Название",
        "metaType": "music",
        "year": 2021,
        "releaseDate": "2021-12-24T00:00:00+03:00",
        "coverUri": "avatars.yandex.net/get-music-content/.../%%",
        "trackCount": 18,
        "artists": [ { "id": 298148, "name": "Исполнитель" } ],
        "available": true
      }
    ]
  }
}
```
- Используются только `metaType == "music"`; `also-albums` и `safe-direct-albums` не
  запрашиваются (решение KARAOKE-474 Q1).
- `id` — число (стабильный идентификатор новизны).
- Только `direct-albums`; `also-albums` игнорируются.

### 1.2. `GET /albums/{albumId}/with-tracks`

Ответ 200: `result` — альбом (`id`, `title`, `metaType`, `type`, `year`, `releaseDate`,
`coverUri`, `artists[]`, `trackCount`, `volumes[][]` — треки).

- `result.metaType` должен быть `music` (подкасты/аудиокниги отсекаются; у аудиокниги
  `metaType=podcast`, `type=audiobook`).
- Трек: `id` (строка, например `"1114791"`), `title`, `type` (`music` |
  `podcast-episode` | `audiobook`), `artists[].name`, `albums[0].title`,
  `albums[0].year`, `albums[0].releaseDate`, `albums[0].trackPosition.index` (и
  `volume`), `durationMs`, `available`, `availableForPremiumUsers`,
  `premium`-поля, `version`.
- Скачиваются только треки `type == "music"`; остальные пропускаются.

### 1.3. `POST /tracks` (form-urlencoded; для расширения/SSR fallback)

Тело: `Content-Type: application/x-www-form-urlencoded`, повторяющееся поле
`trackIds=<id>&trackIds=<id>...`. JSON-тело с `application/json` даёт 400.
Ответ 200: `result` — массив полных объектов треков (используется расширением для
добора метаданных по id из SSR; приложению, как правило, не нужно — `with-tracks` уже
содержит полные треки).

### 1.4. `GET /playlist/{uuid}` (расширение)

Ответ 200: плейлист с треками (полные объекты). Для SSR fallback — `GET /playlist/{uuid}`
или данные `preloadedPlaylistByUuid.tracks[].id` + `POST /tracks`.

### 1.5. `GET /tracks/{trackId}/full-info` (расширение, опционально)

Ответ 200: полный объект трека (id страницы трека).

## 2. Download API (OAuth)

Base: `https://api.music.yandex.net`.

### 2.1. `GET /get-file-info`

Query-параметры:

| Параметр | Значение |
|---|---|
| `ts` | Unix-время в секундах (строка) |
| `trackId` | id трека |
| `quality` | `lossless` |
| `codecs` | `flac,flac-mp4,aac-mp4,he-aac-mp4,aac,he-aac,mp3` |
| `transports` | `encraw` |
| `sign` | подпись (см. ниже) |

Подпись:
```
message = ts + trackId + quality + codecs_without_commas + transport
codecs_without_commas = "flacflac-mp4aac-mp4he-aac-mp4aache-aacmp3"
sign = Base64( HMAC-SHA256( desktop_sign_key, message ) ), удалить завершающие "="
```
- `desktop_sign_key` — константа из research-470/473 (не пользовательский секрет, но
  в отчёт/логи не выводить); вынесена в один объект конфигурации вместе с версией
  заголовка. Тесты используют другой (тестовый) ключ.
- Заголовки запроса:
```http
Authorization: OAuth <access_token>
X-Yandex-Music-Client: YandexMusicDesktopAppWindows/5.95.0
User-Agent: Yandex-Music-API
```
  (только десктопная связка ключ+заголовок даёт lossless; `Bearer` не использовать).

Ответ 200 (форма):
```json
{
  "result": {
    "downloadInfo": {
      "trackId": "53404",
      "quality": "lossless",
      "codec": "flac-mp4",
      "bitrate": 0,
      "transport": "encraw",
      "key": "<hex-ключ>",
      "urls": ["https://...", "..."],
      "url": "https://...",
      "realId": "53404",
      "gain": false
    }
  }
}
```

Классификация ответов:

| Симптом | Классификация | Действие |
|---|---|---|
| HTTP 401 | `AUTH_REQUIRED` | Задача/бэтч останавливается, причина «требуется переавторизация»; новые задачи не ставятся до обновления токена |
| HTTP 429 / 5xx / сетевая ошибка | `RETRYABLE` | Ограниченные повторы с экспоненциальным backoff (учитывать `Retry-After` для 429), затем ошибка трека |
| HTTP 200, `quality=preview` (codec mp3/128) | `NO_LOSSLESS` / индикатор отсутствия авторизации | Не успех; трек пропускается с причиной (если токен есть, но сервер отдал preview — диагностика) |
| HTTP 200, `quality != lossless` или `codec` ∉ {`flac`,`flac-mp4`} | `NO_LOSSLESS` | Трек пропускается с причиной; lossy/preview не сохранять |
| HTTP 200, `quality=lossless`, `codec` ∈ {`flac`,`flac-mp4`} | `OK` | Скачивать `urls[]` |
| 404 / пустые `urls` | `UNAVAILABLE` | Трек пропускается с причиной; остальные продолжаются |

### 2.2. Скачивание медиафайла

- `GET urls[i]` — предподписанные ссылки медиахоста; `Authorization` не нужен.
- Истёкшая/битая ссылка (4xx/5xx): повторить `get-file-info` (ограниченное число раз),
  попробовать другое зеркало; затем `ERROR` трека.
- `transport=encraw`: данные зашифрованы AES-128-CTR; `key` — hex → 16 байт; IV/счётчик —
  16 нулевых байт (подтверждено живой проверкой KARAOKE-473). Расшифровка потоковая/
  в памяти файла; результат — MP3/AAC-MP4/FLAC (для `flac-mp4` — FLAC внутри MP4).
  `transport=raw` (если встретится) — без расшифровки.
- После расшифровки — проверка фактического содержимого (`ffprobe` в приложении:
  `codec_name=flac` для `.flac`/FLAC-MP4, длительность > 0). Не прошедший проверку
  файл не регистрируется и не остаётся под итоговым именем.
- В приложении после проверки lossless-файл автоматически конвертируется в нативный
  FLAC тем же способом, что при импорте треков из папки (`ffmpeg -i <src>
  -compression_level 8 <dst>.flac -y`), исходный временный файл удаляется, результат
  проверяется `ffprobe`. Итоговое расширение файла приложения — `.flac` (успешный
  lossless — только `flac`/`flac-mp4`); расширение сохраняет исходный контейнер
  (`flac` → `.flac`, `flac-mp4` → `.m4a`).

### 2.3. Обложка

`album.coverUri` (или `track.albums[0].coverUri`): заменить `%%` на размер
(`1000x1000` или `orig`), добавить `https://` → скачать JPEG в `cover.jpg` папки
альбома. Ошибка/отсутствие обложки — предупреждение, не ошибка аудио.

## 3. Токен-файл приложения

- Путь: `/sm-karaoke/system/yandex_music_token.txt` (в контейнере тот же путь).
- Владелец кладёт один раз, права `600`, вне репозитория.
- Допустимое содержимое (парсер приложения):
  1. только `<access_token>` (одна строка, без `OAuth `, без кавычек);
  2. полный фрагмент редиректа: `access_token=<token>&token_type=bearer&...` →
     значение `access_token` до `&`;
  3. фрагмент без префикса (`<token>&token_type=...`) → часть до первого `&`.
- Невалидно: пустой файл, несколько непустых строк, пустое значение, явные пробелы/мусор
  (кроме обрезаемых BOM/пробелов/переводов строк), иной формат → `INVALID`, запросы не
  уходят.
- Приложение читает файл при каждом обращении (обновление без перезапуска).
- `Authorization: OAuth <token>`; `Bearer` даёт анонимный ответ — не использовать.
- Токен не печатать, не логировать, не сохранять в БД/свойства/UI; инструкция по
  получению (implicit OAuth / Device Flow) — в `task-473-token-checklist.md`/docs.

## 4. Ограничения/лимиты (риски)

- Внутреннее API без публичной документации; ключи/версия клиента могут меняться.
- Точные лимиты 429/капчи не опубликованы; при 429 — backoff и снижение частоты.
- Регион/прокси: вне РФ сервис может отказывать; недоступный трек — пропуск с причиной.
- Lossless требует подписки Плюс; сервер может молча понизить качество — обязательна
  проверка `codec`/`quality` в каждом ответе.
