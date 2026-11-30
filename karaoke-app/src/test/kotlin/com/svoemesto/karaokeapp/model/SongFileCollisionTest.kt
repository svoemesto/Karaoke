package com.svoemesto.karaokeapp.model

import com.svoemesto.karaokeapp.FakeKaraokeConnection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito

/**
 * KARAOKE-436 / спека 794 (US4): проверка коллизии имени файла в каталоге.
 *
 * Один и тот же физический файл может лежать в `tbl_songs.file_name` под двумя
 * написаниями: **сырым** (`Чиж & Co` — легаси-импорт до санитайзера) и
 * **санитизированным** (`Чиж _ Co` — современный импорт). Поэтому проверка
 * коллизии обязана искать по ОБОИМ написаниям ([Song.findExistingByFileNameSpellings],
 * FR-006/FR-007 спеки 794), а `root_folder` — сравнивать СЫРЫМ значением:
 * в базе он всегда сырой.
 *
 * Тест проверяет форму SQL и привязанные значения без живой БД — `MockJdbc` +
 * [FakeKaraokeConnection] (обвязка аудита #336, пакет `PKG-SEC-SQLI`).
 *
 * @see Song.findExistingByFileNameSpellings
 * @see SqlWhere
 * @see knowledge/domains/catalog/components/song-entity.md
 * @see knowledge/domains/catalog/domain.md
 */
class SongFileCollisionTest {
    private val root = "/m/Чиж & Co"

    private fun find(
        mock: MockJdbc,
        spellings: List<String>,
        rootFolder: String = root,
    ): List<Song> =
        Song.findExistingByFileNameSpellings(
            fileNameSpellings = spellings,
            rootFolder = rootFolder,
            database = FakeKaraokeConnection(mock.connection),
            storageService = MockJdbc.storageService(),
            storageApiClient = MockJdbc.storageApiClient(),
        )

    /** Все SQL, ушедшие в `prepareStatement`, в порядке вызовов. */
    private fun preparedSqls(mock: MockJdbc): List<String> =
        Mockito
            .mockingDetails(mock.connection)
            .invocations
            .filter { it.method.name == "prepareStatement" }
            .map { it.arguments[0] as String }

    /** Все значения, привязанные через `setString`, в порядке вызовов. */
    private fun boundStrings(mock: MockJdbc): List<String> =
        Mockito
            .mockingDetails(mock.prepared)
            .invocations
            .filter { it.method.name == "setString" }
            .map { it.arguments[1] as String }

    @Test
    fun `оба написания ищутся отдельными параметризованными SELECT`() {
        val mock = MockJdbc()

        val songs = find(mock, listOf("Чиж & Co", "Чиж _ Co"))

        assertTrue(songs.isEmpty(), "пустой ResultSet — дубля нет, но запрос обязан уйти")
        val sqls = preparedSqls(mock)
        assertEquals(2, sqls.size, "по одному SELECT на каждое уникальное написание")
        sqls.forEach { sql ->
            assertTrue(sql.contains("LOWER(file_name) = ?"), "имя файла сравнивается параметром: $sql")
            assertTrue(sql.contains("LOWER(root_folder) = ?"), "папка сравнивается параметром: $sql")
            assertFalse(sql.contains("Чиж"), "значение не попадает в текст SQL: $sql")
        }
        assertEquals(
            listOf("чиж & co", "/m/чиж & co", "чиж _ co", "/m/чиж & co"),
            boundStrings(mock),
            "привязаны значения как есть: «&» не превращается в «_», папка — сырая",
        )
    }

    @Test
    fun `повтор написания схлопывается в один SELECT`() {
        val mock = MockJdbc()

        find(mock, listOf("Чиж _ Co", "Чиж _ Co", "Чиж _ Co"))

        assertEquals(1, preparedSqls(mock).size, "одинаковые написания — один SELECT, а не три")
        assertEquals(2, boundStrings(mock).size, "одна пара параметров: имя файла + папка")
    }

    @Test
    fun `пустой набор написаний не обращается к базе`() {
        val mock = MockJdbc()

        assertTrue(find(mock, emptyList()).isEmpty())
        assertEquals(
            0,
            Mockito.mockingDetails(mock.connection).invocations.size,
            "пустой набор — пустой результат без SELECT (не ошибка)",
        )
    }

    @Test
    fun `пустая папка не обращается к базе`() {
        val mock = MockJdbc()

        assertTrue(find(mock, listOf("Чиж & Co"), rootFolder = "").isEmpty())
        assertEquals(
            0,
            Mockito.mockingDetails(mock.connection).invocations.size,
            "пустая папка — пустой результат без SELECT (не ошибка)",
        )
    }

    @Test
    fun `root_folder сравнивается сырым — амперсанд не подменяется`() {
        val mock = MockJdbc()

        find(mock, listOf("Чиж _ Co"))

        assertEquals(
            listOf("чиж _ co", "/m/чиж & co"),
            boundStrings(mock),
            "папка «$root» уходит в SQL как есть, без санитайзинга путей",
        )
    }
}
