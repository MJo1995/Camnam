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
    fun constantTimeEqualsMatchesExactStringsOnly() {
        assertTrue(hasher.constantTimeEquals("987654", "987654"))
        assertFalse(hasher.constantTimeEquals("987654", "987655"))
        assertFalse(hasher.constantTimeEquals("987654", "98765"))
    }
}
