# Feature Specification: Новогодняя акция — бесплатный доступ всей коллекции до 12 января

**Feature Branch**: `823-new-year-promo`

**Created**: 2026-12-31

**Status**: Draft

**Input**: User description: «Новогодние праздники (до 12 января): бесплатный доступ ко всей коллекции для всех + 12 дней подписки платным подписчикам». Решение владельца: бонусные дни — компенсация уже имеющимся подписчикам; мост после акции — 30% скидка на первый период для зарегистрированных в период акции. Wayfinder-карта: KARAOKE-482 (решения 483/484/485/486/488).

## OpenProject Tracking *(MANDATORY — трекер проекта: Plane)*

### Идентификация

- **Issue ID**: `KARAOKE-489` (Plane, workspace svoemesto, проект KARAOKE).
- **Title**: `Исполнение: новогодняя акция — бесплатный доступ всей коллекции до 12 января + 12 бонусных дней`.
- **Created in Plane**: `2026-12-31`.
- **Карта усилия**: `KARAOKE-482` (родительская wayfinder-задача; тикеты-решения 483/484/485/486/488 — закрыты, ответы в комментариях).

### Workflow (NON-NEGOTIABLE при наличии Issue ID)

| Шаг | Команда | Когда | Кто |
|---|---|---|---|
| 1. **Claim** | `source .env.local-tracker && bash tools/tracker.sh claim-issue KARAOKE-489` | ПЕРЕД первой строкой кода | Agent |
| 2. **Pre-flight Knowledge** | `spec.md § Knowledge References` | до кода | Agent |
| 3. **Work** | код, tests, knowledge updates | `/speckit.implement` | Agent |
| 4. **Add comment с отчётом** | `bash tools/tracker.sh add-comment KARAOKE-489 --file specs/823-new-year-promo/report.md` | После merge | Agent |
| 5. **Mark review** | `bash tools/tracker.sh mark-review KARAOKE-489` | После комментария | Agent |
| 6. **Close** | `bash tools/tracker.sh close-issue KARAOKE-489` | После ревью владельцем | Owner |

## Knowledge References *(MANDATORY — Constitution Principle IX)*

### Pre-flight log

- **Дата pre-flight**: 2026-12-31
- **Grep-запросы** (3+ по релевантным ключевым словам):
  1. `Новый год|новогодн|акция|бонусн|подарок|продлен` (archive/docs/strategy) → `growth-audit.md` (H3.8 лояльность, trial-механики §4.2.5), `growth.md` (решение «без trial»).
  2. `premium|подписк` (knowledge/domains, *.md) → `monetization/domain.md`, `publishing/domain.md`, `identity/components/site-user-entity.md`, `karaoke-web/components/public-controllers*.md`, `processing/components/schedulers.md`.
  3. `баннер|banner` (knowledge/) → отдельного баннер-компонента на публичном сайте нет; `LatestNewsSection.vue` (главная), `/news`.
  4. `email|рассылк|SMTP` (knowledge/, karaoke-app) → рассылочной инфраструктуры нет → рассылка вне скоупа.
  5. `funnel|FunnelStats|REGISTRATION|PREMIUM_PURCHASE` (karaoke-web, karaoke-app *.kt) → 0 совпадений: воронка-эндпоинт в коде отсутствует (документация event-funnel — «задуманная» модель, WARN Pass 474).

### Knowledge files consulted

