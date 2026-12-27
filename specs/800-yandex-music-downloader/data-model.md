# Data Model: Скачивание треков Яндекс.Музыки

**Feature**: `800-yandex-music-downloader` | **Date**: 2026-12-27

Миграция: `deploy/karaoke-db/62_yandex_music.sql` (следующий свободный номер после 61;
идемпотентна, применяется вручную на LOCAL-БД, участвует в initdb-цепочке).

## 1. Таблицы БД

### 1.1. `tbl_yandex_music_known_albums` — известные альбомы исполнителей

Хранит множество `album.id`, уже увиденных для автора; основа определения нового
альбома (FR-006/FR-008) и baseline (FR-007).

| Колонка | Тип | Ограничения | Назначение |
|---|---|---|---|
| `id` | `bigint GENERATED ALWAYS AS IDENTITY` | PK | Суррогатный ключ |
| `author_id` | `bigint` | NOT NULL | `tbl_authors.id` (локальный автор) |
| `album_id` | `bigint` | NOT NULL | `album.id` Яндекс.Музыки |
| `title` | `varchar(512)` | NOT NULL DEFAULT '' | Название альбома (для UI) |
| `year` | `int` | NOT NULL DEFAULT 0 | Год релиза |
| `release_date` | `timestamp` | NULL | `releaseDate` (ISO → timestamp) |
| `meta_type` | `varchar(32)` | NOT NULL DEFAULT 'music' | `metaType` (храним только music) |
| `baseline` | `boolean` | NOT NULL DEFAULT false | Запись создана первичным baseline |
| `discovered_at` | `timestamp` | NOT NULL DEFAULT now() | Когда впервые увиден |
| `last_seen_at` | `timestamp` | NOT NULL DEFAULT now() | Когда последний раз встречался в `direct-albums` |
| `recordhash` | `varchar(32)` | NOT NULL DEFAULT '' | Контракт `KaraokeDbTable` |

Ограничения/индексы:
- `UNIQUE (author_id, album_id)` — один альбом у автора один раз;
- `INDEX (album_id)` — поиск по альбому при ручном скачивании/сводке;
- `INDEX (author_id)` — выборка известных автора;
- trigger `recordhash` (по локальному образцу `tbl_search_async`; таблица не в sync).

Сущность Kotlin: `model/YandexMusicKnownAlbum.kt` (`KaraokeDbTable`).
Валидации: `album_id > 0`, `author_id >= 0` (0 — ручной альбом без сопоставленного
автора), `meta_type == "music"` (иные альбомы в таблицу не пишутся).

Правило baseline: если для `author_id` нет ни одной строки — первый успешный обход
вставляет ВСЕ текущие музыкальные альбомы (`baseline = true`) в одной транзакции и не
ставит загрузки. Иначе новый альбом — `album_id`, отсутствующий в наборе известных
автора; после вставки (или постановки загрузки) он считается известным навсегда.
Проверка наличия known и вставка baseline/новых строк выполняются в одной транзакции
под `pg_advisory_xact_lock` (ключ namespace+`author_id`), чтобы одновременные
`checkLastAlbum`/таймер/ручная команда не создавали двойной baseline и дубли known.
Все внешние metadata-вызовы (`direct-albums`, `with-tracks`) выполняются ДО этой
транзакции; транзакция содержит только чтение/запись known/baseline и (для новых
альбомов) вставку цепочек задач. Если постановка не нужна (авто-скачивание выключено
или токен нерабочий), known/baseline обновляются в той же транзакции без вставки задач.

### 1.2. `tbl_yandex_music_tracks` — реестр скачанных/обработанных треков

Основа дедупликации и восстановления (FR-025, FR-021, SC-003).

