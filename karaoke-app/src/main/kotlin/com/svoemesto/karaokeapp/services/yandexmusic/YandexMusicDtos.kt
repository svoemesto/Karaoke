package com.svoemesto.karaokeapp.services.yandexmusic

/**
 * Альбом Яндекс.Музыки из `direct-albums`/`with-tracks` (FR-006/FR-009).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicAlbum(
    val id: Long,
    val title: String,
    val metaType: String,
    val year: Int,
    val type: String? = null,
    val version: String? = null,
    val releaseDate: String? = null,
    val coverUri: String? = null,
    val trackCount: Int = 0,
    val artists: List<YandexMusicArtist> = emptyList(),
)

/** Исполнитель в ответах Яндекс.Музыки. */
data class YandexMusicArtist(
    val id: Long? = null,
    val name: String = "",
)

/**
 * Трек Яндекс.Музыки (из `with-tracks`/`POST /tracks`).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicTrackInfo(
    val id: Long,
    val title: String,
    val type: String = "music",
    val artists: List<YandexMusicArtist> = emptyList(),
    val albumTitle: String = "",
    val albumYear: Int = 0,
    val releaseDate: String? = null,
    val trackNumber: Int = 0,
    val version: String? = null,
    val coverUri: String? = null,
    val durationMs: Long = 0,
    val available: Boolean? = null,
) {
    val isMusic: Boolean get() = type.equals("music", ignoreCase = true)
}

/**
 * Альбом с треками (`with-tracks`).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicAlbumTracks(
    val album: YandexMusicAlbum,
    val tracks: List<YandexMusicTrackInfo>,
)

/**
 * Ответ `get-file-info` после проверки фактического качества.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicFileInfo(
    val trackId: Long,
    val quality: String,
    val codec: String,
    val bitrate: Int,
    val transport: String,
    val key: String?,
    val urls: List<String>,
)

/**
 * Вид ошибки клиента Яндекс.Музыки (FR-014/FR-020).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
enum class YandexMusicErrorKind {
    AUTH_REQUIRED,
    RETRYABLE,
    NOT_FOUND,
    NO_LOSSLESS,
    UNAVAILABLE,
    EXPIRED_LINK,
    INVALID_RESPONSE,
}

/**
 * Ошибка клиента Яндекс.Музыки. Сообщение — без токенов/подписанных URL/ключей.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicApiException(
    val kind: YandexMusicErrorKind,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
