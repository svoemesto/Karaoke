---
description: "Task list for feature 800-yandex-music-downloader"
---

# Tasks: Скачивание треков Яндекс.Музыки (приложение Karaoke + браузерное расширение)

**Input**: Design documents from `/home/nsa/Karaoke/specs/800-yandex-music-downloader/`

**Prerequisites**: `plan.md`, `spec.md`, `research.md`, `data-model.md`, `contracts/`, `quickstart.md`, конституция `.specify/memory/constitution.md`

**Tests**: Тесты включены по плану (`research.md` R-011, `plan.md` §3/§9). Задачи с тестами помечены и привязаны к своим user stories; тесты спорных/ошибочных сценариев пишутся до соответствующей реализации (TDD).

**Organization**: Задачи сгруппированы по user stories, чтобы каждую историю можно было реализовать и проверить независимо. Все пути — относительно корня `/home/nsa/Karaoke`.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: можно выполнять параллельно (разные файлы, нет зависимости от незавершённых задач)
- **[Story]**: `[US1]`…`[US5]` — только в фазах user stories; у Setup/Foundational/Polish story-метки нет
- В описании каждой задачи — точный путь к файлу/файлам

## Path Conventions

- Backend: `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/` и тесты `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/`
- Миграции: `deploy/karaoke-db/`
- Admin frontend: `webvue3/src/`
- Расширение: `yandex-music-extension/`
- Документация/контракты: `specs/800-yandex-music-downloader/`, `knowledge/`

---

## Phase 1: Setup

**Purpose**: Подготовка рабочего окружения и общих констант; сюда же вынесена DDL-миграция схемы (общая для всех историй).

- [x] T001 Проверить ветку `800-yandex-music-downloader`, чистоту рабочего дерева и предусловия из `specs/800-yandex-music-downloader/quickstart.md` (`GRADLE_USER_HOME=/home/nsa/Karaoke/.gradle`, команды frontend из `webvue3/`); создать новые пакеты/каталоги `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/`, `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/`, `yandex-music-extension/`
- [x] T002 [P] Создать объект констант `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicConfig.kt`: путь токена `/sm-karaoke/system/yandex_music_token.txt`, корень `/sm-karaoke/work/yandex-music/`, metadata base `https://api.music.yandex.ru`, download base `https://api.music.yandex.net`, десктопный заголовок/версия и sign-key из research-470/473 (не логировать значения), таймауты/лимиты ретраев
- [x] T003 [P] Создать идемпотентную миграцию `deploy/karaoke-db/62_yandex_music.sql`: таблицы `tbl_yandex_music_known_albums` и `tbl_yandex_music_tracks` (колонки, `UNIQUE`, индексы, `CHECK` статуса, `recordhash` + trigger) по `specs/800-yandex-music-downloader/data-model.md`; в `tbl_yandex_music_tracks` — статус `DOWNLOADING` в CHECK и claim-поля `process_id bigint NOT NULL DEFAULT 0`, `claimed_at timestamp NULL`, индекс по `process_id`; без `SyncRegistry`/sync-флагов; DDL пригоден для initdb-цепочки

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: Общие модели, настройки, токен, подпись/крипто/именование, HTTP-клиент, тип очереди и SSE-тип. Без этого нельзя начинать user stories.

**⚠️ CRITICAL**: Пока фаза не завершена, реализацию user stories не начинать.

