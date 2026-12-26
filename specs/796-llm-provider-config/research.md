# Research (Phase 0): решения plan-фазы для спеки 796-llm-provider-config

**Дата**: 2026-12-26. Вход: spec.md (принята владельцем), wayfinder-карта KARAOKE-461
(решения 1a/2a/3a/4a/5a, поправка владельца, Q1а–Q5а тикета 466, Q1–Q5 тикета 463),
research-отчёты `.scratch/karaoke/research-46{2,4,5}-*.md`, facts с диска (код
KaraokeProperties.kt/LmStudioService.kt/ApiController.kt, deploy/admin-ip-allowlist.*,
cordis.patch.yml — структура, research-462/465).

Формат: Decision / Rationale / Alternatives considered.

---

## 1. Размещение кода фасада: отдельный каталог `llm-facade/` в корне репозитория

**Decision**: фасад — автономный каталог `llm-facade/` в корне репозитория (Node.js-сервис:
`server.js`, парсеры, адаптеры, `package.json`, systemd-юнит `llm-facade.service`, пример
конфига, `INSTALL.md`). НЕ Gradle-модуль, НЕ docker-образ, НЕ скрипт+юнит в `deploy/`.

**Rationale**:
1. Фасад — постоянно живой HTTP-сервис со своей runtime-зависимостью (Node + пакет `yaml` для
   парсинга cordis.patch.yml). Он не собирается ни Gradle'ом, ни docker-образами проекта —
   смешивать его с `deploy/` (compose-инфраструктура, do.sh, oneshot-скрипты) значило бы
   нарушить конвенцию каталога: в `deploy/` живут деплой-скрипты и юниты *существующих*
   контейнеров/таймеров, а не код сервисов.
2. Прецедент размещения юнита: `deploy/admin-ip-allowlist.{service,timer,sh}` — всё в одном
   месте, установка `sudo cp … /etc/systemd/system/` по чеклисту (ADR local-0015). Фасад
   повторяет паттерн «юнит + скрипт/сервис в одном каталоге, установка владельцем», но
   каталог свой, потому что это сервис, а не oneshot-скрипт.
3. Node.js на хосте гарантированно присутствует (DSH работает на нём — research-462/465);
   `yaml` — одна deps, ставится при установке по чеклисту.
4. CI-зоны интереса (R-49, `config/ci/checks.yml`) покрывают Gradle/webvue3/karaoke-public —
   `llm-facade/` в них не попадает; у фасада свои тесты `node --test` (запускаются разработчиком
   локально и в приёмке). Это осознанно: фасад — хост-сервис вне docker-контура проекта.
5. Секреты: токен фасада и значения ключей живут в конфигах на хосте (файл 600); в репозитории —
   только `config.example.yaml` без секретов (Principle VIII.5: дефолты невалидны или публичны).

**Alternatives considered**:
- **(б) скрипт+юнит в `deploy/`** (прецедент admin-ip-allowlist): отвергнуто — фасад это
  сервис с зависимостями (node_modules), а не bash-скрипт; `deploy/` — каталог деплой-инфраструктуры
  контейнеров, засорять его сервисным кодом — нарушение конвенции каталога; плюс npm-установка
  внутри deploy/ смешала бы do.sh-автоматизацию.
- **(в) Gradle-модуль `karaoke-facade`**: отвергнуто — фасад запускается НА хосте от имени nsa
  (читает ~/.dsh), а не в контейнере; Gradle-сборка/JRE-образ ему не нужны; добавление модуля
  тянет bootJar, который никто не запускает.
- **(г) расширение LiteLLM** (research-465, вариант B): отвергнуто решением владельца —
  дублирование ключей в config.yaml LiteLLM и второй дрейфующий список провайдеров против
  FR-004/решения 466 Q3а.

---

## 2. Резолв-цепочка LLM-настройки (единый клиент вместо LmStudioService)

