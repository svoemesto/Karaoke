# Отчёт: фильтры каталога не меняют имена при поиске

**Задача**: KARAOKE-445 (Plane, родитель — карта KARAOKE-438), исходный баг-репорт — KARAOKE-436
**Спека**: [spec.md](spec.md) · **План**: [plan.md](plan.md) · **Задачи**: [tasks.md](tasks.md)
**Ветка**: `794-fix-catalog-name-filters` · **Дата**: 2026-11-30

## Что сделано

Дефект: `Song.getWhereList` прогонял значения фильтров каталога через преобразование путей
(`SanitizePath`), где `&` → `_`, `:` → `-`, `'` → обратная кавычка, `$` → `s`, `*` → `x`,
`!`/`?`/`;`/`"`/`<`/`>`/`|` → `_`. Имена в каталоге хранятся **сырыми**, поэтому:

- фильтры со строгим `=` (`author`, `album`) давали **пустоту** — исходный баг-репорт владельца
  («заходишь в любой альбом — пустота, не подгружается список песен»);
- фильтры через `LIKE` (`song_name`, `song_author`, `song_album`) давали **ложные совпадения**:
  `_` в `LIKE` — wildcard «любой один символ», поэтому «Бонни & Клайд» находило «Бонни и Клайд».

Правка: преобразование осталось только там, где значение действительно является путём или именем
файла; из фильтров каталога оно снято. Проверки коллизии (импорт и переименование) переведены на
общий помощник, который ищет по обоим написаниям имени файла.

### Файлы

| Файл | Что изменилось |
|---|---|
| `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/Song.kt` | `getWhereList`: снята санация с 8 ветвей (`file_name`, `root_folder`, `song_name`, `song_author`, `author`, `author_in`, `song_album`, `album`), добавлен комментарий-предупреждение. Новый помощник `findExistingByFileNameSpellings` (KDoc + `@see`). Импорт: проверка коллизии по трём написаниям, `else` — пропуск с записью в журнал |
| `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/SongUpdateMapper.kt` | Переименование: коллизия через помощника (два написания), в отказе — фактически сохранённое имя существующей песни |
| `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/model/SongNameFilterTest.kt` | **новый**: 7 тестов — 6 имён (сырое значение в `where.params` + `&` не подменяется) и инвариант «значение уходит параметром `?`» |
| `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/model/SongFileCollisionTest.kt` | **новый**: 5 тестов — поиск по каждому написанию, `LOWER(file_name)=?`/`LOWER(root_folder)=?`, сырые параметры, схлопывание дублей, пустой набор/папка |
| `knowledge/domains/catalog/domain.md` | инвариант домена № 6 «Значение фильтра каталога не преобразуется» + термины «Имя каталога», «Имя файла», «Путь» |
| `knowledge/domains/catalog/components/song-entity.md` | контракт фильтров каталога (что сырое, что нет) + контракт проверки коллизии (три написания, помощник, поведение при дубле) |
| `knowledge/domains/catalog/components/dictionaries.md` | ссылка на инвариант № 6 (требование `.ssot-map.yml`: `Song.kt` → этот файл) |
| `knowledge/product/features/catalog-name-filters.md` | **новый**: продуктовый документ, 6 секций FR-009 |
| `knowledge/product/README.md` | строка 24 в индексе продуктовой ветки |

### Значения, которые НЕ изменились

- `status`, `tags`, `filter_status_process_lyrics/_karaoke/_demo`, `text` — санация оставлена
  (в этих полях `&` не встречается, а полнотекстовый поиск теряет `&` одинаково внутри `plainto_tsquery`);
- 145 вызовов преобразования в сборщиках путей (`KaraokeProcess.kt`, `StemJobProcessing.kt`,
  `PublicPlayerController.kt` и др.) — не тронуты: там значения действительно являются путями;
- формат ответов публичного API и админки, миграция данных (следов прежнего преобразования
  в именах — 0, проверено 26 547 записей).

## Проверки: критерий → команда → результат