| Колонка | Тип | Ограничения | Назначение |
|---|---|---|---|
| `id` | `bigint GENERATED ALWAYS AS IDENTITY` | PK | Суррогатный ключ |
| `track_id` | `bigint` | NOT NULL, UNIQUE | `track.id` Яндекс.Музыки (уникальный) |
| `album_id` | `bigint` | NOT NULL | `album.id` Яндекс.Музыки |
| `author_id` | `bigint` | NOT NULL DEFAULT 0 | `tbl_authors.id` (0 — не сопоставлен) |
| `title` | `varchar(512)` | NOT NULL DEFAULT '' | Название трека (UI/отчёт) |
| `file_path` | `varchar(1024)` | NOT NULL DEFAULT '' | Путь ОТНОСИТЕЛЬНО корня `/sm-karaoke/work/yandex-music/` |
| `status` | `varchar(32)` | NOT NULL | `DOWNLOADING` / `DOWNLOADED` / `SKIPPED` / `ERROR` (CHECK) |
| `reason` | `text` | NULL | Причина пропуска/ошибки (без секретов) |
| `codec` | `varchar(32)` | NOT NULL DEFAULT '' | Фактический кодек итогового файла (в приложении после конвертации — `flac`) |
| `file_size` | `bigint` | NOT NULL DEFAULT 0 | Размер итогового файла, байт |
| `downloaded_at` | `timestamp` | NULL | Время успешной загрузки |
| `updated_at` | `timestamp` | NOT NULL DEFAULT now() | Время последнего изменения записи |
| `process_id` | `bigint` | NOT NULL DEFAULT 0 | Владелец claim (id задачи `tbl_processes`; 0 — claim нет) |
| `claimed_at` | `timestamp` | NULL | Время установки claim |
| `recordhash` | `varchar(32)` | NOT NULL DEFAULT '' | Контракт `KaraokeDbTable` |

Ограничения/индексы:
- `UNIQUE (track_id)`;
- `INDEX (album_id)`, `INDEX (author_id)`, `INDEX (status)`, `INDEX (process_id)`;
- `CHECK (status IN ('DOWNLOADING','DOWNLOADED','SKIPPED','ERROR'))`;
- trigger `recordhash` (локальная таблица, не в sync).

Сущность Kotlin: `model/YandexMusicTrack.kt` (`KaraokeDbTable`).

Правила:
- `status = DOWNLOADED` ставится ТОЛЬКО после успешной проверки файла (ffprobe/формат),
  конвертации в нативный FLAC (приложение) и атомарного переноса под итоговое имя;
- `SKIPPED` — трек осознанно пропущен (нет lossless, недоступен в регионе, не музыка);
  `reason` заполнен, `downloaded_at` NULL;
- `ERROR` — сбой загрузки трека (сеть/повреждение/диск); `reason` заполнен;
- `DOWNLOADING` — активный claim на загрузку трека процессом `process_id`; это НЕ
  успешная загрузка и НЕ запись для skip по реестру;
- **skip-логика** при повторной обработке альбома: если запись есть,
  `status = DOWNLOADED` и файл `корень + file_path` существует → трек НЕ перекачивается;
  если файла нет (даже при `DOWNLOADED`) → перекачивается (SC-003). Записи `SKIPPED`/
  `ERROR` при следующем запуске обрабатываются заново (могут быть снова пропущены с
  причиной);
- upsert по `track_id`: вставка/обновление через явный SQL/проверку существования,
  т.к. `KaraokeDbTable.save()` глотает UNIQUE-конфликты;
- строки не удаляются автоматически (FR-024); ручное удаление — вне scope.

**Track-level single-flight (claim, FR-013):**
- Перед сетевыми вызовами по треку `YandexMusicDownloadService`/executor выполняет
  короткую транзакцию под `pg_advisory_xact_lock` по namespace+`trackId`
  (`hashtextextended('yandex_music:track:' || trackId, 0)`). В ней проверяет запись
  `tbl_yandex_music_tracks` по `track_id`:
  - `DOWNLOADED` + файл существует → skip (глобальный дедуп: один файл на `track.id`);
  - `DOWNLOADING` и `process_id` — активный (`CREATING`/`WAITING`/`WORKING`, не deleted)
    чужой процесс → skip без дубля (для этого альбома трек не скачивается);
  - `DOWNLOADING` и процесс-владелец неактивен/умер/терминален (или отсутствует) →
    перезахват: `process_id = текущий`, `claimed_at = now()`;
  - иначе (нет строки, `SKIPPED`, `ERROR`, `DOWNLOADED` без файла) → записать/обновить
    строку `DOWNLOADING` с `process_id` текущей задачи и `claimed_at = now()`; commit.
  - Claim владельца, совпадающего с текущим процессом, считается своим (продолжение
    после рестарта); владелец-чужой активный → skip.
- Вне транзакции выполняются `get-file-info`, скачивание, расшифровка, `ffprobe`,
  конвертация в нативный FLAC (как при импорте из папки) и атомарный перенос; после
  результата — короткая транзакция: статус
  `DOWNLOADED`/`SKIPPED`/`ERROR`, соответствующие поля/`reason`, снять claim
  (`process_id = 0`, `claimed_at = NULL`), commit.
- Глобальный дедуп по `track_id` сохраняется: `UNIQUE(track_id)` и один итоговый файл
  на `track.id` (решение KARAOKE-477 Q4). Трек из второго альбома, уже скачанный по
  одному `track.id`, пропускается; путь остаётся в альбоме первой загрузки.

