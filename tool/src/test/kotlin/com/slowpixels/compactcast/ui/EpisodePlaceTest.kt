package com.slowpixels.compactcast.ui

import kotlin.test.Test
import kotlin.test.assertEquals

class EpisodePlaceTest {
    @Test
    fun formatsHourPlusEpisodesWithHoursOnBothSides() {
        assertEquals("0:40:44", episodePlace(2444.0, 6610.0))
        assertEquals("1:50:10", episodePlace(6610.0, 6610.0))
        assertEquals("0:00:00", episodePlace(-5.0, 3600.0))
    }

    @Test
    fun formatsUnderOneHourEpisodesWithoutHours() {
        assertEquals("0:00", episodePlace(0.0, 1800.0))
        assertEquals("12:05", episodePlace(725.0, 3599.0))
        assertEquals("59:59", episodePlace(3599.0, 3599.0))
    }
}