- [x] T004 [P] Создать `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/YandexMusicKnownAlbum.kt` — сущность `KaraokeDbTable` для `tbl_yandex_music_known_albums` (поля по `data-model.md` §1.1; `getTableName()`, `loadList`/upsert-хелперы с явной обработкой UNIQUE; хелперы пригодны для вызова внутри общей транзакции detection→enqueue без собственного commit)
- [x] T005 [P] Создать `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/YandexMusicTrack.kt` — сущность `KaraokeDbTable` для `tbl_yandex_music_tracks` (поля по `data-model.md` §1.2, включая `status=DOWNLOADING`, `process_id`, `claimed_at`; `getTableName()`, хелперы чтения/upsert без опоры на `save()` для UNIQUE-конфликтов и claim/release-хелперы для коротких транзакций под advisory lock `track_id`)
- [x] T006 Добавить тип `YANDEX_MUSIC_DOWNLOAD` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/KaraokeProcessTypes.kt`
- [x] T007 Добавить lane-константы `THREAD_LANE_YANDEX_MUSIC_A = 3`, `THREAD_LANE_YANDEX_MUSIC_B = 4` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/KaraokeProcess.kt` (существующие lane не менять)
- [x] T008 [P] Зарегистрировать в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/KaraokeProperties.kt` (в `listKaraokeProperties`) три ключа: `yandexMusicAutoDownload` (Boolean, false), `yandexMusicPeriodicCheck` (Boolean, false), `yandexMusicPeriodicCheckIntervalMinutes` (Int, 60)
- [x] T009 [P] Реализовать `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicTokenProvider.kt`: чтение файла при каждом обращении, парсинг `access_token`/redirect-фрагмента/части до `&`, статусы `OK`/`MISSING`/`INVALID`/`UNAUTHORIZED`, перечитывание после обновления файла; токен не логировать/не отдавать в UI/БД
- [x] T010 [P] Реализовать `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicSigner.kt`: `sign = Base64(HMAC-SHA256(desktopSignKey, ts+trackId+quality+codecsWithoutCommas+transport))` без `=`
- [x] T011 [P] Реализовать `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicCrypto.kt`: AES-128-CTR (ключ hex, нулевой IV), проверка фактического lossless-контейнера/кодека и магических заголовков
- [x] T012 [P] Реализовать `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicNaming.kt`: путь по схеме коллекции, санитайзинг (та же карта, что `SanitizePath`, но `&`/`|` и пробелы сохраняются), обрезка/лимит 255 байт, защита от выхода за корень, суффикс коллизии ` [track <id>]` (см. `contracts/file-layout.md`)
- [x] T013 Реализовать `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicApiClient.kt`: metadata-методы (`direct-albums` с пагинацией, `with-tracks`, при необходимости `POST /tracks`/`playlist`/`tracks/full-info`) на `api.music.yandex.ru`; download `get-file-info` с OAuth/HMAC/десктопным заголовком на `api.music.yandex.net`; классификация 401/429/5xx/истёкшей ссылки/preview/lossy/unavailable, базовые повторы с backoff; инжектируемые base URL/sleeper для тестов; без логирования секретов
- [x] T014 [P] Добавить тип SSE `YANDEX_MUSIC_DOWNLOAD` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/SseNotificationType.kt` и фабрику/сообщение `yandexMusicAlbum` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/SseNotification.kt` (payload по `contracts/api-admin.md`; существующие типы не менять)
- [x] T015 [P] Написать unit-тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicSigningTest.kt`: порядок полей, `codecs` без запятых, base64 без padding, тестовый ключ
- [x] T016 [P] Написать unit-тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicNamingTest.kt`: схема, двузначный номер, год/расширения, сохранение пробелов/`&`/`|`, замены `! ? : * $ '`, совместимость с regex `Song.createFromPath`, коллизия и 255 байт
- [x] T017 [P] Написать unit-тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicCryptoTest.kt`: AES-128-CTR (синтетические данные), распознавание FLAC/FLAC-MP4 и отказ для preview/повреждённого файла

**Checkpoint**: Foundation ready — user stories can start after this phase.

---

## Phase 3: User Story 1 — Автоматическое скачивание нового альбома наблюдаемого исполнителя (Priority: P1) 🎯 MVP

**Goal**: При включённом авто-скачивании новый музыкальный альбом watched-автора (по `album.id` из `direct-albums`) автоматически ставится в общую очередь и скачивается в lossless с путями коллекции, `cover.jpg`, реестром и без повторных загрузок; baseline не скачивается автоматически; подкасты/аудиокниги исключаются; `checkLastAlbum` сохраняет тумблер/бэкофф/`lastAlbumYm`/SSE «Новый альбом», но обнаружение идёт через API без Playwright.

**Independent Test**: Включить `yandexMusicAutoDownload`, выполнить обход автора с новым `album.id` (и отдельно baseline) — задача `YANDEX_MUSIC_DOWNLOAD` появляется в очереди, музыкальные треки лежат в `/sm-karaoke/work/yandex-music/...` с `cover.jpg` и lossless-кодеком, реестр заполнен; повторный запуск ничего не перекачивает; подкасты/аудиокниги отсутствуют; существующий `checkLastAlbum` продолжает обновлять `lastAlbumYm` и слать SSE «Новый альбом».

### Tests for User Story 1

- [x] T018 [P] [US1] Написать тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicAlbumServiceTest.kt`: baseline (все текущие известны, автозагрузки нет), новый `album.id` при auto-download on/off, подкасты/аудиокниги и `also-albums` игнорируются, `metaType`/`track.type` фильтры, альбом без музыкальных треков → задача не создаётся/`no_music_tracks`, токен-гейт
- [x] T019 [P] [US1] Написать тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicRegistryTest.kt`: `DOWNLOADED` + файл есть → skip; запись есть, файла нет → перекачка; `SKIPPED`/`ERROR` → повтор; upsert по `track_id` без дублей; `DOWNLOADING` с активным чужим `process_id` → skip без дубля; claim неактивного/умершего владельца → перезахват; один итоговый файл на `track.id` (глобальный дедуп)
- [x] T020 [P] [US1] Написать тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicConcurrencyTest.kt`: два параллельных enqueue одного `albumId` → одна цепочка; точное сравнение `albumId` (`1` ≠ `12`); параллельные проверки одного автора → один baseline/known; известные/baseline и постановка задачи в одной транзакции: откат не оставляет known без задачи, auto-off/token-гейт обновляет known без вставки цепочки; два альбома/триггера с одним `track.id` одновременно → одна загрузка (track-level claim); выбор lane 3/4, одновременно `WORKING` ≤2 задач/загрузок и неблокирование существующих lane
- [x] T021 [P] [US1] Написать тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicLegacyTriggerTest.kt`: API-ветка `checkLastAlbum` — коды `1/0/-1/-2`, обновление `lastAlbumYm`, сохранение `lastAlbumProcessed`-семантики и SSE-триггера, отсутствие вызова Playwright-функций в мониторинге

### Implementation for User Story 1

- [x] T022 [P] [US1] Реализовать в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicAlbumService.kt` обнаружение через `direct-albums`: загрузка/пагинация, фильтр `metaType=music` и `track.type=music`, `also-albums` не используется; **все внешние metadata-вызовы (`direct-albums`, `with-tracks`) до транзакции**; затем одна транзакция/одно соединение под `pg_advisory_xact_lock` по `author_id` и по `albumId` новых альбомов (в возрастающем порядке) обновляет baseline/known (проверка отсутствия known/вставка/`last_seen_at`) и (через T023) вставляет цепочки задач; commit/rollback единый; круг авторов `watched && ymId != ""` (без `skip`); проверка `with-tracks`: нет музыкальных треков → задача не создаётся (`no_music_tracks`); авто-постановка только при `yandexMusicAutoDownload=true` и рабочем токене; если постановка не нужна (auto-off/token-гейт), known обновляется в той же транзакции без вставки задачи; KDoc + `@see knowledge/product/features/yandex-music-downloader.md` для публичных API
- [x] T023 [US1] Реализовать в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicAlbumService.kt` атомарный single-flight постановки задачи **в той же транзакции/соединении, что T022** (author-lock → album-lock по возрастанию `albumId`): загрузка активных `YANDEX_MUSIC_DOWNLOAD`, разбор `process_args` как JSON и точное сравнение числового `albumId` (не LIKE-подстрока), вставка одношаговой цепочки/`createChain` в той же транзакции, выбор lane 3/4 по числу активных задач; откат транзакции откатывает и known/baseline, и цепочки (окна «known записан, задача не поставлена» нет); внешние вызовы — только до транзакции; KDoc + `@see knowledge/product/features/yandex-music-downloader.md`
- [x] T024 [P] [US1] Реализовать в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadService.kt` конвейер трека: перед сетевыми вызовами — короткая транзакция claim по `track_id` (advisory lock namespace+trackId, `DOWNLOADED`+файл → skip, активный чужой `DOWNLOADING` → skip, неактивный/умерший чужой claim или совпадение с текущим процессом после рестарта → перезахват, иначе `DOWNLOADING`/`process_id`/`claimed_at`); `with-tracks` → фильтр музыки → `get-file-info` → проверка фактических `quality=lossless` и `codec ∈ {flac, flac-mp4}` → скачивание `urls[]` → AES-CTR (при `encraw`) → проверка `ffprobe` через `runCommand` → конвертация в нативный FLAC (как при импорте из папки) → атомарный перенос из `.tmp` под итоговое имя `.flac`; после результата — короткая транзакция `DOWNLOADED`/`SKIPPED`/`ERROR` со снятием claim (`process_id=0`, `claimed_at=NULL`); сетевые вызовы вне транзакций; preview/lossy/недоступный трек пропускается с причиной, без сохранения как успешного; тексты/теги в файл не встраиваются; KDoc + `@see knowledge/product/features/yandex-music-downloader.md`
- [x] T025 [US1] Реализовать в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadService.kt` реестр/обложку/коллизии: upsert `tbl_yandex_music_tracks` по `track_id`, фиксация финальных статусов `DOWNLOADED`/`SKIPPED`/`ERROR` и снятие claim, skip-логика `DOWNLOADED`+файл/перекачка при отсутствии файла, глобальный дедуп: один итоговый файл на `track.id` (трек того же `track.id` из другого альбома пропускается), `cover.jpg` в папку альбома (идемпотентно, ошибка — предупреждение), разрешение коллизий `YandexMusicNaming` без перезаписи чужого файла, итоговые счётчики/статусы для отчёта; автоматической очистки/ротации нет (только ручное удаление); KDoc + `@see knowledge/product/features/yandex-music-downloader.md`
- [x] T026 [US1] Реализовать `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadExecutor.kt`: точка входа `executeYandexMusicDownload(params, onProgress)`, разбор `albumId`/`authorId`, последовательная загрузка треков, прогресс 0–100 через callback, итоговое описание процесса, отправка SSE `YANDEX_MUSIC_DOWNLOAD` при `DONE`/`ERROR`, статусы `DONE`/`ERROR` по правилам (401/диск/фатальные — `ERROR`; успешно обработанные/пропущенные — `DONE`); KDoc + `@see knowledge/product/features/yandex-music-downloader.md`
- [x] T027 [US1] Подключить диспетчеризацию задачи: ветка `YANDEX_MUSIC_DOWNLOAD` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/KaraokeProcessWorker.kt` (`executeStep`) и ветка `"yandexMusicDownload"` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/Utils.kt` (`runFunctionWithArgs`) с вызовом `executeYandexMusicDownload`/`YandexMusicDownloadExecutor`; KDoc + `@see knowledge/product/features/yandex-music-downloader.md` для публичных API
- [x] T028 [US1] Реализовать в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicAlbumService.kt` API-метод `checkLegacyTrigger` для `checkLastAlbum`: выбор автора через `getAuthorForRequest` (watched, `ymId != ""`, ротация `lastAlbumYm == lastAlbumProcessed`), получение свежего музыкального альбома из `direct-albums` до транзакции, обновление `lastAlbumYm`, коды результата `1/0/-1/-2` (ветка `-3` существующая), обновление known/enqueue по `album.id` в общей транзакции T022/T023, локальный try/catch с `AppLog.error` + `SseNotification.error`/`SNS.send`; KDoc + `@see knowledge/product/features/yandex-music-downloader.md`
- [x] T029 [US1] Заменить вызов Playwright-поиска в ветке `if (Karaoke.checkLastAlbum)` `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/KaraokeProcessWorker.kt` на `checkLegacyTrigger` из `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicAlbumService.kt`: сохранить тумблер `Karaoke.checkLastAlbum`, `requestNewSongTimeoutMs`/бэкофф, поля `lastAlbumYm`/`lastAlbumProcessed`, SSE `MESSAGE` «Новый альбом» при `reason == 1`; существующий Playwright-код вне этого пути не удалять, но в мониторинге не вызывать; KDoc + `@see knowledge/product/features/yandex-music-downloader.md` для затронутых публичных API

