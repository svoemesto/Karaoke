# Feature Specification: Тип альбома каталога при добавлении из Яндекс-Музыки

**Feature Branch**: `816-yandex-album-type-catalog`

**Created**: 2026-12-28

**Status**: Реализуется по решению владельца от 2026-12-28

**Input**: «При создании альбома в базе на основе альбома Яндекс.Музыки если тип
альбома сингл/сборник/концертная запись — в базе создаются альбомы с соответствующими
признаками, или как раньше, по умолчанию, "студийный"? Надо чтобы соответствовало,
проверь.»

## OpenProject Tracking

**Issue ID**: KARAOKE-480

**Title**: Скачивание треков Яндекс.Музыки (follow-up: тип альбома каталога из метаданных Яндекса)

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-480` |
| Report | `./tools/tracker.sh add-comment KARAOKE-480 --file specs/816-yandex-music-album-type-catalog/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-480` |

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-28
- **Grep-запросы**:
  1. `grep -rn "albumType|album_type|AlbumType" karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model`
  2. `grep -rn "addAlbumToCatalog|createFromPath" karaoke-app/src/main/kotlin`
  3. `grep -rn "YandexMusicCatalogImportService|album_type" knowledge/ specs/815-yandex-music-album-type`

### Knowledge files consulted

- `knowledge/README.md` — правила SSoT.
- `knowledge/system/agent-mechanics.md` — правила работы агента.
- `knowledge/product/features/yandex-music-downloader.md` — загрузка и добавление в каталог.
- `knowledge/product/features/yandex-music-catalog-links.md` — связь Яндекс → каталог.
- `knowledge/domains/catalog/components/album-entity.md` — `Album`, тип альбома.
- `specs/809-yandex-music-add-to-catalog/spec.md` — импорт скачанного альбома в каталог.

## User Scenarios & Testing

### User Story 1 — Тип альбома каталога совпадает с Яндексом (P1)

Администратор добавляет скачанный Яндекс-альбом в каталог. Созданный локальный альбом
получает `album_type`: `single` для сингла, `compilation` для сборника, `live` для
концертной записи; обычный альбом остаётся `studio`.

### User Story 2 — Ранее созданные связанные альбомы исправляются (P2)

При проверке автора связанные Яндекс-альбомы, у которых в каталоге осталось значение
по умолчанию `studio`, получают тип из сохранённых метаданных Яндекса.

## Requirements

- **FR-001**: Тип альбома каталога определяется из метаданных Яндекса тем же правилом,
  что и подпись в таблицах (`YandexMusicReleaseKind.albumType`): сингл → `single`,
  концертная запись → `live`, сборник → `compilation`, иначе `studio`.
- **FR-002**: При добавлении Яндекс-альбома в каталог (`YandexMusicCatalogImportService`)
  созданный локальный альбом получает соответствующий `album_type`.
- **FR-003**: Автопривязка и проверка автора обновляют `studio`-альбомы по связанным
  Яндекс-записям; явно выставленный оператором не-студийный тип не перезаписывается.

## Success Criteria

- **SC-001**: Скачанный сингл после «Добавить в базу» имеет `album_type=single`.
- **SC-002**: Концертный Яндекс-альбом после добавления/проверки автора имеет
  `album_type=live`; сборник — `compilation`.
- **SC-003**: Обычный альбом остаётся `studio`, ручной не-студийный тип сохраняется.
