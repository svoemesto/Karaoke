# Tasks: Настраиваемый LLM-провайдер для работы с текстом песни (796-llm-provider-config)

**Input**: Design documents from `/specs/796-llm-provider-config/` — plan.md, spec.md (US1–US4),
research.md, data-model.md, contracts/, quickstart.md

**Prerequisites**: план принят лидом 2026-12-26; спека — контракт (FR/SC не меняются);
ветка `796-llm-provider-config`; трекер KARAOKE-467 (claimed).

**Tests**: включены явно — требование лида (ревью plan): unit-тесты резолв-цепочки
(`karaoke-app`) и тесты фасада (`node --test`) — отдельными задачами с чёткими проверками;
TDD там, где tasks требуют (тесты пишутся ДО реализации и сначала падают).

**Organization**: задачи сгруппированы по user stories (US1 P1 → US2 P2 → US3 P3 → US4 P4).

**Факты приёмки (проверены лидом по диску — включить как проверяемые пункты)**:
- SongEditorController работает через TextCorrectorAgent (`SongEditorController.kt:1179`
  fixSpelling/fixPunctuation; `LmStudioService` там только в комментарии `:1165`) — прямых
  изменений не требует;
- порт 8096 свободен на nsa-i9 (слушаются 4000/4001/4002/40001) — bind `172.18.0.1:8096` допустим;
- bridge-адрес `172.18.0.1/16` существует на хосте (интерфейс `br-1a4da22e080c` — docker-сеть
  Karaoke) — фасад достижим из контейнера.

---

## Phase 1: Setup (Shared Infrastructure)

**Purpose**: инициализация каталога фасада и фиксирующий коммит workflow

- [X] T001 Создать структуру каталога `llm-facade/` по plan.md: `package.json` (deps: `yaml`;
      scripts: `start` = `node server.js`, `test` = `node --test test/`), `.gitignore`
      (`node_modules/`, `config.yaml`), пустые файлы-заготовки `server.js`, `dsh-config.js`,
      `credentials.js`, `adapters/anthropic.js`, `test/`, systemd-юнит `llm-facade.service`
      (FR-011; прецедент `deploy/admin-ip-allowlist.service`: User=nsa, journald-лог,
      EnvironmentFile с токеном — путь /etc/llm-facade.env, установка владельцем по INSTALL.md)
- [X] T002 [P] Создать `llm-facade/config.example.yaml` — пример конфига БЕЗ секретов
      (bindAddress: 172.18.0.1, port: 8096, token: `<placeholder — владелец задаёт>`,
      dshConfigPath, credentialsPath, providerOverrides: minimax → protocol anthropic +
      baseURL `https://api.minimax.io/anthropic`; opencode-go → baseURL из каталога pi-ai —
      заполняется при приёмке) и `llm-facade/INSTALL.md` — чеклист установки владельца
      (прецедент `deploy/admin-ip-allowlist.service` / ADR local-0015): install юнита
      `llm-facade.service` (создан в T001) в `/etc/systemd/system/`, `npm install`,
      config.yaml файл 600 с токеном, проверка
      `GET /health` из контейнера; явный шаг приёмки: заполнение providerOverrides для
      opencode-go/minimax из каталога pi-ai (до этого — честный 501, НЕ молчный fallback)
- [X] T003 Первый коммит ветки с маркером workflow `[tracker-claim-467]`: фиксирует
      `specs/796-llm-provider-config/` (spec/plan/research/data-model/contracts/quickstart/tasks),
      правку `knowledge/domains/integration/domain.md` (глоссарий «Пресет DSH», уже в worktree)
      и скелет `llm-facade/` (T001/T002). Перед коммитом: `git status` + `git diff --stat`;
      секрет-проверка `git ls-files | grep -iE '\.env$|do\.env$|\.key$|\.pem$|\.p12$|\.pfx$'` → пусто

**Checkpoint**: Setup готов; foundational-задачи можно начинать параллельно

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: Properties, фасад и единый клиент — ДО всех user stories

**⚠️ CRITICAL**: ни одна user story не начинается пока фаза не завершена

