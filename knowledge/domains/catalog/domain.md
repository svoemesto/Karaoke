---
id: domain-catalog
title: "Domain: Catalog (Каталог)"
status: Active
slug: catalog
related:
  - ../identity/domain.md
  - ../processing/domain.md
  - ../rendering/domain.md
  - ../publishing/domain.md
  - ../../adr/0001-raw-jdbc.md
---

# Domain: Catalog (Каталог)

> Главный домен проекта — каталог песен, альбомов, исполнителей, жанров.
>

## Обзор контекста (Bounded Context)

Catalog — **core domain** проекта Karaoke. Содержит агрегаты вокруг
музыкального каталога: песни, альбомы, исполнители, жанры. На проде
**18k+ записей песен**, большая часть бизнес-логики проекта работает
с этим контекстом.

Контекст **read-heavy** (много чтений с публичного сайта + админки) и
**write-light** (новые песни добавляются партиями по мере обработки
MLT-конвейером).

**Граница**: контекст НЕ отвечает за:

- обработку входных mp3 → стемы (→ [processing](../processing/domain.md));
- рендеринг MP4 из маркеров (→ [rendering](../rendering/domain.md));
- публикацию и подписки (→ [publishing](../publishing/domain.md));
- аутентификацию пользователей (→ [identity](../identity/domain.md)).

## Ubiquitous Language | Единый язык

| Термин | Определение | Пример в коде |
| --- | --- | --- |
| **Песня (Song)** | Единица каталога, AR | `Song.kt`, таблица `tbl_songs` (до миграции 28 называлась `tbl_settings` — `28_rename_settings_to_songs.sql`) |
| **Альбом (Album)** | Коллекция песен одного исполнителя. Денормализованные счётчики `total_song_count` / `ready_song_count` поддерживаются DB-триггером `trg_tbl_songs_update_album_counts` (Pass 357, миграция 49) — зеркалит паттерн spec 286 для `tbl_authors` | `Album.kt`, `tbl_albums` |
| **Исполнитель (Author)** | Музыкальный исполнитель (НЕ автор текста) | `Author.kt`, `tbl_authors` |
| **Жанр (Genre)** | [WARN] отдельной сущности нет: файла Genre.kt и таблицы tbl_genres в репозитории нет (проверено 2026-09-27) | — |
| **Картинка (Picture)** | Обложка альбома / фото исполнителя | `Picture.kt`, `tbl_pictures` |
| **Спецтег (SpecTag)** | Специальный маркер в lyrics | `model/SpecTags.kt` (объект + вложенный `SpecTag`), парсится из текста — **не** хранится в таблице |
| **Маркер (Marker)** | Время начала/конца секции караоке | `sourceMarkers` (string) |
| **SKIP** | Тег скрытой песни (заглушка) | `tags` содержит `SKIP` |
| **Эфирная песня** | `publishDate` истёк → доступна всем | `Song.isContentReady()` |
| **Exclusive** | Доступна только по подписке | см. [publishing](../publishing/domain.md) |
| **IdStatus** | Статус обработки 1..6 | `Song.idStatus` |
| **SourceMarkers** | Строка маркеров (формат `[time]text`) | `Song.sourceMarkers` |
| **Имя каталога** | Значение, которым песня, альбом или исполнитель названы **в каталоге** (имя исполнителя/группы, название альбома или песни). Хранится в БД как есть, с исходными символами (`&`, `!`, `:`), и по нему идёт поиск. Это НЕ имя файла и не путь: преобразование путей к нему не применяется (инвариант № 6) | `getWhereList` (`song_author`, `song_album`, `song_name`, `author`) |
| **Имя файла** | Имя файла песни на диске и в хранилище (`file_name`). Бывает **сырым** (легаси-импорт: `Чиж & Co`) или **преобразованным** (современный импорт: `Чиж _ Co`): преобразование нужно файловой системе. Один и тот же файл может быть заведён под обоими написаниями | `Song.fileName`, `Song.findExistingByFileNameSpellings` |
| **Путь** | Адрес файла или папки на диске (`root_folder` + имя). Папка в каталоге хранится **сырой**, а сегменты новых путей при сборке преобразуются — иначе файл не открыть | `Song.rootFolder`, `rightFileName()` |

Полный словарь магических кодов (`IdStatus`, `SongType`, `SKIP`) — см.
[dictionaries](components/dictionaries.md). Жизненный цикл `Song` по
`idStatus` — см. [song-lifecycle](components/song-lifecycle.md).

## Aggregate Roots

- **Song (Песня)**: единица каталога. Identity = `id` (bigint). Включает
  метаданные (название, исполнитель, длительность), ссылки на альбом/жанр,
  технические поля (`idStatus`, `sourceMarkers`, и т.п.), статус публикации.
  Инварианты:
  - `idStatus` ∈ [1..6];
  - `publishDate <= now()` для эфирных песен;
  - email автора / альбом (если есть) ссылается на существующие AR.

- **Album (Альбом)**: коллекция песен одного исполнителя. Identity = `id`.
  Содержит метаданные альбома, обложку, год выпуска.

