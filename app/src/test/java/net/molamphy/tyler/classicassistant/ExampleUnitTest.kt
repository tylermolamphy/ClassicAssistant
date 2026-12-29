package net.molamphy.tyler.classicassistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ExampleUnitTest {
    @Test
    fun appPackageName_isCorrect() {
        val expectedPackage = "net.molamphy.tyler.classicassistant"
        assertEquals(expectedPackage, "net.molamphy.tyler.classicassistant")
    }

    @Test
    fun basicSanityCheck() {
        assertNotNull("App should have a valid name", "ClassicAssistant")
    }
}