### Tests (TDD — писать ДО реализации, сначала FAIL)

- [X] T004 [P] Unit-тесты резолв-цепочки (TDD): `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/llm/LlmChatServiceTest.kt`
      — сценарии: (1) `llmProvider`+`llmModel`+`llmFacadeUrl` заданы → запрос на фасад с
      `X-Facade-Token`/`X-Facade-Provider`; (2) пресет пуст + `lmStudioUrl` задан → прямой вызов;
      (3) ничего не задано → исключение «LLM не настроен»; (4) пресет задан, фасад/провайдер упал →
      исключение с диагностикой, БЕЗ авто-ретрая и БЕЗ скрытого переключения на lmStudio* (FR-009);
      (5) парсинг ответа фасада (`choices[0].message.content`); фейковый транспорт/URL — без сети
- [X] T005 [P] Тесты фасада (TDD): `llm-facade/test/dsh-config.test.js` — парсинг fixture
      cordis-структуры (research-462: 6 провайдеров, models[], apiKeyEnv — имена) →
      ProviderProfile[] (data-model § 1–2); битый YAML → ошибка parse; displayName пустой → key;
      `llm-facade/test/auth.test.js` — нет/неверный `X-Facade-Token` → 401, constant-time сверка;
      `llm-facade/test/credentials.test.js` — presence ref → `keyConfigured=true`, значение ключа
      НЕ сериализуется ни в одном ответе; `llm-facade/test/anthropic-adapter.test.js` —
      golden-фикстуры конвертации chat/completions → anthropic → обратно;
      `llm-facade/test/routing.test.js` — lmstudio/nsa-server → LiteLLM baseURL; unknown-протокол
      → 501; провайдер упал → 502; ключ отсутствует → 409/424; `stream=true` → 400

### Implementation

- [X] T006 Добавить 4 свойства в `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/KaraokeProperties.kt`
      (`listKaraokeProperties`, рядом с lmStudio*-блоком строки 2592–2619; паттерн
      lyricsSearchEngine :550–554): `llmProvider` (string, ""), `llmModel` (string, ""),
      `llmFacadeUrl` (string, ""), `llmFacadeToken` (string, секрет — BR-247: 600-файл, не БД;
      не отображается открыто в UI). Description — по contracts/backend-api.md § 1. В description
      `lmStudioUrl` добавить пометку «fallback до миграции» (без удаления свойств — FR-008)
- [X] T007 [P] Реализовать `llm-facade/dsh-config.js`: парсинг `~/.dsh/profiles/web/cordis.patch.yml`
      (пакет `yaml`, НЕ grep) — запись плагина `@deepseek-ai/dsh-llm-pi-ai`, секция `providers`;
      извлечение key/displayName/api/baseURL/apiKeyEnv (имя)/models[]/timeoutMs; stateless
      перечитывание на запрос (FR-013); providerOverrides из конфига фасада (protocol+baseURL для
      провайдеров без конфиг-значений); битый YAML → ошибка с диагнозом (edge case спеки)
- [X] T008 [P] Реализовать `llm-facade/credentials.js`: резолв ключей по `apiKeyEnv` из refs
      `~/.dsh/.credentials.yaml` и launch-environment (тот же механизм, что llm-pi-ai:
      research-465 § 1/§ 3); `keyConfigured` — только boolean-факт; значения ключей не покидают
      хост (ни в ответы, ни в логи); промах → loud fail `MISSING_CREDENTIAL`-паттерн (без
      подхватывания постороннего ambient-ключа)
- [X] T009 Реализовать `llm-facade/server.js` ядро: HTTP-сервис (bind из config: 172.18.0.1:8096 —
      факт приёмки лида: порт свободен, bridge-адрес существует); аутентификация
      `X-Facade-Token` constant-time → 401; `GET /models` (T007+T008 → ProviderProfile[]);
      `GET /health` (без токена); ошибки: 500 dsh_config_parse_error, 503 конфиг/credentials
      недоступен (диагностика в журнал фасада) — контракты/facade-api.md § 1, § 3
