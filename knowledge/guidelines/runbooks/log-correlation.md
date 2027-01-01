# Корреляция логов прода — `knowledge/guidelines/runbooks/log-correlation.md`

**Дата**: 2026-09-01
**Привязка**: [specs/288-prod-diagnostics-logging/spec.md](../../../specs/288-prod-diagnostics-logging/spec.md) — FR-019, FR-020
**Где мы**: при диагностике инцидента «прод подвис» разработчик/administrator открывает этот документ и за ≤15 минут находит причину.

> Прод-сервер: `188.127.240.124` (`sm-karaoke.ru`, с 2026-09-23 — прод и MinIO на одном хосте). Admin-машина, где запущен `karaoke-app`: обычно `nsa-i9`. Все логи пишутся в TZ `Europe/Moscow` (MSK) после фичи 288-prod-diagnostics-logging.

---

## 1. Карта источников логов

| Источник | Что | Где | Команда | TZ |
|----------|-----|-----|---------|-----|
| **PostgreSQL** | SQL-запросы, ошибки, lock waits, temp-файлы, autovacuum | `karaoke-db` контейнер | `docker logs karaoke-db --since "..."` | MSK (после FR-007) |
| **karaoke-web** (Spring Boot) | HTTP-запросы, ошибки, polling | `karaoke-web` контейнер | `docker logs karaoke-web --since "..."` | MSK (после FR-010) |
| **karaoke-app** (admin) | `ProdContainerCheck` пинги (WARN/INFO), `MonitoringService` алерты | stdout контейнера или процесса на admin-машине | `docker logs karaoke-app --since "..."` или локальный stdout | TZ admin-машины (проверить) |
| **karaoke-public** (nginx) | Статика SPA | `karaoke-public` контейнер | `docker logs karaoke-public --since "..."` | TZ контейнера |
| **nginx** (основной прокси) | HTTP-request/response для `https://sm-karaoke.ru/...` | `/var/log/nginx/access.log`, `/var/log/nginx/error.log` на хосте прод-сервера | `ssh prod 'tail -f /var/log/nginx/access.log'` | MSK (если `$time_iso8601`) или TZ хоста |
| **MinIO** | S3 API запросы (bucket `karaoke`) | nginx proxy logs (`/var/log/nginx/...`) или stdout контейнера `karaoke-storage` | `docker logs karaoke-storage --since "..."` | TZ контейнера |

---

## 1a. Формат строки ошибки и реестр кодов (KARAOKE-387)

С 2026-11-02 в `karaoke-app` ошибки, проходящие через `AppLog`
(`karaoke-app/.../AppLog.kt`), пишутся **одной строкой** с машинным кодом:

```
event=db.connect.failed code=DB-CONNECT-001 target=SERVER thread=http-nio-1 host=188.127.240.124:5433 cause=PSQLException: Закончилось время ожидания
```

- `event=` — что произошло (стабильное имя события, грепается как раньше);
- `code=` — машинный код из реестра ниже; по нему ищут в этом документе;
- пары `ключ=значение` — контекст конкретного события (хост без кредов, операция, таблица, `sqlState`, `attempts`, длительность);
- `cause=` — цепочка типов и сообщений исключения (`A: msg <- B: msg`), **без фреймов**;
- стектрейс печатается только при `LOG_STACKTRACES=true` (по умолчанию выключен) — включать на время разбора, когда нужен точный кадр кода.

**Глобальный «пол» (спека 732, 2026-11-08).** Даже код, написанный не по
правилу (`logger.error("…", e)`), больше не печатает кадры стека: конвертер
`causeChain` (`karaoke-app/.../logging/CauseChainConverter.kt`, подключён в
`logback-spring.xml` и в `logging.pattern.console`) выводит исключение **одной
строкой** — цепочкой причин, — для всех логгеров (свои, Spring, Tomcat).
Тот же `LOG_STACKTRACES=true` возвращает полный стек.

Практический вывод для разбора: строка с причиной есть всегда, кадров нет.
Если нужен точный кадр — включают `LOG_STACKTRACES=true` на время разбора.

Правило для новых ошибок: сначала код в реестр, потом `AppLog.error/warn`. Код без записи в реестре дежурному бесполезен.

