package com.slowpixels.compactcast.model

import com.slowpixels.compactcast.feeds.FeedParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Values from outside that must never reach the library, and files written whole or not at all (review 1.4, 1.8). */
class SafetyTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun nanAndInfinityAreNotTimes() {
        for (s in listOf("NaN", "Infinity", "-Infinity", "NaN:NaN", "1:NaN", "-5")) {
            assertNull(s, Clock.parse(s))
            assertNull(s, FeedParser.parseDuration(s))
        }
        assertEquals(3723.0, Clock.parse("1:02:03")!!, 0.0)
        assertEquals(3723.0, FeedParser.parseDuration("1:02:03")!!, 0.0)
        assertNull(Double.NaN.asTime())
        assertEquals(1.5, 1.5.asTime()!!, 0.0)
    }

    @Test fun writeWholeReplacesTheFileAndLeavesNoTemp() {
        val f = tmp.newFile("a.json")
        f.writeText("old")
        assertTrue(writeWhole(f, "new"))
        assertEquals("new", f.readText())
        assertTrue(f.parentFile!!.listFiles()!!.none { it.extension == "tmp" })
    }

    @Test fun aFailedWriteKeepsTheOldFile() {
        val dir = tmp.newFolder("d")
        val f = java.io.File(dir, "a.json").apply { writeText("old") }
        // A read-only parent directory prevents creating the temp file beside f.
        assertTrue(dir.setWritable(false, false))
        try {
            assertFalse(writeWhole(f, "new"))
            assertEquals("old", f.readText())
            assertTrue(dir.listFiles()!!.none { it.extension == "tmp" })
        } finally {
            dir.setWritable(true, false)
        }
    }

    @Test fun concurrentWriteWholeNeverCorruptsOrLeavesTemp() {
        val dir = tmp.newFolder("concurrent")
        val f = java.io.File(dir, "shared.json").apply { writeText("{}") }
        val payloads = (0 until 8).map { t -> """{"thread":$t,"pad":"${"x".repeat(256)}"}""" }.toSet()
        val ok = java.util.concurrent.atomic.AtomicBoolean(true)
        val threads = (0 until 8).map { t ->
            Thread {
                val payload = """{"thread":$t,"pad":"${"x".repeat(256)}"}"""
                repeat(40) { if (!writeWhole(f, payload)) ok.set(false) }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertTrue(ok.get())
        assertTrue(f.readText() in payloads)
        assertTrue(dir.listFiles()!!.none { it.extension == "tmp" })
    }
}
