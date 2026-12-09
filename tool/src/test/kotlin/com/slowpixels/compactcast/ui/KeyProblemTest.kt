package com.slowpixels.compactcast.ui

import com.slowpixels.compactcast.S
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class KeyProblemTest {
    @Test fun emptyOrShort() {
        assertEquals(S.light_key_empty, keyProblem("gemini", ""))
        assertEquals(S.light_key_empty, keyProblem("groq", "  abc  "))
    }
    @Test fun otherServicesKey() {
        assertEquals(S.light_key_is_groq, keyProblem("gemini", "gsk_madeupmadeupmadeup"))
        assertEquals(S.light_key_is_gemini, keyProblem("groq", "AQ.madeupmadeupmadeup"))
        assertEquals(S.light_key_is_gemini, keyProblem("groq", "AIzamadeupmadeupmadeup"))
    }
    @Test fun mayBeRight() {
        assertNull(keyProblem("gemini", "AQ.madeupmadeupmadeup"))
        assertNull(keyProblem("groq", "gsk_madeupmadeupmadeup"))
    }
}
