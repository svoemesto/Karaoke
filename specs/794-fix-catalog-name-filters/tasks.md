# Tasks: Фильтры каталога не должны менять имена при поиске

**Input**: Design documents from `specs/794-fix-catalog-name-filters/`

**Prerequisites**: [plan.md](plan.md), [spec.md](spec.md), [research.md](research.md),
[data-model.md](data-model.md), [contracts/](contracts/), [quickstart.md](quickstart.md)

**Tests**: **включены явно** — FR-013 и решение владельца № 6 требуют
регрессионный тест `SongNameFilterTest.kt`. Тест пишется **до** реализации и
должен быть **красным** на текущем коде (`knowledge/system/agent-mechanics.md`
п. 7); факт прогона (вывод команды) фиксируется в отчёте о шаге.

**Organization**: задачи сгруппированы по пользовательским историям, чтобы
каждую можно было реализовать, проверить и отдать независимо.

## Format: `[ID] [P?] [Story] Description`

- **[P]**: можно выполнять параллельно (другой файл, нет зависимостей)
- **[Story]**: к какой пользовательской истории относится задача (US1…US4)
- В описании указан **точный путь файла** и **проверяемый критерий** с
  привязкой к FR/SC

**Порядок историй — по приоритету** (P1 → P2 → P2 → P3), а не по номеру в
спеке: US1 (P1) → US2 (P2) → US4 (P2) → US3 (P3). Истории независимы; порядок не
блокирует. Обоснование — в [plan.md](plan.md) § «Покрытие требований».

**Правило расстановки `[P]`**: только если задача трогает **другой** файл и не
зависит от незавершённых задач. Задачи одного файла идут строго последовательно.

---

## Phase 1: Setup (Shared Infrastructure)

**Purpose**: зафиксировать окружение и исходные числа, чтобы «до/после» было
сравнимо.

- [x] T001 Проверить окружение и ветку в `karaoke-app`: `git rev-parse --abbrev-ref HEAD` = `794-fix-catalog-name-filters`, JDK 17, `export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")/.gradle}"` — критерий: ветка совпадает, `./gradlew --version` отрабатывает (quickstart § 0)
- [x] T002 [P] Снять baseline чисел каталога read-only-запросом к локальной БД (`docker exec karaoke-db psql -U postgres -d karaoke -t -A -c "…"`, набор — quickstart § 5.1) — критерий: значения 528 / 12 / 18 / 12 / 4 / 1 / 26 547 совпадают с quickstart § 5.1; числа записываются в отчёт о шаге (SC-002, SC-003, SC-004, SC-006)
- [x] T003 [P] Снять baseline числа вызовов санитайзера: `grep -rn "rightFileName()" --include=*.kt karaoke-app/src/main karaoke-web/src/main | wc -l` — критерий: 153 (Song.kt 68, KaraokeProcess.kt 66, StemJobProcessing.kt 7, PublicPlayerController.kt 3, ApiController.kt 3, прочие 6); это запретная планка для FR-003

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: регрессионный тест как общий инструмент приёмки для US1–US3 —
блокирующее предусловие для реализации.

> **Почему тест здесь, а не в фазах историй.** Решение владельца № 6 требует
> **один** файл `SongNameFilterTest.kt` с проверкой всех 6 имён. Файл создаётся
> целиком и сразу падает по всем шести случаям; в каждой фазе истории
> зеленеет только её собственный случай — остальные остаются красными до
> своей фазы. Так выполняется правило «тест сначала красный» для всех шести
> имён, а не только для первого.

