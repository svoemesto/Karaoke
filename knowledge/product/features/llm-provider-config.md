# Настраиваемый LLM-провайдер («Пресет DSH» через хост-фасад)

> **Status**: active
> **Feature Key**: llm-provider-config
> **Last Updated**: 2026-12-26
> **Branch**: `796-llm-provider-config`
> **Source**: Plane `KARAOKE-467` — «Настраиваемый LLM-провайдер: выбор провайдера/модели из DSH-конфига админ-машины» (решения владельца `KARAOKE-463`/`KARAOKE-466`: «Пресет DSH», хост-фасад, единый клиент).
> Per-feature документ по [Constitution VI FR-009](../../../.specify/memory/constitution.md).

## Что делает

Админ выбирает в Karaoke пару «провайдер + модель» (**«Пресет DSH»**) из уже настроенного
DSH-стека админ-машины. Запросы LLM (парсинг текстов песен, AI-коррекция, AI-редактор текста)
идут через **хост-фасад DSH-провайдеров** (`llm-facade/`, Node.js-сервис на админ-машине),
который берёт baseURL и ключи из конфигурации DSH (`~/.dsh/profiles/web/cordis.patch.yml`,
`~/.dsh/.credentials.yaml`). В Karaoke ключи провайдеров **не дублируются** (FR-004/SC-003).

Если пресет не выбран — работает **fallback** `lmStudio*`-настроек как прежде (FR-008/SC-006);
ручной ввод произвольного OpenAI-compatible провайдера — сценарий ручного fallback при
недоступном фасаде (FR-007).

## Зачем

DSH-стек админ-машины уже настроен (6 провайдеров, ключи в DSH-credentials). Дублировать
ключи в Karaoke — риск утечки и рассинхронизации (решение 466 Q2а/Q3а). Фасад — единая точка
доступа к провайдерам для контейнеров Karaoke (bridge-адрес docker-сети `karaokenet`):
`127.0.0.1` хоста контейнеру недостижим (research-462).

## Как работает

### Резолв-цепочка единого клиента (на каждый вызов, без кеша и перезапуска)

`LlmChatService.chat(systemPrompt, userText)` — обобщение прежнего `LmStudioService`
(решение 3a: одна настройка для всех потребителей):

1. `llmProvider` + `llmModel` непусты → **фасад**: `POST {llmFacadeUrl}/v1/chat/completions`
   с заголовками `X-Facade-Token` (из `llmFacadeToken`) и `X-Facade-Provider`; пресет выбран,
   но `llmFacadeUrl` пуст → ошибка, **НЕ** скрытый fallback (FR-009);
2. иначе `lmStudioUrl` непустой → **прямой вызов** OpenAI-compatible URL (существующая логика);
3. иначе → «LLM не настроен» → ошибка задания в очереди.

Отказ настроенного пресета/провайдера → ошибка пайплайна с диагностикой, **без авто-ретрая и
без скрытого переключения** на другой провайдер (FR-009; решение analyze I1: manual-путь —
сценарий неотстроенного пресета).

### Хост-фасад (`llm-facade/`)

- `GET /health` — без токена (мониторинг/приёмка);
- `GET /models` — `X-Facade-Token` (constant-time сверка, FR-006); парсинг
  `cordis.patch.yml` (плагин `llm-pi-ai`, секция `config.providers`) **наживу** на каждый
  запрос (FR-013, stateless); ответ: `providers[]` с `keyConfigured`-флагами — значения ключей
  наружу не отдаются (FR-004); битый YAML → `dsh_config_parse_error` (500);
- `POST /v1/chat/completions` — `X-Facade-Token` + `X-Facade-Provider`: маршрутизация
  `openai-completions` → прямой форвард (вкл. `lmstudio`/`nsa-server` → LiteLLM-бэкенд,
  FR-012); `anthropic` → адаптер (`adapters/anthropic.js`, граница Karaoke —
  OpenAI-compatible, решение 4a/Q1а); неизвестный протокол → честный **501** (не молчный
  fallback); ошибки: 400 (битое тело/`stream=true`), 401, 404, 409 (ключ отсутствует),
  501, 502 (провайдер недоступен);
