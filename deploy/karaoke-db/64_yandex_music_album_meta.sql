-- KARAOKE-480 follow-up (спека 815): тип релиза и версия альбома Яндекс-Музыки.
--
-- В tbl_yandex_music_known_albums сохраняются дополнительные поля metadata API
-- `type` (single/compilation/live/...) и `version` (подзаголовок «Live», «Remix» и т.п.).
-- Локальные таблицы Яндекс-Музыки не участвуют в sync, но recordhash-триггер обязан
-- включать новые колонки, чтобы изменение метаданных было видно диагностике.
-- Идемпотентно: повторное применение ничего не ломает, initdb-цепочка проходит с нуля.

ALTER TABLE public.tbl_yandex_music_known_albums
    ADD COLUMN IF NOT EXISTS release_type varchar(64) NOT NULL DEFAULT '';

ALTER TABLE public.tbl_yandex_music_known_albums
    ADD COLUMN IF NOT EXISTS version varchar(512) NOT NULL DEFAULT '';

CREATE OR REPLACE FUNCTION public.update_tbl_yandex_music_known_albums_recordhash() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    NEW.recordhash = md5(
        COALESCE(NEW.id::TEXT, '') ||
        COALESCE(NEW.author_id::TEXT, '') ||
        COALESCE(NEW.album_id::TEXT, '') ||
        COALESCE(NEW.title, '') ||
        COALESCE(NEW.year::TEXT, '') ||
        COALESCE(NEW.release_date::TEXT, '') ||
        COALESCE(NEW.meta_type, '') ||
        COALESCE(NEW.release_type, '') ||
        COALESCE(NEW.version, '') ||
        COALESCE(NEW.baseline::TEXT, '') ||
        COALESCE(NEW.discovered_at::TEXT, '') ||
        COALESCE(NEW.last_seen_at::TEXT, '') ||
        COALESCE(NEW.local_album_id::TEXT, '')
    );
    RETURN NEW;
END;
$$;

COMMENT ON COLUMN public.tbl_yandex_music_known_albums.release_type IS
    'Тип релиза из metadata API Яндекс-Музыки: single, compilation, live и т.п.; пусто — не указан.';

COMMENT ON COLUMN public.tbl_yandex_music_known_albums.version IS
    'Подзаголовок/версия альбома из metadata API Яндекс-Музыки (например, Live, Remix).';
