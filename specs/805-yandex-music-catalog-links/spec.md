# Feature Specification: Привязка Яндекс.Музыки к каталогу и папка автора

**Feature Branch**: `805-yandex-music-catalog-links`

**Created**: 2026-12-27

**Status**: Реализуется по решению владельца от 2026-12-27 (переписка: «Делай»)

**Input**: Продолжение KARAOKE-480 (спека 800). Владелец поставил следующую ступень
к кортежу «найти — скачать — добавить»: записи Яндекс-альбомов и Яндекс-треков
должны ссылаться по id на альбом/трек каталога; скачивание новых альбомов должно
идти в уже существующую папку автора каталога (пример: `/sm-karaoke/done2/Jane Air`).

## OpenProject Tracking

**Issue ID**: KARAOKE-480

**Title**: Привязка Яндекс.Музыки к каталогу и загрузка в папку автора (follow-up спеки 800)

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-480` |
| Report | `./tools/tracker.sh add-comment KARAOKE-480 --file specs/805-yandex-music-catalog-links/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-480` |

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-27
- **Grep-запросы**:
  1. `grep -rliE 'яндекс.музык|yandex.?music|lastAlbumYm' knowledge/` → `knowledge/product/features/yandex-music-downloader.md`, `knowledge/domains/persistence/domain.md`, `knowledge/system/infra/sql-migrations.md`.
  2. `grep -rliE 'привязк|local_album|каталог.*альбом' knowledge/` → отдельных документов о привязке Яндекс-альбомов к каталогу нет (Searched: только общие правила каталога).
  3. `grep -rliE 'root_folder|repairRootFolder|PROJECT_ROOT_FOLDERS' knowledge/` → `knowledge/domains/catalog/components/song-entity.md`, `knowledge/domains/health/components/health-report.md`, `knowledge/domains/persistence/domain.md`.

### Knowledge files consulted

- `knowledge/README.md` — правила SSoT.
- `knowledge/domains/README.md` — реестр доменов.
- `knowledge/system/agent-mechanics.md` — правила работы агента.
- `knowledge/product/features/yandex-music-downloader.md` — реализация спеки 800.
- `knowledge/domains/persistence/domain.md` — локальные таблицы Яндекс-Музыки, recordhash.
- `knowledge/domains/catalog/components/song-entity.md` — `root_folder` и починка пути (BR-073).
- `knowledge/domains/catalog/components/album-entity.md` — сущность `Album`.
- `knowledge/domains/catalog/components/author-entity.md` — `Author`, `ymId`, `watched`.
- `knowledge/system/infra/sql-migrations.md` — порядок и идемпотентность миграций.
- `knowledge/guidelines/architecture-conventions.md` — архитектурные ограничения.

## User Scenarios & Testing

### User Story 1 — Уже есть в каталоге, значит скачивать не надо (P1)

Владелец проверяет наблюдаемого автора. Яндекс-альбом совпадает с локальным альбомом
однозначно (тот же автор, год и нормализованное название) — запись Яндекс-альбома
получает `local_album_id`, авто-скачивание пропускается. Если совпадение неоднозначное
или названия различаются версионными уточнениями, альбом остаётся без ссылки и может
быть привязан вручную.

### User Story 2 — Скачано, но не добавлено (P1)

У Яндекс-альбома есть загруженные треки (`tbl_yandex_music_tracks.status = DOWNLOADED`),
но `local_album_id` пуст (или у трека пуст `local_song_id`) — админка показывает это
состояние и позволяет привязать альбом/треки вручную.

### User Story 3 — Новый альбом скачивается в папку автора каталога (P1)

Для нового альбома наблюдаемого автора загрузчик определяет папку автора по
фактическому расположению его песен в каталоге (а не по имени артиста Яндекса) и
складывает файлы в `<папка автора>/<год> - <альбом>/...`. Временные `.part`
находятся в той же файловой системе. Обложка кладётся туда же. Прежний
`/sm-karaoke/work/yandex-music` остаётся fallback для авторов вне каталога.

## Requirements

- **FR-001**: Связь односторонняя: `tbl_yandex_music_known_albums.local_album_id` →
  `tbl_albums.id` и `tbl_yandex_music_tracks.local_song_id` → `tbl_songs.id`;
  nullable, FK `ON DELETE SET NULL`. В `tbl_albums`/`tbl_songs` Яндекс-поля не
  добавляются.
- **FR-002**: Миграция `63_yandex_music_catalog_links.sql` идемпотентна, обновляет
  recordhash-триггеры обеих Яндекс-таблиц.
- **FR-003**: Автопривязка альбома — только при однозначном совпадении в рамках
  автора и года: полное нормализованное название либо базовое совпадение, где
  различия в скобках — только тип релиза (`сингл`/`single`/`EP`/`OST`). Версионные
  уточнения (`Live`, `Remixed`, `Reissue`, `Remastered`, «из шоу» и т.п.) требуют
  ручной привязки.
- **FR-004**: Автопривязка треков выполняется только внутри привязанного локального
  альбома по тому же консервативному правилу; неоднозначные треки остаются
  непривязанными.
- **FR-005**: Ручная привязка/отвязка альбома и трека в админке `/yandex-music`;
  поиск локальных альбомов, показ песен привязанного альбома. Отвязка альбома
  отвязывает и его зарегистрированные треки.
- **FR-006**: Альбом с заполненным `local_album_id` не скачивается автоматически;
  ручной запрос скачивания возвращает `409 ALREADY_IN_CATALOG`. Исполнитель задачи
  дополнительно проверяет связь перед загрузкой.
- **FR-007**: Папка автора определяется по `tbl_songs` автора: для каждого
  сохранённого `root_folder` применяется тот же перебор кандидатов и проверка
  фактического файла песни, что в `Song.repairRootFolder`; берётся родитель
  реального каталога альбома. При нескольких папках выбирается папка большинства
  песен; при равенстве — legacy fallback.
- **FR-008**: Новый альбом кладётся в `<папка автора>/<год> - <санитайзенное название>`;
  временные файлы — в каталоге альбома (та же ФС), `file_path` в реестре для новых
  записей — абсолютный; старые относительные пути читаются от прежнего корня.
- **FR-009**: Если целевая папка альбома уже используется песнями каталога
  (`tbl_songs.root_folder`), а альбом не привязан, задача завершается понятной
  ошибкой и не подмешивает файлы в чужой альбом.
- **FR-010**: Админ-API `/api/yandex-music` дополняется чтением привязок и ручными
  операциями; существующие ответы получают `localAlbumId`/`localAlbumName`/`linkedTracks`.
- **FR-011**: Существующая логика скачивания, конвертации в FLAC, дедупликации по
  `track.id`, claim и очереди не меняет своего контракта.

## Success Criteria

- **SC-001**: Для всех наблюдаемых авторов на текущей базе папка автора определяется
  как фактическое место файлов (проверено: 101 автор → `done2/<автор>`; старые пути
  `done1` с `done_files` не выбираются).
- **SC-002**: Автопривязка не создаёт ложных пар для `Greatest Hits` vs
  `Greatest Hits (Live)`, `White Bambi` vs `White Bambi (Remixed)`,
  `Jane Air` vs `Jane Air (Reissue)`.
- **SC-003**: Альбом с `local_album_id` не ставится в очередь и отклоняется ручным
  API; после снятия связи снова доступен.
- **SC-004**: Новый альбом реально скачивается в папку автора каталога; существующие
  файлы и `done_files` не затрагиваются.
- **SC-005**: Ручная привязка/отвязка альбома и трека отражается в списке и не
  ломает существующий реестр/очередь.

## Out of Scope

- Автоматический шаг «добавить»: создание `Album`/`Song`, импорт скачанных файлов и
  запуск обработки — следующая задача кортежа.
- Перенос уже скачанных файлов из `/sm-karaoke/work/yandex-music` в каталог.
- Изменение браузерного расширения (`yandex-music-extension`).
- Изменение правил определения «нового альбома» и baseline.
