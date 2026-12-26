package com.github.kusl.meshnotes.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {

    @Test
    fun `sound, haptics and weather are on, sharing waits for consent`() {
        val s = Settings()
        assertTrue(s.sound)
        assertTrue(s.haptics)
        assertTrue(s.weatherLookup)
        assertFalse(s.reduceMotion)
        assertFalse(s.sharingEnabled)
        assertFalse(s.sharingConsent)
        assertFalse(s.foregroundRelay)
        assertFalse(s.keyBackedUp)
        assertTrue(s.linkPreviews)
        assertTrue(s.syncPreviewImages)
        // A settings file from before link previews loads with both on.
        val old = StoreJson.decodeFromString(Settings.serializer(), """{"sound":true,"keyBackedUp":true}""")
        assertTrue(old.linkPreviews && old.syncPreviewImages)
    }

    @Test
    fun `the internet bridge stays off until it is switched on and its notice accepted`() {
        val s = Settings()
        assertFalse(s.bridgeEnabled || s.bridgeConsent || s.bridgeOn)
        assertEquals("", s.bridgeCustomUrl)
        assertFalse(Settings(bridgeEnabled = true).bridgeOn)
        assertFalse(Settings(sharingEnabled = true, sharingConsent = true, bridgeEnabled = true).bridgeOn)
        assertTrue(Settings(bridgeEnabled = true, bridgeConsent = true).bridgeOn)
        val old = StoreJson.decodeFromString(Settings.serializer(), """{"sharingEnabled":true,"sharingConsent":true,"syncPreviewImages":false}""")
        assertFalse(old.bridgeOn)
        assertFalse("bridgeOn" in StoreJson.encodeToString(Settings.serializer(), s))
    }

    @Test
    fun `old, new and odd files still load`() {
        assertEquals(Settings(), StoreJson.decodeFromString(Settings.serializer(), "{}"))
        val odd = StoreJson.decodeFromString(Settings.serializer(), """{"sound":false,"futureThing":3,"sharingEnabled":null}""")
        assertFalse(odd.sound)
        assertTrue(odd.haptics)
        val round = Settings(sharingEnabled = true, sharingConsent = true, weatherLookup = false)
        assertEquals(round, StoreJson.decodeFromString(Settings.serializer(), StoreJson.encodeToString(Settings.serializer(), round)))
    }
}