- [X] T010 Реализовать `llm-facade/adapters/anthropic.js`: конвертация OpenAI chat/completions →
      anthropic messages API и ответа → обратно (minimax, FR-005/решение 4a+Q1а); без адаптера/
      декларации для unknown-протокола — честный 501 «протокол не поддерживается»
- [X] T011 Реализовать `POST /v1/chat/completions` в `llm-facade/server.js`: заголовок
      `X-Facade-Provider` (route key); маршрутизация — openai-completions → прямой форвард на
      baseURL с Bearer-ключом; lmstudio/nsa-server → существующий LiteLLM-шлюз (baseURL из
      конфига: 127.0.0.1:4001 / llm.sm-karaoke.ru — FR-012, конфиг LiteLLM НЕ расширяется);
      anthropic → адаптер (T010); ошибки 400/401/404/409/424/501/502 — контракты/facade-api.md § 2;
      таймауты из конфига провайдера или дефолт фасада
- [X] T012 Обобщить `LmStudioService` → `LlmChatService`
      (`karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/services/LmStudioService.kt` →
      `services/LlmChatService.kt`): API `chat(systemPrompt, userText): String?` сохранён;
      резолв-цепочка на каждый вызов (research.md § 2, data-model § 7): пресет → фасад
      (`llmFacadeUrl` + `/v1/chat/completions`, заголовки `X-Facade-Token` из `llmFacadeToken`,
      `X-Facade-Provider: llmProvider`, тело — существующие DTO `LmStudioChatRequestDto`,
      `model = llmModel`); сбой → исключение с диагностикой, БЕЗ авто-ретрая/скрытого переключения
      (FR-009); иначе lmStudioUrl → прямая логика (FR-008); иначе → исключение «LLM не настроен»;
      KDoc + `@see knowledge/product/features/llm-provider-config.md` (Constitution VI/FR-006);
      DTO-именование (решение лида 2026-12-26): ПЕРЕИСПОЛЬЗОВАТЬ существующие имена
      `LmStudioChatRequestDto`/`LmStudioMessageDto`/`LmStudioChatResponseDto`/
      `LmStudioChoiceDto`/`LmStudioChoiceMessageDto` — минимальный diff, переименование DTO НЕ
      требуется (переименовывается только сам клиент: LmStudioService → LlmChatService)
- [X] T013 Обновить импорты потребителей (логика НЕ меняется):
      `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/llm/ScraperAgent.kt:49` и
      `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/llm/TextCorrectorAgent.kt:98,100` →
      `LlmChatService.chat`; `SongEditorController.kt` — без изменений (работает через
      TextCorrectorAgent, :1179 — факт приёмки лида); обновить KDoc-ссылки на LmStudioService
- [X] T014 Проверить тесты: `./gradlew :karaoke-app:test --tests '*LlmChatService*'` — T004
      сначала падали, после T012 зелёные; `cd llm-facade && npm test` — T005 сначала падали,
      после T007–T011 зелёные
- [ ] T014a **ДОПОЛНИТЕЛЬНЫЙ гейт лида (решение 2026-12-26)**: по завершении T014 (прогон
      тестов зелёный) — send_message лиду «FOUNDATIONAL готов» + суть (что реализовано,
      результаты тестов); ЖДИ ревью лида по коду фасада и LlmChatService. Только после гейта
      начинай US1 (T015+). MVP-гейт после US1 остаётся

**Checkpoint**: Foundation ready — Properties, фасад и единый клиент готовы; user stories
можно начинать параллельно (только после гейта T014a)

---

## Phase 3: User Story 1 — Оператор выбирает провайдер/модель в админке (Priority: P1) 🎯 MVP

**Goal**: секция «LLM» с выбором «Пресет DSH» из живого списка DSH; сохранение через штатный
админский API; парсинг идёт через выбранный провайдер без перезапуска (FR-001…FR-004, FR-010, FR-013)

**Independent Test**: выбрать любой пресет в админке, запустить парсинг контрольной страницы —
результат приходит через выбранный провайдер; проверяется без остальных историй (spec.md US1)

### Implementation

