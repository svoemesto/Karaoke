# Отчёт: скачивание треков Яндекс.Музыки (приложение + расширение) (KARAOKE-480)

**Спека**: `specs/800-yandex-music-downloader/spec.md` · **План**: `plan.md` · **Задачи**: `tasks.md`
**Ветка**: `800-yandex-music-downloader` · **Дата**: 2026-12-27

## Что сделано

Реализованы обе части спеки: автоматическое/ручное скачивание в `karaoke-app` и
самостоятельное MV3-расширение `yandex-music-extension/`.

| Слой | Что сделано |
|---|---|
| Обнаружение | `YandexMusicAlbumService`: анонимный `direct-albums` (пагинация, только `metaType=music`), baseline по `album.id`, known-альбомы, единая транзакция known + постановка задач под `pg_advisory_xact_lock` (author → album), точный разбор `albumId` из `process_args` |
| Триггеры | `checkLastAlbum` переведён на API-ветку `checkLegacyTrigger` (без Playwright/HTML, тумблер/бэкофф/`lastAlbumYm`/SSE «Новый альбом» сохранены); отдельный `YandexMusicDownloadScheduler` (`yandexMusicPeriodicCheck`, интервал 60 мин, `AtomicBoolean`); ручная команда из админки |
| Очередь | Новый тип `YANDEX_MUSIC_DOWNLOAD`, два выделенных lane 3/4 (максимум 2 задачи-альбома, существующие lane не заняты); одна задача — один альбом, треки последовательно, прогресс в `process_percentage`, итог/ошибка в `process_description` |
| Загрузка | `YandexMusicApiClient`/`YandexMusicDownloadService`: `get-file-info` с OAuth, HMAC-подписью и десктопным заголовком, проверка фактических `quality=lossless`/`codec ∈ {flac, flac-mp4}`, перебор `urls[]`/повторный `get-file-info`, backoff на 429/5xx, AES-128-CTR (`encraw`), `ffprobe` через `runCommand`, атомарная публикация без перезаписи чужих файлов, глобальный дедуп по `track.id`, track-level claim `DOWNLOADING/process_id/claimed_at` |
| Файлы/реестр | Миграция `62_yandex_music.sql` (`tbl_yandex_music_known_albums`, `tbl_yandex_music_tracks`, `recordhash`-триггеры, UNIQUE/CHECK, вне sync); `YandexMusicNaming` по схеме коллекции (`&`, `|`, пробелы сохраняются) |
| Токен | `YandexMusicTokenProvider`: чтение `/sm-karaoke/system/yandex_music_token.txt` при каждом обращении, форматы токена/redirect-фрагмента, статусы `OK/MISSING/INVALID/UNAUTHORIZED`, сброс после обновления файла без restart; токен не логируется и не отдаётся в API/UI |
| Админка | `YandexMusicController` (`/api/yandex-music`: state/settings/authors/check/download/resolve-download/downloads), SSE `YANDEX_MUSIC_DOWNLOAD`, страница `/yandex-music` + пункт меню, настройки/ручная проверка/сводка загрузок в `webvue3` |
| Расширение | `yandex-music-extension/`: MV3 plain JS без сборки; OAuth implicit (tabs.onUpdated + content-script), токен в `chrome.storage.local`; кнопки на страницах альбома/плейлиста/трека/артиста; API primary + best-effort SSR fallback с добором id-only узлов через `POST /tracks`; `get-file-info`/AES-CTR/проверка контейнера; передача байт в offscreen через IndexedDB (не JSON messaging), `chrome.downloads` в `Downloads/YandexMusic/...`; дедуп `ymDownloadedTrackIds`, одиночная кнопка с `force`/`overwrite`; обложка с предупреждением в отчёт; SPA-навигация (page-hook + MutationObserver + интервал fallback) |

## Решения владельца

- Классификация: «Большая»; спецификация и план/задачи/анализ согласованы, FR/SC не
  менялись после утверждения.
- Источник токена — файл владельца вне репозитория; собственный OAuth-flow приложения не
  реализуется. Массовая загрузка идёт в приложение, расширение — самостоятельное.
- Интеграция скачанных треков в каталог Karaoke — вне scope (отдельная задача).

## Проверки (факты с диска, 2026-12-27)

- `GRADLE_USER_HOME=/home/nsa/Karaoke/.gradle ./gradlew :karaoke-app:compileKotlin :karaoke-web:compileKotlin :karaoke-app:ktlintCheck :karaoke-web:ktlintCheck --offline --parallel -Pkotlin.compiler.execution.strategy=in-process` — **BUILD SUCCESSFUL** (20 tasks; lint/compile).
- `GRADLE_USER_HOME=/home/nsa/Karaoke/.gradle ./gradlew :karaoke-app:test --offline --tests 'com.svoemesto.karaokeapp.yandexmusic.*' --rerun-tasks -Pkotlin.compiler.execution.strategy=in-process` — **BUILD SUCCESSFUL**; 11 тестовых классов, **64 tests / 0 failures / 0 errors / 0 skipped** (XML-отчёты).
- `cd webvue3 && npm run lint && npm run format:check && npm run build` — **OK**, Vite build successful (~8.6 с; только существующие предупреждения о chunk size и `::v-deep`).
- `node --test yandex-music-extension/tests/*.test.js` — **21 tests / 21 pass / 0 fail** (naming, signing, crypto, fallback).
- Guard'ы knowledge: `check-knowledge-structure.sh` 9/9 OK; `lint-knowledge.py` OK; `check-feature-doc.sh` OK; `check-recordhash-consistency.py --quiet` exit 0; `check-ssot-impact.py` exit 0 (на незакоммиченном дереве diff-based проверка видит 0 изменённых файлов — будет перепроверено на CI после коммита).
- `git ls-files | grep -iE '\.env$|do\.env$|\.key$|\.pem$|\.p12$|\.pfx$'` — пусто; secret-grep по изменённым/новым файлам — совпадений реальных секретов нет (значения не выводились).
- `git diff --check` — чисто.
- R-11 guard (`no-mp4-mentions`): в фиче по слову владельца неизбежно употребляются
  «скачивание» и названия lossless-кодеков `flac-mp4`/`aac-mp4`; baseline обновлён
  штатной командой `bash tools/check-no-mp4-mentions.sh --update-baseline` (+48 строк),
  сам guard не ослаблялся.

## Не выполнено / риски

- **T070 остаётся `[ ]`**: живые сценарии quickstart (применение миграции 62 к LOCAL-БД,
  реальный токен и сеть Яндекс.Музыки, ручное скачивание, рестарт/параллельность,
  OAuth/SSR в браузере, регресс существующих lane) требуют согласия/участия владельца и
  не выполнялись в этой сессии. Конкурентность PostgreSQL (single-flight/baseline)
  проверяется именно там, а не unit-тестами.
- SSR-fallback расширения — best-effort: встроенный RSC/JSON страницы может меняться;
  id-only узлы добираются через `POST /tracks`, при недоступности API и неполных
  метаданных пакет завершается видимой ошибкой без файлов с мусорными именами.
- Публикация нового файла сделана через hard link + удаление `.tmp` (вместо
  `Files.move(ATOMIC_MOVE)`, который на Linux может молча заменять существующий target);
  это требует той же ФС у `.tmp` и корня, что зафиксировано контрактом.
- Ошибка обложки в backend логируется как предупреждение и не попадает в SSE `message`;
  аудио не отменяется. В расширении предупреждение попадает в `report.warnings`.
