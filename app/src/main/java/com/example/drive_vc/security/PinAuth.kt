package com.example.drive_vc.security

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object PinAuth {

    private const val DEFAULT_ITERATIONS = 10000
    private const val DEFAULT_KEY_LENGTH_BITS = 256
    const val MAX_FAILED_ATTEMPTS = 3
    const val BLOCK_DURATION_MS = 5 * 60 * 1000L // 5 minutes in milliseconds

    private val secureRandom = SecureRandom()

    // Rate limiter tracking
    private val attemptMap = ConcurrentHashMap<String, ClientAttemptInfo>()

    data class ClientAttemptInfo(
        var failedAttempts: Int = 0,
        var blockedUntilMs: Long = 0L
    )

    fun generateSalt(size: Int = 16): ByteArray {
        val salt = ByteArray(size)
        secureRandom.nextBytes(salt)
        return salt
    }

    fun generateChallenge(size: Int = 32): ByteArray {
        val challenge = ByteArray(size)
        secureRandom.nextBytes(challenge)
        return challenge
    }

    fun deriveKey(
        pin: String,
        salt: ByteArray,
        iterations: Int = DEFAULT_ITERATIONS,
        keyLengthBits: Int = DEFAULT_KEY_LENGTH_BITS
    ): ByteArray {
        val pinChars = pin.toCharArray()
        val spec = PBEKeySpec(pinChars, salt, iterations, keyLengthBits)
        return try {
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            factory.generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            pinChars.fill('\u0000')
        }
    }

    fun computeHmac(key: ByteArray, challenge: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        val secretKey = SecretKeySpec(key, "HmacSHA256")
        mac.init(secretKey)
        return mac.doFinal(challenge)
    }

    fun verifyHmac(key: ByteArray, challenge: ByteArray, expectedHmac: ByteArray): Boolean {
        val computedHmac = computeHmac(key, challenge)
        return MessageDigest.isEqual(computedHmac, expectedHmac)
    }

    // --- Rate Limiting Functions ---

    fun isBlocked(clientId: String, currentTimeMs: Long = System.currentTimeMillis()): Boolean {
        val info = attemptMap[clientId] ?: return false
        synchronized(info) {
            if (info.blockedUntilMs > currentTimeMs) {
                return true
            }
            // Block expired, clear blockedUntilMs
            if (info.blockedUntilMs != 0L) {
                info.blockedUntilMs = 0L
                info.failedAttempts = 0
            }
            return false
        }
    }

    fun getRemainingBlockTimeMs(clientId: String, currentTimeMs: Long = System.currentTimeMillis()): Long {
        val info = attemptMap[clientId] ?: return 0L
        synchronized(info) {
            val remaining = info.blockedUntilMs - currentTimeMs
            return if (remaining > 0) remaining else 0L
        }
    }

    fun recordFailure(clientId: String, currentTimeMs: Long = System.currentTimeMillis()): Boolean {
        val info = attemptMap.computeIfAbsent(clientId) { ClientAttemptInfo() }
        synchronized(info) {
            if (info.blockedUntilMs > currentTimeMs) {
                return true
            }
            if (info.blockedUntilMs != 0L) {
                info.blockedUntilMs = 0L
                info.failedAttempts = 0
            }
            info.failedAttempts++
            if (info.failedAttempts >= MAX_FAILED_ATTEMPTS) {
                info.blockedUntilMs = currentTimeMs + BLOCK_DURATION_MS
                return true // Client is now blocked
            }
            return false
        }
    }

    fun recordSuccess(clientId: String) {
        attemptMap.remove(clientId)
    }

    fun resetRateLimiter(clientId: String? = null) {
        if (clientId != null) {
            attemptMap.remove(clientId)
        } else {
            attemptMap.clear()
        }
    }

    sealed class AuthResult {
        object Success : AuthResult()
        data class Failed(val attemptsLeft: Int) : AuthResult()
        data class Blocked(val remainingMs: Long) : AuthResult()
    }

    fun authenticate(
        clientId: String,
        pin: String,
        salt: ByteArray,
        challenge: ByteArray,
        clientHmac: ByteArray,
        currentTimeMs: Long = System.currentTimeMillis()
    ): AuthResult {
        if (isBlocked(clientId, currentTimeMs)) {
            return AuthResult.Blocked(getRemainingBlockTimeMs(clientId, currentTimeMs))
        }

        val derivedKey = deriveKey(pin, salt)
        val isValid = verifyHmac(derivedKey, challenge, clientHmac)

        return if (isValid) {
            recordSuccess(clientId)
            AuthResult.Success
        } else {
            val info = attemptMap.computeIfAbsent(clientId) { ClientAttemptInfo() }
            synchronized(info) {
                if (info.blockedUntilMs > currentTimeMs) {
                    return@synchronized AuthResult.Blocked(info.blockedUntilMs - currentTimeMs)
                }
                if (info.blockedUntilMs != 0L) {
                    info.blockedUntilMs = 0L
                    info.failedAttempts = 0
                }
                info.failedAttempts++
                if (info.failedAttempts >= MAX_FAILED_ATTEMPTS) {
                    info.blockedUntilMs = currentTimeMs + BLOCK_DURATION_MS
                    AuthResult.Blocked(BLOCK_DURATION_MS)
                } else {
                    AuthResult.Failed(MAX_FAILED_ATTEMPTS - info.failedAttempts)
                }
            }
        }
    }
}
