package com.jarvis.assistant.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

interface VaultCipher {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray): ByteArray
}

class AndroidKeystoreAesGcmCipher(
    private val keyAlias: String = DEFAULT_ALIAS
) : VaultCipher {

    override fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plaintext)
        // Layout: [1 byte ivLen][iv][ciphertext+tag]
        return ByteArray(1 + iv.size + encrypted.size).apply {
            this[0] = iv.size.toByte()
            System.arraycopy(iv, 0, this, 1, iv.size)
            System.arraycopy(encrypted, 0, this, 1 + iv.size, encrypted.size)
        }
    }

    override fun decrypt(ciphertext: ByteArray): ByteArray {
        require(ciphertext.size > 2) { "Encrypted payload is corrupted." }
        val ivLen = ciphertext[0].toInt() and 0xFF
        require(ivLen in 12..16 && ciphertext.size > 1 + ivLen) { "Invalid GCM IV length." }
        val iv = ciphertext.copyOfRange(1, 1 + ivLen)
        val payload = ciphertext.copyOfRange(1 + ivLen, ciphertext.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(payload)
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val DEFAULT_ALIAS = "jarvis_api_vault_aes256_v1"
        private const val GCM_TAG_BITS = 128
    }
}

/**
 * Encrypts and stores API keys at rest on the device using Android Keystore AES-256-GCM.
 * Raw API keys never appear in plain-text preference files, logs, or provider metadata.
 */
class EncryptedKeyVault(
    private val vaultFile: File,
    private val cipher: VaultCipher = AndroidKeystoreAesGcmCipher()
) {
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }
    private var cache: MutableMap<String, String>? = null

    constructor(context: Context) : this(
        vaultFile = File(File(context.applicationContext.filesDir, "vault").apply { mkdirs() }, "api_keys.enc"),
        cipher = AndroidKeystoreAesGcmCipher()
    )

    fun putKey(keyId: String, rawKey: String) {
        val clean = rawKey.trim()
        if (clean.isEmpty()) return
        SecretRedactor.registerSecret(clean)
        synchronized(lock) {
            val map = loadLocked().toMutableMap()
            map[keyId] = clean
            persistLocked(map)
            cache = map
        }
    }

    fun getKey(keyId: String): String? {
        synchronized(lock) {
            val value = loadLocked()[keyId]
            if (!value.isNullOrBlank()) {
                SecretRedactor.registerSecret(value)
            }
            return value
        }
    }

    fun removeKey(keyId: String) {
        synchronized(lock) {
            val map = loadLocked().toMutableMap()
            val removed = map.remove(keyId)
            if (removed != null) {
                SecretRedactor.unregisterSecret(removed)
            }
            persistLocked(map)
            cache = map
        }
    }

    fun clearAll() {
        synchronized(lock) {
            cache = mutableMapOf()
            SecretRedactor.clearRegistered()
            if (vaultFile.exists()) {
                vaultFile.delete()
            }
        }
    }

    private fun loadLocked(): Map<String, String> {
        cache?.let { return it }
        if (!vaultFile.exists()) {
            return emptyMap<String, String>().also { cache = it.toMutableMap() }
        }
        val decoded = runCatching {
            val encodedText = vaultFile.readText(Charsets.UTF_8).trim()
            if (encodedText.isEmpty()) return@runCatching emptyMap<String, String>()
            val encryptedBytes = Base64.getDecoder().decode(encodedText)
            val plainJson = cipher.decrypt(encryptedBytes).toString(Charsets.UTF_8)
            json.decodeFromString<Map<String, String>>(plainJson)
        }.getOrElse { emptyMap() }

        decoded.values.forEach { SecretRedactor.registerSecret(it) }
        cache = decoded.toMutableMap()
        return decoded
    }

    private fun persistLocked(map: Map<String, String>) {
        vaultFile.parentFile?.mkdirs()
        val plainBytes = json.encodeToString(map).toByteArray(Charsets.UTF_8)
        val encrypted = cipher.encrypt(plainBytes)
        val tmpFile = File(vaultFile.parentFile, "${vaultFile.name}.tmp")
        tmpFile.writeText(Base64.getEncoder().encodeToString(encrypted), Charsets.UTF_8)
        if (!tmpFile.renameTo(vaultFile)) {
            tmpFile.copyTo(vaultFile, overwrite = true)
            tmpFile.delete()
        }
    }
}
