package com.baraabar.data.keys

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.baraabar.crypto.Aead
import com.baraabar.crypto.DeviceSigner
import com.baraabar.sync.log.LocalIdentity
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts secrets before they're stored. In the app the key lives in the
 * Android Keystore; tests use [SoftwareSecretWrapper].
 */
interface SecretWrapper {
    fun wrap(plain: ByteArray): ByteArray

    /** The plain bytes, or null if [wrapped] was altered or made with another key. */
    fun unwrap(wrapped: ByteArray): ByteArray?
}

/** AES-256-GCM with a key held in memory, for tests. Output: nonce(12) ‖ ciphertext ‖ tag. */
class SoftwareSecretWrapper(private val key: ByteArray, private val random: SecureRandom = SecureRandom()) : SecretWrapper {
    override fun wrap(plain: ByteArray): ByteArray {
        val nonce = ByteArray(Aead.NONCE_BYTES).also(random::nextBytes)
        return nonce + Aead.seal(key, nonce, plain, AAD)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray? {
        if (wrapped.size < Aead.NONCE_BYTES + Aead.TAG_BYTES) return null
        return Aead.open(key, wrapped.copyOf(Aead.NONCE_BYTES), wrapped.copyOfRange(Aead.NONCE_BYTES, wrapped.size), AAD)
    }

    private companion object {
        val AAD = "baraabar/wrapped-secret/v1".toByteArray()
    }
}

/**
 * The Android Keystore parts (design §2). Not covered by JVM tests:
 * Robolectric has no Keystore, so they're checked on a phone (manual
 * checklist, Phase 4).
 */
object AndroidKeystore {
    private const val PROVIDER = "AndroidKeyStore"
    const val DEVICE_KEY_ALIAS = "baraabar.device.v1"
    const val WRAP_KEY_ALIAS = "baraabar.secrets.v1"

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    /**
     * This phone's ECDSA P-256 device key, created on first use. The private
     * key never leaves the Keystore (hardware-backed where the phone has it).
     * Only SHA-256 signing is allowed with it.
     */
    fun deviceIdentity(): LocalIdentity {
        val signer by lazy { KeystoreSigner(loadOrCreateDeviceKey()) }
        return LocalIdentity { signer }
    }

    private fun loadOrCreateDeviceKey(): Pair<PrivateKey, ByteArray> {
        val ks = keyStore()
        if (!ks.containsAlias(DEVICE_KEY_ALIAS)) {
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply {
                initialize(
                    KeyGenParameterSpec.Builder(DEVICE_KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .build(),
                )
            }.generateKeyPair()
        }
        val entry = ks.getEntry(DEVICE_KEY_ALIAS, null) as KeyStore.PrivateKeyEntry
        return entry.privateKey to entry.certificate.publicKey.encoded
    }

    /**
     * AES-256-GCM key that wraps group secrets; the Keystore picks a fresh IV
     * for each encryption. The key is loaded on first use, off the main thread.
     */
    fun secretWrapper(): SecretWrapper = KeystoreSecretWrapper(lazy { loadOrCreateWrapKey() })

    private fun loadOrCreateWrapKey(): SecretKey {
        val ks = keyStore()
        (ks.getEntry(WRAP_KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
            init(
                KeyGenParameterSpec.Builder(WRAP_KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    }

    private class KeystoreSigner(key: Pair<PrivateKey, ByteArray>) : DeviceSigner {
        private val privateKey = key.first
        override val publicKey: ByteArray = key.second

        override fun sign(message: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
            initSign(privateKey)
            update(message)
            sign()
        }
    }

    /** Output: iv(12) ‖ ciphertext ‖ tag. */
    private class KeystoreSecretWrapper(lazyKey: Lazy<SecretKey>) : SecretWrapper {
        private val key by lazyKey

        override fun wrap(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
            return cipher.iv + cipher.doFinal(plain)
        }

        override fun unwrap(wrapped: ByteArray): ByteArray? = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped, 0, 12))
            cipher.doFinal(wrapped, 12, wrapped.size - 12)
        } catch (e: java.security.GeneralSecurityException) {
            null
        }
    }
}
