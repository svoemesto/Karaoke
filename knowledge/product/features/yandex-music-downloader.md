# Per-feature документ: Скачивание треков Яндекс.Музыки

> **Status**: active
> **Feature Key**: yandex-music-downloader
> **Last Updated**: 2026-12-28 (тип релиза и метаданные альбома, спека 815)
> **Spec**: [specs/800-yandex-music-downloader/spec.md](../../../specs/800-yandex-music-downloader/spec.md)
> **Issue**: KARAOKE-480 (Plane), карта решений KARAOKE-469, source KARAOKE-468
> **Branch**: `800-yandex-music-downloader`
> Per-feature документ (Constitution § VI FR-009).

## Что делает

Администратор Karaoke видит в админке страницу `/yandex-music`: статус OAuth-токена
владельца, настройки авто-скачивания и отдельной периодической проверки, ручную
команду «Проверить новые альбомы» для наблюдаемого автора (`direct-albums`), скачивание
альбома по кнопке или по id/ссылке и сводку загрузок. Новые альбомы наблюдаемых авторов
(`Author.watched` с непустым `ymId`, без фильтра `skip`) обнаруживаются анонимным HTTP
API `direct-albums` по `album.id`; первый обход автора фиксирует baseline и ничего не
скачивает автоматически.

Загрузка идёт через общую очередь `KaraokeProcess` (тип `YANDEX_MUSIC_DOWNLOAD`, два
выделенных lane 3/4 → максимум 2 одновременных загрузки). Одна задача — один альбом,
треки скачиваются последовательно: `get-file-info` с OAuth-токеном, HMAC-подписью и
десктопным заголовком, проверка фактических `quality`/`codec` (принимается любой
полный формат, кроме `preview`; формат проверяется по контейнеру и через `ffprobe`),
расшифровка AES-128-CTR (`encraw`), проверка `ffprobe`, автоматическая конвертация в
нативный FLAC (как при импорте треков из папки: `ffmpeg`, `-compression_level 8`),
атомарный перенос в `<папка автора каталога>/<год> - <альбом>/<год> (<NN>) [<автор>] - <Название>.flac`,
текст трека (если есть) — в `<файл>.songtext` рядом,
(для авторов вне каталога — fallback в `/sm-karaoke/work/yandex-music/<автор>/...`),
обложка `cover.jpg` в том же каталоге. Выбор папки автора и привязка Яндекс-записей
к каталогу описаны в [yandex-music-catalog-links.md](yandex-music-catalog-links.md).
Реестр `tbl_yandex_music_tracks` (глобальный дедуп по `track.id`) и
`tbl_yandex_music_known_albums` — локальные таблицы админ-машины, в sync не входят.

Отдельное браузерное расширение `yandex-music-extension/` (MV3, plain JS, без сборки)
качает треки с текущей страницы Яндекс.Музыки без запущенного Karaoke: OAuth implicit
однократно, токен и скачанные `track.id` в `chrome.storage.local`, файлы через
`chrome.downloads` в `Downloads/YandexMusic/...` с той же схемой имён.

## Зачем

Существующий мониторинг находил новые альбомы, но не сохранял аудио; сторонние решения
владелец считал нерабочими. Фича даёт автоматическое получение треков новых альбомов в
максимального качества для админ-машины и ручное скачивание с сайта; добавление в каталог —
отдельная спека [809](../../../specs/809-yandex-music-add-to-catalog/spec.md).

## Как работает

- **Очередь**: `executeStep` воркера по типу `YANDEX_MUSIC_DOWNLOAD` вызывает
  `executeYandexMusicDownload` (`services/yandexmusic`). Задача-альбом ставится
  одношаговым кортежем `["runFunctionWithArgs","yandexMusicDownload","albumId=…","authorId=…"]`,
  `songId=0`; выбор lane 3/4 — по числу активных задач; прогресс — callback в
  `percentage`. Итог (`downloaded/skipped/failed/total` + причина) передаётся воркеру
  callback'ом `onDescription` и сохраняется в `process_description`; при исключении
  воркер дописывает ERROR-причину через `appendErrorReason`, сохраняя счётчики.
  `DONE` — только если все музыкальные треки обработаны как `DOWNLOADED`/`SKIPPED`;
  `ERROR`-трек или фатальная ошибка (включая 401) дают задачу `ERROR` и SSE `ERROR`;
  сбой одного трека не отменяет остальные. SSE `YANDEX_MUSIC_DOWNLOAD` отправляется
  и при ошибках до/вне цикла (`with-tracks`, загрузка автора, no-music, обложка).
  Восстановление — существующий `setWorkingToWaiting`.
