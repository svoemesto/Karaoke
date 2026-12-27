# Implementation Plan: Скачивание треков Яндекс.Музыки (приложение Karaoke + браузерное расширение)

**Branch**: `800-yandex-music-downloader` | **Date**: 2026-12-27 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `/specs/800-yandex-music-downloader/spec.md`

**Artifacts**: [research.md](./research.md), [data-model.md](./data-model.md),
[quickstart.md](./quickstart.md), contracts: [api-admin.md](./contracts/api-admin.md),
[yandex-music-api.md](./contracts/yandex-music-api.md),
[file-layout.md](./contracts/file-layout.md), [extension.md](./contracts/extension.md).

## Summary

Реализовать в `karaoke-app` автоматическое и ручное скачивание музыкальных треков
Яндекс.Музыки в lossless по OAuth-токену владельца (файл
`/sm-karaoke/system/yandex_music_token.txt`):

- новые альбомы наблюдаемых исполнителей обнаруживаются анонимным HTTP API
  `direct-albums` (без Playwright), новизна — по `album.id` в новой локальной таблице;
  baseline при первом обходе; три триггера (`checkLastAlbum`, отдельный периодический
  таймер, ручная команда) сходятся в единый сервис загрузки;
- загрузка выполняется через общую очередь `KaraokeProcess` новым типом
  `YANDEX_MUSIC_DOWNLOAD` на двух выделенных lane (максимум 2 параллельных загрузки,
  существующие lane не блокируются); одна задача — один альбом, треки последовательно,
  реестр в новой таблице обеспечивает идемпотентность и восстановление после рестарта;
- собственный HTTP-клиент: `get-file-info` с HMAC-подписью + десктопным
  `X-Yandex-Music-Client`, проверка фактического `quality`/`codec` (lossless only),
  расшифровка AES-128-CTR, `ffprobe`-проверка, атомарная запись; ошибки 401/429/5xx/
  истёкшая ссылка/недоступный трек обрабатываются по контракту;
- админка: страница `/yandex-music` + пункт левого меню, настройки в `KaraokeProperties`,
  ручная проверка/скачивание, сводка статусов, SSE завершения/ошибки;
- самостоятельное MV3-расширение `yandex-music-extension/` (plain JS, без сборки) с OAuth
  implicit, `chrome.storage.local`, `chrome.downloads`, кнопками на страницах
  Яндекс.Музыки, той же схемой имён и дедупликацией;
- обновление `knowledge/` и per-feature документа в implement (Constitution FR-009).

Архитектурные решения и альтернативы — в [research.md](./research.md).

## Technical Context

**Language/Version**: Kotlin 2.2.20 / Java 17 (Gradle multi-module; `karaoke-app`),
Vue 3.5 + Vite 7 (webvue3 admin), plain JavaScript (MV3 extension, без сборки).

**Primary Dependencies**: Spring Boot (контроллеры, `@Scheduled`, REST) в `karaoke-app`;
`java.net.http.HttpClient`; JDK crypto (`HmacSHA256`, `AES/CTR/NoPadding`); Jackson
(существующий); SLF4J/AppLog; существующий `runCommand` для `ffprobe`
(`redirectErrorStream(true)`); Vue/Vuex/`promisedXMLHttpRequest` в webvue3; Chrome MV3
APIs (`storage`, `downloads`, `offscreen`, `tabs`, `WebCrypto`). Новые внешние
зависимости не требуются.

**Storage**:
- PostgreSQL через сырой JDBC (`KaraokeConnection`, `KaraokeDbTable`): новые локальные
  таблицы `tbl_yandex_music_known_albums` и `tbl_yandex_music_tracks` (миграция
  `deploy/karaoke-db/62_yandex_music.sql`); без sync/SyncRegistry (Out of Scope);
- файлы: `/sm-karaoke/work/yandex-music/` (раскладка — `contracts/file-layout.md`);
- токен: `/sm-karaoke/system/yandex_music_token.txt` (вне репозитория, права 600);
- расширение: `chrome.storage.local` (токен, скачанные `track.id`, отчёт) и
  `chrome.downloads` (`Downloads/YandexMusic/...`).

**Testing**: JUnit 5 (`:karaoke-app:test`, пакет `com.svoemesto.karaokeapp.yandexmusic`);
unit-тесты на fake HTTP-сервере (JDK `HttpServer`) без сети; frontend — `npm run lint`,
`format:check`, `build` из `webvue3/`; чистые JS-модули расширения — `node --test`;
ручные сценарии — [quickstart.md](./quickstart.md). В CI проекта автотестов как гейта
нет (Конституция § «Тесты»).

