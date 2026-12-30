package com.thelightphone.sdk.car

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LightCarAppServicePolicyTest {
    @Test
    fun `only the Light Car uid without shared packages is authorized`() {
        assertTrue(
            isAuthorizedLightCarHost(
                callingUid = 123,
                hostUid = 123,
                packagesForUid = arrayOf(LightCarProtocol.HOST_PACKAGE_NAME),
            ),
        )
        assertFalse(
            isAuthorizedLightCarHost(
                callingUid = 456,
                hostUid = 123,
                packagesForUid = arrayOf(LightCarProtocol.HOST_PACKAGE_NAME),
            ),
        )
        assertFalse(
            isAuthorizedLightCarHost(
                callingUid = 123,
                hostUid = 123,
                packagesForUid = arrayOf(LightCarProtocol.HOST_PACKAGE_NAME, "com.example.other"),
            ),
        )
        assertFalse(isAuthorizedLightCarHost(123, null, null))
    }

    @Test
    fun `extended map viewport reaches new handlers and falls back for older handlers`() {
        val full = mutableListOf<Float>()
        val handler = object : LightCarAppHandler {
            override fun state() = LightCarAppState()
            override fun onCommand(command: String, itemIndex: Int) = Unit
            override fun onMapViewport(
                left: Float,
                top: Float,
                right: Float,
                bottom: Float,
                mapLeft: Float,
                mapTop: Float,
                mapRight: Float,
                mapBottom: Float,
            ) {
                full += listOf(left, top, right, bottom, mapLeft, mapTop, mapRight, mapBottom)
            }
        }

        dispatchMapViewport(handler, 0.1f, 0.2f, 0.9f, 0.8f, 0.15f, 0.25f, 0.85f, 0.75f)
        assertEquals(listOf(0.1f, 0.2f, 0.9f, 0.8f, 0.15f, 0.25f, 0.85f, 0.75f), full)

        val legacy = mutableListOf<Float>()
        val legacyHandler = object : LightCarAppHandler {
            override fun state() = LightCarAppState()
            override fun onCommand(command: String, itemIndex: Int) = Unit
            override fun onMapViewport(left: Float, top: Float, right: Float, bottom: Float) {
                legacy += listOf(left, top, right, bottom)
            }
        }
        dispatchMapViewport(legacyHandler, 0.1f, 0.2f, 0.9f, 0.8f, 0.15f, 0.25f, 0.85f, 0.75f)
        assertEquals(listOf(0.1f, 0.2f, 0.9f, 0.8f), legacy)
    }
}
