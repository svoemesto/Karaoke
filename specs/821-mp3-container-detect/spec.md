# Feature Specification: Распознавание MP3 без ID3-тега при проверке контейнера

**Feature Branch**: `821-mp3-container-detect`

**Created**: 2026-12-28

**Status**: Реализуется по сообщению владельца от 2026-12-28

**Input**: «Ошибка: альбом „Удар по яйцам (Улучшенное звучание)“ — скачано 8,
пропущено 0, ошибок 1 (файл не соответствует кодеку mp3)».

## OpenProject Tracking

**Issue ID**: KARAOKE-480

**Title**: follow-up: MP3 без ID3 определяется как AAC

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-480` |
| Report | `./tools/tracker.sh add-comment KARAOKE-480 --file specs/821-mp3-container-detect/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-480` |

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-28
- **Grep-запросы**:
  1. `grep -rn "не соответствует кодеку" karaoke-app/src/main/kotlin`
  2. `grep -rn "detectContainer|isSupportedContainer|ADTS" karaoke-app/src`
  3. `grep -rn "формат|кодек|контейнер" knowledge/product/features/yandex-music-downloader.md`

### Knowledge files consulted

- `knowledge/README.md` — SSoT.
- `knowledge/system/agent-mechanics.md` — правила работы агента.
- `knowledge/product/features/yandex-music-downloader.md` — политика форматов.

## Requirements

- **FR-001**: `detectContainer` распознаёт ADTS AAC только при `layer == 00`
  (биты 2..1 второго байта заголовка), а не по одной сигнатуре `0xFFF`.
- **FR-002**: MP3 без ID3-тега, начинающийся с MPEG-кадра (`FF FB ...`),
  определяется как `AudioContainer.MP3` и принимается для `codec=mp3`.
- **FR-003**: Регрессия закрыта тестом `YandexMusicCryptoTest`.

## Success Criteria

- **SC-001**: Трек `127034418` («Бредовые байки 3», `quality=nq`, `codec=mp3`,
  транспорт `encraw`) после расшифровки распознаётся как MP3, проходит `ffprobe`
  и конвертируется в `.flac`.
