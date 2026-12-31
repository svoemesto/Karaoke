-- Метрики новогодней акции (KARAOKE-489, FR-011/US5; источник — тикет KARAOKE-488,
-- .scratch/karaoke/wayfinding/novogodnyaya-akciya/answer-488.md).
--
-- Все запросы — по СУЩЕСТВУЮЩИМ таблицам (tbl_site_users, tbl_subscriptions, tbl_events,
-- tbl_songs); новые счётчики/типы событий НЕ заводятся (FR-011). Эндпоинта
-- /api/admin/stats/funnel в коде НЕТ — опираться на него нельзя (WARN Pass 474).
--
-- Границы периода (простые подстановки, подставить фактические даты при выполнении):
--   :start   — фактический старт акции (день запуска; registeredFrom промо-правила);
--   :end     — 2027-01-12 23:59 МСК (конец акции);
--   baseline — 30 дней до :start;
--   пост-период — до ~2 недель после 12 января (отчёт собирается 13.01 и через 2 недели).
-- Выполнение запросов — после окончания акции, по решению лида (агент implement не выполняет).

-- 1. Регистрации за период акции (+ сравнение с baseline 30 дней до старта):
SELECT count(*) AS registrations_during_promo
FROM tbl_site_users
WHERE created_at >= :start AND created_at <= :end;

SELECT count(*) AS registrations_baseline_30d
FROM tbl_site_users
WHERE created_at >= (:start - INTERVAL '30 days') AND created_at < :start;

-- 2. Начисления бонусных дней (+12) — count маркерных строк (= число получивших бонус,
--    решение KARAOKE-484); контроль — суммарный сдвиг site_premium_until:
SELECT count(*) AS bonus_granted
FROM tbl_subscriptions
WHERE order_id = 'bonus-484';

SELECT count(*) AS bonus_markers_total,
       sum(period_days) AS bonus_days_total
FROM tbl_subscriptions
WHERE order_id = 'bonus-484' AND status = 'CANCELED';

-- 3. Прослушивания в период акции (главная метрика «доступа всей коллекции»):
--    всего и отдельно по premium-only песням (tbl_songs.exclusive = true; колонка
--    непереносима в сущность Song — читается только сырым SQL, Song.kt:7394).
SELECT count(*) AS plays_total
FROM tbl_events
WHERE event_type = 'player'
  AND link_type IN ('play', 'ended')
  AND last_update >= :start AND last_update <= :end;

SELECT count(*) AS plays_premium_only
FROM tbl_events e
JOIN tbl_songs s ON s.id = e.song_id
WHERE e.event_type = 'player'
  AND e.link_type IN ('play', 'ended')
  AND e.last_update >= :start AND e.last_update <= :end
  AND s.exclusive = true;

-- Baseline для сравнения (30 дней до старта) — тот же фильтр:
SELECT count(*) AS plays_total_baseline
FROM tbl_events
WHERE event_type = 'player'
  AND link_type IN ('play', 'ended')
  AND last_update >= (:start - INTERVAL '30 days') AND last_update < :start;

-- 4. Трафик главной (прокси визитов) по дням; период акции vs 30 дней до:
SELECT date_trunc('day', last_update) AS day, count(*) AS main_hits
FROM tbl_events
WHERE event_type = 'callRest' AND rest_name = 'main'
  AND last_update >= :start AND last_update <= :end
GROUP BY 1
ORDER BY 1;

SELECT date_trunc('day', last_update) AS day, count(*) AS main_hits
FROM tbl_events
WHERE event_type = 'callRest' AND rest_name = 'main'
  AND last_update >= (:start - INTERVAL '30 days') AND last_update < :start
GROUP BY 1
ORDER BY 1;

-- 5. Продажи подписок: всего за период акции и после; отдельно — продажи со скидкой
--    30% после 13 января (прямая метрика моста, решение владельца №5). promo_applied —
--    строка имени правила (Subscription.promoApplied); для моста — имя промо-правила
--    (создаётся в админке; подставить фактическое имя, например 'New Year Bridge 30').
SELECT count(*) AS paid_during_promo
FROM tbl_subscriptions
WHERE status = 'PAID'
  AND created_at >= :start AND created_at <= :end;

SELECT count(*) AS paid_bridge_30_percent
FROM tbl_subscriptions
WHERE status = 'PAID'
  AND promo_applied <> ''
  AND created_at >= '2027-01-13'
  AND promo_applied = :bridge_rule_name;   -- имя правила моста из админки

-- 6. Конверсия «регистрация в период акции → покупка после 12 января»
--    (целевой ориентир baseline ~14% от регистраций, growth-audit):
WITH reg_in_promo AS (
  SELECT id FROM tbl_site_users
  WHERE created_at >= :start AND created_at <= :end
)
SELECT count(DISTINCT r.id) AS registered_in_promo,
       count(DISTINCT s.site_user_id) AS purchased_after_promo
FROM reg_in_promo r
LEFT JOIN tbl_subscriptions s
  ON s.site_user_id = r.id
 AND s.status = 'PAID'
 AND s.created_at > :end
GROUP BY ();

-- Что НЕ делать (answer-488):
-- - не заводить новые EventType/счётчики — все метрики покрыты существующими таблицами;
-- - не опираться на /api/admin/stats/funnel — эндпоинта нет в коде;
-- - боты: фильтры в tbl_site_users/tbl_subscriptions не нужны (реальные записи);
--   в tbl_events для честного сравнения периодов использовать тот же фильтр, что и в baseline.