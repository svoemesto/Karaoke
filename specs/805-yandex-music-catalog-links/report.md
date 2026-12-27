# Report: 805-yandex-music-catalog-links

**Issue**: KARAOKE-480 (follow-up спеки 800)
**Branch**: `805-yandex-music-catalog-links`
**Date**: 2026-12-27

## Что сделано

- Миграция `deploy/karaoke-db/63_yandex_music_catalog_links.sql`:
  `tbl_yandex_music_known_albums.local_album_id` →
  `tbl_albums(id) ON DELETE SET NULL`, `tbl_yandex_music_tracks.local_song_id` →
  `tbl_songs(id) ON DELETE SET NULL`, индексы, обновление recordhash-триггеров.
  Применена к LOCAL-БД (колонки/ограничения проверены).
- `YandexMusicCatalogLinkService`: консервативная автопривязка альбомов/треков
  (полное совпадение; базовое — только при различии в типе релиза, без
  `Live`/`Remixed`/`Reissue`), ручные link/unlink, поиск локальных альбомов/песен,
  списки known-альбомов и зарегистрированных треков с состоянием привязки.
  Отвязка/смена альбома очищает привязки его треков; автопривязка треков — только
  внутри связанного локального альбома.
- `YandexMusicCatalogPathResolver`: папка автора определяется по фактическому
  расположению файлов песен (тот же перебор кандидатов и проверка файла, что в
  `Song.repairRootFolder`), при нескольких папках — большинство песен, иначе legacy
  fallback.
- Загрузка приложения: новый альбом пишется в `<папку автора>/<год> - <альбом>/`;
  временные `.part` — в целевом каталоге (та же ФС); `file_path` новых записей —
  абсолютный, старые относительные читаются от прежнего корня. Проверка коллизии
  с существующим каталогом альбома по `root_folder` (включая устаревшие пути).
- Запрет повторной загрузки: известный альбом с `local_album_id` не ставится в
  автоочередь; ручной API возвращает `409 ALREADY_IN_CATALOG`; executor
  дополнительно проверяет связь.
- Админ-API `/api/yandex-music`: `/albums`, `/albums/{id}/link|unlink|tracks`,
  `/tracks/{id}/link|unlink`, `/local-albums`, `/local-albums/{id}/songs`;
  расширены DTO списка/сводки.
- UI: новая панель `YandexMusicLinksPanel` на `/yandex-music` (состояние «в базе /
  скачано, не добавлено / не привязан», поиск локального альбома, ручная привязка,
  просмотр и привязка зарегистрированных треков); на панели проверки кнопка
  скачивания блокируется для альбома с привязкой.
- Knowledge: новый `knowledge/product/features/yandex-music-catalog-links.md`,
  обновлены `yandex-music-downloader.md`, `domains/persistence/domain.md`,
  `system/infra/sql-migrations.md`; обновлены FR-023/контракт раскладки спеки 800
  (по решению владельца от 2026-12-27).

## Проверки

- `./gradlew :karaoke-app:test --tests 'com.svoemesto.karaokeapp.yandexmusic.*'` — 79 тестов, 0 падений.
- `./gradlew :karaoke-app:ktlintCheck` — OK.
- `./gradlew :karaoke-app:compileKotlin :karaoke-web:compileKotlin` — OK.
- `webvue3`: `npm run lint`, `npm run format:check`, `npm run build` — OK.
- `check-recordhash-consistency.py --quiet`, `check-no-mp4-mentions.sh --quiet` — OK.
- `check-knowledge-structure.sh`, `lint-knowledge.py` — OK.
- На текущей базе проверено, что 101 наблюдаемый автор разрешается в `done2/<автор>`;
  старые `done1`-каталоги с `done_files` не выбираются. Проверка эвристики
  сопоставления на 212 known-альбомах: 160 безопасных совпадений, ложные пары
  `Greatest Hits / Greatest Hits (Live)`, `White Bambi / White Bambi (Remixed)`,
  `Jane Air / Jane Air (Reissue)` отсечены.

## Остаточное / примечания

- Автоматический шаг «добавить» (создание `Album`/`Song`, импорт и обработка
  скачанного) — следующая задача кортежа; в этой спеке вне области.
- Уже скачанные файлы из `/sm-karaoke/work/yandex-music` не переносились.
- После выката новой версии для заполнения связей нужно выполнить обычную проверку
  авторов (или ручную привязку); миграция на LOCAL-БД уже применена.
- Для активации кода в работающем `karaoke-app` требуется перезапуск контейнера с
  предварительной остановкой очереди (отдельное согласие владельца по Pass 380).
