package com.camnam.app.crypto

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PinHasherTest {

    private val hasher = PinHasher()

    @Test
    fun hashUses210kIterationsAndUnique16ByteSalt() {
        val first = hasher.hash("123456")
        val second = hasher.hash("123456")

        assertEquals(210_000, first.iterations)
        assertEquals(210_000, second.iterations)
        assertEquals(16, Base64.getDecoder().decode(first.saltBase64).size)
        assertEquals(32, Base64.getDecoder().decode(first.hashBase64).size)
        assertNotEquals("Each hash must generate a fresh random salt", first.saltBase64, second.saltBase64)
        assertNotEquals("Salted hashes must differ for identical PINs", first.hashBase64, second.hashBase64)
    }

    @Test
    fun verifyAcceptsMatchingPinAndRejectsWrongPinOrTamperedParams() {
        val hashed = hasher.hash("654321")

        assertTrue(
            hasher.verify("654321", hashed.hashBase64, hashed.saltBase64, hashed.iterations),
        )
        assertFalse(
            hasher.verify("654320", hashed.hashBase64, hashed.saltBase64, hashed.iterations),
        )
        assertFalse(
            hasher.verify("6543210", hashed.hashBase64, hashed.saltBase64, hashed.iterations),
        )
        assertFalse(
            hasher.verify("", hashed.hashBase64, hashed.saltBase64, hashed.iterations),
        )
        assertFalse(
            hasher.verify("654321", "not-valid-base64!!!", hashed.saltBase64, hashed.iterations),
        )
        assertFalse(
            hasher.verify("654321", hashed.hashBase64, hashed.saltBase64, 1_000),
        )
    }

    @Test
    fun verifyRejectsWrongSaltAndMismatchedValidIterationCount() {
        val first = hasher.hash("654321")
        val second = hasher.hash("654321")

        // Same PIN verified against another salt must fail
        assertFalse(
            hasher.verify("654321", first.hashBase64, second.saltBase64, first.iterations),
        )
        // Different iteration count >= MIN_ITERATIONS must fail
        assertFalse(
            hasher.verify("654321", first.hashBase64, first.saltBase64, PinHasher.MIN_ITERATIONS),
        )
    }

    @Test
    fun charArrayOverloadsRoundTripAndRejectWrongPin() {
        val pin = charArrayOf('4', '8', '2', '9', '1', '0')
        val hashed = hasher.hash(pin)
        assertTrue(hasher.verify(charArrayOf('4', '8', '2', '9', '1', '0'), hashed.hashBase64, hashed.saltBase64, hashed.iterations))
        assertFalse(hasher.verify(charArrayOf('4', '8', '2', '9', '1', '1'), hashed.hashBase64, hashed.saltBase64, hashed.iterations))
    }

    @Test
    fun constantTimeEqualsMatchesExactStringsOnly() {
        assertTrue(hasher.constantTimeEquals("987654", "987654"))
        assertTrue(hasher.constantTimeEquals("", ""))
        assertTrue(hasher.constantTimeEquals("أمان123", "أمان123"))
        assertFalse(hasher.constantTimeEquals("987654", "987655"))
        assertFalse(hasher.constantTimeEquals("987654", "98765"))
        assertFalse(hasher.constantTimeEquals("123456", "١٢٣٤٥٦"))
    }
}
