package com.github.kusl.meshnotes.identity

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Wraps the Ed25519 seed at rest. The app uses [AndroidKeystoreKeyProtector]; JVM and
 * Robolectric tests swap in a software one, because Robolectric has no Android Keystore.
 */
interface KeyProtector {
    fun wrap(plain: ByteArray): ByteArray
    fun unwrap(wrapped: ByteArray): ByteArray
}

class KeyProtectionException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * AES-256-GCM with a non-exportable key in the Android Keystore. Wrapped form:
 * `[iv length][iv][ciphertext and tag]`.
 *
 * Unwrapping never creates a key: if the Keystore key is gone (a restore onto another phone,
 * or a wiped Keystore), it fails loudly instead of silently starting a new identity.
 */
class AndroidKeystoreKeyProtector(private val alias: String = ALIAS) : KeyProtector {

    override fun wrap(plain: ByteArray): ByteArray = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, existingKey() ?: createKey())
        val iv = cipher.iv
        val sealed = cipher.doFinal(plain)
        byteArrayOf(iv.size.toByte()) + iv + sealed
    } catch (e: GeneralSecurityException) {
        throw KeyProtectionException("The Android Keystore refused to protect the identity key", e)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        val key = try {
            existingKey()
        } catch (e: GeneralSecurityException) {
            throw KeyProtectionException("The Android Keystore can't be read", e)
        } ?: throw KeyProtectionException("The Keystore key that protects the identity is missing")
        val ivSize = wrapped.firstOrNull()?.toInt() ?: throw KeyProtectionException("The stored identity is empty")
        if (ivSize !in 12..16 || wrapped.size < 1 + ivSize + 16) throw KeyProtectionException("The stored identity is damaged")
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped.copyOfRange(1, 1 + ivSize)))
            cipher.doFinal(wrapped.copyOfRange(1 + ivSize, wrapped.size))
        } catch (e: GeneralSecurityException) {
            throw KeyProtectionException("The stored identity can't be unwrapped", e)
        }
    }

    private fun existingKey(): SecretKey? {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        return store.getKey(alias, null) as? SecretKey
    }

    private fun createKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val ALIAS = "meshnotes-identity-wrap"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
