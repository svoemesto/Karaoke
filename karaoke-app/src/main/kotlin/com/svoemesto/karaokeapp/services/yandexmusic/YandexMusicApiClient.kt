package com.svoemesto.karaokeapp.services.yandexmusic

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * HTTP-клиент внутреннего API Яндекс.Музыки (FR-005/FR-014/FR-020, research-470/472).
 *
 * Metadata (`api.music.yandex.ru`, anonymous): `direct-albums`, `with-tracks`.
 * Download (`api.music.yandex.net`, OAuth): `get-file-info` с HMAC-подписью и десктопным
 * заголовком `X-Yandex-Music-Client`, плюс скачивание предподписанных медиа-URL.
 *
 * Проверяет ФАКТИЧЕСКИЕ `quality`/`codec`: успехом считается только lossless
 * (`codec ∈ {flac, flac-mp4}`), иначе — [YandexMusicErrorKind.NO_LOSSLESS] (preview/lossy
 * не сохраняются). Секреты (токен, подписанные URL, ключ расшифровки) не логируются.
 *
 * Base URL/HTTP-клиент/пауза/часы инжектируются — тесты работают на локальном fake
 * HTTP-сервере (JDK `HttpServer`) без сети.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicApiClient(
    private val metadataBaseUrl: String = YandexMusicConfig.METADATA_BASE_URL,
    private val downloadBaseUrl: String = YandexMusicConfig.DOWNLOAD_BASE_URL,
    private val httpClient: HttpClient =
        HttpClient
            .newBuilder()
            .connectTimeout(Duration.ofMillis(YandexMusicConfig.CONNECT_TIMEOUT_MS))
            .build(),
    private val signKey: String = YandexMusicConfig.DESKTOP_SIGN_KEY,
    private val maxAttempts: Int = YandexMusicConfig.MAX_ATTEMPTS,
    private val backoffBaseMs: Long = YandexMusicConfig.BACKOFF_BASE_MS,
    private val sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) },
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    private val mapper = ObjectMapper()

    /**
     * Все страницы `direct-albums` автора (FR-005/FR-006).
     *
     * @throws YandexMusicApiException при ошибке/недоступности API.
     */
    fun fetchDirectAlbums(ymId: String): List<YandexMusicAlbum> {
        val result = mutableListOf<YandexMusicAlbum>()
        var page = 0
        var totalPages = 1
        while (page < totalPages && page < YandexMusicConfig.MAX_ALBUM_PAGES) {
            val url =
                "$metadataBaseUrl/artists/${enc(ymId)}/direct-albums" +
                    "?sort-by=year&page=$page&page-size=${YandexMusicConfig.ALBUM_PAGE_SIZE}"
            val body = getJson(url)
            val root = body.path("result")
            val albums = root.path("albums")
            if (albums.isArray) {
                albums.forEach { node -> result.add(parseAlbum(node)) }
            }
            val perPage = root.path("pager").path("perPage").asInt(YandexMusicConfig.ALBUM_PAGE_SIZE)
            val total = root.path("pager").path("total").asInt(0)
            totalPages = if (perPage > 0) (total + perPage - 1) / perPage else 1
            page++
        }
        return result
    }

    /**
     * Альбом с треками (`with-tracks`).
     *
     * @throws YandexMusicApiException NOT_FOUND/ошибка API.
     */
    fun fetchAlbumWithTracks(albumId: Long): YandexMusicAlbumTracks {
        val body = getJson("$metadataBaseUrl/albums/$albumId/with-tracks")
        val root = body.path("result")
        if (root.isMissingNode || root.isNull) {
            throw YandexMusicApiException(YandexMusicErrorKind.NOT_FOUND, "Альбом $albumId не найден в Яндекс.Музыке")
        }
        val album = parseAlbum(root)
        val tracks = parseTracks(root)
        return YandexMusicAlbumTracks(album, tracks)
    }

    /**
     * `get-file-info` с OAuth-токеном, HMAC-подписью и десктопным заголовком (FR-014).
     *
     * @throws YandexMusicApiException: AUTH_REQUIRED (401), RETRYABLE (429/5xx/сеть),
     *   NO_LOSSLESS (preview/lossy), UNAVAILABLE (404/пустые urls), INVALID_RESPONSE.
     */
    fun getFileInfo(
        token: String,
        trackId: Long,
    ): YandexMusicFileInfo {
        val ts = nowSeconds()
        val quality = "lossless"
        val codecs = YandexMusicConfig.LOSSLESS_CODECS
        val transport = YandexMusicConfig.TRANSPORT_ENCRAW
        val sign = YandexMusicSigner.sign(ts, trackId, quality, codecs, transport, signKey)
        val url =
            "$downloadBaseUrl/get-file-info?ts=$ts&trackId=$trackId&quality=$quality" +
                "&codecs=${enc(codecs)}&transports=$transport&sign=${enc(sign)}"
        val request =
            HttpRequest
                .newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(YandexMusicConfig.READ_TIMEOUT_MS))
                .header("Authorization", "OAuth $token")
                .header("X-Yandex-Music-Client", YandexMusicConfig.DESKTOP_CLIENT)
                .header("User-Agent", YandexMusicConfig.USER_AGENT)
                .GET()
                .build()
        val response = sendWithRetry(request)
        if (response.statusCode() == 401) {
            throw YandexMusicApiException(YandexMusicErrorKind.AUTH_REQUIRED, "Яндекс.Музыка вернула 401: требуется переавторизация")
        }
        if (response.statusCode() == 404) {
            throw YandexMusicApiException(YandexMusicErrorKind.UNAVAILABLE, "Трек $trackId недоступен")
        }
        if (response.statusCode() !in 200..299) {
            throw YandexMusicApiException(YandexMusicErrorKind.RETRYABLE, "get-file-info: HTTP ${response.statusCode()}")
        }
        val body = parse(response.body())
        val info = body.path("result").path("downloadInfo")
        if (info.isMissingNode || info.isNull) {
            throw YandexMusicApiException(YandexMusicErrorKind.UNAVAILABLE, "Трек $trackId недоступен: нет downloadInfo")
        }
        val qualityOut = info.path("quality").asText("")
        val codec = info.path("codec").asText("")
        if (!YandexMusicConfig.isAcceptedDownload(qualityOut, codec)) {
            throw YandexMusicApiException(
                YandexMusicErrorKind.NO_LOSSLESS,
                "Трек $trackId: нет пригодного полного аудиоформата (quality=$qualityOut, codec=$codec)",
            )
        }
        val urls = mutableListOf<String>()
        val urlsNode = info.path("urls")
        if (urlsNode.isArray) urlsNode.forEach { if (it.isTextual) urls.add(it.asText()) }
        if (urls.isEmpty()) {
            val single = info.path("url").asText("")
            if (single.isNotBlank()) urls.add(single)
        }
        if (urls.isEmpty()) {
            throw YandexMusicApiException(YandexMusicErrorKind.UNAVAILABLE, "Трек $trackId: сервер не вернул ссылку на файл")
        }
        return YandexMusicFileInfo(
            trackId = info.path("trackId").asText(trackId.toString()).toLongOrNull() ?: trackId,
            quality = qualityOut,
            codec = codec,
            bitrate = info.path("bitrate").asInt(0),
            transport = info.path("transport").asText(transport),
            key = info.path("key").asText("").takeIf { it.isNotBlank() },
            urls = urls,
        )
    }

    /**
     * Получить текст трека из Яндекс.Музыки (если он есть).
     *
     * Запрос подписывается Android-ключом и требует заголовок клиента
     * [YandexMusicConfig.ANDROID_CLIENT]; ответ содержит ссылку на текстовый файл.
     * Отсутствие текста (404/пустой ответ) — `null`, а не ошибка.
     *
     * @throws YandexMusicApiException AUTH_REQUIRED при 401.
     */
    fun fetchTrackLyrics(
        token: String,
        trackId: Long,
    ): String? {
        val ts = nowSeconds()
        val sign = YandexMusicSigner.signLyricsRequest(trackId, ts)
        val url = "$metadataBaseUrl/tracks/$trackId/lyrics?format=TEXT&timeStamp=$ts&sign=${enc(sign)}"
        val request =
            HttpRequest
                .newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(YandexMusicConfig.READ_TIMEOUT_MS))
                .header("Authorization", "OAuth $token")
                .header("X-Yandex-Music-Client", YandexMusicConfig.ANDROID_CLIENT)
                .header("User-Agent", YandexMusicConfig.USER_AGENT)
                .GET()
                .build()
        val response = sendWithRetry(request)
        if (response.statusCode() == 401) {
            throw YandexMusicApiException(YandexMusicErrorKind.AUTH_REQUIRED, "Текст трека $trackId: требуется переавторизация")
        }
        if (response.statusCode() == 404) return null
        if (response.statusCode() !in 200..299) return null
        val body = parse(response.body())
        val downloadUrl = body.path("result").path("downloadUrl").asText("")
        if (downloadUrl.isBlank()) return null
        val fileRequest =
            HttpRequest
                .newBuilder()
                .uri(URI.create(downloadUrl))
                .timeout(Duration.ofMillis(YandexMusicConfig.MEDIA_READ_TIMEOUT_MS))
                .header("User-Agent", YandexMusicConfig.USER_AGENT)
                .GET()
                .build()
        val fileResponse = httpClient.send(fileRequest, HttpResponse.BodyHandlers.ofByteArray())
        if (fileResponse.statusCode() !in 200..299) return null
        val text = String(fileResponse.body(), StandardCharsets.UTF_8).removePrefix("\uFEFF").trim()
        return text.ifBlank { null }
    }

    /**
     * Скачать медиафайл по предподписанному URL (без Authorization).
     *
     * 429/5xx/сеть — ограниченные повторы с backoff; 403/404/410 — истёкшая ссылка
     * ([YandexMusicErrorKind.EXPIRED_LINK]).
     */
    fun downloadBytes(url: String): ByteArray {
        val request =
            HttpRequest
                .newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(YandexMusicConfig.MEDIA_READ_TIMEOUT_MS))
                .header("User-Agent", YandexMusicConfig.USER_AGENT)
                .GET()
                .build()
        val response = sendWithRetry(request)
        if (response.statusCode() in setOf(403, 404, 410)) {
            throw YandexMusicApiException(YandexMusicErrorKind.EXPIRED_LINK, "Ссылка на файл истекла (HTTP ${response.statusCode()})")
        }
        if (response.statusCode() !in 200..299) {
            throw YandexMusicApiException(YandexMusicErrorKind.RETRYABLE, "Скачивание файла: HTTP ${response.statusCode()}")
        }
        val bytes = response.body()
        if (bytes.isEmpty()) {
            throw YandexMusicApiException(YandexMusicErrorKind.UNAVAILABLE, "Пустой ответ при скачивании файла")
        }
        return bytes
    }

    // ------------------------------------------------------------------ HTTP helpers

    private fun getJson(url: String): JsonNode {
        val request =
            HttpRequest
                .newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMillis(YandexMusicConfig.READ_TIMEOUT_MS))
                .header("User-Agent", YandexMusicConfig.USER_AGENT)
                .GET()
                .build()
        val response = sendWithRetry(request)
        if (response.statusCode() == 401) {
            throw YandexMusicApiException(YandexMusicErrorKind.AUTH_REQUIRED, "Metadata API: HTTP 401")
        }
        if (response.statusCode() == 404) {
            throw YandexMusicApiException(YandexMusicErrorKind.NOT_FOUND, "Metadata API: HTTP 404")
        }
        if (response.statusCode() !in 200..299) {
            throw YandexMusicApiException(YandexMusicErrorKind.RETRYABLE, "Metadata API: HTTP ${response.statusCode()}")
        }
        return parse(response.body())
    }

    /**
     * Выполнить запрос с ограниченными повторами на 429/5xx/сетевых сбоях.
     * 401/403/404 не повторяются.
     */
    private fun sendWithRetry(request: HttpRequest): HttpResponse<ByteArray> {
        var lastError: Throwable? = null
        val attempts = maxAttempts.coerceAtLeast(1)
        for (attempt in 1..attempts) {
            try {
                val response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray())
                val code = response.statusCode()
                if (code == 401 || code == 403 || code == 404 || code == 410) return response
                if (code == 429 || code in 500..599) {
                    if (attempt < attempts) {
                        sleeper(backoffMs(attempt, response))
                        continue
                    }
                    return response
                }
                return response
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                lastError = e
                break
            } catch (e: Exception) {
                lastError = e
                if (attempt < attempts) sleeper(backoffMs(attempt, null))
            }
        }
        throw YandexMusicApiException(YandexMusicErrorKind.RETRYABLE, "Сеть/таймаут API Яндекс.Музыки", lastError)
    }

    private fun backoffMs(
        attempt: Int,
        response: HttpResponse<ByteArray>?,
    ): Long {
        val retryAfterHeader =
            if (response != null) response.headers().firstValue("Retry-After").orElse("") else ""
        val retryAfter = retryAfterHeader.trim().toLongOrNull()
        if (retryAfter != null && retryAfter > 0) return retryAfter * 1000
        return backoffBaseMs shl (attempt - 1)
    }

    private fun parse(bytes: ByteArray): JsonNode =
        try {
            mapper.readTree(bytes)
        } catch (e: Exception) {
            throw YandexMusicApiException(YandexMusicErrorKind.INVALID_RESPONSE, "Некорректный JSON от API Яндекс.Музыки", e)
        }

    private fun parseAlbum(node: JsonNode): YandexMusicAlbum {
        val artists = mutableListOf<YandexMusicArtist>()
        node.path("artists")?.takeIf { it.isArray }?.forEach { a ->
            artists.add(YandexMusicArtist(a.path("id").asText("").toLongOrNull(), a.path("name").asText("")))
        }
        return YandexMusicAlbum(
            id = node.path("id").asLong(0),
            title = node.path("title").asText(""),
            metaType = node.path("metaType").asText(""),
            year = node.path("year").asInt(0),
            type = node.path("type").asText("").takeIf { it.isNotBlank() },
            version = node.path("version").asText("").takeIf { it.isNotBlank() },
            releaseDate = node.path("releaseDate").asText("").takeIf { it.isNotBlank() },
            coverUri = node.path("coverUri").asText("").takeIf { it.isNotBlank() },
            trackCount = node.path("trackCount").asInt(0),
            artists = artists,
        )
    }

    private fun parseTracks(albumNode: JsonNode): List<YandexMusicTrackInfo> {
        val albumTitle = albumNode.path("title").asText("")
        val albumYear = albumNode.path("year").asInt(0)
        val releaseDate = albumNode.path("releaseDate").asText("").takeIf { it.isNotBlank() }
        val coverUri = albumNode.path("coverUri").asText("").takeIf { it.isNotBlank() }
        val albumArtists =
            albumNode.path("artists").takeIf { it.isArray }?.map {
                YandexMusicArtist(it.path("id").asText("").toLongOrNull(), it.path("name").asText(""))
            } ?: emptyList()
        val result = mutableListOf<YandexMusicTrackInfo>()
        val volumes = albumNode.path("volumes")
        if (volumes.isArray) {
            volumes.forEachIndexed { volumeIndex, volume ->
                if (volume.isArray) {
                    volume.forEachIndexed { idx, t ->
                        result.add(parseTrack(t, albumTitle, albumYear, releaseDate, coverUri, albumArtists, idx + 1, volumeIndex))
                    }
                }
            }
        }
        return result
    }

    private fun parseTrack(
        node: JsonNode,
        albumTitle: String,
        albumYear: Int,
        releaseDate: String?,
        coverUri: String?,
        albumArtists: List<YandexMusicArtist>,
        defaultTrackNumber: Int,
        volumeIndex: Int,
    ): YandexMusicTrackInfo {
        val artists =
            node.path("artists").takeIf { it.isArray }?.map {
                YandexMusicArtist(it.path("id").asText("").toLongOrNull(), it.path("name").asText(""))
            } ?: emptyList()
        val pos = node.path("trackPosition")
        val trackNumber =
            pos.path("index").asInt(0).takeIf { it > 0 }
                ?: node
                    .path("albums")
                    .path(0)
                    .path("trackPosition")
                    .path("index")
                    .asInt(0)
                    .takeIf { it > 0 }
                ?: (volumeIndex * 100 + defaultTrackNumber)
        return YandexMusicTrackInfo(
            id = node.path("id").asText(node.path("id").asLong(0).toString()).toLongOrNull() ?: node.path("id").asLong(0),
            title = node.path("title").asText(""),
            type = node.path("type").asText("music"),
            artists = artists.ifEmpty { albumArtists },
            albumTitle = albumTitle,
            albumYear = albumYear,
            releaseDate = releaseDate,
            trackNumber = trackNumber,
            version = node.path("version").asText("").takeIf { it.isNotBlank() },
            coverUri = coverUri,
            durationMs = node.path("durationMs").asLong(0),
            available = if (node.has("available")) node.path("available").asBoolean(true) else null,
        )
    }

    private fun enc(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8)
}
