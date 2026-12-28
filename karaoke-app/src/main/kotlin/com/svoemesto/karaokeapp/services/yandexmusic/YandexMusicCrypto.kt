package com.svoemesto.karaokeapp.services.yandexmusic

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Распознанный контейнер аудиофайла.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
enum class AudioContainer {
    FLAC,
    MP4,
    MP3,
    UNKNOWN,
}

/**
 * Крипто/проверка медиа для Яндекс.Музыки (FR-016).
 *
 * `encraw` — AES-128-CTR с ключом `key` (hex, 16 байт) и нулевым IV (16 нулевых байт),
 * подтверждено живой проверкой KARAOKE-473. После расшифровки проверяем фактический
 * контейнер (FLAC/MP4/MP3) до регистрации успешной загрузки.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
object YandexMusicCrypto {
    /**
     * Расшифровать `encraw`-поток AES-128-CTR (нулевой IV).
     *
     * @param data зашифрованные байты.
     * @param keyHex hex-ключ из ответа `get-file-info` (32 hex-символа = 16 байт).
     * @throws IllegalArgumentException неверный формат ключа.
     */
    fun decryptAes128Ctr(
        data: ByteArray,
        keyHex: String,
    ): ByteArray {
        val keyBytes = parseHexKey(keyHex)
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(ByteArray(16)))
        return cipher.doFinal(data)
    }

    /** Разобрать hex-ключ (16 байт). */
    fun parseHexKey(keyHex: String): ByteArray {
        val cleaned = keyHex.trim()
        require(cleaned.length == 32 && cleaned.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
            "Некорректный ключ расшифровки"
        }
        val result = ByteArray(16)
        for (i in 0 until 16) {
            result[i] = cleaned.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return result
    }

    /** Определить контейнер по магическим байтам (без ffprobe). */
    fun detectContainer(data: ByteArray): AudioContainer {
        if (data.size < 12) {
            // короткие данные: fLaC можно распознать с 4 байт
            if (data.size >= 4 &&
                data[0] == 'f'.code.toByte() &&
                data[1] == 'L'.code.toByte() &&
                data[2] == 'a'.code.toByte() &&
                data[3] == 'C'.code.toByte()
            ) {
                return AudioContainer.FLAC
            }
            return AudioContainer.UNKNOWN
        }
        if (data[0] == 'f'.code.toByte() &&
            data[1] == 'L'.code.toByte() &&
            data[2] == 'a'.code.toByte() &&
            data[3] == 'C'.code.toByte()
        ) {
            return AudioContainer.FLAC
        }
        if (data[4] == 'f'.code.toByte() &&
            data[5] == 't'.code.toByte() &&
            data[6] == 'y'.code.toByte() &&
            data[7] == 'p'.code.toByte()
        ) {
            return AudioContainer.MP4
        }
        if (data[0] == 'I'.code.toByte() && data[1] == 'D'.code.toByte() && data[2] == '3'.code.toByte()) {
            return AudioContainer.MP3
        }
        if ((data[0].toInt() and 0xFF) == 0xFF && (data[1].toInt() and 0xE0) == 0xE0) {
            return AudioContainer.MP3
        }
        return AudioContainer.UNKNOWN
    }

    /**
     * Проверить, что расшифрованный файл соответствует ожидаемому lossless-кодеку.
     *
     * `flac` → контейнер FLAC; `flac-mp4` → MP4-контейнер (FLAC внутри MP4). Preview/lossy
     * (mp3/aac) для lossless-загрузки — отказ.
     */
    fun isLosslessContainer(
        codec: String,
        data: ByteArray,
    ): Boolean {
        if (data.isEmpty()) return false
        return when (codec.lowercase()) {
            "flac" -> detectContainer(data) == AudioContainer.FLAC
            "flac-mp4" -> detectContainer(data) == AudioContainer.MP4
            else -> false
        }
    }

    /**
     * Проверить, что расшифрованный файл соответствует допустимому кодеку загрузки:
     * lossless-контейнер или полный `mp3` (fallback при отсутствии lossless).
     */
    fun isSupportedContainer(
        codec: String,
        data: ByteArray,
    ): Boolean {
        if (data.isEmpty()) return false
        return when (codec.lowercase()) {
            "mp3" -> detectContainer(data) == AudioContainer.MP3
            else ->
                codec.lowercase() in YandexMusicConfig.LOSSLESS_SUCCESS_CODECS &&
                    isLosslessContainer(codec, data)
        }
    }
}