**Target Platform**: Linux admin-машина (`nsa-i9`), контейнер `karaoke-app` (только
admin); админка webvue3; Chrome/Яндекс.Браузер MV3 (установка распакованным).
`karaoke-app` на прод не разворачивается.

**Project Type**: web-service (Kotlin backend) + admin SPA + самостоятельное браузерное
расширение.

**Performance Goals**: не более 2 одновременно выполняемых загрузок треков (2 lane ×
1 задача-альбом × последовательные треки); обнаружение нового альбома в пределах
интервала проверки (по умолчанию 60 мин); регресс существующих lane/очереди — 0.

**Constraints**: lossless only; приложение после загрузки конвертирует lossless-контейнер
в нативный FLAC тем же способом, что импорт из папки (preview/lossy не сохранять);
обнаружение для загрузки — только HTTP `direct-albums` без Playwright/HTML;
OAuth-токен только из файла, без собственного OAuth-flow; секреты не попадают в
БД/репозиторий/логи/UI; атомарная запись; single-flight по альбому/треку; ограниченные
повторы с backoff; восстановление после рестарта; не блокировать существующие задачи
очереди.

**Scale/Scope**: watched-авторы (десятки/сотни), альбомы автора ~100, треки альбома
~10–100, файлы ~10–100 МБ; локальная admin-машина. Интеграция скачанного в каталог БД,
очистка/ротация, теги/тексты, публикация/магазин — Out of Scope.

**Открытых уточнений (clarifications) нет**: все закрыты решениями KARAOKE-474…479 и
research-470…473; открытые риски/допущения — `research.md` § «Риски».

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

| Принцип | Статус | Обоснование |
|---|---|---|
| I. Self-contained автопайплайн | PASS | Новых внешних SaaS в обработке (ffmpeg/melt/demucs/sheetsage) нет; скачивание — отдельная операция получения файла у Яндекс.Музыки, без которой требование невыполнимо; обработка по-прежнему локальная |
| II. Сырой JDBC + diff по хэшам | PASS | Новые сущности — `KaraokeDbTable` через `KaraokeConnection`, без JPA/Hibernate/Exposed |
| III. Двух-БД синхронизация через SyncRegistry | PASS (осознанное исключение) | Новые таблицы — локальные, НЕ участвуют в LOCAL↔SERVER sync (Out of Scope), поэтому не добавляются в `SyncRegistry.all` и не получают 8 sync-флагов. Principle III обязывает только сущности с sync; исключение зафиксировано также в Complexity Tracking (аналогично cleanup-журналу спеки 739) |
| IV. Async-очередь задач | PASS | Задача — новый тип общей очереди `KaraokeProcess` (`YANDEX_MUSIC_DOWNLOAD`), два выделенных lane; длительная операция — функциональный шаг очереди (как существующие `runFunctionWithArgs`-шаги); `ffprobe` вызывается через существующий `runCommand` с `redirectErrorStream(true)` (ADR-0006). Новых «сырых» `Thread`/`ProcessBuilder` без guard нет |
| V. Два фронтенда | PASS | Изменяется только `webvue3` (admin) + отдельный каталог расширения; `karaoke-public` не затрагивается |
| VI. Code Standards (FR-006/FR-007/FR-009) | PASS | Публичные API получают KDoc + `@see` на `knowledge/product/features/yandex-music-downloader.md`; ktlint/ESLint/Prettier; per-feature документ и обновление `knowledge/` — обязательные пункты implement |
| VII. Cross-Machine Setup | PASS | Токен-файл вне репозитория; локальные AI-конфиги не добавляются; новых секретов в git нет |
| VIII. Секреты и git-гигиена | PASS | Токен читается из файла 600 вне репо, не логируется/не показывается/не хранится в БД; в репозиторий попадают только публичные константы (client_id, sign key из открытой библиотеки); тестовые фикстуры без реальных токенов; pre-commit secret-check остаётся |
| IX. Knowledge-first | PASS | Pre-flight в `spec.md § Knowledge References` выполнен; в implement обновляются `knowledge/` и per-feature документ; plan ссылается на доменные документы |
| IX.3. Subagent workspace isolation | PASS | Работа ведётся в существующей feature-ветке `800-yandex-music-downloader` одним субагентом; параллельные субагенты в том же cwd не запускаются |

