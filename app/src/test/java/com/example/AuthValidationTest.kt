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

class AuthValidationTest {

    @Test
    fun normalizeUsername_trimsLowercasesAndStripsInternalSpaces() {
        assertEquals("carlos.almacen", normalizeUsername("  Carlos.Almacen  "))
        assertEquals("juan_01", normalizeUsername("Juan _01"))
    }

    @Test
    fun isValidUsernameFormat_acceptsCorporateUsernamesAndRejectsEmailsOrShort() {
        assertTrue(isValidUsernameFormat("carlos.m"))
        assertTrue(isValidUsernameFormat("almacen-01"))
        assertTrue(isValidUsernameFormat("sup_turno2"))

        assertFalse(isValidUsernameFormat("ab"))
        assertFalse(isValidUsernameFormat("carlos@empresa.com"))
        assertFalse(isValidUsernameFormat("user!name"))
        assertFalse(isValidUsernameFormat("usuario_con_mas_de_treinta_y_dos_caracteres_123"))
    }

    @Test
    fun isStrongEnoughPassword_enforcesMinLengthLetterAndDigit() {
        assertTrue(isStrongEnoughPassword("Matherram1"))
        assertTrue(isStrongEnoughPassword("Bodega2026"))

        assertFalse(isStrongEnoughPassword("Mat1234")) // 7 chars
        assertFalse(isStrongEnoughPassword("12345678")) // no letters
        assertFalse(isStrongEnoughPassword("abcdefgh")) // no digits
    }

    @Test
    fun usernameToInternalAuthEmail_mapsToInternalStaffDomainDeterministically() {
        assertEquals(
            "maria.lopez@$INTERNAL_AUTH_DOMAIN",
            usernameToInternalAuthEmail("  Maria.Lopez "),
        )
    }
}
