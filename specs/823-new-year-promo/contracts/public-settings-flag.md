# Contract: флаг акции `freeAccessUntil` в `tbl_public_settings`

## Ключ и формат

- Ключ: `freeAccessUntil` (обычный operational-ключ).
- Значение: ISO-8601 local date-time, таймзона Europe/Moscow, например
  `2027-01-12T23:59:00`. Пустая строка / отсутствие строки / невалидный формат /
  ошибка чтения → акция выключена (fail-safe).
- Семантика: `CatalogFreeAccess.isActiveNow(db) == (now < freeAccessUntil)`.
  Граница включительна с другой стороны: в момент `freeAccessUntil` и после — обычные
  правила (Edge Cases спеки: до 12.01 23:59 МСК включительно).

## Периметр доступа (спека 564, public-settings-perimeter)

- Запись: только `PublicSettingsWebController.setProperty` с `X-Internal-Secret`
  и nginx allow-list админ-машины (webvue3 `/publicsettings`).
- Публичное чтение (`GET /api/properties/getproperty`): ключ НЕ добавляется в
  `PUBLIC_KEYS` (`PublicSettingsWebController.kt:405`) — анонимам значение не отдаётся.
- `SECRET_KEYS` не расширяется.

## Миграция

`deploy/karaoke-db/65_free_access_until.sql` (style `07_public_settings.sql`):
INSERT ключа с пустым значением по умолчанию; идемпотентна (ON CONFLICT / guard).
Значение проставляет админ в день запуска акции.

## Fail-safe (образец News kill-switch, News.kt:489-512)

- Чтение через `prepareStatement`, `use {}` на connection/statement/resultSet.
- Любое исключение → AppLog.warn (category `infra.player.access` или отдельная,
  code вида `FREE-ACCESS-001`, поля reason=cause/text, стектрейс не печатаем —
  конвенция BR/KARAOKE-730) и возврат `false`.
- Никаких println; SLF4J/AppLog (ADR local-0005).

## Управление в админке (FR-004)

- webvue3 `/publicsettings` — строка ключа `freeAccessUntil` редактируется штатной
  таблицей настроек (`PublicSettingsTable.vue`); значение проставляется/очищается админом.
- Выключение акции = очистка значения (или установка даты в прошлое).