### 1.3. Связи

- `YandexMusicKnownAlbum.author_id` → `tbl_authors.id` (логическая связь; FK не
  ставим, чтобы локальные таблицы не ломали sync/удаление авторов; при отсутствии
  автора `author_id = 0` только для ручного альбома);
- `YandexMusicTrack.album_id` → логически `YandexMusicKnownAlbum.album_id`
  (альбом может быть добавлен в known при ручном скачивании);
- `YandexMusicTrack.track_id` — идентификатор Яндекса, не FK.

### 1.4. Очередь (`tbl_processes`, существующая таблица — без миграции)

Задача загрузки альбома:

| Поле | Значение |
|---|---|
| `process_type` | `YANDEX_MUSIC_DOWNLOAD` |
| `process_status` | `CREATING` → `WAITING` → `WORKING` → `DONE`/`ERROR` |
| `song_id` | `0` |
| `thread_id` | `3` (`THREAD_LANE_YANDEX_MUSIC_A`) или `4` (`THREAD_LANE_YANDEX_MUSIC_B`) |
| `process_args` | `[["runFunctionWithArgs","yandexMusicDownload","albumId=<id>","authorId=<Author.id>"]]` |
| `process_name` | `[YM] <автор> — <альбом>` |
| `process_description` | исходно «Скачивание альбома <albumId>»; в конце — итог/ошибка |
| `process_priority` | обычный приоритет (например `1`) |

**Атомарный single-flight**: проверка активной задачи и вставка цепочки — в одной
транзакции под `pg_advisory_xact_lock` (ключ namespace+`albumId`, например
`hashtextextended('yandex_music:album:' || albumId, 0)`). Внутри транзакции
загружаются активные (`CREATING`/`WAITING`/`WORKING`, `deleted_at IS NULL`) задачи
типа `YANDEX_MUSIC_DOWNLOAD`; `process_args` разбирается как JSON и `albumId`
сравнивается **точно как число** (не подстрокой `LIKE '%albumId=1%'`). При наличии
активной задачи с тем же `albumId` возвращается её id, иначе цепочка вставляется в той
же транзакции/на том же соединении. Терминальные `DONE`/`ERROR` не блокируют новую
постановку; откат транзакции означает, что постановка не выполнена. Порядок блокировок:
`author_id` → `album_id` (альбомы по возрастанию), чтобы исключить взаимоблокировки.
При автообнаружении эта операция выполняется внутри той же транзакции, что и
обновление known/baseline (сначала author-lock, затем album-lock по возрастанию), —
так исключается потеря постановки между фиксацией known и вставкой цепочки. Ручное
скачивание берёт author-lock (для `author_id`, включая 0) → album-lock в том же
порядке.
Все внешние metadata-вызовы выполняются ДО этой транзакции; при ошибке/откате
транзакции known/baseline и вставка цепочек откатываются вместе — окна «known записан,
задача не поставлена» нет. Если авто-скачивание выключено или токен нерабочий,
known/baseline обновляются в той же транзакции без вставки цепочек.

## 2. Настройки (KaraokeProperties)

| Ключ | Тип | Default | Назначение |
|---|---|---|---|
| `yandexMusicAutoDownload` | Boolean | `false` | Авто-скачивание новых альбомов watched-авторов |
| `yandexMusicPeriodicCheck` | Boolean | `false` | Включить отдельную периодическую проверку |
| `yandexMusicPeriodicCheckIntervalMinutes` | Int | `60` | Интервал периодической проверки, минуты (≥1) |

Читаются на каждом тике/запросе, сохраняются штатным механизмом свойств (без restart).
Качество (lossless) и параллельность (2) не настраиваются.

## 3. Состояния и переходы

### 3.1. Статус токена (in-memory + производный)

```
MISSING (нет файла) ──файл появился──► OK
INVALID (пусто/несколько строк/мусор) ──файл исправлен──► OK
OK ──HTTP 401──► UNAUTHORIZED ──содержимое файла изменилось──► OK
OK ──запрос успешен──► OK
```
Секретное значение токена не хранится в БД/логах/UI; статус и инструкция — публичны.

### 3.2. Задача загрузки альбома

