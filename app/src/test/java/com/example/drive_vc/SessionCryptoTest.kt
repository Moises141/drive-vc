package com.example.drive_vc

import com.example.drive_vc.security.SessionCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import javax.crypto.AEADBadTagException

class SessionCryptoTest {

    @Test
    fun testGenerateSessionKey() {
        val key1 = SessionCrypto.generateSessionKey()
        val key2 = SessionCrypto.generateSessionKey()

        assertEquals(32, key1.size) // 256 bits
        assertEquals(32, key2.size)
        assertFalse(key1.contentEquals(key2))
    }

    @Test
    fun testEncryptDecryptPayloadSymmetry() {
        val sessionKey = SessionCrypto.generateSessionKey()
        val originalData = "Hello Drive_VC Secure Voice Data!".toByteArray(Charsets.UTF_8)

        val encrypted = SessionCrypto.encrypt(originalData, sessionKey)
        val decrypted = SessionCrypto.decrypt(encrypted, sessionKey)

        assertArrayEquals(originalData, decrypted)
    }

    @Test
    fun testEncryptDecryptAudioFrameSymmetry() {
        val sessionKey = SessionCrypto.generateSessionKey()
        val audioSamples = ByteArray(640) { (it % 128).toByte() }

        val encrypted = SessionCrypto.encrypt(audioSamples, sessionKey)
        val decrypted = SessionCrypto.decrypt(encrypted, sessionKey)

        assertArrayEquals(audioSamples, decrypted)
    }

    @Test(expected = AEADBadTagException::class)
    fun testDecryptWithWrongKeyThrowsException() {
        val key1 = SessionCrypto.generateSessionKey()
        val key2 = SessionCrypto.generateSessionKey()
        val data = "Sensitive Audio Packet".toByteArray(Charsets.UTF_8)

        val encrypted = SessionCrypto.encrypt(data, key1)
        SessionCrypto.decrypt(encrypted, key2) // Should throw
    }
}
