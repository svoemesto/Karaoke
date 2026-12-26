# Контракт backend: /api/llm/providers + свойства Karaoke

**Место**: `karaoke-app/.../controllers/ApiController.kt`, рядом с `/api/properties/*`
(строки ~6894–7021 — существующие эндпоинты настроек). Штатный механизм хранения —
`KaraokeProperties` (FR-010; BR-244…249: типизация, секрет — файл 600, не БД, BR-247).

## 1. Новые свойства (listKaraokeProperties, паттерн lyricsSearchEngine — KaraokeProperties.kt:550–554)

| Key | Тип | Default | Description (для UI) |
|---|---|---|---|
| `llmProvider` | string | `""` | Route key провайдера DSH («Пресет DSH»); пусто = пресет не выбран, работает fallback lmStudio* |
| `llmModel` | string | `""` | id модели провайдера; пусто = пресет не выбран |
| `llmFacadeUrl` | string | `""` | Базовый URL хост-фасада (bridge-адрес, например `http://172.18.0.1:8096`); пусто → пресет недоступен |
| `llmFacadeToken` | string (секрет) | `""` | Shared secret `X-Facade-Token` (BR-247: 600-файл, не БД; не отображается открыто в UI) |

Свойства редактируются через существующий `POST /api/properties/setproperty` /
`/api/properties/getproperty` (FR-010) — новых CRUD-эндпоинтов не требуется.
Резолв-цепочка (research.md § 2) — на границе использования (единый клиент), НЕ в контроллере.

## 2. `GET /api/llm/providers`

Ответ `200 OK` (всегда 200 — недоступность фасада это штатный сценарий fallback, не ошибка API):

```json
{
  "facade": {
    "available": true,
    "providers": [ /* ProviderProfile[] — форма контракта фасада (contracts/facade-api.md § 1) */ ],
    "error": null
  },
  "current": { "llmProvider": "…", "llmModel": "…" },
  "fallbackConfigured": true   // lmStudioUrl непустой — ручной fallback доступен
}
```

При недоступности фасада (сеть/таймаут/битый конфиг):

```json
{
  "facade": { "available": false, "providers": [], "error": "фасад недоступен: <диагностика>" },
  "current": { "llmProvider": "", "llmModel": "" },
  "fallbackConfigured": true
}
```

**Правила**:
- Бэкенд ходит на фасад с `X-Facade-Token` из свойства `llmFacadeToken` и
  `X-Facade-Provider` не использует (только список);
- таймаут запроса к фасаду — короткий (дефолт 5000 мс), чтобы админка не висела;
- `current` и `fallbackConfigured` — без значений ключей (FR-004/SC-003);
- эндпоинт stateless: список фасада запрашивается наживую (FR-013); кеш бэкендом НЕ вводится;
- диагностика недоступности — в журнал бэкенда (SC-005: инциденты диагностируемы).

**Ошибки**: не-200 не возвращается по штатным сценариям; 5xx — только внутренняя ошибка
контроллера (аномалия), с текстом причины (паттерн BR-245/BR-249: явная причина, не тихий no-op).

## 3. Потребители (единый клиент — FR-003/решение 3a)

`LlmChatService` (обобщение `LmStudioService`, research.md § 2) — точка резолва на каждый вызов:

1. `llmProvider`+`llmModel`+`llmFacadeUrl` непусты → фасад `POST /v1/chat/completions`
   (заголовки `X-Facade-Token`, `X-Facade-Provider`); сбой → исключение с диагностикой,
   БЕЗ авто-ретрая/скрытого переключения (FR-009);
2. иначе `lmStudioUrl` непустой → прямой вызов (существующая логика; FR-008/SC-006);
3. иначе → исключение «LLM не настроен» → ошибка задания очереди (Pass 380).

Потребители (`ScraperAgent`, `TextCorrectorAgent` → `SongEditorController`) вызывают только
`LlmChatService.chat(systemPrompt, userText)` — их логика не меняется.

## 4. KDoc/документация (Constitution VI / FR-006, R-32)

- Публичные эндпоинты и клиент — KDoc с `@see knowledge/product/features/llm-provider-config.md`;
- per-feature документ создаётся в том же PR (FR-009).