**Checkpoint**: US1 independently functional and testable (MVP).

---

## Phase 4: User Story 2 — Ручная проверка и скачивание из админки (Priority: P1)

**Goal**: Страница `/yandex-music` в админке: статус токена, настройки (авто/периодичность/интервал; lossless и параллельность — только информация), выбор watched-автора, «Проверить новые альбомы» со списком `direct-albums` и кнопкой на каждый альбом, поле id/ссылки, сводка статусов/прогресса/ошибок; те же задачи видны в общей очереди; SSE приходит на страницу.

**Independent Test**: Открыть `/yandex-music` (пункт левого меню), увидеть статус токена/настройки, выбрать watched-автора, выполнить «Проверить новые альбомы», запустить скачивание кнопкой и по id/ссылке; проверить, что задача появилась в `/processes`, статусы/ошибки/прогресс отображаются на странице, SSE обновляет сводку.

### Tests for User Story 2

- [x] T030 [P] [US2] Написать тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicApiContractTest.kt`: контракт DTO/эндпоинтов `/api/yandex-music/state|settings|authors|authors/{id}/check|albums/{albumId}/download|albums/resolve-download|downloads` (статусы 200/400/404/409/503, `no_music_tracks`, `processId: null`, синхронный ответ check, отсутствие токена в ответе)

### Implementation for User Story 2

- [x] T031 [US2] Создать DTO `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/dto/YandexMusicDtos.kt` по `contracts/api-admin.md` (TokenStatus, Settings, WatchedAuthor, AlbumItem, DownloadSummary, запросы settings/check/resolve); KDoc + `@see knowledge/product/features/yandex-music-downloader.md`
- [x] T032 [US2] Реализовать `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/YandexMusicController.kt` (`@RequestMapping("/api/yandex-music")`): `GET /state`, `POST /settings` (валидация интервала ≥1), `GET /authors` (watched + непустой ymId, без `skip`), `POST /authors/{id}/check` — синхронный metadata-запрос с таймаутами и обновлением known/enqueue, `POST /albums/{albumId}/download` (проверка `metaType=music`, `with-tracks`, `no_music_tracks` без создания задачи, 409 при отсутствии/невалидном токене, атомарный single-flight), `POST /albums/resolve-download` (парсинг id/URL, автор по `album.artists[0].id`/`Author.ymId`), `GET /downloads` (сводка по альбомам/трекам + активные процессы; `DOWNLOADING` не считается `downloaded`, показывается как активный трек); токены/секреты не возвращать; KDoc + `@see knowledge/product/features/yandex-music-downloader.md`
- [x] T033 [P] [US2] Добавить понятные имена новых lane 3/4 в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/monitor/checks/LaneStalledCheck.kt`
- [x] T034 [P] [US2] Добавить тип `YANDEX_MUSIC_DOWNLOAD` в фильтр/подписи админской очереди: `webvue3/src/components/Processes/filter/ProcessesFilterModal.vue` (и связанные опции типа, если перечислены в том же модуле)
- [x] T035 [P] [US2] Создать store `webvue3/src/components/YandexMusic/store.js`: состояние токена/настроек/авторов/альбомов/сводки, действия API через `promisedXMLHttpRequest` (`lib/utils.js`), обработка ошибок/загрузки, обновление по SSE
- [x] T036 [P] [US2] Создать компонент `webvue3/src/components/YandexMusic/YandexMusicSettingsPanel.vue`: статус токена (`OK/MISSING/INVALID/UNAUTHORIZED`) с инструкцией переавторизации без токена; чекбоксы авто-скачивания и периодической проверки, поле интервала (мин), кнопка сохранения; lossless и параллельность 2 — только информационно
- [x] T037 [P] [US2] Создать компонент `webvue3/src/components/YandexMusic/YandexMusicManualPanel.vue`: выбор watched-автора, кнопка «Проверить новые альбомы», таблица `direct-albums` (название/год/тип/known/состояние, кнопка «Скачать»), поле «id альбома или ссылка» + кнопка скачивания; отображение `no_music_tracks`/ошибок токена
- [x] T038 [P] [US2] Создать компонент `webvue3/src/components/YandexMusic/YandexMusicDownloadsPanel.vue`: сводка по альбомам/трекам (статус/процент/скачано/пропущено/ошибки/последняя ошибка/ссылка на процесс), периодический опрос `/downloads` при активных задачах, обработка SSE-обновлений
- [x] T039 [US2] Создать `webvue3/src/views/YandexMusicView.vue`: композиция панелей настроек/ручной команды/сводки, подключение store
- [x] T040 [US2] Добавить маршрут `/yandex-music` в `webvue3/src/router/index.js`, пункт левого меню «Яндекс.Музыка» и обработку SSE `YANDEX_MUSIC_DOWNLOAD` (существующее `MESSAGE` «Новый альбом» не менять) в `webvue3/src/App.vue`

