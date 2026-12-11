package com.slowpixels.compactcast.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The problem log must never carry a token, an email address or the shows someone listens to. */
class ProblemsTest {
    @Test fun hidesAnythingShapedLikeAToken() {
        // Made up, built at run time so nothing token-shaped sits in the code.
        val token = "tok_" + "Ab3".repeat(12)
        assertEquals("token [hidden] refused", Problems.scrub("token $token refused"))
        assertEquals("Authorization: Bearer [hidden]", Problems.scrub("Authorization: Bearer eyJhbGciOi.abc.def"))
        val jwt = "eyJ" + "hbGciOiJSUzI1NiJ9".repeat(2) + ".eyJ" + "zdWIiOiIxMjM0NTY3ODkwIn0".repeat(2)
        assertFalse(jwt.substringBefore('.') in Problems.scrub("refresh failed for $jwt"))
    }

    @Test fun hidesShowsAndEmails() {
        assertEquals("Couldn't load [web address]", Problems.scrub("Couldn't load https://feeds.example.com/my-show/rss?u=12"))
        assertEquals("Couldn't play [web address]", Problems.scrub("Couldn't play http://cdn.example.net/ep.mp3"))
        assertEquals("Signed in as [email]", Problems.scrub("Signed in as someone@example.org"))
    }

    @Test fun keepsErrorCodesAndWhereItHappened() {
        assertEquals("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED", Problems.scrub("ERROR_CODE_IO_NETWORK_CONNECTION_FAILED"))
        assertEquals("  at Downloads.download(Downloads.kt:176)", Problems.scrub("  at Downloads.download(Downloads.kt:176)"))
    }
}
