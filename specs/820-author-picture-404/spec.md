# Feature Specification: Картинка автора без записи в `tbl_pictures` и корректный 404 `/api/picture`

**Feature Branch**: `820-author-picture-404`

**Created**: 2026-12-28

**Status**: Реализуется по сообщению владельца от 2026-12-28

**Input**: «Не удалось загрузить картинку: Unexpected end of JSON input Для артиста
„Красная плесень“».

## OpenProject Tracking

**Issue ID**: KARAOKE-429

**Title**: follow-up: картинка автора при отсутствии записи `tbl_pictures`

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-429` |
| Report | `./tools/tracker.sh add-comment KARAOKE-429 --file specs/820-author-picture-404/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-429` |

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-28
- **Grep-запросы**:
  1. `grep -rn "Не удалось загрузить картинку|loadError" webvue3/src`
  2. `grep -rn "PostMapping\\(\"/picture|pictureId|ensurePictureAuthor" karaoke-app/src/main/kotlin`
  3. `grep -rn "picture|картинк" knowledge/domains/catalog/components knowledge/system/frontend`

### Knowledge files consulted

- `knowledge/README.md` — SSoT.
- `knowledge/system/agent-mechanics.md` — правила работы агента.
- `knowledge/domains/catalog/components/pictures.md` — контракт `Pictures` и API.
- `knowledge/domains/catalog/components/author-entity.md` — `pictureId` в DTO автора.
- `knowledge/system/frontend/store-pictures.md` — store картинок.

## User Scenarios & Testing

### User Story 1 — Пустая картинка артиста (P1)

Администратор нажимает на пустую ячейку картинки автора «Красная плесень».
Система не шлёт запрос с `id=0`, а пытается создать картинку автора из
`LogoAuthor.png`. При успехе открывается редактор с картинкой; если файла нет —
показывается понятное сообщение вместо `Unexpected end of JSON input`.

### User Story 2 — Запрос несуществующей картинки (P2)

Любой запрос `POST /api/picture` с `id <= 0` или несуществующим id получает
HTTP 404 и JSON с `error=picture_not_found` и `message`, а не пустое тело `200`.

## Requirements

- **FR-001**: `POST /api/picture` возвращает JSON-ошибку 404 для отсутствующей
  картинки (включая `id=0`) и 200 с DTO для найденной.
- **FR-002**: `POST /api/authors/ensurepicture?authorId=...` находит песню автора
  и вызывает `Song.ensurePictureAuthor()` (создание из `LogoAuthor.png`).
- **FR-003**: Клик по пустой картинке автора в таблицах авторов и альбомов
  вызывает `ensurepicture`, а при ошибке показывает сообщение пользователю.
- **FR-004**: Импорт альбома в каталог досоздаёт картинки автора/альбома для всех
  песен альбома, включая ветку `already_in_catalog`, и логирует сбой.

## Success Criteria

- **SC-001**: Для автора «Красная плесень» после клика по пустой картинке
  создаётся запись `tbl_pictures` и открывается редактор с изображением.
- **SC-002**: Запрос `/api/picture` с `id=0` возвращает 404 JSON, а UI показывает
  текст ошибки, а не `Unexpected end of JSON input`.
- **SC-003**: Ошибка создания картинки не выглядит как успешная загрузка.