| Критерий | Команда | Результат |
|---|---|---|
| Тест сначала КРАСНЫЙ | `./gradlew :karaoke-app:test --tests '*SongNameFilterTest*'` | **7 тестов, 6 FAILED** — все шесть имён; лог: `.scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/red-run-T005.log` |
| После US1 (`author`, `author_in`) | то же | 7 тестов, **4 FAILED** (остались `song_name`, `album`, `song_author`, `song_album`) |
| После US2 (`song_author`, `song_album`, `album`) | то же | 7 тестов, **1 FAILED** (`song_name`) |
| После US4 (коллизии) | `--tests '*SongFileCollisionTest*' --tests '*SongNameFilterTest*'` | 12 тестов, **1 FAILED** (`song_name`) |
| После US3 (`song_name`) | то же | **BUILD SUCCESSFUL**, 12 тестов зелёные |
| Компиляция | `./gradlew :karaoke-app:compileKotlin :karaoke-web:compileKotlin --parallel` | **BUILD SUCCESSFUL** (29 s) |
| Стиль кода | `./gradlew :karaoke-app:ktlintCheck --parallel` | **BUILD SUCCESSFUL** (после устранения неиспользуемого импорта в тесте) |
| Полный прогон модуля | `./gradlew :karaoke-app:test` | **BUILD SUCCESSFUL**, **1 227 тестов, 0 провалов**, 7 пропущено |
| Знание: стиль и структура | `python3 tools/lint-knowledge.py` | `All documentation passes architectural style and structural checks.` |
| Знание: структура | `bash tools/check-knowledge-structure.sh` | `OK: knowledge/ structure valid (9/9 checks passed)`, frontmatter 16/16 |
| Продуктовый документ | `bash tools/check-feature-doc.sh knowledge/product/features/catalog-name-filters.md` | `Все документы валидны` |
| Запрет JPA (Constitution II / R-07) | `bash tools/check-no-jpa-imports.sh` | `✅ JPA/Hibernate импортов не найдено` |
| SSoT-влияние | `SSOT_BASE=master python3 tools/check-ssot-impact.py` | на рабочем дереве: изменения не закоммичены → `no significant changes`; пара «код → знание» выполнена (`Song.kt` ↔ `dictionaries.md`), проверится на коммите |
| Подсчёт вызовов преобразования | `grep -rn "rightFileName()" --include=*.kt karaoke-app/src/main karaoke-web/src/main \| wc -l` | **145** (было 153; снято 8 — ровно ветви `getWhereList`) |
| Трекер-гейт | `python3 tools/check-spec-issue-link.py` | `OK: 66/66 modern spec(s)` |

## Критерии приёмки спеки (SC)

### Приёмка на проде — выполнена 2026-11-30 после выкатки

Выкатка: `do.sh build_web` → `do.sh push_web` → на прод-хосте `do.sh pull_web`; образ
`sha256:fa3cc937…`, контейнер `karaoke-web` — **healthy**, публичный API отвечает `200`.

| Ключ проверки | До выкатки | После выкатки | Ожидание |
|---|---:|---:|---|
| `zakroma?author=Чиж & Co` (песен) | 0 | **84** | > 0 |
| `zakroma?author=Глеб Самойлоff & The MatriXX` (песен) | 0 | **109** | > 0 |
| `zakroma/stream?author=Чиж & Co&albumId=1904` | `expectedCount=10`, `actualCount=0` | **`expectedCount=10`, `actualCount=10`** | равны |
| `songs?author=Чиж & Co` (`totalCount`) | 0 | **84** | > 0 |
| `songs/count?author=Чиж & Co` | 0 | **84** | > 0 |
| `songs?album=Sex & Violence` | 12 | 12 | ровно 12 |
| `songs?songName=Бонни & Клайд` | 1 (**ложно** «Бонни и Клайд») | **0** | 0 ложных совпадений |
| `songs?songName=Sex & Violence` | 1 | 1 | найдена |
| контроль `songs?author=Саундтреки` | 269 | **269** | без регрессии |

Пояснение к «Бонни & Клайд»: песня с `&` в названии (Ночные снайперы) в каталоге имеет
`id_status=1` — не опубликована, поэтому в публичной выдаче её и не должно быть. До правки
запрос находил **другую** песню («Бонни и Клайд», Сплин) из-за `_`-wildcard; после правки —
**0 ложных совпадений**, а поиск по настоящему имени «Бонни и Клайд» продолжает работать
(`totalCount=1`). Это ровно SC-003.

Скрипт и снимки: `.scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/`
(`check-ampersand.py`, `before-prod.json`, `after-prod.json`).

### Локальный стенд — проверен 2026-11-30 после перезапуска контейнеров