- **Author (Исполнитель)**: музыкальный исполнитель. Identity = `id`. Содержит
  имя, описание, фото, ссылку на источник.

- **Genre (Жанр)**: музыкальный жанр, справочник. Identity = `id`.

## Entities

- **Picture (Картинка)**: хранит превью/full URL для альбомов/исполнителей.
  MinIO storage.
- **MltTag (Спецтег)**: теги в lyrics (VERSE, CHORUS, BRIDGE, ...).
- **SpecTag (Спектег)**: special markers в lyrics (intro, solo, etc.).

## Value Objects

- **SongType (song | instrumental | poetry)**: тип песни (см. AGENTS.md).
- **Tags (set of strings)**: теги песни (включая `SKIP` для скрытых).
- **IdStatus (1..6)**: статус обработки (1=новая, 6=готова).
- **SourceMarkers (string)**: маркеры для караоке-плеера.
- **PublishDate / PublishTime**: когда песня становится доступной публично.

## Domain Events

- **SongAdded**: новая песня добавлена в каталог.
- **SongUpdated**: метаданные или маркеры изменены.
- **SongStatusChanged**: `idStatus` перешёл (1→2→3→4→5→6).
- **SongPublished**: `publishDate` истёк, песня стала эфирной.
- **AlbumPublished**: альбом опубликован.
- **SongSkipped**: добавлен тег `SKIP`, песня скрыта.

## Domain Invariants | Инварианты и правила бизнеса

