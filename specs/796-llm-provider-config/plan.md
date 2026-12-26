# Implementation Plan: Настраиваемый LLM-провайдер для работы с текстом песни

**Branch**: `796-llm-provider-config` | **Date**: 2026-12-26 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `specs/796-llm-provider-config/spec.md` (принята владельцем 2026-12-26)

## Summary

Заменить «зашитое» представление LLM-провайдера (клиент `LmStudioService` → LM Studio) выбираемым
«Пресетом DSH» (пара провайдер+модель из конфигурации DSH админ-машины). Архитектура (решения
владельца, KARAOKE-461/466 — не обсуждаются): тонкий **хост-фасад** (systemd-сервис на nsa-i9 от
имени nsa): `GET /models` парсит `~/.dsh/profiles/web/cordis.patch.yml` наживую; `POST
/v1/chat/completions` резолвит ключ по `apiKeyEnv` из DSH credentials-refs и форвардит на baseURL
провайдера (lmstudio/nsa-server → существующий LiteLLM-шлюз; minimax/opencode-go → адаптер
протокола внутри фасада). Аутентификация — shared secret `X-Facade-Token` (в `KaraokeProperties`,
BR-247); bind на docker-bridge-адрес. Backend: свойства `llmProvider`/`llmModel` (+ URL/токен
фасада), эндпоинт `/api/llm/providers`, обобщение `LmStudioService` в единый клиент. UI: секция
«LLM» в webvue3 (select провайдер→модель + ручной fallback). Потребители (ScraperAgent,
TextCorrectorAgent, SongEditorController) получают единую настройку (решение 3a). lmStudio*-свойства
остаются fallback (FR-008).

## Technical Context

**Language/Version**: Backend — Kotlin 1.x / JDK 17 (Gradle multi-module, `karaoke-app`);
UI — Vue 3 + Vite (Node 22, `webvue3`); фасад — Node.js 22 (системный node на nsa-i9; DSH
работает на нём — факт research-462/465), зависимостью — пакет `yaml` (парсинг
cordis.patch.yml).

**Primary Dependencies**: OkHttp + kotlinx.serialization (уже в `karaoke-app`, паттерн
`LmStudioService`); фасад — node + `yaml` (единственная runtime-зависимость); LiteLLM-шлюз
`~/lmstudio-gateway` (существующий, бэкенд lmstudio/nsa-server — конфиг НЕ расширяется).

**Storage**: без изменений схемы БД. Настройки — штатный механизм `KaraokeProperties`
(`tbl_settings` / файл Karaoke.properties 600, BR-244…249). Ключи провайдеров в Karaoke НЕ
хранятся (FR-004); `llmFacadeToken` — секрет в том же 600-файле (прецедент `lmStudioApiKey`,
`telegramBotToken`).

**Testing**: CI-тестов нет (конституция § «Рабочий процесс»); существующие интеграционные тесты
большинства `@Disabled`. Проверка: gradle compile + ktlint + npm lint/build (AGENTS.md
Tier-2 «Обязательная проверка») + unit-тесты без сети (резолв пресета/fallback-цепочка в
`karaoke-app/src/test`; адаптер протокола фасада — `node --test`). TDD — там, где tasks требуют
(резолв настройки, парсинг списка, адаптер anthropic→chat/completions).

**Target Platform**: хост nsa-i9 (фасад — systemd-сервис от имени nsa; контейнер `karaoke-app`
на bridge-сети `karaokenet`reachит фасад по bridge-адресу хоста; loopback хоста контейнеру
недостижим — факт research-462). Админка — webvue3.

**Project Type**: существующий web-пайплайн (karaoke-app + webvue3) + новый автономный хост-сервис
(фасад) + systemd-юнит.

**Performance Goals**: фасад stateless, перечитывает конфиг на каждый запрос (FR-013, гонки нет —
решение 466 Q3а); таймауты прокси-запросов наследуют `lmStudioTimeoutMs`-паттерн (дефолт
120 000 мс).

**Constraints**: секреты не коммитить и не дублировать (FR-004, Principle VIII); значение ключа
наружу не отдаётся (только факт «ключ установлен»); отказ провайдера → ошибка в пайплайн без
авто-ретрая и скрытого переключения (FR-009); НЕ менять compose-volumes и НЕ перезапускать
контейнеры в implement-фазе (проверка фасада — хост-сторона + ручная приёмка владельцем).

**Scale/Scope**: 6 провайдеров DSH (~50 моделей суммарно); 3 LLM-потребителя; одна секция UI.

## Constitution Check

*GATE: пройден до Phase 0; повторная проверка после Phase 1 — ниже.*

- **I. Self-contained автопайплайн**: фасад и LiteLLM — локально развёрнутые сервисы на
  admin-машине, внешней SaaS-зависимости в рантайме нет. ✅ (прямое развитие прецедента
  «локально развёрнутые ML»).
- **II. Сырой JDBC**: схема БД и доступы не меняются; настройки — штатный
  `KaraokeProperties`. ✅
- **III. SyncRegistry**: новых синхронизируемых сущностей нет. ✅
- **IV. Async-очередь**: LLM-вызовы идут внутри заданий `KaraokeProcess`; отказ провайдера →
  штатная ошибка задания (WORKING→WAITING, Pass 380), очередь не трогается. ✅
- **V. Два фронтенда**: изменения только в `webvue3` (admin); `karaoke-public` не затрагивается. ✅
- **VI. Code Standards**: публичные API (эндпоинты фасада, `/api/llm/providers`) — KDoc/JSDoc +
  `@see` на per-feature документ `knowledge/product/features/llm-provider-config.md` (FR-009,
  R-32); ktlint/ESLint — обязательная проверка Tier-2. ✅
