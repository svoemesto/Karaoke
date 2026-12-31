package com.svoemesto.karaokeweb.dto

import com.svoemesto.karaokeapp.model.AlbumType
import com.svoemesto.karaokeapp.model.Zakroma
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * DTO для zakroma album songs public: сериализуемое представление для API/UI.
 *
 * @see AGENTS.md
 *
 * Поля `idStatus` и `contentReady` (Pass 239, specs/239-zakroma-author-songs-batch-render) добавлены,
 * чтобы фронт мог отрисовать иконку плеера без per-row readiness-запроса (см. ранее
 * `usePlayerReadiness.load(ids)` — он валил сайт на крупных авторах, ~2500 песен).
 *
 * @property idStatus статус по lifecycle (0..6, specs/022-song-status-lifecycle). ≥6 для публичного
 *   плеера.
 * @property contentReady `song.isContentReady` — персистентные флаги из tbl_songs (Pass 100,
 *   deploy/karaoke-db/26_player_readiness_flags.sql). true = можно открыть плеер (stem +
 *   picture + markers, idStatus >= 6). Используется иконкой плеера как «contentReadyState === 'ready'».
 */
data class ZakromaAlbumSongPublicDto(
    val id: Long,
    val track: Long,
    val songName: String,
    val onAir: Boolean,
    val datePublish: String,
    // null, если дата эфира вообще не назначена — см. Zakroma.kt ZakromaAlbumSong.airTimestamp
    val airTimestamp: Long?,
    val songSubscriptionAvailable: Boolean,
    // specs/143-song-free-access-window
    val alwaysFree: Boolean,
    val freelyAvailableNow: Boolean,
    val freeAccessWindowEndText: String?,
    // Pass 239 (specs/239-zakroma-author-songs-batch-render): иконка плеера без per-row readiness.
    // `idStatus` — Long для совместимости с `Song.idStatus` (см. Song.kt).
    val idStatus: Long = 0L,
    val contentReady: Boolean = false,
    // specs/293-skip-author-toggle: true, если песня имеет тег SKIP в `tbl_songs.tags`.
    // Используется UI karaoke-public для условного рендера бейджа «SKIP» в карточке песни
    // (только для пользователей с canWorkWithSkipped=true).
    val contentRemoved: Boolean = false,
)

/**
 * DTO для zakroma album public: сериализуемое представление для API/UI.
 *
 * @see AGENTS.md
 */
data class ZakromaAlbumPublicDto(
    // specs/356-zakroma-albums-by-author (FR-003): ID реального альбома (`tbl_albums.id`).
    // Используется для query-параметра `?album=` на /zakroma/{authorId}. 0 для legacy
    // `song_album`-виртуальных альбомов (без FK); для них фильтр по ?album= не работает.
    val albumId: Long = 0,
    val albumName: String,
    val year: Long,
    val albumPictureUrl: String,
    val albumSettings: List<ZakromaAlbumSongPublicDto>,
    // "studio"/"live"/"compilation"/"bootleg" (AlbumType.dbValue) — "studio" по умолчанию, если
    // песни альбома ещё не привязаны к реальному Album (specs/011-album-song-rename).
    val albumType: String,
    // Каноническая русская подпись типа (AlbumType.description), показывается под названием
    // альбома — единый источник правды, фронт не хранит собственную RU-мапу (FR-018).
    val albumTypeLabel: String = "",
    // Описание/короткое описание/предупреждение альбома (specs/012-entity-description-fields).
    val description: String = "",
    val shortDescription: String = "",
    val warning: String = "",
)

/**
 * Сводка по одному типу альбома для переключателя "по группам"/кнопок быстрого фильтра на
 * Закромах — только типы, для которых у автора есть хотя бы один альбом (FR-025/FR-026).
 *
 * @see specs/012-entity-description-fields/spec.md
 */
data class AlbumTypeSummaryDto(
    val dbValue: String,
    val groupLabel: String,
    val filterLabel: String,
    val count: Int,
)

/**
 * DTO для zakroma public: сериализуемое представление для API/UI.
 *
 * @see AGENTS.md
 */
