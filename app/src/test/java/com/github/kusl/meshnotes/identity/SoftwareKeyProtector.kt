package com.github.kusl.meshnotes.identity

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A software stand-in for the Android Keystore, which Robolectric and the JVM don't have. */
class SoftwareKeyProtector(private val key: ByteArray = ByteArray(32) { it.toByte() }) : KeyProtector {
    override fun wrap(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) }
        return byteArrayOf(12) + iv + cipher.doFinal(plain)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray = try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            .apply { init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, wrapped.copyOfRange(1, 13))) }
        cipher.doFinal(wrapped.copyOfRange(13, wrapped.size))
    } catch (e: Exception) {
        throw KeyProtectionException("Can't unwrap", e)
    }
}