| Код | Событие | Что значит | Что делать |
|---|---|---|---|
| `DB-CONNECT-001` | `db.connect.failed` | Не удалось открыть соединение с БД (`target=LOCAL/SERVER`, `host=`) | Проверить доступность канала: для `SERVER` — allow-list прод-хоста (порт 5433) и адрес админ-машины; для `LOCAL` — контейнер `karaoke-db` |
| `DB-CLOSE-001` | `db.close.failed` | Сбой закрытия соединения потока (утечка не возникает, но канал мог остаться) | Обычно шум после обрыва; смотреть, не повторяется ли пачками |
| `DB-UNAVAILABLE-001` | (исключение) | Связь с БД потеряна и прозрачный повтор не помог (`operation=`) | Смотреть `cause`; для `SERVER` — канал до прода |
| `DB-UNAVAILABLE-002` | `db.unavailable` | Нет соединения перед операцией (`operation=` `loadList`/`getListHashes`/`getTotalCount`, `table=`) | То же, что `DB-CONNECT-001`; проверить, единичное это или пачка |
| `DB-RETRY-001` | `db.retry` | Идемпотентная операция повторилась после обрыва (`operation=`, `attempt=`, `reason=`) | Действий не требует; если идут пачками — искать причину обрыва |
| `DB-REAP-001` | `db.reap.idle` | Уборка простаивающих соединений: закрыто `closed=`, осталось `open=`, порог `idleMs=` | Норма — единицы и редко; пачки означают, что потоки массово умирают с открытыми соединениями (см. §1e) |
| `DB-REAP-002` | `db.reap.failed` | Уборка соединений не удалась (`target=LOCAL/SERVER`) | Смотреть `cause`; при повторении — проверить доступность БД |
| `CHAT-UNREAD-001` | `chat.unread.count.failed` | Не посчитались непрочитанные сообщения чата (`sqlState=`) | Смотреть БД; на интерфейс не влияет (счётчик показывается без числа) |
| `CHAT-UNREAD-002` | `chat.unread.count.query.failed` | Запрос счётчика непрочитанных упал (проверка мониторинга) | Смотреть БД и канал до прод-БД |
| `MON-CHECK-001` | `check.failed` | Проверка мониторинга упала (`check=`) | Смотреть `reason` и канал (прод-БД/сайт) |
| `MON-BROADCAST-001` | `broadcast.failed` | Не разосланы алерты мониторинга в SSE | Смотреть `reason`; интерфейс покажет старые алерты |
| `TG-POLL-001` | `poll.failed` | long-poll Telegram упал (`reason=`) | Обычно сеть/VPN; long-poll повторяется сам |
| `TG-POLL-002` | `webhook.delete.failed` | Не удалось снять webhook Telegram | Проверить токен и сеть; long-poll продолжает работу |
| `STAT-DB-001` | `stat.db.failed` | Статистика по песне не прочитана (`operation=` — метод) | Смотреть БД; на интерфейс влияет только на блок статистики |
| `HIST-DB-001` | `history.db.failed` | История прослушиваний: операция `upsert`/`getForUser` упала | Смотреть БД |
| `SONG-DB-001` | `song.db.failed` | Загрузка песен/авторов/альбомов упала (`operation=`) | Смотреть БД; при `loadListFromDb` — вероятен обрыв соединения |
| `PROCESS-DB-001` | `process.db.failed` | Очередь заданий: счётчики/выборка/обновление упали (`operation=`) | Смотреть БД; очередь может копить задания |
| `WORKER-001` | `worker.failed` | Главный цикл воркера упал необработанным исключением | Смотреть `operation=` и причину; воркер перезапускает цикл сам |
| `DB-001` | `db.failed` | Прочее место слоя БД (`operation=`) | Смотреть БД |
| `ALBUM-DB-001` | `album.author.read.failed` | Автор альбома не прочитан — альбом не создаётся (`author=`) | Смотреть БД |
| `UTIL-DB-001` | `util.author.read.failed` | Автор не прочитан — запись не создаётся (`author=`) | Смотреть БД |
| `UUID-CLOSE-001` | `uuid.close.failed` | Не закрылись ресурсы чтения UUID | Шум; смотреть только при серии |
| `SSE-001` | `sse.record_change.failed` | Не разослано SSE-событие изменения (`table=`) | Клиенты не увидят изменение до следующего опроса |
| `UTIL-SYNC-001/002` | `util.sync.autocommit.failed` / `util.sync.enqueue.failed` | Песня не поставлена в sync-таблицу REMOTE (`songId=`) | Проверить очередь синка; песня не уедет на внешний сервер |
| `UTIL-VPN-001/002` | `util.vpn.request.failed` / `util.vpn.close.failed` | Проверка VPN-доступности упала (`url=`) | Влияет на определение VPN; проверять вручную |
| `UTIL-FS-001/002` | `util.fs.walk.failed` / `util.fs.chmod.failed` | Ошибка файловой системы (`path=`) | Проверить права/диск |
| `UTIL-INDEX-001` | `util.parent_candidates.load.failed` | Не загрузились кандидаты-родители | Смотреть БД |
| `CRYPTO-001/002/003` | `crypto.decrypt.failed` / `crypto.encrypt.failed` / `crypto.failed` | Ошибка шифрования | Значения и ключи в лог не пишутся — только операция и тип ошибки |
| `EDITOR-001/002` | `editor.apply.failed` / `editor.render_demo.failed` | Редактор песен: разметка не применилась (`songId=`) | Смотреть интерфейс редактора |
| `API-CLOSE-001` | `api.jdbc.close.failed` | Не закрылись JDBC-ресурсы эндпоинта (`endpoint=`) | Шум; серия — признак утечки соединений |
| `API-BG-001` | `api.background.interrupted` | Фоновая операция прервана (`operation=`) | Смотреть причину прерывания |
| `HEALTH-POOL-001/002` | `health.recompute.failed` / `health.waiting_task.failed` | Не пересчиталось здоровье песни (`songId=`/`task=`) | Смотреть БД |
| `HEALTH-REPORT-001` | `health.enqueue.waiting.failed` | Не встали в очередь ожидающие задачи | Смотреть БД и очередь |
| `SYNC-SCHED-001/002` | `sync.scheduler.target.failed` / `sync.scheduler.tick.failed` | Ошибка автосинка (`target=`/`startedAt=`) | Смотреть лог синка; синк не состоится |
| `EVENTS-DAILY-001` | `events.daily.aggregation.sql_failed` | Ошибка SQL при суточной агрегации `tbl_events_daily` (`windowStart=`/`windowEnd=`/`daysBack=` или `at=`) | Смотреть БД; сводка за окно не обновлена, повторный тик идемпотентен (ON CONFLICT) |
| `EVENTS-DAILY-002` | `events.daily.aggregation.unexpected_failed` | Неожиданная ошибка при суточной агрегации `tbl_events_daily` | Смотреть `cause`; джоб не бросает исключение (Spring не снимает задачу) |
| `GEOIP-001` | `geoip.failed` | GeoIP-lookup упал | Влияет на статистику по странам |
| `PLAYWRIGHT-001` | `playwright.browser.failed` | Ошибка браузера (Playwright) | Перезапуск задачи |
| `AI-001` | `ai.failed` | Ошибка AI-обработки | Смотреть причину; задача уйдёт в ERROR |
| `SHARE-001` | `share_links.failed` | Ошибка админки ссылок | Смотреть причину |
| `STREAM-001` | `dual_stream.failed` | Ошибка двойного потока | Смотреть причину |
| `UTIL-001` | `util.failed` | Прочая утилита (`operation=`) | Смотреть причину |
| `PREMIUM-PUB-001/002/003` | `premium.publish.*` | Автопубликация в премиум-канале: тик упал / рендер не продолжен / песня не обработана (`songId=`) | Смотреть `reason`; песня останется в очереди |
| `TG-PUB-001` | `telegram.publish.tick.failed` | Тик автопубликации в Telegram упал | Смотреть `reason`; тик повторяется по расписанию |
| `VK-PUB-001` | `vk.publish.tick.failed` | Тик автопубликации во ВКонтакте упал | Смотреть `reason` |
| `CLEANUP-PLAN-001/002/003` | `cleanup.plan.*` | Планировщик/исполнитель уборки артефактов: обход прерван / отчёт не построен / состав не пересчитан (`class=`) | Обычно файлы заняты; повторяется по расписанию |
| `HEALTH-REPAIR-001` | `health.repair.notify.failed` | Не отправлено SSE об ошибке ремонта (`songId=`) | Интерфейс не покажет ошибку ремонта |
| `NEWS-AUTO-001` | `news.autopublish.killswitch.failed` | Не прочитан kill-switch автопубликации новостей | Смотреть БД/файл свойств |
| `RENAME-LINK-001` | `artifact.rename.symlink.failed` | Не пересоздана символическая ссылка (`path=`) | Проверить права на каталог |
| `CACHE-WARM-001` | `cache.warm.failed` | Прогрев кеша хранилища упал | Прогрев повторится; на работу не влияет |
| `CACHE-BACKFILL-001` | `cache.backfill.failed` | Обратная загрузка etag-размеров упала | Кеш пересчитается сам |
| `MON-STEM-001` | `monitor.stemjobs.count.failed` | Не посчитались застрявшие задания | Смотреть БД |
| `MON-ASSIGN-001` | `monitor.assignments.count.failed` | Не посчитались задания на проверке | Смотреть БД |
| `CONVERTER-FONT-001` | `converter.font.parse.failed` | Шрифт не распознан — взят дефолт (`file=`) | Шум; на конвертацию влияет только вид шрифта |
| `STORAGE-API-001…005` | `storage.*` | Операции хранилища (загрузка/скачивание/удаление/смена политики бакета) упали (`bucket=`, `file=`) | Смотреть `reason` и канал до MinIO |
| `COVER-SEARCH-001` | `cover.search.searxng.failed` | Поиск обложек через searxng упал | Поиск обложек не работает; остальное не затронуто |
| `MEDIAINFO-001` | `mediainfo.parse.failed` | Разбор метаданных медиа упал (`file=`) | Плейер может не показать длительность |
| `PROCESS-CLEAN-001/002/003`, `PROCESS-RESET-001` | `process.*` | Очистка/нормализация/сброс заданий при старте воркера упали | Смотреть БД; на очередь влияет сброс `WORKING → WAITING` |
| `STORAGE-POLICY-OK` / `STORAGE-POLICY-REPAIRED` / `STORAGE-POLICY-UNCONFIRMED` | `stemjobs:storage:policy …` | Политика бакетов MinIO: подтверждена / дожата / не подтверждена | Для `UNCONFIRMED` — проверить канал до MinIO (порт 9000) и повторить; самопроверка идёт каждые 5 минут (KARAOKE-385) |
| `TUNNEL-001` | `tunnel.up` | Туннель к прод-хосту поднят (`interface`, `peer`, `handshakeAgeSec`) | — (информационное) |
| `TUNNEL-002` | `tunnel.down` | Туннель не поднят/потерян (`reason=` `no_permission`/`no_key`/`no_config`/`udp_blocked`/`command_failed`/`interface_missing`/`no_handshake`) | Смотреть `reason`: `no_permission` → в контейнере нет `NET_ADMIN`/`/dev/net/tun`; `no_key` → не смонтирован каталог с ключом; `udp_blocked` → закрыт UDP на пути |
| `TUNNEL-003` | `tunnel.stale` | Рукопожатие старше порога — туннель перезапускается (`handshakeAgeSec`, `timeoutSec`) | Проверить WAN шлюза `10.0.1.1` (см. § 1d) |
| `TUNNEL-004` | `tunnel.restored` | Туннель восстановлен после сбоя (`restarts`) | — |
| `TUNNEL-005` | `tunnel.disabled` | Туннель выключен конфигурацией (`PROD_TUNNEL_ENABLED=false`) | Канал идёт по публичному пути; при смене IP провайдера нужна автоматика allow-list |
| `TUNNEL-006` | `tunnel.config.invalid` | Конфигурация не прошла валидацию (`rule=`) | Править конфигурацию; туннель не поднимается |
| `TUNNEL-007` | `tunnel.fallback` | Туннель недоступен, канал ушёл в fallback (`fallback=` `public`/`disabled`) | `disabled` — канал закрыт намеренно |
| `DB-CERT-001` | `db.cert.rejected` | Сервер БД отклонил клиентский сертификат (`target`, `certReason=` `expired`/`revoked`/`untrusted`) | `expired` → перевыпустить (runbook `prod-tunnel.md` § 3.3); `untrusted` → проверить `sslrootcert` |
| `QUEUE-CHANNEL-001` | `queue.channel.retry` | Задание возвращено в очередь из-за канального отказа (`processId`, `kind`, `attempt`) | Действие не требуется; серия — ищите обрыв WAN/туннеля |

