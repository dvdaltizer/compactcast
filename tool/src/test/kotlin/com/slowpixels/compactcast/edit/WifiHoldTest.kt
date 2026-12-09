package com.slowpixels.compactcast.edit

import com.slowpixels.compactcast.feeds.Connection
import com.slowpixels.compactcast.feeds.Net
import com.slowpixels.compactcast.feeds.WaitForWifi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Download on Wi-Fi only: what waits, when it's picked and all the way through a transfer (David, Dec 8). */
class WifiHoldTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun offWifiADownloadOrAGroqUploadWaits() {
        // Not downloaded yet: it waits, whoever transcribes.
        assertTrue(WorkService.waitsForWifi(wifiOnly = true, wifi = false, downloaded = false, usesGroq = false))
        assertTrue(WorkService.waitsForWifi(wifiOnly = true, wifi = false, downloaded = false, usesGroq = true))
        // Downloaded, but its audio would go up to Groq: as big as the download.
        assertTrue(WorkService.waitsForWifi(wifiOnly = true, wifi = false, downloaded = true, usesGroq = true))
    }

    @Test fun nothingWaitsOnWifiOrWithTheSettingOff() {
        for (downloaded in listOf(false, true)) for (groq in listOf(false, true)) {
            assertFalse(WorkService.waitsForWifi(wifiOnly = true, wifi = true, downloaded = downloaded, usesGroq = groq))
            assertFalse(WorkService.waitsForWifi(wifiOnly = false, wifi = false, downloaded = downloaded, usesGroq = groq))
            assertFalse(WorkService.waitsForWifi(wifiOnly = false, wifi = true, downloaded = downloaded, usesGroq = groq))
        }
    }

    @Test fun whatNeedsNoTransferIsNotHeld() {
        // Downloaded, nothing to upload: nothing of an episode's size moves, so mobile data is no reason to wait.
        assertFalse(WorkService.waitsForWifi(wifiOnly = true, wifi = false, downloaded = true, usesGroq = false))
    }

    @Test fun untilThePhoneHasSaidItIsNotWifi() {
        // Before the first reading of the network nothing counts as Wi-Fi: it used to start as true, and whatever was
        // picked before the reading went out as if on Wi-Fi.
        assertFalse(Connection.wifi)
        // Wi-Fi is a network that's up and isn't metered (a phone's hotspot is Wi-Fi by name, and mobile data all the same).
        assertTrue(Connection.isWifi(connected = true, metered = false))
        assertFalse(Connection.isWifi(connected = true, metered = true))
        assertFalse(Connection.isWifi(connected = false, metered = false))
    }

    @Test fun aDownloadOffWifiEndsWaitingBeforeItAsksForAnything() {
        val dest = File(tmp.newFolder(), "episode.mp3")
        var stopChecks = 0
        try {
            // No such host: if it tried to connect, it would fail another way.
            Net.download("https://nowhere.invalid/episode.mp3", dest, isStopped = { stopChecks++; false }, offWifi = { true }) { }
            fail("It went ahead off Wi-Fi")
        } catch (w: WaitForWifi) {
            // Waiting, not failed, and nothing left behind.
        }
        assertEquals(0, stopChecks)
        assertFalse(dest.exists())
        assertFalse(File(dest.path + ".part").exists())
    }
}