- **VII. Cross-Machine Setup**: фасад-конфиг с токеном — файл 600 на хосте, не в репозитории
  (в репозитории — только пример без секретов). ✅
- **VIII. Секреты**: токены/ключи не коммитятся; pre-commit check
  `git ls-files | grep -iE '\.env$|\.key$|\.pem$'` → пусто; `llmFacadeToken` — свойство в
  600-файле, не в БД (BR-247). ✅
- **IX. Knowledge-first**: pre-flight выполнен (spec.md § Knowledge References),
  wayfinder-решения — вход для plan. ✅
- **IX.3 Subagent isolation**: один долгоживущий субагент, одна ветка — изоляция не требуется. ✅

**Итог: violаций нет; Complexity Tracking не требуется.**

## Project Structure

### Documentation (this feature)

```text
specs/796-llm-provider-config/
├── spec.md              # контракт (принят владельцем 2026-12-26; FR/SC не меняются)
├── plan.md              # этот файл
├── research.md          # Phase 0 — решения plan-фазы (размещение фасада, резолв-цепочка и т.д.)
├── data-model.md        # Phase 1 — сущности
├── contracts/           # Phase 1 — контракты интерфейсов
│   ├── facade-api.md    # GET /models + POST /v1/chat/completions (фасад)
│   ├── backend-api.md   # /api/llm/providers + свойства (ApiController)
│   └── ui-contract.md   # секция «LLM» (webvue3)
├── quickstart.md        # Phase 1 — сценарии проверки
└── tasks.md             # Phase 2 (speckit-tasks, не создаётся планом)
```

### Source Code (repository root)

```text
llm-facade/                      # НОВЫЙ каталог — хост-фасад (решение plan-фазы, research.md § 1)
├── server.js                    # HTTP-сервис: GET /models, POST /v1/chat/completions, auth
├── dsh-config.js                # парсинг cordis.patch.yml (провайдеры/модели, apiKeyEnv — имена)
├── credentials.js               # резолв ключей по refs ~/.dsh/.credentials.yaml (значения не наружу)
├── adapters/
│   └── anthropic.js             # конвертация chat/completions → anthropic → обратно (minimax)
├── package.json                 # deps: yaml; scripts: start, test (node --test)
├── config.example.yaml          # пример конфига БЕЗ секретов (bind, port, token-ref, overrides)
├── llm-facade.service           # systemd-юнит (прецедент deploy/admin-ip-allowlist.service)
├── INSTALL.md                   # чеклист установки (действие владельца, прецедент ADR local-0015)
└── test/                        # node --test: парсинг конфига, адаптер протокола, auth

deploy/                          # без изменений compose/докой (фасад НЕ в docker-образах)

karaoke-app/src/main/kotlin/com/svoemesto/karaokeapp/
├── KaraokeProperties.kt         # + свойства: llmProvider, llmModel, llmFacadeUrl, llmFacadeToken
├── services/LmStudioService.kt  # ОБОБЩЕНИЕ → единый клиент LlmChatService (резолв-цепочка
│                                #   пресет→фасад; lmStudio* fallback; ошибка без авто-переключения)
├── llm/ScraperAgent.kt          # импорт единого клиента (логика промптов не меняется)
├── llm/TextCorrectorAgent.kt    # импорт единого клиента
└── controllers/ApiController.kt # GET /api/llm/providers (рядом с /api/properties/*)

karaoke-app/src/test/kotlin/com/svoemesto/karaokeapp/llm/
└── LlmChatServiceTest.kt        # unit-тесты резолв-цепочки и fallback (без сети)

webvue3/src/
├── views/LlmView.vue            # НОВЫЙ: отдельная страница «LLM» (роут /llm, ссылка в левой панели)
├── router/index.js              # + роут /llm
├── App.vue                      # + ссылка «LLM» в левой панели
└── components/Properties/
    └── LlmSection.vue           # select провайдер→модель + ручной fallback + статус фасада

knowledge/
├── product/features/llm-provider-config.md   # per-feature документ (FR-009, R-32)
└── domains/integration/domain.md             # глоссарий «Пресет DSH» (уже в worktree — правка
                                              # спека-фазы, фиксируется коммитом implement-фазы)
```

**Structure Decision**: единый репозиторий, два существующих модуля (karaoke-app, webvue3) +
новый автономный каталог `llm-facade/` (Node.js-сервис, НЕ Gradle-модуль и НЕ docker-образ).
Обоснование размещения фасада — research.md § 1 (сравнение с альтернативой «скрипт+юнит в
deploy/»). systemd-юнит живёт в `llm-facade/` и устанавливается владельцем по чеклисту
`INSTALL.md` (прецедент: `deploy/admin-ip-allowlist.service` → `/etc/systemd/system/`).

## Complexity Tracking

> Нарушений Constitution Check нет — секция не заполняется.

---

## Constitution Check (post-design, после Phase 1)

Первичная проверка (выше) и повторная после design-артефактов — обе пройдены: data-model не
вводит БД-сущностей и sync-флагов; contracts фасада не раскрывают секреты (только
`keyConfigured`-флаг); contracts backend-API не расширяют firewall/nginx-поверхность (решение
2а тикета 466); quickstart не требует перезапуска контейнеров в implement-фазе. Итог: ✅ без
violаций, Complexity Tracking не требуется.