## 1b. Guard гигиены логов (KARAOKE-387, продолжение)

Чтобы стектрейсы не возвращались, есть проверка `log-hygiene-guard`
(`tools/check-log-hygiene.sh`): в **CI** (джоб выборочного CI, зона `karaoke-app/**`) и в
**pre-commit** (каждый коммит). Она считает по файлам (сканер `tools/log_hygiene_scan.py`):

- `printStackTrace` — прямой вывод стека в stdout;
- вызов логгера, у которого **последний аргумент — переменная исключения**
  (`e`, `ex`, `err`, `exception`, `throwable`, `cause`, `t`): SLF4J печатает стек
  после сообщения.

Модель — как у eslint-baseline: `config/log-hygiene-baseline.txt` хранит текущие счётчики. Проверка падает, если появился **новый** файл с этими паттернами или счётчик в файле **вырос**. Уменьшение счётчика — не ошибка, но baseline стоит обновить.

**Поправка 2026-11-08 (спека 732).** До этой даты guard считал регуляркой по
одной строке (`log\.(warn|error)\([^)]*, e\)`) и поэтому видел **0** источников:
регулярка ловила только логгер, названный ровно `log` (в коде таких нет — все
`*Log`/`*Logger`), и пропускала многострочные вызовы и вызовы со скобками в
аргументах (`consumerLog.warn("… {}", Instant.now(), e)`). Из-за этого baseline
был пустым, а стектрейсы в логах шли потоком — владелец 2026-11-08 показал лог,
полный `at com.svoemesto…` (`SSLHandshakeException`, `HttpTimeoutException`,
`EOF reached while reading`, `chat.unread.count.unavailable`).

Теперь сканер разбирает вызов по скобкам, снимает комментарии и строковые
литералы и видит **все** реальные места (43 файла на 2026-11-08). Baseline
пересобран по факту; дальше он может только уменьшаться — перевод старых мест
на `AppLog` сокращает счётчики.

