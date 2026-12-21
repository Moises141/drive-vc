package com.example.drive_vc

import com.example.drive_vc.security.PinAuth
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PinAuthTest {

    @Before
    fun setUp() {
        PinAuth.resetRateLimiter()
    }

    @Test
    fun testKeyDerivationAndHmacVerification() {
        val pin = "1234"
        val salt = PinAuth.generateSalt()
        val challenge = PinAuth.generateChallenge()

        val derivedKey = PinAuth.deriveKey(pin, salt)
        val hmac = PinAuth.computeHmac(derivedKey, challenge)

        assertTrue(PinAuth.verifyHmac(derivedKey, challenge, hmac))

        // Wrong key or wrong challenge should fail
        val wrongKey = PinAuth.deriveKey("9999", salt)
        assertFalse(PinAuth.verifyHmac(wrongKey, challenge, hmac))
    }

    @Test
    fun testSuccessfulAuthentication() {
        val clientId = "client-001"
        val pin = "5678"
        val salt = PinAuth.generateSalt()
        val challenge = PinAuth.generateChallenge()

        val derivedKey = PinAuth.deriveKey(pin, salt)
        val hmac = PinAuth.computeHmac(derivedKey, challenge)

        val result = PinAuth.authenticate(
            clientId = clientId,
            pin = pin,
            salt = salt,
            challenge = challenge,
            clientHmac = hmac
        )

        assertTrue(result is PinAuth.AuthResult.Success)
        assertFalse(PinAuth.isBlocked(clientId))
    }

    @Test
    fun testFailedAuthenticationAndRateLimiting() {
        val clientId = "client-002"
        val correctPin = "1234"
        val wrongPin = "0000"
        val salt = PinAuth.generateSalt()
        val challenge = PinAuth.generateChallenge()

        val wrongKey = PinAuth.deriveKey(wrongPin, salt)
        val wrongHmac = PinAuth.computeHmac(wrongKey, challenge)

        var timeMs = 1000L

        // Attempt 1: Fail
        var result = PinAuth.authenticate(clientId, correctPin, salt, challenge, wrongHmac, timeMs)
        assertTrue(result is PinAuth.AuthResult.Failed)
        assertEquals(2, (result as PinAuth.AuthResult.Failed).attemptsLeft)
        assertFalse(PinAuth.isBlocked(clientId, timeMs))

        // Attempt 2: Fail
        result = PinAuth.authenticate(clientId, correctPin, salt, challenge, wrongHmac, timeMs)
        assertTrue(result is PinAuth.AuthResult.Failed)
        assertEquals(1, (result as PinAuth.AuthResult.Failed).attemptsLeft)
        assertFalse(PinAuth.isBlocked(clientId, timeMs))

        // Attempt 3: Fail -> triggers 5 minute block
        result = PinAuth.authenticate(clientId, correctPin, salt, challenge, wrongHmac, timeMs)
        assertTrue(result is PinAuth.AuthResult.Blocked)
        assertTrue(PinAuth.isBlocked(clientId, timeMs))
        assertEquals(PinAuth.BLOCK_DURATION_MS, PinAuth.getRemainingBlockTimeMs(clientId, timeMs))

        // Subsequent attempt while blocked should return Blocked immediately
        result = PinAuth.authenticate(clientId, correctPin, salt, challenge, wrongHmac, timeMs)
        assertTrue(result is PinAuth.AuthResult.Blocked)

        // Fast forward 5 minutes + 1 ms -> Block expired
        val timeAfterBlock = timeMs + PinAuth.BLOCK_DURATION_MS + 1L
        assertFalse(PinAuth.isBlocked(clientId, timeAfterBlock))

        // Now correct auth should succeed
        val correctKey = PinAuth.deriveKey(correctPin, salt)
        val correctHmac = PinAuth.computeHmac(correctKey, challenge)
        result = PinAuth.authenticate(clientId, correctPin, salt, challenge, correctHmac, timeAfterBlock)
        assertTrue(result is PinAuth.AuthResult.Success)
    }

    @Test
    fun testRecordFailureResetsAfterBlockExpiryAndDoesNotExtendActiveBlock() {
        val clientId = "client-expiry"
        val start = 10_000L

        assertFalse(PinAuth.recordFailure(clientId, start))
        assertFalse(PinAuth.recordFailure(clientId, start))
        assertTrue(PinAuth.recordFailure(clientId, start))

        val initialRemaining = PinAuth.getRemainingBlockTimeMs(clientId, start)
        assertEquals(PinAuth.BLOCK_DURATION_MS, initialRemaining)

        // Failure while already blocked should not extend the block deadline
        val laterWhileBlocked = start + 60_000L
        assertTrue(PinAuth.recordFailure(clientId, laterWhileBlocked))
        assertEquals(
            PinAuth.BLOCK_DURATION_MS - 60_000L,
            PinAuth.getRemainingBlockTimeMs(clientId, laterWhileBlocked)
        )

        // Failure after block expires should reset count instead of immediately re-blocking
        val afterExpiry = start + PinAuth.BLOCK_DURATION_MS + 1L
        assertFalse(PinAuth.recordFailure(clientId, afterExpiry))
        assertFalse(PinAuth.isBlocked(clientId, afterExpiry))
    }

    @Test
    fun testConcurrentRateLimitingIsThreadSafe() {
        val clientId = "client-concurrent"
        val now = 5_000L
        val threadCount = 8
        val failuresPerThread = 50
        val latch = java.util.concurrent.CountDownLatch(1)
        val executor = java.util.concurrent.Executors.newFixedThreadPool(threadCount)
        try {
            val futures = (0 until threadCount).map {
                executor.submit {
                    latch.await()
                    repeat(failuresPerThread) {
                        PinAuth.recordFailure(clientId, now)
                        PinAuth.isBlocked(clientId, now)
                        PinAuth.getRemainingBlockTimeMs(clientId, now)
                    }
                }
            }
            latch.countDown()
            futures.forEach { it.get() }
        } finally {
            executor.shutdownNow()
        }

        assertTrue(PinAuth.isBlocked(clientId, now))
        assertEquals(PinAuth.BLOCK_DURATION_MS, PinAuth.getRemainingBlockTimeMs(clientId, now))
    }
}
