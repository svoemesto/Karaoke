-- KARAOKE-480 follow-up (спека 805, механизм привязки Яндекс.Музыки к каталогу).
--
-- Связь односторонняя: записи локальных таблиц Яндекс.Музыки ссылаются на
-- альбом/трек каталога Karaoke, а не наоборот. В tbl_albums/tbl_songs Яндекс-поля
-- не добавляются: каталог первичен, Яндекс — лишь один из источников.
--
-- NULL — нормальное состояние: у локального альбома/трека может не быть пары в
-- Яндекс.Музыке. При удалении локальной записи ссылка обнуляется (SET NULL).
--
-- Идемпотентно: повторное применение ничего не ломает, initdb-цепочка проходит с нуля.

ALTER TABLE public.tbl_yandex_music_known_albums
    ADD COLUMN IF NOT EXISTS local_album_id bigint NULL;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'fk_yandex_music_known_albums_local_album'
          AND conrelid = 'public.tbl_yandex_music_known_albums'::regclass
    ) THEN
        ALTER TABLE public.tbl_yandex_music_known_albums
            ADD CONSTRAINT fk_yandex_music_known_albums_local_album
            FOREIGN KEY (local_album_id) REFERENCES public.tbl_albums (id) ON DELETE SET NULL;
    END IF;
END;
$$;

CREATE INDEX IF NOT EXISTS idx_tbl_yandex_music_known_albums_local_album_id
    ON public.tbl_yandex_music_known_albums (local_album_id);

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
        COALESCE(NEW.last_seen_at::TEXT, '') ||
        COALESCE(NEW.local_album_id::TEXT, '')
    );
    RETURN NEW;
END;
$$;

COMMENT ON COLUMN public.tbl_yandex_music_known_albums.local_album_id IS
    'Альбом каталога Karaoke (tbl_albums.id), соответствующий этому album.id Яндекса; NULL — не привязан/отсутствует в базе.';

ALTER TABLE public.tbl_yandex_music_tracks
    ADD COLUMN IF NOT EXISTS local_song_id bigint NULL;

DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'fk_yandex_music_tracks_local_song'
          AND conrelid = 'public.tbl_yandex_music_tracks'::regclass
    ) THEN
        ALTER TABLE public.tbl_yandex_music_tracks
            ADD CONSTRAINT fk_yandex_music_tracks_local_song
            FOREIGN KEY (local_song_id) REFERENCES public.tbl_songs (id) ON DELETE SET NULL;
    END IF;
END;
$$;

CREATE INDEX IF NOT EXISTS idx_tbl_yandex_music_tracks_local_song_id
    ON public.tbl_yandex_music_tracks (local_song_id);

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
        COALESCE(NEW.claimed_at::TEXT, '') ||
        COALESCE(NEW.local_song_id::TEXT, '')
    );
    RETURN NEW;
END;
$$;

COMMENT ON COLUMN public.tbl_yandex_music_tracks.local_song_id IS
    'Трек каталога Karaoke (tbl_songs.id), соответствующий этому track.id Яндекса; NULL — уже скачан, но не добавлен/не привязан.';