- [x] T004 Создать `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/model/SongNameFilterTest.kt`: отдельный тест-кейс (или параметризованный) на каждое из 6 имён — `song_name`, `song_author`, `author`, `author_in`, `song_album`, `album` — плюс кейс «значение уходит параметром `?`»; стиль — `SqlInjectionRegressionTest.kt:50-70` (`Song.getWhereList(...)` → `where.joinToString(" AND ")` → `assertFalse(sql.contains(payload))` + проверка `where.params`) — критерий: файл компилируется, 7 отдельных кейсов (FR-013)
- [x] T005 Прогнать `./gradlew :karaoke-app:test --tests '*SongNameFilterTest*' --console=plain` и зафиксировать **красный** результат — критерий: FAIL по всем 6 именам; в выводе видно, что в `where.params` приходит «чиж _ co» вместо «чиж & co»; вывод команды копируется в отчёт о шаге (FR-013, `knowledge/system/agent-mechanics.md` п. 7)
- [x] T006 [P] Снять зелёный baseline регрессионных наборов: `./gradlew :karaoke-app:test --tests '*SqlInjectionRegressionTest*' --tests '*SqlInjectionBeforeAfterTest*' --tests '*SanitizePathTest*' --console=plain` — критерий: PASS (до правки эти наборы зелёные — иначе падение потом нельзя отличить от исходного состояния) (FR-003, FR-010, FR-014)

**Checkpoint**: тест красный по всем 6 именам, регрессионные наборы зелёные —
можно переходить к историям.

---

## Phase 3: User Story 1 — Посетитель открывает альбомы группы с «&» в названии (Priority: P1) 🎯 MVP

**Goal**: фильтр по исполнителю (`author`) и по набору имён (`author_in`)
сравнивает значение с каталогом как есть — `/zakroma?author=Чиж & Co` и
`/zakroma/stream` находят песни группы.

**Independent Test**: `GET /api/public/zakroma?author=Чиж%20%26%20Co` возвращает
непустой список (сейчас — `[]`); `GET /api/public/zakroma/stream?author=Чиж%20%26%20Co&albumId=1904`
даёт `actualCount == expectedCount` (сейчас 0 из 10). Проверяется публичным API
без прав доступа.

- [x] T007 [US1] Снять санацию с ветки `author` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt:9051` (`args["author"]?.rightFileName()?.lowercase()` → `args["author"]?.lowercase()`) — критерий: `Song.getWhereList(args = mapOf("author" to "Чиж & Co"))` даёт в `where.params` «чиж & co» (FR-001, FR-002, SC-001)
- [x] T008 [US1] Снять санацию с ветки `author_in` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt:9052-9065` (внутри — `names.map { it.rightFileName().lowercase() }`) — критерий: для `author_in` со значением «Чиж & Co» в `where.params` приходит сырое «чиж & co»; имя с `&` не превращается в `_` (FR-002, SC-001)
- [x] T009 [US1] Прогнать `./gradlew :karaoke-app:test --tests '*SongNameFilterTest*' --console=plain` — критерий: кейсы `author` и `author_in` **зелёные**, кейсы `song_name`/`song_author`/`song_album`/`album` — **ещё красные** (FR-013)
- [x] T010 [US1] Приёмка сценария публичным API: `python3 .scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/check-ampersand.py` (локальный стенд — `… check-ampersand.py http://localhost:7907`; прод — только после выкатки владельцем) — критерий: `zakroma_chizh` → песен > 0, `stream_chizh` → `actualCount == expectedCount`; если стенд недоступен без вмешательства в контейнеры — зафиксировать приёмку как отложенную до выкатки, не трогая контейнеры (SC-001)

**Checkpoint**: US1 работает независимо — публичный поиск по группе с «&»
находит песни.

---

## Phase 4: User Story 2 — Редактор находит песни группы с «&» в фильтре админки (Priority: P2)

**Goal**: фильтры админки по исполнителю (`song_author`) и по альбому
(`song_album`, `album`) сравнивают значение как есть; «Sex & Violence» даёт
ровно 12 песен.

**Independent Test**: фильтр песен по автору «Чиж & Co» непуст; фильтр по
альбому «Sex & Violence» — ровно 12 песен, без посторонних.