**Checkpoint**: US2 independently functional and testable; `/yandex-music` и `/processes` показывают одну и ту же задачу.

---

## Phase 5: User Story 3 — Периодическая проверка новых альбомов (Priority: P2)

**Goal**: Отдельный таймер с интервалом N минут (по умолчанию 60, выключен по умолчанию) обходит всех watched-авторов с непустым `ymId` (без фильтра `skip`) и добирает пропущенные альбомы; `checkLastAlbum` продолжает работать как отдельный триггер со своим тумблером/бэкоффом.

**Independent Test**: Включить `yandexMusicPeriodicCheck` и короткий интервал, добавить новый `album.id` у watched-автора — в течение цикла задача поставлена; при выключенной проверке тик ничего не делает; `checkLastAlbum` остаётся отдельным тумблером.

### Tests for User Story 3

- [x] T041 [P] [US3] Написать тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicSchedulerTest.kt`: выключенная проверка — no-op, интервал берётся из `KaraokeProperties`, защита от параллельного тика (`AtomicBoolean`), обход всех watched-авторов с `ymId` (без `skip`), ошибка одного автора не прерывает цикл

### Implementation for User Story 3

- [x] T042 [US3] Реализовать `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadScheduler.kt`: `@Scheduled(fixedDelay = 60_000L)` + ручная проверка `yandexMusicPeriodicCheck` и `now - lastRun >= intervalMinutes*60_000`, `AtomicBoolean` от наложения, обход watched-авторов с непустым `ymId` (без `skip`) через `YandexMusicAlbumService.checkAuthor`, локальные try/catch с `AppLog`/SSE-ошибкой, без связи с тумблером/бэкоффом `checkLastAlbum`

**Checkpoint**: Три триггера (`checkLastAlbum`, периодический таймер, ручная команда) сходятся в единый сервис, период отдельно настраивается.

---

## Phase 6: User Story 4 — Скачивание треков с текущей страницы Яндекс.Музыки через расширение (Priority: P2)

**Goal**: Самостоятельное MV3-расширение `yandex-music-extension/` (plain JS, без сборки) с OAuth implicit, `chrome.storage.local`, `chrome.downloads`, кнопками у треков/«скачать всё», данными из API/SSR, именами по той же схеме и дедупликацией; не требует запущенного Karaoke.

**Independent Test**: Установить `yandex-music-extension/` распакованным, авторизоваться, открыть альбом/плейлист/трек/артист — кнопки работают, файлы в `Downloads/YandexMusic/...` по схеме, `cover.jpg` в папке, повторное «скачать всё» пропускает скачанные, на странице артиста скачиваются только видимые треки, при выключенном Karaoke всё работает.

### Tests for User Story 4

- [x] T043 [P] [US4] Написать Node-тест `yandex-music-extension/tests/naming.test.js`: та же схема имён/санитайзинг (пробелы, `&`, `|`, замены `! ? : * $ '`), коллизии, совместимость с форматом коллекции
- [x] T044 [P] [US4] Написать Node-тест `yandex-music-extension/tests/signing.test.js`: HMAC-SHA256 подпись `get-file-info` (порядок полей, `codecs` без запятых, base64 без `=`) на тестовом ключе
- [x] T045 [P] [US4] Написать Node-тест `yandex-music-extension/tests/crypto.test.js`: AES-128-CTR с нулевым IV, распознавание FLAC/FLAC-MP4 по сигнатуре/размеру