- [`knowledge/README.md`](../../knowledge/README.md) — структура SSoT, домены.
- [`knowledge/domains/README.md`](../../knowledge/domains/README.md) — реестр доменов (monetization — тарифы/промо/подписки).
- [`knowledge/domains/monetization/domain.md`](../../knowledge/domains/monetization/domain.md) — Subscription (scope SITE/SONG, статусы PAID), PromoRule (validFrom/validTo, paramsJson, applyPromoRule), fulfilment через SubscriptionFulfillmentService, webhook ЮKassa.
- [`knowledge/domains/publishing/domain.md`](../../knowledge/domains/publishing/domain.md) — доступ к каталогу: эфир/premium-only/exclusive; SubscriptionExpired; автопереход просроченных.
- [`knowledge/domains/identity/components/site-user-entity.md`](../../knowledge/domains/identity/components/site-user-entity.md) — `isEffectivePremium` (OR: is_premium / is_permanent_premium / sponsr_premium_until / site_premium_until); `loadSitePremiumExpiringBefore`.
- [`knowledge/domains/karaoke-web/components/public-controllers-4.md`](../../knowledge/domains/karaoke-web/components/public-controllers-4.md) и `public-controllers.md` — гейт `canWatch = ready && (isFreelyAvailableNow || premium || subscribed || shareGuest)`, `canExport = canWatch && premium && !shareGuest`.
- [`knowledge/domains/karaoke-web/components/services-overview.md`](../../knowledge/domains/karaoke-web/components/services-overview.md) — PriceService.computePrice (промо + ordinal lock, BR-005).
- [`knowledge/domains/processing/components/schedulers.md`](../../knowledge/domains/processing/components/schedulers.md) — SubscriptionRenewalScheduler (автопродление по site_premium_until < now+24h).
- [`knowledge/domains/stats/components/dictionaries.md`](../../knowledge/domains/stats/components/dictionaries.md) — реальные EventType (callRest/clickToLink/play/player/engagement/ui); воронка VISIT/REGISTRATION/PREMIUM_PURCHASE — не реализована.
- [`knowledge/system/infra/sql-migrations-users.md`](../../knowledge/system/infra/sql-migrations-users.md) — `tbl_site_users.created_at`.
- [`knowledge/system/agent-mechanics.md`](../../knowledge/system/agent-mechanics.md) — правила работы агента в репозитории.
- [`archive/docs/strategy/growth.md`](../../archive/docs/strategy/growth.md) + [`growth-audit.md`](../../archive/docs/strategy/growth-audit.md) — воронка visitor→registration→premium, baseline, H3.8 (лояльность), anti-fraud §4.2.5 (не нужен для разовой акции).

### Указатели с карты (контекст исполнения)

- `.scratch/karaoke/wayfinding/novogodnyaya-akciya/answer-483.md` — точки гейта (PublicPlayerController.access :174-175, readiness ~:269, PlayerAccessService.evaluate :130-133), форма флага `freeAccessUntil` в `tbl_public_settings`, fail-safe по образцу News kill-switch.
- `.scratch/karaoke/wayfinding/novogodnyaya-akciya/answer-484.md` — начисление +12 дней: маркер `order_id='bonus-484'`, `site_premium_until = GREATEST(now, текущая) + 12 days`, ловушка fulfillPaid/автопродления.
- `.scratch/karaoke/wayfinding/novogodnyaya-akciya/answer-485.md` — бонус только имеющимся подписчикам.
- `.scratch/karaoke/wayfinding/novogodnyaya-akciya/answer-486.md` — анонс через новости, черновики текстов.
- `.scratch/karaoke/wayfinding/novogodnyaya-akciya/answer-488.md` — метрики SQL по существующим таблицам.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Бесплатное прослушивание всей коллекции для всех (Priority: P1)

Любой посетитель сайта — зарегистрированный или нет — может слушать всю коллекцию, включая premium-only и exclusive песни, в период акции (до 12 января 23:59 МСК). Скачивание/экспорт остаются только у подписчиков.

**Why this priority**: ядро акции и главный триггер воронки visitor→registration; без него акция не имеет смысла.

**Independent Test**: анонимный посетитель открывает premium-only песню в период акции — плеер работает; вне периода — 403 premium_required. Экспорт в период акции недоступен анониму и остаётся премиум-фичей.

**Acceptance Scenarios**:

1. **Given** период акции активен, **When** анонимный посетитель открывает страницу premium-only песни и запускает плеер, **Then** прослушивание разрешено (canWatch=true).
2. **Given** период акции активен, **When** незарегистрированный посетитель пытается экспортировать/скачать песню, **Then** отказ (premium_required) — экспорт не затрагивается акцией.
3. **Given** период акции закончился (после 12 января 23:59 МСК), **When** пользователь открывает premium-only песню без подписки, **Then** обычное правило: 403 premium_required.
4. **Given** флаг акции пуст или некорректен, **When** любой запрос доступа, **Then** fail-safe: акция выключена, действуют обычные правила.

---

### User Story 2 - +12 бонусных дней имеющимся подписчикам (Priority: P2)

Пользователи с активной подпиской на момент старта акции получают +12 дней к `site_premium_until` одноразово. Подписчики, оформленные во время акции, бонус не получают (решение владельца KARAOKE-485). Автопродление и даты списков ЮKassa не меняются.

**Why this priority**: лояльность существующей базы (H3.8); preventing отмены подписок в праздники; переиспользует готовую fulfill-механику с идемпотентным маркером.

**Independent Test**: после начисления `site_premium_until` увеличен ровно на 12 дней; повторный запуск скрипта не меняет dates; автопродление пользователя не сломано.

