package com.svoemesto.karaokeapp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Привязка demucs к выбранной видеокарте и безопасное имя файла лога шага.
 * Инцидент 2026-12-28: `--gpus all` отдавал demucs и GTX 1070, и занятую LLM
 * RTX 4060 Ti; хвост вывода в имени лог-файла не давал сохранить лог DEMUCS2.
 */
class DemucsGpuFlagsTest {
    @Test
    fun `uuid ограничивает демюкс одной видеокартой`() {
        assertEquals(
            listOf("--gpus", "device=GPU-test-uuid"),
            demucsGpuFlags(device = "cuda", gpuUuid = "GPU-test-uuid"),
        )
    }

    @Test
    fun `пустой uuid сохраняет прежний режим всех gpu`() {
        assertEquals(listOf("--gpus", "all"), demucsGpuFlags(device = "cuda", gpuUuid = null))
        assertEquals(listOf("--gpus", "all"), demucsGpuFlags(device = "cuda", gpuUuid = "  "))
    }

    @Test
    fun `режим cpu не получает gpu-флаги`() {
        assertTrue(demucsGpuFlags(device = "cpu", gpuUuid = "GPU-test-uuid").isEmpty())
    }

    @Test
    fun `имя лога не содержит хвост вывода и укладывается в лимит пути`() {
        val description = "Демукс 2 [вывод]:\n" + "ошибка\n".repeat(1000)

        val path =
            KaraokeProcessWorker.logFileNameFor(
                timestamp = "2026-12-28 07-35-23",
                name = "[7Б] - [The Best] - «Молодые ветра»",
                description = description,
            )

        assertTrue(path.endsWith(".log"))
        assertTrue(path.length <= 240)
        assertTrue(path.contains("Демукс 2"))
        assertFalse(path.contains("\n"))
        assertFalse(path.contains("ошибка"))
    }
}