### Implementation for User Story 4

- [x] T046 [P] [US4] Создать `yandex-music-extension/manifest.json` (MV3: `storage`, `downloads`, `offscreen`, `tabs`, host_permissions для `music.yandex.ru`, `api.music.yandex.ru`, `api.music.yandex.net`, `avatars.yandex.net`, `oauth.yandex.ru`, background service worker, content scripts, popup)
- [x] T047 [P] [US4] Реализовать `yandex-music-extension/common/naming.js` — схема имён/санитайзинг/коллизии, идентичная `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicNaming.kt` (см. `contracts/file-layout.md`)
- [x] T048 [P] [US4] Реализовать `yandex-music-extension/common/signing.js` — WebCrypto HMAC-SHA256 для `get-file-info` (без завершающего `=`)
- [x] T049 [P] [US4] Реализовать `yandex-music-extension/common/crypto.js` — WebCrypto AES-128-CTR (нулевой IV) и проверка сигнатуры/формата lossless-файла
- [x] T050 [P] [US4] Реализовать `yandex-music-extension/common/api.js`: metadata API (`with-tracks`, `playlist`, `tracks`, `artists/direct-albums` при необходимости), `get-file-info` с OAuth/HMAC/десктопным заголовком, скачивание `urls[]`, обработка 401/429/5xx/истёкшей ссылки/preview/lossy/unavailable, backoff; без логирования токена
- [x] T051 [P] [US4] Реализовать `yandex-music-extension/common/storage.js`: `chrome.storage.local` — токен/статус, множество успешно скачанных `track.id`, последний отчёт; без `storage.sync`
- [x] T052 [US4] Реализовать `yandex-music-extension/background.js`: OAuth implicit (`client_id` Яндекс.Музыки, захват `access_token` из редиректа через вкладку/`tabs.onUpdated` и content-script), хранение токена, обработчики сообщений content/popup, пакетная оркестрация скачивания, дедупликация; **пакетная «Скачать всё» уважает `ymDownloadedTrackIds` (пропускает скачанные), одиночная кнопка трека обходит dedup/передаёт force и перекачивает с `conflictAction: overwrite`**; отметка `track.id` после `chrome.downloads.onChanged` state=`complete`, 401 → `reauth`
- [x] T053 [US4] Реализовать `yandex-music-extension/content.js` и `yandex-music-extension/content.css`: кнопки «Скачать»/«Скачать всё» на страницах `music.yandex.ru`, определение типа страницы, получение треков из API (альбом/плейлист/трек), SSR fallback (`preloadedAlbum.volumes`, `preloadedPlaylistByUuid.tracks`), только видимые треки на странице артиста, пропуск подкастов/аудиокниг, идемпотентная инъекция при SPA-навигации, показ прогресса/отчёта; одиночная кнопка отправляет force-флаг (обход `ymDownloadedTrackIds`), «Скачать всё» — без force (batch пропускает скачанные)
- [x] T054 [P] [US4] Создать `yandex-music-extension/popup.html`, `yandex-music-extension/popup.js`, `yandex-music-extension/popup.css`: статус авторизации, кнопка входа/переавторизации, инструкция, отчёт последнего пакета
- [x] T055 [US4] Реализовать `yandex-music-extension/offscreen.html` и `yandex-music-extension/offscreen.js`: создание Blob URL из расшифрованного/проверенного файла и вызов `chrome.downloads.download` с относительным путём `YandexMusic/<автор>/<год> - <альбом>/<файл>` (`saveAs:false`), сохранение `cover.jpg` в папку альбома, очистка URL после завершения