**Decision**: `LmStudioService` обобщается в `LlmChatService` (тот же API `chat(systemPrompt,
userText): String?` → переименование с обновлением импортов в ScraperAgent/TextCorrectorAgent;
SongEditorController работает через TextCorrectorAgent и прямого изменения не требует).
Внутренний резолв на КАЖДЫЙ вызов (без кеша, без перезапуска — US1/FR-013):

1. **Пресет DSH** (приоритет): если `llmProvider` и `llmModel` непустые → запрос на фасад
   (`llmFacadeUrl` + `/v1/chat/completions`, заголовки `X-Facade-Token` из `llmFacadeToken` и
   `X-Facade-Provider: llmProvider`, тело OpenAI-compatible с `model = llmModel`).
   Сбой фасада/провайдера → **исключение с диагностикой** (FR-009: без авто-ретрая, без скрытого
   переключения на lmStudio*/другого провайдера).
2. **Fallback lmStudio*** (FR-008/решение 5a): если пресет не настроен и `lmStudioUrl` непустой →
   штатный прямой вызов LM Studio (существующая логика: URL/модель/ключ/таймаут из properties).
3. **Ручной fallback** (FR-007/решение 463 Q3а): те же lmStudio*-поля — ручной ввод URL/модели/ключа
   оператором в секции «LLM» (клиент уже поддерживает произвольный OpenAI-compatible URL + Bearer).
4. **Ничего не настроено** → исключение «LLM не настроен» → ошибка задания в очереди
   (штатное поведение KaraokeProcess, Pass 380).

**Rationale**: резолв по конфигурационным свойствам на границе использования — ровно паттерн
`lyricsSearchEngine` (KaraokeProperties.kt:550–554: строковый выбор с фолбэком на дефолт,
парсится на границе использования). Единственная точка резолва = все три потребителя получают
единую настройку (FR-003/решение 3a) без изменений в их логике. Разделение «не настроено →
fallback» (конфигурация) и «настроено, но упало → ошибка» (рантайм) строго соблюдает FR-009
и US3:
ручной fallback — это сценарий *неотстроенного* пресета, а не скрытый переключение при отказе.

**Alternatives considered**:
- Оставить имя `LmStudioService` и расширять внутри: отвергнуто — имя врёт (клиент больше не
  только про LM Studio); blast radius переименования минимален (codegraph: 2 импортёра +
  KDoc-ссылки, обновляются в том же PR вместе с knowledge SSoT).
- Отдельный клиент на потребителя + фабрика: отвергнуто — избыточный инжиниринг для 3 потребителей;
  DI-контейнера в проекте нет (object-клиенты — прецедент: LmStudioService, TelegramApiClient).
- Кеш списка пресетов в бэкенде: отвергнуто — FR-013 требует «наживую» без таймеров; фасад сам
  stateless (читает конфиг на запрос), бэкенд не кешит.

---

## 3. Источник списка провайдеров и парсинг cordis.patch.yml

**Decision**: фасад парсит `~/.dsh/profiles/web/cordis.patch.yml` (запись плагина
`@deepseek-ai/dsh-llm-pi-ai`, секция `providers`) напрямую, пакетом `yaml`, на каждый запрос
`GET /models` (FR-002/FR-013, решение 466 Q3а — один источник, дрейфа нет, timer не нужен).
Из провайдера извлекаются: route key, displayName, `api`/протокол, baseURL, `apiKeyEnv`
(имя — НЕ значение), `models[]` (id, name, contextWindow, maxTokens). Значения ключей фасад
никогда не отдаёт наружу — только факт «ключ установлен» (`keyConfigured`: есть ли ref в
`~/.dsh/.credentials.yaml` или env).

Нюанс каталога pi-ai (research-465 § 1): `opencode-go` и `minimax` не имеют baseURL/протокола
в конфиге — наследуют каталог установленного pi-ai (minimax → anthropic-протокол,
defaultBaseURL `https://api.minimax.io/anthropic`). **Decision**: фасад поддерживает явные
overrides в своём конфиге (`provider-overrides`: protocol + baseURL для провайдеров без
конфигурных значений); чтение TS-каталога pi-ai отвергнуто (fragile, вне мандата). Для
провайдера без overrides и без конфиг-значений — честная ошибка 501 «протокол не поддерживается»
(edge case спеки; SC-002 покрывает 6 провайдеров — overrides заполняются при приёмке владельцем
по факту каталога pi-ai; это данные приёмки, не код).

