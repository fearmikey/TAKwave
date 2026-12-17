// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class FieldInputTest {
    @Test
    fun valueInRangeIsValid() {
        assertEquals(IntField.Check.Valid(9), IntField.check("9", 0..15))
        assertEquals(IntField.Check.Valid(15), IntField.check("15", 0..15))
        assertEquals(IntField.Check.Valid(0), IntField.check("0", 0..15))
    }

    @Test
    fun outOfRangeIsInvalidNotAPrefix() {
        // The QA case: "99" for an SSID must not leave 9 behind.
        assertEquals(IntField.Check.Invalid("Enter 0 to 15"), IntField.check("99", 0..15))
        assertEquals(IntField.Check.Invalid("Enter 1 to 65535"), IntField.check("70000", 1..65535))
    }

    @Test
    fun emptyIsInvalid() {
        assertEquals(IntField.Check.Invalid("Enter 0 to 16776415"), IntField.check("", 0..16_776_415))
    }

    @Test
    fun rejectReasonWinsForInRangeValues() {
        val reject = { v: Int -> if (v == 8087) "taken" else null }
        assertEquals(IntField.Check.Invalid("taken"), IntField.check("8087", 1024..65535, reject))
        assertEquals(IntField.Check.Valid(8099), IntField.check("8099", 1024..65535, reject))
        // Out of range gives the range message, not the rejection.
        assertEquals(IntField.Check.Invalid("Enter 1024 to 65535"), IntField.check("80", 1024..65535, reject))
    }

    @Test
    fun filterKeepsRoomForOneTooMany() {
        assertEquals("70000", IntField.filter("70000", 1..65535))
        assertEquals("700001", IntField.filter("7000012", 1..65535))
        assertEquals("167764150", IntField.filter("1677641500", 0..16_776_415))
    }

    @Test
    fun filterKeepsNonDigitsSoTheyCanBeRejected() {
        // QA R14-1: stripping '.' and '-' turned "12.5" into 125 and "-30" into 30.
        assertEquals("12.5", IntField.filter("12.5", 0..65535))
        assertEquals("-30", IntField.filter("-30", 0..65535))
        assertEquals("1e2", IntField.filter("1e2", 0..65535))
        assertEquals("12", IntField.filter(" 12 ", 0..65535))
    }

    @Test
    fun nonDigitEntriesAreInvalidNotStripped() {
        val digitsOnly = IntField.Check.Invalid("Whole number, digits only")
        assertEquals(digitsOnly, IntField.check("12.5", 0..65535))
        assertEquals(digitsOnly, IntField.check("-30", 0..65535))
        assertEquals(digitsOnly, IntField.check("1e2", 0..65535))
        assertEquals(digitsOnly, IntField.check("+5", 0..15))
        assertEquals(digitsOnly, IntField.check("1a2", 0..15))
    }

    @Test
    fun hugeNumbersAreInvalidNotACrash() {
        assertEquals(IntField.Check.Invalid("Enter 0 to 16776415"), IntField.check("99999999999", 0..16_776_415))
    }

    @Test
    fun storedValueReplacesTheFieldUnlessFocused() {
        assertEquals("N1ABC", FieldSync.shown("N0CALL", "N1ABC", focused = false))
        assertEquals("N0CA", FieldSync.shown("N0CA", "N1ABC", focused = true))
    }
}
