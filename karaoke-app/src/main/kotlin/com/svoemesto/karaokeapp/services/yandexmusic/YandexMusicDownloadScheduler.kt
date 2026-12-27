package com.svoemesto.karaokeapp.services.yandexmusic

import com.svoemesto.karaokeapp.AppLog
import com.svoemesto.karaokeapp.KaraokeProperties
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Отдельная периодическая проверка новых альбомов Яндекс.Музыки (FR-011, US3).
 *
 * Не заменяет `checkLastAlbum`: свой тумблер `yandexMusicPeriodicCheck` и свой интервал
 * `yandexMusicPeriodicCheckIntervalMinutes` (дефолт 60), обход всех
 * `Author.watched && ymId != ""` (без фильтра `skip`). Тик `fixedDelay = 60_000L`;
 * интервал проверяется вручную (KaraokeProperties не публикуется в Spring Environment).
 * `AtomicBoolean` защищает от наложения тиков; при выключенной проверке — no-op.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
@Component
class YandexMusicDownloadScheduler {
    private val running = AtomicBoolean(false)

    @Volatile
    private var lastRunMs: Long = 0L

    @Scheduled(fixedDelay = YandexMusicConfig.SCHEDULER_TICK_MS)
    fun tick() {
        runIfDue(
            albumService = YandexMusicRuntime.albumService,
            enabled = KaraokeProperties.getBoolean("yandexMusicPeriodicCheck"),
            intervalMinutes = KaraokeProperties.getInt("yandexMusicPeriodicCheckIntervalMinutes"),
            nowMs = System.currentTimeMillis(),
        )
    }

    /**
     * Один тик с явными параметрами (тестируемо без Spring/сети).
     *
     * @return true — тик реально выполнил обход; false — выключено/не пора/уже идёт.
     */
    fun runIfDue(
        albumService: YandexMusicAlbumService?,
        enabled: Boolean,
        intervalMinutes: Int,
        nowMs: Long,
    ): Boolean {
        if (!enabled) return false
        val interval = intervalMinutes.coerceAtLeast(1)
        if (!isDue(lastRunMs, nowMs, interval)) return false
        if (!running.compareAndSet(false, true)) return false
        try {
            lastRunMs = nowMs
            lastRunAtMs = nowMs
            val service = albumService ?: YandexMusicRuntime.albumService
            val authors = service.listWatchedAuthors()
            for (author in authors) {
                try {
                    service.checkAuthor(author, enqueue = true)
                } catch (e: Exception) {
                    AppLog.warn(
                        category = YandexMusicAlbumService.CATEGORY,
                        code = "YM-SCHED-001",
                        event = "yandex_music.scheduler.author_failed",
                        fields = mapOf("authorId" to author.id, "author" to author.author),
                        error = e,
                    )
                }
            }
            return true
        } catch (e: Exception) {
            AppLog.error(
                category = YandexMusicAlbumService.CATEGORY,
                code = "YM-SCHED-002",
                event = "yandex_music.scheduler.tick_failed",
                error = e,
            )
            return false
        } finally {
            running.set(false)
        }
    }

    companion object {
        /** Время последнего реального тика (epoch ms) для отображения в админке. */
        @Volatile
        var lastRunAtMs: Long = 0L
            private set

        /**
         * Пора ли выполнять очередную проверку. Первый запуск (`lastRunMs <= 0`) — да;
         * интервал < 1 трактуется как 1 минута.
         */
        fun isDue(
            lastRunMs: Long,
            nowMs: Long,
            intervalMinutes: Int,
        ): Boolean {
            if (lastRunMs <= 0L) return true
            val interval = intervalMinutes.coerceAtLeast(1) * 60_000L
            return nowMs - lastRunMs >= interval
        }
    }
}
