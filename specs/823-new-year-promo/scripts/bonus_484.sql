-- Одноразовое начисление +12 дней premium для активных подписчиков на момент старта
-- новогодней акции (KARAOKE-484/489; решения карты KARAOKE-482: answer-484/485).
--
-- ЗАПУСК: ОДИН раз на прод-БД в день старта акции. Прямой DML к проду — по constitution
-- § Ограничения требует явного согласия пользователя; выполнение решает лид/владелец,
-- агент implement скрипт НЕ запускает на проде.
--
-- Кого захватывает (KARAOKE-485): только пользователи с активной подпиской на момент
-- старта (site_premium_until > now()). Истёкшие (грейс-зона) — нет; оформившие во время
-- акции — нет (единственный прогон, см. guard ниже); sponsr/permanent premium — нет.
--
-- Идемпотентность/структурный guard (FR-005/FR-007, ревью анализа F1):
--   1. Маркер завершения кампании bonus484Completed='true' в tbl_public_settings →
--      RAISE EXCEPTION (поздний повтор структурно невозможен). Выбран ключ настройки,
--      а НЕ строка order_id='bonus-484-complete' в tbl_subscriptions: site_user_id там
--      имеет FK на tbl_site_users — sentinel-строка потребовала бы фиктивного пользователя.
--   2. Окно акции прошло (freeAccessUntil непусто и <= now()) → RAISE EXCEPTION
--      (FR-007: бонус только активным на момент старта; поздний прогон запрещён).
--   3. Маркеры начисления (order_id='bonus-484') + NOT EXISTS: повторные маркеры не
--      вставляются; UPDATE берёт только id из RETURNING текущего запуска.
--
-- Автопродление НЕ ломается (FR-006, SC-003): маркеры status='CANCELED' — НЕ PAID,
-- не попадают в фильтр latest в SubscriptionRenewalScheduler.tryRenew; fulfillPaid-путь
-- не используется (ловушка answer-484 §в).
--
-- База начисления: GREATEST(COALESCE(site_premium_until, now()), now()) — хвост
-- оплаченного срока сохраняется (формула applyFulfillment).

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