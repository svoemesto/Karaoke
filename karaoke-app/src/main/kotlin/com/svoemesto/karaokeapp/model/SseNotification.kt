package com.svoemesto.karaokeapp.model

import com.svoemesto.karaokeapp.HealthReportDTO
import com.svoemesto.karaokeapp.monitor.MonitorAlertDto

/**
 * Класс Sse Notification.
 *
 * @see archive/docs/features/sse-notifications.md
 */
data class SseNotification(
    val type: SseNotificationType,
    val data: Any,
) {
    companion object {
        fun recordChange(recordChangeMessage: RecordChangeMessage): SseNotification =
            SseNotification(SseNotificationType.RECORD_CHANGE, recordChangeMessage)

        fun recordAdd(recordAddMessage: RecordAddMessage): SseNotification =
            SseNotification(SseNotificationType.RECORD_ADD, recordAddMessage)

        fun recordDelete(recordDeleteMessage: RecordDeleteMessage): SseNotification =
            SseNotification(SseNotificationType.RECORD_DELETE, recordDeleteMessage)

        fun processWorkerState(processWorkerStateMessage: ProcessWorkerStateMessage): SseNotification =
            SseNotification(SseNotificationType.PROCESS_WORKER_STATE, processWorkerStateMessage)

        fun processCountWaiting(processCountWaitingMessage: ProcessCountWaitingMessage): SseNotification =
            SseNotification(SseNotificationType.PROCESS_COUNT_WAITING, processCountWaitingMessage)

        // specs/118 #397: factory для CACHE_QUEUE_SIZE — отдельный SSE-канал
        // (не смешивается с PROCESS_COUNT_WAITING).
        fun cacheQueueSize(cacheQueueSizeMessage: CacheQueueSizeMessage): SseNotification =
            SseNotification(SseNotificationType.CACHE_QUEUE_SIZE, cacheQueueSizeMessage)

        // specs/129-hrpool-badge (OpenProject #129): размер пула HealthReportBatchPool.
        // Рассылается broadcast (не addressed — нужен всем вкладкам с бейджем).
        fun healthReportPoolCount(message: HealthReportPoolCountMessage): SseNotification =
            SseNotification(SseNotificationType.HEALTH_REPORT_POOL_COUNT, message)

        fun message(message: Message): SseNotification = SseNotification(SseNotificationType.MESSAGE, message)

        fun error(error: Message): SseNotification = SseNotification(SseNotificationType.ERROR, error)

        fun dummy(): SseNotification = SseNotification(SseNotificationType.DUMMY, "dummy")

        fun log(text: String): SseNotification = SseNotification(SseNotificationType.LOG, text)

        fun crud(crudMessage: List<List<String>>): SseNotification = SseNotification(SseNotificationType.CRUD, crudMessage)

        fun sync(syncMessage: List<List<String>>): SseNotification = SseNotification(SseNotificationType.SYNC, syncMessage)

        fun healthReports(
            songId: Long,
            healthReportDtoList: List<HealthReportDTO>,
        ): SseNotification =
            SseNotification(
                SseNotificationType.HEALTH_REPORTS,
                mapOf(
                    "songId" to songId,
                    "healthReportDtoList" to healthReportDtoList,
                ),
            )

        // specs/132-hrwaiting-pool (OpenProject #132): размер реального пула
        // WAITING-задач HealthReportBatchPool.waitingQueue. Broadcast (не
        // addressed — нужен всем вкладкам с бейджем).
        fun healthReportWaitingPoolSize(message: HealthReportWaitingPoolSizeMessage): SseNotification =
            SseNotification(SseNotificationType.HEALTH_REPORT_WAITING_POOL_SIZE, message)

        fun monitorAlerts(alerts: List<MonitorAlertDto>): SseNotification = SseNotification(SseNotificationType.MONITOR_ALERTS, alerts)

        /**
         * KARAOKE-480 (спека 800, FR-022): событие завершения/ошибки задачи скачивания
         * альбома Яндекс.Музыки. Payload — `contracts/api-admin.md` (SSE).
         *
         * @see knowledge/product/features/yandex-music-downloader.md
         */
        fun yandexMusicAlbum(
            albumId: Long,
            authorId: Long,
            authorName: String,
            albumTitle: String,
            status: String,
            downloaded: Int,
            skipped: Int,
            failed: Int,
            total: Int,
            message: String = "",
        ): SseNotification =
            SseNotification(
                SseNotificationType.YANDEX_MUSIC_DOWNLOAD,
                mapOf(
                    "albumId" to albumId,
                    "authorId" to authorId,
                    "authorName" to authorName,
                    "albumTitle" to albumTitle,
                    "status" to status,
                    "downloaded" to downloaded,
                    "skipped" to skipped,
                    "failed" to failed,
                    "total" to total,
                    "message" to message,
                ),
            )
    }
}