data class ZakromaPublicDto(
    val author: String,
    val authorPictureUrl: String,
    val albums: List<ZakromaAlbumPublicDto>,
    // Описание/короткое описание/предупреждение автора (specs/012-entity-description-fields).
    val authorDescription: String = "",
    val authorShortDescription: String = "",
    val authorWarning: String = "",
    // Счётчики альбомов по типу для группировки/быстрых фильтров (FR-023/024/025/026), в порядке
    // AlbumType.ZAKROMA_GROUP_ORDER, только типы с count > 0.
    val albumTypeCounts: List<AlbumTypeSummaryDto> = emptyList(),
    // specs/293-skip-author-toggle: true — автор помечен `tbl_authors.skip = TRUE`,
    // false — не помечен, null — состояние SKIP этому пользователю не раскрывается.
    // UI karaoke-public рендерит бейдж «SKIP» только для пользователей с
    // canWorkWithSkipped=true, поэтому для остальных поле null.
    // Контракт одинаков для REST и NDJSON-стрима (см. `fromZakroma`).
    val authorSkip: Boolean? = null,
) {
    companion object {
        /**
         * @param canSeeSkipped право видеть SKIP-контент (`canWorkWithSkipped`).
         *   false → `authorSkip` не раскрывается (null) — как в NDJSON-стриме.
         */
        fun fromZakroma(
            list: List<Zakroma>,
            canSeeSkipped: Boolean = false,
            // KARAOKE-489 (косметическая правка каталога): флаг акции «весь каталог бесплатно
            // до freeAccessUntil». Контроллер считает его ОДИН раз на запрос и передаёт сюда.
            // Во время акции premium/exclusive песни в Закромах показываются как бесплатно
            // доступные (зелёная иконка плеера, не «демо»). Прослушивание и без правки открыто
            // общим гейтом (PlayerAccessService); правка только про отображение.
            catalogFreeActive: Boolean = false,
        ): List<ZakromaPublicDto> =
            list.map { zak ->
                ZakromaPublicDto(
                    author = zak.author,
                    authorPictureUrl =
                        if (zak.picturePreviewFileName.isNotEmpty()) {
                            "/api/public/picture?file=${URLEncoder.encode(zak.picturePreviewFileName, StandardCharsets.UTF_8)}"
                        } else {
                            ""
                        },
                    authorDescription = zak.authorDescription,
                    authorShortDescription = zak.authorShortDescription,
                    authorWarning = zak.authorWarning,
                    // specs/293-skip-author-toggle: прокидываем флаг `tbl_authors.skip` для UI-бейджа.
                    // Только тем, кому положено видеть SKIP: иначе это раскрытие скрытого
                    // автора обычному посетителю (в NDJSON-стриме правило такое же).
                    authorSkip = if (canSeeSkipped) zak.authorSkip else null,
                    albumTypeCounts =
                        zak.albums
                            .groupingBy { it.albumType }
                            .eachCount()
                            .let { counts ->
                                AlbumType.ZAKROMA_GROUP_ORDER.mapNotNull { type ->
                                    val count = counts[type.dbValue] ?: 0
                                    if (count <= 0) {
                                        null
                                    } else {
                                        AlbumTypeSummaryDto(
                                            dbValue = type.dbValue,
                                            groupLabel = type.groupLabel,
                                            filterLabel = type.filterLabel,
                                            count = count,
                                        )
                                    }
                                }
                            },
                    albums =
                        zak.albums.map { alb ->
                            ZakromaAlbumPublicDto(
                                albumId = alb.albumId,
                                albumName = alb.albumName,
                                year = alb.year,
                                albumPictureUrl =
                                    if (alb.picturePreviewFileName.isNotEmpty()) {
                                        "/api/public/picture?file=${URLEncoder.encode(alb.picturePreviewFileName, StandardCharsets.UTF_8)}"
                                    } else {
                                        ""
                                    },
                                albumSettings =
                                    alb.albumSongs.map { s ->
                                        ZakromaAlbumSongPublicDto(
                                            id = s.id,
                                            track = s.track,
                                            songName = s.songName,
                                            onAir = s.onAir,
                                            datePublish = s.datePublish,
                                            airTimestamp = s.airTimestamp,
                                            songSubscriptionAvailable = s.songSubscriptionAvailable,
                                            alwaysFree = s.alwaysFree,
                                            freelyAvailableNow = s.freelyAvailableNow || catalogFreeActive,
                                            freeAccessWindowEndText = s.freeAccessWindowEndText,
                                            // Pass 239 (specs/239-zakroma-author-songs-batch-render):
                                            // иконка плеера без per-row readiness.
                                            idStatus = s.idStatus,
                                            contentReady = s.contentReady,
                                            // specs/293-skip-author-toggle: бейдж SKIP в UI.
                                            contentRemoved = s.contentRemoved,
                                        )
                                    },
                                albumType = alb.albumType,
                                albumTypeLabel = alb.albumTypeLabel,
                                description = alb.description,
                                shortDescription = alb.shortDescription,
                                warning = alb.warning,
                            )
                        },
                )
            }
    }
}
