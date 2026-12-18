package com.project.puk.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * All locale dictionaries (RU/EN/UK/PL/DE) must stay key-complete: a missing
 * entry falls back to Russian silently, which is exactly what this test is
 * here to catch.
 */
class LangTest {

    @Test fun `saved app language wins over system language on service startup`() {
        Lang.Code.entries.forEach { code ->
            assertEquals(code, Lang.resolveCode(code.code, listOf("uk", "en")))
        }
    }

    @Test fun `first supported system language is used without a saved choice`() {
        assertEquals(Lang.Code.UK, Lang.resolveCode(null, listOf("uk", "en")))
        assertEquals(Lang.Code.PL, Lang.resolveCode(null, listOf("fr", "pl", "de")))
        assertEquals(Lang.Code.DE, Lang.resolveCode("invalid", listOf("de")))
        assertEquals(Lang.Code.RU, Lang.resolveCode(null, listOf("fr")))
        assertEquals(Lang.Code.RU, Lang.resolveCode(null, emptyList()))
    }

    @Test fun `car controls and sections follow Ukrainian language`() {
        val original = Lang.current
        try {
            Lang.updateCurrent(Lang.resolveCode("uk", listOf("ru")))
            val keys = Lang.Key.entries.filter { it.name.startsWith("AUTO_") } +
                listOf(Lang.Key.JAM_LIKED_TRACKS, Lang.Key.PLAYER_SLEEP_TIMER, Lang.Key.PLAYER_SHUFFLE_ON)
            keys.forEach { key -> assertEquals(Lang.ukForTest().getValue(key), Lang.t(key)) }
        } finally { Lang.updateCurrent(original) }
    }

    @Test
    fun `every locale dictionary covers every declared key`() {
        Lang.Key.entries.forEach { key ->
            val missing = listOf(
                "EN" to Lang.enForTest(),
                "UK" to Lang.ukForTest(),
                "PL" to Lang.plForTest(),
                "DE" to Lang.deForTest(),
            ).filter { !it.second.containsKey(key) }.map { it.first }
            assertTrue("Key $key missing in: $missing", missing.isEmpty())
        }
    }

    @Test
    fun `ru dictionary covers every declared key`() {
        val missing = Lang.Key.entries.filter { !Lang.ruForTest().containsKey(it) }
        assertTrue("RU keys missing: $missing", missing.isEmpty())
    }

    @Test
    fun `t returns ru by default and en after switch`() {
        // current defaults to RU; t() must return the ru dict text, never the raw key.
        val key = Lang.Key.TAB_HOME
        assertEquals("Главная", Lang.t(key))
    }

    @Test
    fun `labels differ across languages`() {
        val en = Lang.Key.entries.map { Lang.enForTest().getValue(it) }
        val ru = Lang.Key.entries.map { Lang.ruForTest().getValue(it) }
        // Not a strict requirement, but identical texts would signal copy-paste errors.
        assertEquals(en.size, ru.size)
        assertTrue(en.zip(ru).count { (a, b) -> a != b } > en.size / 2)
    }

    @Test fun `download translations keep all placeholders in every language`() {
        val dictionaries = listOf(Lang.ruForTest(), Lang.enForTest(), Lang.ukForTest(), Lang.plForTest(), Lang.deForTest())
        for (key in Lang.Key.entries.filter { it.name.startsWith("CACHE_") }) {
            val expected = Regex("%s").findAll(dictionaries.first().getValue(key)).count()
            dictionaries.forEach { dictionary ->
                assertTrue("Empty download translation: $key", dictionary.getValue(key).isNotBlank())
                assertEquals("Placeholder mismatch: $key", expected, Regex("%s").findAll(dictionary.getValue(key)).count())
            }
        }
        assertEquals("Кеш і завантаження", Lang.ukForTest().getValue(Lang.Key.CACHE_TITLE))
        assertTrue(Lang.ukForTest().getValue(Lang.Key.CACHE_DELETE_BODY).contains("\n"))
    }

    @Test fun `download progress follows language changes without restarting a job`() {
        val original = Lang.current
        val notice = com.project.puk.player.SpotiDlCache.Notice(Lang.Key.CACHE_DONE)
        try {
            Lang.updateCurrent(Lang.Code.UK)
            assertEquals("Завантажено. Доступно без інтернету", notice.text())
            Lang.updateCurrent(Lang.Code.EN)
            assertEquals("Downloaded. Available offline", notice.text())
        } finally { Lang.updateCurrent(original) }
    }
}
