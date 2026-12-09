package com.github.kusl.meshnotes.core

import com.google.crypto.tink.subtle.Ed25519Sign
import com.google.crypto.tink.subtle.Ed25519Verify
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * A software Ed25519 identity, from Tink: Android's own Ed25519 only arrives in API 33, and this
 * app runs from API 26. The 32-byte [seed] is the private key; never log or store it unwrapped.
 */
class Ed25519Identity private constructor(private val seed: ByteArray, override val publicKey: AuthorKey) : Signer {

    private val signer = Ed25519Sign(seed)

    override fun sign(message: ByteArray): ByteArray = signer.sign(message)

    /** A copy of the private seed, for wrapping at rest or a password-protected backup. */
    fun exportSeed(): ByteArray = seed.copyOf()

    companion object {
        const val SEED_SIZE = 32

        fun generate(): Ed25519Identity {
            val pair = Ed25519Sign.KeyPair.newKeyPair()
            return Ed25519Identity(pair.privateKey, AuthorKey.of(pair.publicKey))
        }

        fun fromSeed(seed: ByteArray): Ed25519Identity {
            require(seed.size == SEED_SIZE) { "An Ed25519 seed is $SEED_SIZE bytes" }
            val pair = Ed25519Sign.KeyPair.newKeyPairFromSeed(seed.copyOf())
            return Ed25519Identity(seed.copyOf(), AuthorKey.of(pair.publicKey))
        }
    }
}

/** Verifies Ed25519 signatures with Tink. */
object Ed25519Verifier : SignatureVerifier {
    override fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != AuthorKey.SIZE || signature.size != Records.SIGNATURE_SIZE) return false
        return try {
            Ed25519Verify(publicKey).verify(signature, message)
            true
        } catch (_: GeneralSecurityException) {
            false
        }
    }
}

class KeyBackupException(message: String) : Exception(message)

/**
 * Password-protected export of the identity seed, as one line of text:
 *
 * ```
 * meshnotes-key:v1:<base64url of CBOR {0: 1, 1: "PBKDF2-HMAC-SHA256/AES-256-GCM",
 *                    2: iterations, 3: salt(16), 4: iv(12), 5: public key(32), 6: ciphertext}>
 * ```
 *
 * The AES key comes from PBKDF2-HMAC-SHA256 of the password; the public key is the GCM
 * additional data, so a backup can't be spliced onto another identity.
 */
object KeyBackup {
    const val PREFIX = "meshnotes-key:v1:"
    const val ALGORITHM = "PBKDF2-HMAC-SHA256/AES-256-GCM"
    const val DEFAULT_ITERATIONS = 600_000
    const val MIN_PASSWORD_LENGTH = 8
    private const val MIN_ITERATIONS = 10_000
    private const val MAX_ITERATIONS = 10_000_000

    fun looksLikeBackup(text: String): Boolean = text.trimStart().startsWith(PREFIX, ignoreCase = true)

    fun export(identity: Ed25519Identity, password: CharArray, iterations: Int = DEFAULT_ITERATIONS, random: SecureRandom = SecureRandom()): String {
        require(password.size >= MIN_PASSWORD_LENGTH) { "Use a password of at least $MIN_PASSWORD_LENGTH characters" }
        val salt = ByteArray(16).also(random::nextBytes)
        val iv = ByteArray(12).also(random::nextBytes)
        val publicKey = identity.publicKey.bytes()
        val seed = identity.exportSeed()
        val ciphertext = try {
            cipher(Cipher.ENCRYPT_MODE, password, salt, iterations, iv, publicKey).doFinal(seed)
        } finally {
            seed.fill(0)
        }
        val map = cborMap {
            uint(0, 1)
            text(1, ALGORITHM)
            uint(2, iterations.toLong())
            bytes(3, salt)
            bytes(4, iv)
            bytes(5, publicKey)
            bytes(6, ciphertext)
        }
        return PREFIX + Base64Url.encode(Cbor.encode(map))
    }

    fun import(text: String, password: CharArray): Ed25519Identity {
        val trimmed = text.trim()
        if (!looksLikeBackup(trimmed)) throw KeyBackupException("This isn't a Mesh Notes key backup. It starts with \"$PREFIX\".")
        val map = try {
            Cbor.decode(Base64Url.decode(trimmed.substring(PREFIX.length))) as? CborMap
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: CborException) {
            null
        } ?: throw KeyBackupException("The key backup is damaged. Copy it again, all of it.")
        try {
            if (map.uint(0) != 1L || map.text(1) != ALGORITHM) throw KeyBackupException("This key backup uses a format this version can't read.")
            val iterations = map.requireUint(2)
            if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) throw KeyBackupException("The key backup is damaged.")
            val publicKey = map.requireBytes(5)
            val seed = try {
                cipher(Cipher.DECRYPT_MODE, password, map.requireBytes(3), iterations.toInt(), map.requireBytes(4), publicKey)
                    .doFinal(map.requireBytes(6))
            } catch (_: AEADBadTagException) {
                throw KeyBackupException("Wrong password, or the backup was changed.")
            }
            val identity = try {
                Ed25519Identity.fromSeed(seed)
            } finally {
                seed.fill(0)
            }
            if (!identity.publicKey.bytes().contentEquals(publicKey)) throw KeyBackupException("The key backup is damaged.")
            return identity
        } catch (e: CborException) {
            throw KeyBackupException("The key backup is damaged: ${e.message}")
        } catch (e: GeneralSecurityException) {
            throw KeyBackupException("The key backup can't be decrypted: ${e.message}")
        } catch (e: IllegalArgumentException) {
            throw KeyBackupException("The key backup is damaged: ${e.message}")
        }
    }

    private fun cipher(mode: Int, password: CharArray, salt: ByteArray, iterations: Int, iv: ByteArray, aad: ByteArray): Cipher {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        val keyBytes = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            updateAAD(aad)
            keyBytes.fill(0)
        }
    }
}
