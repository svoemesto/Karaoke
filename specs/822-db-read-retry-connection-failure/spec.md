# Feature Specification: Прозрачный повтор чтения при обрыве соединения БД

**Feature Branch**: `822-db-read-retry-connection-failure`

**Created**: 2026-12-31

**Status**: Реализуется по сообщению владельца от 2026-12-31

**Input**: «В логах karaoke-app периодически возникают такие ошибки:
`PSQLException: Ошибка ввода/вывода при отправке бэкенду <- EOFException`,
`event=db.read.failed code=DB-READ-001 table=tbl_song_assignments
sqlState=08006`… Разберись, откуда они и что можно сделать» →
«Да, делай 1-2 по плану, через ветку, задачу и спецификацию».

## OpenProject Tracking

**Issue ID**: KARAOKE-481

**Title**: Прозрачный повтор чтения при обрыве соединения БД (DB-READ-001 + DB-RETRY-001)

### Workflow

| Шаг | Команда |
|---|---|
| Claim | `./tools/tracker.sh claim-issue KARAOKE-481` (выполнено 2026-12-31) |
| Report | `./tools/tracker.sh add-comment KARAOKE-481 --file specs/822-db-read-retry-connection-failure/report.md` |
| Review | `./tools/tracker.sh mark-review KARAOKE-481` |

## Diagnosis (факты из логов и кода, 2026-12-31)

1. Клиент `karaoke-app` подключается к прод-БД через туннель:
   WireGuard `10.77.0.2:5433` → nginx L4 stream-прокси (порт 5433,
   `proxy_timeout 300s`, `deploy/prod-single-host/nginx.conf`) → `127.0.0.1:8832`.
2. Соединение кэшируется на поток (ThreadLocal-аренда пула, ADR-0009);
   HikariCP `keepaliveTime=60s` пингует только простаивающие в пуле каналы —
   арендованные handle'ы под keepalive не попадают.
3. Клиентская повторная валидация (`CONNECTION_VALIDATION_IDLE_MS` = 300s,
   BR-274) срабатывает ровно через 5 минут простоя — то есть равна
   `proxy_timeout 300s` nginx: соединения могут умереть (idle-обрыв прокси,
   reload nginx, флап WireGuard — прецедент 2026-11-02) в момент, когда
   валидация ещё не наступила. Замер: за неделю 59 событий `DB-READ-001`
   (sqlState 08006, EOFException / Connection reset), всплеск 29.12 — 31 событие
   за час с `DB-CONNECT-001` (Read timed out при создании соединения).
4. **Дефект ретрая**: обёртка `DbAvailability.withRetryOnConnectionFailure`
   (KARAOKE-386, `DB-RETRY-001`) навешена на `KaraokeDbTable.loadList`, но в
   нестрогом режиме (`throwOnError=false`, дефолт) `SQLException` проглатывается
   внутри `loadListInternal`: логируется WARN `DB-READ-001` и возвращается
   `emptyList()`. Обёртка не видит исключение → повтор не выполняется.
   Проверка по логам: 0 событий `DB-RETRY-001` за неделю. Дополнительно:
   сбой соединения неотличим от «строк нет» (та же неоднозначность BR-184).

## Knowledge References

### Pre-flight log

- **Дата pre-flight**: 2026-12-31
- **Grep-запросы** (`knowledge/`, минимум 3):
  1. `retry|ретрай|повтор.*соединени` → `knowledge/domains/monitoring/components/log-categories.md`
     (`infra.db.availability`, KARAOKE-386, `DB-RETRY-001`),
     `knowledge/domains/monitoring/components/error-semantics.md`.
  2. `08006|EOFException|proxy_timeout|протухш` → `knowledge/domains/monitoring/components/boundary-validation.md`
     (строки: «Соединение с БД — валидация не в горячем пути, BR-274» и
     «один прозрачный повтор идемпотентной операции при обрыве, KARAOKE-386»).
  3. `DB-READ-001|loadList|emptyList` → `knowledge/domains/persistence/domain.md`
     (`loadList`, BR-184 «сбой чтения ≠ «строк нет»»).
- **Поиск по коду**: `mcp__codegraph-karaoke__codegraph_explore` вызван, но свежесть
  индекса не верифицировалась (67 файлов pending) → продолжено `grep`/`read` по
  `karaoke-app/src/main/kotlin` (допустимый fallback по MUST #0):
  `KaraokeDbTable.kt` (loadList/loadListInternal/catch SQLException),
  `DbAvailability.kt`, `KaraokeConnection.kt` (needsValidation,
  CONNECTION_VALIDATION_IDLE_MS), тесты `DbAvailabilityTest.kt`,
  `KaraokeDbTableNullReadTest.kt`, `FakeKaraokeConnection.kt`.
- **SSOT**: `.ssot-map.yml` не содержит правил для `KaraokeDbTable.kt`,
  `DbAvailability.kt`, `KaraokeConnection.kt` — синхронное обновление
  `knowledge/` не требуется; при этом `boundary-validation.md` уже описывает
  оба механизма и остаётся верным после правки.

## Requirements

- **FR-001**: В `KaraokeDbTable.loadListInternal` ошибка уровня соединения
  (`DbAvailability.isConnectionFailure(e)`, SQLState класс `08`, `57P01/02/03`,
  сокетные/EOF-исключения в цепочке cause) пробрасывается наверх **независимо
  от `throwOnError`** — чтобы обёртка KARAOKE-386 сделала один прозрачный
  повтор (`DB-RETRY-001`) на свежем соединении.
- **FR-002**: Перед пробросом соединение помечается битым
  (`database.markConnectionBroken()`), чтобы следующий `getConnection()` в
  этом потоке открыл новый канал (BR-274/specs/236).
- **FR-003**: Ошибки SQL-логики (например `23505`, `42601`) не пробрасываются
  как connection failure и не повторяются — поведение нестрогого режима
  (WARN + `emptyList()`) для них сохраняется (BR-184).
- **FR-004**: `CONNECTION_VALIDATION_IDLE_MS` снижен с 300s до 240s — ниже
  `proxy_timeout 300s` nginx: протухшее соединение обнаруживается до обрыва,
  а не в момент обрыва.

## Success Criteria

- **SC-001**: Тест красный до правки и зелёный после: чтение с ошибкой
  соединения в нестрогом режиме приводит к одному прозрачному повтору, а не к
  тихому `emptyList()`.
- **SC-002**: Тест фиксирует, что ошибка SQL-логики в нестрогом режиме по-прежнему
  не повторяется и не пробрасывается.
- **SC-003**: `CONNECTION_VALIDATION_IDLE_MS` < 300s (зазор до nginx timeout);
  существующий контрактный тест `PkgS325Batch2BehaviorTest` (диапазон
  1..3600s) остаётся зелёным.
- **SC-004**: `:karaoke-app:compileKotlin`, `ktlintCheck`, тесты — зелёные
  (обязательная проверка Pass 239+245).

## Out of scope

- Прод-nginx `proxy_timeout` (вариант 3 плана — точечная правка на прод-хосте,
  решение владельца; не код репозитория).
- Диагностика WireGuard / stream-access.log прод-хоста (вариант 4 — ручной
  осмотр прод-хоста).
- Повтор для записей (`save`/`executeUpdate`) — не идемпотентны, обёртка
  KARAOKE-386 их не покрывает by design.