- **Обнаружение**: `YandexMusicAlbumService` (`direct-albums` all pages → фильтр
  `metaType=music` и `track.type=music`; `also-albums` не используется). Внешние вызовы
  `direct-albums`/`with-tracks` — до транзакции; known/baseline и вставка цепочек — одна
  транзакция под `pg_advisory_xact_lock` (`author_id`, затем `albumId` новых альбомов по
  возрастанию). Single-flight по альбому — точное числовое сравнение `albumId` из
  `process_args`. `checkLastAlbum` сохранён как отдельный триггер (тумблер, бэкофф,
  `lastAlbumYm`/`lastAlbumProcessed`, SSE «Новый альбом»), но обнаружение в нём идёт
  через тот же API-сервис (`checkLegacyTrigger`), без Playwright. Отдельный таймер
  `YandexMusicDownloadScheduler` (`@Scheduled fixedDelay 60s`, `yandexMusicPeriodicCheck`,
  интервал из `yandexMusicPeriodicCheckIntervalMinutes`, дефолт 60).
  Из metadata API разбираются `type` и `version` альбома; они сохраняются в
  `tbl_yandex_music_known_albums` (`release_type`, `version`) и возвращаются в API
  (`/authors/{id}/check`, `/albums`, `/downloads`). Классификация
  `YandexMusicReleaseKind`: `type=single` — «сингл», `type=live/concert` или
  `Live`/«Концерт» в `version`/названии — «концертная запись», `type=compilation` —
  «сборник», прочее — исходный `type`. В таблицах `/yandex-music` есть колонка «Тип».
  При скачивании альбома-сингла к имени папки добавляется ` (сингл)`
  (без дублирования, если суффикс уже есть в названии).
- **Загрузка трека**: `YandexMusicDownloadService` — claim трека в реестре (`DOWNLOADING`,
  `process_id`, `claimed_at` под `pg_advisory_xact_lock` по `track_id`; активный чужой
  claim → skip, `DOWNLOADED`+файл → skip, иначе claim/перезахват), затем `get-file-info`,
  проверка `quality`/`codec`: `preview` отклоняется, остальные непустые кодеки
  принимаются; фактический формат проверяется по контейнеру и через `ffprobe`,
  затем конвертируется в нативный FLAC. Скачивание `urls[]`, AES-CTR
  при `encraw` (при `EXPIRED_LINK`/`RETRYABLE`/`UNAVAILABLE` по медиа-URL перебираются
  зеркала `urls[]`, затем ограниченный повторный `get-file-info`), `ffprobe` через
  `runCommand`, конвертация в нативный FLAC тем же способом, что при импорте из папки
  (`ffmpeg -i <src> -compression_level 8 <dst>.flac -y`, исходный временный файл
  удаляется, результат проверяется `ffprobe`), атомарный перенос из временного файла
  в целевом каталоге (та же ФС), фиксация
  `DOWNLOADED`/`SKIPPED`/`ERROR` со
  снятием claim. Фиксация проверяет, что UPDATE затронул ровно 1 строку: при сбое трек
  не считается успешным, а только что перенесённый целевой файл удаляется (с логом при
  неудаче). После успешного трека обложка `cover.jpg` кладётся в каталог альбома по тому
  же автору, что и файл. Автор для имён файлов/каталога обложки — тот, для которого
  запрошено скачивание (наблюдаемый/выбранный автор), независимо от порядка
  исполнителей в альбоме; fallback при пустом имени — `track.artists[0]` →
  `album.artists[0]`. Таймаут чтения медиа —
  отдельный `MEDIA_READ_TIMEOUT_MS` (метаданные — `READ_TIMEOUT_MS`).
  `YandexMusicApiClient.fetchTrackLyrics` подписывает запрос Android-ключом и
  `X-Yandex-Music-Client: YandexMusicAndroid/24023621`, получает `downloadUrl`
  текста и сохраняет текст в `<аудио>.songtext` (ошибка/отсутствие текста не
  отменяет загрузку аудио).
  401 останавливает задачу («требуется переавторизация»), 429/5xx — ограниченные повторы,
  истёкшая ссылка — повторный `get-file-info`, отсутствие и lossless, и полного mp3 /
  недоступность — пропуск
  с причиной.
- **Токен**: `YandexMusicTokenProvider` читает `/sm-karaoke/system/yandex_music_token.txt`
  при каждом обращении (redirect-фрагмент/часть до `&` поддерживается), статусы
  `OK`/`MISSING`/`INVALID`/`UNAUTHORIZED`; значение не логируется/не показывается.