- установка — systemd-юнит `llm-facade.service` (чеклист `llm-facade/INSTALL.md`), bind на
  bridge-адрес `172.18.0.1:8096`.

### Бэкенд и UI

- `GET /api/llm/providers` (ApiController) — список фасада наживу, stateless без кеша;
  всегда 200 (недоступность фасада — штатный fallback-сценарий); `current` и
  `fallbackConfigured` — без значений ключей; сбой фасада → журнал бэкенда (SC-005);
- свойства `llmProvider`/`llmModel`/`llmFacadeUrl`/`llmFacadeToken` (секрет — BR-247:
  файл 600, не БД) — редактирование штатным `POST /api/properties/setproperty` (FR-010),
  без перезапуска приложения (SC-001);
- страница «LLM» в админке (роут `/llm`, ссылка в левой панели; `webvue3/src/views/LlmView.vue`
  + `webvue3/src/components/Properties/LlmSection.vue`): статус фасада,
  двухуровневый выбор (провайдер → модель), предупреждение при `keyConfigured=false`, кнопка
  «Обновить список» (US4), блок ручного fallback; индикатор fallback — только когда пресет
  НЕ выбран.

## Инварианты

- Значения ключей провайдеров не покидают хост-машину и не попадают в ответы/API/журналы
  (FR-004/SC-003); `llmFacadeToken` в UI — только факт «задан/не задан».
- Нет скрытого переключения и авто-ретрая при отказе настроенного пресета (FR-009).
- Список провайдеров stateless: фасад перечитывает `cordis.patch.yml` на каждый запрос,
  бэкенд не кешит (FR-013/US4) — изменение DSH-конфига видно на следующем запросе.
- `lmStudio*`-свойства сохранены с fallback-пометкой — обратная совместимость «до фичи»
  (SC-006).
- Таймаут вызовов фасада наследует `lmStudioTimeoutMs` (единое свойство).

## Известные ловушки

- **Bind фасада**: `127.0.0.1` хоста контейнеру Karaoke недостижим — bind на bridge-адрес
  docker-сети `karaokenet` (`172.18.0.1`) (research-462).
- **Anthropic-путь minimax**: `${baseURL}/v1/messages` с `x-api-key`/`anthropic-version` —
  точный путь эндпоинта проверить при приёмке владельцем (INSTALL.md, шаг приёмки).
- **providerOverrides**: `opencode-go`/`minimax` без деклараций в конфиге DSH дают честный
  501/TODO — заполнение overrides в конфиге фасада — шаг приёмки владельцем (до честного 501).
- **OkHttpLlmTransport** — клиент создаётся на каждый вызов (паттерн прежнего тонкого клиента
  `LmStudioService`).
- **Перезапуск контейнера после merge** — согласие владельца + Pass 380 (очередь заданий
  сначала останавливается); implement-фаза контейнеры не трогала.

## Ссылки

- Спека: `specs/796-llm-provider-config/` (spec.md, plan.md, research.md, data-model.md,
  contracts/, tasks.md, quickstart.md, INSTALL.md фасада);
- Глоссарий «Пресет DSH»: `knowledge/domains/integration/domain.md`;
- Каталог клиентов: `knowledge/domains/integration/components/external-api-clients.md`;
- Трекер: `KARAOKE-467` (реализация), `KARAOKE-463`/`KARAOKE-466` (решения владельца);
- Ключевые символы: `LlmChatService` (services/LlmChatService.kt), `ApiController.getLlmProviders`,
  `llm-facade/server.js`, `llm-facade/dsh-config.js`, `llm-facade/credentials.js`.