**Pre-design gates**: PASS. **Post-design re-check**: PASS (архитектура не вводит
нарушений; обоснованные исключения — в Complexity Tracking).

## Архитектура и дизайн

### 1. Интеграция в очередь `KaraokeProcess`

- `KaraokeProcessTypes`: новый `YANDEX_MUSIC_DOWNLOAD`.
- `KaraokeProcess`: константы lane `THREAD_LANE_YANDEX_MUSIC_A = 3`,
  `THREAD_LANE_YANDEX_MUSIC_B = 4`. При постановке выбирается lane с меньшим числом
  активных (`CREATING`/`WAITING`/`WORKING`) задач Яндекса.
- Задача = один альбом, одношаговый кортеж:
  `args = [["runFunctionWithArgs","yandexMusicDownload","albumId=<id>","authorId=<Author.id>"]]`,
  `songId = 0`, `status = WAITING`, `separate()` + `createChain()` (по образцу
  `StemJobPollScheduler`).
- `KaraokeProcessWorker.executeStep()`: ветка `YANDEX_MUSIC_DOWNLOAD ->
  executeYandexMusicDownload(params) { pct -> percentage = pct.toString() }`;
  `runFunctionWithArgs()` — ветка `"yandexMusicDownload"`.
- **Атомарный single-flight по альбому**: проверка активной задачи и вставка цепочки —
  в одной транзакции под `pg_advisory_xact_lock` (transaction-level advisory lock на
  ключе namespace+albumId, например
  `hashtextextended('yandex_music:album:' || albumId, 0)`). Внутри транзакции
  загружаются активные (`CREATING`/`WAITING`/`WORKING`, `deleted_at IS NULL`) строки
  `tbl_processes` типа `YANDEX_MUSIC_DOWNLOAD`, `process_args` разбирается как JSON
  с **точным** сравнением числового `albumId` (не подстрокой
  `LIKE '%albumId=1%'`, чтобы не путать 1 и 12); при наличии активной задачи
  возвращается её id, иначе одношаговая цепочка (голова + шаг с `process_chain_id`)
  вставляется в той же транзакции/на том же соединении и коммитится. Терминальные
  (`DONE`/`ERROR`) не блокируют новую постановку; откат транзакции = постановка не
  выполнена. Порядок блокировок: `author_id` → `album_id` (по возрастанию), чтобы
  исключить взаимоблокировки.
- **Атомарный track-level single-flight (FR-013)**: перед сетевыми вызовами трека
  `YandexMusicDownloadService`/executor выполняет короткую транзакцию под
  `pg_advisory_xact_lock` по namespace+`trackId`
  (`hashtextextended('yandex_music:track:' || trackId, 0)`). В `tbl_yandex_music_tracks`
  хранится статус `DOWNLOADING` и claim-поля `process_id` (id задачи-владельца) и
  `claimed_at`: `DOWNLOADED`+файл → skip; `DOWNLOADING` с активным чужим `process_id`
  → skip без дубля; claim неактивного/умершего чужого процесса (или совпадение с
  текущим процессом после рестарта) → перезахват; иначе — запись `DOWNLOADING`/claim и
  commit. Сеть/расшифровка/`ffprobe`/перенос — вне транзакции; после результата
  короткая транзакция ставит `DOWNLOADED`/`SKIPPED`/`ERROR` и снимает claim
  (`process_id=0`, `claimed_at=NULL`). Один итоговый файл на `track.id` (глобальный
  дедуп, KARAOKE-477 Q4); трек из второго альбома с тем же `track.id` пропускается.
- Прогресс: обработанные/всего музыкальных треков (0–100) через callback; только поток
  задачи пишет прогресс (`saveProgress`) и итог в `process_description` (контракт
  «один писатель», BR-030). Причина ошибки — через `appendErrorReason`/описание.
- Два новых lane гарантируют: максимум 2 одновременно работающие задачи-альбома; так как
  треки внутри задачи последовательны — максимум 2 одновременные загрузки треков;
  существующие lane (`0`, `-1`, `-2`, `1`, `2`) не занимаются загрузкой и не блокируются.
- Монитор `LaneStalledCheck`: добавить понятные имена для lane 3/4; админка процессов:
  тип/фильтр/лейбл `YANDEX_MUSIC_DOWNLOAD` (виден в существующей очереди, FR-019).