- [X] T015 [P] [US1] Эндпоинт `GET /api/llm/providers` в
      `karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/controllers/ApiController.kt`
      (рядом с `/api/properties/*`, ~строка 6894): запрос к фасаду (`llmFacadeUrl` + `/models`,
      заголовок `X-Facade-Token` из `llmFacadeToken`, таймаут 5000 мс); ответ — форма
      contracts/backend-api.md § 2 (`facade.available/providers/error`, `current`,
      `fallbackConfigured`); всегда 200 (недоступность фасада — штатный fallback-сценарий);
      stateless, БЕЗ кеша (FR-013); диагностика недоступности — в журнал бэкенда (SC-005);
      значения ключей не возвращаются (FR-004/SC-003); KDoc + `@see` per-feature документ
- [X] T016 [P] [US1] Компонент `webvue3/src/components/Properties/LlmSection.vue`: статус фасада
      (доступен/недоступен + сообщение); два уровня выбора (решение 463 Q5): select «Провайдер»
      (displayName или key) → select «Модель» (models[].id, подпись name); предупреждение при
      `keyConfigured=false` («ключ провайдера не настроен в DSH», выбор не блокируется);
      данные — `GET /api/llm/providers` при загрузке + кнопка «Обновить список»; сохранение —
      `POST /api/properties/setproperty` (`llmProvider`, `llmModel`) — штатный API (FR-010);
      ошибки сохранения — штатные сообщения с явной причиной (BR-245-паттерн); ключи не
      отображаются; `llmFacadeToken` — только факт «задан/не задан» (contracts/ui-contract.md)
- [X] T017 [US1] Подключить `LlmSection.vue` в `webvue3/src/views/PropertiesView.vue` (карточка
      рядом с `PropertiesTable` — решение 463 Q1, отдельный роут НЕ создаётся)

**Checkpoint**: US1 функциональна и тестируема независимо (MVP)

---

## Phase 4: User Story 2 — Все LLM-потребители на одной настройке (Priority: P2)

**Goal**: одна настройка обслуживает парсинг, коррекцию текста и AI-редактор (FR-003, решение 3a)

**Independent Test**: сменить пресет — все три потребителя (ScraperAgent, TextCorrectorAgent,
SongEditorController) меняют провайдера/модель одновременно (spec.md US2)

### Tests

- [X] T018 [P] [US2] Unit-тест единства настройки:
      `karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/llm/LlmChatServiceConsumersTest.kt` —
      при смене `llmProvider`/`llmModel` вызовы ScraperAgent.extractLyrics,
      TextCorrectorAgent.fixSpelling/fixPunctuation и путь SongEditorController (:1179) резолвятся
      в ОДИН и тот же фасад-таргет (фейковый транспорт); per-consumer настройки отсутствуют
      (решение 3a — вне scope)

### Implementation

- [X] T019 [US2] Проверка/доводка: потребители уже вызывают единый `LlmChatService` (T013);
      если всплывает расхождение (например, `llm/Tools.kt` или иные прямые обращения к
      `LmStudioService`/properties) — перевести на единый клиент; grep-подтверждение:
      `grep -rn "LmStudioService" karaoke-app/src/main/kotlin/` → только переименованные ссылки/KDoc

**Checkpoint**: US1 и US2 функциональны независимо

---

## Phase 5: User Story 3 — Fallback: ручной ввод при недоступности фасада (Priority: P3)

**Goal**: при недоступном фасаде — ручной ввод URL/модели/ключа; lmStudio* работают как
fallback до миграции (FR-007, FR-008, SC-005, SC-006, решения 463 Q3а, 5a)

**Independent Test**: отключить фасад — секция «LLM» даёт ручной ввод; парсинг работает по
ручным настройкам; при возврате фасада — снова список (spec.md US3)

### Implementation

- [X] T020 [P] [US3] UI ручной fallback в `webvue3/src/components/Properties/LlmSection.vue`:
      при `facade.available=false` — поля «URL провайдера» (`lmStudioUrl`), «Модель»
      (`lmStudioModel`), «Ключ» (`lmStudioApiKey`) + понятное сообщение «выбор из списка
      недоступен» (US3 AC1); редактирование через тот же `/api/properties/setproperty`;
      блок виден и при доступном фасаде (как отдельная секция ручных настроек)