**Checkpoint**: US4 independently functional and testable; расширение не обращается к Karaoke.

---

## Phase 7: User Story 5 — Надёжность: токен, ошибки сети и восстановление (Priority: P3)

**Goal**: Понятный статус токена (`OK`/нет файла/401) и возобновление без перезапуска; ограниченные повторы на 429/5xx, повторный `get-file-info` при истёкшей ссылке, пропуск недоступного трека с причиной без остановки альбома; частично записанный файл не попадает в реестр; после рестарта загрузка продолжается с оставшихся треков.

**Independent Test**: Смоделировать отсутствие файла/401 (статус и инструкция, задача останавливается с причиной, после обновления файла работа идёт без restart), 429/5xx/истёкшую ссылку/недоступный трек (повторы/повторный запрос/пропуск, остальные треки скачиваются), рестарт посреди альбома (скачанные пропущены, оставшиеся добираются, недописанных итоговых файлов нет).

### Tests for User Story 5

- [x] T056 [P] [US5] Написать тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicTokenProviderTest.kt`: пустой файл, несколько строк, мусор, полный redirect-фрагмент, `access_token=...&...`, часть до `&`, `MISSING/INVALID/OK/UNAUTHORIZED`, перечитывание обновлённого файла без restart; отсутствие утечки значения токена в лог/результат
- [x] T057 [P] [US5] Написать тест `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/YandexMusicApiClientTest.kt` на встроенном JDK `HttpServer` (без сети): HMAC/заголовки, 401 → `AUTH_REQUIRED`, 429/5xx → ограниченные повторы/backoff (инжектируемый sleeper), истёкший URL → повторный `get-file-info`/другое зеркало, `preview`/`aac-mp4` → `NO_LOSSLESS`, `flac`/`flac-mp4` → успех, пустые `urls`/404 → `UNAVAILABLE`

### Implementation for User Story 5

- [x] T058 [US5] Довести в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicTokenProvider.kt`, `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadExecutor.kt`, `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicAlbumService.kt` (гейт постановки при нерабочем токене) и `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/YandexMusicController.kt` (409/ошибки) обработку 401 до проверяемых acceptance: при `AUTH_REQUIRED` executor завершает задачу `ERROR` с «требуется переавторизация»; AlbumService/Controller не создают новые задачи (409/без постановки) до изменения файла; TokenProvider перечитывает файл и сбрасывает `UNAUTHORIZED` без restart; токен не попадает в лог/ответ
- [x] T059 [US5] Довести в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicApiClient.kt` и `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadService.kt` политику ошибок до acceptance: 429/5xx/сеть — ограниченные повторы с экспоненциальным backoff/`Retry-After`; истёкшая ссылка — повторный `get-file-info` или другое зеркало; 401 — остановка; недоступный/без lossless — пропуск с причиной; сбой одного трека не отменяет остальные; причины видны в реестре/описании/UI
- [x] T060 [US5] Довести в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadService.kt` и `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadExecutor.kt` атомарность/восстановление до acceptance: временные файлы в `/sm-karaoke/work/yandex-music/.tmp/`, `ffprobe`/формат до регистрации, частичный/битый файл не остаётся под итоговым именем и не имеет `DOWNLOADED`, `DOWNLOADING`-claim умершего/перезапущенного процесса перехватывается, `DOWNLOADED` с существующим файлом пропускается, без файла — перекачивается, остальные треки альбома добираются; глобальный дедуп по `track.id` (один файл) сохраняется
- [x] T061 [US5] Довести видимость ошибок/завершения до acceptance: `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadExecutor.kt` шлёт SSE `YANDEX_MUSIC_DOWNLOAD` при `DONE`/`ERROR` с итогом/причиной; `process_description` содержит причину; `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/YandexMusicController.kt` отдаёт `lastError` в сводке; существующее SSE «Новый альбом» не меняется

**Checkpoint**: Все ошибочные и восстановительные сценарии соответствуют контрактам, без «тихих» отказов.

---

## Phase 8: Polish & Cross-Cutting Concerns

**Purpose**: Документация Knowledge SSoT / per-feature документ, инструкции, финальные проверки и валидация quickstart.

