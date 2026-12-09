package com.github.kusl.meshnotes.identity

import com.github.kusl.meshnotes.core.Ed25519Verifier
import com.github.kusl.meshnotes.core.Fixtures
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class IdentityManagerTest {
    private val dir: File = Files.createTempDirectory("identity").toFile()

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun `an identity is created once and loaded after that`() = runBlocking {
        val first = IdentityManager(dir, SoftwareKeyProtector())
        first.load()
        val key = (first.state.value as IdentityState.Ready).publicKey
        val again = IdentityManager(dir, SoftwareKeyProtector())
        again.load()
        assertEquals(key, (again.state.value as IdentityState.Ready).publicKey)
        val signer = again.require()
        val message = "hello".encodeToByteArray()
        assertTrue(Ed25519Verifier.verify(key.bytes(), message, signer.sign(message)))
        // The seed is never stored in the clear.
        val stored = File(dir, "identity.key").readBytes()
        assertFalse(stored.toList().windowed(32).any { it.toByteArray().contentEquals(signer.exportSeed()) })
    }

    @Test
    fun `an unreadable key is never silently replaced`() = runBlocking {
        IdentityManager(dir, SoftwareKeyProtector()).load()
        val other = IdentityManager(dir, SoftwareKeyProtector(ByteArray(32) { 7 }))
        other.load()
        assertTrue(other.state.value is IdentityState.Failed)
        try {
            other.require()
            fail("Signing must be refused without the key")
        } catch (_: IdentityException) {
        }
        other.startNew()
        assertTrue(other.state.value is IdentityState.Ready)
        assertTrue(dir.listFiles()!!.any { it.name.startsWith("identity.unreadable.") })
    }

    @Test
    fun `a restored backup replaces the identity`() = runBlocking {
        val manager = IdentityManager(dir, SoftwareKeyProtector())
        manager.load()
        val before = (manager.state.value as IdentityState.Ready).publicKey
        manager.replace(Fixtures.bob)
        assertNotEquals(before, Fixtures.bob.publicKey)
        assertEquals(Fixtures.bob.publicKey, manager.require().publicKey)
        val reloaded = IdentityManager(dir, SoftwareKeyProtector())
        reloaded.load()
        assertEquals(Fixtures.bob.publicKey, reloaded.require().publicKey)
    }
}
