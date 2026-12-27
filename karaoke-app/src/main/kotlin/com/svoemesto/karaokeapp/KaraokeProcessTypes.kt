package com.svoemesto.karaokeapp

/**
 * Перечисление возможных значений для karaoke process types.
 *
 * @see archive/docs/features/dual-db-sync.md
 */
enum class KaraokeProcessTypes {
    NONE,
    MELT_LYRICS,
    MELT_KARAOKE,
    MELT_CHORDS,
    MELT_TABS,
    DEMUCS2,
    DEMUCS5,
    SHEETSAGE,
    SHEETSAGE2,
    FF_720_KAR,
    FF_720_LYR,
    SYMLINK,
    SMARTCOPY,
    COPY_TO_STORE_LYRICS,
    COPY_TO_STORE_KARAOKE,

//    FF_MP3_KAR,
//    FF_MP3_LYR,
    FF_MP3_ACCOMPANIMENT,
    FF_MP3_VOCAL,
    FF_MP3_DRUMS,
    FF_MP3_BASS,
    FF_MP3_OTHER,
    KEY_BPM_FROM_FILE,
    UPLOAD_TO_LOCAL_STORE,
    UPLOAD_TO_REMOTE_STORE,
    RENDER_MP4_LYRICS,
    RENDER_MP4_KARAOKE,
    RENDER_MP4_CHORDS,
    RENDER_MP4_TABS,
    RENDER_MP4_DEMO,
//    RECODE_48000,

    // Автоматическая расстановка маркеров через forced-alignment (alignment-ml/serve.py) - фоновый
    // аналог кнопки «Точные маркеры» в SubsEdit, но для ВСЕХ голосов песни сразу и без ручного
    // подтверждения. См. Utils.executeForcedAlignMarkers.
    FORCED_ALIGN_MARKERS,

    // Премиум-фича «Создать минусовку из аудиофайла» (StemJob, tbl_stem_jobs) — тот же демукс, что и
    // DEMUCS2/DEMUCS5, но для произвольного файла, загруженного пользователем публичного сайта, а не
    // для Song/песни (songId=0). См. StemJobProcessing.kt.
    STEM_JOB_DEMUCS2,
    STEM_JOB_DEMUCS5,

    // KARAOKE-429 (спека 739): фоновая каскадная уборка артефактов удалённой песни.
    // Задание ставится в lane THREAD_LANE_LIGHT_BACKGROUND (-1): операция сетевая и
    // файловая, не тяжёлый рендер. Аргументы:
    // ["runFunctionWithArgs", "songDeleteCleanup", "songId=<id>", "runId=<runId>"].
    SONG_DELETE_CLEANUP,

    // KARAOKE-480 (спека 800): скачивание альбома Яндекс.Музыки в lossless.
    // Задача = один альбом, одношаговый кортеж:
    // ["runFunctionWithArgs", "yandexMusicDownload", "albumId=<id>", "authorId=<Author.id>"].
    // Два выделенных lane 3/4 (THREAD_LANE_YANDEX_MUSIC_A/B) дают максимум 2 загрузок.
    YANDEX_MUSIC_DOWNLOAD,
}
