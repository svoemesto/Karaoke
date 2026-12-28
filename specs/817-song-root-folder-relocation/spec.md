# Feature Specification: Безопасная смена rootFolder песни

**Feature Branch**: `817-song-root-folder-relocation`

**Created**: 2026-12-28

**Status**: Реализуется по решению владельца от 2026-12-28

**Input**: «Почему при попытке изменить корневую папку песни 30543 на
`/sm-karaoke/done2/Jane Air/2026 - Мадонна (сингл)` возникает ошибка 400?» —
и затем «делай» на предложение добавить безопасный механизм переноса `rootFolder`.

## OpenProject Tracking

**Issue ID**: KARAOKE-480

**Title**: Исправление rootFolder песни (follow-up: безопасный перенос между корнями библиотеки)

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-480` |
| Report | `./tools/tracker.sh add-comment KARAOKE-480 --file specs/817-song-root-folder-relocation/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-480` |

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-28
- **Grep-запросы**:
  1. `grep -rn "rootFolder|LibraryRootPolicy|BR-050" karaoke-app/src/main/kotlin karaoke-app/src/test/kotlin`
  2. `grep -rn "rootFolder|repairRootFolder" karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt`
  3. `grep -rn "BR-050|rootFolder" knowledge/ specs/373-pkg-s2-10`

### Knowledge files consulted

- `knowledge/README.md` — правила SSoT.
- `knowledge/system/agent-mechanics.md` — правила работы агента.
- `knowledge/domains/catalog/components/song-entity.md` — `Song.rootFolder`, `repairRootFolder`.
- `knowledge/product/features/yandex-music-downloader.md` — пути загрузки и каталог.
- `specs/373-pkg-s2-10/report.md` — исходная политика BR-050.

## User Scenarios & Testing

### User Story 1 — Перепривязать песню к существующей папке библиотеки (P1)

Администратор в редакторе песни меняет `rootFolder` на другой существующий каталог
под разрешённым корнем библиотеки, где уже лежит файл этой песни. Запрос завершается
успешно, `tbl_songs.root_folder` обновляется.

### User Story 2 — Небезопасные пути по-прежнему отклоняются (P1)

Попытка указать путь вне разрешённых корней, с `..`, относительный, несуществующий,
симлинк, каталог без файла песни или занятый другой песней с тем же именем файла
возвращает 400 без изменения БД.

## Requirements

- **FR-001**: `LibraryRootPolicy.validateRelocationTarget` допускает существующий
  каталог под `PROJECT_ROOT_FOLDERS` (абсолютный, нормализованный, без `..`,
  не симлинк, realpath под корнем).
- **FR-002**: `SongUpdateMapper` при изменении `rootFolder` дополнительно требует,
  чтобы в целевом каталоге был файл этой песни (`Song.rootFolderHasSongFile`) и не было
  другой песни с тем же именем файла в этой папке.
- **FR-003**: Неизменённое legacy-значение `rootFolder` вне разрешённых корней
  не переписывается; фактическая смена на недопустимый путь — 400.
- **FR-004**: Физическое перемещение файлов не выполняется: операция перепривязывает
  запись к уже существующему каталогу библиотеки.

## Success Criteria

- **SC-001**: Для песни 30543 смена `rootFolder` на
  `/sm-karaoke/done2/Jane Air/2026 - Мадонна (сингл)` выполняется без ошибки.
- **SC-002**: Небезопасные пути и каталог без файла песни дают 400 и не меняют БД.
