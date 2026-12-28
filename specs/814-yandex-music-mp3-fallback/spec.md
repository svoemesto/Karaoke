# Feature Specification: Fallback mp3 → FLAC при отсутствии lossless в Яндекс.Музыке

**Feature Branch**: `814-yandex-music-mp3-fallback`

**Created**: 2026-12-28

**Status**: Реализуется по решению владельца от 2026-12-28

**Input**: Решение владельца: «Если лосслесс нет - скачивать мп3 и преобразовывать его
во flac как и остальное.» Причина — альбом 63040 (`7Б — 7 лет. Юбилейный`, 18 треков):
13 треков скачаны в lossless, 5 треков Яндекс отдаёт только как полный mp3
(`quality=nq`, `codec=mp3`), и они пропускались как `SKIPPED`.

## OpenProject Tracking

**Issue ID**: KARAOKE-480

**Title**: Скачивание треков Яндекс.Музыки (follow-up: fallback mp3 → FLAC)

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-480` |
| Report | `./tools/tracker.sh add-comment KARAOKE-480 --file specs/814-yandex-music-mp3-fallback/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-480` |

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-28
- **Grep-запросы**:
  1. `grep -rn "lossless|quality|codec" specs/800-yandex-music-downloader knowledge/product/features/yandex-music-downloader.md`
  2. `grep -rn "isLosslessContainer|defaultFfprobeCheck|needsFlacConversion" karaoke-app/src/main/kotlin`
  3. `grep -rn "NO_LOSSLESS|SKIPPED" karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/yandexmusic`

### Knowledge files consulted

- `knowledge/README.md` — правила SSoT.
- `knowledge/product/features/yandex-music-downloader.md` — загрузка, реестр и политика качества.
- `knowledge/domains/processing/components/async-process-queue.md` — очередь и кортежи.
- `specs/800-yandex-music-downloader/spec.md` — исходные FR-015/SC-002 (обновлены этой спекой).

## User Scenarios & Testing

### User Story 1 — Трек без lossless всё равно попадает в каталог (P1)

Администратор скачивает альбом Яндекс.Музыки. У части треков Яндекс отдаёт только
полный mp3 (`quality=nq`, `codec=mp3`). Система скачивает такой трек, проверяет
аудиокодек через `ffprobe`, конвертирует его в нативный FLAC (`ffmpeg -compression_level 8`)
и сохраняет итоговый `.flac` по общей схеме имён вместе с остальными треками.

### User Story 2 — Повторное скачивание добирает ранее пропущенные треки (P1)

Трек, ранее помеченный `SKIPPED` из-за отсутствия lossless, при повторном скачивании
альбома заново берётся в работу и успешно сохраняется как FLAC.

## Requirements

- **FR-001**: Если для трека доступен lossless (`quality=lossless`,
  `codec ∈ {flac, flac-mp4}`), скачивается и сохраняется он — как раньше.
- **FR-002**: Если lossless недоступен, но сервер вернул полный mp3
  (`quality=nq`, `codec=mp3`), трек скачивается и автоматически конвертируется в
  нативный FLAC; итоговый файл и запись реестра имеют формат `flac`.
- **FR-003**: Preview (`quality=preview`) и иные неподтверждённые кодеки MUST NOT
  сохраняться; при отсутствии и lossless, и полного mp3 трек помечается причиной и
  пропускается.
- **FR-004**: Фактический контейнер и аудиокодек проверяются до регистрации успеха:
  для fallback ожидается MP3-контейнер и `ffprobe codec_name=mp3`, после конвертации —
  нативный FLAC (`codec_name=flac`, длительность > 0).
- **FR-005**: Ранее пропущенные треки (`SKIPPED`) при повторном запуске загрузки
  перезахватываются и обрабатываются по новым правилам.

## Success Criteria

- **SC-001**: Альбом `7Б — 7 лет. Юбилейный` после повторного скачивания содержит все
  18 треков в `.flac`; 5 треков без lossless сохранены через fallback mp3 → FLAC.
- **SC-002**: Доля preview-файлов среди зарегистрированных треков — 0%.
- **SC-003**: При наличии lossless выбранный файл не меняется на mp3.