```
(обнаружен новый album.id / ручная команда)
   ├─ нет музыкальных треков (with-tracks, track.type == music) → задача НЕ создаётся;
   │  ручной API/UI возвращает status "no_music_tracks" (альбом остаётся известным)
   └─► (есть музыкальные треки) createChain → WAITING (lane 3/4)
        └─► WORKING (claimForWorking)
             ├─ треки обрабатываются последовательно:
             │    claim(DOWNLOADING, process_id) → get-file-info → проверка lossless →
             │    download URL → AES-CTR decrypt → ffprobe/проверка → atomic move →
             │    фиксация DOWNLOADED/SKIPPED/ERROR и снятие claim
             ├─ 401 → ERROR («требуется переавторизация»)
             ├─ диск/нет прав → ERROR
             ├─ сеть/5xx после ретраев → трек ERROR / задача ERROR при фатальном сбое
             └─ все треки обработаны (DOWNLOADED/SKIPPED) → DONE + итог в описании
```
Итог в `process_description`/SSE: `downloaded`, `skipped`, `failed`, `total`.
Восстановление после рестарта: `setWorkingToWaiting` переводит `WORKING → WAITING`;
задача перезапускается; claim, оставленный умершим/перезапущенным процессом,
перехватывается (см. §1.2), `DOWNLOADED` с существующим файлом пропускается,
`DOWNLOADED` без файла и `SKIPPED`/`ERROR` обрабатываются заново; частичные файлы в
`.tmp` не в реестре и не под итоговым именем.

### 3.3. Трек (реестр)

```
(нет записи/нужен claim) ──claim──► DOWNLOADING (process_id, claimed_at)
        ├─► DOWNLOADED (файл проверен и атомарно перенесён; claim снят)
        ├─► SKIPPED   (reason: NO_LOSSLESS | UNAVAILABLE | NOT_MUSIC; claim снят)
        └─► ERROR     (reason: сеть/сбой/диск/повреждение; claim снят)
```
`DOWNLOADED` + файл на диске → skip; `DOWNLOADED` без файла → повторная загрузка;
`DOWNLOADING` с активным чужим `process_id` → skip без дубля; claim неактивного
владельца → перезахват; `SKIPPED`/`ERROR` → повтор при следующем запуске альбома.
Один итоговый файл на `track.id` (глобальный дедуп); повторный трек из другого
альбома не скачивается.

## 4. DTO/представления (админ-API)

Полные JSON-контракты — `contracts/api-admin.md`.

- `TokenStatus`: `{status: "OK"|"MISSING"|"INVALID"|"UNAUTHORIZED", message, instruction}`.
- `Settings`: `{autoDownload: boolean, periodicCheck: boolean, intervalMinutes: number}`.
- `WatchedAuthor`: `{id, author, ymId}`.
- `AlbumItem`: `{albumId, title, year, releaseDate, metaType, trackCount, known,
  baseline, downloadState: "idle"|"active"|"downloaded"|"error", processId?, message?}`.
- `DownloadSummary`: список по альбомам: `{albumId, title, authorId, authorName, year,
  status, processId?, percentage?, downloaded, skipped, failed, total, lastError,
  updatedAt}`.
- SSE `YANDEX_MUSIC_DOWNLOAD`: `{albumId, authorId, authorName, albumTitle,
  status: "DONE"|"ERROR", downloaded, skipped, failed, total, message}`.

## 5. Валидации и инварианты

- `albumId`/`trackId` — положительные целые; id/ссылка из UI парсится до `long`.
- В `tbl_yandex_music_known_albums` — только `metaType=music`; `also-albums` не
  попадают.
- В реестре треков — только `track.type=music` (подкасты/аудиокниги не создают записей
  или создаются как `SKIPPED` с причиной `NOT_MUSIC`, не скачиваются; итоговое правило:
  не скачиваются и не считаются успешными).
- `file_path` — относительный путь, не выходящий за корень (защита от `..`/абсолютных
  путей; проверка при построении имени).
- `Author` не изменяется; `lastAlbumYm`/`lastAlbumProcessed` — только отображение.
- Круг авторов для обнаружения/скачивания: `Author.watched=true` и непустой `ymId`;
  фильтр `Author.skip` НЕ применяется (тот же круг, что у `checkLastAlbum`/FR-004),
  отдельный флаг наблюдаемости/пропуска не вводится.
- Single-flight и baseline атомарны (advisory lock + транзакция): album-level — по
  `albumId` в `process_args` (точное число, не подстрока), track-level — claim в
  `tbl_yandex_music_tracks.status` с `process_id`/`claimed_at`; внешние metadata/сетевые
  вызовы — вне транзакций claim/known/enqueue.
- Таблицы вне `SyncRegistry` и без sync-флагов (локальность данных; sync — Out of Scope).
- Никаких токенов/подписанных URL/ключей в БД и логах.