- [x] T011 [US2] Снять санацию с ветки `song_author` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt:9050` — критерий: в `where.params` для «Чиж & Co» приходит сырое значение; LIKE-шаблон `%чиж & co%` не содержит `_` (FR-001, FR-002, SC-001)
- [x] T012 [US2] Снять санацию с веток `song_album` (`Song.kt:9066`) и `album` (`Song.kt:9067`) — критерий: для «Sex & Violence» в `where.params` приходит «sex & violence», а не «sex _ violence» (FR-001, FR-002, FR-005, SC-002)
- [x] T013 [US2] Прогнать `./gradlew :karaoke-app:test --tests '*SongNameFilterTest*' --console=plain` — критерий: кейсы `song_author`, `song_album`, `album` **зелёные**; кейс `song_name` — **ещё красный** (FR-013)
- [x] T014 [US2] Приёмка: фильтр админки по автору «Чиж & Co» непуст; по альбому «Sex & Violence» — ровно 12 песен (проверка — quickstart § 7; локальный контроль числа — quickstart § 5.1: `song_album = 'Sex & Violence'` → 12) — критерий: 12 песен, посторонних нет (SC-002)

**Checkpoint**: US1 и US2 работают независимо — публичный поиск и фильтры
админки по имени с «&».

---

## Phase 5: User Story 4 — Импорт и переименование не создают дубли (Priority: P2)

**Goal**: проверка коллизии находит уже заведённый файл по **всем** написаниям
имени; импорт пропускает дубль с записью в журнал; переименование отклоняется
с названием существующего имени.

**Independent Test**: повторный импорт папки с «&» не увеличивает число
записей, а в журнале импорта появляется запись о пропуске; переименование в
занятое имя отклоняется с сообщением.

> **Порядок внутри фазы**: T015 обязателен **до** T016–T023 — пока санация
> `file_name`/`root_folder` не снята, помощник искал бы по искажённому значению
> и не нашёл бы легаси-строки.

- [x] T015 [US4] Снять санацию с веток `file_name` (`Song.kt:9047`) и `root_folder` (`Song.kt:9048`) в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt` — критерий: `Song.getWhereList(args = mapOf("file_name" to "Чиж & Co", "root_folder" to "/m/Чиж & Co"))` даёт в `where.params` сырые «чиж & co» и «/m/чиж & co» без `_`; **предшествует T016–T023** (FR-006, FR-007)
- [x] T016 [US4] Добавить в `companion object` файла `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt` помощник `findExistingByFileNameSpellings(fileNameSpellings: List<String>, rootFolder: String, database, storageService, storageApiClient): List<Song>` — контракт — [contracts/file-collision-detection.md](contracts/file-collision-detection.md): сравнение `root_folder` **сырым**, значения — параметрами `?`, пустые/дубликаты схлопываются, результат дедуплицируется по `id` — критерий: компилируется; помощник читает через существующий `loadListFromDb`/`SqlWhere`, новых persistence-механизмов нет; **KDoc обязателен** (назначение, контракт трёх написаний) + `@see` на `knowledge/domains/catalog/components/song-entity.md` и на `knowledge/domains/catalog/domain.md` — образец в проекте: `Song.getWhereList` с `@see SqlWhere` (`Song.kt:9011`) (Constitution VI FR-006; FR-006, FR-007)
- [x] T017 [US4] Создать `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/model/SongFileCollisionTest.kt`: на подставной БД (`MockJdbc` из `SqlInjectionTestSupport.kt`, `FakeKaraokeConnection` из `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/FakeKaraokeConnection.kt`) проверить, что на каждое уникальное написание уходит `SELECT` с `LOWER(root_folder) = ?` и `LOWER(file_name) = ?`, и что **привязанные параметры — сырые строки** (без подстановки `_`) — критерий: тест компилируется и проверяет форму SQL + параметры (FR-006, FR-007)
- [x] T018 [US4] Прогнать `./gradlew :karaoke-app:test --tests '*SongFileCollisionTest*' --console=plain` — критерий: PASS (FR-013 — тест проверяет контракт коллизии)
- [x] T019 [US4] Перевести проверку коллизии импорта на помощника: в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt:9825-9836` заменить `loadListFromDb(args = mapOf("file_name" to fileName, "root_folder" to rootFolder), …)` на вызов помощника с набором из трёх написаний — санитизированное (с суффиксом `(N)`, если он применён), санитизированное базовое, сырое — критерий: в коде импорта остаётся один вызов проверки, набор — ровно три написания, «сырое + `(N)`» **не** проверяется (FR-006)
- [x] T020 [US4] Добавить ветку «файл уже заведён» в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt` (сразу после закрытия блока `if (loadListFromDb(...).isEmpty())`, ~строка 9993): пропустить файл и записать `AppLog.warn(category = CATEGORY, code = "SONG-IMPORT-002", event = "song.import.duplicate_skipped", fields = …)` с именем файла, папкой, `existingSongId` и `existingFileName`; вторую запись не создавать — критерий: ветка не пустая, `FolderImportResult.skippedFilesCount` учитывает пропуск, формат ответа прежний (FR-008, FR-011, SC-005)
- [x] T021 [US4] **(после T016)** Перевести проверку коллизии переименования на помощника в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/SongUpdateMapper.kt:239-262` — набор из двух написаний (санитизированное и сырое), суффикс там не участвует; исключение по `it.id != song.id` сохранить — критерий: коллизия определяется по обоим написаниям, переименование в собственное имя не блокируется (FR-007)
- [x] T022 [US4] В `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/SongUpdateMapper.kt:260` называть в сообщении об отказе **фактически сохранённое** имя существующей песни (`existing.fileName`), а не только запрошенное (после T021) — критерий: текст «Песня с именем файла «…» уже существует в этой папке.» содержит имя из найденной записи (FR-009)
- [x] T023 [US4] Проверка фазы — четыре проверки (п. 4 — ручная проверка на копии БД — **отложен**, логика покрыта unit-тестами): (1) `./gradlew :karaoke-app:test --tests '*SongFileCollisionTest*' --tests '*SongNameFilterTest*' --console=plain`; (2) **обе** проверки коллизии переведены на помощник — `grep -n "file_name" karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/SongUpdateMapper.kt` не находит прямого `loadListFromDb(args = mapOf("file_name" …))` ни в импорте (T019), ни в переименовании (T021) — оба места зовут `findExistingByFileNameSpellings`; (3) сверка числа вызовов санитайзера `grep -rn "rightFileName()" --include=*.kt karaoke-app/src/main karaoke-web/src/main | wc -l` = 146 (baseline T003 = 153 минус 7 снятых вызовов: `author`, `author_in`, `song_author`, `song_album`, `album`, `file_name`, `root_folder`; `song_name` снимает US3 позже); (4) ручная проверка на **копии** БД (не на рабочей и не на проде): повторный импорт папки с «&» не увеличивает число записей, в журнале импорта есть запись о пропуске с id существующей песни — критерий: тесты PASS; **обе** проверки коллизии идут через помощник (в grep нет `loadListFromDb(args = mapOf("file_name"`); счётчик = 146; число записей не изменилось; запись в журнале есть (FR-003, FR-006…FR-009, SC-005)

**Checkpoint**: US1, US2 и US4 работают независимо.

---

## Phase 6: User Story 3 — Поиск по названию песни не подменяет символ (Priority: P3)

**Goal**: поиск по названию песни сравнивает значение как есть — «&» больше не
становится «любым символом», и «Бонни & Клайд» не находит «Бонни и Клайд».

**Independent Test**: `GET /api/public/songs?songName=Бонни%20%26%20Клайд`
возвращает песню с «&» в названии и **не** возвращает «Бонни и Клайд».

- [x] T024 [US3] Снять санацию с ветки `song_name` в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt:9049` — критерий: для «Бонни & Клайд» в `where.params` приходит «%бони & клейд%» (без `_`), LIKE-шаблон не содержит `_`-wildcard вместо `&` (FR-001, FR-004)
- [x] T025 [US3] Прогнать `./gradlew :karaoke-app:test --tests '*SongNameFilterTest*' --console=plain` — критерий: **все 6** кейсов зелёные (FR-013)
- [x] T026 [US3] Приёмка: `songs?songName=Бонни%20%26%20Клайд` → найдена «Бонни & Клайд», «Бонни и Клайд» **не** найдена; `songs?songName=Sex%20%26%20Violence` → найдена «Sex & Violence» — критерий: 0 ложных совпадений (SC-003)

**Checkpoint**: все четыре истории работают независимо.

---

## Phase 7: Polish & Cross-Cutting Concerns

**Purpose**: правило предметной области в `knowledge/`, полная проверка и
приёмка.

- [x] T027 [P] Обновить `knowledge/domains/catalog/domain.md`: инвариант домена № 6 «Значение фильтра каталога не преобразуется» + термины «Имя каталога» / «Имя файла» / «Путь» в Ubiquitous Language — критерий: инвариант читается без обращения к коду, содержит ссылку на `components/song-entity.md` (FR-012, SC-007)
- [x] T028 [P] Обновить `knowledge/domains/catalog/components/song-entity.md`: контракт фильтров каталога (какие ветки `getWhereList` сырые, какие нет) + контракт проверки коллизии (три написания) — критерий: раздел описывает поведение, а не только код; ссылки на `knowledge/domains/persistence/domain.md` (SqlWhere) и `knowledge/product/features/catalog-name-filters.md` (FR-012)
- [x] T029 [P] Обновить `knowledge/domains/catalog/components/dictionaries.md`: ссылка на новый инвариант домена — критерий: файл изменён — **это требование CI-гейта SSoT** (`.ssot-map.yml`: `Song.kt` → `requires: knowledge/domains/catalog/components/dictionaries.md`; `tools/check-ssot-impact.py` срабатывает только на изменении самого файла) (FR-012)
- [x] T030 Создать `knowledge/product/features/catalog-name-filters.md` по шаблону `knowledge/templates/product-feature.md`: 6 обязательных секций («Что делает», «Зачем», «Как работает», «Инварианты», «Известные ловушки», «Ссылки»), slug == имя файла, `status: active` — критерий: `bash tools/check-feature-doc.sh knowledge/product/features/catalog-name-filters.md` → 0 нарушений (FR-012, Constitution VI)
- [x] T031 Обновить индекс продуктовой ветки `knowledge/product/README.md` (**существующий** файл — правка, не создание) — добавить строку нового документа (после T030) — критерий: документ перечислен в индексе; Linking Protocol профиля B (новых L3-компонентных файлов и доменов не создано — `knowledge/domains/README.md` не затрагивается) (FR-012)
- [x] T032 Полная проверка по [quickstart.md](quickstart.md) § 3–§ 4: `./gradlew :karaoke-app:compileKotlin --parallel`, `./gradlew :karaoke-app:ktlintCheck --parallel`, `./gradlew :karaoke-app:test --console=plain`, `python3 tools/check-ssot-impact.py` (локально — `SSOT_BASE=master`), `bash tools/check-knowledge-structure.sh`, `python3 tools/lint-knowledge.py`, `bash tools/check-feature-doc.sh knowledge/product/features/catalog-name-filters.md`, `bash tools/check-no-jpa-imports.sh`, `git status --porcelain` — критерий: всё зелёное, новых нарушений нет; `grep -rn "rightFileName()" --include=*.kt karaoke-app/src/main karaoke-web/src/main | wc -l` = 145 (baseline 153 минус все 8 снятых вызовов в `getWhereList`); в `git status --porcelain` — **только файлы этой фичи** (правки кода, тесты, `knowledge/`, `specs/794-fix-catalog-name-filters/`), ничего постороннего: без бэкапов, пробников и отчётов в корне (FR-003, FR-010, FR-011, FR-014; Constitution II / R-07; `knowledge/system/agent-mechanics.md` п. 2)
- [ ] T033 Приёмка на проде после выкатки владельцем: `python3 .scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/check-ampersand.py` и сравнение со снимком «до» `.scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/before-prod.json` — критерий: `zakroma`/`stream`/`songs` по «Чиж & Co» непусты, `songs?album=Sex%20%26%20Violence` = 12, `songs?songName=Бонни%20%26%20Клайд` → «Бонни & Клайд» без «Бонни и Клайд», контроль `?author=Саундтреки` без изменений (SC-001, SC-002, SC-003, SC-004, SC-006)
- [x] T034 Написать отчёт о шаге `specs/794-fix-catalog-name-filters/report.md`: факт **красного** прогона теста (вывод команды), список изменённых файлов, команды и их выводы, результаты приёмки — критерий: отчёт содержит доказательства по каждому FR/SC; отчёт — обязательный артефакт Plane-шага `add-comment` (FR-013, `knowledge/system/agent-mechanics.md` п. 7)

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: без зависимостей — можно начинать сразу
- **Foundational (Phase 2)**: зависит от Setup — **блокирует все истории**
- **User Stories (Phase 3–6)**: все зависят от Foundational
  - между собой не блокируют; выполняются по приоритету P1 → P2 → P2 → P3
  - US1–US3 трогают **разные строки** одного файла `Song.kt` → на практике
    последовательно, `[P]` не ставится
  - US4 трогает `Song.kt` (строки `file_name`/`root_folder`, помощник, импорт) и
    `SongUpdateMapper.kt` → `[P]` только между этими двумя файлами
- **Polish (Phase 7)**: зависит от всех нужных историй; T027–T029 параллельны
  (разные файлы), T031 зависит от T030 (в индекс попадает существующий документ)

### User Story Dependencies

- **User Story 1 (P1)**: после Foundational — без зависимостей от других историй
- **User Story 2 (P2)**: после Foundational — без зависимостей от других историй
- **User Story 4 (P2)**: после Foundational — без зависимостей от других историй
- **User Story 3 (P3)**: после Foundational — без зависимостей от других историй

### Within Each User Story

- Тест написан и **красный** до реализации (T004/T005 → все фазы)
- Модель/помощник (`Song`) → вызывающий (`SongUpdateMapper`) → проверка
- Ядро реализации → интеграционная проверка → приёмка
- История завершена — переход к следующей по приоритету

### Parallel Opportunities

- T002, T003 (Phase 1) — параллельно, только чтение
- T004, T006 (Phase 2) — параллельно (новый тестовый файл и прогон готовых наборов)
- T021 (US4) — параллельно с T019/T020 (другой файл — `SongUpdateMapper.kt`);
  T022 — после T021
- T027, T028, T029 (Polish) — параллельно (три разных файла `knowledge/`)

---

## Parallel Example: User Story 4

```bash
# После T015–T020 (Song.kt) — параллельно правится второй файл:
Task: "T021 [P] [US4] Перевести проверку коллизии переименования на помощника в karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/SongUpdateMapper.kt:239-262"
# затем следом по нему же:
Task: "T022 [US4] В karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/SongUpdateMapper.kt:260 называть в сообщении об отказе фактически сохранённое имя существующей песни"
```

---

## Implementation Strategy

### MVP First (User Story 1 Only)

1. Phase 1: Setup (T001–T003)
2. Phase 2: Foundational (T004–T006) — **красный** тест
3. Phase 3: User Story 1 (T007–T010)
4. **СТОП и ПРОВЕРКА**: US1 независимо — публичный поиск по группе с «&»
5. Деплой/демо — по слову владельца

### Incremental Delivery

1. Setup + Foundational → инструмент приёмки готов, тест красный
2. US1 → проверка независимо (MVP)
3. US2 → фильтры админки
4. US4 → целостность каталога (импорт/переименование)
5. US3 → точность поиска по названию
6. Polish → правило в `knowledge/`, полная проверка, приёмка на проде

### Parallel Team Strategy

При нескольких исполнителях:

1. Setup + Foundational — вместе
2. После Foundational:
   - исполнитель A: US1 → US2 → US3 (файл `Song.kt`, последовательно)
   - исполнитель B: US4 (`Song.kt` + `SongUpdateMapper.kt`) — **после** T015 в A,
     либо в отдельном worktree (Constitution IX.3)
3. Проверка и приёмка — вместе

---

## Трассировка FR → задачи

Все 14 требований спеки покрыты. «Косвенно» означает, что требование
выполняется следствием другой правки — привязка указана явно.

| FR | Требование | Задачи | Покрытие |
|---|---|---|---|
| FR-001 | Сравнивать значение с каталогом как есть | T007, T008, T011, T012, T024 (+T015 — те же ветки `getWhereList`) | прямое |
| FR-002 | Правило действует для всех фильтров по имени | T007, T008, T011, T012, T024 | прямое |
| FR-003 | Преобразование продолжает работать для путей и имён файлов | T003 (baseline 153), T006 (`SanitizePathTest`), T032 (grep = 153 после правки) | прямое (ограничение) |
| FR-004 | «&» не подменяется на «любой символ» | T024 (снятие санации в `song_name`), T025 (кейс зелёный), T026 (0 ложных совпадений) | прямое |
| FR-005 | «Sex & Violence» → ровно 12 песен | T012 (`song_album`/`album`), T014, T033 | прямое (T014/T033 — приёмка) |
| FR-006 | Проверка коллизии при импорте: оба написания + исходное значение папки | T015 (сырое `root_folder`), T016 (помощник), T017 (тест), T019 (импорт на помощике), T023 | прямое |
| FR-007 | Проверка коллизии при переименовании: оба написания | T016, T017, T021 | прямое |
| FR-008 | Дубль при импорте → пропуск + журнал, без второй записи | T020, T023 | прямое |
| FR-009 | Коллизия при переименовании → отказ с названием существующего имени | T022, T023 | прямое |
| FR-010 | Остальные текстовые поля ведут себя прежде | T006 (зелёный baseline), T032 (полный прогон) | прямое (ограничение) |
| FR-011 | Формат ответов API и данные не меняются | T002 (числа те же), T020 (`skippedFilesCount` уже существует), T032, T033 | прямое (ограничение) |
| FR-012 | Правило зафиксировано в `knowledge/`, без ADR | T027, T028, T029, T030, T031 | прямое |
| FR-013 | Регресс-тест: красный → зелёный; значение — параметром `?` | T004, T005, T009, T013, T018, T025, T034 | прямое |
| FR-014 | Пустой результат ≠ ошибка чтения | T006, T032 | косвенное — поведение `loadListFromDb` не меняется |

## Трассировка SC → шаги

| SC | Критерий | Задачи/шаги |
|---|---|---|
| SC-001 | «Чиж & Co» → 84, «Глеб Самойлоff & The MatriXX» → 109 | T002 (baseline чисел), T007, T008, T010 (публичный API), T033 (прод) |
| SC-002 | «Sex & Violence» → ровно 12 | T002, T012, T014, T033 |
| SC-003 | 0 ложных совпадений «Бонни & Клайд» → «Бонни и Клайд» | T002, T024, T025, T026, T033 |
| SC-004 | 558 песен с `&` доступны для поиска | T002, T010, T033 |
| SC-005 | Повторный импорт не увеличивает число записей; в журнале — пропуск | T020, T023 |
| SC-006 | Ни одна из 26 547 песен не перестаёт находиться | T002 (baseline), T032 (полный прогон), T033 (контрольный фильтр «Саундтреки») |
| SC-007 | Правило зафиксировано в `knowledge/` и читается без кода | T027, T028, T029, T030, T031, T032 (проверки `check-feature-doc.sh`, `lint-knowledge.py`) |

---

## Notes

- [P] = другой файл, нет зависимостей; задачи одного файла — строго по порядку
- [Story] — привязка к пользовательской истории для трассируемости
- Проверяемый критерий указан в каждой задаче; красный тест обязателен до правки
- Коммит — только по отдельному указанию лида (в этой фазе коммиты запрещены)
- Перед каждым коммитом — чеклист `kara-pre-commit`; после правок кода —
  `kara-post-edit`
- Контейнеры не трогать без согласия владельца; прод-БД недоступна с машины
- Изменения в `knowledge/` — через Linking Protocol (L3 → L2 → L1); новых
  компонентов и доменов в этой фиче не создаётся
