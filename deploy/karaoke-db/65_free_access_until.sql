-- KARAOKE-489/483: флаг новогодней акции — бесплатный доступ всей коллекции до даты.
--
-- Ключ `freeAccessUntil` в tbl_public_settings (Postgres key/value — штатная operational-
-- инфраструктура прод-сервера, прецеденты: newsAutoPublishKillSwitch, yandexSmartCaptcha*).
-- Значение — ISO-8601 дата/время в Europe/Moscow (например '2027-01-12T23:59:00');
-- пусто / строка отсутствует = акция ВЫКЛЮЧЕНА (fail-safe, читатель — CatalogFreeAccess,
-- образец fail-safe: News.isNewsAutoPublishKillSwitchActive, News.kt:489-512).
--
-- Периметр (FR-004, спека 564/public-settings-perimeter): ключ НЕ добавляется в PUBLIC_KEYS
-- и НЕ в SECRET_KEYS PublicSettingsWebController — анонимное GET /api/properties/getproperty
-- значение не отдаёт; запись — только через webvue3 /publicsettings (setProperty,
-- X-Internal-Secret + nginx allow-list админ-машины).
--
-- Style: deploy/karaoke-db/07_public_settings.sql. Идемпотентна (ON CONFLICT).
INSERT INTO public.tbl_public_settings (key, value, description) VALUES
    ('freeAccessUntil', '', 'Новогодняя акция: бесплатный доступ всей коллекции до даты (ISO-8601, Europe/Moscow); пусто = акция выключена')
ON CONFLICT (key) DO NOTHING;