**Acceptance Scenarios**:

1. **Given** пользователь с активной подпиской (site_premium_until > now) на момент начисления, **When** скрипт начисления выполнен, **Then** site_premium_until += 12 дней (от GREATEST(now, текущая дата)).
2. **Given** скрипт выполнен повторно, **When** повторный запуск, **Then** начисление не задваивается (маркер order_id='bonus-484' + NOT EXISTS).
3. **Given** подписка истекла до начисления, **When** скрипт выполнен, **Then** пользователь бонус не получает.
4. **Given** у пользователя есть автопродление (autoRenew=true), **When** начисление выполнено, **Then** строки продления и auto_renew не изменены, автопродление продолжает работать по прежней схеме.
5. **Given** пользователь оформил подписку во время акции, **When** начисление (единственное) выполнено, **Then** бонус не получает.

---

### User Story 3 - Мост после акции: 30% скидка для зарегистрированных в период акции (Priority: P3)

Пользователи, зарегистрировавшиеся в период акции, получают скидку 30% на первый период подписки после окончания акции (13 января и далее). Механика — существующее PromoRule (validFrom/validTo) + учёт факта регистрации в период акции.

**Why this priority**: превращает бесплатный доступ в конверсию; решение владельца №5; переиспользует PromoRule без новой механики.

**Independent Test**: зарегистрированный в период акции оформляет подписку после 13 января — цена со скидкой 30%; пользователь, зарегистрированный вне периода акции, — обычная цена.

**Acceptance Scenarios**:

1. **Given** пользователь зарегистрирован в период акции, **When** оформляет первую подписку после окончания акции (в окне промо), **Then** цена reduced на 30% (promoApplied=true).
2. **Given** пользователь зарегистрирован вне периода акции, **When** оформляет подписку, **Then** обычная цена (промо не применяется).
3. **Given** окно промо истекло, **When** оформление подписки, **Then** обычная цена.
4. **Given** скидка применяется, **When** параллельные оформления, **Then** ordinal-lock PriceService не нарушается (BR-005).

---

### User Story 4 - Анонс акции (Priority: P4)

Анонс через новости сайта (запись в админке, категория feature/air — ноль кода): заголовок и тело по черновику KARAOKE-486. Посты Telegram/VK publishes вручную владельцем.

**Why this priority**: без анонса акция не видна аудитории; но это админ-действие, не код.

**Independent Test**: запись новости появляется в «Последние новости» на главной и в /news.

**Acceptance Scenarios**:

1. **Given** запись новости создана в админке, **When** посетитель открывает главную, **Then** анонс виден в LatestNewsSection (до 5 строк) и на /news.

---

### User Story 5 - Метрики акции (Priority: P5)

SQL-отчёты по существующим таблицам: регистрации за период, начисления бонусов, прослушивания premium-контента до/после, трафик главной, продажи со скидкой 30% после акции, конверсия рег→покупка (источники — KARAOKE-488). Новых счётчиков не заводятся.

**Why this priority**: оценка акции и моста; ноль кода — только запросы/отчёт.

**Independent Test**: отчёт собирает числа по specified запросам и сравнивает с baseline (30 дней до старта).

**Acceptance Scenarios**:

1. **Given** период акции прошёл, **When** отчёт собран, **Then** содержит: регистрации за период, число начисливших бонус, прослушивания premium до/после, продажи promoApplied после 13.01, конверсию рег→покупка.

### Edge Cases

