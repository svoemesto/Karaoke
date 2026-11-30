# Specification Quality Checklist: Фильтры каталога не должны менять имена при поиске

**Purpose**: Validate specification completeness and quality before proceeding to planning
**Created**: 2026-11-30
**Feature**: [spec.md](../spec.md)

## Content Quality

- [x] No implementation details (languages, frameworks, APIs) — требования сформулированы через поведение; конкретные файлы упомянуты только в Knowledge References (это обязательная секция, а не дизайн)
- [x] Focused on user value and business needs — четыре пользовательских сценария: посетитель, редактор, точность поиска, целостность каталога
- [x] Written for non-technical stakeholders — язык сценариев пользовательский; технические термины («преобразование путей») объяснены в Key Entities
- [x] All mandatory sections completed — Destination/сценарии/требования/критерии/допущения/сущности/трекинг/Knowledge References

## Requirement Completeness

- [x] No [NEEDS CLARIFICATION] markers remain — все неоднозначности закрыты решениями владельца от 2026-11-29…30 (граница санации, двойной поиск, поведение при дубле, защита, приёмка)
- [x] Requirements are testable and unambiguous — FR-001…FR-014, каждое проверяемо; SC-001…SC-007 измеримы числами
- [x] Success criteria are measurable — 84/109 песен, 12 песен альбома, 0 ложных совпадений, 558 песен, 26 547 песен без регрессии
- [x] Success criteria are technology-agnostic — формулировки через поведение и числа, без имён классов и методов
- [x] All acceptance scenarios are defined — по 1–3 сценария на каждый из 4 юзер-стори
- [x] Edge cases are identified — 8 краевых случаев (другие преобразуемые символы, «&» в разных позициях, алиас автора, «пусто» ≠ «ошибка», два написания в хранилище, виртуальные альбомы, «%»/«_» во вводе)
- [x] Scope is clearly bounded — Out of scope карты: легаси-Thymeleaf страницы, ADR, CI-guard, миграция данных, хотфикс
- [x] Dependencies and assumptions identified — 8 допущений, включая недоступность прод-базы с машины разработки и смешанное хранение имён файлов

## Feature Readiness

- [x] All functional requirements have clear acceptance criteria — FR ↔ SC ↔ acceptance scenarios
- [x] User scenarios cover primary flows — открытие альбома (P1), фильтр админки (P2), точность поиска (P3), целостность каталога (P2)
- [x] Feature meets measurable outcomes defined in Success Criteria — да, по каждому SC есть измеримый факт
- [x] No implementation details leak into specification — дизайн (список файлов и правок) остаётся за `speckit-plan`

## Notes

- Проверка выполнена 2026-11-30 лидом; замечания устранены в той же итерации: формулировки FR-006/FR-007 дополнены требованием учитывать оба написания имени файла, SC-003 переформулирован через «0 ложных совпадений» (первоначально был сформулирован как «правильная песня находится» — этого мало: дефект даёт и ложные срабатывания).
- Спека опирается на факты, снятые на проде 2026-11-29…30 (снимок «до» — `.scratch/karaoke/wayfinding/karaoke-436-ampersand/acceptance/before-prod.json`) и по локальной базе (26 547 песен).
- Следующий шаг — `/speckit-plan` (по слову владельца).