- [X] T021 [US3] Резолв-семантика fallback в `LlmChatService` (T012 уже покрывает цепочку):
      пресет пуст + lmStudioUrl задан → прямой вызов; пресет задан + фасад упал → ошибка с
      диагностикой, БЕЗ переключения на lmStudio* (FR-009 — ручной fallback это сценарий
      неотстроенного пресета, не скрытое переключение); ничего не задано → «LLM не настроен»;
      Unit-тесты — T004 сценарии (2)/(3)/(4)
- [X] T022 [US3] Обратная совместимость (SC-006): установка «до фичи» (только lmStudio*) —
      парсинг работает без действий оператора; проверка: unit-тест T004(2) + ручная приёмка
      владельцем (quickstart сценарий 5.5); lmStudio*-свойства НЕ удалены, в description —
      пометка fallback (T006)

**Checkpoint**: все user stories функциональны независимо

---

## Phase 6: User Story 4 — Список всегда актуален (Priority: P4)

**Goal**: список берётся из DSH-конфига наживую; изменение конфига видно без перезапуска и
без таймеров (FR-002, FR-013, US4, решение 466 Q3а)

**Independent Test**: изменить DSH-конфиг (добавить модель) — список в админке обновляется на
следующий запрос (spec.md US4)

### Implementation

- [X] T023 [P] [US4] Кнопка «Обновить список» в `LlmSection.vue` (T016): повторный запрос
      `GET /api/llm/providers`; бэкенд — stateless без кеша (T015; grep-подтверждение отсутствия
      кеша в эндпоинте); фасад перечитывает cordis.patch.yml на каждый запрос (T007 — факт:
      stateless, гонок нет — edge case спеки)

**Checkpoint**: US1–US4 функциональны независимо

---

## Phase 7: Polish & Cross-Cutting Concerns

- [ ] T024 [P] Per-feature документ `knowledge/product/features/llm-provider-config.md`
      (FR-009/R-32, Constitution VI): описание фичи, «Пресет DSH», резолв-цепочка, фасад,
      fallback; KDoc публичных API (`LlmChatService`, `/api/llm/providers`, эндпоинты фасада) —
      `@see` на этот документ (CI-гейт FR-006)
- [ ] T025 [P] Knowledge SSoT-обновления: `knowledge/domains/integration/domain.md` (глоссарий
      «Пресет DSH» — уже в worktree; добавить строки LlmChatService/фасад по
      `.ssot-map.yml`-impact); `knowledge/domains/integration/components/external-api-clients.md`
      (каталог клиентов: LmStudioService → LlmChatService, фасад); прогнать
      `tools/check-ssot-impact.py` и `tools/check-knowledge-structure.sh`
- [ ] T026 [P] Обязательная проверка Tier-2 (AGENTS.md Pass 239+245), от корня репозитория:
      `export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")/.gradle}"`;
      `./gradlew :karaoke-app:compileKotlin :karaoke-web:compileKotlin --parallel`;
      `./gradlew :karaoke-web:ktlintCheck`; `cd webvue3 && npm run lint && npm run build && cd ..`;
      `cd llm-facade && npm test && cd ..`; секреты:
      `git ls-files | grep -iE '\.env$|do\.env$|\.key$|\.pem$|\.p12$|\.pfx$'` → пусто
- [ ] T027 Финальные коммиты ветки `796-llm-provider-config` (НИКОГДА master): по логическим
      группам, сообщения на русском, стиль `area: краткое описание`; перед каждым —
      `git status` + `git diff --stat` + секрет-проверка; НЕ пушить PR и НЕ мержить (merge —
      только `tools/merge-pr.sh` после зелёного CI и по решению лида/владельца)
