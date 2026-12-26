# KARAOKE-467 — Report: Настраиваемый LLM-провайдер («Пресет DSH» через хост-фасад)

> **Branch**: `796-llm-provider-config` → **PR**: (не создан — merge только через `tools/merge-pr.sh` после слова лида/владельца) → **Plane**: `KARAOKE-467`
> **Date**: 2026-12-26
> **Author**: speckit-driver (subagent «lead»)
> **Спека**: `specs/796-llm-provider-config/` (spec.md FR-001…FR-013, SC-001…SC-006; решения владельца KARAOKE-463/466)

## Summary

Админ выбирает пару «провайдер + модель» (**«Пресет DSH»**) из уже настроенного DSH-стека
админ-машины. LLM-запросы (парсинг, AI-коррекция, AI-редактор) идут через **хост-фасад
DSH-провайдеров** (`llm-facade/`, Node.js), который берёт baseURL и ключи из DSH-конфига —
в Karaoke ключи **не дублируются** (FR-004/SC-003). Если пресет не выбран — работает
fallback `lmStudio*` (FR-008/SC-006). Отказ настроенного пресета — ошибка с диагностикой
**без авто-ретрая и скрытого переключения** (FR-009).

## Pipeline

| Stage | Status |
|---|---|
| 1. `/speckit-specify` | ✅ spec.md (FR/SC), checklist requirements |
| 2. `/speckit-plan` | ✅ plan + research + data-model + quickstart + contracts |
| 3. `/speckit-tasks` | ✅ 28 задач (T001–T028), 7 фаз |
| 4. `/speckit-analyze` | ✅ гейт пройден: **5 находок, 0 CRITICAL** (I1/I2/I3 — см. ниже) |
| 5. `/speckit-implement` | ✅ **28/28 задач** завершены, гейты US1–US4 + Polish пройдены |

## Code changes

| Файл | Изменение |
|---|---|
| `karaoke-app/.../services/LlmChatService.kt` | **NEW/переименован** из `LmStudioService` — единый LLM-клиент: резолв-цепочка (пресет→фасад; иначе lmStudio* прямой; иначе «не настроен»), seam `transportOverride` для офлайн-тестов, DTO-имена переиспользованы |
| `karaoke-app/.../controllers/ApiController.kt` | `GET /api/llm/providers` (~:6912) — stateless-список фасада, всегда 200, `facade.available/providers/error` + `current` + `fallbackConfigured`, ключи не отдаются, сбой→журнал (SC-005) |
| `karaoke-app/.../KaraokeProperties.kt` | свойства `llmProvider`/`llmModel`/`llmFacadeUrl`/`llmFacadeToken` (секрет BR-247); `lmStudio*` сохранены с fallback-пометкой (SC-006) |
| `karaoke-app/src/test/.../LlmChatServiceTest.kt` | 8 тестов резолв-цепочки (сценарии T004 (1)–(4)) |
| `karaoke-app/src/test/.../LlmChatServiceConsumersTest.kt` | **NEW** — 3 теста единства настройки (T018) + FR-009 без переключения (T021) |
| `webvue3/src/components/Properties/LlmSection.vue` | **NEW** — секция «LLM»: статус фасада, двухуровневый выбор, `keyConfigured`-предупреждение, «Обновить список», ручной fallback, индикатор fallback (только при пустом пресете) |
| `webvue3/src/views/PropertiesView.vue` | `<LlmSection />` рядом с PropertiesTable (решение 463 Q1, роут не создан) |
| `llm-facade/` (server.js, dsh-config.js, credentials.js, adapters/anthropic.js, INSTALL.md, llm-facade.service) | хост-фасад: `/health`, `/models` (live-чтение cordis, keyConfigured-флаги), `/v1/chat/completions` (openai-форвард + anthropic-адаптер, 501 при неизвестном протоколе), systemd-юнит |
| `knowledge/product/features/llm-provider-config.md` | **NEW** — per-feature документ (Constitution VI FR-009/R-32) |
| `knowledge/domains/integration/components/external-api-clients.md`, `domain.md`, `knowledge/system/utilities.md`, `archive/docs/features/llm-lyrics-search.md` | SSoT: глоссарий «Пресет DSH» + ссылки на `LlmChatService` (переименован из `LmStudioService`) |

## Tests

- **LlmChatServiceTest**: 8/8 PASS (резолв-цепочка, сценарии (1)–(4)).
- **LlmChatServiceConsumersTest**: 3/3 PASS (единство настройки всех потребителей; FR-009 — пресет + упавший фасад → ошибка без переключения на lmStudio*).
- **llm-facade `npm test`**: 31/31 PASS.
- **webvue3**: lint 0 ошибок, build ✓, format:check ✓.

## Tier-2 обязательная проверка (AGENTS.md Pass 239+245) — ЦЕЛИКОМ зелёная

`GRADLE_USER_HOME` от корня репозитория (Pass 372):

