# Implementation Plan: Фильтры каталога не должны менять имена при поиске

**Branch**: `794-fix-catalog-name-filters` | **Date**: 2026-11-30 | **Spec**: [spec.md](spec.md)

**Input**: Feature specification from `specs/794-fix-catalog-name-filters/spec.md`
(Plane: `KARAOKE-445`, карта решений `KARAOKE-438`, баг-репорт `KARAOKE-436`)

**Design research**: [research.md](research.md) — все решения Phase 0 с
обоснованиями и отклонёнными альтернативами.

**Note**: этот план описывает **исправление существующего кода**, а не новую
подсистему. Ключевые артефакты Phase 1: [data-model.md](data-model.md),
[contracts/](contracts/), [quickstart.md](quickstart.md).

---

## Summary

Фильтры каталога по имени (исполнитель, группа, альбом, название песни)
сравнивают значение с базой **как есть** — без преобразования, предназначенного
для путей и имён файлов. Преобразование (`&`→`_`, `:`→`-`, `'`→`` ` ``,
`$`→`s`, `*`→`x`, `!`/`?`/`;`/`"`/`<`/`>`/`|`→`_`) остаётся ровно там, где
значение действительно является путём или именем файла: при сборке путей
артефактов, при переименовании файлов на диске, при формировании ключей
хранилища.

Технически: с санации снимаются 8 веток `Song.getWhereList`
(`file_name`, `root_folder`, `song_name`, `song_author`, `author`, `author_in`,
`song_album`, `album`); две проверки коллизии (импорт папки и переименование
файла) переводятся на общий помощник, который ищет уже заведённую песню по
**обоим** написаниям имени файла — сырому и преобразованному — в папке с
сырым значением; обнаружение дубля при импорте пишется в журнал импорта
(`AppLog`) с именем файла и id существующей песни, вторая запись не создаётся.
Данные каталога не меняются, формат ответов публичного API не меняется.

---

## Technical Context

**Language/Version**: Kotlin 1.9.x, JDK 17 (модуль `karaoke-app`), Gradle multi-module

**Primary Dependencies**: Spring Boot (Web MVC), сырой JDBC (`KaraokeConnection`)
— JPA/Hibernate запрещены (Constitution II, R-07)

**Storage**: PostgreSQL (сырой JDBC, `SqlWhere` — параметризованный `WHERE`),
MinIO (S3-совместимое объектное хранилище для медиа), Redis не используется

**Testing**: JUnit 5 (`karaoke-app/src/test/kotlin/...`), `MockJdbc` +
`FakeKaraokeConnection` — тесты без БД; `npm run lint` / `npm run build`
для фронта (`karaoke-public`, `webvue3`) — правок фронта в этой фиче нет

**Target Platform**: Linux-сервер (docker-compose); `karaoke-app` — admin-машина,
`karaoke-web` — прод

**Project Type**: web-service (backend Kotlin/Spring + два фронта Vue 3)

**Performance Goals**: фильтры каталога — hot path админки (`POST /api/songs`) и
публичного сайта (`/songs`, `/zakroma`); правка не должна добавлять запросов к БД
в публичном контуре. Проверка коллизии — 1 SELECT на файл импорта (как сейчас),
в 2× написаниях за счёт одного помощника (см. ниже — 1 SELECT на написание).

**Constraints**: ответы публичного API не меняются (FR-011); данные каталога не
мигрируются (следов прежней санации 0 строк); значения фильтров идут в SQL
**только параметром** `?` (BR-028…BR-237, `knowledge/domains/persistence/domain.md`);
«пусто ≠ ошибка чтения» (FR-014)

**Scale/Scope**: каталог — 26 547 песен локально (прод — 18k+); под фильтр
каталога с `&` попадают 528 + 18 + 12 = 558 записей (557 различных песен —
одна песня, id 26079, имеет `&` и в альбоме, и в названии), 209 из них готовы
(`id_status=6`); изменяемых файлов кода — **2** (`Song.kt`,
`SongUpdateMapper.kt`), новых тестов — **2** (`SongNameFilterTest.kt` —
фильтры, `SongFileCollisionTest.kt` — коллизии файлов), файлов `knowledge/` — **3
изменяемых + 1 новый**

**Неизвестных не осталось** — все вопросы Technical Context закрыты в
[research.md](research.md) (R1…R9). Открытые для подтверждения лида пункты
вынесены в раздел «Точки, требующие подтверждения лида».

---

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

| Принцип | Проверка | Итог |
|---|---|---|
| **I. Self-contained автопайплайн** | Правка не затрагивает пайплайн (ffmpeg/melt/Demucs). | ✅ PASS |
| **II. Сырой JDBC, без JPA** | Правка остаётся в слое `Song.getWhereList`/`SqlWhere` — сырой JDBC. JPA-импорты не добавляются (R-07 `tools/check-no-jpa-imports.sh` — зелёный). | ✅ PASS |
| **III. Двух-БД синхронизация** | `tbl_songs` — syncable-сущность; изменяются только условия чтения (`WHERE`), не колонки и не `recordhash`. Синхронизация не затронута. | ✅ PASS |
| **IV. Async-очередь** | Не затронута. | ✅ PASS |
| **V. Двух-фронтенд** | Фронт не меняется (правка только в `karaoke-app`). | ✅ PASS |
| **VI. Code standards (FR-006/007/009)** | FR-006 — публичный API не меняется (формат ответов прежний), новых публичных API нет; FR-007 — ktlint-базлайн не трогаем, новых нарушений не вносим; FR-009 — per-feature документ `knowledge/product/features/catalog-name-filters.md` обновляется в том же PR (см. research R6). | ✅ PASS |
| **VII. Cross-machine setup** | Не затронута. | ✅ PASS |
| **VIII. Секреты и git-гигиена** | Секреты не читаются и не пишутся; `deploy/.env` не трогается. | ✅ PASS |
| **IX. Knowledge-first** | Pre-flight выполнен (5 шагов): `knowledge/README.md`, `knowledge/domains/README.md`, 3 grep-запроса по `knowledge/`, `knowledge/domains/catalog/domain.md` + `knowledge/domains/catalog/components/*`, `knowledge/system/agent-mechanics.md` + локальные ADR (`local-0007`, `local-0008`). Код изучен **после** — через `codegraph_explore` (`Song.getWhereList`, `SanitizePath.sanitizePath`, `Song.createFromPath`, `SongUpdateMapper.apply`, `SqlWhere`). | ✅ PASS |
| **IX.3. Subagent isolation** | Правка выполняется в существующей ветке `794-fix-catalog-name-filters`, параллельных субагентов на PR-ветки нет. | ✅ PASS (не применимо) |

**Complexity Tracking**: нарушений нет — раздел пуст.

### Повторная проверка после Phase 1 (design)

Constitution Check перепроверен **после** того, как появился дизайн (D1–D6,
`data-model.md`, `contracts/`). Результат не изменился; отдельно проверены
пункты, на которые дизайн мог повлиять:

| Принцип | Что проверил дизайн | Итог |
|---|---|---|
| VI (FR-009) | Дизайн добавил изменение кода в `karaoke-app` → требуется per-feature документ `knowledge/product/features/catalog-name-filters.md` в том же PR (иначе нарушение Constitution VI) | ✅ учтено в D6 |
| IX + Hard Gate «Knowledge SSoT» | Правка `Song.kt` попадает под правило `.ssot-map.yml` (`requires: knowledge/domains/catalog/components/dictionaries.md`) — гейт `tools/check-ssot-impact.py` требует изменения **самого** этого файла | ✅ учтено в D6 |
| II (сырой JDBC) | Дизайн D2 добавляет чтение через существующий `Song.loadListFromDb`/`SqlWhere` — нового persistence-механизма, JPA и внешних зависимостей не вводится | ✅ PASS |
| FR-011 (нет миграции) | Дизайн D2/D3 не добавляют ни колонок, ни миграций: смешанный режим хранения обрабатывается чтением обоих написаний | ✅ PASS |
| FR-010 (остальные фильтры прежне) | Дизайн D1 перечисляет изменяемые ветки списком; `status`/`tags`/`filter_status_process_*`/`text` не входят в него | ✅ PASS |
| IX.3 | Дизайн не предполагает параллельных PR-веток | ✅ не применимо |

---

## Дизайн (Phase 1, сжато; детали — в `data-model.md` и `contracts/`)

### D1. `Song.getWhereList` — значение фильтра сравнивается как есть

С санации (`rightFileName()`) снимаются 8 веток; остальные текстовые фильтры
(`status`, `tags`, `filter_status_process_lyrics|_karaoke|_demo`, `text`) не
трогаются (решение владельца № 2).

```kotlin
// было
if (args.containsKey("author")) where.add("LOWER(song_author) = ?", args["author"]?.rightFileName()?.lowercase())
// стало
if (args.containsKey("author")) where.add("LOWER(song_author) = ?", args["author"]?.lowercase())
```

Ключевые слова колонок остаются константами кода; **значение** уходит
параметром `?` (контракт `SqlWhere` не меняется).

### D2. Проверка коллизии — оба написания имени файла

Новый общий помощник на `Song` (см.
[contracts/file-collision-detection.md](contracts/file-collision-detection.md)):

```kotlin
fun findExistingByFileNameSpellings(
    fileNameSpellings: List<String>,   // набор написаний имени файла (см. ниже)
    rootFolder: String,                 // СЫРОЕ значение папки
    database: KaraokeConnection,
    storageService: KaraokeStorageService,
    storageApiClient: StorageApiClient,
): List<Song>
```

Его вызывают **оба** места проверки коллизии — импорт (`Song.createFromPath`)
и переименование (`SongUpdateMapper.apply`) — чтобы правило «все написания»
жило в одном месте.

**Набор названий (решение лида, Q3).** В базе один и тот же физический файл
лежит под **ровно тремя** написаниями, и проверка обязана охватить все три:

| # | Написание | Почему есть в базе |
|---|---|---|
| 1 | санитизированное | современный импорт, коллизии в папке не было |
| 2 | санитизированное + `" (N)"` | современный импорт, коллизия была: суффикс добавляется к **санитизированному** имени (`Song.kt:9818-9821`) |
| 3 | сырое | легаси-импорт, до появления санитайзера (549 строк `file_name` с `&`) |

Вариант «сырое + `" (N)"`» в базе **не встречается** (легаси-импорт суффикс не
добавлял) и в набор **не входит** — набор без нужды не расширяем. При
переименовании набор — из двух написаний {санитизированное, сырое}: суффикс
там не участвует.

### D3. Импорт — пропуск дубля с записью в журнал

Ветка «файл уже заведён» в `createFromPath` перестаёт быть пустой: пишется
`AppLog.warn(category = CATEGORY, code = "SONG-IMPORT-002",
event = "song.import.duplicate_skipped", fields = …)` — имя файла, папка, id и
сохранённое имя уже заведённой песни. Вторая запись не создаётся;
`FolderImportResult.skippedFilesCount` уже это отражает.

### D4. Переименование — сообщение называет существующее имя

`fileNameRenameError` называет **фактически сохранённое** имя файла
существующей песни (`existing.fileName`), а не только запрошенное.

### D5. Регрессионный тест

`karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/model/SongNameFilterTest.kt` —
для всех 6 имённых фильтров значение в `where.params` сырое («чиж & co», не
«чиж _ co») + инвариант «значение уходит параметром `?`» (стиль
`SqlInjectionRegressionTest.kt:50-70`). Тест сначала **красный** на текущем
коде (`knowledge/system/agent-mechanics.md` п. 7) — факт фиксируется в отчёте
о шаге реализации.

Второй тестовый файл — `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/model/SongFileCollisionTest.kt`:
проверяет, что поиск существующего файла идёт по трём написаниям имени
(санитизированное, санитизированное + `" (N)"`, сырое), а `root_folder`
сравнивается сырым; привязанные параметры — исходные строки без подстановки
`_` (FR-006, FR-007). Оба теста — часть шага реализации, оба входят в
приёмочный прогон.

### D6. Правило в `knowledge/`

| Файл | Что в нём | Основание |
|---|---|---|
| `knowledge/domains/catalog/domain.md` | Инвариант домена № 6 + термины «Имя каталога» / «Имя файла» / «Путь» | FR-012, SC-007 |
| `knowledge/domains/catalog/components/song-entity.md` | Контракт фильтров каталога и проверки коллизии | FR-012 |
| `knowledge/domains/catalog/components/dictionaries.md` | Ссылка на инвариант в словарях домена | **CI-гейт SSoT**: `.ssot-map.yml` (`Song.kt` → `requires: …/dictionaries.md`) |
| `knowledge/product/features/catalog-name-filters.md` | per-feature документ: 6 обязательных секций FR-009 | Constitution VI |
| `knowledge/product/README.md` | **Правка существующего** файла: строка нового документа в индекс продуктовой ветки — выполняется в шаге implement (задача T031); на шаге plan файл не создан и не изменён | профиль B: родитель — этот файл |

**Linking Protocol (L3 → L2 → L1).** Новых L3-компонентных файлов **не
создаётся** — правятся существующие `domain.md`, `song-entity.md`,
`dictionaries.md`; новых доменов нет → `knowledge/domains/README.md` не
затрагивается. Per-feature документ — профиль B, к нему Linking Protocol не
применяется, но индекс ветки `knowledge/product/README.md` пополняется.

**Проверки:** `tools/check-feature-doc.sh` (6 секций, slug == имя файла,
status), `tools/check-knowledge-structure.sh`, `tools/lint-knowledge.py`,
`tools/check-ssot-impact.py`.

---

## Покрытие требований (FR → D) и критериев (SC)

Трассировка, из которой `tasks.md` строит привязку каждой задачи. Покрытие
прямое, если требование проверяется собственным изменением, и косвенное —
если оно следует из другого пункта.

| FR | Формулировка (кратко) | Покрытие |
|---|---|---|
| FR-001 | Сравнивать имя каталога как есть | **прямое** — D1 |
| FR-002 | Правило действует для всех фильтров по имени (исполнитель, группа, альбом, песня, набор имён) | **прямое** — D1 (8 веток, включая `author_in`) |
| FR-003 | Преобразование продолжает применяться к путям и именам файлов | **прямое (ограничение)** — 153 вызова `rightFileName()` не трогаются; проверяется `SanitizePathTest` + подсчёт вызовов |
| FR-004 | «&» не подменяется на «любой символ» (запрос «Бонни & Клайд» ≠ «Бонни и Клайд») | **прямое** — D1 (снятие санации убирает `_`-wildcard) + проверка в D5/quickstart § 7 |
| FR-005 | Поиск по альбому находит все 12 песен «Sex & Violence» и не посторонние | **косвенное через D1** (ветка `album`/`song_album`) + приёмка в quickstart § 5/§ 7 |
| FR-006 | Проверка коллизии при импорте учитывает оба написания имени файла и исходное значение папки | **прямое** — D2 (набор из трёх написаний, `rootFolder` сырой) |
| FR-007 | Проверка коллизии при переименовании учитывает оба написания | **прямое** — D2 (тот же помощник) |
| FR-008 | Обнаружение дубликата при импорте → пропуск + запись в журнал импорта, без второй записи | **прямое** — D3 |
| FR-009 | Коллизия при переименовании → отказ с названием существующего имени файла | **прямое** — D4 |
| FR-010 | Поведение остальных текстовых полей прежнее | **прямое (ограничение)** — D1 не трогает `status`/`tags`/`filter_status_process_*`/`text`; регрессия `SqlInjectionRegressionTest` |
| FR-011 | Формат ответов публичного API не меняется, данные не меняются | **прямое (ограничение)** — нет изменений в DTO/контроллерах/схеме; числа в quickstart § 5.1 те же |
| FR-012 | Правило зафиксировано в `knowledge/` как правило предметной области, без ADR | **прямое** — D6 |
| FR-013 | Регресс-тест: падает на текущем коде, проходит после правки; значение — параметром `?` | **прямое** — D5 |
| FR-014 | Пустой результат ≠ сбою чтения | **косвенное** — поведение `loadListFromDb` не меняется; регрессия `SqlInjectionRegressionTest` |

| SC | Критерий | Где проверяется |
|---|---|---|
| SC-001 | «Чиж & Co» → 84 песни, «Глеб Самойлоff & The MatriXX» → 109 | quickstart § 5.3 (локально) и § 7 (прод) |
| SC-002 | «Sex & Violence» → ровно 12 песен | quickstart § 5.1, § 7 |
| SC-003 | 0 ложных совпадений «Бонни & Клайд» → «Бонни и Клайд» | quickstart § 5.1, § 7 + D5 |
| SC-004 | 558 песен с `&` доступны для поиска | quickstart § 5.1, § 7 (`songs?author=`, `songs/count`) |
| SC-005 | Повторный импорт не увеличивает число записей; в журнале — пропуск | quickstart § 6 + D3 |
| SC-006 | Ни одна из 26 547 песен не перестаёт находиться | quickstart § 5.1 (контрольные числа те же) + § 5.2 (контрольный фильтр) |
| SC-007 | Правило зафиксировано в `knowledge/` | D6 + проверки `check-feature-doc.sh`, `lint-knowledge.py` |

---

## Project Structure

### Documentation (this feature)

```text
specs/794-fix-catalog-name-filters/
├── spec.md                       # спека (закоммичена, d9008f1d) — НЕ переписывается
├── plan.md                       # этот файл (/speckit.plan)
├── research.md                   # Phase 0 output (/speckit.plan)
├── data-model.md                 # Phase 1 output (/speckit.plan)
├── quickstart.md                 # Phase 1 output (/speckit.plan)
├── contracts/
│   ├── catalog-filter-values.md      # контракт: значение фильтра каталога
│   └── file-collision-detection.md   # контракт: проверка коллизии (оба написания)
├── checklists/
│   └── requirements.md           # чеклист качества спеки (закоммичен)
└── tasks.md                      # Phase 2 output (/speckit.tasks — НЕ создаётся этим шагом)
```

### Source Code (repository root)

```text
karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/
├── model/
│   ├── Song.kt                    # ИЗМЕНЯЕТСЯ: getWhereList (D1), createFromPath + новый
│   │                              # помощник findExistingByFileNameSpellings (D2, D3)
│   └── SqlWhere.kt                # НЕ трогается — контракт параметризованного WHERE прежний
└── controllers/
    └── SongUpdateMapper.kt        # ИЗМЕНЯЕТСЯ: проверка коллизии через помощник + текст
                                   # сообщения (D2, D4)

karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/model/
├── SongNameFilterTest.kt          # НОВЫЙ: регресс-тест фильтров (D5)
└── SongFileCollisionTest.kt       # НОВЫЙ: проверка коллизий по трём написаниям (D2)

knowledge/
├── domains/catalog/
│   ├── domain.md                  # ИЗМЕНЯЕТСЯ: инвариант домена № 6 + термины (D6)
│   └── components/
│       ├── song-entity.md         # ИЗМЕНЯЕТСЯ: контракт фильтров + проверка коллизии (D6)
│       └── dictionaries.md        # ИЗМЕНЯЕТСЯ: ссылка на инвариант (гейт SSoT, D6)
└── product/
    ├── README.md                  # ИЗМЕНЯЕТСЯ: строка нового документа в индекс ветки (D6)
    └── features/
        └── catalog-name-filters.md  # НОВЫЙ: per-feature документ (Constitution VI, FR-009)
```

**Structure Decision**: существующая структура монорепозитория Karaoke
(back-end `karaoke-app` + `karaoke-web`, фронты `webvue3` и `karaoke-public`,
слой знаний `knowledge/`). Правка локальна для `karaoke-app` и слоя знаний;
новых модулей, новых зависимостей и новых схем БД не вводится. `karaoke-web`
не меняется: публичные контроллеры уже передают имена в фильтр как есть —
дефект был целиком в `Song.getWhereList`.

---

## Влияние на соседние места (проверено, ничего не меняется)

| Место | Почему не затронуто |
|---|---|
| 153 вызова `rightFileName()` в сборщиках путей (`Song.kt` 68, `KaraokeProcess.kt` 66, `StemJobProcessing.kt` 7, `PublicPlayerController.kt` 3, `ApiController.kt` 3, прочие 6) | Значение там — путь или имя файла (FR-003) |
| `status`, `tags`, `filter_status_process_*`, `text` | Решение владельца № 2 |
| `PublicApiController` / `Zakroma` | Передают имена в фильтр как есть; правка — в приёмнике (`getWhereList`) |
| `Album.getWhereList`, `Author.getWhereList`, `Pictures.getWhereList` | Их фильтры (`name`, `name_search`, `author`) не проходят через `rightFileName()` — дефекта там нет (проверено чтением кода) |
| Формат ответов API, данные каталога | FR-011 |

---

## Проверка после реализации (критерии → команды)

| Критерий | Команда | Ожидаемый результат |
|---|---|---|
| Регресс-тест красный **до** правки | `./gradlew :karaoke-app:test --tests '*SongNameFilterTest*'` | FAIL (значение санитизировано) |
| Регресс-тест зелёный **после** правки | та же | PASS |
| Параметризация не сломана | `./gradlew :karaoke-app:test --tests '*SqlInjectionRegressionTest*'` | PASS |
| Компиляция | `./gradlew :karaoke-app:compileKotlin --parallel` | BUILD SUCCESSFUL |
| Линтер | `./gradlew :karaoke-web:ktlintCheck` (или `:karaoke-app:ktlintCheck`) | без новых нарушений |
| SSoT-гейт | `python3 tools/check-ssot-impact.py` (с `SSOT_BASE=master`) | 0 нарушений |
| Структура знаний | `bash tools/check-knowledge-structure.sh` | 0 нарушений |
| Per-feature документ | `bash tools/check-feature-doc.sh knowledge/product/features/catalog-name-filters.md` | 0 нарушений |
| Приёмка на проде (после выкатки владельцем) | `python3 .scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/check-ampersand.py` | `zakroma?author=Чиж%20%26%20Co` → не `[]`; `zakroma/stream` → `expectedCount=10`; `songs?album=Sex%20%26%20Violence` → 12; `songs?songName=Бонни%20%26%20Клайд` → «Бонни & Клайд», без «Бонни и Клайд» |

Полный сценарий — [quickstart.md](quickstart.md).

---

## Решения лида по открытым вопросам (2026-11-30)

| # | Вопрос | Решение | Где применено |
|---|---|---|---|
| Q1 | `file_name` / `root_folder` в `getWhereList` | **Подтверждено буквальное прочтение**: санацию снять и с них. Основание — проверяемое: `root_folder` в базе всегда сырой (540 строк с `&`), поэтому санация значения фильтра означала бы, что проверка коллизии в папке с `&` не срабатывает никогда; FR-006/FR-007 чинят именно это | D1, R2 |
| Q2 | per-feature документ | **Нужны оба**: доменный (`catalog/domain.md` + `components/song-entity.md`) **и** per-feature (`knowledge/product/features/catalog-name-filters.md`, 6 секций FR-009). `components/dictionaries.md` обязателен (гейт SSoT). Linking Protocol соблюдён: новых L3-файлов и доменов нет; индекс `knowledge/product/README.md` пополняется — **правка существующего файла в шаге implement (T031)**, на шаге plan не создаётся и не меняется | D6, R6 |
| Q3 | суффикс `(N)` | Искомый набор — ровно три написания: **{санитизированное, санитизированное + `" (N)"`, сырое}**. «Сырое + `" (N)"`» в базе не встречается и не проверяется | D2, R3, контракт |

**Открытых вопросов не осталось.**

---

## Complexity Tracking

> Заполняется только при нарушениях Constitution Check, которые нужно обосновать.

**Нарушений нет** — раздел пуст. План не вводит ни новых проектов, ни новых
абстракций поверх существующих (`SqlWhere`, `loadListFromDb`, `AppLog`),
ни новых зависимостей, ни миграций БД. Правило FR-012 фиксируется в
существующем слое `knowledge/domains/catalog/` (+ per-feature документ), без
нового ADR — согласно решению владельца.

---

## Следующий шаг

`/speckit-tasks` — генерация `tasks.md` по этому плану. **Не выполняется без
указания лида.**
