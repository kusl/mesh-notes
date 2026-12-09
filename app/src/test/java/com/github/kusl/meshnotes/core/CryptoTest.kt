package com.github.kusl.meshnotes.core

import java.security.SecureRandom
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CryptoTest {

    @Test
    fun `Ed25519 matches the RFC 8032 test vectors`() {
        assertEquals("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a", Fixtures.alice.publicKey.hex)
        assertEquals(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e065224901555fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            Hex.encode(Fixtures.alice.sign(ByteArray(0))),
        )
        assertEquals("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c", Fixtures.bob.publicKey.hex)
        val sig = Hex.decode(
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
        )
        assertArrayEquals(sig, Fixtures.bob.sign(byteArrayOf(0x72)))
        assertTrue(Ed25519Verifier.verify(Fixtures.bob.publicKey.bytes(), byteArrayOf(0x72), sig))
        assertFalse(Ed25519Verifier.verify(Fixtures.bob.publicKey.bytes(), byteArrayOf(0x73), sig))
        assertFalse(Ed25519Verifier.verify(Fixtures.alice.publicKey.bytes(), byteArrayOf(0x72), sig))
        assertFalse(Ed25519Verifier.verify(ByteArray(5), byteArrayOf(0x72), sig))
    }

    @Test
    fun `new identities are distinct and sign verifiably`() {
        val a = Ed25519Identity.generate()
        val b = Ed25519Identity.generate()
        assertNotEquals(a.publicKey, b.publicKey)
        val message = "hello".encodeToByteArray()
        assertTrue(Ed25519Verifier.verify(a.publicKey.bytes(), message, a.sign(message)))
        assertFalse(Ed25519Verifier.verify(b.publicKey.bytes(), message, a.sign(message)))
        assertEquals(a.publicKey, Ed25519Identity.fromSeed(a.exportSeed()).publicKey)
    }

    @Test
    fun `a password backup restores the same identity`() {
        val password = "correct horse battery".toCharArray()
        val text = KeyBackup.export(Fixtures.alice, password, iterations = 10_000, random = SecureRandom())
        assertTrue(text.startsWith(KeyBackup.PREFIX))
        assertFalse(text.contains(Hex.encode(Fixtures.aliceSeed)))
        val restored = KeyBackup.import("  \n$text\n", password)
        assertEquals(Fixtures.alice.publicKey, restored.publicKey)
        assertArrayEquals(Fixtures.aliceSeed, restored.exportSeed())
        // Two exports of the same key differ (fresh salt and IV).
        assertNotEquals(text, KeyBackup.export(Fixtures.alice, password, iterations = 10_000))
    }

    @Test
    fun `wrong passwords and damaged backups are explained`() {
        val text = KeyBackup.export(Fixtures.bob, "a long password".toCharArray(), iterations = 10_000)
        expect("Wrong password") { KeyBackup.import(text, "another password".toCharArray()) }
        expect("isn't a Mesh Notes key backup") { KeyBackup.import("hello", "whatever1".toCharArray()) }
        expect("damaged") { KeyBackup.import(KeyBackup.PREFIX + "AAAA", "whatever1".toCharArray()) }
        val flipped = text.toCharArray().also { val k = text.length - 10; it[k] = if (it[k] == 'A') 'B' else 'A' }.concatToString()
        expect("") { KeyBackup.import(flipped, "a long password".toCharArray()) }
        try {
            KeyBackup.export(Fixtures.bob, "short".toCharArray(), iterations = 10_000)
            fail()
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun expect(fragment: String, block: () -> Unit) {
        try {
            block()
            fail("Expected a KeyBackupException mentioning \"$fragment\"")
        } catch (e: KeyBackupException) {
            assertTrue(e.message, e.message!!.contains(fragment))
        }
    }
}
