# Quickstart: проверка фичи 796-llm-provider-config

Гид по запускаемым сценариям проверки (не implementation-details — они в tasks.md).
Контракты: [facade-api.md](./contracts/facade-api.md), [backend-api.md](./contracts/backend-api.md),
[ui-contract.md](./contracts/ui-contract.md); сущности — [data-model.md](./data-model.md).

**Ограничение фазы**: implement-фаза НЕ перезапускает/не пересоздаёт контейнеры Karaoke
(Hard Gate AGENTS.md + Pass 380). Интеграционная приёмка на живом фасаде и в админке —
ручное действие владельца после установки systemd-юнита по чеклисту `llm-facade/INSTALL.md`.

## Предварительные требования

- Хост nsa-i9, пользователь nsa (фасад читает `~/.dsh/profiles/web/cordis.patch.yml` и
  `~/.dsh/.credentials.yaml` — только чтение refs, значения ключей не копируются);
- Node.js 22 на хосте (прецедент: DSH работает на нём);
- Репозиторий Karaoke, ветка `796-llm-provider-config`;
- GRADLE_USER_HOME от корня репозитория (AGENTS.md Tier-2).

## Сценарий 1 — unit-проверки (без сети и контейнеров)

```bash
# Backend: компиляция + линтер + unit-тесты резолв-цепочки
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$(dirname "$(git rev-parse --path-format=absolute --git-common-dir)")/.gradle}"
./gradlew :karaoke-app:compileKotlin :karaoke-web:compileKotlin --parallel
./gradlew :karaoke-web:ktlintCheck
./gradlew :karaoke-app:test --tests '*LlmChatService*'

# Фасад: тесты парсинга/адаптера/auth (node --test, фикстуры YAML — без живого DSH)
cd llm-facade && npm install && npm test

# UI: линтер и сборка
cd webvue3 && npm run lint && npm run build && cd ..
```

Ожидаемый результат: компиляция и линтеры зелёные; тесты резолв-цепочки (пресет→фасад,
lmStudio* fallback, «ничего не настроено»→ошибка, отсутствие авто-переключения при сбое)
и тесты фасада (парсинг, адаптер anthropic, 401, keyConfigured без раскрытия значений) — зелёные.

## Сценарий 2 — фасад локально на хосте (до установки юнита)

```bash
cd llm-facade
cp config.example.yaml config.yaml   # владелец заполняет token/bind/overrides (файл 600)
node server.js                       # локальный запуск для отладки
# Проверка списка (порт из config.yaml):
curl -s -H "X-Facade-Token: <token>" http://127.0.0.1:8096/models | python3 -m json.tool
```

Ожидаемый результат: `providers[]` совпадает с DSH-конфиг (6 провайдеров, модели);
`keyConfigured` — булевы факты; значения ключей отсутствуют в ответе (SC-003/FR-004).
Без токена / с неверным токеном → 401.

## Сценарий 3 — прокси-вызов через фасад

```bash
curl -s -X POST http://127.0.0.1:8096/v1/chat/completions \
  -H "X-Facade-Token: <token>" -H "X-Facade-Provider: lmstudio" \
  -H 'Content-Type: application/json' \
  -d '{"model":"<strata-model-id>","messages":[{"role":"user","content":"привет"}],"stream":false}'
```

Ожидаемый результат: OpenAI-форма ответа (`choices[0].message.content`) через LiteLLM-бэкенд
(FR-012). Для minimax — тот же запрос с `X-Facade-Provider: minimax` проходит адаптер
anthropic (FR-005). Для провайдера без адаптера/декларации — честный 501.

## Сценарий 4 — backend: эндпоинт списка

После сборки/запуска karaoke-app (админ-машина, штатный контейнер — БЕЗ пересоздания):

```bash
curl -s http://localhost:7906/api/llm/providers | python3 -m json.tool
```

