package com.svoemesto.karaokeapp.yandexmusic

import com.svoemesto.karaokeapp.FakeKaraokeConnection
import com.svoemesto.karaokeapp.model.YandexMusicTrack
import com.svoemesto.karaokeapp.services.KaraokeStorageService
import com.svoemesto.karaokeapp.services.StorageApiClient
import org.mockito.Mockito.mock
import com.svoemesto.karaokeapp.services.yandexmusic.TrackClaimDecision
import com.svoemesto.karaokeapp.services.yandexmusic.YandexMusicDownloadService
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Тест правила track-level claim/реестра (спека 800, FR-013/FR-025/SC-003).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicRegistryTest {
    private val storageService: KaraokeStorageService = mock(KaraokeStorageService::class.java)
    private val storageApiClient: StorageApiClient = mock(StorageApiClient::class.java)
    private val service = YandexMusicDownloadService(database = FakeKaraokeConnection())

    private fun track(
        status: String,
        filePath: String = "a/b.flac",
        processId: Long = 0,
    ) = YandexMusicTrack(FakeKaraokeConnection(), storageService, storageApiClient).apply {
        trackId = 10
        this.status = status
        this.filePath = filePath
        this.processId = processId
    }

    @Test
    fun `нет записи - PROCEED`() {
        assertEquals(TrackClaimDecision.PROCEED, service.decideClaim(null, false, 1L, false))
    }

    @Test
    fun `DOWNLOADED и файл есть - skip (глобальный дедуп)`() {
        val t = track(YandexMusicTrack.DOWNLOADED)
        assertEquals(TrackClaimDecision.SKIP_DOWNLOADED, service.decideClaim(t, true, 2L, false))
    }

    @Test
    fun `DOWNLOADED без файла - перекачка`() {
        val t = track(YandexMusicTrack.DOWNLOADED)
        assertEquals(TrackClaimDecision.PROCEED_RECLAIM, service.decideClaim(t, false, 2L, false))
        assertEquals(TrackClaimDecision.PROCEED_RECLAIM, service.decideClaim(t(YandexMusicTrack.DOWNLOADED, filePath = ""), true, 2L, false))
    }

    @Test
    fun `SKIPPED и ERROR - повтор при следующем запуске`() {
        assertEquals(TrackClaimDecision.PROCEED_RECLAIM, service.decideClaim(track(YandexMusicTrack.SKIPPED), false, 2L, false))
        assertEquals(TrackClaimDecision.PROCEED_RECLAIM, service.decideClaim(track(YandexMusicTrack.ERROR), false, 2L, false))
    }

    @Test
    fun `DOWNLOADING активного чужого процесса - skip без дубля`() {
        val t = track(YandexMusicTrack.DOWNLOADING, processId = 7)
        assertEquals(TrackClaimDecision.SKIP_ACTIVE_FOREIGN, service.decideClaim(t, false, 2L, ownerActive = true))
    }

    @Test
    fun `DOWNLOADING неактивного чужого процесса - перезахват`() {
        val t = track(YandexMusicTrack.DOWNLOADING, processId = 7)
        assertEquals(TrackClaimDecision.PROCEED_RECLAIM, service.decideClaim(t, false, 2L, ownerActive = false))
    }

    @Test
    fun `DOWNLOADING своего процесса после рестарта - продолжение`() {
        val t = track(YandexMusicTrack.DOWNLOADING, processId = 7)
        assertEquals(TrackClaimDecision.PROCEED_RECLAIM, service.decideClaim(t, false, 7L, ownerActive = true))
    }

    private fun t(
        status: String,
        filePath: String,
    ) = track(status, filePath)
}