- Флаг акции пуст/невалидная дата/ошибка чтения настройки → fail-safe: акция выключена (обычные правила доступа).
- Граница периода: доступ действует до 12 января 23:59 МСК включительно; после — обычные правила (без зазора).
- Экспорт/скачивание и playerfile-эндпоинт не затрагиваются акцией (отдельная живая проверка premium).
- Подписки scope=SONG (бессрочные на песню) не затрагиваются начислением и флагом.
- Sponsr/permanent premium: пользователи уже имеют премиум — флаг на них не влияет (OR-логика isEffectivePremium).
- Повторный запуск скрипта бонуса — идемпотентен (маркер + NOT EXISTS).
- Пользователи с истёкшей подпиской в зоне грейс-шедулера: бонус не начисляется (решение KARAOKE-485: только активные на момент старта).
- Скидка 30%: применяется только к первому периоду и только зарегистрированным в период акции; после окна промо — обычная цена.
- Нагрузка/bandwidth: лимиты не вводятся (решение тумана карты — мониторинг вместо лимитов; при инцидентах — kill-switch флага).

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: В период акции (с момента запуска до 2027-01-12 23:59 МСК) система MUST разрешать прослушивание всей коллекции — включая premium-only и exclusive песни — всем посетителям, зарегистрированным и нет.
- **FR-002**: Система MUST сохранять премиум-требование для экспорта/скачивания в период акции (экспорт — только подписчики).
- **FR-003**: Доступ акции MUST быть date-bounded: до configured-начала и до 2027-01-12 23:59 МСК; вне окна — обычные правила доступа к каталогу.
- **FR-004**: Флаг акции MUST управляться административно (настройка с датой окончания); пустое/некорректное значение MUST выключать акцию (fail-safe), без влияния на остальные настройки.
- **FR-005**: Система MUST одноразово начислить +12 дней к подписке всем пользователям с активной подпиской на момент старта акции; начисление MUST быть идемпотентным (повторный запуск не задваивает).
- **FR-006**: Начисление бонуса MUST не изменять строки продления, auto_renew и даты списков ЮKassa; автопродление MUST продолжать работать по прежней схеме.
- **FR-007**: Пользователи, оформившие подписку во время акции, MUST NOT получать бонусные дни (бонус — только активным на момент старта).
- **FR-008**: Система MUST применять скидку 30% на первый период подписки для пользователей, зарегистрированных в период акции, в окне промо после окончания акции (существующая промо-механика + учёт даты регистрации).
- **FR-009**: Скидка MUST применяться через существующие промо-правила с validFrom/validTo; после окна промо — обычная цена.
- **FR-010**: Анонс акции MUST быть доступен посетителям через новости сайта (запись в админке; без изменения кода публичного сайта).
- **FR-011**: Метрики акции MUST собираться по существующим таблицам (регистрации, начисления бонусов, прослушивания, трафик, продажи со скидкой, конверсия) без заведения новых типов событий.

### Key Entities

- **Флаг акции** (настройка с датой окончания free-access): состояние «акция включена до даты» / «выключена»; управляется административно.
- **Бонусное начисление**: маркерная запись начисления (+12 дней) с идемпотентным ключом; связь с подпиской пользователя.
- **Промо-правило скидки 30%**: правило со сроком действия (validFrom/validTo) и условием применимости (регистрация в период акции).
- **Новость анонса**: запись в новостях сайта с заголовком/телом акции.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: В период акции 100% посетителей (анонимных и зарегистрированных) могут прослушивать premium-only песни без ошибок доступа; после окончания акции — 0 премиум-доступов без подписки.
- **SC-002**: Начисление бонуса выполнено ровно один раз; повторный запуск не изменяет dates подписок (0 задвоений).
- **SC-003**: Автопродление существующих подписчиков после начисления работает без сбоев (0 отмен автопродления из-за бонуса).
- **SC-004**: Регистрации за период акции выше baseline за 30 дней до старта (цель — рост в разы, по growth-audit потенциал ×5-13).
- **SC-005**: Прослушивания premium-контента в период акции кратно выше baseline (раньше — только ~3 платящих/мес).
- **SC-006**: Продажи со скидкой 30% после акции фиксируются (promoApplied) и формируют конверсию рег→покупка (цель — purchase rate выше baseline ~14%).
- **SC-007**: Анонс виден на главной и в /news в день запуска акции.
- **SC-008**: Экспорт/скачивание в период акции недоступен без подписки (0 несанкционированных экспортов).

## Assumptions

- Старт акции — фактическая дата запуска реализации (решение владельца: «сегодня, как только готово»); finish жёстко 2027-01-12 23:59 МСК.
- Анонс через новости — админ-действие без кода; отдельный баннер-компонент не делается (решение KARAOKE-486).
- Рассылка email 13 января — вне скоупа (SMTP-инфраструктуры нет; туман карты закрыт).
- Лимиты bandwidth/нагрузки не вводятся — мониторинг + kill-switch флага при инцидентах.
- Скидка 30% — только первый период, только для зарегистрированных в период акции; окно промо задаётся validFrom/validTo промо-правила.
- Бонус начисляется одним прогоном скрипта на момент старта; второй операции нет (KARAOKE-485).
- Переиспользуются существующие механики: tbl_public_settings (настройки), PromoRule (скидки), fulfill-идемпотентность, PlayerRightsProvider (премиум). Новые таблицы/эндпоинты не создаются, кроме маркерной записи начисления.
- Вне скоупа: anti-fraud/trial (не нужны для разовой акции — growth-audit §4.2.5), экспорт в период акции, отдельный баннер-компонент, email-рассылка.