- Восстановление после рестарта: существующий `setWorkingToWaiting` + `normalizeTuples`
  перезапускает задачу; claim умершего/перезапущенного процесса перехватывается,
  `DOWNLOADED` с существующим файлом пропускается, `DOWNLOADED` без файла и
  `SKIPPED`/`ERROR` обрабатываются заново; временные/битые файлы не зарегистрированы и
  не лежат под итоговыми именами.

### 2. Обнаружение новых альбомов (без Playwright)

- `YandexMusicAlbumService` (metadata-клиент, anonymous):
  - `GET https://api.music.yandex.ru/artists/{ymId}/direct-albums?sort-by=year&page={n}&page-size=100`
    (все страницы по `pager.total`);
  - `GET /albums/{albumId}/with-tracks` (состав/типы треков);
  - учитываются только альбомы `metaType == "music"` из `direct-albums` (не
    `also-albums`); треки — `track.type == "music"`. Перед постановкой новой
    загрузки проверяется состав: при отсутствии музыкальных треков задача НЕ создаётся
    (альбом остаётся известным; в ручном API/UI — статус `no_music_tracks`).
- Новизна и baseline — в `tbl_yandex_music_known_albums` по `(author_id, album_id)`
  (см. data-model). Первый обход автора (нет строк) = baseline: все текущие музыкальные
  альбомы вставляются как известные, автозагрузки нет. **Все внешние metadata-вызовы
  (`direct-albums`, `with-tracks` для новых альбомов) выполняются ДО транзакции.** Затем
  одна транзакция/одно соединение под `pg_advisory_xact_lock` по namespace+`author_id`
  (`hashtextextended('yandex_music:author:' || authorId, 0)`) и по namespace+`albumId`
  новых альбомов (в возрастающем порядке) проверяет наличие known, вставляет
  baseline/новые известные, обновляет `last_seen_at` и вставляет цепочки задач новым
  альбомам; commit. При ошибке — rollback всей транзакции (окна «known записан, задача
  не поставлена» нет). Если авто-скачивание выключено или токен не `OK`, known/baseline
  обновляются в той же транзакции БЕЗ вставки цепочек; альбом остаётся доступным
  вручную. `lastAlbumYm`/`lastAlbumProcessed` не используются для новизны.
- Круг авторов: `Author.watched = true`, `ymId != ""`. Это тот же круг, что у
  существующего `checkLastAlbum` (`getAuthorForRequest` + `Song.loadListAuthors(withSkiped
  = true)` по умолчанию не фильтрует `Author.skip`); отдельного флага/фильтра `skip`
  НЕ вводим (KARAOKE-474 Q3, FR-004).
- Триггеры:
  1. `checkLastAlbum` — сохраняется как отдельный триггер (тумблер
     `Karaoke.checkLastAlbum`, таймаут/бэкофф, поля `lastAlbumYm`/`lastAlbumProcessed`,
     SSE `MESSAGE` «Новый альбом»), но его обнаружение новых альбомов переводится на
     тот же unified-сервис и HTTP `direct-albums` (метод `checkLegacyTrigger`/
     `checkAuthor`) **без Playwright/HTML**. Ветка `if (Karaoke.checkLastAlbum)` в
     `KaraokeProcessWorker` вызывает API-метод сервиса вместо `checkLastAlbumYm()`
     (Playwright); существующий Playwright-код вне этого пути может остаться, но в
     мониторинге загрузки не используется. Контракты сохранены: выбор автора —
     существующий `getAuthorForRequest` (watched, `ymId != ""`, ротация по
     `lastAlbumYm == lastAlbumProcessed`), `lastAlbumYm` обновляется названием самого
     свежего музыкального альбома из `direct-albums`, коды результата/бэкофф (`1` новый,
     `0` нет, `-1` ошибка API, `-2` нет автора, `-3` ветки ВПН/авторизации) и SSE
     «Новый альбом» при `reason == 1` — в прежнем месте/формате. Тот же вызов обновляет
     known по `album.id` и ставит загрузки новым альбомам (при авто-скачивании и
     рабочем токене). Ошибки перехватываются локально в сервисе/ветке: try/catch
     (`Throwable`) → `AppLog.error` + `SseNotification.error` (через существующий
     `SNS.send`), возврат `-1`; главный цикл очереди не падает. Приватные методы
     `ApiController` не используются; фоновый поток для этого пути не нужен —
     синхронный HTTP-вызов с таймаутами в том же worker-месте, где раньше был
     Playwright-вызов (эквивалентная обёртка AppLog + SSE — в сервисе/ветке).
  2. Отдельный периодический таймер `YandexMusicDownloadScheduler` (`@Scheduled(fixedDelay
     = 60_000L)` + ручная проверка `KaraokeProperties`: `yandexMusicPeriodicCheck`,
     `yandexMusicPeriodicCheckIntervalMinutes`, дефолт 60; `AtomicBoolean` от
     параллельного тика; при выключенной проверке — no-op). Не заменяет `checkLastAlbum`.
  3. Ручная команда из админки — те же сервисы (см. § 5).