Ожидаемый результат: `facade.available=true` + providers (при настроенных `llmFacadeUrl`/
`llmFacadeToken`); при недоступном фасаде — `available=false` + диагностика (US3/SC-005).
Свойства `llmProvider`/`llmModel` редактируются штатно:
`POST /api/properties/setproperty` (FR-010).

## Сценарий 5 — админка (ручная приёмка владельцем)

1. Открыть админку → страница «Свойства» → секция «LLM»: список провайдеров/моделей
   совпадает с DSH (SC-004, US4: изменение DSH-конфига видно после «Обновить список»).
2. Выбрать провайдера → модель → сохранить; запустить парсинг контрольной страницы текста
   песни → результат приходит через выбранный провайдер (SC-001, SC-002, US1).
3. Сменить пресет → коррекция текста (SubsEdit) и парсинг используют новый пресет
   (US2/SC-001, FR-003).
4. Остановить фасад (владелец) → секция «LLM» показывает недоступность + ручной fallback;
   парсинг по ручным настройкам работает; отказ провайдера → ошибка задания в очереди,
   без авто-ретрая и скрытого переключения (US3, FR-007/FR-009, SC-005).
5. Установка, только с lmStudio*-настройками (имитация «до фичи») → парсинг продолжает
   работать на LM Studio без действий оператора (SC-006, FR-008).

## Сценарий 6 — установка фасада как systemd-сервис (владелец, чеклист INSTALL.md)

Прецедент: `deploy/admin-ip-allowlist.{service,timer}` / ADR local-0015. Агент пишет код и
юнит; установка (`sudo cp llm-facade.service /etc/systemd/system/`, `systemctl daemon-reload`,
`systemctl enable --now llm-facade`) и заполнение конфига с токеном — действие владельца.
Bind — на bridge-адрес docker-сети `karaokenet` (172.18.0.1), порт 8096 (проверить свободу);
проверка из контейнера: `docker exec karaoke-app curl -s -H "X-Facade-Token: …" http://172.18.0.1:8096/health`.

## Критерии приёмки (сводка SC)

| SC | Проверка | Сценарий |
|---|---|---|
| SC-001 | смена провайдера в админке < 2 мин, без перезапуска | 5.2 |
| SC-002 | парсинг через каждого из 6 провайдеров (минimax/opencode-go — через адаптер/декларацию фасада) | 3, 5.2 |
| SC-003 | ключи не дублируются в Karaoke (кроме ручного fallback) | 2, 5.1 |
| SC-004 | список = DSH-конфиг сразу после изменения | 5.1 |
| SC-005 | отказ фасада/провайдера диагностируем (журнал + UI) | 5.4 |
| SC-006 | старые установки (lmStudio*) продолжают парсить после апгрейда | 5.5 |
## Факты приёмки владельца (зафиксированы агентом 2026-12-26)

Действия ниже — приёмка владельца после merge (контейнеры и прод агентом НЕ тронуты):

1. **Порт 8096 свободен** — проверено на админ-машине (`ss -tlnp`, 0 хитов на :8096).
2. **Bridge-адрес 172.18.0.1 существует** (docker-сеть `karaokenet`) — контейнеры Karaoke
   достучатся до фасада на этом адресе; bind фасада — именно он, не 127.0.0.1.
3. **providerOverrides opencode-go/minimax** — до честного 501: если провайдер не имеет
   декларацию протокола в конфиге DSH, фасад отдаёт 501 `protocol_not_supported`; заполнение
   overrides/декларации в конфиге фасада — шаг приёмки владельца (INSTALL.md).
4. **Anthropic-путь minimax** — точный путь эндпоинта `${baseURL}/v1/messages`
   (x-api-key/anthropic-version) проверить при живой приёмке (INSTALL.md, шаг приёмки).
5. **Перезапуск контейнера karaoke-app после merge** — согласие владельца + Pass 380
   (сначала остановить очередь заданий, дождаться активных WORKING/CREATING, только потом
   `deploy/do.sh start_app`).
