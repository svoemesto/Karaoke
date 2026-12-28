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
    ISO_BMFF,
    MP3,
    AAC,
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
            return AudioContainer.ISO_BMFF
        }
        if (data[0] == 'I'.code.toByte() && data[1] == 'D'.code.toByte() && data[2] == '3'.code.toByte()) {
            return AudioContainer.MP3
        }
        // ADTS AAC: sync 0xFFF, layer = 00 (в битах 2..1 второго байта), ID и protection_absent
        // могут быть любыми. Без проверки layer сюда попадал любой MPEG-аудиокадр:
        // MP3 без ID3-тега (`FF FB ...`) определялся как AAC и отклонялся.
        val first = data[0].toInt() and 0xFF
        val second = data[1].toInt() and 0xFF
        if (first == 0xFF && (second and 0xF6) == 0xF0) {
            return AudioContainer.AAC
        }
        if (first == 0xFF && (second and 0xE0) == 0xE0) {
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
        val lower = codec.lowercase()
        return when {
            lower == "flac" -> detectContainer(data) == AudioContainer.FLAC
            lower in YandexMusicConfig.LOSSLESS_SUCCESS_CODECS -> detectContainer(data) == AudioContainer.ISO_BMFF
            else -> false
        }
    }

    /**
     * Проверить, что расшифрованный файл соответствует допустимому кодеку загрузки:
     * lossless-контейнер, AAC в контейнере или полный `mp3` (fallback при отсутствии lossless).
     */
    fun isSupportedContainer(
        codec: String,
        data: ByteArray,
    ): Boolean {
        if (data.isEmpty()) return false
        val container = detectContainer(data)
        if (container == AudioContainer.UNKNOWN) return false
        val lower = codec.lowercase()
        return when {
            lower == "mp3" -> container == AudioContainer.MP3
            lower == "flac" -> container == AudioContainer.FLAC
            lower in YandexMusicConfig.RAW_AAC_CODECS ->
                container == AudioContainer.AAC || container == AudioContainer.ISO_BMFF
            lower in YandexMusicConfig.LOSSLESS_SUCCESS_CODECS || lower.contains("aac") ->
                container == AudioContainer.ISO_BMFF
            // Неизвестный/будущий формат: ffprobe и ffmpeg проверят и преобразуют его.
            else -> true
        }
    }
}