**Rationale**: research-462/465 подтвердили схему полей по живому файлу; YAML-парсер (не grep) —
требование research-464 § 5; stateless-чтение снимает вопрос актуальности (US4).

**Alternatives considered**: sync-файл llm-providers.json + timer (research-464) — ЗАМЕЩЁН
решением 466 Q3а (Out of scope карты). Внутрипроцессный DSH API (`dsh-llm.listModels`) —
только внутри DSH-процесса, наружу не отдаётся (research-465 § 2). Bind-mount конфига в
контейнер — требует пересоздания контейнера (запрет implement-фазы; research-464 § 1).

---

## 4. Аутентификация и привязка фасада

**Decision**: фасад слушает адрес из своего конфига (по умолчанию bridge-шлюз docker-сети
`karaokenet` — 172.18.0.1, порт configurable, дефолт 8096 — свободный порт проверить при
установке; 127.0.0.1 хоста контейнеру недостижим — факт research-462). Каждый запрос (и
`/models`, и прокси) требует заголовок `X-Facade-Token`, сверяется с токеном из конфига фасада
(файл 600 на хосте) constant-time сравнением; нет/неверный токен → 401. Токен в Karaoke —
свойство `llmFacadeToken` (600-файл Karaoke.properties, BR-247; прецеденты `lmStudioApiKey`,
`telegramBotToken`).

**Rationale**: решение 466 Q2а (bind на bridge-адрес + shared secret); FR-006; firewall/nginx-
поверхность не расширяется (решение 2а тикета 466) — фасад доступен только docker-сети.

**Alternatives considered**: auth через DSH credentials GUI/Typert RPC — транспорт браузера, не
внешний API (research-465 § 3). TLS на bridge-адресе — не требуется по решению владельца
(shared secret достаточно в закрытой docker-сети); отмечено как риск в quickstart.

---

## 5. Протоколы: адаптация внутри фасада (FR-005/решение 4a+Q1а)

**Decision**: граница Karaoke — только OpenAI-compatible `POST /v1/chat/completions`
(существующие DTO `LmStudioChatRequestDto` переиспользуются). Фасад:
- openai-completions-провайдеры → прямой форвард на baseURL (nafanya, ollama-cloud, lmstudio,
  nsa-server);
- lmstudio/nsa-server → бэкенд уже LiteLLM-шлюз (их конфиг-значения baseURL указывают на
  model-manager 127.0.0.1:4001 / llm.sm-karaoke.ru — фасад на хосте достижим до обоих;
  FR-012 выполнен «форвардом на существующий шлюз», конфиг LiteLLM НЕ расширяется);
- minimax (anthropic-протокол) → адаптер: конвертация OpenAI chat/completions → anthropic
  messages API и обратная конвертация ответа (единый адаптер `adapters/anthropic.js`);
- opencode-go → protocol/baseURL из overrides фасада; без адаптера/декларации — 501 «протокол
  не поддерживается» (честная ошибка, edge case спеки).

**Rationale**: research-465 § 1 (факты каталога pi-ai); решение владельца — адаптация ВНУТРИ
фасада, Karaoke не знает о не-OpenAI-протоколах.

**Alternatives considered**: отдельный anthropic-клиент в Karaoke — вне scope (решение 4a).

---

## 6. Миграция lmStudio* → новые свойства (туман карты → разумный дефолт)