- Ошибки metadata API: тик/ответ с диагностикой, обход других авторов не прерывается,
  очередь/существующие lane не блокируются.

### 3. Клиент Яндекс.Музыки и загрузка треков

- `YandexMusicTokenProvider`: чтение `/sm-karaoke/system/yandex_music_token.txt` при каждом
  обращении; парсинг `access_token` / redirect-фрагмента / части до `&`; статусы
  `OK`/`MISSING`/`INVALID`/`UNAUTHORIZED`; обновление файла действует без перезапуска;
  значение токена не логируется/не показывается/не сохраняется в БД.
- `YandexMusicApiClient` (metadata + download) и `YandexMusicSigner`:
  - `get-file-info` (`GET https://api.music.yandex.net/get-file-info`): `ts`, `trackId`,
    `quality=lossless`, `codecs=flac,flac-mp4,aac-mp4,he-aac-mp4,aac,he-aac,mp3`,
    `transports=encraw`, `sign = Base64(HMAC-SHA256(desktop_sign_key,
    ts+trackId+quality+codecsWithoutCommas+transport))` без `=`; заголовки
    `Authorization: OAuth <token>`,
    `X-Yandex-Music-Client: YandexMusicDesktopAppWindows/5.95.0`,
    `User-Agent: Yandex-Music-API`. Ключ/версия — в одном объекте констант (значения по
    research-470/473, в план/логи не выводятся; тесты — с тестовым ключом).
  - Проверка ответа: `quality == lossless` и `codec ∈ {flac, flac-mp4}` — успех;
    `preview`/lossy (aac/he-aac/mp3) — `NO_LOSSLESS` (пропуск с причиной; без
    fallback на lossy); пустые urls/404 — `UNAVAILABLE`; 401 — `AUTH_REQUIRED`
    (немедленная остановка задачи, новые задачи не ставятся до обновления токена);
    429/5xx/сеть — ограниченные повторы с экспоненциальным backoff (до ~4 попыток,
    `Retry-After` для 429), затем ошибка трека.
  - Скачивание `urls[]` (предподписанные, без Authorization); при истёкшей/битой ссылке —
    повторный `get-file-info` и/или другое зеркало (ограниченно).
  - Перед сетевыми вызовами — короткая транзакция claim по `track_id` (см. §1):
    `DOWNLOADED`+файл или активный чужой claim → пропуск без загрузки; иначе
    `DOWNLOADING` с `process_id`/`claimed_at`; после результата — короткая транзакция
    `DOWNLOADED`/`SKIPPED`/`ERROR` со снятием claim. Сетевые вызовы — вне транзакций.
  - `encraw`: AES-128-CTR, ключ `key` hex→16 байт, нулевой IV/счётчик; `raw` — без
    расшифровки. Затем проверка фактического аудио через `ffprobe` (вызов через
    существующий `runCommand`; `codec_name=flac`, длительность > 0), конвертация в
    нативный FLAC (как при импорте из папки: `ffmpeg -i <src> -compression_level 8
    <dst>.flac -y`, исходный временный файл удаляется) и атомарный перенос из `.tmp`
    (та же ФС) под итоговое имя приложения `.flac`.
  - `YandexMusicNaming`: путь/имена по схеме коллекции (см. `contracts/file-layout.md`),
    санитайзинг с той же картой замен, что `SanitizePath` (пробелы сохраняются), но с
    сохранением `&` и `|` как в реальной коллекции `done2`; разрешение коллизий суффиксом
    ` [track <trackId>]` без перезаписи чужого файла + предупреждение в отчёт.
  - Обложка `cover.jpg` в папке альбома (идемпотентно; ошибка — предупреждение, не
    отмена аудио).
  - Тексты песен и теги в аудиофайл НЕ встраиваются (FR-017); автоматической
    очистки/ротации файлов нет (FR-024) — удаление только ручное.
  - Один сбойный трек не отменяет остальные; 401/диск/нет прав/фатальные ошибки →
    задача `ERROR` с понятной причиной; все треки обработаны (DOWNLOADED/SKIPPED) →
    `DONE` с итогом; альбом без музыкальных треков → канон: задача НЕ создаётся,
    ручной API возвращает `status: "no_music_tracks"` и понятное сообщение
    (авто-триггеры также не создают задачу; альбом остаётся известным). Вариант
    «создаётся и завершается DONE» отклонён.
