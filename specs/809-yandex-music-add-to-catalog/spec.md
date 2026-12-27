# Feature Specification: Добавление скачанного Яндекс-альбома в каталог

**Feature Branch**: `809-yandex-music-add-to-catalog`

**Created**: 2026-12-27

**Status**: Реализуется по решению владельца от 2026-12-27 (переписка)

**Input**: После загрузки альбома из Яндекс.Музыки должна появиться возможность
добавить его в базу так же, как добавление файлов из папки; создать альбом,
назначить обложку из Яндекса (400×400), получить тексты песен из Яндекса в файлы
`.songtext` и не искать текст в интернете при импорте, а также кнопки
«Добавить в базу» и «Скачать и добавить в базу».

## OpenProject Tracking

**Issue ID**: KARAOKE-480

**Title**: Добавление скачанного Яндекс-альбома в каталог (follow-up спек 800/805)

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-480` |
| Report | `./tools/tracker.sh add-comment KARAOKE-480 --file specs/809-yandex-music-add-to-catalog/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-480` |

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-27
- **Grep-запросы**:
  1. `grep -rniE "lyrics|songtext|timestamp|sign" specs/800-yandex-music-downloader knowledge/product/features/yandex-music-downloader.md`
  2. `grep -rn "createFromPath|findOrCreateForSongImportWithAutoCover|applyAutoAlbumCoverFromFolder" karaoke-app/src/main/kotlin`
  3. `grep -rn "applyDuplicateOriginal|getLyricsSearch|sourceText" karaoke-app/src/main/kotlin`

### Knowledge files consulted

- `knowledge/README.md` — правила SSoT.
- `knowledge/system/agent-mechanics.md` — правила работы агента.
- `knowledge/product/features/yandex-music-downloader.md` — загрузка и реестр Яндекс-Музыки.
- `knowledge/product/features/yandex-music-catalog-links.md` — привязка Яндекс → каталог.
- `knowledge/domains/catalog/components/dictionaries.md` — `Song`, `IdStatus`, `SongType`.
- `knowledge/domains/catalog/components/album-entity.md` — `Album`, обложка.
- `knowledge/guidelines/architecture-conventions.md` — архитектурные ограничения.

## User Scenarios & Testing

### User Story 1 — Скачал альбом и добавил в каталог (P1)

Администратор на `/yandex-music` после завершения загрузки альбома нажимает
«Добавить в базу». Создаются локальный альбом и песни (тем же импортом из папки),
назначается обложка из `cover.jpg` с ресайзом до 400×400, записи Яндекс-реестра
привязываются к созданным альбому и песням.

### User Story 2 — Текст песни из Яндекса (P1)

При загрузке трека из Яндекс.Музыки текст трека (если он есть) сохраняется рядом
с аудиофайлом под тем же именем с расширением `.songtext`. При импорте из папки
такой файл становится `source_text` песни, а поиск текста в интернете для этой
песни не выполняется.

### User Story 3 — Скачать и сразу добавить (P2)

Кнопка «Скачать и добавить в базу» ставит задачу загрузки альбома с признаком
добавления: после успешной загрузки всех треков альбом автоматически добавляется
в каталог.

## Requirements

- **FR-001**: При загрузке каждого музыкального трека из Яндекс.Музыки запрашивается
  его текст; при наличии он сохраняется в `<аудио>.songtext` (UTF-8).
- **FR-002**: Отсутствие текста или сбой его получения не отменяют успешную загрузку
  аудиофайла.
- **FR-003**: `Song.createFromPath` читает `<аудио>.songtext` (сырое или
  санитизированное имя) и заполняет `source_text` и `IdStatus=1`; при импорте из
  папки такой текст не заменяется дублем/родителем и не ищется в интернете.
- **FR-004**: Админ-API `POST /api/yandex-music/albums/{albumId}/add-to-catalog`
  добавляет загруженный альбом в каталог, переиспользуя `Song.createFromPath`.
- **FR-005**: Добавление создаёт/находит локальный альбом, назначает обложку из
  `cover.jpg` (кроп 1:1, ресайз 400×400, `LogoAlbum.png`, запись `Pictures`) и
  привязывает Яндекс-альбом/треки к локальным объектам.
- **FR-006**: `POST /api/yandex-music/albums/{albumId}/download?addToCatalog=true`
  (и поле `addToCatalog` в resolve-download) запускает загрузку и после успешного
  завершения автоматически добавляет альбом в каталог.
- **FR-007**: В интерфейсе `/yandex-music` доступны кнопки «Добавить в базу» для
  загруженного альбома и «Скачать и добавить в базу».
- **FR-008**: Повторное добавление уже привязанного альбома не создаёт дублей;
  возвращается состояние `already_in_catalog`.

## Success Criteria

- **SC-001**: Альбом с загруженными треками (например, `7Б — The Best`) после
  «Добавить в базу» получает локальный альбом, песни, обложку 400×400 и заполненные
  `local_album_id`/`local_song_id`.
- **SC-002**: У песен, добавленных из папки с файлами `.songtext`, `source_text`
  заполнен, а интернет-поиск текста не запускается.
- **SC-003**: Кнопка «Скачать и добавить в базу» доводит альбом до состояния
  «есть в базе» без ручного второго действия.