- **Админка**: `YandexMusicController` (`/api/yandex-music`) и `webvue3`-страница
  `/yandex-music`; SSE-тип `YANDEX_MUSIC_DOWNLOAD` шлётся при завершении/ошибке задачи.
  Список найденных альбомов автора упорядочен по году по убыванию, внутри одного
  года — по `albumId` по убыванию.
  Коды ошибок API — по контракту (`INVALID_REQUEST`, `NOT_FOUND`, `TOKEN_REQUIRED`,
  `UPSTREAM_UNAVAILABLE`; плюс контрактные `NOT_MUSIC_ALBUM`/`INVALID_ALBUM_REF`).
  `downloadSummary`: `total` — сумма всех строк реестра по альбому (включая
  `DOWNLOADING`); статус — активный процесс → `QUEUED`/`WORKING`, иначе реестр
  (`DONE` при наличии только `DOWNLOADED`/`SKIPPED` без ошибок, `PARTIAL`/`ERROR` при
  `ERROR`-треках), иначе последний терминальный процесс `DONE`/`ERROR`, иначе `IDLE`;
  `lastError` — причина из реестра или из описания последнего процесса.
  Панель «Привязка к каталогу» показывает `local_album_id`/`local_song_id`,
  состояние «в базе / скачано, не добавлено», поиск локальных альбомов и песен,
  ручные «Привязать»/«Отвязать»; коды `ALREADY_IN_CATALOG`/`INVALID_REQUEST`.
  Кнопки «Добавить в базу» и «Скачать и добавить в базу» вызывают
  `YandexMusicCatalogImportService`: импорт из папки (`Song.createFromPath`),
  обложка из `cover.jpg` 400×400, привязка альбома/треков, тип альбома каталога
  (`album_type`: `single`/`compilation`/`live`, иначе `studio`) по метаданным
  Яндекса. Тексты из `.songtext`
  читаются при импорте и отключают интернет-поиск текста.
- **Расширение**: `common/api.js` (metadata/download), `common/naming.js`,
  `common/signing.js`, `common/crypto.js`, `common/storage.js`,
  `common/transfer.js` (IndexedDB для бинарных байт service worker ↔ offscreen),
  `background.js` (OAuth implicit, оркестрация, перебор зеркал), `offscreen.js`
  (Blob URL → `chrome.downloads`), `page-hook.js` (main-world перехват
  `pushState`/`replaceState`/`popstate`), `content.js` (кнопки на страницах, видимые
  треки артиста, захват OAuth-фрагмента, SSR fallback), `popup`.
  Байты не передаются через `runtime.sendMessage` (JSON); background пишет их в IndexedDB
  по `jobId`, offscreen читает, создаёт Blob URL и после `downloads.onChanged`
  `complete`/`interrupted` отвечает, запись удаляется. OAuth-фрагмент ловится и
  `tabs.onUpdated`, и content-script'ом на `music.yandex.ru`. Fallback альбома/плейлиста
  при недоступности metadata API — best-effort: встроенное SSR-состояние
  (`preloadedAlbum.volumes`, `preloadedPlaylistByUuid.tracks`) и/или id из DOM →
  `POST /tracks`; разбор SSR зависит от формата страницы и не гарантируется. Ошибка
  обложки — предупреждение в отчёте (`warnings`), не `failed`. «Скачать всё» пропускает
  `ymDownloadedTrackIds`; одиночная кнопка передаёт `force`, перекачивает с `overwrite`.
  SSR-узлы только с `{id}` считаются неполными: при наличии id background добирает
  полные метаданные через `POST /tracks`; если название/исполнитель/номер/альбом так и
  не получены, возвращается понятная ошибка, файлы с пустыми/мусорными именами не
  сохраняются.

## Инварианты

- Максимальное качество: принимается любой полный ответ metadata API Яндекса, кроме
  `quality=preview`; белый список кодеков отсутствует. Фактический контейнер и
  аудиопоток проверяются до регистрации успеха, итоговый файл приложения — нативный
  FLAC (`.flac`), любой другой формат конвертируется тем же `ffmpeg`.
  ADTS AAC распознаётся только при `layer=00` в заголовке; MP3 без ID3-тега
  (`FF FB ...`) — это MPEG-кадр, а не AAC (регрессия исправлена в спеке 821).
- Новизна — только по `album.id` (`tbl_yandex_music_known_albums`); baseline при первом
  обходе автора, авто-скачивание выкл по умолчанию.