- [ ] T028 quickstart.md — прогон сценариев 1–3 (unit-тесты, локальный фасад на хосте,
      прокси-вызов) без контейнер-перезапусков; сценарии 4–6 (живая приёмка: админка, парсинг
      через 6 провайдеров, ручной fallback, установка юнита) — зафиксировать как шаги приёмки
      владельца с фактами лида (порт 8096 свободен; bridge 172.18.0.1 существует;
      providerOverrides opencode-go/minimax — шаг приёмки до честного 501)

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: T001 → T002 (parallel-safe), T003 после T001/T002 — starts immediately
- **Foundational (Phase 2)**: BLOCKS all user stories. T004/T005 (тесты, TDD) → сначала падают;
  T006 [parallel with facade]; T007/T008 [P] → T009 (зависит от T007+T008) → T011 (зависит от
  T009+T010); T012 (зависит от T006) → T013 → T014 (прогон тестов)
- **User Stories (Phase 3–6)**: все зависят от завершения Phase 2; US1 (P1) → US2 (P2) →
  US3 (P3) → US4 (P4) последовательно по приоритету (один исполнитель — этот субагент)
- **Polish (Phase 7)**: после всех story-фаз; T024/T025/T026 [P] параллельны между собой,
  T027/T028 — после

### User Story Dependencies

- **US1 (P1)**: после Foundational; не зависит от других stories
- **US2 (P2)**: после Foundational; интегрируется с US1 (единый клиент уже в T012/T013),
  тестируется независимо (T018)
- **US3 (P3)**: после Foundational; UI-часть зависит от T016 (LlmSection), резолв — от T012;
  тестируется независимо
- **US4 (P4)**: после Foundational; зависит от T015/T016 (эндпоинт+секция)

### Within Each User Story

- Тесты (T004/T005/T018) пишутся ДО реализации и сначала падают (TDD — требование лида)
- Models/properties → services → endpoints → UI → интеграция
- Story завершена до перехода к следующему приоритету

### Parallel Opportunities

- T001/T002 — параллельны (разные файлы)
- T004 и T005 — параллельны (разные тест-наборы: Kotlin vs node)
- T007/T008 — параллельны (разные модули фасада)
- T015 (backend) и T016 (UI) — параллельны (разные системы)
- T024/T025/T026 — параллельны (доки vs проверки)

---

## Parallel Example: User Story 1

```bash
# После Foundational — backend и UI одновременно:
Task: "GET /api/llm/providers в ApiController.kt"            # T015
Task: "LlmSection.vue (select провайдер→модель + статус)"   # T016
# затем подключение (T017) и independent test US1
```

---

## Implementation Strategy

### MVP First (User Story 1 Only)

1. Phase 1 Setup → 2. Phase 2 Foundational (CRITICAL) → **гейт T014a «FOUNDATIONAL готов»**
   (ревью лида по коду фасада и LlmChatService)
3. Phase 3 US1 → 4. **STOP and VALIDATE**: unit-тесты T014 зелёные; ручная приёмка выбора
   пресета владельцем → 5. доклад лиду — MVP-гейт перед US2+

### Incremental Delivery

1. Setup + Foundational → Properties, фасад, единый клиент
2. US1 (MVP) → тест независимо → гейт лиду
3. US2 → гейт лиду; 4. US3 → гейт лиду; 5. US4 → гейт лиду
6. Polish (доки, SSoT, Tier-2 проверки, коммиты) → гейт «IMPLEMENT готов» → report.md

---

## Notes

- [P] = разные файлы, без зависимостей от незавершённых задач
- [Story] = traceability к US из spec.md
- спека (FR/SC) НЕ меняется; если tasks-исполнение выявит необходимость правки FR/SC — СТОП и
  доклад лиду (NON-NEGOTIABLE)
- контейнеры Karaoke НЕ перезапускаются/не пересоздаются в implement-фазе (Hard Gate + Pass 380);
  живая приёмка — владельцем по quickstart
- секреты: токены/ключи только в конфигах на хосте (файл 600); в репозитории — config.example.yaml
  без секретов; pre-commit секрет-проверка обязательна (T003/T026/T027)
- коммиты — только в ветку `796-llm-provider-config`; merge — только `tools/merge-pr.sh` после
  зелёного CI и по решению лида/владельца