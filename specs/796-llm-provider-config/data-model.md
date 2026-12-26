# Data Model (Phase 1): спека 796-llm-provider-config

Сущностей в БД фича НЕ вводит (Principle II/III не затрагиваются: ни новых таблиц, ни
sync-флагов). Все «сущности» —DTO/структуры фасада и свойства KaraokeProperties.

## 1. ProviderProfile (фасад, парс cordis.patch.yml)

| Поле | Тип | Источник | Правила |
|---|---|---|---|
| `key` | string | route key в `llm-pi-ai.providers` | уникальный; используется как `X-Facade-Provider` |
| `displayName` | string? | поле конфига | пустой → fallback на `key` (факт: opencode-go/minimax без displayName) |
| `protocol` | enum: `openai-completions` \| `anthropic` \| `unknown` | поле `api` конфига, либо overrides фасада, либо каталог pi-ai (через overrides) | `unknown` → 501 «протокол не поддерживается» |
| `baseURL` | string | поле `baseURL` конфига или overrides | без `/chat/completions`; для lmstudio/nsa-server — адрес LiteLLM-шлюза |
| `apiKeyEnv` | string | поле `apiKeyEnv` | ИМЯ переменной/ref'а; значение никогда не покидает хост |
| `models[]` | list\<ModelInfo\> | поле `models[]` конфига | см. ModelInfo |
| `keyConfigured` | boolean | наличие ref в `~/.dsh/.credentials.yaml` или env | только факт, не значение (research-465 § 3) |
| `timeoutMs`, `streamIdleTimeoutMs` | long? | поле конфига | наследуются прокси-запросом |

**Validation**: YAML-битый/неparseable → фасад отдаёт ошибку 500 с диагнозом (edge case спеки:
админка показывает сообщение + ручной fallback; пайплайн не ломается).

## 2. ModelInfo

| Поле | Тип | Источник |
|---|---|---|
| `id` | string | `models[].id` — используется как OpenAI `model` |
| `name` | string? | `models[].name` |
| `contextWindow` | int? | `models[].contextWindow` |
| `maxTokens` | int? | `models[].maxTokens` |
| `input[]` | list\<string\>? | `models[].input` ([text, image]) — UI может показать, прокси не использует |

## 3. DshPreset (выбор в Karaoke)

Пара «провайдер + модель» — глоссарий integration («Пресет DSH», domain.md):

| Поле | Свойство Karaoke | Тип | Default | Правила |
|---|---|---|---|---|
| `provider` | `llmProvider` | string | `""` | route key провайдера из списка фасада; пусто = пресет не выбран |
| `model` | `llmModel` | string | `""` | model id из списка провайдера; пусто = пресет не выбран |

Пары валидны только вместе: резолв-цепочка (research.md § 2) требует непустых обоих.
Незарегистрированный в текущем списке DSH провайдер/модель — резолв на границе использования
с фолбэком/ошибкой (паттерн lyricsSearchEngine: некорректное значение → дефолт/ошибка,
НЕ тихое переключение на другой провайдер — FR-009).

## 4. Параметры фасада в KaraokeProperties

| Свойство | Тип | Default | Примечание |
|---|---|---|---|
| `llmFacadeUrl` | string | `""` | базовый URL фасада (bridge-адрес хоста, например `http://172.18.0.1:8096`); пусто → пресет не работает |
| `llmFacadeToken` | string (секрет) | `""` | shared secret `X-Facade-Token`; хранится в Karaoke.properties (файл 600, BR-247), не в БД; не отображается в UI в открытом виде |

## 5. Fallback-настройки (существующие, НЕ меняются — FR-008)

| Свойство | Тип | Default | Роль после фичи |
|---|---|---|---|
| `lmStudioUrl` | string | `""` | прямой URL /v1/chat/completions (LM Studio или ручной fallback любого OpenAI-compatible провайдера) |
| `lmStudioModel` | string | `""` | id модели |
| `lmStudioApiKey` | string | `""` | Bearer-токен (секрет, 600-файл) |
| `lmStudioTimeoutMs` | long | `120000` | таймаут HTTP-запроса |

Поведение: пусты `llmProvider`/`llmModel` → работает цепочка lmStudio* (SC-006: 100%
обратная совместимость). Удаление lmStudio*-свойств — не раньше следующего релиза
(research.md § 6).

## 6. Конфиг фасада (хост, файл 600 — НЕ в репозитории)

| Поле | Тип | Пример (config.example.yaml — без секретов) |
|---|---|---|
| `bindAddress` | string | bridge-шлюз docker-сети `karaokenet` (172.18.0.1); 127.0.0.1 контейнеру недостижим (research-462) |
| `port` | int | 8096 (свободный — проверить при установке; не 4000/4001/4002 LiteLLM-стека) |
| `token` | string (секрет) | X-Facade-Token; в репозитории — только пример-заглушка |
| `dshConfigPath` | string | `~/.dsh/profiles/web/cordis.patch.yml` |
| `credentialsPath` | string | `~/.dsh/.credentials.yaml` (только чтение refs) |
| `providerOverrides` | map | protocol + baseURL для провайдеров без конфиг-значений (minimax → anthropic + `https://api.minimax.io/anthropic`; opencode-go → baseURL из каталога pi-ai, заполняется при приёмке) |

## 7. Статус/ошибки (stateless, не персистятся)

| Ситуация | Исход |
|---|---|
| Пресет настроен, фасад/провайдер упал | Исключение в пайплайн песни (WORKING→WAITING, Pass 380), диагностика в журнале; БЕЗ авто-ретрая и скрытого переключения (FR-009) |
| Фасад недоступен для списка (UI) | `GET /api/llm/providers` → `facade.available=false` + сообщение; UI показывает ручной fallback (FR-007, US3) |
| Ничего не настроено | Исключение «LLM не настроен» → ошибка задания |
| Ключ провайдера отсутствует в credentials | Ошибка с указанием провайдера (edge case спеки); ручной fallback доступен |

## State transitions

Настроечные свойства не имеют стейт-машин. Единственный «переход» — выбор оператора в UI:
«не настроено (lmStudio* fallback)» → «пресет выбран (фасад)» → смена пресета; все переходы
без перезапуска приложения (US1, FR-013).