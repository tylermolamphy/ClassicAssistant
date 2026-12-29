package net.molamphy.tyler.classicassistant

import net.molamphy.tyler.classicassistant.validation.InputValidation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class InputValidationTest {

    @Test
    fun `sanitizeTitle trims the ends only`() {
        assertEquals("Team Meeting", InputValidation.sanitizeTitle("Team Meeting"))
        assertEquals("Team   Meeting", InputValidation.sanitizeTitle(" \t Team   Meeting\n"))
        assertEquals("🎉 Party", InputValidation.sanitizeTitle(" 🎉 Party "))
    }

    @Test
    fun `sanitizeTitle returns null for blank text`() {
        for (blank in listOf("", "   ", "\t\t", " \t\n ")) assertNull(InputValidation.sanitizeTitle(blank))
    }

    @Test
    fun `truncate only touches text over the limit`() {
        assertEquals("abcde", InputValidation.truncate("abcde", 5))
        assertEquals("abcd…", InputValidation.truncate("abcdef", 5))
    }

    @Test
    fun `truncate does not split an emoji`() {
        assertEquals("abc…", InputValidation.truncate("abc🎉def", 5))
    }
}