1. **`idStatus` ∈ [1..6]**
   - **Правки BR-130, BR-131 (аудит #336, `PKG-S3-23`)**:
     - голос БЕЗ строк (все его маркеры отфильтрованы по типу версии) — это
       штатная краевая ситуация, а не повод ронять генерацию MLT песни:
       `actuateChilds` выходит рано, а `maxOf`/`maxBy`/`last` заменены на
       `maxOfOrNull`/`maxByOrNull`/`lastOrNull` (BR-130);
     - неудача переименования артефакта — **не тишина**: она собирается
       (`SongArtifactRenamer.RenameOutcome.failures`), логируется и доходит до
       ответа админки (`fileNameRenameError`), иначе имя в БД расходилось с
       именами файлов без следа (BR-131).
: коды статусов зафиксированы, изменение
   требует миграционного эпика (см. [dictionaries](components/dictionaries.md)).
2. **`SongType` — enum, не string**: тип песни в БД/API — `song` /
   `instrumental` / `poetry`, не произвольные литералы.
3. **Тег `SKIP` нельзя ставить без основания**: песня становится
   невидимой на публичном сайте, но остаётся в БД. Включение/выключение
   `SKIP` логируется в доменное событие `SongSkipped`.
4. **`Author` ≠ автор текста**: в Karaoke `Author` — исполнитель песни
   (Music performer), не lyricist. См. related context [publishing](../publishing/domain.md)
   для подписок на автора.
5. **`SourceMarkers` имеет формат `[time]text`**: парсер строгий, не
   принимает табы / лишние пробелы.
6. **Значение фильтра каталога не преобразуется** (KARAOKE-436, спека 794)
   - **Правило**: значение, которое сравнивается с **именем каталога**
     (исполнитель, группа, альбом, название песни, набор имён), идёт в сравнение
     **как есть** — без преобразования, предназначенного для путей и имён файлов.
   - **Граница**: преобразование (`SanitizePath`) остаётся обязательным там, где
     значение **является** путём или именем файла: сборка путей артефактов,
     переименование на диске, ключи хранилища. Отменять его там нельзя —
     файл перестанет открываться.
   - **Причина**: имена в базе хранятся сырыми (`Чиж & Co`). Преобразование
     заменяет `&` на `_`, `:` на `-`, апостроф на обратную кавычку, `$` на `s`,
     `*` на `x`, а `!`, `?`, `;`, `"`, `<`, `>`, `|` — на `_`; преобразованное
     значение не совпадает ни с одной записью. В `LIKE` символ `_` — wildcard
     «любой один символ», поэтому подстановка ещё и расширяет выборку.
   - **Следствие без правила**: поиск по группе с `&` возвращает пусто, а
     «Бонни & Клайд» находит «Бонни и Клайд» (ложное совпадение). Для импорта и
     переименования — дубли записей вместо распознавания уже заведённого файла.
   - **Детали контракта веток и проверки коллизии** —
     [song-entity](components/song-entity.md); продуктовая формулировка —
     [catalog-name-filters](../../product/features/catalog-name-filters.md).

## Публичные контракты (API)

### Internal API (для других модулей)

- `SongService`, `AlbumService`, `AuthorService` — CRUD.
- Чтение через `SongDTO` (admin) и `SongPublicDTO` (публичный).

### Public API (для внешних клиентов)

- Публичный сайт (`karaoke-public`) читает каталог через
  `SongPublicDTO` / `AlbumPublicDTO`.
- Админка (`webvue3`) — полные `SongDTO` / `AlbumDTO`.

## Структура компонентов (C4 L3)

- [album-entity](components/album-entity.md) — детальное описание `Album` entity.
- [audio-descendant-sync](components/audio-descendant-sync.md) — Песня-потомок (`audio_parent_id` указывает на родителя) — по сути копия родителя по звучанию. Компонент обеспечивает…
- [author-entity](components/author-entity.md) — детальное описание `Author` entity.
- [dictionaries](components/dictionaries.md) — В catalog-домене часто возникают ситуации, когда:
- [entities-catalog](components/entities-catalog.md) — Каталог сущностей, относящихся к **контенту проекта**: песни, альбомы, авторы, обложки, новости, словари, share-ссылки,…
- [pictures](components/pictures.md) — `Pictures` — единая сущность для всех картинок проекта, связанных с альбомом или треком:
- [remaining-models](components/remaining-models.md) — Детальное описание моделей, которые НЕ являются DB-entity в полном смысле (нет `KaraokeDbTable`), но являются…
- [song-artifact-ownership](components/song-artifact-ownership.md) — правило владения артефактом песни: строгое (для удаления песни) и нормализованное (для разовой уборки) — один модуль для обеих операций.
- [song-entity](components/song-entity.md) — детальное описание `Song` — главной entity проекта.
- [song-lifecycle](components/song-lifecycle.md) — Эта компонента описывает **end-to-end pipeline** одной песни: от момента попадания mp3 в папку импорта до публикации…

## Связанные фичи

- `182-editor-self-assign-tasks` — задания редакторов на песни.
- `184-approve-status-choice` — выбор `idStatus` 5/6.
- `185-song-dto-audit-sponsr-remove` — очистка DTO.
- `186-zakroma-songs-fast-load` — оптимизация загрузки.
- [`356-zakroma-albums-by-author`](components/album-entity.md) — промежуточный этап «Альбомы автора» в навигации `/zakroma`; песни привязаны к альбому через FK `tbl_songs.album_id` (Pass 357); бэкенд фильтрует стрим по `?albumId=N`.
- [`360-editor-sees-all-albums`](../../../specs/360-editor-sees-all-albums/spec.md) — bugfix #76 (Pass 361): редактор на публичном сайте видел только альбомы с готовыми, как гость; root cause — `ZakromaAlbumsView.vue` не передавал `Authorization: Bearer <token>` в fetch (`SiteUserResolver` берёт токен только из заголовка). Бэкенд уже корректен с Pass 360; фикс — только фронт, ~5 строк.

## Связанные ADR

- [0001-raw-jdbc](../../adr/0001-raw-jdbc.md) — сырой JDBC, без JPA/Hibernate.
- [local-0007-zakroma-album-id-in-stream-dto](../../adr/local-0007-zakroma-album-id-in-stream-dto.md) — обязательность `albumId` в `ZakromaAlbumMetaPublicDto` (Pass 359).

## Код (физическая реализация)

- Модели: `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/model/{Song,Album,Author,Picture}.kt`
  (Genre/Genre.kt в репозитории нет — см. WARN в таблице выше)
- Сервисы: отдельных SongService/AlbumService/AuthorService в репозитории нет (проверено 2026-09-27); CRUD — через `karaoke-app/.../controllers/ApiController.kt` и `karaoke-web/.../controllers/PublicApiController.kt`
- DTO: `SongDTO.kt`, `AlbumDTO.kt`, `AuthorDTO.kt` (admin) и публичные `karaoke-web/.../dto/SongPublicDto.kt`, `karaoke-web/.../dto/AlbumTilePublicDto.kt`
- SQL: `deploy/karaoke-db/<NNN>_tbl_songs.sql` (до миграции 28 таблица
  называлась `tbl_settings` — `28_rename_settings_to_songs.sql`),
  `<NNN>_tbl_albums.sql`, и т.д.
- Тесты: интеграционные (большинство `@Disabled`).

## Инварианты пакета `PKG-S3-24` (аудит #336, OpenProject #396)

- **Дата публикации** — строгий формат `dd.MM.yy`, время — `HH:MM`; проверяется
  на записи (`Publication.validatePublishDateTime`, `400` при неверном) и при
  чтении (`parsePublishDate` — песня с плохой датой пропускается, а не рушит
  страницу). BR-191.
- **Слот публикации** — не более одной песни на `(publish_date, publish_time)`;
  конфликт пишется в журнал (с id обеих песен) и не затирает первую песню.
  BR-189.
- **Картинки авторов** грузятся одним запросом (`WHERE picture_name IN (…)`),
  а не по SELECT'у на автора. BR-186.
- **Путь к картинке** проверяется явно (`picture.image_path_blank` /
  `picture.image_file_missing` / `picture.image_unreadable`) — «нет файла» больше
  не выглядит как NPE. BR-179.
- **Картинка, проигравшая гонку** (UNIQUE по `picture_name`), перечитывается по
  имени — иначе у проигравшей песни не появлялась обложка. BR-181.
- **XML MLT** экранируется в одном месте (`MltNode.toString()` → `escapeXml()`);
  ручное экранирование в вызывающих запрещено. BR-183.
