# Specification Analysis Report: Новогодняя акция (KARAOKE-489)

**Дата**: 2026-12-31 | **Режим**: read-only (артефакты spec/plan/tasks/contracts НЕ изменялись; этот файл — новый отчёт по указанию лида).
**Артефакты**: spec.md, plan.md, tasks.md, research.md, data-model.md, contracts/ (4), quickstart.md.
**Хуки**: `hooks.before_analyze` / `hooks.after_analyze` в `.specify/extensions.yml` пусты — пропущены.

## Findings

| ID | Category | Severity | Location(s) | Summary | Recommendation |
|----|----------|----------|-------------|---------|----------------|
| F1 | Inconsistency | MEDIUM | spec.md FR-007 / US2-AS5; contracts/bonus-script.md; tasks.md T011/T012 | Идемпотентная CTE-форма скрипта делает повторный запуск no-op для уже начисливших, но НЕ блокирует структурно поздний повторный прогон (например, через день после старта): новый подписчик, оформивший во время акции, под фильтр `site_premium_until > now()` попадёт и получит бонус — нарушая FR-007/US2-AS5. Выполнение FR-007 сейчас держится на операционной дисциплине «единственный прогон на момент старта» (Assumptions, KARAOKE-485), а не на структуре скрипта. | Зафиксировать риск в contracts/bonus-script.md (§ «Контрактные свойства» + предупреждение о позднем повторе) и в report.md; при желании лида — структурный guard (например, фильтр по дате создания подписки ≤ старт акции или ключ-маркер «кампания закрыта») — требует решения лида/владельца, спека не меняется. |
| F2 | Duplication/labeling | LOW | tasks.md T013 (фаза US2, метка [US2]); Phase 7 US5 | metrics.sql служит FR-011/US5, но задача помечена [US2] и стоит в фазе US2; Phase 7 US5 оформлена как cross-ref без задачи. Терминологический дрейф метки, на исполнение не влияет. | Переметить T013 как [US5] (или добавить пометку «покрывает FR-011/US5») в tasks.md — правка по указанию лида. |
| F3 | Underspecification | LOW | tasks.md T004/T014 («тесты падают до реализации») | В Kotlin тест-файл не компилируется без класса/константы, поэтому буквальный TDD-порядок «сначала падающий тест» достижим только через скелет класса. Порядок написания на результат не влияет. | Уточнить формулировку задач: «скелет хелпера/константы → падающие тесты → реализация» (правка по указанию лида). |
| F4 | Ambiguity | LOW | contracts/promo-rule-bridge.md (validTo); tasks.md Notes | Конец окна моста (validTo) — решение владельца при создании правила; в контракте зафиксировано предложение 2027-01-31 23:59 МСК. Уже помечено как открытый вопрос — не блокирует. | Подтвердить значение владельцем при создании правила; в code не зашивать. |
| F5 | Coverage | LOW | spec.md FR-004; contracts/public-settings-flag.md | Нет явной проверочной задачи, что ключ `freeAccessUntil` редактируется в webvue3 /publicsettings и НЕ попадает в PUBLIC_KEYS/SECRET_KEYS (`PublicSettingsWebController.kt:396,405`). Контракт это описывает, кода-правка не требуется, но верификация не tasked. | Добавить в T023 (или report.md) grep-проверку: ключ не в PUBLIC_KEYS/SECRET_KEYS; запись только через setProperty. |

## Coverage Summary Table

| Requirement Key | Has Task? | Task IDs | Notes |
|---|---|---|---|
| FR-001 | ✅ | T003, T004, T005, T008, T009 | флаг + хелпер + OR в 3 точки |
| FR-002 | ✅ | T006, T007, T010 | canExport/playerfile не трогаются; diff-контроль |
| FR-003 | ✅ | T004, T005, T008, T009 | границы в тестах хелпера и контракта gates |
| FR-004 | ✅ | T003, T005 | админ-чтение/запись штатная (без кода); см. F5 |
| FR-005 | ✅ | T011, T012 | скрипт + локальная верификация идемпотентности |
| FR-006 | ✅ | T011, T012 | CANCELED-маркеры, auto_renew не меняется |
| FR-007 | ✅ (с F1) | T011, T012 | единственный прогон на старте; риск позднего повтора — F1 |
| FR-008 | ✅ | T014, T015, T016, T017 | новый тип + firstPurchaseOnly |
| FR-009 | ✅ | T014, T016 | validFrom/validTo штатно (isCurrentlyActive) |
| FR-010 | ✅ | T018 | ноль кода, админ-инструкция |
| FR-011 | ✅ | T013 | metrics.sql; метка US2 — см. F2 |
| SC-001 | ✅ | T006, T007 (+quickstart §2-4) | 100% прослушивание в период / 0 после |
| SC-002 | ✅ | T012 | два прогона — второй no-op |
| SC-003 | ✅ | T012 (+contracts/bonus-script.md «Проверки») | автопродление не затронут |
| SC-004/005/006 | ✅ (инфра) | T013 | post-launch KPI — измерение через metrics.sql; buildable-work нет |
| SC-007 | ✅ | T018 | видимость анонса — manual |
| SC-008 | ✅ | T006, T010 | экспорт без подписки — 403 |

**Coverage %**: FR 11/11 = 100%; SC (buildable) 5/5 = 100% (SC-004..006 — измерительная инфраструктура).

## Constitution Alignment Issues

Нет. Проверено: II (сырой JDBC — prepareStatement в хелпере и скрипте, ни JPA), V (два фронта не смешиваются — webvue3 админ / karaoke-public публичный), VI (FR-006 KDoc+@see в T005; FR-007 ktlint в T023; FR-009 per-feature doc в T021), VIII (секреты не трогаются; ключ не секрет), IX (knowledge-first зафиксирован в spec.md), IX.3 (один субагент, одна ветка). Нарушений нет — CRITICAL отсутствует.

## Unmapped Tasks

Нет сирот: T001/T002 — процессные (workflow/setup), supporting T019-T021; T010 — FR-002; все остальные отображены в coverage-таблице.

## Metrics

- Total Requirements: FR 11 (+ SC 8, из них buildable-инфра 5)
- Total Tasks: 24 (T001-T024)
- Coverage %: 100% FR
- Ambiguity Count: 2 (F4 validTo; F3 формулировка TDD)
- Duplication Count: 1 (F2 метка задачи)
- Critical Issues Count: 0

## Next Actions

- CRITICAL нет — можно proceed к `/speckit-implement`.
- До implement рекомендуется (по указанию лида, не автоматически):
  1. F1 — дополнить contracts/bonus-script.md предупреждением о позднем повторном прогоне (FR-007) и зафиксировать в report.md; структурный guard — по решению лида/владельца.
  2. F2 — переметить T013 [US5].
  3. F3 — уточнить TDD-формулировку T004/T014 (скелет → тесты → реализация).
  4. F5 — добавить grep-проверку PUBLIC_KEYS/SECRET_KEYS в T023/report.
- Команды: правки tasks.md/contracts — вручную по указанию лида (этот агент артефакты не менял); `/speckit-implement` после ревью.