Глобальный «пол» (`causeChain`, см. §1a) закрывает стектрейсы и для тех мест,
которые ещё не переведены на `AppLog`: кадров в логе нет, причина есть.

```bash
bash tools/check-log-hygiene.sh --report            # текущие счётчики
bash tools/check-log-hygiene.sh                     # проверка (exit 1 при регрессе)
bash tools/check-log-hygiene.sh --update-baseline   # пересобрать после миграции
```

Правило: новые ошибки пишутся через `AppLog` (код из реестра §1a, `cause=` цепочкой, стек — только `LOG_STACKTRACES=true`). Если правишь старый файл — переводи его строки на `AppLog` и уменьшай baseline.

## 1c. В логе нет ни одной записи logback (2026-11-08)

Симптом: в `docker logs karaoke-app` есть только строки вида
`[2026-11-08 18:22:57.407] Текст…` (это `println`/`printStackTrace`), и НЕТ ни
одной строки формата `дата уровень PID --- [поток] логгер : сообщение`.
Значит, сообщения logback не доходят до консоли — ищи в начале вывода:

```bash
docker logs karaoke-app 2>&1 | grep -E "No appenders present|not referenced" | head
```

Причина: свой `logback-spring.xml` подключил `console-appender.xml` (appender
без `<root>`), и root-логгер остался без appender'а. Лечится включением
`org/springframework/boot/logging/logback/base.xml` (appenders CONSOLE и FILE
плюс root level INFO) — см. `knowledge/system/error-handling.md` Правило 4.
Проверка после выката: в логе есть строка формата `дата уровень PID --- [поток]
логгер : …`.

## 1d. «Прод недоступен» раз в ~10 минут: админская машина теряет WAN (2026-11-09)

**Симптом.** Раз в ~11 минут на ~15–60 секунд пропадает **вся** исходящая связь с
админской машины: `DB-CONNECT-001` (прод-БД), `TG-POLL-001` (Telegram),
`ping:sshDiagnostic error` (SSH к проду), `UTIL-VPN-001` (внешние гео-сервисы).
allow-list при этом ни при чём: пакеты до прод-хоста **не доходят** (в
stream-журнале nginx прода в это окно нет ни одной сессии).

**Как отличить «прод упал» от «упал канал/сеть машины»** (проверка с админской машины):

```bash
ping -c1 -W2 10.0.1.1      # LAN-шлюз (роутер)
ping -c1 -W2 1.1.1.1       # интернет
ping -c1 -W2 188.127.240.124   # прод-хост
```

- LAN ОК, интернет и прод НЕ ОК → **пропал WAN на машине** (не прод).
- Всё ОК → смотри прод (allow-list, nginx, БД).

**Причина (переустановлена 2026-11-09, измерено).** Обрывается **WAN шлюза**
(`10.0.1.1` — домашний роутер/pfSense), а не сеть машины и не прод. Доказательства
из окна обрыва 10:45:14–10:46:32 (сэмплер `/tmp/window-sampler.log`, интервал 2 с):

| Проверка | Результат в окне | Вывод |
|---|---|---|
| `ping 10.0.1.1` (шлюз) | **ОК** | LAN и шлюз живы |
| `ping 1.1.1.1` | **НЕ ОК** | шлюз не выпускает трафик в WAN |
| `ping 188.127.240.124` | **НЕ ОК** | до прод-хоста пакеты не доходят |
| `ip route get 188.127.240.124` | `via 10.0.1.1 dev eno1` | маршрут правильный |
| `ip route show default` | `via 10.0.1.1 dev eno1 proto dhcp` | маршрут правильный |
| policy routing / `ip rule` | правил нет | перехвата нет |

Пакеты доходят до шлюза, а тот их наружу не выпускает ⇒ обрыв на стороне
роутера/провайдера. `/32`-маршрут к проду (пин) в это окно стоял и не помог —
это подтверждает, что дело не в маршрутизации машины.

**Переподключение `tun0` — следствие, а не причина.** `tun0` принадлежит
OpenVPN-туннелю до pfSense (`/home/nsa/Documents/VPN/pfSense-UDP4-46309-Novikov-pass.ovpn`,
`remote 95.163.25.79 46309 udp4`), а не AmneziaVPN. В `.ovpn` нет `reconnect` /
`ping-restart`, поэтому туннель сам не переподключается — его перезапуск
инициирован потерей WAN. В журнале NetworkManager при этом видно
`device (tun0): state change: ip-config → ip-check → secondaries → activated`, а
адрес `tun0` меняется от прогона к прогону (`172.28.3.17 → .18 → .31 → .32 → .34`).
Маршруты VPN (`10.128.0.0/16`, `89.208.69.17`, `92.38.235.214/215`,
`95.163.25.222`, `109.73.32.110`, `172.21.0.0/16`, `172.23.0.0/16`) — split-tunnel,
маршрут по умолчанию они не трогают.

**Приложение переживает обрыв само.** После возврата сети ошибки прекращаются
(после 10:46:32 — ни одного `db.connect.failed`), очередь работает
(`/process/isworking` → `true`), потерянных заданий нет. Потери заданий возможны
только если обрыв попал внутрь задания (см. FR-033 спеки 733).

**Следствия для продукта.** В эти окна приложение не может ходить на прод: очередь
ждёт, мониторинг пишет `MON-CHECK-001`, владелец видит «прод недоступен» при живом
проде. Канал к проду надо чинить на уровне VPN-стека (исключение для
прод-хоста) либо приложение должно переживать такой обрыв без потери заданий.

**Быстрая проверка в логе приложения:**

```bash
docker logs karaoke-app --since 2h 2>&1 | grep -c "db.connect.failed"
```

Норма — единицы (редкие попытки); десятки за час — идёт обрыв WAN (см. выше).

**Устранено 2026-11-09 (частично).** По решению владельца AmneziaVPN (AWG-клиент)
**полностью удалён с админской машины**: остановлена и отключена служба
`AmneziaVPN.service`, удалены `/opt/AmneziaVPN` (391 МБ), юнит
`/etc/systemd/system/AmneziaVPN.service`, ярлык `/usr/share/applications`,
`/var/log/AmneziaVPN`, пользовательский конфиг `~/.config/AmneziaVPN.ORG`, а также
осиротевшее устройство `tun0` и 19 маршрутов через него. Резервная копия
(конфиг, юнит, тар `/opt`) — в `~/.local/state/amnezia-backup-20261109-102604/`.

