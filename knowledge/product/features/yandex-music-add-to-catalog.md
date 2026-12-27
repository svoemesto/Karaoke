# Per-feature документ: Добавление Яндекс-альбома в каталог

> **Status**: active
> **Feature Key**: yandex-music-add-to-catalog
> **Last Updated**: 2026-12-27
> **Spec**: [specs/809-yandex-music-add-to-catalog/spec.md](../../../specs/809-yandex-music-add-to-catalog/spec.md)
> **Issue**: KARAOKE-480 (Plane), follow-up спеки 805
> **Branch**: `809-yandex-music-add-to-catalog`

## Что делает

Загруженный из Яндекс.Музыки альбом можно добавить в локальный каталог кнопкой
«Добавить в базу» или сразу после загрузки кнопкой «Скачать и добавить в базу».
Добавление переиспользует импорт из папки: создаёт локальный альбом и песни,
назначает обложку из `cover.jpg` с ресайзом до 400×400, связывает Яндекс-записи
с каталогом. Тексты песен сохраняются рядом с аудиофайлами как `.songtext` и при
импорте из папки используются вместо поиска в интернете.

## Зачем

Закрывает шаг «добавить» в цепочке «найти — скачать — добавить» и избавляет
от ручного переноса файлов в каталог и повторного поиска текстов.

## Как работает

- **Текст из Яндекса.** `YandexMusicApiClient.fetchTrackLyrics` подписывает запрос
  Android-ключом и заголовком `YandexMusicAndroid/24023621`, получает ссылку на
  текстовый файл и возвращает его содержимое. `YandexMusicDownloadService`
  сохраняет текст в `<аудио>.songtext` рядом с треком; сбой текста не отменяет
  загрузку аудио.
- **Импорт из папки.** `Song.createFromPath` читает `<аудио>.songtext` (сырое или
  санитизированное имя) и заполняет `source_text`/`IdStatus=1`. `doCreateFromFolder`
  при наличии текста в песне пропускает поиск дубля, аудио-родителя, Яндекс-поиск и
  SearXNG.
- **Добавление в каталог.** `YandexMusicCatalogImportService` находит загруженные
  треки альбома, досоздаёт недостающие `.songtext`, вызывает
  `Song.createFromPath(папка альбома)`, определяет локальный альбом, назначает
  обложку из `cover.jpg` (кроп 1:1, 400×400) и привязывает Яндекс-альбом и треки.
- **API.** `POST /api/yandex-music/albums/{albumId}/add-to-catalog`;
  `POST /api/yandex-music/albums/{albumId}/download?addToCatalog=true`;
  `resolve-download` принимает поле `addToCatalog`. Исполнитель задачи после
  успешной загрузки вызывает импорт.
- **UI.** На `/yandex-music` в ручной панели и сводке загрузок есть кнопки
  «Добавить в базу»; в ручной панели — «Скачать и добавить в базу».

## Инварианты

- Повторное добавление привязанного альбома не создаёт дублей.
- Текст из `.songtext` не перетирается дублем/родителем и не ищется в интернете.
- Аудиофайлы не перемещаются: импорт читает их из папки загрузки.
- Обложка из Яндекса — 400×400, `LogoAlbum.png`, запись `Pictures`.

## Известные ловушки

- Если в папке альбома уже есть `LogoAlbum.png`, автообложка из папки не срабатывает
  (кандидатов больше одного); импорт добавления явно берёт `cover.jpg`.
- При импорте из папки имя аудиофайла может быть санитизировано — `.songtext`
  ищется и по сырому, и по санитизированному имени.
- Текст из Яндекс.Музыки может отсутствовать (404) — это штатная ситуация.

## Ссылки

- Спека: [specs/809-yandex-music-add-to-catalog/spec.md](../../../specs/809-yandex-music-add-to-catalog/spec.md).
- Загрузчик: [yandex-music-downloader.md](yandex-music-downloader.md).
- Привязка: [yandex-music-catalog-links.md](yandex-music-catalog-links.md).
- Код: `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicCatalogImportService.kt`,
  `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicApiClient.kt`,
  `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadService.kt`,
  `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic/YandexMusicDownloadExecutor.kt`,
  `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt`,
  `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Album.kt`,
  `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/YandexMusicController.kt`,
  `webvue3/src/components/YandexMusic/`.
