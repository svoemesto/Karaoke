package com.svoemesto.karaokeapp.services.yandexmusic

import com.svoemesto.karaokeapp.model.AlbumType

/**
 * Классификация релиза Яндекс-Музыки для таблиц и имени папки альбома.
 *
 * `type` из metadata API содержит `single`, `compilation`, `live` и т.п.; для многих
 * концертных записей тип пуст, но `version` или название содержат `Live`/«Концерт».
 * Классификация не меняет исходные значения — только вычисляет подпись для оператора
 * и суффикс папки для сингла.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
object YandexMusicReleaseKind {
    /** Является ли релиз синглом (по `type` Яндекс-Музыки). */
    fun isSingle(releaseType: String?): Boolean = releaseType?.trim().orEmpty().equals("single", ignoreCase = true)

    /**
     * Является ли релиз концертной записью: явный `type=live/concert` либо маркер
     * `Live`/«Концерт» в `version` или названии альбома.
     */
    fun isConcert(
        releaseType: String?,
        version: String?,
        title: String?,
    ): Boolean {
        val type = releaseType?.trim().orEmpty()
        if (type.equals("live", ignoreCase = true) || type.equals("concert", ignoreCase = true)) return true
        return containsConcertMarker(version) || containsConcertMarker(title)
    }

    /** Подпись типа релиза для таблицы; пустая строка — тип не определён. */
    fun label(
        releaseType: String?,
        version: String?,
        title: String?,
    ): String {
        val type = releaseType?.trim().orEmpty()
        return when {
            isSingle(type) -> "сингл"
            isConcert(type, version, title) -> "концертная запись"
            type.equals("compilation", ignoreCase = true) -> "сборник"
            type.isNotEmpty() -> type
            else -> ""
        }
    }

    /**
     * Название альбома для папки: к синглу добавляется ` (сингл)`, если суффикса ещё нет.
     * Для остальных типов название не меняется.
     */
    fun albumFolderTitle(
        albumTitle: String,
        releaseType: String?,
    ): String {
        val base = albumTitle.trim()
        val suffix = " (сингл)"
        return if (isSingle(releaseType) && !base.endsWith(suffix, ignoreCase = true)) base + suffix else base
    }

    /**
     * Тип альбома каталога (`tbl_albums.album_type`) по метаданным Яндекса:
     * сингл → `SINGLE`, концертная запись → `LIVE`, сборник → `COMPILATION`,
     * остальное → `STUDIO` (значение по умолчанию каталога).
     */
    fun albumType(
        releaseType: String?,
        version: String?,
        title: String?,
    ): AlbumType {
        val type = releaseType?.trim().orEmpty()
        return when {
            isSingle(type) -> AlbumType.SINGLE
            isConcert(type, version, title) -> AlbumType.LIVE
            type.equals("compilation", ignoreCase = true) -> AlbumType.COMPILATION
            else -> AlbumType.STUDIO
        }
    }

    private fun containsConcertMarker(value: String?): Boolean {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return false
        if (text.contains("концерт", ignoreCase = true)) return true
        return Regex("(?i)(^|[^a-z])live([^a-z]|$)").containsMatchIn(text)
    }
}
