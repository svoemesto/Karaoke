package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.services.yandexmusic.AudioContainer
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicConfig
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicCrypto
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Тест AES-128-CTR и проверки lossless-контейнера (спека 800, FR-016).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicCryptoTest {
    private val keyHex = "00112233445566778899aabbccddeeff"

    @Test
    fun `расшифровка AES-128-CTR с нулевым IV`() {
        val plain = "fLaC synthetic audio payload".toByteArray(Charsets.UTF_8) + ByteArray(64) { it.toByte() }
        val key = YandexMusicCrypto.parseHexKey(keyHex)
        val enc = Cipher.getInstance("AES/CTR/NoPadding")
        enc.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(ByteArray(16)))
        val cipherText = enc.doFinal(plain)

        val decrypted = YandexMusicCrypto.decryptAes128Ctr(cipherText, keyHex)
        assertArrayEquals(plain, decrypted)
        assertFalse(cipherText.contentEquals(plain))
    }

    @Test
    fun `некорректный ключ отклоняется`() {
        assertThrows<IllegalArgumentException> { YandexMusicCrypto.parseHexKey("xyz") }
        assertThrows<IllegalArgumentException> { YandexMusicCrypto.parseHexKey("00") }
    }

    @Test
    fun `распознавание контейнеров по сигнатуре`() {
        val flac = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte(), 0, 0, 0, 34, 0, 0, 0, 0)
        val iso =
            ByteArray(16).also {
                it[4] = 'f'.code.toByte()
                it[5] = 't'.code.toByte()
                it[6] = 'y'.code.toByte()
                it[7] = 'p'.code.toByte()
            }
        val mp3 =
            ByteArray(16).also {
                it[0] = 'I'.code.toByte()
                it[1] = 'D'.code.toByte()
                it[2] = '3'.code.toByte()
            }
        assertEquals(AudioContainer.FLAC, YandexMusicCrypto.detectContainer(flac))
        assertEquals(AudioContainer.ISO_BMFF, YandexMusicCrypto.detectContainer(iso))
        assertEquals(AudioContainer.MP3, YandexMusicCrypto.detectContainer(mp3))
        assertEquals(AudioContainer.UNKNOWN, YandexMusicCrypto.detectContainer(ByteArray(16)))
    }

    @Test
    fun `lossless-кодек требует соответствующего контейнера`() {
        val flac =
            ByteArray(16).also {
                it[0] = 'f'.code.toByte()
                it[1] = 'L'.code.toByte()
                it[2] = 'a'.code.toByte()
                it[3] = 'C'.code.toByte()
            }
        val iso =
            ByteArray(16).also {
                it[4] = 'f'.code.toByte()
                it[5] = 't'.code.toByte()
                it[6] = 'y'.code.toByte()
                it[7] = 'p'.code.toByte()
            }
        val flacContainer = YandexMusicConfig.LOSSLESS_SUCCESS_CODECS.first { it != "flac" }
        val aacContainer = YandexMusicConfig.LOSSLESS_CODECS.split(",").first { it.contains("aac") && it.contains("-") }
        assertTrue(YandexMusicCrypto.isLosslessContainer("flac", flac))
        assertFalse(YandexMusicCrypto.isLosslessContainer("flac", iso))
        assertTrue(YandexMusicCrypto.isLosslessContainer(flacContainer, iso))
        assertFalse(YandexMusicCrypto.isLosslessContainer(aacContainer, iso))
        assertFalse(YandexMusicCrypto.isLosslessContainer("mp3", flac))
        assertFalse(YandexMusicCrypto.isLosslessContainer("flac", ByteArray(0)))
    }

    @Test
    fun `fallback mp3 требует mp3-контейнера`() {
        val mp3 =
            ByteArray(16).also {
                it[0] = 'I'.code.toByte()
                it[1] = 'D'.code.toByte()
                it[2] = '3'.code.toByte()
            }
        val flac = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte(), 0, 0, 0, 34, 0, 0, 0, 0)
        assertTrue(YandexMusicCrypto.isSupportedContainer("mp3", mp3))
        assertFalse(YandexMusicCrypto.isSupportedContainer("mp3", flac))
        assertTrue(YandexMusicCrypto.isSupportedContainer("flac", flac))
    }

    @Test
    fun `сырой AAC и контейнерный AAC принимаются`() {
        val adts =
            ByteArray(16).also {
                it[0] = 0xFF.toByte()
                it[1] = 0xF1.toByte()
            }
        assertEquals(AudioContainer.AAC, YandexMusicCrypto.detectContainer(adts))
        assertTrue(YandexMusicCrypto.isSupportedContainer("aac", adts))
        assertTrue(YandexMusicCrypto.isSupportedContainer("he-aac", adts))
    }

    @Test
    fun `mp3 без ID3 по кадровому заголовку не путается с AAC`() {
        val rawMp3 =
            ByteArray(16).also {
                it[0] = 0xFF.toByte()
                it[1] = 0xFB.toByte()
                it[2] = 0xB0.toByte()
                it[3] = 0x44.toByte()
            }
        assertEquals(AudioContainer.MP3, YandexMusicCrypto.detectContainer(rawMp3))
        assertTrue(YandexMusicCrypto.isSupportedContainer("mp3", rawMp3))
    }
}