Оставлены без изменений: `xray.service` (SOCKS/HTTP-прокси для внешних API) и
OpenVPN-туннель до pfSense — на прод-канал они не влияют (split-tunnel, маршрут
по умолчанию не перехватывают).

**Удаление AmneziaVPN убрало лишний слой, но причину обрыва — не устранило:**
окна продолжились (10:34:13 и 10:45:14–10:46:32). Ложная версия «AmneziaVPN
перехватывает трафик» была опровергнута измерениями (см. выше): LAN-шлюз в окне
обрыва отвечает, а WAN не выпускает трафик.

**Что делать на стороне шлюза (вне репозитория, за владельцем).** Интервал между
окнами ~11 минут — регулярный, значит причина циклическая. Проверять на шлюзе
(`10.0.1.1`, pfSense) по времени 10:24 / 10:34 / 10:45:

- логи WAN-интерфейса: `down/up`, смена IP, обновление аренды DHCP;
- `System → Status → System Logs`: потеря gateway, рестарт сервисов, смена сессии;
- если WAN получает адрес по DHCP — увеличить срок аренды или перевести на статику;
- если причина у провайдера (короткая аренда/обрыв сессии) — обратиться к
  провайдеру либо заменить ONT/модем.

**Что это значит для проекта.**

- Туннель (спека 733) снимает зависимость прод-канала от allow-list и от адреса
  админской машины, но **не снимает зависимость от WAN**: весь трафик к проду
  идёт через тот же шлюз, поэтому обрывы WAN останутся, пока канал один.
- Устойчивость приложения к обрыву (FR-033 спеки 733) — единственная защита,
  которая в нашей власти и работает при любой причине обрыва.

**Спека 733 (2026-11-09): «прод недоступен» теперь различает участников.**
Постоянный туннель к проду (WireGuard) добавил в лог отдельные коды:
`TUNNEL-001…007` (состояние туннеля) и `DB-CERT-001` (отказ по сертификату).
Правило дежурного:

| Что сломалось | Код |
|---|---|
| туннель | `TUNNEL-002` / `TUNNEL-003` / `TUNNEL-006` / `TUNNEL-007` |
| сертификат | `DB-CERT-001` |
| БД (не туннель и не сертификат) | `DB-CONNECT-001` / `DB-UNAVAILABLE-002` |
| сайт | `MON-CHECK-001` с `check=ProdContainerCheck` |

В мониторинге состояние туннеля — отдельный признак (`prod.tunnel`), а проверка
прод-канала при упавшем туннеле пишет «Канал к проду недоступен (туннель не
поднят)» вместо «Прод-сервер недоступен» — ложный CRITICAL при живом проде
больше не возникает. Диагностика по шагам — runbook `prod-tunnel.md` § 2.

**Если окна вернулись** — сначала повторить измерение из таблицы выше: если LAN
жив, а WAN нет — причина на шлюзе; если упал и LAN — причина в машине (новый
VPN-клиент, прозрачный прокси, политика маршрутизации или смена сети).

## 1e. `FATAL: sorry, too many clients already` — переполнена ЛОКАЛЬНАЯ БД (2026-11-12)

**Симптом.** В логе приложения десятками в минуту:

```text
event=db.connect.failed code=DB-CONNECT-001 target=LOCAL thread=karaoke-scheduler host=karaoke-db:5432 reason=FATAL: sorry, too many clients already
[timestamp] ProcessWorker: главный цикл очереди упал с необработанным исключением (попытка 7, порог 5 превышен — очередь продолжает подниматься): Невозможно установить соединение с базой данных LOCAL
```

Очередь стоит, все задания в `WAITING`, мониторинг ругается. **Прод-БД при этом
свободна** — переполнена локальная (`karaoke-db` на админ-машине).

**Как отличить локальную от серверной.** Смотреть `target=` в строке события:
`target=LOCAL` → `host=karaoke-db:5432` (контейнер на админ-машине);
`target=SERVER` → `host=10.77.0.2:5433` (прод через туннель). Если в строке нет
`target` — это старая версия образа; обновить образ.

**Проверка и быстрая помощь:**

```bash
# сколько соединений и кто держит
docker exec karaoke-db psql -U postgres -d karaoke -tAc \
  "select coalesce(host(client_addr),'local') src, state, count(*) from pg_stat_activity group by 1,2 order by 3 desc;"

# освободить простаивающие (только idle, не active!)
docker exec karaoke-db psql -U postgres -d karaoke -tAc \
  "select count(pg_terminate_backend(pid)) from pg_stat_activity \
   where state='idle' and now()-state_change > interval '30 minutes' and pid <> pg_backend_pid();"
```

**Причина (установлена 2026-11-12).** Соединение кешируется в `ThreadLocal`
(ADR-0001, specs/087): у каждого потока своё физическое соединение. Для потоков
пула это норма. Но потоки `ForkJoinPool` (`parallel-*`, в т.ч. `Dispatchers.IO`)
и прочие недолговечные потоки создаются и умирают, а их соединение не закрывает
никто: `closeThreadConnection()` из чужого потока не вызвать, финализатор JDBC
недетерминирован. Замер: **241 простаивающее соединение из 300**, 221 старше
двух часов.

**Что сделано.** Добавлена периодическая уборка (`LocalConnectionReaper`,
раз в 5 минут): соединения экземпляра, не использовавшиеся дольше 15 минут,
закрываются. Это безопасно — если поток ещё жив, следующий `getConnection()`
увидит `isClosed` и откроет новое (штатный self-healing, specs/236). Закрытие
попадает в лог как `DB-REAP-001`.

**Что проверить, если повторится.** Уборка лечит накопление, но не устраняет
причину «поток умер с соединением». Если `DB-REAP-001` идёт пачками каждые
5 минут — искать код, который ходит в БД из `Dispatchers.IO`/`parallel-*` без
`startOneShotThread` (он закрывает соединение в `finally`).

## 2. Команды просмотра

### 2.1. PostgreSQL (`karaoke-db`)

