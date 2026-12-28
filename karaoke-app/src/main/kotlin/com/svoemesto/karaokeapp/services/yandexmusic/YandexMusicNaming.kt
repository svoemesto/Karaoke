package com.svoemesto.karaokeapp.services.yandexmusic

import java.nio.charset.StandardCharsets

/**
 * Входные данные для построения пути файла трека (FR-023).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicNamingInput(
    val author: String,
    val albumTitle: String,
    val year: Int,
    val trackNumber: Int,
    val trackTitle: String,
    val version: String? = null,
    val extension: String,
    val releaseType: String? = null,
)

/**
 * Именование файлов/путей Яндекс.Музыки по схеме коллекции `/sm-karaoke/done2`
 * (`contracts/file-layout.md`):
 * ```
 * <автор>/<год> - <альбом>/<год> (<NN>) [<автор>] - <Название>.<ext>
 * ```
 *
 * Санитайзинг наследует карту замен [com.svoemesto.karaokeapp.SanitizePath], но
 * СОХРАНЯЕТ `&` и `|` (как в реальной коллекции `/sm-karaoke/done2`) и пробелы —
 * парсер импорта `Song.createFromPath` (пробелы вокруг ` - ` и `[...]`) остаётся
 * совместимым. Один и тот же алгоритм реализован в расширении
 * (`yandex-music-extension/common/naming.js`).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
object YandexMusicNaming {
    /**
     * Санитайзинг одного сегмента пути/имени (без разделителей пути).
     *
     * Замены: `! ? \n \r \t NUL < > ; " / \` и прочие управляющие → `_`;
     * `'` → `` ` ``; `$` → `s`; `*` → `x`; `:` → `-`. `&`, `|` и пробелы сохраняются.
     */
    fun sanitizeSegment(raw: String): String {
        if (raw.isEmpty()) return "_"
        val sb = StringBuilder(raw.length)
        for (c in raw) {
            when {
                c == '!' || c == '?' || c == '\n' || c == '\r' || c == '\t' || c == '\u0000' -> sb.append('_')
                c == '<' || c == '>' || c == ';' || c == '"' || c == '/' || c == '\\' -> sb.append('_')
                c == '&' || c == '|' -> sb.append(c) // отличие от SanitizePath: коллекция их сохраняет
                c == '\'' -> sb.append('`')
                c == '$' -> sb.append('s')
                c == '*' -> sb.append('x')
                c == ':' -> sb.append('-')
                c.isISOControl() -> sb.append('_')
                else -> sb.append(c)
            }
        }
        val trimmed = sb.toString().trim().trimEnd('.')
        return trimmed.ifEmpty { "_" }
    }

    /** Каталог альбома относительно корня: `<автор>/<год> - <альбом>` (или без автора). */
    fun relativeAlbumDir(
        input: YandexMusicNamingInput,
        includeAuthorDir: Boolean = true,
    ): String =
        if (includeAuthorDir) {
            albumDir(input.author, input.year, input.albumTitle, input.releaseType)
        } else {
            albumDirOnly(input.year, input.albumTitle, input.releaseType)
        }

    /** Каталог альбома относительно корня: `<автор>/<год> - <альбом>`. */
    @Suppress("unused")
    fun albumDir(
        author: String,
        year: Int,
        albumTitle: String,
        releaseType: String? = null,
    ): String = "${sanitizeSegment(author)}/$year - ${sanitizeSegment(YandexMusicReleaseKind.albumFolderTitle(albumTitle, releaseType))}"

    /** Каталог альбома без сегмента автора: `<год> - <альбом>` (внутри папки автора). */
    fun albumDirOnly(
        year: Int,
        albumTitle: String,
        releaseType: String? = null,
    ): String = "$year - ${sanitizeSegment(YandexMusicReleaseKind.albumFolderTitle(albumTitle, releaseType))}"

    /** Имя файла без учёта коллизий. */
    fun fileName(input: YandexMusicNamingInput): String {
        val author = sanitizeSegment(input.author)
        val title = sanitizeSegment(input.trackTitle) + (input.version?.takeIf { it.isNotBlank() }?.let { " (${sanitizeSegment(it)})" } ?: "")
        val base = "%d (%02d) [%s] - %s".format(input.year, input.trackNumber, author, title)
        return limitFileName(base, input.extension)
    }

    /**
     * Относительный путь файла трека от корня.
     *
     * @param collisionTrackId не null — добавить детерминированный суффикс ` [track <id>]`
     *   перед расширением (коллизия имён, мультитомные альбомы).
     */
    fun relativePath(
        input: YandexMusicNamingInput,
        collisionTrackId: Long? = null,
        includeAuthorDir: Boolean = true,
    ): String {
        val dir = relativeAlbumDir(input, includeAuthorDir)
        val ext = sanitizeExtension(input.extension)
        val author = sanitizeSegment(input.author)
        val title = sanitizeSegment(input.trackTitle) + (input.version?.takeIf { it.isNotBlank() }?.let { " (${sanitizeSegment(it)})" } ?: "")
        val suffix = collisionTrackId?.let { " [track $it]" } ?: ""
        val base = "%d (%02d) [%s] - %s%s".format(input.year, input.trackNumber, author, title, suffix)
        return "$dir/${limitFileName(base, ext)}"
    }

    /** Относительный путь обложки альбома. */
    fun coverRelativePath(
        input: YandexMusicNamingInput,
        includeAuthorDir: Boolean = true,
    ): String = "${relativeAlbumDir(input, includeAuthorDir)}/${YandexMusicConfig.COVER_FILE_NAME}"

    private fun sanitizeExtension(extension: String): String =
        extension
            .trim()
            .lowercase()
            .filter { it.isLetterOrDigit() }
            .ifEmpty { "bin" }

    private fun limitFileName(
        base: String,
        extension: String,
    ): String {
        val ext = sanitizeExtension(extension)
        val suffix = ".$ext"
        val maxBaseBytes = YandexMusicConfig.MAX_FILE_NAME_BYTES - suffix.toByteArray(StandardCharsets.UTF_8).size
        var result = base
        while (result.toByteArray(StandardCharsets.UTF_8).size > maxBaseBytes && result.isNotEmpty()) {
            result = result.dropLast(1)
        }
        result = result.trim().trimEnd('.')
        if (result.isEmpty()) result = "_"
        return result + suffix
    }
}
