# Contract: скрипт одноразового начисления +12 дней (FR-005…FR-007)

Артефакт: `specs/823-new-year-promo/scripts/bonus_484.sql`. Запуск — ОДИН раз на
прод-БД (прямой DML к проду — по constitution § Ограничения: явное согласие
пользователя; выполнение решает лид/владелец, не агент implement).

## Структурный guard завершения кампании (FR-007, решение лида по F1)

Перед основной транзакцией скрипт проверяет два условия и при любом из них
`RAISE EXCEPTION 'campaign already executed'` — поздний повторный прогон структурно
невозможен (закрытие FR-007 на уровне скрипта, а не операционной дисциплины):

1. Маркер завершения кампании: ключ `bonus484Completed = 'true'` в
   `tbl_public_settings` (PK по key; выбран ключ настройки, а НЕ маркерная строка
   `order_id='bonus-484-complete'` в `tbl_subscriptions`, потому что
   `tbl_subscriptions.site_user_id` имеет FK на `tbl_site_users` — sentinel-строка
   потребовала бы фиктивного пользователя).
2. Окно акции уже прошло: `freeAccessUntil` непусто и ≤ now — начисление «после
   старта» запрещено FR-007 (бонус только активным на момент старта).

По успешном прогоне в той же транзакции вставляется маркер завершения
`bonus484Completed='true'`.

## Тело скрипта (guard + единая транзакция)

```sql
-- одноразовое начисление +12 дней, KARAOKE-484/489. Запускать ОДИН раз; идемпотентен.
-- Любая ошибка (включая guard) обрывает весь прогон — без «продолжить после ошибки»:
\set ON_ERROR_STOP on
-- Структурный guard FR-007: повторный/поздний прогон → EXCEPTION (no-op).
DO $$
DECLARE
  done_flag text;
  free_until text;
BEGIN
  SELECT value INTO done_flag FROM tbl_public_settings WHERE key = 'bonus484Completed';
  IF done_flag = 'true' THEN
    RAISE EXCEPTION 'campaign already executed: bonus484Completed=true (KARAOKE-484/489)';
  END IF;
  SELECT value INTO free_until FROM tbl_public_settings WHERE key = 'freeAccessUntil';
  IF free_until IS NOT NULL AND free_until <> '' AND free_until::timestamp <= now() THEN
    RAISE EXCEPTION 'campaign window already passed (freeAccessUntil=%) — FR-007 prohibits late bonus', free_until;
  END IF;
END $$;

BEGIN;

WITH ins AS (
  INSERT INTO tbl_subscriptions
    (site_user_id, scope, tariff_id, period_days, base_price, discount, final_price,
     promo_applied, status, auto_renew, order_id, created_at)
  SELECT u.id, 'SITE', NULL, 12, 0, 0, 0,
         'NEW_YEAR_484', 'CANCELED', false, 'bonus-484', now()
  FROM tbl_site_users u
  WHERE u.site_premium_until IS NOT NULL
    AND u.site_premium_until > now()            -- активные на момент старта (KARAOKE-485)
    AND NOT EXISTS (
      SELECT 1 FROM tbl_subscriptions s
      WHERE s.site_user_id = u.id AND s.scope = 'SITE' AND s.order_id = 'bonus-484'
    )
  RETURNING site_user_id
)
UPDATE tbl_site_users t
SET site_premium_until =
    GREATEST(COALESCE(t.site_premium_until, now()), now()) + INTERVAL '12 days'
FROM ins
WHERE t.id = ins.site_user_id;

-- Маркер завершения кампании (защита позднего повтора, FR-007):
INSERT INTO tbl_public_settings (key, value, description)
VALUES ('bonus484Completed', 'true', 'KARAOKE-484/489: маркер завершения кампании бонуса +12 дней')
ON CONFLICT (key) DO NOTHING;

COMMIT;
```

## Контрактные свойства

1. **Идемпотентность (FR-005, SC-002) — два уровня**:
   - Уровень 1 (структурный guard): повторный прогон после успешного выполнения →
     `RAISE EXCEPTION 'campaign already executed'` (маркер `bonus484Completed`),
     либо при истёкшем окне `freeAccessUntil` → EXCEPTION (FR-007 структурно:
     поздний прогон не начисляет бонус новым подписчикам акции). `\set ON_ERROR_STOP on`
     в начале скрипта гарантирует, что EXCEPTION обрывает ВЕСЬ прогон (проверено на
     локальной БД 2026-12-31: повторный прогон → exit≠0, данные не изменены; guard
     истёкшего окна → EXCEPTION «campaign window already passed»).
   - Уровень 2 (маркеры начисления): NOT EXISTS блокирует повторные маркеры для
     тех же пользователей; UPDATE берёт только id из RETURNING текущего запуска.
     (В буквальном скрипте answer-484 §г «два шага» повторный запуск продлевал бы
     снова — исправление формы зафиксировано в research.md R4; guard добавлен по
     решению лида, ревью анализа F1.)
2. **База начисления**: `GREATEST(COALESCE(site_premium_until, now()), now())` —
   хвост оплаченного срока сохраняется (та же формула, что в
   `SubscriptionFulfillmentService.applyFulfillment`).
3. **Автопродление не ломается (FR-006, SC-003)**: маркеры `status='CANCELED'` —
   НЕ PAID, не попадают в фильтр `latest` в `SubscriptionRenewalScheduler.tryRenew`;
   `auto_renew`/`yookassa_payment_method_id`/строки продления существующих подписок
   не меняются; fulfillPaid-путь не используется (ловушка answer-484 §в).
4. **Кого захватывает (KARAOKE-485)**: только активные на момент старта
   (`site_premium_until > now()`); истёкшие (грейс-зона) — нет; оформившие во время
   акции — нет (единственный прогон); sponsr/permanent premium не пересекаются.
5. **Аудит/метрики**: count строк `order_id='bonus-484'` = число получивших бонус
   (метрика answer-488 #2).
6. **FR-007 структурно**: пользователь, оформивший подписку ПОСЛЕ старта акции, не
   может получить бонус даже при случайном позднем прогоне — guard отсекает прогон
   до начисления (маркер завершения) или по истёкшему окну акции.

## Проверки после запуска (ручные, по решению лида)

- `SELECT count(*) FROM tbl_subscriptions WHERE order_id='bonus-484'` = ожидаемое число активных подписчиков;
- повторный запуск скрипта: 0 строк вставлено, dates не изменились;
- повторный запуск после успешного прогона: `RAISE EXCEPTION 'campaign already executed'`
  (маркер `bonus484Completed='true'` в `tbl_public_settings`);
- прогон при истёкшем `freeAccessUntil`: EXCEPTION «campaign window already passed»;
- у выброчных пользователей `site_premium_until` сдвинулся ровно на 12 дней от базы;
- автопродление (шедулер 03:00 UTC) продолжает работать по прежним строкам.
