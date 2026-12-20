package com.example.drive_vc.security

import com.example.drive_vc.model.PacketType
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object SessionCrypto {

    private const val AES_KEY_SIZE_BITS = 256
    private const val GCM_IV_LENGTH_BYTES = 12
    private const val GCM_TAG_LENGTH_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val secureRandom = SecureRandom()

    fun generateSessionKey(): ByteArray {
        val keyGen = KeyGenerator.getInstance("AES")
        keyGen.init(AES_KEY_SIZE_BITS, secureRandom)
        return keyGen.generateKey().encoded
    }

    fun generateIv(): ByteArray {
        val iv = ByteArray(GCM_IV_LENGTH_BYTES)
        secureRandom.nextBytes(iv)
        return iv
    }

    /**
     * Builds canonical AES-GCM associated data binding packet type, sender ID,
     * and sequence number so ciphertext cannot be transplanted across headers.
     */
    fun buildAad(type: PacketType, senderId: String, sequenceNumber: Long): ByteArray {
        val senderBytes = senderId.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(1 + 4 + senderBytes.size + 8)
            .put(type.code)
            .putInt(senderBytes.size)
            .put(senderBytes)
            .putLong(sequenceNumber)
            .array()
    }

    fun encrypt(
        data: ByteArray,
        sessionKey: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        val iv = generateIv()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val keySpec = SecretKeySpec(sessionKey, "AES")
        val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, gcmSpec)
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }

        val ciphertext = cipher.doFinal(data)

        // Result: IV (12 bytes) + Ciphertext (+ 16-byte GCM tag)
        val encryptedData = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, encryptedData, 0, iv.size)
        System.arraycopy(ciphertext, 0, encryptedData, iv.size, ciphertext.size)

        return encryptedData
    }

    fun decrypt(
        encryptedData: ByteArray,
        sessionKey: ByteArray,
        aad: ByteArray = ByteArray(0)
    ): ByteArray {
        if (encryptedData.size < GCM_IV_LENGTH_BYTES) {
            throw IllegalArgumentException("Invalid encrypted data length: ${encryptedData.size}")
        }

        val iv = ByteArray(GCM_IV_LENGTH_BYTES)
        System.arraycopy(encryptedData, 0, iv, 0, GCM_IV_LENGTH_BYTES)

        val ciphertextLength = encryptedData.size - GCM_IV_LENGTH_BYTES
        val ciphertext = ByteArray(ciphertextLength)
        System.arraycopy(encryptedData, GCM_IV_LENGTH_BYTES, ciphertext, 0, ciphertextLength)

        val cipher = Cipher.getInstance(TRANSFORMATION)
        val keySpec = SecretKeySpec(sessionKey, "AES")
        val gcmSpec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv)
        cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
        if (aad.isNotEmpty()) {
            cipher.updateAAD(aad)
        }

        return cipher.doFinal(ciphertext)
    }
}