| Проверка | Результат |
|---|---|
| `:karaoke-app:compileKotlin :karaoke-web:compileKotlin --parallel` | BUILD SUCCESSFUL |
| `:karaoke-web:ktlintCheck` + `:karaoke-app:ktlintCheck` | BUILD SUCCESSFUL |
| `:karaoke-web:bootJar :karaoke-app:bootJar --parallel` (nsa-i9) | BUILD SUCCESSFUL |
| `webvue3 npm run build` + `format:check` | rc=0 / rc=0 |
| `karaoke-public npm run build` + `format:check` | rc=0 / rc=0 |
| `llm-facade npm test` | 31/31 PASS |
| Секреты `git ls-files \| grep -iE '\.env$\|…'` | пусто |
| SSoT: `check-ssot-impact.py`, `check-knowledge-structure.sh`, `lint-knowledge.py`, `check-feature-doc.sh`, `check-doc-references.py` | все OK |

## Commits (ветка `796-llm-provider-config`, НИКОГДА master)

| Коммит | Содержание |
|---|---|
| `26bfc9ca` | spec(796): артефакты plan/tasks/analyze + скелет llm-facade + глоссарий [tracker-claim-467] |
| `2c78a84d` | feat(llm): foundational — хост-фасад + единый клиент LlmChatService + свойства пресета (T004–T014) |
| `57a62f97` | feat(llm): US1 — GET /api/llm/providers + секция LlmSection (T015–T017) |
| `f53c82d9` | test(llm): US2 — юнит-тест единства настройки + seam транспорта (T018–T019) |
| `dcd268d4` | feat(llm): US3 — ручной fallback UI + семантика FR-009 + SC-006 (T020–T022) |
| `b71e03bd` | docs(spec): US4 — T023 актуальность списка (stateless live-демо) |
| `e7734139` | docs(knowledge): T024–T025 — per-feature документ + SSoT-ссылки LlmChatService |
| `0b9a08bf` | docs(spec): T026–T028 — Tier-2 зелёная + quickstart факты приёмки |

## Находки analyze и формулировки владельцу

**Analyze: 5 находок, 0 CRITICAL.** Ключевые:

- **I1 — интерпретация manual-fallback (НЕ правка спеки).** Manual-путь (`lmStudio*`)
  применяется **ТОЛЬКО при пустых `llmProvider`/`llmModel`**. При настроенном пресете и
  упавшем фасаде — ошибка с диагностикой, **БЕЗ** переключения на `lmStudio*` (FR-009):
  ручной fallback — сценарий **неотстроенного** пресета, не скрытое переключение.
  *Формулировка владельцу (для приёмки/подтверждения):* «Ручной ввод URL/модели/ключа —
  это fallback для установки, где пресет DSH **не выбран**. Если пресет выбран, но фасад
  недоступен, Karaoke честно сообщает об ошибке и не подменяет провайдера молча.»
  Реализовано в `resolveLlmTarget()` + зафиксировано тестом T021; UI-индикатор fallback
  показывается только при пустом пресете (решение лида по US3).
- **I2 — правка tasks.md.** `llm-facade.service` (установка systemd-юнита) добавлена в
  T001/T002. Применено.
- **I3 — сохранить 409.** Отсутствующий ключ провайдера → `409 provider_credential_missing`
  (не 404/500). Сохранено.

## Замечания приёмки владельца (после merge; агент контейнеры/прод НЕ трогал)

1. **Anthropic-путь minimax** — точный путь эндпоинта `${baseURL}/v1/messages`
   (`x-api-key`/`anthropic-version`) проверить при живой приёмке (INSTALL.md, шаг приёмки).
2. **providerOverrides opencode-go/minimax** — до честного 501: если провайдер не имеет
   декларацию протокола в конфиге DSH, фасад отдаёт `501 protocol_not_supported`;
   заполнение overrides/декларации — шаг приёмки владельца.
3. **Установка systemd-юнита** `llm-facade.service` — `sudo cp … /etc/systemd/system/`,
   `systemctl daemon-reload`, `systemctl enable --now llm-facade`; bind на bridge-адрес
   `172.18.0.1:8096` (порт 8096 свободен — проверено; bridge 172.18.0.1 существует).
4. **Перезапуск контейнера `karaoke-app` после merge** — согласие владельца + **Pass 380**
   (сначала остановить очередь заданий, дождаться активных WORKING/CREATING, только потом
   `deploy/do.sh start_app`; разрешение не продлевается на следующие перезапуски).
5. **Merge/PR** — НЕ пушить и НЕ мержить агенту самостоятельно; только через
   `tools/merge-pr.sh` после зелёного CI и по решению лида/владельца.

## Out of scope (явно)

- **Per-consumer настройки** (отдельный LLM для парсинга/коррекции/редактора) — вне scope
  (решение 3a владельца: одна настройка «Пресет DSH» для всех потребителей).
- **Live-приёмка** (админка, парсинг через 6 провайдеров, ручной fallback, установка юнита)
  — действия владельца после merge (quickstart сценарии 4–6); агент выполнял только
  офлайн-прогон сценариев 1–3 (unit-тесты, локальный фасад на fixture, прокси-вызов).
- **Спека не менялась** — FR/SC остались kontrakтом; находки I1 решены интерпретацией,
  не правкой spec.md.

## Plane workflow

- [x] Claim (`KARAOKE-467`, marker `[tracker-claim-467]` в коммите `26bfc9ca`).
- [ ] Add comment (`tools/tracker.sh add-comment 467 --file specs/796-llm-provider-config/report.md`) — после merge.
- [ ] Mark review — после add-comment.
- [ ] Close — после ревью владельца.