# Feature Specification: Тип релиза Яндекс-Музыки в таблицах и имени папки

**Feature Branch**: `815-yandex-music-album-type-meta`

**Created**: 2026-12-28

**Status**: Реализуется по решению владельца от 2026-12-28

**Input**: Сохранять и показывать в таблицах дополнительные метаданные альбома
Яндекс-Музыки: что альбом — сингл (тогда к имени папки при скачивании добавляется
` (сингл)`), а также отражать, что альбом — концертная запись.

## OpenProject Tracking

**Issue ID**: KARAOKE-480

**Title**: Скачивание треков Яндекс.Музыки (follow-up: тип релиза и метаданные альбома)

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-480` |
| Report | `./tools/tracker.sh add-comment KARAOKE-480 --file specs/815-yandex-music-album-type/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-480` |

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-28
- **Grep-запросы**:
  1. `grep -rn "metaType|YandexMusicAlbum|parseAlbum|release_type" karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic`
  2. `grep -rn "albumDir|albumDirOnly|YandexMusicKnownAlbum" karaoke-app/src/main/kotlin`
  3. `grep -rn "YandexMusicKnownAlbum|known_albums" knowledge/ specs/800-yandex-music-downloader`

### Knowledge files consulted

- `knowledge/README.md` — правила SSoT.
- `knowledge/system/agent-mechanics.md` — правила работы агента.
- `knowledge/product/features/yandex-music-downloader.md` — загрузка, метаданные, именование.
- `knowledge/product/features/yandex-music-catalog-links.md` — привязка Яндекс → каталог.
- `knowledge/system/infra/sql-migrations.md` — порядок миграций LOCAL-БД.
- `specs/800-yandex-music-downloader/spec.md` — исходные FR по метаданным/именованию.

## User Scenarios & Testing

### User Story 1 — Видеть тип альбома в таблицах (P1)

Администратор на `/yandex-music` видит в таблицах ручной проверки, сводки загрузок
и привязки к каталогу колонку «Тип»: `сингл`, `концертная запись`, `сборник` или
значение `type` из metadata API; в подсказке — исходные `type` и `version`.

### User Story 2 — Скачать сингл в папку с суффиксом (P1)

При скачивании альбома с `type=single` каталог альбома получает имя
`<год> - <название> (сингл)` (суффикс не дублируется, если он уже есть в названии).
Обычные и концертные альбомы именуются как раньше.

## Requirements

- **FR-001**: Metadata API `direct-albums` и `with-tracks` разбирает поля `type`
  и `version`; они сохраняются в `tbl_yandex_music_known_albums`
  (`release_type`, `version`) при upsert и миграции `64_yandex_music_album_meta.sql`.
- **FR-002**: Классификация релиза: сингл — `type=single`; концертная запись —
  `type=live/concert` либо маркер `Live`/«Концерт» в `version` или названии;
  сборник — `type=compilation`.
- **FR-003**: В ответах API (`/authors/{id}/check`, `/albums`, `/downloads`) и в трёх
  таблицах `/yandex-music` показывается подпись типа релиза и исходные поля.
- **FR-004**: При скачивании альбома-сингла имя его папки получает суффикс
  ` (сингл)`; для остальных типов имя не меняется.
- **FR-005**: Существующие записи без новых полей остаются валидными (`type=''`,
  `version=''`); классификация по названию/версии работает и для них.

## Success Criteria

- **SC-001**: Альбом с `type=single` после скачивания лежит в папке
  `<год> - <название> (сингл)`.
- **SC-002**: Альбом с `type=live` или `version=Live...` в таблицах помечен как
  «концертная запись».
- **SC-003**: После миграции 64 повторное применение идемпотентно, initdb-цепочка
  проходит с нуля.