- Логи — SLF4J/AppLog, только `trackId`/`albumId`/коды/статусы; никаких секретов,
  подписанных URL, ключа расшифровки.

### 4. Персистентность

- Миграция `deploy/karaoke-db/62_yandex_music.sql`: таблицы
  `tbl_yandex_music_known_albums` и `tbl_yandex_music_tracks` (схема — data-model),
  UNIQUE-индексы, CHECK статуса, `recordhash` + trigger (как локальная `tbl_search_async`),
  идемпотентный DDL. Применяется вручную на LOCAL-БД; прод-БД не обязательна (karaoke-app
  не на проде); initdb-цепочка с нуля должна проходить.
- Kotlin-сущности `YandexMusicKnownAlbum`, `YandexMusicTrack` (`model/`, `KaraokeDbTable`);
  upsert реестра — явный (UNIQUE-конфликты `save()` глотает). Атомарные операции
  single-flight/baseline — см. § 1/§ 2 (advisory locks + транзакция, точный разбор
  `process_args`, порядок блокировок `author_id` → `album_id`). В
  `tbl_yandex_music_tracks` — статус `DOWNLOADING` и claim-поля `process_id`/
  `claimed_at` (для track-level single-flight).
- **Sync**: таблицы локальные, в `SyncRegistry.all` не добавляются, 8 sync-флагов не
  добавляются (Out of Scope — синхронизация реестра/файлов/прод; пути — admin-машины).
- `Author` не изменяется.

### 5. Админка: API, SSE, Vue

- `YandexMusicController` (`/api/yandex-music`): `GET /state`, `POST /settings`,
  `GET /authors`, `POST /authors/{id}/check`, `POST /albums/{albumId}/download`,
  `POST /albums/resolve-download`, `GET /downloads` (полные контракты —
  `contracts/api-admin.md`). Ошибки 400/404/409 (токен)/503 (внешний API). Токен и
  секреты не возвращаются. `GET /authors` — watched-авторы с непустым `ymId` (без
  фильтра `skip`). `POST /authors/{id}/check` — **синхронный** metadata-запрос с
  таймаутами в потоке HTTP-запроса (обновляет baseline/known/enqueue и возвращает
  список; очередь не блокирует, не фоновый поток и не 202+поллинг). Альбом без
  музыкальных треков: задача не создаётся, ответ `status: "no_music_tracks"` (канон для
  всех эндпоинтов скачивания).
- `KaraokeProperties`: `yandexMusicAutoDownload` (false), `yandexMusicPeriodicCheck`
  (false), `yandexMusicPeriodicCheckIntervalMinutes` (60); регистрация в
  `listKaraokeProperties`; чтение на каждом тике/запросе (без перезапуска).
- SSE: `SseNotificationType.YANDEX_MUSIC_DOWNLOAD("yandexMusicDownload")` + фабрика
  `SseNotification.yandexMusicAlbum(...)`; отправка при завершении/ошибке задачи;
  существующее SSE «Новый альбом» (`MESSAGE`) сохраняется.
- webvue3:
  - маршрут `/yandex-music` (`router/index.js`) и пункт левого меню в `App.vue`;
  - `views/YandexMusicView.vue` + `components/YandexMusic/` (стор/компоненты по образцу
    `StemJobs`/`Processes`, запросы через `promisedXMLHttpRequest`);
  - блоки: статус токена с инструкцией; настройки (2 чекбокса + интервал; lossless и
    параллельность только информационно); ручная команда (выбор watched-автора,
    «Проверить новые альбомы», таблица `direct-albums` с кнопкой «Скачать», поле
    id/ссылки); сводка загрузок (альбом/статус/процент/скачано/пропущено/ошибки);
  - `App.vue` SSE: обработка `YANDEX_MUSIC_DOWNLOAD` → обновление стора/уведомление;
    страница периодически опрашивает `/downloads`, пока есть активные задачи.

### 6. Браузерное расширение