```bash
# Все логи за последние 10 минут
docker logs karaoke-db --since "10m"

# Конкретный интервал
docker logs karaoke-db --since "2026-09-01T15:00:00" --until "2026-09-01T15:10:00"

# Только медленные SQL (>1 сек)
docker logs karaoke-db --since "1h" | grep "duration:"

# Только ошибки
docker logs karaoke-db --since "1h" | grep -E "ERROR:|FATAL:|FATAL ERROR"

# Только lock waits
docker logs karaoke-db --since "1h" | grep "still waiting"

# Только temp-файлы (превышение work_mem)
docker logs karaoke-db --since "1h" | grep "temporary file"

# Live tail
docker logs karaoke-db --follow --tail 100
```

После применения `ALTER SYSTEM SET log_line_prefix = '%m [%p] %q%u@%d from %h '` (FR-006) каждая строка имеет формат:
```
2026-09-01 15:34:56.789 MSK [12345] postgres@karaoke from 172.18.0.5 LOG: duration: 1523 ms statement: SELECT ...
```

### 2.2. karaoke-web (`/api/public/*`, `/api/admin/*`)

```bash
# Все HTTP-запросы за последние 5 минут
docker logs karaoke-web --since "5m"

# Только WARN/ERROR
docker logs karaoke-web --since "1h" | grep -E " WARN | ERROR "

# Live tail
docker logs karaoke-web --follow --tail 100
```

### 2.3. `ProdContainerCheck` (admin-машина, где запущен `karaoke-app`)

```bash
# Все сообщения категории infra.prod.ping
docker logs karaoke-app --since "1d" | grep "infra.prod.ping"

# Все WARN за сегодня
docker logs karaoke-app --since "1d" | grep -E " WARN infra.prod."

# Только восстановления (recovery)
docker logs karaoke-app --since "1d" | grep "ping:recovered"

# Только ping-БД
docker logs karaoke-app --since "1d" | grep "infra.prod.db"
```

### 2.4. Загрузка heap `karaoke-app` и дампы (BR-630, спека 676)

```bash
# Текущая загрузка heap (строка INFO на каждом тике мониторинга, раз в минуту)
docker logs karaoke-app --since "1h" | grep "infra.monitor.heap"

# Превышение порога (75 % — WARNING, 90 % — CRITICAL)
docker logs karaoke-app --since "1d" | grep "heap:thresholdExceeded"

# Возврат в норму
docker logs karaoke-app --since "1d" | grep "heap:recovered"

# Дампы состояния heap на хосте (том ./karaoke-db/dumps)
ls -la ~/Karaoke/deploy/karaoke-db/dumps/

# Убрать старые дампы вручную (политика: последние 2, ≤ 20 ГБ, по возрасту)
bash ~/Karaoke/deploy/heap-dump-retention.sh
```

### 2.5. nginx на прод-сервере

```bash
# Через SSH
ssh root@188.127.240.124 'tail -f /var/log/nginx/access.log'

# Live tail с фильтром по status
ssh root@188.127.240.124 'tail -f /var/log/nginx/access.log | awk "\$9 >= 500"'

# Скачать за последний час
ssh root@188.127.240.124 'grep "$(date -d "1 hour ago" "+%Y-%m-%dT%H")" /var/log/nginx/access.log'
```

### 2.5. MinIO (через nginx proxy)

```bash
# Запросы к /minio/karaoke/...
ssh root@188.127.240.124 'grep "/minio/karaoke/" /var/log/nginx/access.log | tail -50'
```

---

## 3. Grep-маркеры (быстрый поиск)

### 3.1. PostgreSQL (`pg_log`)

| Маркер | Значение |
|--------|----------|
| `LOG:  duration:` | Медленный SQL (после `log_min_duration_statement`) |
| `LOG:  temporary file:` | Использование temp-файла |
| `LOG:  process N still waiting` | Lock wait |
| `LOG:  automatic vacuum` | autovacuum |
| `LOG:  checkpoint` | Checkpoint |
| `WARNING:` | Warning (не ошибка, но заслуживает внимания) |
| `ERROR:` | Ошибка |
| `FATAL:` | Критическая ошибка |
| `statement:` | Содержит SQL-запрос (медленный) |

### 3.2. Spring Boot (`docker logs karaoke-web` или `karaoke-app`)

| Маркер | Значение |
|--------|----------|
| `infra.prod.ping` | Пинги прода (HTTP) |
| `infra.prod.ping - ping:failed` | Неуспешный пинг прода |
| `infra.prod.ping - ping:recovered` | Восстановление прода после сбоя |
| `infra.prod.db` | Пинги прод-БД |
| `infra.monitor.heap` | Загрузка heap JVM `karaoke-app` (BR-630): строка `heap:usage …` — на каждом тике мониторинга |
| `heap:thresholdExceeded` | Превышение порога загрузки heap (75 % — WARNING, 90 % — CRITICAL) |
| `heap:recovered` | Возврат загрузки heap в норму |
| `WARN` / `ERROR` | Уровни логирования (Spring Boot дефолт) |
| `song.locked_save_fallback` | (specs/299) Песня удалена между `loadFromDbByIdForUpdate` и `saveToDbLocked` — fallback на `saveToDb()` без блокировки. Ожидаемая частота: < 1/час. |
| `song.locked_save_failed` | (specs/299) SQL-ошибка внутри `saveToDbLocked` (не lock timeout). Должно быть 0. Если есть — проверить логи БД. |
| `song.lock_timeout` | (specs/299) `PSQLException` SQL state `55P03` (lock timeout) или `40P01` (deadlock detected) в `saveToDbLocked`. Ожидаемая частота: < 1/час. |
| `song.locked_save_skipped` | (specs/299) `saveToDbLocked` вызван для readonly-песни — fallback на `saveToDb()`. Безопасно, но редко должно встречаться. |

### 3.3. nginx (`access.log`)

| Маркер | Значение |
|--------|----------|
| `$request_time` (или `request_time=`) | Длительность запроса в секундах (если используется `log_format` с `$request_time`) |
| `status` (HTTP code) | 2xx/3xx OK, 4xx client error, 5xx server error |
| `upstream_response_time` | Длительность ответа upstream (для проксированных запросов) |

Стандартный формат строки nginx access.log (combined):
```
192.168.1.1 - - [01/Sep/2026:15:34:56 +0300] "GET /api/public/songs/123 HTTP/1.1" 200 1234 "-" "Mozilla/5.0"
```

---

