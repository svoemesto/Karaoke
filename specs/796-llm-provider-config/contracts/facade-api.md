# Контракт фасада (llm-facade): HTTP API хост-сервиса

**Назначение**: тонкий OpenAI-compatible фасад на хосте nsa-i9 (systemd, от имени nsa).
Источник списка — `~/.dsh/profiles/web/cordis.patch.yml` (наживую, на каждый запрос — FR-002/FR-013).
Ключи резолвятся по `apiKeyEnv` из `~/.dsh/.credentials.yaml`/env; значения наружу НЕ отдаются.

**Аутентификация (FR-006, решение 466 Q2а)**: заголовок `X-Facade-Token` на каждом запросе;
сверка constant-time с токеном из конфига фасада (файл 600 на хосте). Нет/неверный → `401`.

**Bind**: адрес из конфига (по умолчанию bridge-шлюз docker-сети `karaokenet` — 172.18.0.1;
127.0.0.1 хоста контейнеру недостижим — research-462), порт configurable (дефолт 8096).
Firewall/nginx-поверхность НЕ расширяется (решение 2а тикета 466).

---

## 1. `GET /models`

Заголовки запроса: `X-Facade-Token: <secret>`.

Ответ `200 OK`, `Content-Type: application/json`:

```json
{
  "providers": [
    {
      "key": "nafanya",
      "displayName": "nafanya",
      "protocol": "openai-completions",
      "baseURL": "https://stunnel.technokad.ru/v1",
      "keyConfigured": true,
      "models": [
        { "id": "Qwen3.8-27B", "name": "…", "contextWindow": 32768, "maxTokens": 8192, "input": ["text"] }
      ]
    }
  ]
}
```

Поля (см. data-model.md § 1–2): `key`, `displayName` (пустой → `key`), `protocol`
(`openai-completions` | `anthropic` | `unknown`), `baseURL`, `keyConfigured` (boolean — только
факт «ключ установлен», значение НЕ раскрывается), `models[]`.

**Ошибки**:
- `401` — нет/неверный токен;
- `500` — DSH-конфиг не парсится (битый YAML): тело `{ "error": "dsh_config_parse_error", "detail": "…" }`
  (edge case спеки: админка показывает сообщение + ручной fallback; пайплайн не ломается);
- `503` — путь к конфигу/credentials недоступен (диагностика в журнале фасада).

**Гарантии**: stateless — конфиг перечитывается на каждый запрос; одновременное изменение
DSH-конфига и запрос списка не порождает гонок (US4, edge case спеки).

---

## 2. `POST /v1/chat/completions`

Заголовки запроса:
- `X-Facade-Token: <secret>` — аутентификация;
- `X-Facade-Provider: <providerKey>` — route key провайдера из `GET /models`
  (OpenAI-совместимое тело не содержит поля провайдера, поэтому провайдер передаётся заголовком;
  альтернатива «provider:model в поле model» отвернута — ломает OpenAI-совместимость тела).

Тело — стандартный OpenAI chat/completions (переиспользуются существующие DTO
`LmStudioChatRequestDto`: `model`, `messages[]`, `temperature`, `stream=false`):

```json
{
  "model": "Qwen3.8-27B",
  "messages": [ { "role": "system", "content": "…" }, { "role": "user", "content": "…" } ],
  "temperature": 0.1,
  "stream": false
}
```

Ответ `200 OK` — форма OpenAI chat/completions (`choices[0].message.content`; DTO
`LmStudioChatResponseDto` переиспользуется клиентом Karaoke).

**Маршрутизация (FR-005/FR-012, решения 4a/Q1а)**:
- `openai-completions` → прямой форвард на `baseURL` провайдера с Bearer-ключом,
  резолвленным по `apiKeyEnv`;
- `lmstudio`/`nsa-server` → бэкенд уже LiteLLM-шлюз (их `baseURL` из конфига указывают на
  model-manager `127.0.0.1:4001/v1` / `https://llm.sm-karaoke.ru/v1`; фасад на хосте достижим
  до обоих; конфиг LiteLLM НЕ расширяется);
- `anthropic` (minimax) → адаптер: конвертация запроса в anthropic messages API, ответа —
  обратно в OpenAI-форму;
- `unknown` (нет protocol/baseURL в конфиге и нет overrides) → `501` «протокол не поддерживается»
  (честная ошибка, edge case спеки).

**Ошибки**:
- `400` — неизвестный `X-Facade-Provider` или модель не входит в список провайдера;
  битое тело запроса;
- `401` — нет/неверный токен;
- `404` — провайдер/модель не найдены;
- `409`/`424` — ключ провайдера отсутствует в DSH-credentials (ошибка с указанием провайдера;
  edge case спеки: ручной fallback доступен);
- `501` — протокол не поддерживается (нет адаптера/декларации);
- `502` — провайдер недоступен в момент запроса (тело `{ "error": "provider_unavailable",
  "provider": "<key>", "detail": "…" }`). Клиент Karaoke превращает это в исключение пайплайна
  БЕЗ авто-ретрая и скрытого переключения (FR-009).

**Гарантии**: значения ключей не попадают ни в ответы, ни в логи фасада (паттерн llm-pi-ai:
loud fail, секреты не в текстах ошибок — research-465 § 1); таймауты — из конфига провайдера
или дефолт фасада; `stream=true` в scope фичи не используется (клиент Karaoke шлёт
`stream=false`), фасад отвечает `400` на `stream=true` (честная граница).

---

## 3. Служебные эндпоинты

- `GET /health` — без токена (только для мониторинга/приёмки): `200 { "status": "ok" }`.
  Не раскрывает провайдеров и ключей.

## 4. Контрактное тестирование (node --test, без сети)

- парсинг fixture-конфига (структура cordis.patch.yml из research-462) → ProviderProfile[];
- битый YAML → ошибка parse;
- auth: нет/неверный токен → 401;
- адаптер anthropic: конвертация request/response (golden-фикстуры);
- `keyConfigured`: наличие ref → true; значение ключа не сериализуется ни в одном ответе;
- маршрутизация lmstudio/nsa-server → LiteLLM baseURL; unknown → 501.