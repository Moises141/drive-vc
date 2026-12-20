package com.example.drive_vc

import com.example.drive_vc.model.AliasGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class
AliasGeneratorTest {

    @Test
    fun testGenerateAliasFormat() {
        val alias = AliasGenerator.generateAlias()
        assertNotNull(alias)
        val parts = alias.split(" ")
        assertEquals(3, parts.size)

        val number = parts[2].toIntOrNull()
        assertNotNull(number)
        assertTrue(number!! in 10..99)
    }

    @Test
    fun testGenerateAliasDeterministicWithSeed() {
        val seed = 12345L
        val alias1 = AliasGenerator.generateAlias(seed)
        val alias2 = AliasGenerator.generateAlias(seed)
        assertEquals(alias1, alias2)
    }
}