### 2.6. SSH на прод-хосте (`sm-karaoke.ru`, 188.127.240.124)

sshd на проде пишет через syslog в `/dev/log`, а `/dev/log` — это
`/run/systemd/journal/dev-log`, то есть сообщения уходят **в journald** (rsyslog на
проде не установлен — и не нужен). Проверено 2026-11-01 (KARAOKE-383): за сутки
`_COMM=sshd` — 541 запись, `_COMM=sshd-session` — ~30 000, «Accepted publickey» и
«Disconnected from» на месте.

```bash
# входы и выходы (демон)
journalctl _COMM=sshd --since today --no-pager | grep -E "Accepted|Disconnected|Connection closed"
# форкнутые процессы OpenSSH 9.8+ (PAM, аутентификация)
journalctl _COMM=sshd-session --since today --no-pager | tail -50
# то же по идентификатору syslog
journalctl SYSLOG_IDENTIFIER=sshd --since today --no-pager | tail -50
```

**Ловушка (наша собственная ошибка 2026-11-01).** На проде в journald больше
1.5 млн записей и `/var/log/journal` — около 1 ГБ. Запрос вида
`journalctl _COMM=sshd --since "2026-11-01 00:00" --no-pager | wc -l` **не
возвращает ноль записей — он возвращает ПУСТОЙ вывод**: journalctl не успевает
прочитать объём и отдаёт пустоту (либо соединение отваливается по таймауту).
Это легко принять за «sshd не пишет». Надёжно — ограничивать окно
(`--since today`, `--since "-1h"`) и не полагаться на счётчик по всему объёму.
Проверка «журнал жив» — точечная: `journalctl _COMM=sshd --since "-10min" --no-pager | tail -5`.

**Доступ к прод-хосту.** SSH с админ-машины `nsa-i9` нестабилен (пул адресов
провайдера, VPN — см. KARAOKE-382): соединение то устанавливается, то обрывается
на connect. Надёжный путь — через `msk-f896` как jump-host:

```bash
ssh -o ProxyCommand="ssh -i ~/.config/karaoke/id_ed25519 -p 7487 -o BatchMode=yes -W %h:%p sm@185.71.198.17" \
    -i ~/.config/karaoke/id_ed25519 root@188.127.240.124
```

## 4. TZ-синхронизация (важно для корреляции)

**Цель**: все 4 источника логов должны использовать одну TZ для однозначной корреляции по timestamp.

| Источник | TZ до фичи | TZ после фичи 288 | Как включено |
|----------|-------------|-------------------|--------------|
| PostgreSQL `pg_log` | UTC (дефолт Docker) | MSK | `ALTER SYSTEM SET log_timezone = 'Europe/Moscow'` (FR-007) + `TZ: Europe/Moscow` в `docker-compose-database.yml` (FR-008) |
| Spring Boot `karaoke-web` | TZ JVM (UTC в Docker) | MSK | `-Duser.timezone=Europe/Moscow` в `WEB_JAVA_OPTS` (FR-010) |
| nginx `access.log` | TZ хоста (прод — MSK или UTC) | TZ хоста | Требует ручной правки `log_format` (Out of Scope, см. спеку) |
| `karaoke-app` (admin) | TZ admin-машины | TZ admin-машины | По умолчанию; если JVM запускается с TZ-флагом, можно синхронизировать |

**Проверка после применения фичи 288**:
```bash
docker exec karaoke-db psql -U postgres -d karaoke -c "SHOW log_timezone;"
# → Europe/Moscow
docker exec karaoke-web bash -c 'date +%z'
# → +0300
ssh root@188.127.240.124 'date +%z'
# → +0300 (или TZ хоста)
```

---

## 5. Типичные сценарии

### 5.1. «Прод подвис после одобрения задания редактора»

**Контекст**: пользователь одобрил задание редактора в `webvue3`, после чего сайт перестал отвечать на 5-10 минут.

**Шаги диагностики** (≤15 минут):

```bash
# 1. Проверить, что `karaoke-app` зафиксировал проблему (с admin-машины)
docker logs karaoke-app --since "15m" | grep "infra.prod.ping"
# Ожидаемо: WARN infra.prod.ping - ping:failed ... в момент инцидента

# 2. Найти момент начала в pg_log
docker logs karaoke-db --since "15m" | grep -E "duration:|ERROR" | head -50

# 3. Найти медленные SQL — кандидаты на причину
docker logs karaoke-db --since "15m" | grep "duration:" | head -20
# Если duration > 5 сек — это явный hotspot

# 4. Коррелировать с nginx (HTTP-запросы в то же время)
ssh root@188.127.240.124 'grep "$(date -d "15 minutes ago" "+%d/%b/%Y:%H")" /var/log/nginx/access.log | head -50'

# 5. Проверить активные сессии БД (если инцидент продолжается)
docker exec karaoke-db psql -U postgres -d karaoke -c "SELECT pid, state, query_start, LEFT(query, 80) FROM pg_stat_activity WHERE state != 'idle' ORDER BY query_start;"

# 6. Посмотреть lock waits
docker logs karaoke-db --since "15m" | grep "still waiting"

# 7. Проверить temp-файлы (признак тяжёлого JOIN/sort)
docker logs karaoke-db --since "15m" | grep "temporary file"
```

**Что искать**:
- В момент одобрения задания редактора — длинные SQL (>1 сек), которые инициированы batch-операцией редактора.
- Например, `Song.loadFromDbById` в цикле (N+1), или `Song.loadAuthorSongCounts` (full-scan `tbl_songs`).
- Коррелировать с nginx-логами: какие именно URL пришли в момент начала деградации (с `upstream_response_time` высоким).

### 5.2. «Сайт недоступен (5xx)»

**Контекст**: пользователь видит 502/503 при попытке открыть `sm-karaoke.ru`.

```bash
# 1. `ProdContainerCheck` уже должен был поднять алерт (WARNING/CRITICAL).
# Проверить:
docker logs karaoke-app --since "10m" | grep "infra.prod"

# 2. Посмотреть ошибки Spring Boot
docker logs karaoke-web --since "10m" | grep -E " ERROR " | head -20

# 3. Проверить nginx (502 = upstream не отвечает, 503 = upstream вернул 503)
ssh root@188.127.240.124 'grep " 50[0-9] " /var/log/nginx/access.log | tail -20'

# 4. Проверить состояние БД
docker exec karaoke-db psql -U postgres -d karaoke -c "SELECT count(*), state FROM pg_stat_activity GROUP BY state;"

# 5. Проверить container status
ssh root@188.127.240.124 'docker ps'
ssh root@188.127.240.124 'docker stats --no-stream'
```

