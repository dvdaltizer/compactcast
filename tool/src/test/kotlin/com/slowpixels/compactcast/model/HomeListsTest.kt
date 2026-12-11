package com.slowpixels.compactcast.model

import com.slowpixels.compactcast.ui.Home
import org.junit.Assert.assertEquals
import org.junit.Test

/** Home's lists: My Feed, New, Shows and Downloads, and Playlists once there's one. */
class HomeListsTest {
    @Test fun playlistsOnlyOnceThereIsOne() {
        assertEquals(listOf(0, 5, 1, 2), Home.lists(hasPlaylists = false))
        assertEquals(listOf(0, 5, 1, 2, 3), Home.lists(hasPlaylists = true))
    }
}
