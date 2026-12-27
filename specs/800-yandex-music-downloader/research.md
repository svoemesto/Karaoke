# Research: Скачивание треков Яндекс.Музыки (приложение Karaoke + браузерное расширение)

**Feature**: `800-yandex-music-downloader` | **Date**: 2026-12-27
**Spec**: [spec.md](./spec.md)

## Источники фактов

- Решения владельца: KARAOKE-470…479 (`.scratch/karaoke/answer-469…479`), карта KARAOKE-469.
- Исследования: `.scratch/karaoke/research-470-download-mechanism.md`, `research-471-auth-storage.md`,
  `research-472-music-metadata.md`, `task-473-live-proof.md`, `task-473-token-checklist.md`.
- Знания проекта: `knowledge/domains/processing/components/async-process-queue.md`,
  `process-admin.md`, `karaoke-properties.md`, `schedulers.md`,
  `knowledge/domains/persistence/domain.md`, `knowledge/domains/catalog/components/author-entity.md`,
  `knowledge/domains/sse/domain.md`, `knowledge/domains/karaoke-web/domain.md`,
  `knowledge/system/infra/sql-migrations.md`, ADR `local-0001`, `local-0005`, `local-0009`,
  `local-0012`, `local-0016`, `local-0017`.
- Код (через codegraph/точечное чтение): `KaraokeProcess.kt`, `KaraokeProcessWorker.kt`,
  `KaraokeProcessTypes.kt`, `KaraokeProcessStatuses.kt`, `KaraokeProperties.kt`,
  `SyncTarget.kt`, `KaraokeDbTable.kt`, `model/Author.kt`, `model/SearchAsync.kt`,
  `model/Song.kt`, `SanitizePath.kt`, `Extentions.kt`, `StemJobPollScheduler.kt`,
  `StemJobProcessing.kt`, `services/songdeletion/SongDeletionService.kt`,
  `controllers/KaraokeProcessAdminController.kt`, `controllers/StemJobsAdminController.kt`,
  `webvue3/src/App.vue`, `webvue3/src/router/index.js`, `webvue3/src/components/StemJobs/*`,
  `deploy/karaoke-db/*.sql`.

**Открытых уточнений (clarifications) в Technical Context нет**: все пробелы спеки
закрыты решениями владельца (KARAOKE-474…479), research-отчётами и конвенциями кода.
Открытые риски
вынесены в раздел «Риски и открытые допущения».

---

## R-001. Интеграция загрузки в общую очередь `KaraokeProcess`

**Decision**:
- Новый тип задачи `KaraokeProcessTypes.YANDEX_MUSIC_DOWNLOAD`.
- Одна задача = один альбом. Внутри задачи треки скачиваются последовательно.
- Для ограничения параллельности «не более 2 загрузок треков» добавить два выделенных
  lane: `THREAD_LANE_YANDEX_MUSIC_A = 3`, `THREAD_LANE_YANDEX_MUSIC_B = 4`
  (`KaraokeProcess` companion object). При постановке задачи выбирается lane с меньшим
  числом активных (`WAITING`/`WORKING`/`CREATING`) задач Яндекса; при равенстве — `3`.
- Задача ставится как одношаговый кортеж:
  `args = [["runFunctionWithArgs", "yandexMusicDownload", "albumId=<id>", "authorId=<Author.id>"]]`,
  `songId = 0`, `status = WAITING`, `command = ""`, `separate()` + `createChain()`
  (по образцу `StemJobPollScheduler`).
- В `KaraokeProcessWorker.executeStep()` добавить ветку
  `YANDEX_MUSIC_DOWNLOAD -> executeYandexMusicDownload(params) { pct -> percentage = pct.toString() }`
  и в `runFunctionWithArgs()` — ветку `"yandexMusicDownload"`.
- **Атомарный single-flight по альбому.** Проверка активной задачи и вставка цепочки
  выполняются в одной транзакции под `pg_advisory_xact_lock` (transaction-level
  advisory lock на ключе namespace+albumId, например
  `hashtextextended('yandex_music:album:' || albumId, 0)`). Внутри транзакции:
  (1) загрузить активные (`CREATING`/`WAITING`/`WORKING`, `deleted_at IS NULL`) строки
  `tbl_processes` типа `YANDEX_MUSIC_DOWNLOAD`; (2) разобрать `process_args` как JSON
  (`convertJsonToArgs`/эквивалент) и сравнить параметр `albumId` **точно как число**
  (никогда не подстрокой `LIKE '%albumId=1%'`); (3) если активная задача с тем же
  `albumId` есть — вернуть её id без вставки; (4) иначе вставить одношаговую цепочку
  (голова + шаг с `process_chain_id = id головы`) **в той же транзакции/на том же
  соединении**, затем commit. Терминальные (`DONE`/`ERROR`) задачи не блокируют новую
  постановку. Ошибка/откат транзакции — постановка не считается выполненной.
