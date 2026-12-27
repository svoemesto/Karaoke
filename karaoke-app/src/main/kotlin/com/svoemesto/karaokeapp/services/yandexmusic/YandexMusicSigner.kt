package com.svoemesto.karaokeapp.services.yandexmusic

import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * HMAC-подпись запроса `get-file-info` Яндекс.Музыки (FR-014, research-470/473).
 *
 * Формат (research-470 §1.1):
 * ```
 * message = ts + trackId + quality + codecs(без запятых) + transport
 * sign    = Base64(HMAC-SHA256(desktopSignKey, message)), без завершающего "="
 * ```
 * Значение ключа — публичная константа из открытых источников, вынесена в
 * [YandexMusicConfig.DESKTOP_SIGN_KEY]; в лог/отчёт не выводится.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
object YandexMusicSigner {
    /** Сформировать подписываемое сообщение (для тестов и прозрачности контракта). */
    fun buildMessage(
        ts: Long,
        trackId: Long,
        quality: String,
        codecs: String,
        transport: String,
    ): String = "$ts$trackId$quality${codecs.replace(",", "")}$transport"

    /**
     * Подписать запрос `get-file-info`.
     *
     * @param signKey ключ подписи (по умолчанию десктопный ключ; тесты передают свой).
     * @return base64-строка HMAC-SHA256 без padding `=`.
     */
    fun sign(
        ts: Long,
        trackId: Long,
        quality: String,
        codecs: String,
        transport: String,
        signKey: String = YandexMusicConfig.DESKTOP_SIGN_KEY,
    ): String {
        val message = buildMessage(ts, trackId, quality, codecs, transport)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(signKey.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal(message.toByteArray(StandardCharsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest).trimEnd('=')
    }

    /**
     * Подпись запроса текста трека: `HMAC-SHA256(trackId + ts)`, base64 с padding.
     *
     * @param trackId идентификатор трека.
     * @param ts время подписи, секунды.
     * @param signKey ключ подписи (по умолчанию Android-ключ).
     */
    fun signLyricsRequest(
        trackId: Long,
        ts: Long,
        signKey: String = YandexMusicConfig.LYRICS_SIGN_KEY,
    ): String {
        val message = "$trackId$ts"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(signKey.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(message.toByteArray(StandardCharsets.UTF_8)))
    }
}
