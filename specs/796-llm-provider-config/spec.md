# Feature Specification: Настраиваемый LLM-провайдер для работы с текстом песни

**Feature Branch**: `796-llm-provider-config`

**Created**: 2026-12-26

**Status**: Draft — передаётся владельцу (СТОП по процессу wayfinder → исполнение)

**Input**: WAYFINDER-КАРТА [KARAOKE-461](https://tracker.sm-karaoke.ru/svoemesto/browse/KARAOKE-461) «Настройка LLM-провайдера для работы с текстом песни» (source-задача [KARAOKE-460](https://tracker.sm-karaoke.ru/svoemesto/browse/KARAOKE-460)). Вход: Destination + Decisions so far карты + resolution-комментарии тикетов [KARAOKE-462](https://tracker.sm-karaoke.ru/svoemesto/browse/KARAOKE-462), [KARAOKE-463](https://tracker.sm-karaoke.ru/svoemesto/browse/KARAOKE-463), [KARAOKE-464](https://tracker.sm-karaoke.ru/svoemesto/browse/KARAOKE-464), [KARAOKE-465](https://tracker.sm-karaoke.ru/svoemesto/browse/KARAOKE-465), [KARAOKE-466](https://tracker.sm-karaoke.ru/svoemesto/browse/KARAOKE-466) + research-отчёты `.scratch/karaoke/research-46{2,4,5}-*.md`. Issue-задача исполнения: [KARAOKE-467](https://tracker.sm-karaoke.ru/svoemesto/browse/KARAOKE-467).

**Проблема**: сейчас для «распарсивания» найденного в интернете текста песни (сырых данных страницы) используется конкретный локальный провайдер (LM Studio) через клиент `LmStudioService`. Жёстко зашито не «модель» (она уже настраиваема через `lmStudioModel`), а **представление провайдера**. Нужно: в админке выбрать, какой провайдер/модель использовать — из того же списка, что и в DSH (решение владельца, поправка к задаче 460).

## OpenProject Tracking *(MANDATORY — see AGENTS.md § Plane Workflow)*

> Трекер проекта — **Plane** (ADR local-0012). Секция сохранена для CI-gate
> `tools/check-spec-issue-link.py`; Issue ID — номер Plane.

### Идентификация

- **Issue ID**: `KARAOKE-467` (Plane, workspace svoemesto, проект KARAOKE).
- **Title**: «Исполнение: настраиваемый LLM-провайдер для текста песни (фасад + админка)».
- **Created in Plane**: 2026-12-26.
- **Родительская карта**: `KARAOKE-461`; source-задача: `KARAOKE-460`.

### Workflow (NON-NEGOTIABLE при наличии Issue ID)

| Шаг | Команда | Когда | Кто |
|---|---|---|---|
| 1. **Claim** | `./tools/tracker.sh claim-issue KARAOKE-467` | Выполнено 2026-12-26 (до первой строки кода) | Agent |
| 2. **Pre-flight Knowledge** | `spec.md § Knowledge References` | Выполнено 2026-12-26 (см. ниже) | Agent |
| 3. **Work** | код, tests, knowledge updates | `/speckit.implement` (долгоживущий субагент, ревью лида) | Agent |
| 4. **Add comment с отчётом** | `./tools/tracker.sh add-comment KARAOKE-467 --file specs/796-llm-provider-config/report.md` | После merge | Agent |
| 5. **Mark review** | `./tools/tracker.sh mark-review KARAOKE-467` | После комментария | Agent |
| 6. **Close** | `./tools/tracker.sh close-issue KARAOKE-467` | После ревью владельцем | Owner |

## Knowledge References *(MANDATORY — see Constitution Principle IX)*

### Pre-flight log

- **Дата pre-flight**: 2026-12-26
- **Grep-запросы** (3+, по ключевым словам задачи):
  1. `grep -rli 'lm studio|llm|провайдер|provider' knowledge/` → файлы: `knowledge/domains/integration/domain.md`, `knowledge/domains/integration/components/external-api-clients.md`, `knowledge/system/infra/sql-migrations-settings.md`, `knowledge/guidelines/runbooks/*` и др.
  2. `grep 'LM Studio|lmstudio' include *.kt` → файлы: `karaoke-app/.../llm/ScraperAgent.kt`, `karaoke-app/.../llm/TextCorrectorAgent.kt`, `karaoke-app/.../llm/Tools.kt`, `karaoke-app/.../controllers/SongEditorController.kt`, `karaoke-app/.../KaraokeProperties.kt`, `karaoke-app/.../services/LmStudioService.kt`
  3. `codegraph_explore "ScraperAgent LmStudioService TextCorrectorAgent lmStudioUrl KaraokeProperties settings admin"` → source + call paths (кто вызывает `chat`, где читаются свойства).

### Knowledge files consulted

- [`knowledge/README.md`](../../knowledge/README.md) — структура SSoT, реестр доменов.
- [`knowledge/domains/integration/domain.md`](../../knowledge/domains/integration/domain.md) — домен внешних API; глоссарий (туда записан термин «Пресет DSH» по итогам wayfinder).
- [`knowledge/domains/integration/components/external-api-clients.md`](../../knowledge/domains/integration/components/external-api-clients.md) — каталог клиентов, в т.ч. `LmStudioService` (потребители, протокол, источник конфигурации).
- [`knowledge/system/agent-mechanics.md`](../../knowledge/system/agent-mechanics.md) — правила работы агента в репозитории (правка → проверка → коммит, тест, отчёт).
- [`knowledge/guidelines/runbooks/tracker-setup.md`](../../knowledge/guidelines/runbooks/tracker-setup.md) — Plane-workflow и wayfinding-раскладка.

### Wayfinder-указатели (первичные источники решений)

- Карта: [KARAOKE-461](https://tracker.sm-karaoke.ru/svoemesto/browse/KARAOKE-461) — все решения владельца (1a/2a/3a/4a/5a, поправка, Q1–Q5 по UI, Q1–Q5 по фасаду).
- Research-отчёты: [research-462-dsh-llm-config.md](../../.scratch/karaoke/research-462-dsh-llm-config.md), [research-464-dsh-config-access.md](../../.scratch/karaoke/research-464-dsh-config-access.md), [research-465-dsh-native-models-proxy.md](../../.scratch/karaoke/research-465-dsh-native-models-proxy.md).

## User Scenarios & Testing *(mandatory)*

### User Story 1 — Оператор выбирает провайдер/модель в админке (Priority: P1)

Оператор открывает админку, в новой секции «LLM» видит полный список провайдеров и моделей — тот же, что настроен в DSH на админ-машине. Выбирает провайдера, затем модель («Пресет DSH»). После сохранения парсинг текста песни и все прочие LLM-задачи Karaoke идут через выбранный пресет — без перезапуска приложения.

**Why this priority**: это ядро задачи 460 — замена «зашитого» провайдера на выбираемый.

**Independent Test**: выбрать любой пресет в админке, запустить парсинг контрольной страницы — результат приходит через выбранный провайдер; проверяется без остальных историй.

**Acceptance Scenarios**:

1. **Given** админ-машина с настроенным DSH (6 провайдеров), **When** оператор открывает секцию «LLM», **Then** список провайдеров/моделей полностью совпадает со списком DSH.
2. **Given** выбран пресет (провайдер + модель), **When** запускается парсинг текста песни, **Then** запрос уходит к выбранному провайдеру, ключ берётся из настроенного DSH-стека (в Karaoke ключ не хранится, кроме fallback-режима).
3. **Given** пресет сохранён, **When** приложение работает дальше, **Then** все LLM-потребители (парсинг, коррекция текста, AI-редактор) используют тот же пресет (единая настройка).

---

### User Story 2 — Все LLM-потребители на одной настройке (Priority: P2)

Оператор не настраивает провайдер отдельно для парсинга, коррекции и AI-редактора: одна настройка обслуживает всех (решение 3a владельца).

**Why this priority**: уменьшает конфигурацию и исключает расхождение моделей между задачами.

**Independent Test**: сменить пресет — все три потребителя (ScraperAgent, TextCorrectorAgent, SongEditorController) меняют провайдера/модель одновременно.

**Acceptance Scenarios**:

1. **Given** пресет изменён в админке, **When** выполняется коррекция текста (SubsEdit) и парсинг, **Then** оба используют новый пресет.

---

### User Story 3 — Fallback: ручной ввод при недоступности фасада (Priority: P3)

Если фасад/список недоступны, оператор может вручную ввести URL провайдера, модель и ключ в админке; Karaoke работает напрямую (решение 3a). Существующие lmStudio*-настройки продолжают работать как fallback до миграции (решение 5a).

**Why this priority**: страховка от остановки пайплайна при отказе нового механизма.

**Independent Test**: отключить фасад — секция «LLM» даёт ручной ввод; парсинг работает по ручным настройкам; при возврате фасада — снова список.

**Acceptance Scenarios**:

1. **Given** фасад недоступен, **When** оператор открывает секцию «LLM», **Then** доступны поля ручного ввода (URL, модель, ключ); выбор из списка недоступен с понятным сообщением.
2. **Given** старая установка с lmStudioUrl/lmStudioModel, **When** новая фича не настроена, **Then** парсинг продолжает работать на LM Studio (обратная совместимость).

---

### User Story 4 — Список всегда актуален (Priority: P4)

Список провайдеров/моделей в админке берётся из DSH-конфига наживую (фасад парсит конфиг на каждый запрос — решение 3a тикета 466): изменение DSH-конфига отражается в админке без перезапуска и без таймеров.

**Why this priority**: «такой же список, что в DSH» (решение владельца) — статический список устарит форму.

**Independent Test**: изменить DSH-конфиг (добавить модель) — список в админке обновляется на следующий запрос.

**Acceptance Scenarios**:

1. **Given** DSH-конфиг изменён, **When** оператор обновляет секцию «LLM», **Then** список соответствует текущему конфигу DSH.

### Edge Cases

- DSH-конфиг не парсится (битый YAML) → фасад отдаёт ошибку; админка показывает сообщение + ручной fallback; пайплайн песен не ломается (ошибка в задании, штатное поведение очереди KaraokeProcess).
- Выбранный провайдер недоступен в момент запроса → ошибка в пайплайн песни (WORKING→WAITING, Pass 380); **без** авто-ретрая и без скрытого переключения на другого провайдера (решение 5а тикета 466).
- Провайдер не-OpenAI-совместимый (minimax — anthropic-протокол; opencode-go) → фасад адаптирует протокол (решение 1а тикета 466); при отсутствии адаптера — честная ошибка «протокол не поддерживается».
- Ключ провайдера отсутствует в DSH-credentials → ошибка с указанием провайдера; ручной fallback доступен.
- Одновременное изменение DSH-конфига и запроса списка → фасад читает конфиг на запрос, гонки нет (stateless).
- Контейнер не может достучаться до фасада (bridge-сеть) → fallback ручной ввод; diagnose-сообщение в журнале.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: Админка MUST предоставлять отдельную секцию «LLM» с выбором провайдера, затем модели из его списка («Пресет DSH» — пара провайдер+модель из конфигурации DSH).
- **FR-002**: Список провайдеров/моделей MUST браться из DSH-конфига на админ-машине наживую (полный список — «такой же, что в DSH»), без статического снапшота и без фильтра по достижимости.
- **FR-003**: Все LLM-потребители Karaoke (парсинг текста песни, коррекция текста, AI-редактор) MUST использовать единую настроенную пару провайдер/модель.
- **FR-004**: API-ключи провайдеров MUST НЕ дублироваться в Karaoke: ключ резолвится хост-фасадом из уже настроенного DSH-стека; в Karaoke хранится только выбор пресета (и параметры ручного fallback).
- **FR-005**: Фасад MUST поддерживать всех провайдеров DSH-конфига, включая не-OpenAI-совместимые (адаптация протокола внутри фасада; граница Karaoke — только OpenAI-compatible chat/completions).
- **FR-006**: Фасад MUST аутентифицировать запросы контейнера Karaoke shared secret'ом и MUST быть доступен контейнеру (привязка на адрес, достижимый из docker-сети; loopback хоста контейнеру недоступен).
- **FR-007**: При недоступности фасада/списка админка MUST предоставлять ручной ввод URL/модели/ключа; Karaoke MUST работать по ручным настройкам напрямую.
- **FR-008**: Существующие настройки lmStudioUrl/lmStudioModel/lmStudioApiKey/lmStudioTimeoutMs MUST сохранять работоспособность как fallback (обратная совместимость при неотстроенной фиче).
- **FR-009**: Отказ выбранного провайдера MUST приводить к ошибке в пайплайн песни без авто-ретрая и без скрытого переключения на другой провайдер.
- **FR-010**: Настройки MUST храниться штатным механизмом свойств Karaoke (типизация,BR-244…249; секреты — файл 600, не БД, BR-247), редактироваться через существующий админский API.
- **FR-011**: Фасад MUST разворачиваться как постоянно живой хост-сервис (systemd, от имени nsa); установка юнита — по чеклисту владельца (прецедент ADR local-0015); код/юнит — часть задачи исполнения.
- **FR-012**: Для локальных strata-провайдеров (lmstudio, nsa-server) фасад MUST использовать существующий LiteLLM-шлюз как бэкенд; остальные провайдеры — прямой форвард на baseURL.
- **FR-013**: Изменение DSH-конфига MUST отражаться в списке админки без перезапуска приложения и без таймерной синхронизации.

### Key Entities

- **Пресет DSH**: пара «провайдер + модель» из конфигурации DSH; единица выбора LLM в админке (глоссарий integration).
- **Провайдер**: внешний LLM-эндпоинт (displayName, baseURL, модельный список, источник ключа — ссылка apiKeyEnv в DSH-credentials).
- **Выбор LLM в Karaoke**: сохранённая пара провайдер/модель (свойства `llmProvider`/`llmModel` — прецедент `lyricsSearchEngine`) + параметры ручного fallback.
- **Фасад**: хост-сервис, отдающий список пресетов и проксирующий chat/completions с резолвом ключей.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: Оператор меняет провайдера/модель LLM в админке и видит новый провайдер в результатах парсинга менее чем за 2 минуты, без перезапуска приложения.
- **SC-002**: Парсинг контрольной страницы текста песни успешно выполняется через каждого из 6 провайдеров DSH (включая не-OpenAI-совместимые — через адаптер фасада).
- **SC-003**: В конфигурации Karaoke (свойства/БД/файлы) отсутствует дублирование ключей провайдеров — кроме параметров ручного fallback, введённых оператором явно.
- **SC-004**: Список провайдеров/моделей в админке соответствует DSH-конфигу сразу после его изменения (наживую; расхождение — 0 при штатном конфиге).
- **SC-005**: При недоступности фасада парсинг не останавливается без следа: оператор получает ручной fallback, а ошибки заданий видны в очереди/журнале (100% инцидентов диагностируемы без чтения кода).
- **SC-006**: Установки, существующие до фичи (только lmStudio*-настройки), продолжают парсить текст после апгрейда без действий оператора (100% обратная совместимость).

## Assumptions

- DSH на админ-машине (nsa-i9) настроен и его конфиг (`~/.dsh/profiles/web/cordis.patch.yml`, плагин llm-pi-ai) — стабильный источник провайдеров/моделей (схема подтверждена research-465).
- Фасад запускается от имени nsa на админ-машине и читает DSH-credentials хоста; установка systemd-юнита — действие владельца по чеклисту.
- LiteLLM-шлюз (~/lmstudio-gateway, 127.0.0.1:4001) остаётся бэкендом для lmstudio/nsa-server; его конфиг не расширяется на другие провайдеры (решение против дублирования ключей).
- Детали миграции lmStudio* → новых свойств (срок fallback) — разумный дефолт: старые ключи работают как fallback до явного выбора оператором нового пресета; удаление lmStudio*-свойств — не раньше следующего релиза (туман карты, уточняется в plan).
- Контейнеру Karaoke доступен bridge-адрес фасада; firewall/nginx-поверхность не расширяется (решение 2а тикета 466).
- Per-consumer настройки (разные модели для парсинга/коррекции) — вне scope (решение 3a).
- Протоколы, отличные от OpenAI-compatible, как отдельный клиент Karaoke — вне scope (решение 4a); адаптация внутри фасада — в scope (решение 1а тикета 466).
- Sync-механизм из тикета 464 (llm-providers.json + timer) — не реализовывается: замещён фасадом (Out of scope карты).