### 5.3. «Плановый дебаг новой фичи — нужно понять, какие SQL идут»

**Контекст**: разработчик хочет посмотреть, какие SQL-запросы генерирует новая фича в karaoke-web.

```bash
# 1. Временно понизить log_min_duration_statement до 0 (логировать ВСЁ)
docker exec karaoke-db psql -U postgres -d karaoke -c "ALTER SYSTEM SET log_min_duration_statement = 0; SELECT pg_reload_conf();"

# 2. Запустить фичу, собрать pg_log
docker logs karaoke-db --since "5m" | grep "statement:" | head -50

# 3. Вернуть порог обратно
docker exec karaoke-db psql -U postgres -d karaoke -c "ALTER SYSTEM SET log_min_duration_statement = 1000; SELECT pg_reload_conf();"
```

---

### 5.4. «Алерт по памяти в `karaoke-app` (или OOM)» (BR-630, спека 676)

**Контекст**: в логах `karaoke-app` — `heap:thresholdExceeded` (загрузка heap
выше 75 % / 90 %), либо контейнер упал с `OutOfMemoryError` и в
`deploy/karaoke-db/dumps/` появился `java_pid*.hprof`.

**Порядок действий**:

1. **Снять дамп ДО перезапуска контейнера** (после рестарта файл останется на
   томе, но контекст инцидента в логах уже потерян):

   ```bash
   ls -la ~/Karaoke/deploy/karaoke-db/dumps/
   cp ~/Karaoke/deploy/karaoke-db/dumps/java_pid*.hprof /tmp/heap-$(date +%s).hprof
   ```

2. **Проверить фактические лимиты** (они в репозитории, не в `.env`):

   ```bash
   docker inspect karaoke-app --format '{{.HostConfig.Memory}}'   # 8589934592 = 8 ГБ
   docker exec karaoke-app java -XX:+PrintFlagsFinal -version 2>/dev/null | grep MaxHeapSize
   grep -nE 'mem_limit|-Xmx' ~/Karaoke/deploy/docker-compose-app.yml
   ```

3. **Посмотреть загрузку в динамике** (если контейнер ещё жив):

   ```bash
   docker logs karaoke-app --since "30m" | grep "heap:usage"
   ```

4. **Убрать старые дампы** (том не должен переполняться):

   ```bash
   bash ~/Karaoke/deploy/heap-dump-retention.sh
   ```

5. **Перезапускать контейнер — по правилам Pass 380**: сначала остановить
   очередь заданий (`GET /process/isworking` на `:8898` → `false`, кнопка
   «Стоп»), и только потом `bash deploy/do.sh restart_app`. Очередь заданий
   внутри контейнера при перезапуске теряется.

6. **Своп на admin-машине не трогаем** (решение владельца 2026-10-30): предел
   памяти обеспечивается лимитом контейнера (`mem_limit: 8g` + `-Xmx6g`).
   Увеличение свопа проблему не лечит: при наличии свопа контейнер уходит в
   подкачку вместо явного OOM-kill — тихое подвисание хуже рестарта.

**Если после роста `-Xmx` выше ~9–10 ГБ понадобится изменить лимит тома
дампов** — пересчитать: два дампа по 6 ГБ (12 ГБ) помещаются в 20 ГБ, а
три — уже нет.

## 6. Что делать при инциденте (TL;DR)

```
1. docker logs karaoke-app --since "15m" | grep "infra.prod"
   → Определить тип сбоя (ping, БД, восстановление).
2. docker logs karaoke-db --since "15m" | grep "duration:|ERROR|WARNING"
   → Найти медленные SQL или ошибки БД.
3. ssh root@188.127.240.124 'tail -50 /var/log/nginx/access.log'
   → Коррелировать с HTTP-трафиком.
4. docker logs karaoke-web --since "15m" | grep " ERROR "
   → Найти ошибки Spring Boot.
5. docker exec karaoke-db psql ... pg_stat_activity
   → Активные сессии БД в момент инцидента.
```

Если причина не найдена за 15 минут — собрать логи в архив и эскалировать:
```bash
# Архив логов за последний час (для последующего анализа)
mkdir -p /tmp/incident-logs
docker logs karaoke-db --since "1h" > /tmp/incident-logs/karaoke-db.log
docker logs karaoke-web --since "1h" > /tmp/incident-logs/karaoke-web.log
docker logs karaoke-app --since "1h" > /tmp/incident-logs/karaoke-app.log
ssh root@188.127.240.124 'cat /var/log/nginx/access.log' > /tmp/incident-logs/nginx-access.log
ssh root@188.127.240.124 'cat /var/log/nginx/error.log' > /tmp/incident-logs/nginx-error.log
tar czf /tmp/incident-logs.tgz /tmp/incident-logs
```

---

## 7. Куда добавлять информацию

- **Новые grep-маркеры** (если в karaoke-app/karaoke-web добавляются новые категории SLF4J) — обновить секцию 3.
- **Новые источники логов** (если добавляется новый контейнер) — обновить секцию 1.
- **Новые типичные сценарии** (после очередного инцидента) — добавить в секцию 5.

---

## История

- Создан: 2026-09-01 (specs/288-prod-diagnostics-logging, FR-019).
- Обновление: после крупного инцидента (добавить новый типичный сценарий в секцию 5).
- Обновление 2026-10-30 (спека 676, KARAOKE-245, BR-630): раздел 2.4 — загрузка heap и
  дампы `karaoke-app`; маркеры `infra.monitor.heap` / `heap:thresholdExceeded` /
  `heap:recovered` в § 3.2; типичный сценарий 5.4 — порядок действий при алерте по
  памяти и при OOM (снять дамп → проверить лимиты → убрать старые дампы →
  перезапуск по Pass 380; своп не трогаем).
- Обновление 2026-11-01 (KARAOKE-383): раздел 2.6 — журналы SSH на прод-хосте
  (`journalctl _COMM=sshd` / `_COMM=sshd-session`), доступ через jump-host `msk-f896` и ловушка
  пустого вывода `journalctl` на большом объёме (больше 1.5 млн записей).
