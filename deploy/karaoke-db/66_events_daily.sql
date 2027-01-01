-- KARAOKE-490 / speka 825: суточная агрегация событий трафика tbl_events -> tbl_events_daily.
--
-- Сводная таблица «день x тип события»: одна строка на (day, event_type), переживает 7-дневное
-- окно сырых tbl_events (источник — FR-001/FR-008: агрегат ДОПОЛНЯЕТ сырьё, retention tbl_events
-- НЕ меняется; 02:30 UTC джоб агрегирует завершившийся день ДО очистки 03:00 UTC — FR-002).
-- Кто пишет: EventsDailyAggregationService (karaoke-web, джоб EventsDailyAggregationScheduler,
-- cron 30 2 * * * *, флаг KARAOKE_WEB_EVENTS_DAILY_ENABLED). Кто читает: будущий потребитель —
-- вкладка «тренды» админ-StatsView (отдельная UI-работа вне спеки 825; пока — прямой SQL).
--
-- Колонки:
--   day           date            завершившийся календарный день по UTC-дате tbl_events.last_update
--                                 (граница согласована с cron очистки — решение D-1 спеки);
--   event_type    varchar(255)    значение tbl_events.event_type (ui/player/engagement/callRest/
--                                 clickToLink/legacy play — что есть в данных) либо 'ALL'
--                                 (уникальные посетители за день целиком, FR-006);
--   events        integer         число строк сырых событий за день (для ALL — всего за день);
--   visitors_human integer       уникальные посетители-human по эвристике UA (ниже), FR-005;
--   visitors_bot   integer       уникальные посетители-bot по той же эвристике, FR-005.
--
-- Эвристика бота (в коде, одна реализация на сервис и тесты): регистронезависимое совпадение
-- user_agent с %bot%/%spider%/%crawl%/%render%; смешанный anon_id за день попадает ровно в один
-- счётчик (приоритет bot); null/пустой anon_id — один общий ключ '(anon:none)' за день (D-3/D-4).
--
-- Идемпотентность: джоб пишет INSERT ... ON CONFLICT (day, event_type) DO UPDATE
-- (FR-003/FR-004) — повторный прогон и late-arriving события обновляют строку, не плодят дублей.
-- Пустой день строки не создаёт (решение D-9; отсутствие строки = 0 для потребителя тренда).
--
-- Идемпотентен (CREATE TABLE IF NOT EXISTS; повторный прогон миграции ничего не ломает).
-- Рост: ~6 строк/день (<1 МБ/год, SC-003) — таблица живёт навсегда.

CREATE TABLE public.tbl_events_daily (
    day date NOT NULL,
    event_type character varying(255) NOT NULL,
    events integer NOT NULL DEFAULT 0,
    visitors_human integer NOT NULL DEFAULT 0,
    visitors_bot integer NOT NULL DEFAULT 0
);

ALTER TABLE public.tbl_events_daily OWNER TO postgres;

ALTER TABLE ONLY public.tbl_events_daily
    ADD CONSTRAINT tbl_events_daily_pkey PRIMARY KEY (day, event_type);

CREATE INDEX tbl_events_daily_day_index ON public.tbl_events_daily USING btree (day);