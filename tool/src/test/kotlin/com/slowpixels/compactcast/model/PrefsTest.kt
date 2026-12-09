package com.slowpixels.compactcast.model

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Prefs writes and reads UTF-8 cleanly so non-ASCII settings and keys survive restarts without mojibake. */
class PrefsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun utf8ValuesKeysAndSetsRoundTripAcrossRestarts() {
        val file = tmp.newFile("settings.properties")
        val instructions = "Skip intro — don’t cut café, Łukasz, 日本語"
        val key = "seen:https://example.com/café/rss"
        val items = setOf("ep-café", "ep-em—dash", "ep-日本語")

        Prefs(file).edit()
            .putString("globalInstructions", instructions)
            .putStringSet(key, items)
            .apply()

        // First reload from disk, then save again and reload to confirm no compounding corruption.
        val first = Prefs(file)
        assertEquals(instructions, first.getString("globalInstructions", null))
        assertEquals(items, first.getStringSet(key, null))

        first.edit().putInt("tally", 1).apply()

        val second = Prefs(file)
        assertEquals(instructions, second.getString("globalInstructions", null))
        assertEquals(items, second.getStringSet(key, null))
        assertEquals(1, second.getInt("tally", 0))
    }
}
