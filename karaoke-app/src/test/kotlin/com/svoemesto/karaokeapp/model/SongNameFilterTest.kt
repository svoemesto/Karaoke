package com.svoemesto.karaokeapp.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/**
 * KARAOKE-436 / спека 794: значение фильтра каталога сравнивается с каталогом
 * **как есть** — без преобразования, предназначенного для путей и имён файлов.
 *
 * Преобразование путей (`SanitizePath`) заменяет `&` на `_`, `:` на `-`,
 * `'` на обратную кавычку, `$` на `s`, `*` на `x`, а `!`, `?`, `;`, `"`,
 * `<`, `>` и `|` — на `_`. Оно нужно там, где значение является путём или
 * именем файла, но НЕ там, где значение сравнивается с именем в каталоге:
 * в базе имена хранятся сырыми (`Чиж & Co`), поэтому преобразованное
 * значение не совпадает ни с одной записью. В `LIKE`-фильтрах дефект
 * дополнительно даёт ложные совпадения: `_` работает как wildcard
 * «любой один символ», и запрос «Бонни & Клайд» находит «Бонни и Клайд».
 *
 * Тест **красный** на коде до правки: в `where.params` приходит «чиж _ co»
 * вместо «чиж & co» (факт зафиксирован в отчёте `report.md`, п. T005).
 *
 * @see Song.getWhereList
 * @see knowledge/domains/catalog/components/song-entity.md
 * @see knowledge/domains/catalog/domain.md
 */
class SongNameFilterTest {
    private fun where(vararg args: Pair<String, String>): SqlWhere =
        Song.getWhereList(tableName = "tbl_songs", args = mapOf(*args), sync = false)

    @Test
    fun `author — строгое сравнение получает сырое имя с амперсандом`() {
        val where = where("author" to "Чиж & Co")

        assertEquals(
            listOf<Any?>("чиж & co"),
            where.params,
            "фильтр по автору обязан сравнивать имя как есть: «чиж & co», а не «чиж _ co»",
        )
    }

    @Test
    fun `song_author — LIKE получает сырое имя, а не подстановку`() {
        val where = where("song_author" to "Глеб Самойлоff & The MatriXX")

        assertEquals(
            listOf<Any?>("%глеб самойлоff & the matrixx%"),
            where.params,
            "LIKE по автору ищет по сырому имени; «_» не должен подменять «&»",
        )
    }

    @Test
    fun `song_album — LIKE получает сырое название альбома`() {
        val where = where("song_album" to "Sex & Violence")

        assertEquals(
            listOf<Any?>("%sex & violence%"),
            where.params,
            "альбом «Sex & Violence» обязан искаться по своему названию",
        )
    }

    @Test
    fun `album — строгое сравнение получает сырое название альбома`() {
        val where = where("album" to "Sex & Violence")

        assertEquals(
            listOf<Any?>("sex & violence"),
            where.params,
            "точное сравнение по альбому не должно менять символ «&»",
        )
    }

    @Test
    fun `song_name — LIKE получает сырое название песни`() {
        val where = where("song_name" to "Бонни & Клайд")

        assertEquals(
            listOf<Any?>("%бонни & клайд%"),
            where.params,
            "поиск по названию песни сравнивает «&» как символ, а не как wildcard",
        )
    }

    @Test
    fun `author_in — набор имён приходит сырым`() {
        val where =
            where(
                "author_in" to
                    "Чиж & Co${Song.AUTHOR_IN_DELIMITER}Глеб Самойлоff & The MatriXX",
            )

        assertEquals(
            listOf<Any?>("чиж & co", "глеб самойлоff & the matrixx"),
            where.params,
            "алиас резолвится в реальные имена, и каждое идёт в IN без преобразования",
        )
    }

    @Test
    fun `значения фильтров остаются параметрами, а не частью SQL`() {
        val where =
            where(
                "author" to "Чиж & Co",
                "song_name" to "Бонни & Клайд",
                "album" to "Sex & Violence",
            )
        val sql = where.joinToString(" AND ")

        listOf("чиж", "бонни", "violence").forEach { needle ->
            assertFalse(
                sql.contains(needle, ignoreCase = true),
                "значение «$needle» не попадает в структуру SQL — только параметром «?»",
            )
        }
        assertEquals(3, where.params.size, "три значения — три параметра")
    }
}