Первый прогон после сборки образа показал «локально не работает»: контейнер
`karaoke-web` продолжал работать на **старом** образе (`sha256:0a2184c4…`) при том, что
новый образ с тем же тегом `:1` уже был собран (`sha256:fa3cc937…`). Сборка с тем же
тегом контейнер не переключает — нужен перезапуск. После `do.sh start_web`:

| Проверка (локально, `localhost:7907`) | До перезапуска | После |
|---|---:|---:|
| `zakroma?author=Чиж & Co` (песен) | 0 | **84** |
| `zakroma/stream?author=Чиж & Co&albumId=1904` | `actualCount=0` | `meta` + альбом «Чиж» 1993 с песнями |
| `songs?author=Чиж & Co` (`totalCount`) | 0 | **84** |
| Образ контейнера | `0a2184c4…` | **`fa3cc937…`** |

**Админка (`karaoke-app`, локально).** Образ пересобран (`sha256:8a4f92f7…`), контейнер
пересоздан по Pass 380 (проверка активных заданий → остановка очереди → `isworking=false`
→ `start_app` → `start` очереди; активных заданий было 0). Результат:

| Проверка (`POST localhost:8898/api/songs`) | Результат |
|---|---|
| без фильтра | 26 547 строк (контроль) |
| `?filterAuthor=Чиж & Co` | **384 строки** — ровно песни этого автора |

(фильтр админки передаётся параметрами запроса, а не JSON-телом — первая попытка
проверки с JSON вернула весь каталог, это была ошибка вызова, а не поведения.)

Урок по процедуре: приёмку надо было начинать с локального стенда, а не с прода —
локальный контейнер не был перезапущен, и «собрал образ» было принято за «обновил стенд».

### Соответствие SC

| SC | Ожидание | Чем проверено |
|---|---|---|
| SC-001 | 84 песни «Чиж & Co», 109 «Глеб Самойлоff & The MatriXX» | приёмка на проде: **84 / 109** |
| SC-002 | ровно 12 песен альбома «Sex & Violence», без посторонних | приёмка на проде: **12** |
| SC-003 | «Бонни & Клайд» не находит «Бонни и Клайд» | приёмка на проде: **0** ложных совпадений; `SongNameFilterTest` |
| SC-004 | 558 записей по полям = 557 различных песен доступны | SQL по локальной БД (прод-БД недоступна с этой машины) |
| SC-005 | повторный импорт не увеличивает число записей, в журнале запись о пропуске | `SongFileCollisionTest` (5) + код журнала `SONG-IMPORT-002` |
| SC-006 | ни одна из 26 547 песен не перестаёт находиться | контроль `Саундтреки` = 269 (как до); `SongNameFilterTest`; полный прогон модуля |
| SC-007 | правило зафиксировано в `knowledge/` | инвариант № 6 домена `catalog`, `lint-knowledge` |


## Что осталось

1. **Коммит** — не выполнен: ожидает слова владельца (правило: коммит — доклад владельцу).
2. **Приёмка на проде** (T033) — после выкатки; скрипт и снимок «до» готовы:
   `.scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/check-ampersand.py` + `before-prod.json`.
3. **Ручная проверка на копии БД** (T023, п. 4) — отложена: логика покрыта unit-тестами на
   `MockJdbc`; проверка требует копии базы, а не рабочей.
4. **`check-ssot-impact.py`** окончательно проверяется на коммите (скрипт смотрит
   `git diff master...HEAD`, а не рабочее дерево).

## Ловушки, найденные по ходу (для future work)

- **Bind-mount файла в контейнер залипает на старом inode** при atomic replace (новый inode):
  `nginx -s reload` не подхватывает правку, нужен пересоздание контейнера. Проверено на локальном
  `karaoke-public` (хост inode 23087835 / 7 488 Б vs контейнер 22938345 / 5 981 Б).
- **Шаблон `knowledge/templates/product-feature.md` сам не проходит `check-feature-doc.sh`**
  (ищет `**Status**`/`**Feature Key**`, а шаблон содержит `**Статус**`/`**Slug**`). Канон —
  контракт `specs/001-code-standards-docs/contracts/per-feature-doc.md`; расхождение шаблона
  стоит починить отдельной задачей.
- **Метрика `rightFileName()`** после правки уменьшается на число снятых вызовов: в задачах
  стоял устаревший критерий «= 153»; исправлено на 146 (после US4) и 145 (после US3).
