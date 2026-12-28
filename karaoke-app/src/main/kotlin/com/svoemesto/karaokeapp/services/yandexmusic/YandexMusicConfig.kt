package com.svoemesto.karaokeapp.services.yandexmusic

import java.nio.file.Path
import java.nio.file.Paths

/**
 * Константы и лимиты подсистемы скачивания Яндекс.Музыки (спека 800, KARAOKE-480).
 *
 * Значения подписи/заголовка взяты из открытых источников (см.
 * `specs/800-yandex-music-downloader/research.md` R-003) и вынесены в один объект:
 * при обновлении Яндекс.Музыки их меняют в одном месте. Содержимое токена и ключи
 * расшифровки сюда не входят и нигде не логируются.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
object YandexMusicConfig {
    /** Файл OAuth-токена владельца (вне репозитория, права 600). */
    const val TOKEN_FILE: String = "/sm-karaoke/system/yandex_music_token.txt"

    /** Корень скачанных файлов в admin-контейнере. */
    const val ROOT_FOLDER: String = "/sm-karaoke/work/yandex-music"

    /** Metadata API (anonymous): `direct-albums`, `with-tracks` (research-472). */
    const val METADATA_BASE_URL: String = "https://api.music.yandex.ru"

    /** Download API (OAuth): `get-file-info` (research-470/473). */
    const val DOWNLOAD_BASE_URL: String = "https://api.music.yandex.net"

    /** Десктопный клиентский заголовок и ключ подписи (research-470/473). */
    const val DESKTOP_CLIENT: String = "YandexMusicDesktopAppWindows/5.95.0"
    const val DESKTOP_SIGN_KEY: String = "kzqU4XhfCaY6B6JTHODeq5"

    /** Android-клиент и ключ подписи для запроса текста трека. */
    const val ANDROID_CLIENT: String = "YandexMusicAndroid/24023621"
    const val LYRICS_SIGN_KEY: String = "p93jhgh689SBReK6ghtw62"

    const val USER_AGENT: String = "Yandex-Music-API"

    /** Публичный OAuth client id Яндекс.Музыки (без секрета). */
    const val OAUTH_CLIENT_ID: String = "23cabbbdc6cd418abb4b39c32c41195d"

    /** Запрашиваемые кодеки в порядке предпочтения (сервер выбирает сам). */
    const val LOSSLESS_CODECS: String = "flac,flac-mp4,aac-mp4,he-aac-mp4,aac,he-aac,mp3"

    /** Transport для зашифрованного потока. */
    const val TRANSPORT_ENCRAW: String = "encraw"

    /** Кодеки, которые считаются успешной lossless-загрузкой. */
    val LOSSLESS_SUCCESS_CODECS: Set<String> = setOf("flac", "flac-mp4")

    /** Качество полного mp3-трека, которое Яндекс отдаёт при отсутствии lossless. */
    const val FALLBACK_QUALITY: String = "nq"

    /** Кодеки fallback-загрузки: полный mp3, не preview. */
    val FALLBACK_SUCCESS_CODECS: Set<String> = setOf("mp3")

    /** Кодеки сырого AAC-потока без контейнерной обёртки. */
    val RAW_AAC_CODECS: Set<String> = setOf("aac", "he-aac")

    /** Проверить, что ответ сервера — lossless-вариант. */
    fun isLosslessDownload(
        quality: String,
        codec: String,
    ): Boolean = quality == "lossless" && codec.lowercase() in LOSSLESS_SUCCESS_CODECS

    /** Проверить, что ответ сервера — полный mp3 при отсутствии lossless. */
    fun isFallbackDownload(
        quality: String,
        codec: String,
    ): Boolean = quality == FALLBACK_QUALITY && codec.lowercase() in FALLBACK_SUCCESS_CODECS

    /**
     * Ответ сервера допустим, если это не preview и указан непустой кодек.
     * Конкретный формат дальше проверяется по контейнеру и через `ffprobe`,
     * после чего любой поддерживаемый ffmpeg результат конвертируется в нативный FLAC.
     */
    fun isAcceptedDownload(
        quality: String,
        codec: String,
    ): Boolean = quality.isNotBlank() && !quality.trim().equals("preview", ignoreCase = true) && codec.isNotBlank()

    /**
     * Итоговый формат файла приложения: после загрузки lossless-контейнер
     * конвертируется в нативный FLAC (FR-015/FR-023).
     */
    const val FINAL_AUDIO_CODEC: String = "flac"

    /** Размер обложки, подставляемый вместо `%%` в `coverUri`. */
    const val COVER_SIZE: String = "1000x1000"

    /** Файл обложки в папке альбома. */
    const val COVER_FILE_NAME: String = "cover.jpg"

    /** Расширение файла текста песни рядом с аудиофайлом. */
    const val SONGTEXT_EXTENSION: String = "songtext"

    /** HTTP-таймауты (connect/read) для клиента Яндекс.Музыки. */
    const val CONNECT_TIMEOUT_MS: Long = 10_000

    const val READ_TIMEOUT_MS: Long = 30_000

    /**
     * Таймаут чтения медиафайла (FLAC/FLAC-MP4 скачиваются целиком в память; общий
     * `READ_TIMEOUT_MS=30s` в Java `HttpRequest.timeout` покрывает и чтение тела, что
     * обрывает большие lossless-файлы). Метаданные остаются на `READ_TIMEOUT_MS`.
     *
     * @see knowledge/product/features/yandex-music-downloader.md
     */
    const val MEDIA_READ_TIMEOUT_MS: Long = 300_000

    /** Максимальное число попыток на 429/5xx/сетевых сбоях. */
    const val MAX_ATTEMPTS: Int = 4

    /** Базовая пауза backoff (мс): 2s, 4s, 8s между попытками. */
    const val BACKOFF_BASE_MS: Long = 2_000

    /** Максимальное число страниц `direct-albums` (защита от бесконечной пагинации). */
    const val MAX_ALBUM_PAGES: Int = 20

    /** Размер страницы `direct-albums`. */
    const val ALBUM_PAGE_SIZE: Int = 100

    /** Максимальная длина имени файла (байт UTF-8). */
    const val MAX_FILE_NAME_BYTES: Int = 255

    /** Период опроса свойств расписанием (fixedDelay), мс. */
    const val SCHEDULER_TICK_MS: Long = 60_000

    fun rootPath(): Path = Paths.get(ROOT_FOLDER)
}
