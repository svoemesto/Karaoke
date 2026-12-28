# Feature Specification: Приём и обработка всех аудиоформатов Яндекс.Музыки

**Feature Branch**: `818-yandex-all-audio-formats`

**Created**: 2026-12-28

**Status**: Реализуется по решению владельца от 2026-12-28

**Input**: Ошибка по альбому «У Одуванчика Белая Кровь»: трек пропущен с
`quality=lossless, codec=aac-mp4`. Решение владельца: «Мы должны принимать и
обрабатывать ВСЕ форматы, которые возвращает Яндекс.Музыка. А так каждый раз при новом
формате будем пропускать!»

## OpenProject Tracking

**Issue ID**: KARAOKE-480

**Title**: Загрузка Яндекс-Музыки (follow-up: все возвращаемые аудиоформаты)

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-480` |
| Report | `./tools/tracker.sh add-comment KARAOKE-480 --file specs/818-yandex-all-audio-formats/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-480` |

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-28
- **Grep-запросы**:
  1. `grep -rn "isAcceptedDownload|LOSSLESS_SUCCESS_CODECS|FALLBACK_SUCCESS_CODECS|isSupportedContainer" karaoke-app/src/main/kotlin`
  2. `grep -rn "expectedFfprobeCodec|defaultFfprobeCheck|detectContainer" karaoke-app/src/main/kotlin`
  3. `grep -rn "формат|codec|lossless" knowledge/product/features/yandex-music-downloader.md specs/814-yandex-music-mp3-fallback`

### Knowledge files consulted

- `knowledge/README.md` — правила SSoT.
- `knowledge/system/agent-mechanics.md` — правила работы агента.
- `knowledge/product/features/yandex-music-downloader.md` — загрузка, качество и кодек.
- `specs/814-yandex-music-mp3-fallback/spec.md` — предыдущее правило fallback.

## User Scenarios & Testing

### User Story 1 — Любой полный формат Яндекса сохраняется (P1)

Администратор скачивает альбом. Сервер вернул `quality=lossless, codec=aac-mp4` (или
другой полный кодек из списка) — трек принимается, контейнер проверяется, аудиопоток
проверяется через `ffprobe`, файл конвертируется в нативный FLAC и сохраняется по
общей схеме имён.

### User Story 2 — Preview по-прежнему не сохраняется (P1)

Ответ с `quality=preview` отклоняется; пустой кодек также не считается успехом.

## Requirements

- **FR-001**: `YandexMusicConfig.isAcceptedDownload` принимает любой непустой кодек с
  любым качеством, кроме `preview`; белый список кодеков не используется.
- **FR-002**: `YandexMusicCrypto` распознаёт контейнеры FLAC, ISO-BMFF, MP3 и сырой
  AAC; для известных семейств проверяет соответствие, для будущих форматов допускает
  любой распознанный контейнер.
- **FR-003**: `ffprobe` проверяет наличие аудиопотока и длительность > 0; для известных
  семейств — ожидаемый `codec_name`, для будущих — любой непустой аудиокодек.
- **FR-004**: Любой принятый формат, отличный от нативного FLAC, конвертируется в
  нативный FLAC через `ffmpeg`; регистрация успеха — только после проверки результата.
- **FR-005**: `preview` и пустой/нечитаемый аудиофайл отклоняются с видимой причиной.

## Success Criteria

- **SC-001**: Альбом «У Одуванчика Белая Кровь» (SOLA MONOVA, track 148471593) после
  повторного запуска скачивается в `.flac`.
- **SC-002**: Ответ `quality=lossless, codec=aac-mp4` принимается, а не помечается
  `SKIPPED`.
- **SC-003**: `quality=preview` остаётся отклонённым.
