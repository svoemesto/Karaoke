package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicApiClient
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicApiException
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicConfig
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicErrorKind
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

/**
 * Тест HTTP-клиента Яндекс.Музыки на локальном fake HTTP-сервере (без сети):
 * подпись/заголовки, классификация 401/429/5xx/preview/lossy/unavailable/expired,
 * metadata `direct-albums`/`with-tracks` (спека 800, FR-014/FR-020).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicApiClientTest {
    private class FakeServer {
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        @Volatile
        var responder: (HttpExchange) -> Unit = { ex -> respond(ex, 404, "{}") }

        val requests = AtomicInteger(0)

        val base: String get() = "http://127.0.0.1:${server.address.port}"

        init {
            server.createContext("/") { ex ->
                requests.incrementAndGet()
                try {
                    responder(ex)
                } catch (e: Exception) {
                    respond(ex, 500, "{}")
                }
            }
            server.start()
        }

        fun close() {
            server.stop(0)
        }
    }

    private lateinit var fake: FakeServer
    private val sleeps = mutableListOf<Long>()

    @BeforeEach
    fun setUp() {
        fake = FakeServer()
        sleeps.clear()
        lastBody = null
        lastPath = null
        lastQuery = null
        lastHeaders = emptyMap()
    }

    @AfterEach
    fun tearDown() {
        fake.close()
    }

    private var lastBody: String? = null
    private var lastPath: String? = null
    private var lastQuery: String? = null
    private var lastHeaders: Map<String, String?> = emptyMap()

    private fun client(
        maxAttempts: Int = 2,
        backoffMs: Long = 1000,
    ): YandexMusicApiClient =
        YandexMusicApiClient(
            metadataBaseUrl = fake.base,
            downloadBaseUrl = fake.base,
            signKey = "test-key",
            maxAttempts = maxAttempts,
            backoffBaseMs = backoffMs,
            sleeper = { sleeps.add(it) },
            nowSeconds = { 1700000000L },
        )

    private fun capture(ex: HttpExchange) {
        lastPath = ex.requestURI.path
        lastQuery = ex.requestURI.query
        lastHeaders =
            mapOf(
                "Authorization" to ex.requestHeaders.getFirst("Authorization"),
                "X-Yandex-Music-Client" to ex.requestHeaders.getFirst("X-Yandex-Music-Client"),
                "User-Agent" to ex.requestHeaders.getFirst("User-Agent"),
            )
    }

    companion object {
        fun respond(
            ex: HttpExchange,
            status: Int,
            body: String,
            headers: Map<String, String> = emptyMap(),
        ) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            headers.forEach { (k, v) -> ex.responseHeaders.add(k, v) }
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        private const val FILE_INFO_OK =
            """{"result":{"downloadInfo":{"trackId":"111","quality":"lossless","codec":"flac-mp4","bitrate":0,"transport":"encraw","key":"00112233445566778899aabbccddeeff","urls":["https://media.example/one","https://media.example/two"]}}}"""

        private const val FILE_INFO_PREVIEW =
            """{"result":{"downloadInfo":{"trackId":"111","quality":"preview","codec":"mp3","bitrate":128,"transport":"encraw","key":"00","urls":["https://media.example/one"]}}}"""

        private const val FILE_INFO_AAC =
            """{"result":{"downloadInfo":{"trackId":"111","quality":"lossless","codec":"aac-mp4","bitrate":192,"transport":"encraw","key":"00","urls":["https://media.example/one"]}}}"""

        private const val FILE_INFO_NQ_MP3 =
            """{"result":{"downloadInfo":{"trackId":"111","quality":"nq","codec":"mp3","bitrate":320,"transport":"encraw","key":"00112233445566778899aabbccddeeff","urls":["https://media.example/one"]}}}"""
    }

    @Test
    fun `getFileInfo отправляет подпись десктопный заголовок и OAuth`() {
        fake.responder = { ex ->
            capture(ex)
            respond(ex, 200, FILE_INFO_OK)
        }
        val result = client().getFileInfo("test-token", 111L)
        assertEquals("flac-mp4", result.codec)
        assertEquals("lossless", result.quality)
        assertEquals(2, result.urls.size)
        assertTrue(lastQuery!!.contains("quality=lossless"), lastQuery)
        assertTrue(lastQuery!!.contains("transports=encraw"), lastQuery)
        assertTrue(lastQuery!!.contains("trackId=111"), lastQuery)
        assertTrue(lastQuery!!.contains("sign="), lastQuery)
        assertTrue(lastQuery!!.contains("ts=1700000000"), lastQuery)
        assertEquals("OAuth test-token", lastHeaders["Authorization"])
        assertTrue(lastHeaders["X-Yandex-Music-Client"]!!.startsWith("YandexMusicDesktopAppWindows/"))
        assertEquals("Yandex-Music-API", lastHeaders["User-Agent"])
    }

    @Test
    fun `preview не считается успехом - NO_LOSSLESS`() {
        fake.responder = { ex -> respond(ex, 200, FILE_INFO_PREVIEW) }
        val e = assertThrows<YandexMusicApiException> { client().getFileInfo("t", 111L) }
        assertEquals(YandexMusicErrorKind.NO_LOSSLESS, e.kind)
    }

    @Test
    fun `полный mp3 при отсутствии lossless принимается как fallback`() {
        fake.responder = { ex -> respond(ex, 200, FILE_INFO_NQ_MP3) }
        val result = client().getFileInfo("test-token", 111L)
        assertEquals("nq", result.quality)
        assertEquals("mp3", result.codec)
        assertEquals(1, result.urls.size)
    }

    @Test
    fun `aac-контейнер при запросе lossless принимается`() {
        fake.responder = { ex -> respond(ex, 200, FILE_INFO_AAC) }
        val result = client().getFileInfo("t", 111L)
        assertEquals("lossless", result.quality)
        assertEquals(
            YandexMusicConfig.LOSSLESS_CODECS.split(",").first { it.contains("aac") && it.contains("-") },
            result.codec,
        )
        assertEquals(1, fake.requests.get())
    }

    @Test
    fun `401 даёт AUTH_REQUIRED без повторов`() {
        fake.responder = { ex -> respond(ex, 401, "{}") }
        val e = assertThrows<YandexMusicApiException> { client(maxAttempts = 4).getFileInfo("t", 111L) }
        assertEquals(YandexMusicErrorKind.AUTH_REQUIRED, e.kind)
        assertEquals(1, fake.requests.get())
    }

    @Test
    fun `404 даёт UNAVAILABLE`() {
        fake.responder = { ex -> respond(ex, 404, "{}") }
        val e = assertThrows<YandexMusicApiException> { client().getFileInfo("t", 111L) }
        assertEquals(YandexMusicErrorKind.UNAVAILABLE, e.kind)
    }

    @Test
    fun `429 с последующим 200 ретраится с backoff`() {
        val attempt = AtomicInteger(0)
        fake.responder = { ex ->
            if (attempt.incrementAndGet() == 1) {
                respond(ex, 429, "{}", mapOf("Retry-After" to "2"))
            } else {
                respond(ex, 200, FILE_INFO_OK)
            }
        }
        val result = client(maxAttempts = 3).getFileInfo("t", 111L)
        assertEquals("flac-mp4", result.codec)
        assertEquals(2, fake.requests.get())
        assertEquals(listOf(2000L), sleeps)
    }

    @Test
    fun `5xx исчерпывает попытки и даёт RETRYABLE`() {
        fake.responder = { ex -> respond(ex, 503, "{}") }
        val e = assertThrows<YandexMusicApiException> { client(maxAttempts = 2, backoffMs = 10).getFileInfo("t", 111L) }
        assertEquals(YandexMusicErrorKind.RETRYABLE, e.kind)
        assertEquals(2, fake.requests.get())
    }

    @Test
    fun `downloadBytes - 403 EXPIRED_LINK, 500 ретраится`() {
        fake.responder = { ex -> respond(ex, 403, "{}") }
        val e1 = assertThrows<YandexMusicApiException> { client().downloadBytes("${fake.base}/media/1") }
        assertEquals(YandexMusicErrorKind.EXPIRED_LINK, e1.kind)

        fake.requests.set(0)
        val attempt = AtomicInteger(0)
        fake.responder = { ex ->
            if (attempt.incrementAndGet() == 1) {
                ex.sendResponseHeaders(500, -1)
                ex.close()
            } else {
                val bytes = byteArrayOf(1, 2, 3)
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }
        val bytes = client(maxAttempts = 3).downloadBytes("${fake.base}/media/2")
        assertEquals(3, bytes.size)
        assertEquals(2, fake.requests.get())
    }

    @Test
    fun `fetchDirectAlbums листает страницы по pager`() {
        fake.responder = { ex ->
            val query = ex.requestURI.query ?: ""
            val page =
                Regex("page=(\\d+)")
                    .find(query)
                    ?.groupValues
                    ?.get(1)
                    ?.toInt() ?: 0
            val id = if (page == 0) 1001 else 1002
            val title = if (page == 0) "Первый" else "Второй"
            respond(
                ex,
                200,
                """{"result":{"pager":{"page":$page,"perPage":1,"total":2},"albums":[{"id":$id,"title":"$title","metaType":"music","year":2024,"trackCount":3,"artists":[{"id":42,"name":"Артист"}]}]}}""",
            )
        }
        val albums = client().fetchDirectAlbums("42")
        assertEquals(listOf(1001L, 1002L), albums.map { it.id })
        assertEquals("music", albums[0].metaType)
        assertEquals("Артист", albums[0].artists.first().name)
        assertEquals(2, fake.requests.get())
    }

    @Test
    fun `fetchAlbumWithTracks разбирает треки и типы`() {
        fake.responder = { ex ->
            respond(
                ex,
                200,
                """{"result":{"id":500,"title":"Альбом","metaType":"music","year":2023,"coverUri":"avatars.example/%%","artists":[{"id":1,"name":"Автор"}],"volumes":[[{"id":"11","title":"Песня","type":"music","trackPosition":{"index":1},"durationMs":200000,"artists":[{"id":1,"name":"Автор"}]},{"id":"12","title":"Подкаст","type":"podcast-episode","trackPosition":{"index":2}}]]}}""",
            )
        }
        val album = client().fetchAlbumWithTracks(500L)
        assertEquals("music", album.album.metaType)
        assertEquals(2, album.tracks.size)
        assertTrue(album.tracks[0].isMusic)
        assertEquals(1, album.tracks[0].trackNumber)
        assertEquals(11L, album.tracks[0].id)
        assertFalse(album.tracks[1].isMusic)
    }

    @Test
    fun `fetchAlbumWithTracks 404 - NOT_FOUND`() {
        fake.responder = { ex -> respond(ex, 404, "{}") }
        val e = assertThrows<YandexMusicApiException> { client().fetchAlbumWithTracks(1L) }
        assertEquals(YandexMusicErrorKind.NOT_FOUND, e.kind)
    }

    @Test
    fun `fetchTrackLyrics получает текст по подписи и Android-заголовку`() {
        fake.responder = { ex ->
            when (ex.requestURI.path) {
                "/tracks/111/lyrics" -> {
                    capture(ex)
                    val query = ex.requestURI.query ?: ""
                    assertTrue(query.contains("format=TEXT"), query)
                    assertTrue(query.contains("timeStamp=1700000000"), query)
                    assertTrue(query.contains("sign="), query)
                    respond(ex, 200, """{"result":{"downloadUrl":"${fake.base}/lyric.txt"}}""")
                }
                "/lyric.txt" -> respond(ex, 200, "\uFEFFПервая строка\nВторая строка")
                else -> respond(ex, 404, "{}")
            }
        }
        val text = client().fetchTrackLyrics("test-token", 111L)
        assertEquals("Первая строка\nВторая строка", text)
        assertEquals("OAuth test-token", lastHeaders["Authorization"])
        assertEquals(YandexMusicConfig.ANDROID_CLIENT, lastHeaders["X-Yandex-Music-Client"])
    }

    @Test
    fun `fetchTrackLyrics возвращает null если текста нет`() {
        fake.responder = { ex -> respond(ex, 404, "{}") }
        assertNull(client().fetchTrackLyrics("test-token", 111L))
    }
}