- Тип релиза не меняет состав загрузки: сингл скачивается как альбом; суффикс
  ` (сингл)` влияет только на имя папки.
- Тип альбома каталога при добавлении из Яндекса: сингл → `single`, сборник →
  `compilation`, концертная запись → `live`, обычный → `studio`. Проверка автора
  и автопривязка исправляют связанные альбомы со значением по умолчанию `studio`;
  явно выставленный не-студийный тип сохраняется.
- Круг авторов: `watched=true` и непустой `ymId`; отдельного фильтра `skip` нет.
- Глобальный дедуп по `track.id`: один итоговый файл на трек; повторный трек из другого
  альбома не скачивается.
- Не более 2 одновременно работающих задач-альбомов (lane 3/4); существующие lane не
  блокируются.
- Одна транзакция `known/baseline → enqueue`; `pg_advisory_xact_lock` для author/album/track.
- Альбом без музыкальных треков задачу не создаёт (`no_music_tracks`).
- Никаких токенов/подписанных URL/ключей в логах, UI, БД, ответах API.
- Тексты песен в аудиофайл не встраиваются; текст из Яндекса хранится рядом
  как `.songtext`; автоочистки/ротации нет, но при удалении песни sidecar
  `<имя>.songtext` удаляется вместе с остальными её артефактами.
- Связь с каталогом односторонняя (Яндекс → каталог): `local_album_id` /
  `local_song_id`, nullable, `ON DELETE SET NULL`; альбом с заполненным
  `local_album_id` не скачивается автоматически и отклоняется ручным API.

## Известные ловушки

- Внутреннее API Яндекс.Музыки неофициальное: ключ подписи/версия десктопного клиента
  могут меняться — вынесены в `YandexMusicConfig`; при сбое задача завершается видимой
  ошибкой.
- Анонимный `get-file-info` (без токена) возвращает 200 `preview` — это не успех; код
  всегда проверяет `quality`/`codec`.
- `KaraokeDbTable.save()` глотает UNIQUE-конфликты — реестр/known обновляются явным
  upsert; claim и смена статуса — короткими транзакциями.
- Не оставлять внешние вызовы внутри транзакций advisory-lock (долгие блокировки).
- Имя файла: пробелы/`&`/`|` сохраняются (как в `/sm-karaoke/done2`); `SanitizePath`
  заменяет `&`/`|` на `_`, поэтому используется свой `YandexMusicNaming`.
- На Linux `Files.move(..., ATOMIC_MOVE)` без `REPLACE_EXISTING` молча заменяет
  существующий файл; для публикации нового имени используется атомарный `createLink` без
  замены (+ удаление `.part`), замена допустима только для файла, который реестр уже
  закрепил за тем же `track.id`; при гонке — детерминированный суффикс ` [track <id>]`.
- В расширении MV3 Blob URL нельзя создать в service worker — используется offscreen-документ.
- `chrome.runtime.sendMessage` JSON-сериализует значения: большие `Uint8Array` (FLAC)
  передаются через общий extension-origin IndexedDB (`common/transfer.js`).
- `chrome.downloads` пишет в `Downloads/YandexMusic/` относительно папки загрузок браузера.

## Ссылки

- Спека и план: `specs/800-yandex-music-downloader/spec.md`, `plan.md`, `research.md`,
  `data-model.md`, `contracts/`, `quickstart.md`, `tasks.md`.
- Следующий шаг: [спека 805](../../../specs/805-yandex-music-catalog-links/spec.md) и
  [yandex-music-catalog-links.md](yandex-music-catalog-links.md).
- Код: `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/`,
  `karaoke-app/.../controllers/YandexMusicController.kt`,
  `karaoke-app/.../model/YandexMusicTrack.kt`, `YandexMusicKnownAlbum.kt`,
  `deploy/karaoke-db/62_yandex_music.sql`, `63_yandex_music_catalog_links.sql`,
  `64_yandex_music_album_meta.sql`,
  `webvue3/src/views/YandexMusicView.vue`,
  `webvue3/src/components/YandexMusic/`, `yandex-music-extension/`.
- Runbook токена: [yandex-music-token.md](../../guidelines/runbooks/yandex-music-token.md).
- Доменные компоненты: `processing/components/async-process-queue.md`,
  `processing/components/karaoke-properties.md`, `processing/components/schedulers.md`,
  `integration/components/external-api-clients.md`, `persistence/domain.md`,
  `sse/domain.md`, `karaoke-web/domain.md`, `system/infra/sql-migrations.md`.
- Решения: KARAOKE-469 (карта), KARAOKE-470…479, research-отчёты в `.scratch/karaoke/`.
