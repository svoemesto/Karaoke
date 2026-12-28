package com.svoemesto.karaokeapp.controllers.dto

/**
 * DTO админ-API Яндекс.Музыки (контракт `specs/800-yandex-music-downloader/contracts/api-admin.md`).
 *
 * Секреты (токен, подписанные URL, ключ расшифровки) в DTO не входят.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicTokenDto(
    val status: String,
    val message: String = "",
    val instruction: String = "",
)

/**
 * Настройки Яндекс.Музыки (KaraokeProperties).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicSettingsDto(
    val autoDownload: Boolean = false,
    val periodicCheck: Boolean = false,
    val intervalMinutes: Int = 60,
)

/**
 * Watched-автор с непустым `ymId` (без фильтра `skip`).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicWatchedAuthorDto(
    val id: Long,
    val author: String,
    val ymId: String,
)

/**
 * Альбом в ручном списке проверки.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicAlbumDto(
    val albumId: Long,
    val title: String,
    val year: Int,
    val type: String = "",
    val version: String = "",
    val typeLabel: String = "",
    val releaseDate: String?,
    val metaType: String,
    val trackCount: Int,
    val known: Boolean,
    val baseline: Boolean,
    val downloadState: String,
    val processId: Long? = null,
    val localAlbumId: Long? = null,
    val message: String = "",
)

/**
 * Ответ `POST /api/yandex-music/authors/{id}/check`.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicCheckResponse(
    val authorId: Long,
    val author: String,
    val baselineInitialized: Boolean,
    val newAlbumIds: List<Long>,
    val enqueuedProcessIds: List<Long>,
    val albums: List<YandexMusicAlbumDto>,
)

/**
 * Сводка по альбомам для страницы `/yandex-music`.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicDownloadSummaryDto(
    val albumId: Long,
    val title: String,
    val authorId: Long,
    val authorName: String,
    val year: Int,
    val type: String = "",
    val version: String = "",
    val typeLabel: String = "",
    val status: String,
    val processId: Long?,
    val percentage: Double?,
    val downloaded: Int,
    val skipped: Int,
    val failed: Int,
    val total: Int,
    val lastError: String,
    val updatedAt: String,
    val localAlbumId: Long? = null,
    val localAlbumName: String = "",
    val linkedTracks: Int = 0,
)

/**
 * Запрос `POST /api/yandex-music/settings`.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicSettingsRequest(
    val autoDownload: Boolean? = null,
    val periodicCheck: Boolean? = null,
    val intervalMinutes: Int? = null,
)

/**
 * Запрос `POST /api/yandex-music/albums/resolve-download`.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicResolveDownloadRequest(
    val ref: String? = null,
    val authorId: Long? = null,
    val addToCatalog: Boolean = false,
)

/**
 * Известный Яндекс-альбом с состоянием привязки к каталогу (спека 805).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicKnownAlbumLinkDto(
    val authorId: Long,
    val albumId: Long,
    val title: String,
    val year: Int,
    val type: String = "",
    val version: String = "",
    val typeLabel: String = "",
    val baseline: Boolean,
    val localAlbumId: Long? = null,
    val localAlbumName: String = "",
    val localAuthorName: String = "",
    val downloadedTracks: Int = 0,
    val linkedTracks: Int = 0,
)

/**
 * Зарегистрированный Яндекс-трек с состоянием привязки к каталогу (спека 805).
 */
data class YandexMusicTrackLinkDto(
    val trackId: Long,
    val title: String,
    val status: String,
    val localSongId: Long? = null,
    val localSongName: String = "",
)

/** Ручная привязка альбома (спека 805). */
data class YandexMusicLinkAlbumRequest(
    val authorId: Long? = null,
    val localAlbumId: Long? = null,
)

/** Ручная привязка трека (спека 805). */
data class YandexMusicLinkTrackRequest(
    val localSongId: Long? = null,
)

/** Вариант локального альбома для ручной привязки (спека 805). */
data class YandexMusicLocalAlbumDto(
    val id: Long,
    val name: String,
    val year: Int,
    val authorId: Long,
    val authorName: String,
)

/** Вариант локальной песни для ручной привязки (спека 805). */
data class YandexMusicLocalSongDto(
    val id: Long,
    val name: String,
    val trackNumber: Int,
)