- **Порядок блокировок:** всегда `author_id` → `album_id` (альбомы в возрастающем
  порядке), чтобы исключить взаимоблокировки между обнаружением автора, ручным
  скачиванием и периодической/ручной проверкой. При автообнаружении single-flight
  выполняется в той же транзакции, что обновление known/baseline (author-lock, затем
  album-lock'и новых альбомов по возрастанию, затем вставка цепочек и commit) — нет
  окна «known записан, задача не поставлена».
- **Track-level single-flight (FR-013).** Глобальный дедуп по `track_id` недостаточен
  для одновременных задач разных альбомов: реестр `DOWNLOADED` появляется только после
  загрузки. Добавляем персистентный claim в `tbl_yandex_music_tracks`:
  `status = DOWNLOADING`, `process_id` (id задачи-владельца), `claimed_at`. Перед
  сетевыми вызовами трека — короткая транзакция под `pg_advisory_xact_lock` по
  namespace+`trackId` (`hashtextextended('yandex_music:track:' || trackId, 0)`):
  `DOWNLOADED`+файл → skip; `DOWNLOADING` с активным чужим `process_id` → skip без
  дубля; claim умершего/неактивного чужого процесса (или совпадение с текущим
  процессом после рестарта) → перезахват; иначе записать `DOWNLOADING`/`process_id`/
  `claimed_at` и commit. Сеть/расшифровка/`ffprobe`/перенос — вне транзакции; после
  результата короткая транзакция ставит `DOWNLOADED`/`SKIPPED`/`ERROR` и снимает claim
  (`process_id = 0`, `claimed_at = NULL`). Один итоговый файл на `track.id`
  (глобальный дедуп, KARAOKE-477 Q4).
- Прогресс: процент = обработанные треки / всего музыкальных треков (0–100) через
  callback `executeYandexMusicDownload`; описание задачи обновляет только поток задачи
  (контракт «один писатель прогресса» BR-030: прогресс — `saveProgress()`, терминальные
  поля — поток задания). Ошибка/итог дописываются в `process_description`
  (`KaraokeProcess.appendErrorReason`, существующий механизм).

**Rationale**:
- Модель «один lane = один поток = serial execution» уже заложена в очередь
  (`knowledge/.../async-process-queue.md`). Два новых lane дают ровно 2 одновременно
  работающие задачи-альбома и, так как треки внутри задачи идут последовательно,
  ровно ≤2 одновременных загрузки треков.
- Выделенные lane гарантируют, что загрузка Яндекс.Музыки не занимает и не блокирует
  существующие lane (`0` тяжёлый рендер, `-1` лёгкий фон, `-2` upload, `1` HealthReport,
  `2` StemJobs) и не блокируется ими.
- Задача-альбом естественно даёт прогресс/статус в админке очереди, single-flight по
  альбому и идемпотентный resume по реестру треков.
- Владелец прямо выбрал общую очередь (KARAOKE-475 Q1) ради будущего каскада
  «закачка → добавление в БД».

**Alternatives considered**:
- *Один lane + собственный `ExecutorService(2)` внутри задачи* — нарушает инвариант
  «один lane = один поток», невидим для `LaneStalledCheck`, риск >2 при двух задачах.
- *Один lane, задача на трек* — очередь последовательна внутри lane → параллельность 1;
  для параллельности 2 пришлось бы добавлять отдельный пул вне очереди.
- *Один lane, одна задача на весь обход авторов* — теряется прогресс/статус по альбому,
  single-flight по альбому и гранулярный resume.
- *Отдельный пул/сервис мимо `KaraokeProcess`* — противоречит FR-019/решению KARAOKE-475.

**Риски/детали**:
- `getProcessesToStart` выбирает по одному кортежу на `thread_id`; два новых lane
  автоматически подхватываются, статического списка lane в воркере нет (проверено по
  `KaraokeProcessWorker.kt`).
- Выбор lane при постановке — best-effort: если оба lane заняты, задача ждёт в выбранном
  lane; максимум 2 одновременно работающих всё равно соблюдается. Если один lane
  освободился, а задача стоит в другом — она запустится там, где стоит; это не нарушает
  FR-018, но может быть чуть менее оптимально. Для простоты и предсказуемости
  допустимо; при желании в implement можно перевыбирать lane.
- `LaneStalledCheck` (монитор) отображает имя lane — добавить понятные метки для lane 3/4.
- В админском фильтре процессов добавить тип `YANDEX_MUSIC_DOWNLOAD` (иначе он будет
  виден как сырое имя типа).

---

## R-002. Обнаружение новых альбомов: anonymous API `direct-albums`

**Decision**:
- Новый сервис `YandexMusicAlbumService` (metadata-клиент без OAuth) ходит на
  `https://api.music.yandex.ru`:
  - `GET /artists/{ymId}/direct-albums?sort-by=year&page={n}&page-size=100`
    (пагинация по `pager.total`; для baseline — все страницы, для обычной проверки можно
    также все страницы или первую с добором — безопаснее все страницы, т.к. за период
    может выйти несколько релизов);
  - `GET /albums/{albumId}/with-tracks` — состав альбома и типы треков.
- Кандидаты: только альбомы `metaType == "music"` из `direct-albums`; `also-albums` и
  `safe-direct-albums` не используются. Треки: `track.type == "music"` (подкасты и
  аудиокниги отсекаются).
- Признак новизны хранится в новой таблице известных альбомов по `(author_id, album_id)`
  (см. data-model). Поля `Author.lastAlbumYm`/`lastAlbumProcessed` не меняются и для
  новизны не используются (только совместимость/отображение).
- Baseline: если у автора ещё нет ни одной записи в таблице известных альбомов, первый
  успешный обход считает ВСЕ текущие музыкальные альбомы известными и НЕ ставит
  загрузки, даже если авто-скачивание включено. Ретро остаётся доступно ручным
  запуском. **Все внешние metadata-вызовы (`direct-albums`, `with-tracks` для новых
  альбомов) выполняются ДО транзакции.** Затем одна транзакция/одно соединение под
  `pg_advisory_xact_lock` по namespace+`author_id`
  (`hashtextextended('yandex_music:author:' || authorId, 0)`) и (для новых альбомов)
  по namespace+`albumId` в возрастающем порядке: проверка наличия known, вставка
  baseline/новых известных, обновление `last_seen_at` и вставка цепочек задач новым
  альбомам; commit. При ошибке — rollback всей транзакции, окна «known записан, задача
  не поставлена» нет. Если авто-скачивание выключено или токен не в состоянии
  `OK`, known/baseline обновляются в той же транзакции БЕЗ вставки цепочек. Одновременные
  `checkLastAlbum`/таймер/ручная команда по одному автору сериализуются.
- После baseline: новые `album.id` (отсутствующие в известных) вставляются в известные.
  Если авто-скачивание включено и токен не в состоянии «нет файла/некорректный/
  требуется переавторизация» — ставится задача загрузки для каждого нового альбома
  (атомарный single-flight по albumId). Перед постановкой проверяется состав альбома
  (`with-tracks`): если музыкальных треков нет — задача НЕ создаётся (альбом
  записывается известным; статус `no_music_tracks` доступен в ручном API/UI). Если
  авто-скачивание выключено — альбом только записывается как известный, загрузка не
  ставится; он остаётся доступен вручную.
- Триггеры:
  1. **Существующий `checkLastAlbum`** — сохраняется как отдельный триггер со своим
     тумблером (`Karaoke.checkLastAlbum`), таймаутом/бэкоффом и существующим UI/SSE.
     Обнаружение новых альбомов в этом мониторинге переводится на тот же unified-сервис
     и HTTP API `direct-albums` (метод `checkLegacyTrigger`/`checkAuthor`), **без
     Playwright/HTML**. Существующий Playwright-код (`searchLastAlbumYm2/3`) вне этого
     пути может остаться в кодовой базе, но ветка `if (Karaoke.checkLastAlbum)` в
     `KaraokeProcessWorker` его больше не вызывает. Наблюдаемые контракты сохраняются:
     - выбор автора — существующий `getAuthorForRequest` (круг: `watched=true`,
       `ymId != ""`, условие ротации `lastAlbumYm == lastAlbumProcessed`; без нового
       фильтра);
     - `Author.lastAlbumYm` обновляется названием самого свежего музыкального альбома
       из `direct-albums` (как раньше обновлялось названием из страницы);
       `lastAlbumProcessed` не меняется этим путём;
     - коды результата/бэкофф сохраняются: `1` — найден новый альбом (сравнение
       названия/`lastAlbumProcessed` как раньше), `0` — нового нет, `-1` — ошибка
       metadata API (увеличивает таймаут/бэкофф как раньше), `-2` — нет автора,
       `-3` — существующие условия ВПН/авторизации (ветка сохранена);
     - SSE `MESSAGE` «Новый альбом» отправляется в прежнем месте и формате при
       `reason == 1`; тумблер `checkLastAlbum` и `requestNewSongTimeoutMs/…` не меняются;
     - дополнительно тот же вызов обновляет known-альбомы по `album.id` и (при
       включённом авто-скачивании и рабочем токене) атомарно ставит задачи загрузки
       новых альбомов. Ошибки перехватываются локально (try/catch → AppLog + код `-1`/
       сообщение об ошибке), главный цикл очереди не должен падать; синхронный вызов
       выполняется в том же месте, где раньше вызывался Playwright-поиск, с короткими
       HTTP-таймаутами (никаких обращений к приватным методам `ApiController`).
  2. **Новая периодическая проверка** — отдельный `@Scheduled`-класс
     `YandexMusicDownloadScheduler` в `karaoke-app` (новый таймер, не заменяет
     `checkLastAlbum`). Паттерн: `fixedDelay` (хардкод, например 60 секунд) + ручная
     проверка `KaraokeProperties` (`yandexMusicPeriodicCheck` — вкл/выкл,
     `yandexMusicPeriodicCheckIntervalMinutes` — дефолт 60) и `now - lastRun >= interval`
     (как `AutoOneClickSyncScheduler`, т.к. SpEL не видит KaraokeProperties). `@Volatile`/
     `AtomicBoolean` защищает от параллельного запуска. При выключенной проверке тик —
     no-op.
  3. **Ручная команда из админки** — эндпоинты `/api/yandex-music/...` вызывают тот же
     сервис: «Проверить новые альбомы» для выбранного watched-автора (обновляет known/
     baseline и возвращает список `direct-albums`), скачивание по кнопке/id/ссылке.
- Круг авторов для периодической/ручной проверки: `Author.watched = true`,
  `ymId` не пуст. Это тот же круг, что у существующего `checkLastAlbum`
  (`getAuthorForRequest` + `Song.loadListAuthors(withSkiped = true)` по умолчанию не
  фильтрует `Author.skip`); отдельного флага/фильтра `skip` НЕ вводим (решение
  KARAOKE-474 Q3, FR-004). Автор, у которого `watched=false` или `ymId` пуст, не
  участвует.
- Ответ API/исключения metadata-клиента: сеть/5xx — ошибка тика/ответа с диагностикой,
  не роняет остальные задачи очереди; 4xx на конкретном авторе не останавливает обход
  других.

**Rationale**:
- Research-472 подтверждает: `direct-albums` анонимно отдаёт `id`, `metaType`, `year`,
  `releaseDate`, `coverUri`, `trackCount`; совпадает с `preloadedAlbums` веб-страницы;
  `also-albums` — отдельная выборка (участие в чужих релизах), по решению владельца не
  берётся.
- HTTP API стабильнее HTML/Playwright и не требует браузерного профиля/капчи.
- Baseline-семантика точно соответствует FR-007/SC-011.

**Alternatives considered**:
- *Парсить HTML/SSR (`preloadedAlbums`)* — зависит от вёрстки/авторизации; по решению
  владельца (KARAOKE-475 Q2) не использовать для этого мониторинга.
- *Сравнивать по названию/lastAlbumYm* — ненадёжно (переиздания, одинаковые названия,
  несколько релизов за период); владелец выбрал `album.id` (KARAOKE-474 Q1/Q5).
- *Хранить известные id в колонке `Author`* — потребовало бы менять sync-таблицу
  `tbl_authors`, её recordhash и синхронизацию; новая локальная таблица чище и не
  затрагивает прод.

---

## R-003. Клиент Яндекс.Музыки и механизм скачивания

**Decision**:
- Два HTTP-клиента (или один класс с двумя базами) в `services/yandexmusic/`:
  - metadata: `https://api.music.yandex.ru` (анонимно; для `with-tracks`/`direct-albums`/
    `POST /tracks` при необходимости) — host, проверенный для metadata в research-472
    (веб-клиент);
  - download: `https://api.music.yandex.net` (OAuth) — host, проверенный для
    `get-file-info` в research-470/473 и используемый открытой библиотекой
    (`base_url`). В research-472 указано, что это тот же внутренний API, но живьём
    проверялись разные хосты по разным путям; в плане фиксируем проверенные пары
    «путь → хост» и не полагаемся на взаимозаменяемость без отдельной проверки.
- `get-file-info`:
  - Query: `ts` (unix seconds), `trackId`, `quality=lossless`,
    `codecs=flac,flac-mp4,aac-mp4,he-aac-mp4,aac,he-aac,mp3`, `transports=encraw`,
    `sign`.
  - Подпись: `message = "${ts}${trackId}${quality}${codecsWithoutCommas}${transport}"`,
    `sign = Base64(HMAC-SHA256(desktopSignKey, message))` без завершающего `=`.
  - Заголовки: `Authorization: OAuth <access_token>`,
    `X-Yandex-Music-Client: YandexMusicDesktopAppWindows/5.95.0`, `User-Agent: Yandex-Music-API`.
  - Ключ подписи и версия клиента — константы в одном объекте конфигурации (значения
    берутся по research-470/473; в план/логи не выводятся); при обновлении Яндекса меняются
    в одном месте. Тесты используют тестовый ключ, не боевой.
- Проверка ответа:
  - 401 → `AUTH_REQUIRED`: задача немедленно прекращается с понятной причиной
    «требуется переавторизация»; остальные задачи Яндекса не запускаются до обновления
    токена (см. R-005).
  - 429/5xx/сетевая ошибка → ограниченные повторы с экспоненциальным backoff (например,
    до 4 попыток, задержки ~2/4/8 с, при 429 учитывать `Retry-After`, если есть);
    исчерпание — ошибка трека (не отменяет остальные).
  - 200: `result.downloadInfo.quality` и `codec` проверяются ФАКТИЧЕСКИ. Успех только
    `quality == "lossless"` и `codec in {"flac", "flac-mp4"}`. `preview` (mp3/128) —
    признак отсутствия авторизации/аномалии, не успех; `aac-mp4`/`he-aac-mp4`/`aac`/
    `he-aac`/`mp3` при запросе lossless — `NO_LOSSLESS` (трек пропускается с причиной,
    без fallback на lossy/preview).
  - Пустые `urls`/недоступный трек/404 — `UNAVAILABLE` (пропуск с причиной).
- Скачивание медиа:
  - URL из `urls[]` предподписанные, `Authorization` для медиахоста не нужен.
  - При 4xx/5xx на URL (истёкшая ссылка) — повторный `get-file-info` (не более
    ограниченного числа раз) с попыткой следующего зеркала; затем ошибка трека.
  - `transport=encraw`: расшифровка AES-128-CTR ключом `key` (hex → 16 байт), IV/счётчик —
    нулевой (16 нулевых байт; живая проверка KARAOKE-473 прошла). `raw` — писать как есть
    (в реализацию добавлять только при необходимости; основной путь — `encraw`).
  - Запись во временный файл в пределах той же ФС (`/sm-karaoke/work/yandex-music/.tmp/`),
    затем проверка `ffprobe` (контейнер/кодек: FLAC; для `flac-mp4` контейнер mp4/m4a с
    `codec_name=flac`, длительность > 0), затем атомарный перенос (`ATOMIC_MOVE`) в
    итоговое имя. Частичный/битый файл не попадает под итоговым именем и не регистрируется
    как скачанный; при рестарте временные файлы можно перезаписать/удалить.
  - Расширение файла: `flac` → `.flac`; `flac-mp4` (и lossy-контейнеры, если бы
    встретились) → `.m4a`; `mp3` → `.mp3`. Для успешной загрузки фактически возможны
    `.flac` и `.m4a`.
- Обложка: `coverUri` альбома (подставить размер вместо `%%`, например `1000x1000`,
  `https://`-префикс; переиспользовать существующий `yandexCoverUriToUrl` при
  применимости). Скачивать в папку альбома `cover.jpg` (через временный файл + атомарный
  перенос). Если файл уже есть — не перекачивать. Недоступность обложки — предупреждение
  в отчёте/статусе, аудио при этом скачивается.
- `ffprobe` вызывать через существующий `runCommand` (он задаёт
  `redirectErrorStream(true)`, ADR-0006/Конституция IV); не создавать новый
  `ProcessBuilder` без этого.
- Логи: SLF4J/AppLog, только `trackId`/`albumId`/статус/код ошибки; не логировать токены,
  `Authorization`, подписанные URL, `key`, содержимое файла токена.

**Rationale**:
- Research-470 и живая проверка KARAOKE-473: только связка десктопного HMAC-ключа +
  заголовка `X-Yandex-Music-Client` + `Authorization: OAuth` даёт lossless; анонимный
  ответ 200 preview — главная ловушка, поэтому код обязан проверять `quality`/`codec`.
- AES-128-CTR подтверждён на живом lossless-файле (`flac-mp4`, ffprobe `codec_name=flac`).
- Конституция IV требует `redirectErrorStream(true)` для любых ProcessBuilder; `runCommand`
  уже делает это.

**Alternatives considered**:
- *Использовать Playwright/браузер для скачивания* — запрещено владельцем (KARAOKE-475 Q3),
  медленно, капча, не даёт надёжного lossless.
- *Библиотека/сторонние загрузчики (ym-dl, yandex-music-api)* — новые зависимости,
  вопросы поддержки; по решению владельца — собственный HTTP-клиент.
- *Сохранять AAC/MP3 как успех* — нарушает FR-015/SC-002.
- *Сохранять `flac-mp4` только как `.flac` без проверки* — расширение должно
  соответствовать фактическому кодеку; `flac-mp4` — `.m4a` с FLAC внутри (либо
  демуксить, но демуксинг/конвертация запрещены FR-015).

---

## R-004. Токен OAuth приложения

**Decision**:
- Файл `/sm-karaoke/system/yandex_music_token.txt` (в контейнере тот же путь,
  смонтированный каталог `/sm-karaoke/system`), права 600, вне репозитория.
- `YandexMusicTokenProvider` читает файл при каждом обращении (или проверяет mtime/sha)
  — обновление файла действует без перезапуска приложения.
- Парсинг: обрезать BOM/пробелы; пустой файл → `MISSING`; несколько непустых строк или
  невалидное содержимое → `INVALID`; если есть `access_token=`, взять значение до `&`;
  иначе если есть `&` (файл содержит фрагмент без префикса, как в KARAOKE-473) — взять
  часть до `&`; иначе — всю строку. Значение не выводить ни в лог, ни в UI, ни в БД.
- Статусы для UI/API: `OK`, `MISSING`, `INVALID`, `UNAUTHORIZED` (последний — после
  ответа 401 от API; сохраняется, пока содержимое файла не изменилось). `OK` означает
  «файл есть, формат корректен, последний известный ответ не 401»; дополнительную
  валидацию можно делать реальным запросом при необходимости, но не блокировать UI.
- При `MISSING`/`INVALID`/`UNAUTHORIZED`:
  - загрузка не стартует (авто-триггеры не ставят задачи; ручной запрос возвращает
    понятную ошибку/инструкцию; уже идущая задача при 401 завершается `ERROR` с причиной
    «требуется переавторизация»);
  - после обновления файла следующий триггер/повторная попытка снова работает без
    перезапуска приложения;
  - инструкция владельца по получению токена (implicit OAuth / Device Flow, формат файла,
    права 600) добавляется в документацию/UI (без секретов).
- Токен не хранится в БД/репозитории/свойствах; файл не попадает в git.

**Rationale**:
- FR-001/FR-002/FR-003, KARAOKE-479 (вариант a), живая проверка KARAOKE-473 (файл может
  содержать весь фрагмент редиректа — нужен парсинг `access_token` / части до `&`).

**Alternatives considered**:
- *Собственный OAuth-flow в приложении* — запрещено FR-001/KARAOKE-479.
- *Хранить токен в KaraokeProperties/БД* — противоречит требованиям безопасности;
  properties-файл Base64-кодирован, но содержит секреты и редактируется через UI.

---

## R-005. Настройки, расписание и админ-API

**Decision**:
- `KaraokeProperties` (зарегистрировать в `listKaraokeProperties`):
  - `yandexMusicAutoDownload` — Boolean, default `false`;
  - `yandexMusicPeriodicCheck` — Boolean, default `false`;
  - `yandexMusicPeriodicCheckIntervalMinutes` — Int, default `60` (валидация в API ≥ 1;
    значения читаются на каждом тике/запросе → без перезапуска).
  - Качество (lossless) и параллельность (2) не настраиваются и в UI не редактируются.
- Периодический таймер — см. R-002; отдельный от `checkLastAlbum`.
- Админ-API — новый `YandexMusicController` (`@RequestMapping("/api/yandex-music")`) в
  `karaoke-app` (контракт — `contracts/api-admin.md`):
  - `GET /state` — статус токена + настройки + сводка активных загрузок;
  - `POST /settings` — сохранение 3 настроек (валидация интервала);
  - `GET /authors` — watched-авторы с `ymId` (без фильтра `skip`) для выпадающего
    списка;
  - `POST /authors/{id}/check` — «Проверить новые альбомы» (baseline/known + список
    `direct-albums` с состоянием). **Синхронный** metadata-запрос в потоке HTTP-запроса
    с таймаутами; обновляет known/enqueue и возвращает список; очередь KaraokeProcess
    не блокирует (детекция не идёт через очередь). Не фоновый поток и не 202+поллинг.
  - `POST /albums/{albumId}/download` — скачать альбом по кнопке;
  - `POST /albums/resolve-download` — скачать по id/ссылке (`albumRef`);
  - `GET /downloads` — сводка по альбомам/трекам (реестр + активные процессы очереди).
- Альбом без музыкальных треков (после `with-tracks` фильтр `track.type == music`):
  канон — задача НЕ создаётся, API возвращает `status: "no_music_tracks"` с понятным
  сообщением; авто-триггеры также не ставят задачу (альбом остаётся/становится
  известным). Вариант «создаётся и завершается DONE» отклонён.
- Ошибки: 400 (некорректный id/ссылка, не музыкальный альбом, неверный интервал),
  404 (автор/альбом не найден), 409 (требуется токен/переавторизация — не ставим задачу),
  503 (внешний API недоступен). Токен и секреты в ответах/логах не возвращаются.
- SSE: новый тип `SseNotificationType.YANDEX_MUSIC_DOWNLOAD("yandexMusicDownload")` и
  фабрика `SseNotification.yandexMusicAlbum(...)`; отправляется по завершении/ошибке
  задачи альбома. Существующее `MESSAGE` «Новый альбом» не меняется.

**Rationale**: FR-011/FR-027/FR-028/FR-029/FR-022; шаблоны `KaraokeProperties.kt`,
`AutoOneClickSyncScheduler`, `StemJobsAdminController`, `SseNotification`.

**Alternatives considered**: хранить настройки в новой таблице или webvue-props —
противоречит FR-029 (штатный механизм свойств); один общий таймер с `checkLastAlbum` —
запрещено FR-011/KARAOKE-478 Q6.

---

## R-006. Персистентность

**Decision**:
- Миграция `deploy/karaoke-db/62_yandex_music.sql` (следующий свободный номер после 61;
  файл идемпотентный, как требует initdb-цепочка `deploy/docker-compose-database.yml`).
- Две новые таблицы (полная схема — `data-model.md`):
  - `tbl_yandex_music_tracks` — реестр треков: `track_id` UNIQUE, `album_id`,
    `author_id`, `file_path`, `status`, `reason`, `title`, `codec`, `file_size`,
    `downloaded_at`, `updated_at`, `process_id`, `claimed_at`, `recordhash`;
  - `tbl_yandex_music_known_albums` — известные альбомы: `author_id`, `album_id`,
    `title`, `year`, `release_date`, `meta_type`, `baseline`, `discovered_at`,
    `last_seen_at`, `recordhash`; UNIQUE `(author_id, album_id)`.
- Kotlin-сущности `YandexMusicTrack`, `YandexMusicKnownAlbum` реализуют `KaraokeDbTable`
  (`model/`), с `@KaraokeDbTableField`; по контракту `KaraokeDbTable` в таблицах есть
  `recordhash` и trigger (по образцу локальной `tbl_search_async`, не входящей в sync).
- **Sync**: таблицы локальные (данные admin-машины, пути к файлам, реестр; синхронизация
  в прод/между машинами вне области — Out of Scope). В `SyncRegistry.all` НЕ добавляются,
  8 sync-флагов в `KaraokeProperties` НЕ добавляются. Это осознанное исключение из
  синхронизации (аналогично таблицам журнала уборки из спеки 739), а не нарушение
  Principle III (он распространяется на сущности с LOCAL↔SERVER sync).
- `Author` не меняется (никаких новых колонок/sync-полей).
- `save()` у `KaraokeDbTable` глотает UNIQUE-конфликты — реестр известных альбомов
  обновлять через явный upsert/проверку существования (или raw SQL через
  `KaraokeConnection` в пределах `KaraokeDbTable`-слоя), не полагаясь на `save()` для
  конфликтных вставок.
- Статус трека включает `DOWNLOADING` (CHECK обновляется в миграции 62); поля
  `process_id`/`claimed_at` — владелец claim. Claim/transfer/release выполняются в
  коротких транзакциях под advisory lock по `track_id`; внешние вызовы — вне транзакции
  (см. R-001). `UNIQUE(track_id)` сохраняется — один итоговый файл на `track.id`.
- Миграция применяется вручную на LOCAL-БД админ-машины (проект не использует
  Liquibase/Flyway, см. `sql-migrations.md`); на прод-БД не обязательна, т.к. `karaoke-app`
  на прод не разворачивается. Файл должен позволять initdb с нуля.

**Rationale**: FR-025, Assumptions спеки (штатный `KaraokeDbTable`, настройки —
KaraokeProperties); существующий паттерн локальных таблиц (SearchAsync, cleanup-journal).

---

## R-007. Файловая раскладка, имена, обложка, коллизии

**Decision**:
- Корень приложения: `/sm-karaoke/work/yandex-music/`.
- Путь: `<корень>/<автор>/<год> - <альбом>/<год> (<NN>) [<автор>] - <Название песни>.<ext>`
  - `<автор>` — основной исполнитель (`track.artists[0].name` / альбомный артист);
  - `<год>` — `album.year`, при отсутствии — год из `releaseDate`;
  - `<NN>` — `trackPosition.index` двузначный (`%02d`);
  - `<альбом>` — `album.title`; `<Название песни>` — `track.title` (если есть
    `version` — добавить в конец названия в скобках как часть отображаемого названия, по
    данным research-472; это не меняет схему разделителей);
  - `<ext>` — по фактическому lossless-кодеку (`flac` → `.flac`, `flac-mp4` → `.m4a`).
- **Санитайзинг**: фактически `SanitizePath.sanitizePathSegment()` **не заменяет
  пробелы** — он заменяет `! ? \n \r \t NUL < > | & ; " / \` на `_`, `'` на `` ` ``,
  `$` на `s`, `*` на `x`, `:` на `-` (см. `SanitizePath.kt`). Парсер импорта
  `Song.createFromPath` (`Regex("(\\d+)\\s+\\((\\d+)\\)\\s+\\[([\\S|\\s]+)]\\s+-\\s+([\\S|\\s]+)")`)
  от пробелов не ломается — `SanitizePath` их сохраняет. Реальное отличие коллекции
  `/sm-karaoke/done2/...` от `SanitizePath`: в ней сохраняются `&` и `|` (примеры:
  `Глеб Самойлоff & The MatriXX`, `Дом Кукол/2022 - Алло | שָׁלוֹם`), а `SanitizePath`
  оба заменяет на `_`. Поэтому для Яндекс-загрузки вводится отдельный детерминированный
  `YandexMusicNaming` (и его JS-близнец для расширения), который:
  - использует ту же карту замен, что `SanitizePath` (`! ?` и управляющие/NUL/`< > ; " / \`
    → `_`; `'` → `` ` ``; `$` → `s`; `*` → `x`; `:` → `-`), но **сохраняет `&` и `|`**
    как в реальной коллекции;
  - пробелы, запятые, точки, скобки, `[`, `]`, `#`, `+`, `-`, кириллицу и прочие
    обычные символы сохраняет; пробелы вокруг ` - ` и `[...]` не трогает — парсер
    импорта остаётся совместимым;
  - обрезает хвостовые пробелы/точки, ограничивает длину компонента до 255 байт UTF-8
    с учётом расширения; пустой результат → `_`.
  - Отличия от `SanitizePath` ограничены осознанным сохранением `&`/`|` (под реальную
    коллекцию); `:`→`-` и прочие замены наследуются у проекта (в коллекции таких
    символов в выборке не встретилось, замены безопасны и не ломают разметку).
  - Это решение зафиксировано в `contracts/file-layout.md`; тесты — `YandexMusicNamingTest`.
- **Коллизия имён**: если итоговый путь уже занят файлом, не принадлежащим этому
  `track.id` (по реестру/ФС) — не перезаписывать; детерминированно добавить суффикс
  ` [track <trackId>]` перед расширением, записать предупреждение в отчёт/статус.
  (Мультитомные альбомы, где `trackPosition.index` повторяется, обрабатываются этим же
  правилом.)
- **Обложка**: `cover.jpg` в папке альбома; если уже есть — не перекачивать; ошибка
  обложки — предупреждение, не отмена аудио.
- **Атомарность**: все записи (аудио, обложка) — во временный файл в `.tmp` внутри корня
  (та же ФС), проверка, затем `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` только для
  нового/своего файла (не для чужого при коллизии). При рестарте временные файлы не
  считаются скачанными; реестр обновляется только после успешного переноса.
- Очистки/ротации нет (FR-024); удаление только ручное.
- Расширение: тот же относительный путь (`<автор>/<год> - <альбом>/...`) под корнем
  `YandexMusic/` в папке загрузок браузера (`Downloads/YandexMusic/...`), те же имена,
  `cover.jpg` в папке альбома; системный диалог выбора папки не открывается
  (`chrome.downloads.download` с относительным `filename`, `saveAs: false`).

**Rationale**: FR-023/FR-024, KARAOKE-477; прямое сравнение с `/sm-karaoke/done2`
(пробелы и `&`/`|` присутствуют; суффиксы `(сингл)` — часть названия альбома в
каталоге) и совместимость с парсером импорта `Song.createFromPath` (пробелы вокруг `-`
и `[...]` сохраняются и новым naming).

---

## R-008. Админка (webvue3)

**Decision**:
- Маршрут `/yandex-music` в `webvue3/src/router/index.js`, пункт левого меню в
  `webvue3/src/App.vue` («Яндекс.Музыка»).
- `webvue3/src/views/YandexMusicView.vue` + компоненты/стор
  `webvue3/src/components/YandexMusic/` (по образцу `StemJobs`/`Processes`):
  - статус токена (баннер/блок) с инструкцией при `MISSING`/`INVALID`/`UNAUTHORIZED`
    (без вывода токена);
  - настройки: чекбоксы авто-скачивания и периодической проверки, поле интервала (мин),
    кнопка «Сохранить»; lossless и параллельность — только информационно, не редактируются;
  - ручная команда: выбор watched-автора → «Проверить новые альбомы» → таблица
    `direct-albums` (название, год, тип, статус known/new, кнопка «Скачать»), поле
    «id альбома или ссылка» + кнопка скачивания;
  - сводка загрузок: по альбомам/трекам (скачано/пропущено/ошибки/всего, текущий
    процесс/процент/ошибка), с автообновлением по SSE и периодическим опросом пока есть
    активные задачи.
- Запросы — через существующий `promisedXMLHttpRequest` из `lib/utils.js` (как в
  `StemJobs/store.js`), без новых зависимостей.
- SSE: в `App.vue` (центральный `EventSourcePolyfill`) обработать `userEvent.type ===
  'YANDEX_MUSIC_DOWNLOAD'` — обновить store и показать уведомление/ошибку; существующий
  `MESSAGE` «Новый альбом» не трогать. Дополнительно `RECORD_CHANGE` для `tbl_processes`
  уже работает в очереди; страница ориентируется на собственное SSE-событие и опрос.
- Стиль — Vue 3 Options API / Vuex, Bootstrap 5, как в соседних страницах; ESLint/Prettier
  из `webvue3/`.

**Rationale**: FR-027/FR-028/SC-007, решения KARAOKE-478; паттерны существующих страниц.

---

## R-009. Браузерное расширение

**Decision**:
- Каталог `yandex-music-extension/` в корне репозитория; MV3, plain JavaScript, без шага
  сборки и без внешних зависимостей; устанавливается распакованным.
- Структура:
  - `manifest.json` — MV3, permissions: `storage`, `downloads`, `offscreen`, `tabs`
    (для OAuth-вкладки/чтения URL; при возможности достаточно `activeTab`/content-script
    fallback), host_permissions: `music.yandex.ru`, `api.music.yandex.ru`,
    `api.music.yandex.net`, `avatars.yandex.net`, `oauth.yandex.ru`;
  - `background.js` (service worker) — авторизация/токен, API-вызовы, HMAC-подпись,
    оркестрация пакетной загрузки, дедупликация, отчёт;
  - `offscreen.html` + `offscreen.js` — создание Blob URL для расшифрованного файла и
    передача в `chrome.downloads` (service worker не имеет `URL.createObjectURL` для
    больших бинарных Blob; offscreen-документ — штатный MV3-путь). При необходимости
    Chrome/Яндекс.Браузер fallback — data URL/иной документ, но план ориентируется на
    `chrome.offscreen`;
  - `content.js` + `content.css` — кнопки на страницах, извлечение id/данных, показ
    прогресса/отчёта; устойчивость к SPA-навигации и виртуальному DOM;
  - `popup.html`/`popup.js`/`popup.css` — статус авторизации, кнопка входа/переавторизации,
    инструкция, отчёт последнего пакета;
  - `common/naming.js`, `common/signing.js`, `common/crypto.js`, `common/api.js`,
    `common/storage.js` — общие чистые модули; при тестировании — Node.
- Авторизация (FR-031): однократный OAuth implicit (`response_type=token`,
  публичный `client_id` Яндекс.Музыки `23cabbbdc6cd418abb4b39c32c41195d`): background
  открывает вкладку `https://oauth.yandex.ru/authorize?...`; перехват `access_token`
  из редиректа (fragment `#access_token=...`) через listener вкладки/`tabs.onUpdated`
  и/или content-script на `music.yandex.ru`; токен сохраняется в `chrome.storage.local`
  (не в синхронизируемом `storage.sync`), переживает перезапуск браузера. Ручного ввода
  токена нет. При 401 — статус «требуется переавторизация» + инструкция, кнопки
  показывают необходимость входа.
- Данные о треках (FR-032): 
  - страница альбома — `GET /albums/{id}/with-tracks` (primary), fallback — разбор SSR
    `preloadedAlbum.volumes` + `POST /tracks`;
  - плейлист — `GET /playlist/{uuid}` (primary), fallback — SSR
    `preloadedPlaylistByUuid.tracks[].id` + `POST /tracks`;
  - страница трека — id из URL / `preloadedTrack`, `POST /tracks`/`/tracks/{id}/full-info`;
  - страница артиста — только ВИДИМЫЕ на странице треки: собрать id треков из
    отрендеренных/видимых элементов (DOM) и добрать метаданные через API; полный список
    треков артиста не скачивать; альбомы открываются отдельно;
  - виртуальный DOM: id берутся из API/SSR, DOM — только для кнопок и видимых элементов
    страницы артиста; MutationObserver + перехват history API для повторной инъекции
    кнопок после SPA-навигации.
- Кнопки: у каждого музыкального трека — «Скачать»; для списка страницы — «Скачать всё».
  Подкасты/аудиокниги (`album.metaType != music` / `track.type != music`) не показывают
  кнопку/пропускаются.
- Скачивание: запрос `get-file-info` (та же подпись HMAC и заголовок,
  `Authorization: OAuth`), проверка lossless (`quality=lossless` и `codec` flac/flac-mp4),
  скачивание `urls[]`, AES-128-CTR в WebCrypto (нулевой IV), проверка результата
  (минимальная проверка заголовка/файла; FFprobe в браузере нет — проверять магические
  байты контейнера/кодека и ненулевой размер; при сомнении — ошибка трека), передача
  Blob в `chrome.downloads.download` с относительным путём
  `YandexMusic/<автор>/<год> - <альбом>/<год> (<NN>) [<автор>] - <Название>.<ext>`,
  `saveAs:false`, без диалога выбора папки. Обложка `cover.jpg` — в папку альбома.
- Дедупликация (FR-034): `chrome.storage.local` хранит множество успешно скачанных
  `track.id` (отмечать после события `chrome.downloads.onChanged` state=`complete`);
  «Скачать всё» пропускает уже скачанные; одиночная кнопка трека позволяет повторную
  загрузку (перезапись/по явному действию).
- Ошибки (FR-035): 401 — остановить пакет, показать переавторизацию; 429/5xx —
  ограниченные повторы с backoff; истёкшая ссылка — повторный `get-file-info`;
  недоступный/без lossless — пропуск с причиной в отчёте, пакет продолжается.
- Расширение не обращается к локальному сервису/Karaoke и работает при выключенном
  Karaoke (FR-030/SC-009).
- Отчёт: объект последнего пакета в `storage.local` + панель/тост на странице и в popup:
  успешно/пропущено (причина)/ошибка (причина).

**Rationale**: FR-030…FR-035, KARAOKE-476; research-472 (SSR/API источники, виртуализация
DOM).

**Alternatives considered**: content script только по DOM — теряет треки при виртуализации;
локальный сервис — запрещён FR-030; токен в cookie — решение владельца выбрало OAuth
implicit + `chrome.storage.local` (FR-031).

---

## R-010. `checkLastAlbum`: API-обнаружение с сохранением наблюдаемых контрактов

**Decision (принято по ревью плана, 2026-12-27)**: `checkLastAlbum` сохраняется как
отдельный триггер со своим тумблером (`Karaoke.checkLastAlbum`), таймаутом/бэкоффом
(`requestNewSongTimeoutMs` и связанные поля), полями `lastAlbumYm`/`lastAlbumProcessed`
и SSE `MESSAGE` «Новый альбом». Его обнаружение новых альбомов переводится на тот же
unified-сервис и HTTP API `direct-albums` (anonymous), **без Playwright/HTML в этом
мониторинге**. Ветка `if (Karaoke.checkLastAlbum)` в `KaraokeProcessWorker` вызывает
API-метод сервиса (`checkLegacyTrigger`/`checkAuthor`) вместо `checkLastAlbumYm()`
(Playwright). Существующий Playwright-код (`searchLastAlbumYm2/3` и связанные ручные
функции) вне этого пути может остаться в кодовой базе, но в мониторинге загрузки не
используется.

**Как сохраняются наблюдаемые контракты**:
- **Тумблер и расписание**: `Karaoke.checkLastAlbum`, `requestNewSongTimeoutMs`,
  `requestNewSongLastTimeMs/Author/Success*`, `requestNewSongTimeoutIncreaseMs` —
  прежние; меняется только источник результата (HTTP API вместо Playwright-страницы).
- **Круг авторов**: `getAuthorForRequest` (watched, непустой `ymId`, ротация по
  `lastAlbumYm == lastAlbumProcessed`) без нового фильтра `skip` — как сейчас.
- **`lastAlbumYm`**: обновляется названием самого свежего музыкального альбома из
  `direct-albums` (аналог названия из `preloadedAlbums`), как и раньше; запись
  `author.save()` — прежним механизмом.
- **`lastAlbumProcessed`**: этим путём не меняется; сравнение с `lastAlbumYm` и коды
  результата (`1` — новый альбом/название отличается, `0` — совпадает, `-1` — ошибка
  metadata API → увеличение бэкоффа, `-2` — нет автора, `-3` — существующие ветки
  ВПН/авторизации) сохраняются в прежнем месте worker-цикла.
- **SSE «Новый альбом»**: `SNS.send(SseNotification.message(Message(type="info",
  head="Новый альбом", ...)))` при `reason == 1` остаётся в worker-ветке без изменений
  (body — название найденного альбома).
- **Обнаружение для загрузки**: тот же вызов unified-сервиса обновляет known по
  `album.id`, проверяет состав (`with-tracks`, `track.type == music`) и при
  включённом `yandexMusicAutoDownload` + рабочем токене атомарно ставит задачи
  `YANDEX_MUSIC_DOWNLOAD` новым альбомам. Если музыкальных треков нет — задача не
  создаётся (альбом известен, `no_music_tracks` — для ручного API).
- **Обработка ошибок**: вызов обёрнут в try/catch (по аналогии с
  существующей обработкой ошибок поиска альбомов): `Throwable` → `AppLog.error` +
  `SseNotification.error` (или существующий `SNS.send`), возврат `-1`/ошибки API;
  главный цикл очереди не падает. Приватные методы `ApiController` не используются;
  фоновый поток для этого пути не требуется (синхронный HTTP-вызов с таймаутами в том
  же worker-месте, где был Playwright-вызов).

**Rationale**: FR-005/KARAOKE-475 Q2 требуют API без Playwright; FR-010/KARAOKE-478 Q6
требуют оставить `checkLastAlbum` отдельным триггером с тумблером/бэкоффом; описанное
решение удовлетворяет обоим без изменения наблюдаемых полей/SSE.

---

## R-011. Тестирование и валидация

**Decision**:
- Unit-тесты `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/yandexmusic/`:
  - `YandexMusicSigningTest` — HMAC-подпись (порядок полей, codecs без запятых,
    base64 без padding; тестовый ключ, не боевой);
  - `YandexMusicTokenProviderTest` — пустой файл, несколько строк, полный redirect-
    фрагмент, `access_token=...&...`, часть до `&`, `MISSING/INVALID/OK/UNAUTHORIZED`;
  - `YandexMusicNamingTest` — путь/имена/двузначный номер/год/расширения/санитайзинг/
    коллизия `[track <id>]`; сохранение пробелов/`&`/`|`, замены `! ? : * $ '` как в
    `SanitizePath`, совместимость с regex импорта;
  - `YandexMusicApiClientTest` — на встроенном JDK `HttpServer` (без сети):
    подпись/заголовки, 401 → AUTH_REQUIRED, 429/5xx → повторы с backoff (инжектируемый
    sleeper), `preview`/`aac-mp4` → NO_LOSSLESS, `flac`/`flac-mp4` → успех, истёкший
    URL → повторный `get-file-info`/другое зеркало, пустые urls → UNAVAILABLE;
  - `YandexMusicCryptoTest` — AES-128-CTR (синтетические данные), проверка магических
    заголовков/формата;
  - `YandexMusicRegistryTest` — правило skip: запись `DOWNLOADED` + файл есть → skip;
    запись есть, файла нет → перекачка; запись `SKIPPED`/`ERROR` → повтор; `DOWNLOADING`
    с активным чужим `process_id` → skip без дубля; claim неактивного владельца →
    перезахват; один итоговый файл на `track.id` (глобальный дедуп);
  - `YandexMusicAlbumServiceTest` — baseline (все текущие известны, загрузки нет),
    новый `album.id` → загрузка при auto-download on / без загрузки при off, подкасты/
    аудиокниги/also-albums игнорируются, повторный обход не создаёт дублей, альбом без
    музыкальных треков → задача не создаётся/статус `no_music_tracks`; external
    metadata-вызовы до транзакции, known/baseline+enqueue в одной транзакции (rollback
    не оставляет known без задачи), auto-off/token-гейт обновляет known без вставки
    задачи;
  - `YandexMusicConcurrencyTest` — атомарный single-flight: два параллельных вызова
    enqueue одного `albumId` → одна цепочка; точное сравнение `albumId` (1 ≠ 12);
    параллельные проверки одного автора → один baseline/known без дублей; два
    альбома/триггера с одним `track.id` одновременно → одна загрузка (claim);
    выбор lane 3/4, ≤2 активных задач и неблокирование существующих lane;
  - `YandexMusicLegacyTriggerTest` — API-ветка `checkLastAlbum`: коды `0/1/-1/-2`,
    обновление `lastAlbumYm`, отсутствие вызова Playwright-функции;
  - `YandexMusicSchedulerTest` — выключенная проверка — no-op; интервал по свойствам;
    защита от параллельного тика;
  - `YandexMusicApiContractTest` / проверка DTO админ-API (опционально).
- Frontend: `cd webvue3 && npm run lint && npm run format:check && npm run build`.
- Extension: pure JS тесты (Node `node --test`) для `naming/signing/crypto` (плоские
  модули без Chrome API); ручные сценарии — `quickstart.md`.
- `quickstart.md`: воспроизводимые сценарии для owner/lead: миграция, токен-статусы,
  ручное скачивание, идемпотентность/resume, baseline/auto, очередь/параллельность,
  401/ошибки через тесты, админ-страница/SSE, расширение, регресс существующих lane.
- В CI проекта нет автотестов как гейта (Конституция «Тесты»); прогон unit — локально
  через Gradle с `GRADLE_USER_HOME=/home/nsa/Karaoke/.gradle`, проверить компиляцию и
  тесты. Не подключать новые зависимости.

---

## Риски и открытые допущения (для ревью лида)

1. **Lossless-выдача аккаунта** зависит от подписки Плюс и политики Яндекса; живая
   проверка KARAOKE-473 подтвердила `flac-mp4` на одном треке. Код обязан проверять
   `codec`/`quality` в каждом ответе; при понижении — пропуск с причиной (не ошибка
   всей задачи). Проверить на нескольких альбомах вручную (quickstart).
2. **Десктопный ключ/версия клиента** — значения из research-470/473; могут меняться
   при обновлении Яндекс.Музыки. Вынести в один объект констант; предусмотреть
   диагностическую ошибку и ручное обновление. В план не выводим значения ключа.
3. **Формат файла токена**: текущий файл владельца содержит лишние параметры фрагмента
   (KARAOKE-473); план требует парсить `access_token`/часть до `&`, чтобы не блокировать
   работу и не просить владельца переписывать файл. Инструкция рекомендует класть только
   токен.
4. **Санитайзинг имён**: `SanitizePath` пробелы сохраняет, но заменяет `&` и `|` на
   `_`; реальная коллекция `/sm-karaoke/done2` хранит `&`/`|`. `YandexMusicNaming`
   наследует карту `SanitizePath`, сохраняя `&`/`|` и пробелы; `:`→`-` и прочие
   наследуемые замены не ломают парсер `Song.createFromPath` (пробелы вокруг `-` и
   `[...]` сохраняются). Риск: `chrome.downloads` на Windows/некоторых ОС может
   санитизировать `|` в имени файла — проверить на целевой ОС; на админ-машине (Linux)
   расхождений нет.
5. **Мультитомные альбомы**: формат FR-023 не содержит номера тома; при совпадении
   `(NN)` в разных томах будет коллизия → суффикс `[track <id>]` + предупреждение.
6. **Chrome/Яндекс.Браузер MV3**: `chrome.offscreen` — стандартный путь для Blob URL в
   service worker; если конкретная версия Яндекс.Браузера не поддерживает offscreen,
   нужен fallback (data URL или скрытая страница расширения) — проверить вручную.
7. **CORS/токен расширения**: API-вызовы из service worker с host_permissions и
   `Authorization: OAuth`; для метаданных допустим анонимный доступ. Проверить на
   установленном расширении.
8. **Сеть/лимиты Яндекса** (429/капча/регион) — ретраи/диагностика; недоступность
   внешнего API не должна валить существующие lane очереди (изоляция в задаче и
   try/catch в планировщике/цикле).
9. **Миграция на прод-БД не нужна** (karaoke-app не разворачивается на проде), но
    initdb-цепочка с нуля должна проходить; применять на LOCAL вручную.
