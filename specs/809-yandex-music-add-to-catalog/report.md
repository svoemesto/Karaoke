# Отчёт: Добавление скачанного Яндекс-альбома в каталог (спека 809)

**Issue**: KARAOKE-480 (follow-up спек 800/805)

**Ветка**: `809-yandex-music-add-to-catalog`

## Что сделано

- `YandexMusicApiClient.fetchTrackLyrics` получает текст трека из API Яндекс.Музыки
  (Android-подпись `HMAC-SHA256(trackId + ts)`, заголовок
  `X-Yandex-Music-Client: YandexMusicAndroid/24023621`); отсутствие текста — `null`.
- `YandexMusicDownloadService` сохраняет текст рядом с аудиофайлом как
  `<имя>.songtext`; сбой/отсутствие текста не отменяет загрузку аудио.
- `Song.createFromPath` читает `.songtext` (сырое/санитизированное имя) и заполняет
  `source_text`/`IdStatus=1`; `doCreateFromFolder` при наличии текста не ищет его
  в интернете и не перетирает дублем/родителем.
- Новый `YandexMusicCatalogImportService` добавляет загруженный альбом в каталог:
  переиспользует `Song.createFromPath`, досоздаёт недостающие `.songtext`,
  назначает обложку из `cover.jpg` (кроп 1:1, 400×400), привязывает Яндекс-альбом
  и треки, обновляет `file_path` реестра после возможного переименования аудио.
- API: `POST /api/yandex-music/albums/{albumId}/add-to-catalog`;
  `POST /api/yandex-music/albums/{albumId}/download?addToCatalog=true`;
  поле `addToCatalog` в `resolve-download`; исполнитель задачи сам добавляет
  альбом после успешной загрузки.
- UI `/yandex-music`: кнопки «Добавить в базу» и «Скачать и добавить в базу»,
  чекбокс «добавить в базу» у загрузки по id/ссылке.
- Спека 809, feature-документ и обновление документации загрузчика/словарей.

## Проверка

- `./gradlew :karaoke-app:compileKotlin` — успешно.
- `./gradlew :karaoke-app:ktlintCheck` — успешно.
- `./gradlew :karaoke-app:test --tests 'com.svoemesto.karaokeapp.yandexmusic.*'` —
  успешно, включая новые тесты подписи текста, API-клиента и `.songtext`.
- `webvue3`: `npm run lint`, `npm run format:check`, unit-тесты, `npm run build` —
  успешно.
- Guard'ы: R-11, feature-doc, SSoT-impact, knowledge structure, doc references —
  успешно.

## Осталось

- Пересобрать `karaoke-app`/`karaoke-webvue3` и перезапустить контейнеры по
  согласию владельца.
- Проверить сценарий на альбоме `7Б — The Best` (загруженные треки, обложка).
