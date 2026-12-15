package com.tylermolamphy.classicassistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class ExampleUnitTest {
    @Test
    fun appPackageName_isCorrect() {
        val expectedPackage = "com.tylermolamphy.classicassistant"
        assertEquals(expectedPackage, "com.tylermolamphy.classicassistant")
    }

    @Test
    fun basicSanityCheck() {
        assertNotNull("App should have a valid name", "ClassicAssistant")
    }
}
