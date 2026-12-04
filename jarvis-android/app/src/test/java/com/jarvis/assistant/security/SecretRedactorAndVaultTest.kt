package com.jarvis.assistant.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SecretRedactorAndVaultTest {

    private class ReversibleXorCipher : VaultCipher {
        override fun encrypt(plaintext: ByteArray): ByteArray =
            plaintext.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()

        override fun decrypt(ciphertext: ByteArray): ByteArray =
            ciphertext.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
    }

    @Test
    fun redactRemovesKnownPatternsAndRegisteredKeys() {
        SecretRedactor.clearRegistered()
        SecretRedactor.registerSecret("my-custom-secret-998877")

        val raw = "Authorization: Bearer sk-proj-abcdef1234567890abcd failed; ?key=AIzaSyDummyValue1234567890; custom=my-custom-secret-998877"
        val clean = SecretRedactor.redact(raw)

        assertFalse(clean.contains("sk-proj-abcdef"))
        assertFalse(clean.contains("AIzaSyDummyValue"))
        assertFalse(clean.contains("my-custom-secret-998877"))
        assertTrue(clean.contains("[REDACTED"))
        SecretRedactor.clearRegistered()
    }

    @Test
    fun redactHandlesNullEmptyAndJsonHeadersSafely() {
        SecretRedactor.clearRegistered()
        assertEquals("", SecretRedactor.redact(null))
        assertEquals("", SecretRedactor.redact(""))
        assertEquals("Normal diagnostic line", SecretRedactor.redact("Normal diagnostic line"))

        val jsonPayload = """{"apiKey":"sk-ant-secretvalue123456","x-goog-api-key":"secret-header-token"}"""
        val scrubbed = SecretRedactor.redact(jsonPayload)
        assertFalse(scrubbed.contains("sk-ant-secretvalue123456"))
        assertFalse(scrubbed.contains("secret-header-token"))
        assertTrue(scrubbed.contains("[REDACTED"))
    }

    @Test
    fun encryptedVaultPersistsAcrossReloadWithoutPlaintextOnDisk() {
        SecretRedactor.clearRegistered()
        val dir = Files.createTempDirectory("jarvis_vault_test").toFile()
        try {
            val vaultFile = File(dir, "keys.enc")
            val cipher = ReversibleXorCipher()
            val vault1 = EncryptedKeyVault(vaultFile, cipher)

            val secret = "sk-test-vault-alpha-12345678"
            vault1.putKey("k1", secret)

            val onDisk = vaultFile.readText(Charsets.UTF_8)
            assertFalse("Raw secret must never appear on disk", onDisk.contains(secret))

            val vault2 = EncryptedKeyVault(vaultFile, cipher)
            assertEquals(secret, vault2.getKey("k1"))

            vault2.removeKey("k1")
            assertNull(vault2.getKey("k1"))
        } finally {
            SecretRedactor.clearRegistered()
            dir.deleteRecursively()
        }
    }
}