- [x] T062 [P] Создать per-feature документ `knowledge/product/features/yandex-music-downloader.md` (Constitution FR-009) со ссылками на код, `specs/800-yandex-music-downloader/contracts/` и quickstart; без секретов
- [x] T063 [P] Обновить документацию processing: `knowledge/domains/processing/components/async-process-queue.md` (новый тип `YANDEX_MUSIC_DOWNLOAD`, lane 3/4, задача-альбом, single-flight), `knowledge/domains/processing/components/karaoke-properties.md` (3 новых свойства), `knowledge/domains/processing/components/schedulers.md` (новый таймер `YandexMusicDownloadScheduler`)
- [x] T064 [P] Обновить интеграцию/persistence: `knowledge/domains/integration/components/external-api-clients.md` (клиент Яндекс.Музыки: хосты metadata/download, подпись, ошибки), `knowledge/domains/persistence/domain.md` (локальные таблицы `tbl_yandex_music_*`, без sync), `knowledge/system/infra/sql-migrations.md` (миграция 62, применение на LOCAL)
- [x] T065 [P] Обновить SSE/админку и инструкцию владельца: `knowledge/domains/sse/domain.md` (тип `YANDEX_MUSIC_DOWNLOAD`), `knowledge/domains/karaoke-web/domain.md` (страница `/yandex-music` и API), создать `knowledge/guidelines/runbooks/yandex-music-token.md` (получение OAuth-токена владельцем, путь `/sm-karaoke/system/yandex_music_token.txt`, формат/права 600, переавторизация; без примеров реальных токенов)
- [x] T066 [P] Создать `yandex-music-extension/README.md`: установка распакованного MV3-расширения в Chrome/Яндекс.Браузер, OAuth implicit, использование кнопок, папка `Downloads/YandexMusic`, дедупликация, ограничения и отсутствие зависимости от Karaoke
- [x] T067 Выполнить backend-проверки из `specs/800-yandex-music-downloader/quickstart.md`: `GRADLE_USER_HOME=/home/nsa/Karaoke/.gradle ./gradlew :karaoke-app:compileKotlin :karaoke-app:test --tests 'com.svoemesto.karaokeapp.yandexmusic.*' --parallel` и `:karaoke-web:ktlintCheck :karaoke-app:ktlintCheck`; проверить наличие KDoc + `@see knowledge/product/features/yandex-music-downloader.md` у новых публичных API (`YandexMusicController`, `YandexMusicAlbumService`, `YandexMusicDownloadService`, `YandexMusicDownloadExecutor`, DTO); зафиксировать результаты
- [x] T068 [P] Выполнить frontend-проверки из `webvue3/`: `npm run lint`, `npm run format:check`, `npm run build`; исправить ошибки в `webvue3/src/views/YandexMusicView.vue`, `webvue3/src/components/YandexMusic/`, `webvue3/src/App.vue`, `webvue3/src/router/index.js`
- [x] T069 [P] Выполнить проверки расширения: `node --test yandex-music-extension/tests/*.test.js`; убедиться в отсутствии сборки/внешних зависимостей и в совпадении схемы имён с `contracts/file-layout.md`
- [ ] T070 [P] Выполнить ручные сценарии из `specs/800-yandex-music-downloader/quickstart.md` (миграция 62 на LOCAL, статусы токена, ручное скачивание, идемпотентность/удаление файла/рестарт, baseline/авто-скачивание, параллельность/очередь, SSE, расширение, регресс существующих lane) с явными acceptance/evidence: **SC-006** — одновременно `WORKING` ≤2, распределение lane 3/4, третья задача `WAITING`, существующий lane стартует без блокировки; **track claim/global dedup** — `DOWNLOADING`/`process_id`/`claimed_at`, перезахват после рестарта, один файл на `track.id`; **расширение FR-034** — batch пропускает `ymDownloadedTrackIds`, одиночная кнопка обходит dedup/перезаписывает; **G3** — теги/тексты не встроены, автоочистки/ротации нет; перезапуск контейнера/очереди — только по правилам AGENTS.md Pass 380 и с согласия владельца; результаты без секретов
- [x] T071 [P] Проверить Knowledge SSoT/guard-ы по правилам проекта: `tools/check-ssot-impact.py`, `tools/check-knowledge-structure.sh`, `tools/lint-knowledge.py`, `tools/check-feature-doc.sh` (при наличии/по согласованию с CI-зоны); исправить нарушения в `knowledge/product/features/yandex-music-downloader.md` и обновлённых `knowledge/` документах
- [x] T072 [P] Финальная git-гигиена: `git ls-files | grep -iE '\.env$|do\.env$|\.key$|\.pem$|\.p12$|\.pfx$'` — пусто; проверить `git status --short`/`git diff --stat`, отсутствие токенов/секретов и временных файлов в диффе; убедиться, что `specs/800-yandex-music-downloader/spec.md` (FR/SC) не изменялся

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: без зависимостей, старт сразу.
- **Foundational (Phase 2)**: зависит от Setup; БЛОКИРУЕТ все user stories.
- **User Stories (Phases 3–7)**: после Foundational:
  - **US1 (P1)**: после Foundational; даёт MVP и общие backend-сервисы.
  - **US2 (P1)**: backend-контроллер/админка — после `T022–T029` (US1) для ручных эндпоинтов; frontend можно разрабатывать по контракту `contracts/api-admin.md` после `T031/T032`; независимо проверяется через `/yandex-music`.
  - **US3 (P2)**: после Foundational + `T022/T023` (US1) — периодический таймер использует тот же `YandexMusicAlbumService`.
  - **US4 (P2)**: независима от backend; может начинаться сразу после Setup (или параллельно US1–US3), проверяется отдельно в браузере.
  - **US5 (P3)**: после Foundational + US1/US2 (ошибки/401/SSE уже в базовых сервисах и API); независимо проверяется сценариями ошибок/рестарта.
- **Polish (Phase 8)**: после всех нужных историй; финальные проверки — после реализации и документации.

### User Story Dependencies

- **US1 (P1)**: зависит от Foundational; не зависит от US2–US5 для собственной проверки (очередь/файлы/реестр/SSE).
- **US2 (P1)**: зависит от Foundational + backend US1; UI-проверка независима.
- **US3 (P2)**: зависит от Foundational + US1 (сервис обнаружения/enqueue).
- **US4 (P2)**: зависит только от Setup (расширение не использует backend); от US1–US3 не зависит.
- **US5 (P3)**: зависит от Foundational + US1/US2 (базовые API/сервисы/UI); тесты ошибок идут до усиления.

