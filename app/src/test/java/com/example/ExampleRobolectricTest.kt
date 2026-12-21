package com.example

import com.example.domain.model.INTERNAL_AUTH_DOMAIN
import com.example.domain.model.isStrongEnoughPassword
import com.example.domain.model.isValidUsernameFormat
import com.example.domain.model.normalizeUsername
import com.example.domain.model.usernameToInternalAuthEmail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExampleRobolectricTest {

    @Test
    fun `username normalization and internal domain mapping works cleanly`() {
        assertEquals("carlos.lopez", normalizeUsername("  Carlos.Lopez  "))
        assertTrue(isValidUsernameFormat("carlos.lopez_1"))
        assertFalse(isValidUsernameFormat("ab"))
        assertEquals("carlos.lopez@$INTERNAL_AUTH_DOMAIN", usernameToInternalAuthEmail("Carlos.Lopez"))
    }

    @Test
    fun `password strength requires 8 chars with letters and digits`() {
        assertTrue(isStrongEnoughPassword("Matherram2026"))
        assertFalse(isStrongEnoughPassword("12345678"))
        assertFalse(isStrongEnoughPassword("abcdefgh"))
        assertFalse(isStrongEnoughPassword("Abc12"))
    }
}
