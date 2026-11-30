# Quickstart: Проверка фичи «фильтры каталога не меняют имена»

**Feature**: `794-fix-catalog-name-filters` | **Дата**: 2026-11-30
**Спека**: [spec.md](spec.md) | **План**: [plan.md](plan.md) | **Контракты**: [contracts/](contracts/)

Руководство по **проверке** фичи. Реализация — в [plan.md](plan.md) (разделы
D1–D6); здесь только команды и ожидаемые результаты.

---

## 0. Предусловия

```bash
cd /home/nsa/Karaoke
git rev-parse --abbrev-ref HEAD      # ожидается: 794-fix-catalog-name-filters
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")/.gradle}"
java -version                          # JDK 17
```

| Что | Как | Ограничение |
|---|---|---|
| Локальная БД (только чтение) | `docker exec karaoke-db psql -U postgres -d karaoke -c "…"` | Только `SELECT`. Прод-БД с машины недоступна (туннель `10.77.0.2:5433` закрыт allow-list'ом) |
| Прод | `https://sm-karaoke.ru` | Только чтение (GET). Проверка — **после** выкатки владельцем |
| Локальный стенд | `http://localhost:7907` | Требует пересборки/перезапуска контейнеров — **только по согласию владельца** (AGENTS.md, Hard Gate: Build/Deploy/Containers) |
| Приёмочный скрипт | `.scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/check-ampersand.py` | Только GET-запросы, изменений данных нет |

---

## 1. Тест должен быть КРАСНЫМ до правки

`knowledge/system/agent-mechanics.md` п. 7: новый тест обязан сначала упасть на
текущем коде.

```bash
./gradlew :karaoke-app:test --tests '*SongNameFilterTest*' --console=plain
```

**Ожидается (до правки): FAIL.** Причина — значение фильтра санитизируется:
в `where.params` попадает «чиж _ co» вместо «чиж & co».

**Зафиксировать вывод прогона в отчёте о шаге реализации** — это факт, а не
пересказ.

---

## 2. Правка

Выполняется по [plan.md](plan.md): D1 (`getWhereList`), D2 (помощник проверки
коллизии), D3 (журнал импорта), D4 (текст отказа при переименовании), D5
(тест), D6 (`knowledge/`).

---

## 3. Тест должен стать ЗЕЛЁНЫМ, регрессии — нет

```bash
./gradlew :karaoke-app:test --tests '*SongNameFilterTest*' --console=plain
# ожидается: PASS

./gradlew :karaoke-app:test --tests '*SqlInjectionRegressionTest*' --console=plain
# ожидается: PASS — параметризация WHERE не сломана

./gradlew :karaoke-app:test --tests '*SqlInjectionBeforeAfterTest*' --console=plain
# ожидается: PASS

./gradlew :karaoke-app:test --tests '*SanitizePathTest*' --console=plain
# ожидается: PASS — санитайзер путей не тронут
```

---

## 4. Сборка, линтер, гейты знаний

```bash
./gradlew :karaoke-app:compileKotlin --parallel
# ожидается: BUILD SUCCESSFUL

./gradlew :karaoke-app:ktlintCheck --parallel
# ожидается: без НОВЫХ нарушений (baseline допускает исторические)

python3 tools/check-ssot-impact.py          # SSOT_BASE=master для локальной ветки
# ожидается: 0 violation(s) — Song.kt требует правки knowledge/domains/catalog/components/dictionaries.md

bash tools/check-knowledge-structure.sh
# ожидается: 0 нарушений

bash tools/check-feature-doc.sh knowledge/product/features/catalog-name-filters.md
# ожидается: 0 нарушений (6 обязательных секций, slug в kebab-case, status ∈ {active,…})
```

Фронт не меняется — `npm run lint` для `karaoke-public`/`webvue3` не требуется
(правило R-375: `npm run` только из каталога фронта).

---

## 5. Проверка на локальных данных (только чтение)

### 5.1. До/после: ожидаемые числа

```bash
docker exec karaoke-db psql -U postgres -d karaoke -t -A -c "
SELECT 'author_amp', count(*) FROM tbl_songs WHERE song_author LIKE '%&%'
UNION ALL SELECT 'album_amp', count(*) FROM tbl_songs WHERE song_album LIKE '%&%'
UNION ALL SELECT 'name_amp', count(*) FROM tbl_songs WHERE song_name LIKE '%&%'
UNION ALL SELECT 'sex_violence', count(*) FROM tbl_songs WHERE song_album = 'Sex & Violence'
UNION ALL SELECT 'bonnie_amp', count(*) FROM tbl_songs WHERE song_name = 'Бонни & Клайд'
UNION ALL SELECT 'bonnie_and', count(*) FROM tbl_songs WHERE song_name = 'Бонни и Клайд'
UNION ALL SELECT 'total', count(*) FROM tbl_songs;
"
```

| Показатель | Ожидается | SC |
|---|---|---|
| `author_amp` | 528 | SC-004 |
| `album_amp` | 12 | SC-004 |
| `name_amp` | 18 | SC-004 |
| `sex_violence` | 12 | SC-002 |
| `bonnie_amp` | 4 | SC-003 |
| `bonnie_and` | 1 | SC-003 |
| `total` | 26 547 | SC-006 |

**Эти числа НЕ меняются** — правка не трогает данные (FR-011). Они нужны как
база для сравнения «до/после»: после правки те же песни должны **находиться**
фильтрами.

### 5.2. Контрольный фильтр без `&` (регрессия выборки)

Фильтр по автору «Саундтреки» на проде даёт 269 песен — контроль, что снятие
санации не расширило выборку. Локальный аналог:

```bash
docker exec karaoke-db psql -U postgres -d karaoke -t -A -c \
 "SELECT count(*) FROM tbl_songs WHERE LOWER(song_author) = LOWER('Саундтреки');"
```

### 5.3. Счётчик тайла автора (SC-001)

```bash
docker exec karaoke-db psql -U postgres -d karaoke -c \
 "SELECT author, total_songs_count, ready_songs_count FROM tbl_authors WHERE author LIKE '%&%';"
```

Ожидается: `Чиж & Co` → 384 / **84**, `Глеб Самойлоff & The MatriXX` → 144 / **109**.

### 5.4. След прежней санации в именах — должен остаться пустым

```bash
docker exec karaoke-db psql -U postgres -d karaoke -t -A -c \
 "SELECT count(*) FROM tbl_songs WHERE song_author LIKE '%\\_%' ESCAPE '\\' OR song_album LIKE '%\\_%' ESCAPE '\\' OR song_name LIKE '%\\_%' ESCAPE '\\';"
```

Ожидается: **0** — миграция данных не нужна и не выполнялась (FR-011).

---

## 6. Проверка коллизии (FR-006…FR-009) — на копии, не на боевой базе

Нужна **копия** локальной БД или тестовая папка; проверка создаёт/отменяет
записи. Прод и рабочая локальная база для этого НЕ используются.

| Сценарий | Ожидание |
|---|---|
| Импорт папки `…/Чиж & Co/…` повторно | число записей не растёт; в журнале импорта есть запись о пропуске с id существующей песни |
| Переименование файла песни в имя, уже занятое в том же написании | отказ: «Песня с именем файла «…» уже существует в этой папке.» |
| Переименование файла песни в имя, занятое в **другом** написании | тот же отказ, в сообщении — фактически сохранённое имя |

---

## 7. Приёмка на проде (после выкатки владельцем)

```bash
python3 .scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/check-ampersand.py
```

Сравнить снимок «до»:
`.scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/before-prod.json`.

| Случай | «До» (зафиксировано) | «После» (ожидается) | SC |
|---|---|---|---|
| `zakroma?author=Чиж & Co` | `[]` | песен > 0 | SC-001 |
| `zakroma?author=Глеб Самойлоff & The MatriXX` | пусто | песен > 0 | SC-001 |
| `zakroma/stream?author=Чиж & Co&albumId=1904` | `expectedCount=10`, `actualCount=0` | `actualCount == expectedCount` | SC-001 |
| `songs?author=Чиж & Co` | `totalCount=0` | `totalCount > 0` | SC-004 |
| `songs/count?author=Чиж & Co` | 0 | > 0 | SC-004 |
| `songs?album=Sex & Violence` | 12 (совпало случайно) | ровно 12 | SC-002 |
| `songs?songName=Бонни & Клайд` | «Бонни и Клайд» | «Бонни & Клайд», **не** «Бонни и Клайд» | SC-003 |
| `songs?songName=Sex & Violence` | — | «Sex & Violence» | SC-003 |
| контроль `?author=Саундтреки` | 269 | 269 (без изменений) | SC-006 |

Локальный стенд — та же команда с адресом стенда:

```bash
python3 .scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/check-ampersand.py http://localhost:7907
```

---

## 8. Чеклист приёмки (критерий → команда → результат)

| Критерий (FR/SC) | Как проверяется | Статус |
|---|---|---|
| FR-001, FR-002 — имя каталога сравнивается как есть | `SongNameFilterTest` (6 имён) | ☐ |
| FR-003 — санация путей сохранена | `SanitizePathTest` + `grep -c 'rightFileName()' karaoke-app/src/main/kotlin/...` (153 вызова) | ☐ |
| FR-004 — «Бонни & Клайд» ≠ «Бонни и Клайд» | quickstart § 7 | ☐ |
| FR-005 — ровно 12 песен «Sex & Violence» | quickstart § 5.1, § 7 | ☐ |
| FR-006, FR-007 — коллизия по обоим написаниям | quickstart § 6 | ☐ |
| FR-008 — пропуск + журнал импорта | quickstart § 6 | ☐ |
| FR-009 — отказ с названием существующего имени | quickstart § 6 | ☐ |
| FR-010 — остальные фильтры прежние | `SqlInjectionRegressionTest` + контрольный фильтр § 5.2 | ☐ |
| FR-011 — формат API и данные не изменены | quickstart § 5.1 (числа те же), § 5.4 (0 следов санации) | ☐ |
| FR-012 — правило в `knowledge/` | `knowledge/domains/catalog/domain.md`, `components/song-entity.md` | ☐ |
| FR-013 — регресс-тест красный→зелёный | quickstart § 1, § 3 | ☐ |
| FR-014 — пусто ≠ ошибка | `SqlInjectionRegressionTest` + поведение `loadListFromDb` | ☐ |
| SC-001…SC-007 | quickstart § 5, § 7 | ☐ |
