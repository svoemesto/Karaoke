package com.svoemesto.karaokeweb.services

import com.svoemesto.karaokeapp.AppLog
import com.svoemesto.karaokeapp.KaraokeConnection
import org.springframework.stereotype.Component
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException

/**
 * Флаг новогодней акции (KARAOKE-489/483): бесплатный доступ всей коллекции до даты
 * `freeAccessUntil`.
 *
 * Читает ключ `freeAccessUntil` из `tbl_public_settings` (Postgres key/value — штатная
 * operational-инфраструктура прод-сервера, прецеденты: `newsAutoPublishKillSwitch`,
 * `yandexSmartCaptcha*`). Значение — ISO-8601 дата/время в Europe/Moscow; пусто / строка
 * отсутствует / невалидное значение / ошибка чтения → акция ВЫКЛЮЧЕНА (fail-safe — по образцу
 * [News.isNewsAutoPublishKillSwitchActive], News.kt:489-512: при сбое флаг считается
 * выключенным, обычные правила доступа).
 *
 * Флаг НЕ выдаёт премиум: он добавляет одно слагаемое только к решению о ПРОСМОТРЕ —
 * [PublicPlayerController.access], [PublicPlayerController.readiness] и
 * [PlayerAccessService.evaluate] (перепроверка в момент отдачи байт). Экспорт
 * (`canExport`/playerfile), `scope=SONG`-подписки, `SiteUser.isEffectivePremium` и SKIP-гейт
 * (BR-022) акцией не затрагиваются.
 *
 * Без кеша: kill-switch (экстренное выключение флага при инциденте) MUST действовать
 * немедленно; запрос — один tiny indexed-поиск по ключу. TTL-кеш (прецедент spec
 * 249-public-settings-cache) — отложенная оптимизация при нагрузке, вне скоупа акции.
 *
 * @see knowledge/product/features/new-year-promo.md
 * @see knowledge/domains/karaoke-web/components/public-controllers-4.md
 */
@Component
open class CatalogFreeAccess {
    /** Активно ли акционное окно прямо сейчас (для текущего момента). */
    open fun isActiveNow(database: KaraokeConnection): Boolean = isActiveAt(readRawValue(database), ZonedDateTime.now(MOSCOW_ZONE))

    private fun readRawValue(database: KaraokeConnection): String? =
        try {
            val connection = database.getConnection() ?: return null
            connection
                .prepareStatement("SELECT value FROM tbl_public_settings WHERE key = ?")
                .use { ps ->
                    ps.setString(1, SETTING_KEY)
                    ps.executeQuery().use { rs -> if (rs.next()) rs.getString("value") else null }
                }
        } catch (e: Exception) {
            // BR-178/KARAOKE-387: SLF4J/AppLog — одна строка с машиночитаемым кодом, без
            // стектрейса (стек только при LOG_STACKTRACES=true). Fail-safe: акция выключена.
            AppLog.warn(
                category = LOG_CATEGORY,
                code = "FREE-ACCESS-001",
                event = "catalog.freeaccess.read.failed",
                fields = mapOf("reason" to "${e::class.simpleName}: ${e.message}"),
                error = e,
            )
            null
        }

    companion object {
        /** Ключ акции в tbl_public_settings. */
        const val SETTING_KEY = "freeAccessUntil"

        /** Категория журнала (та же, что у решений доступа плеера — infra.player.access). */
        const val LOG_CATEGORY = "infra.player.access"

        /** Таймзона флага — как в Song.freeAccessWindowEnd / SongStateResolver. */
        val MOSCOW_ZONE: ZoneId = ZoneId.of("Europe/Moscow")

        /**
         * Чистый парсинг значения флага (шов для тестов): `now < freeAccessUntil` в
         * Europe/Moscow. Пустое/невалидное значение → false (fail-safe: акция выключена).
         * Граница: в момент `freeAccessUntil` и после — обычные правила (без зазора).
         */
        fun isActiveAt(rawValue: String?, now: ZonedDateTime): Boolean {
            if (rawValue.isNullOrBlank()) return false
            return try {
                now.isBefore(LocalDateTime.parse(rawValue.trim()).atZone(MOSCOW_ZONE))
            } catch (e: DateTimeParseException) {
                AppLog.warn(
                    category = LOG_CATEGORY,
                    code = "FREE-ACCESS-002",
                    event = "catalog.freeaccess.invalid.value",
                    fields = mapOf("reason" to "${e::class.simpleName}: ${e.message}"),
                    error = e,
                )
                false
            }
        }
    }
}