### Within Each User Story

- Тесты (если включены) — до соответствующей реализации, ожидаемо красные до неё.
- Модели → сервисы → очередь/контроллер → UI/интеграция.
- Внутри одной фазы задачи с одинаковым файлом не параллелить.
- После Checkpoint каждой истории — независимая проверка по quickstart.

### Parallel Opportunities

- **Setup**: T002 и T003 — параллельно (разные файлы); T001 — предусловие.
- **Foundational**: T004/T005 (модели), T008 (properties), T009–T012 (token/signer/crypto/naming), T014 (SSE type), T015–T017 (unit-тесты) — разные файлы и могут идти параллельно; T013 (API client) — после T009–T012; T006/T007 — независимые файлы (queue type/lane).
- **US1**: тесты T018–T021 — параллельно; T022 и T024 — разные файлы, могут параллельно после Foundational; T023 зависит от T022; T025 от T024; T026 от T024/T025; T027 от T026; T028 от T022; T029 от T027/T028 (тот же worker-файл с T027 — не параллелить).
- **US2**: T030 (тест) — параллельно с документацией/подготовкой DTO; T031→T032; T033/T034 — параллельно (разные файлы); T035 store, T036/T037/T038 панели — после контракта/API (T032) и параллельно между собой; T039 — после панелей/store; T040 — после T039 и маршрута.
- **US3**: T041 (тест) параллельно с подготовкой; T042 после T041.
- **US4**: T043–T045 (Node-тесты), T046 (manifest), T047–T051 (common-модули) — параллельно; T052 (background) — после common; T053/T054/T055 — после background/контрактов сообщений; T053/T054/T055 — разные файлы.
- **US5**: T056/T057 — параллельно; T058–T061 — последовательно/по файлам, не параллелить изменения одного сервиса.
- **Polish**: T062–T066 (документация/README) — параллельно; T067 backend-проверки — после реализации; T068/T069/T071/T072 — параллельно там, где независимы; T070 (quickstart) — после T067–T069.

---

## Parallel Example: User Story 1

```bash
# Тесты US1 (пишутся до реализации, ожидаемо красные):
Task: T018 YandexMusicAlbumServiceTest.kt
Task: T019 YandexMusicRegistryTest.kt
Task: T020 YandexMusicConcurrencyTest.kt
Task: T021 YandexMusicLegacyTriggerTest.kt

# Независимые файлы реализации после Foundational:
Task: T022 YandexMusicAlbumService.kt (детекция/baseline)
Task: T024 YandexMusicDownloadService.kt (конвейер трека)
```

## Parallel Example: User Story 4

```bash
# Common-модули и тесты расширения:
Task: T043 tests/naming.test.js
Task: T044 tests/signing.test.js
Task: T045 tests/crypto.test.js
Task: T047 common/naming.js
Task: T048 common/signing.js
Task: T049 common/crypto.js
Task: T046 manifest.json
```

---

## Implementation Strategy

### MVP First (User Story 1 + 2 для ручного управления)

1. Завершить Phase 1 Setup → Phase 2 Foundational.
2. Реализовать US1 (T018–T029): автоматическое обнаружение/скачивание, очередь, baseline, API-триггер `checkLastAlbum`.
3. **STOP and VALIDATE US1**: проверить по `quickstart.md` §3/§4/§6 — новый альбом → очередь → lossless-файлы/`cover.jpg`/реестр; повторный запуск ничего не перекачивает; baseline не скачивает; подкасты пропущены.
4. Реализовать US2 (T030–T040): `/yandex-music`, настройки, ручной запуск/список/сводка, SSE.
5. **STOP and VALIDATE US2**: `/yandex-music` + `/processes`, ручное скачивание по id/ссылке, `no_music_tracks`, токен-статус.

### Incremental Delivery

1. Setup + Foundational → основа готова.
2. US1 → авто-скачивание (MVP backend).
3. US2 → админка/ручное скачивание.
4. US3 → периодический таймер.
5. US4 → браузерное расширение (можно вести параллельно после Setup).
6. US5 → надёжность/ошибки/восстановление.
7. Polish → Knowledge SSoT/документы, проверки, quickstart.

### Parallel Team Strategy

- После Foundational:
  - Разработчик A: US1 (backend core + auto).
  - Разработчик B: US4 (расширение) — не зависит от backend.
  - Разработчик C: US2 frontend после контракта/API (T031/T032) либо US1-тесты.
- US3/US5 подключаются после US1/US2; Polish — после всех.

---

## Notes

- [P] — разные файлы и нет зависимости от незавершённых задач; не параллелить задачи, меняющие один файл (например, `YandexMusicAlbumService.kt`, `YandexMusicDownloadService.kt`, `KaraokeProcessWorker.kt`, `webvue3/src/App.vue`).
- [Story] — только у задач фаз US1–US5; Setup/Foundational/Polish без метки.
- Тесты в US1–US5 соответствуют списку из `research.md` R-011 и `plan.md`; перед реализацией убедиться, что они красные.
- Все секреты/токены — только из `/sm-karaoke/system/yandex_music_token.txt`; не логировать, не вставлять в отчёт/UI/тесты; файл вне репозитория.
- Спека — контракт: FR/SC/scope не менять; при обнаружении противоречия остановиться и сообщить лиду.
- Коммиты/PR/Plane/перезапуск контейнеров — вне задач этого плана и выполняются по отдельным правилам/согласию.
