-- KARAOKE-480 (спека 800 «Скачивание треков Яндекс.Музыки»), FR-008/FR-021/FR-025.
--
-- Две локальные таблицы admin-машины:
--   tbl_yandex_music_known_albums — множество известных album.id на автора (новизна/baseline);
--   tbl_yandex_music_tracks      — реестр треков (глобальный дедуп по track.id, claim загрузки).
--
-- НЕ участвуют в LOCAL<->SERVER sync (Out of Scope: реестр и пути admin-машины):
-- в SyncRegistry не добавляются, sync-флаги не требуются. FK на tbl_authors намеренно нет
-- (локальные таблицы, ручное скачивание может идти с author_id = 0).
--
-- Статус трека: DOWNLOADING (активный claim процесса process_id; claimed_at),
-- DOWNLOADED, SKIPPED, ERROR. DOWNLOADING НЕ является успешной загрузкой.
--
-- Применять вручную на LOCAL-БД админской машины (karaoke-app на проде не разворачивается;
-- см. knowledge/system/infra/sql-migrations.md). Идемпотентно: повторное применение
-- ничего не ломает, initdb-цепочка deploy/karaoke-db/ должна проходить с нуля.

-- ==========================================================================================
-- tbl_yandex_music_known_albums
-- ==========================================================================================
CREATE TABLE IF NOT EXISTS public.tbl_yandex_music_known_albums (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    author_id bigint NOT NULL DEFAULT 0,
    album_id bigint NOT NULL,
    title varchar(512) NOT NULL DEFAULT '',
    year int NOT NULL DEFAULT 0,
    release_date timestamp without time zone,
    meta_type varchar(32) NOT NULL DEFAULT 'music',
    baseline boolean NOT NULL DEFAULT false,
    discovered_at timestamp without time zone NOT NULL DEFAULT now(),
    last_seen_at timestamp without time zone NOT NULL DEFAULT now(),
    recordhash varchar(32) NOT NULL DEFAULT ''
);

CREATE UNIQUE INDEX IF NOT EXISTS uniq_tbl_yandex_music_known_albums_author_album
    ON public.tbl_yandex_music_known_albums (author_id, album_id);

CREATE INDEX IF NOT EXISTS idx_tbl_yandex_music_known_albums_album_id
    ON public.tbl_yandex_music_known_albums (album_id);

CREATE INDEX IF NOT EXISTS idx_tbl_yandex_music_known_albums_author_id
    ON public.tbl_yandex_music_known_albums (author_id);

CREATE INDEX IF NOT EXISTS idx_tbl_yandex_music_known_albums_recordhash
    ON public.tbl_yandex_music_known_albums (recordhash);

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
        COALESCE(NEW.baseline::TEXT, '') ||
        COALESCE(NEW.discovered_at::TEXT, '') ||
        COALESCE(NEW.last_seen_at::TEXT, '')
    );
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS update_recordhash_yandex_music_known_albums_trigger ON public.tbl_yandex_music_known_albums;
CREATE TRIGGER update_recordhash_yandex_music_known_albums_trigger
    BEFORE INSERT OR UPDATE ON public.tbl_yandex_music_known_albums
    FOR EACH ROW EXECUTE FUNCTION public.update_tbl_yandex_music_known_albums_recordhash();

COMMENT ON TABLE public.tbl_yandex_music_known_albums IS
    'Известные album.id Яндекс.Музыки по авторам: новизна (album.id) и baseline. Локальная таблица админ-машины, не в sync.';

-- ==========================================================================================
-- tbl_yandex_music_tracks
-- ==========================================================================================
CREATE TABLE IF NOT EXISTS public.tbl_yandex_music_tracks (
    id bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    track_id bigint NOT NULL,
    album_id bigint NOT NULL,
    author_id bigint NOT NULL DEFAULT 0,
    title varchar(512) NOT NULL DEFAULT '',
    file_path varchar(1024) NOT NULL DEFAULT '',
    status varchar(32) NOT NULL DEFAULT 'DOWNLOADING',
    reason text,
    codec varchar(32) NOT NULL DEFAULT '',
    file_size bigint NOT NULL DEFAULT 0,
    downloaded_at timestamp without time zone,
    updated_at timestamp without time zone NOT NULL DEFAULT now(),
    process_id bigint NOT NULL DEFAULT 0,
    claimed_at timestamp without time zone,
    recordhash varchar(32) NOT NULL DEFAULT '',
    CONSTRAINT tbl_yandex_music_tracks_status_chk
        CHECK (status IN ('DOWNLOADING', 'DOWNLOADED', 'SKIPPED', 'ERROR'))
);

CREATE UNIQUE INDEX IF NOT EXISTS uniq_tbl_yandex_music_tracks_track_id
    ON public.tbl_yandex_music_tracks (track_id);

CREATE INDEX IF NOT EXISTS idx_tbl_yandex_music_tracks_album_id
    ON public.tbl_yandex_music_tracks (album_id);

CREATE INDEX IF NOT EXISTS idx_tbl_yandex_music_tracks_author_id
    ON public.tbl_yandex_music_tracks (author_id);

CREATE INDEX IF NOT EXISTS idx_tbl_yandex_music_tracks_status
    ON public.tbl_yandex_music_tracks (status);

CREATE INDEX IF NOT EXISTS idx_tbl_yandex_music_tracks_process_id
    ON public.tbl_yandex_music_tracks (process_id);

CREATE INDEX IF NOT EXISTS idx_tbl_yandex_music_tracks_recordhash
    ON public.tbl_yandex_music_tracks (recordhash);

CREATE OR REPLACE FUNCTION public.update_tbl_yandex_music_tracks_recordhash() RETURNS trigger
    LANGUAGE plpgsql
AS $$
BEGIN
    NEW.recordhash = md5(
        COALESCE(NEW.id::TEXT, '') ||
        COALESCE(NEW.track_id::TEXT, '') ||
        COALESCE(NEW.album_id::TEXT, '') ||
        COALESCE(NEW.author_id::TEXT, '') ||
        COALESCE(NEW.title, '') ||
        COALESCE(NEW.file_path, '') ||
        COALESCE(NEW.status, '') ||
        COALESCE(NEW.reason, '') ||
        COALESCE(NEW.codec, '') ||
        COALESCE(NEW.file_size::TEXT, '') ||
        COALESCE(NEW.downloaded_at::TEXT, '') ||
        COALESCE(NEW.updated_at::TEXT, '') ||
        COALESCE(NEW.process_id::TEXT, '') ||
        COALESCE(NEW.claimed_at::TEXT, '')
    );
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS update_recordhash_yandex_music_tracks_trigger ON public.tbl_yandex_music_tracks;
CREATE TRIGGER update_recordhash_yandex_music_tracks_trigger
    BEFORE INSERT OR UPDATE ON public.tbl_yandex_music_tracks
    FOR EACH ROW EXECUTE FUNCTION public.update_tbl_yandex_music_tracks_recordhash();

COMMENT ON TABLE public.tbl_yandex_music_tracks IS
    'Реестр треков Яндекс.Музыки: track.id UNIQUE (глобальный дедуп), статус DOWNLOADING/DOWNLOADED/SKIPPED/ERROR, claim-поля process_id/claimed_at. Локальная таблица админ-машины, не в sync.';
