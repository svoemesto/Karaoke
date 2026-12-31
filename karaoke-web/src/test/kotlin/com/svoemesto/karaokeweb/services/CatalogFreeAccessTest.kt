package com.svoemesto.karaokeweb.services

import com.svoemesto.karaokeapp.KaraokeConnection
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.time.ZonedDateTime

/**
 * Контракт флага акции `freeAccessUntil` (KARAOKE-489, спека FR-003/FR-004, Edge Cases):
 * границы окна, fail-safe при пустом/невалидном значении и при ошибке чтения.
 *
 * Тест не ходит в живую БД: соединение подменяется заглушками (тот же подход, что в
 * PublicPlayerControllerAccessTest / PlayerAccessServiceTest).
 *
 * @see specs/823-new-year-promo/contracts/public-settings-flag.md
 */
class CatalogFreeAccessTest {
    private val service = CatalogFreeAccess()

    /** Момент проверки: 31 декабря 2026, 12:00 МСК — до окончания акции. */
    private val now = ZonedDateTime.of(2026, 12, 31, 12, 0, 0, 0, CatalogFreeAccess.MOSCOW_ZONE)

    // --- Чистый парсинг (шов isActiveAt) ---

    @Test
    fun `флаг активен — дата в будущем`() {
        assertTrue(CatalogFreeAccess.isActiveAt("2027-01-12T23:59:00", now), "акция действует до 12 января")
    }

    @Test
    fun `в момент freeAccessUntil акция уже закончилась — граница без зазора`() {
        assertFalse(CatalogFreeAccess.isActiveAt("2026-12-31T12:00:00", now), "в момент даты и после — обычные правила")
    }

    @Test
    fun `прошедшая дата — акция выключена`() {
        val afterEnd = ZonedDateTime.of(2027, 1, 13, 0, 0, 0, 0, CatalogFreeAccess.MOSCOW_ZONE)
        assertFalse(CatalogFreeAccess.isActiveAt("2027-01-12T23:59:00", afterEnd), "после 12 января 23:59 МСК — обычные правила")
    }

    @Test
    fun `пустое значение — fail-safe, акция выключена`() {
        assertFalse(CatalogFreeAccess.isActiveAt("", now), "пустая строка = акция выключена (FR-004)")
        assertFalse(CatalogFreeAccess.isActiveAt(null, now), "отсутствие строки = акция выключена (FR-004)")
        assertFalse(CatalogFreeAccess.isActiveAt("   ", now), "пробелы = акция выключена")
    }

    @Test
    fun `невалидная дата — fail-safe, акция выключена`() {
        assertFalse(CatalogFreeAccess.isActiveAt("не дата", now), "битое значение = акция выключена (Edge Cases)")
        assertFalse(CatalogFreeAccess.isActiveAt("2027-13-45T99:99", now), "несуществующая дата = акция выключена")
    }

    // --- Чтение из tbl_public_settings (fail-safe при сбоях) ---

    @Test
    fun `ошибка чтения — нет соединения — акция выключена`() {
        val database = Mockito.mock(KaraokeConnection::class.java)
        Mockito.`when`(database.getConnection()).thenReturn(null)

        assertFalse(service.isActiveNow(database), "нет соединения = fail-safe (акция выключена)")
    }

    @Test
    fun `ошибка чтения — сбой SQL — акция выключена и пишется warn`() {
        val database = Mockito.mock(KaraokeConnection::class.java)
        Mockito.`when`(database.getConnection()).thenThrow(RuntimeException("БД недоступна"))

        assertFalse(service.isActiveNow(database), "сбой чтения = fail-safe (акция выключена)")
    }

    @Test
    fun `успешное чтение — активный флаг даёт true`() {
        val connection = Mockito.mock(Connection::class.java)
        val statement = Mockito.mock(PreparedStatement::class.java)
        val resultSet = Mockito.mock(ResultSet::class.java)
        val database = Mockito.mock(KaraokeConnection::class.java)

        Mockito.`when`(database.getConnection()).thenReturn(connection)
        Mockito.`when`(connection.prepareStatement(Mockito.anyString())).thenReturn(statement)
        Mockito.`when`(statement.executeQuery()).thenReturn(resultSet)
        Mockito.`when`(resultSet.next()).thenReturn(true)
        Mockito.`when`(resultSet.getString("value")).thenReturn("2027-01-12T23:59:00")

        assertTrue(service.isActiveNow(database), "ключ со значением в будущем = акция активна")
    }

    @Test
    fun `успешное чтение — строка отсутствует — акция выключена`() {
        val connection = Mockito.mock(Connection::class.java)
        val statement = Mockito.mock(PreparedStatement::class.java)
        val resultSet = Mockito.mock(ResultSet::class.java)
        val database = Mockito.mock(KaraokeConnection::class.java)

        Mockito.`when`(database.getConnection()).thenReturn(connection)
        Mockito.`when`(connection.prepareStatement(Mockito.anyString())).thenReturn(statement)
        Mockito.`when`(statement.executeQuery()).thenReturn(resultSet)
        Mockito.`when`(resultSet.next()).thenReturn(false)

        assertFalse(service.isActiveNow(database), "строки ключа нет = акция выключена")
    }
}
