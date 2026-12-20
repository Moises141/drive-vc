package com.example.drive_vc.security

import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Ephemeral ECDH (secp256r1 / P-256) key agreement and HKDF-SHA256 derivation.
 * Uses only standard JCA primitives supported on Android minSdk 24+ and JVM.
 */
object KeyExchange {

    private const val EC_CURVE = "secp256r1"
    private const val HMAC_ALG = "HmacSHA256"
    private const val HASH_LEN = 32

    private val INFO_WRAP_KEY = "drive_vc:v2:key_wrap".toByteArray(Charsets.UTF_8)
    private val INFO_AUTH_MAC = "drive_vc:v2:auth_mac".toByteArray(Charsets.UTF_8)
    private val LABEL_CLIENT_PROOF = "client".toByteArray(Charsets.UTF_8)
    private val LABEL_HOST_PROOF = "host".toByteArray(Charsets.UTF_8)

    data class DerivedHandshakeKeys(
        val wrapKey: ByteArray,
        val authMacKey: ByteArray
    )

    fun generateKeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec(EC_CURVE))
        return generator.generateKeyPair()
    }

    fun encodePublicKey(publicKey: PublicKey): ByteArray = publicKey.encoded

    fun decodePublicKey(encoded: ByteArray): PublicKey {
        val spec = X509EncodedKeySpec(encoded)
        return KeyFactory.getInstance("EC").generatePublic(spec)
    }

    fun computeSharedSecret(keyPair: KeyPair, peerPublicKey: PublicKey): ByteArray {
        val agreement = KeyAgreement.getInstance("ECDH")
        agreement.init(keyPair.private)
        agreement.doPhase(peerPublicKey, true)
        return agreement.generateSecret()
    }

    fun deriveHandshakeKeys(
        sharedSecret: ByteArray,
        transcript: ByteArray
    ): DerivedHandshakeKeys {
        val salt = MessageDigest.getInstance("SHA-256").digest(transcript)
        val prk = hkdfExtract(salt, sharedSecret)
        return DerivedHandshakeKeys(
            wrapKey = hkdfExpand(prk, INFO_WRAP_KEY, HASH_LEN),
            authMacKey = hkdfExpand(prk, INFO_AUTH_MAC, HASH_LEN)
        )
    }

    fun buildTranscript(
        hostPubKey: ByteArray,
        clientPubKey: ByteArray,
        salt: ByteArray = ByteArray(0),
        challenge: ByteArray = ByteArray(0)
    ): ByteArray {
        val total = 16 + hostPubKey.size + clientPubKey.size + salt.size + challenge.size
        val buf = ByteBuffer.allocate(total)
        buf.putInt(hostPubKey.size).put(hostPubKey)
        buf.putInt(clientPubKey.size).put(clientPubKey)
        buf.putInt(salt.size).put(salt)
        buf.putInt(challenge.size).put(challenge)
        return buf.array()
    }

    fun computeClientProof(
        authMacKey: ByteArray,
        pinKey: ByteArray,
        challenge: ByteArray
    ): ByteArray = computeProof(authMacKey, LABEL_CLIENT_PROOF, pinKey, challenge)

    fun computeHostProof(
        authMacKey: ByteArray,
        pinKey: ByteArray,
        challenge: ByteArray
    ): ByteArray = computeProof(authMacKey, LABEL_HOST_PROOF, pinKey, challenge)

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    private fun computeProof(
        authMacKey: ByteArray,
        label: ByteArray,
        pinKey: ByteArray,
        challenge: ByteArray
    ): ByteArray {
        val mac = Mac.getInstance(HMAC_ALG)
        mac.init(SecretKeySpec(authMacKey, HMAC_ALG))
        mac.update(label)
        mac.update(pinKey)
        return mac.doFinal(challenge)
    }

    private fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance(HMAC_ALG)
        mac.init(SecretKeySpec(salt, HMAC_ALG))
        return mac.doFinal(ikm)
    }

    private fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..(255 * HASH_LEN)) { "Invalid HKDF output length: $length" }
        val result = ByteArray(length)
        var t = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val mac = Mac.getInstance(HMAC_ALG)
            mac.init(SecretKeySpec(prk, HMAC_ALG))
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val copyLen = minOf(t.size, length - offset)
            System.arraycopy(t, 0, result, offset, copyLen)
            offset += copyLen
            counter++
        }
        return result
    }
}
