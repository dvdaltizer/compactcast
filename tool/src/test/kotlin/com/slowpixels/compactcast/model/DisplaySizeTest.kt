package com.slowpixels.compactcast.model

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DisplaySizeTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun defaultsToMediumAndPersistsValidChoices() {
        val file = File(tmp.newFolder(), "settings.properties")
        val s1 = Settings(file)
        assertEquals("medium", s1.v.displaySize)
        assertEquals(3, s1.v.showColumns)
        assertEquals(3.2f, s1.v.rowArtUnits, 0.001f)

        s1.update { it.copy(displaySize = "small") }
        val s2 = Settings(file)
        assertEquals("small", s2.v.displaySize)
        assertEquals(4, s2.v.showColumns)
        assertEquals(2.3f, s2.v.rowArtUnits, 0.001f)

        s2.update { it.copy(displaySize = "large") }
        val s3 = Settings(file)
        assertEquals("large", s3.v.displaySize)
        assertEquals(2, s3.v.showColumns)
        assertEquals(4.3f, s3.v.rowArtUnits, 0.001f)
    }

    @Test fun unknownSavedValueFallsBackToMedium() {
        val file = File(tmp.newFolder(), "settings.properties")
        Prefs(file).edit().putString("displaySize", "giant").apply()
        val s = Settings(file)
        assertEquals("medium", s.v.displaySize)
        assertEquals(3, s.v.showColumns)
    }
}