- Каталог `yandex-music-extension/` (MV3, plain JS, без сборки): `manifest.json`,
  `background.js`, `offscreen.html/js`, `content.js/css`, `popup.html/js/css`,
  `common/{naming,signing,crypto,api,storage}.js`, `tests/`, `icons/`.
- OAuth implicit один раз (публичный client_id), захват `access_token` из редиректа,
  хранение в `chrome.storage.local` (без ручного ввода, переживает перезапуск браузера);
  401 → «требуется переавторизация».
- Кнопки «Скачать» у каждого музыкального трека и «Скачать всё» для списка:
  - альбом/плейлист — данные из API (`with-tracks`/`playlist`, primary) и SSR
    (`preloadedAlbum.volumes`/`preloadedPlaylistByUuid.tracks`) как fallback, не только
    из виртуализированного DOM;
  - страница трека — id из URL/`preloadedTrack`;
  - страница артиста — только видимые на странице треки (из DOM) + метаданные через API;
- `get-file-info` с той же подписью/заголовком в WebCrypto, AES-128-CTR в WebCrypto,
  проверка lossless и сигнатуры/контейнера; передача Blob URL из offscreen-документа в
  `chrome.downloads.download` с относительным путём
  `YandexMusic/<автор>/<год> - <альбом>/...` (`saveAs:false`), `cover.jpg` в папке
  альбома; та же схема имён (`common/naming.js`).
- Дедупликация `chrome.storage.local` по `track.id` (отметка после `downloads.onChanged`
  state=`complete`); «Скачать всё» пропускает скачанные, одиночная кнопка позволяет
  перекачку. Ошибки 401/429/5xx/истёкшая ссылка/недоступный трек — как в контракте;
  отчёт в popup/на странице; пакет не обрывается из-за одного трека.
- Расширение не требует Karaoke/локального сервиса (FR-030/SC-009).

### 7. Knowledge SSoT и документация (implement)

- Новый `knowledge/product/features/yandex-music-downloader.md` (per-feature документ,
  FR-009) с ссылками на код/контракты.
- Обновить затронутые компоненты `knowledge/`:
  `processing/components/async-process-queue.md` (новый тип, lane 3/4, задача-альбом),
  `processing/components/karaoke-properties.md` (3 ключа),
  `processing/components/schedulers.md` (новый таймер),
  `integration/components/external-api-clients.md` (клиент Яндекс.Музыки),
  `persistence/domain.md` / `catalog` (таблицы/сущности, локальность, без sync),
  `sse/domain.md` (новый тип события),
  `karaoke-web` (endpoints/страница `/yandex-music`), плюс runbook/инструкция по токену
  (получение/путь/формат/права) без секретов.
- Проверки Knowledge SSoT (`check-ssot-impact.py`, `check-knowledge-structure.sh`,
  `lint-knowledge.py`, `check-feature-doc.sh`) — по правилам проекта.

## Project Structure

### Documentation (this feature)

```text
specs/800-yandex-music-downloader/
├── plan.md              # Этот файл (/speckit.plan)
├── research.md          # Phase 0 — решения/альтернативы/риски
├── data-model.md        # Phase 1 — таблицы, сущности, состояния
├── quickstart.md        # Phase 1 — воспроизводимая валидация
├── contracts/
│   ├── api-admin.md
│   ├── yandex-music-api.md
│   ├── file-layout.md
│   └── extension.md
├── checklists/requirements.md
├── spec.md
└── tasks.md             # Phase 2 — /speckit.tasks (НЕ создаётся здесь)
```

### Source Code (repository root)

