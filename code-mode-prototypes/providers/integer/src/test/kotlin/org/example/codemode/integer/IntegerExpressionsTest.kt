package org.example.codemode.integer

import org.example.codemode.integer.IntegerExpressions.evaluate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class IntegerExpressionsTest {
    @Test
    fun `in JVM scoring needs only a formula and a number`() {
        val score = "input 3 * 10 + 0 max 100 min"
        assertEquals(46L, evaluate(score, 12L))
        assertEquals(0L, evaluate(score, -100L))
        assertEquals(100L, evaluate(score, 100L))
        assertEquals(7L, evaluate("input 3 -", 10L))
        assertEquals(Long.MIN_VALUE, evaluate(Long.MIN_VALUE.toString(), 0L))
        assertEquals(Long.MAX_VALUE, evaluate("input", Long.MAX_VALUE))
    }

    @Test
    fun `bounds apply even to otherwise valid programs`() {
        val wide = "1 ".repeat(15) + "1" + " +".repeat(15)
        assertEquals(16L, evaluate(wide, 0L))
        invalid("1 $wide +")
        val long = "1" + " 1 +".repeat(31)
        assertEquals(32L, evaluate(long, 0L))
        invalid("$long 1 +")
        val large = Long.MAX_VALUE.toString()
        val full = large + " $large max".repeat(20) + " 12345678 max"
        assertEquals(512, full.length)
        assertEquals(Long.MAX_VALUE, evaluate(full, 0L))
        invalid(full.replace("12345678", "123456789"))
    }

    @Test
    fun `only canonical signed integers and explicit operators are legal`() {
        listOf(
            "", " ", " input", "input ", "input  3 -", "input\n", "input\u0000", "١", "+1", "-0", "01",
            "9223372036854775808", "-9223372036854775809", "1.0", "1e3", "1 2", "1 +", "1 2 /",
            "input.class", "host.call()", "System.getenv()", "while", "input 2 eval",
        ).forEach(::invalid)
    }

    @Test
    fun `intermediate overflow fails even when the final value could fit`() {
        assertThrows(ArithmeticException::class.java) { evaluate("input 1 + 1 -", Long.MAX_VALUE) }
        assertThrows(ArithmeticException::class.java) { evaluate("input 1 -", Long.MIN_VALUE) }
        assertThrows(ArithmeticException::class.java) { evaluate("input -1 *", Long.MIN_VALUE) }
    }

    private fun invalid(source: String) {
        assertThrows(IllegalArgumentException::class.java, { evaluate(source, 1L) }, source)
    }
}
