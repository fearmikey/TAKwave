// SPDX-License-Identifier: GPL-3.0-or-later
package com.fearmikey.takwave.core.settings

/**
 * What an operator typed into a whole-number settings field. A value is stored only when the
 * whole text is valid, never a valid prefix of what is still being typed ("9" on the way to
 * "99"), so an invalid entry leaves the stored setting as it was.
 */
object IntField {
    /** The outcome of checking a field's text. */
    sealed interface Check {
        data class Valid(val value: Int) : Check
        data class Invalid(val reason: String) : Check
    }

    /** Checks [text] against [range], then against [reject] (a reason when an in-range value is still not allowed). */
    fun check(text: String, range: IntRange, reject: (Int) -> String? = { null }): Check {
        val value = text.toIntOrNull()
        if (value == null || value !in range) return Check.Invalid("Enter ${range.first} to ${range.last}")
        return reject(value)?.let { Check.Invalid(it) } ?: Check.Valid(value)
    }

    /** Most digits the field accepts: enough for the largest value in [range], one more so too-large entries show an error. */
    fun maxDigits(range: IntRange): Int = range.last.toString().length + 1

    /** Keeps only digits, up to [maxDigits]. */
    fun filter(input: String, range: IntRange): String = input.filter { it in '0'..'9' }.take(maxDigits(range))
}

/** Keeping a settings text field in step with the stored value. */
object FieldSync {
    /**
     * What a field shows after the stored value changed to [stored] (for example a team profile was
     * loaded): the stored value, unless the operator is editing the field ([focused]), whose text wins.
     */
    fun shown(current: String, stored: String, focused: Boolean): String = if (focused) current else stored
}