**Decision**: старые свойства `lmStudioUrl/lmStudioModel/lmStudioApiKey/lmStudioTimeoutMs`
(карао.properties 2599–2619) НЕ удаляются и НЕ переименовываются в этой фиче. Новые свойства:
`llmProvider` (default ""), `llmModel` (default ""), `llmFacadeUrl` (default ""),
`llmFacadeToken` (default "", секрет). Поведение после апгрейда (SC-006): если
`llmProvider`/`llmModel` пусты — всё работает по lmStudio* как прежде (100% обратная
совместимость, ноль действий оператора). Удаление lmStudio*-свойств — НЕ раньше следующего
релиза (отдельная задача; в этой фиче только deprecated-пометка в description). Расхождение
значений при одновременно настроенном пресете и lmStudio* — пресет приоритетен (резолв-цепочка § 2);
lmStudio* остаются ручным fallback.

**Rationale**: решение 5a владельца («старые lmStudio*-ключи остаются fallback»); Assumptions
спеки («разумный дефолт… удаление — не раньше следующего релиза»); FR-008/SC-006.

**Alternatives considered**: мигрировать значения lmStudio* в новый пресет автоматически —
отвергнуто: пресет = пара из DSH-списка, LM Studio-настройка может не совпадать ни с одним
пресетом; авто-миграция создала бы «скрытый выбор» против FR-009-духа.

---

## 7. UI: секция «LLM» в webvue3

**Decision**: новый компонент `webvue3/src/components/Properties/LlmSection.vue` — карточка в
пространстве страницы «Свойства» (PropertiesView.vue рендерит её рядом с PropertiesTable):
- статус фасада (доступен/недоступен + сообщение) — данные `GET /api/llm/providers`;
- два уровня выбора (решение 463 Q5): select провайдер → select моделей этого провайдера
  («Пресет DSH»); сохранение через существующий `POST /api/properties/setproperty`
  (`llmProvider`, `llmModel`) — штатный админский API (FR-010);
- ручной fallback (решение 463 Q3а): при недоступном фасаде — поля URL/модель/ключ
  (`lmStudioUrl/lmStudioModel/lmStudioApiKey`) с понятным сообщением, что выбор из списка
  недоступен;
- ключи не отображаются и не редактируются в режиме пресета (FR-004; `keyConfigured`-флаг
  из фасада — только «ключ установлен/нет»).

**Rationale**: FR-001/FR-007; прецедент строкового свойства-выбора (lyricsSearchEngine уже
редактируется штатной таблицей свойств); секция отдельным компонентом — не ломает
PropertiesTable (blast radius минимален).

**Alternatives considered**: отдельная view-страница «LLM» с роутом — отвергнуто: решение 463
Q1 «отдельная секция», штатный путь настроек — страница «Свойства»; новый роут = новая
навигация/права, не требуется спекой.

---

## 8. Тестирование и проверка

**Decision**: unit-тесты без сети/контейнеров:
- `karaoke-app/src/test/.../llm/LlmChatServiceTest.kt` — резолв-цепочка (пресет → фасад;
  lmStudio* fallback; «ничего не настроено» → ошибка), парсинг ответа фасада, отсутствие
  авто-переключения при сбое (инъекция фейкового транспорта/URL — паттерн существующих тестов
  `karaoke-app/src/test`);
- `llm-facade/test/*.test.js` (`node --test`) — парсинг cordis-структуры (фикстура YAML),
  адаптер anthropic (request/response конвертация), auth (401 при нет/неверный токен),
  keyConfigured без раскрытия значений;
- обязательная проверка Tier-2 (AGENTS.md): GRADLE_USER_HOME от корня репозитория,
  `./gradlew compileKotlin`, ktlintCheck, `npm run lint/build` в webvue3.
Интеграционная приёмка (фасад на хосте, парсинг через провайдеры, SC-001…SC-006) — ручная,
владельцем после установки юнита (implement-фаза контейнеры НЕ перезапускает).

**Rationale**: конституция § «Рабочий процесс»: CI-тестов нет, существующие интеграционные
тесты @Disabled — «проверка делается пользователем вручную или в production-like окружении»;
agent-mechanics: обязательная проверка после изменений.

**Alternatives considered**: тесты с живым фасадом в CI — отвергнуто (нет CI-зоны для
llm-facade, раннер на nsa-i9 не должен зависеть от хост-сервиса).