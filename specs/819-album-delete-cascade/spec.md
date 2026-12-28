# Feature Specification: Каскадное удаление альбома и очистка `.songtext`

**Feature Branch**: `819-album-delete-cascade`

**Created**: 2026-12-28

**Status**: Реализуется по решению владельца от 2026-12-28

**Input**: «Надо сделать так, чтобы при удалении альбома удалялись и все его треки
(если это ещё не так). Так же при удалении треков нужно проверить, что вместе с треком
удаляется и его текст из файла .songtext если он есть, мы только что начали его
скачивать и ещё, возможно, не научили удалять вместе с песней.»

## OpenProject Tracking

**Issue ID**: KARAOKE-429

**Title**: Удаление песни с каскадной уборкой (follow-up: каскад при удалении альбома и `.songtext`)

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-429` |
| Report | `./tools/tracker.sh add-comment KARAOKE-429 --file specs/819-album-delete-cascade/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-429` |

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-28
- **Grep-запросы**:
  1. `grep -rn "albums/deletealbum|Album.delete|deleteAlbum" karaoke-app/src/main/kotlin webvue3/src`
  2. `grep -rn "songtext|collectOwnArtifacts|deleteFromDb" karaoke-app/src/main/kotlin karaoke-app/src/test/kotlin`
  3. `grep -rn "song-delete|удаление альбома|songtext" knowledge specs/739-song-delete-cascade`

### Knowledge files consulted

- `knowledge/README.md` — правила SSoT.
- `knowledge/system/agent-mechanics.md` — правила работы агента.
- `knowledge/product/features/song-delete-cascade.md` — каскад удаления песни/альбома.
- `knowledge/domains/catalog/components/album-entity.md` — API удаления альбома.
- `knowledge/domains/catalog/components/song-artifact-ownership.md` — правило владения файлами.
- `knowledge/product/features/yandex-music-downloader.md` — sidecar `.songtext`.

## User Scenarios & Testing

### User Story 1 — Удаление альбома уносит его песни (P1)

Администратор удаляет альбом в таблице «Альбомы». Все песни этого альбома удаляются
штатным каскадом (`SongDeletionService`): строки каталога, серверные строки, файлы и
объекты — с фоновой уборкой. Затем удаляется запись альбома.

### User Story 2 — `.songtext` удаляется вместе с песней (P1)

При удалении песни (как через актуальный `/api/song/delete`, так и через старый
`Song.deleteFromDb`) удаляется файл `<fileName>.songtext`, если он есть. Файл
соседней песни не затрагивается.

## Requirements

- **FR-001**: `POST /api/albums/deletealbum` при включённом `songDeleteEnabled` удаляет
  все песни альбома через `SongDeletionService.delete` (каскад LOCAL/SERVER + фоновая
  уборка), затем запись `tbl_albums`.
- **FR-002**: До удаления проверяются все песни альбома: чужая папка (`not_owned`) или
  активный процесс (`process_running`) блокируют операцию целиком.
- **FR-003**: Если альбома нет — 404; при выключенном флаге — 503; при отказе БД — 500.
- **FR-004**: Штатная уборка песни удаляет все её артефакты по строгому правилу
  владения, включая sidecar `.songtext`; legacy `Song.deleteFromDb` также удаляет
  `<fileName>.songtext`.

## Success Criteria

- **SC-001**: После удаления альбома с N песнями в `tbl_songs` не осталось песен с
  его `album_id`, а `tbl_albums` не содержит запись альбома.
- **SC-002**: При удалении песни её `.songtext` исчезает с диска; `.songtext` соседней
  песни остаётся.
- **SC-003**: Альбом с активным процессом или чужой папкой не удаляется частично.
