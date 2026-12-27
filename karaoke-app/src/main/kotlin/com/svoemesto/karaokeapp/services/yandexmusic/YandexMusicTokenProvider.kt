package com.svoemesto.karaokeapp.services.yandexmusic

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest

/**
 * Статус OAuth-токена Яндекс.Музыки (FR-001/FR-002).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
enum class YandexMusicTokenStatus {
    OK,
    MISSING,
    INVALID,
    UNAUTHORIZED,
}

/**
 * Состояние токена: статус, извлечённый токен (только для внутренних вызовов, НИКОГДА не
 * показывать и не логировать) и человекочитаемые сообщение/инструкция.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
data class YandexMusicTokenState(
    val status: YandexMusicTokenStatus,
    val token: String?,
    val message: String,
    val instruction: String,
)

/**
 * Чтение OAuth-токена Яндекс.Музыки из файла владельца
 * `/sm-karaoke/system/yandex_music_token.txt` (FR-001/FR-002).
 *
 * Файл читается при каждом обращении — обновление действует без перезапуска приложения.
 * Приложение собственный OAuth-flow не выполняет. Значение токена не логируется и не
 * возвращается в UI/API/БД.
 *
 * Поддерживаемые форматы содержимого (KARAOKE-473):
 * 1. одна строка — сам токен;
 * 2. redirect-фрагмент `access_token=<token>&token_type=bearer&...` — берётся значение
 *    `access_token` до `&`;
 * 3. фрагмент без префикса `<token>&token_type=...` — часть до первого `&`.
 *
 * Невалидно: пустой файл, несколько непустых строк, пустое значение/пробелы/управляющие
 * символы.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
class YandexMusicTokenProvider(
    private val tokenFile: Path = Paths.get(YandexMusicConfig.TOKEN_FILE),
) {
    /** Отпечаток содержимого файла, для которого сервер вернул 401. */
    @Volatile
    private var unauthorizedFingerprint: String? = null

    /**
     * Текущее состояние токена. Читает файл при каждом вызове.
     */
    fun currentState(): YandexMusicTokenState {
        val content =
            try {
                if (!Files.isRegularFile(tokenFile)) {
                    return missingState()
                }
                String(Files.readAllBytes(tokenFile), StandardCharsets.UTF_8)
            } catch (e: Exception) {
                return missingState()
            }

        val token =
            parseToken(content)
                ?: return YandexMusicTokenState(
                    status = YandexMusicTokenStatus.INVALID,
                    token = null,
                    message = "Файл токена некорректен: ожидается одна строка с токеном или redirect-фрагмент с access_token",
                    instruction = tokenInstruction(),
                )

        val fingerprint = fingerprint(content)
        if (unauthorizedFingerprint == fingerprint) {
            return YandexMusicTokenState(
                status = YandexMusicTokenStatus.UNAUTHORIZED,
                token = null,
                message = "Яндекс.Музыка вернула 401: требуется переавторизация",
                instruction = tokenInstruction(),
            )
        }
        return YandexMusicTokenState(
            status = YandexMusicTokenStatus.OK,
            token = token,
            message = "Токен прочитан",
            instruction = "",
        )
    }

    /**
     * Токен для запроса или `null`, если он отсутствует/некорректен/отмечен как 401.
     * Возвращаемое значение нельзя логировать/показывать.
     */
    fun tokenForRequest(): String? = currentState().takeIf { it.status == YandexMusicTokenStatus.OK }?.token

    /**
     * Пометить содержимое текущего файла как получившее 401 (до изменения файла).
     */
    fun markUnauthorized() {
        try {
            if (!Files.isRegularFile(tokenFile)) return
            val content = String(Files.readAllBytes(tokenFile), StandardCharsets.UTF_8)
            if (parseToken(content) != null) {
                unauthorizedFingerprint = fingerprint(content)
            }
        } catch (_: Exception) {
        }
    }

    private fun missingState(): YandexMusicTokenState =
        YandexMusicTokenState(
            status = YandexMusicTokenStatus.MISSING,
            token = null,
            message = "Файл токена не найден: ${YandexMusicConfig.TOKEN_FILE}",
            instruction = tokenInstruction(),
        )

    private fun fingerprint(content: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(content.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        /**
         * Инструкция владельца по получению токена/формату файла (без секретов).
         *
         * @see knowledge/product/features/yandex-music-downloader.md
         */
        fun tokenInstruction(): String =
            "Получите OAuth-токен Яндекс.Музыки один раз (implicit OAuth/Device Flow), " +
                "положите его в файл ${YandexMusicConfig.TOKEN_FILE} одной строкой " +
                "(можно полный redirect-фрагмент с access_token), права 600. " +
                "Файл должен лежать вне репозитория. После обновления файла перезапуск приложения не нужен."

        /**
         * Разобрать содержимое файла токена. Возвращает `null` для невалидного формата.
         * Значение не должно попадать в логи.
         */
        fun parseToken(raw: String): String? {
            val cleaned = raw.replace("\uFEFF", "").trim()
            if (cleaned.isEmpty()) return null
            val nonEmptyLines = cleaned.split('\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }
            if (nonEmptyLines.size != 1) return null
            val line = nonEmptyLines[0]
            if (line.any { it.isWhitespace() || it.isISOControl() }) return null

            val value =
                when {
                    line.contains("access_token=") -> line.substringAfter("access_token=").substringBefore('&').substringBefore('#')
                    line.contains('&') -> line.substringBefore('&')
                    else -> line
                }.trim()

            if (value.isEmpty()) return null
            if (value.any { it.isWhitespace() || it.isISOControl() }) return null
            // Токен не должен выглядеть как ключ=значение (например, token_type=bearer без токена).
            if (value == "access_token" || value.contains('=')) return null
            return value
        }
    }
}