```text
karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/
├── KaraokeProcessTypes.kt          # + YANDEX_MUSIC_DOWNLOAD
├── KaraokeProcess.kt               # lane 3/4, постановка задачи-альбома
├── KaraokeProcessWorker.kt         # dispatch ветки; API-вызов unified-сервиса из checkLastAlbum (без Playwright)
├── KaraokeProperties.kt            # 3 новых свойства
├── Constants.kt                    # путь токена, корень, URL API
├── model/
│   ├── YandexMusicKnownAlbum.kt    # KaraokeDbTable → tbl_yandex_music_known_albums
│   └── YandexMusicTrack.kt         # KaraokeDbTable → tbl_yandex_music_tracks
├── services/yandexmusic/
│   ├── YandexMusicTokenProvider.kt
│   ├── YandexMusicApiClient.kt     # metadata + download + HTTP/retry
│   ├── YandexMusicSigner.kt        # HMAC-SHA256 подпись get-file-info
│   ├── YandexMusicNaming.kt        # путь/имена/санитайзинг/коллизии
│   ├── YandexMusicCrypto.kt        # AES-128-CTR, проверка формата
│   ├── YandexMusicDownloadExecutor.kt   # executeYandexMusicDownload, прогресс
│   ├── YandexMusicDownloadService.kt    # загрузка альбома/треков, реестр, обложка
│   ├── YandexMusicAlbumService.kt       # direct-albums, baseline, known, enqueue
│   └── YandexMusicDownloadScheduler.kt  # @Scheduled периодическая проверка
├── controllers/
│   ├── YandexMusicController.kt    # /api/yandex-music/*
│   └── dto/YandexMusicDtos.kt
└── monitor/checks/LaneStalledCheck.kt   # имена новых lane (точечно)

karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/
├── YandexMusicSigningTest.kt
├── YandexMusicTokenProviderTest.kt
├── YandexMusicNamingTest.kt
├── YandexMusicApiClientTest.kt
├── YandexMusicCryptoTest.kt
├── YandexMusicRegistryTest.kt
├── YandexMusicAlbumServiceTest.kt
├── YandexMusicSchedulerTest.kt
├── YandexMusicConcurrencyTest.kt   # album/track single-flight, baseline/enqueue tx, lane ≤2
└── YandexMusicLegacyTriggerTest.kt # checkLastAlbum API-ветка: коды, lastAlbumYm, нет Playwright

deploy/karaoke-db/62_yandex_music.sql    # таблицы + индексы + recordhash triggers

webvue3/src/
├── router/index.js                 # маршрут /yandex-music
├── App.vue                         # пункт меню + SSE case YANDEX_MUSIC_DOWNLOAD
├── views/YandexMusicView.vue
└── components/YandexMusic/         # стор/компоненты страницы

yandex-music-extension/             # MV3, plain JS, без сборки (см. contracts/extension.md)

knowledge/product/features/yandex-music-downloader.md   # per-feature (implement)
knowledge/domains/...               # обновления компонент (implement)
```

**Structure Decision**: изменения backend — в существующем `karaoke-app` (admin-only
сервис, владеет очередью и БД), без нового модуля/сервиса. Frontend — только
`webvue3` (admin). Расширение — отдельный самодостаточный каталог в корне, без
смешивания с `karaoke-public`/`webvue3`. Документация — `specs/800-...` и `knowledge/`.

## Complexity Tracking

> Заполняется только для обоснованных отклонений/осознанных исключений.

| Отклонение / исключение | Почему нужно | Простая альтернатива отклонена |
|---|---|---|
| Новые таблицы (`tbl_yandex_music_known_albums`, `tbl_yandex_music_tracks`) не в `SyncRegistry` и без 8 sync-флагов | Реестр и пути к файлам живут только на admin-машине; синхронизация реестра/файлов в прод и между машинами — Out of Scope спеки; прод-БД не должна получать admin-пути | Добавить sync цели/флаги — расширяет scope, риск утечки admin-путей в прод, конфликт с Out of Scope; таблицы локальные (как cleanup-журнал спеки 739) |
| Отдельный `YandexMusicNaming` вместо `SanitizePath` | `SanitizePath` сохраняет пробелы (парсер `Song.createFromPath` не ломается), но заменяет `&` и `|` на `_`; реальная коллекция `/sm-karaoke/done2` хранит `&` и `|` (например, `Глеб Самойлоff & The MatriXX`, `Дом Кукол/… - Алло | שָׁלוֹם`). Новый naming наследует карту `SanitizePath`, сохраняя `&`/`|` и пробелы | Использовать `SanitizePath` — имена разойдутся с реальной коллекцией по `&`/`|`; см. `contracts/file-layout.md` |
| Два выделенных lane (3, 4) вместо одного | Нужна параллельность ровно 2 без блокировки существующих lane; модель очереди «один lane = один поток» | Один lane + внутренний пул(2) — нарушает модель очереди/невидим монитору; один lane на трек — параллельность 1 |
| Расширение использует `chrome.offscreen` для Blob URL | MV3 service worker не имеет DOM/Blob URL для больших бинарных файлов; нужен путь для `chrome.downloads` | Data URL — большие файлы (десятки МБ) в памяти/строке, риск лимитов; локальный сервис — запрещён FR-030 |
