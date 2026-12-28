package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.runCommand
import com.svoemesto.karaokeapp.services.yandexmusic.AudioContainer
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicConfig
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicCrypto
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicDownloadService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * Тест конвертации скачанного lossless-контейнера в нативный FLAC
 * (спека 800, FR-015/FR-023): команда та же, что при импорте треков из папки.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicConvertTest {
    @Test
    fun `flac-mp4 требует конвертации, нативный flac - нет`() {
        assertTrue(YandexMusicDownloadService.needsFlacConversion("flac-mp4"))
        assertTrue(YandexMusicDownloadService.needsFlacConversion("mp3"))
        assertFalse(YandexMusicDownloadService.needsFlacConversion("flac"))
        assertFalse(YandexMusicDownloadService.needsFlacConversion("FLAC"))
    }

    @Test
    fun `lossless предпочтительнее fallback mp3, preview отклоняется`() {
        val aacContainer = YandexMusicConfig.LOSSLESS_CODECS.split(",").first { it.contains("aac") && it.contains("-") }
        YandexMusicConfig.LOSSLESS_SUCCESS_CODECS.forEach {
            assertTrue(YandexMusicConfig.isAcceptedDownload("lossless", it))
        }
        assertTrue(YandexMusicConfig.isAcceptedDownload("nq", "mp3"))
        assertTrue(YandexMusicConfig.isAcceptedDownload("lossless", aacContainer))
        assertTrue(YandexMusicConfig.isAcceptedDownload("nq", aacContainer))
        assertFalse(YandexMusicConfig.isAcceptedDownload("preview", "mp3"))
        assertFalse(YandexMusicConfig.isAcceptedDownload("preview", aacContainer))
        assertTrue(YandexMusicConfig.isAcceptedDownload("nq", "aac"))
        assertTrue(YandexMusicConfig.isAcceptedDownload("lossless", "he-aac"))
        assertTrue(YandexMusicConfig.isAcceptedDownload("nq", "future-codec"))
    }

    @Test
    fun `команда конвертации совпадает с импортом из папки`() {
        val args =
            YandexMusicDownloadService.convertToFlacArgs(
                Path.of("/tmp/in.m4a"),
                Path.of("/tmp/out.flac"),
            )
        assertEquals(
            listOf("ffmpeg", "-i", "/tmp/in.m4a", "-compression_level", "8", "/tmp/out.flac", "-y"),
            args,
        )
    }

    @Test
    fun `FLAC внутри MP4 конвертируется в нативный FLAC`() {
        val dir = Files.createTempDirectory("ym-flac-convert")
        try {
            val source = dir.resolve("source.mp4")
            val target = dir.resolve("target.flac")
            runCommand(
                listOf(
                    "ffmpeg",
                    "-hide_banner",
                    "-loglevel",
                    "error",
                    "-f",
                    "lavfi",
                    "-i",
                    "sine=frequency=440:duration=0.2",
                    "-c:a",
                    "flac",
                    "-strict",
                    "experimental",
                    "-f",
                    "mp4",
                    source.toString(),
                    "-y",
                ),
            )
            assertEquals(AudioContainer.ISO_BMFF, YandexMusicCrypto.detectContainer(Files.readAllBytes(source)))
            YandexMusicDownloadService.defaultConvertToFlac(source, target)
            assertTrue(Files.size(target) > 0)
            assertEquals(AudioContainer.FLAC, YandexMusicCrypto.detectContainer(Files.readAllBytes(target)))
            assertTrue(YandexMusicDownloadService.isNativeFlacFile(target))
            assertTrue(YandexMusicDownloadService.defaultFfprobeCheck(target, YandexMusicConfig.FINAL_AUDIO_CODEC))
        } finally {
            Files.deleteIfExists(dir.resolve("source.mp4"))
            Files.deleteIfExists(dir.resolve("target.flac"))
            Files.deleteIfExists(dir)
        }
    }
}
