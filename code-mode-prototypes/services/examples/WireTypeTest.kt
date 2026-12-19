package com.embabel.agent.codemode.prototype.services.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class WireTypeTest {
    private val json = JsonMapper.builder().build()

    @JvmRecord
    data class Row(val ref: String, val percentage: Int)

    data class Report(val rows: List<Row>, val complete: Boolean, val weight: Double) {
        val credentials: String get() = error("Outside the wire contract")
    }

    @Test
    fun `records and data classes round trip through declared components only`() {
        val wire = WireType.of(Report::class.java)
        val report = Report(listOf(Row("a", 30)), true, 0.5)
        val tree = json.readTree("""{"rows":[{"ref":"a","percentage":30}],"complete":true,"weight":0.5}""")
        assertEquals("{rows: {ref: string, percentage: integer}[], complete: boolean, weight: number}", wire.signature)
        assertTrue(wire.accepts(tree))
        assertEquals(report, wire.decode(tree))
        assertEquals(tree, wire.encode(report))
    }

    @Test
    fun `list arguments require every record field and reject coercion and extra keys`() {
        val wire = WireType.of(Report::class.java.getDeclaredField("rows").genericType)
        assertEquals("{ref: string, percentage: integer}[]", wire.signature)
        assertEquals(emptyList<Row>(), wire.decode(json.readTree("[]")))
        for (invalid in listOf(
            "null", "{}", "[null]", """[{"ref":"a"}]""", """[{"ref":null,"percentage":1}]""",
            """[{"ref":"a","percentage":"1"}]""", """[{"ref":"a","percentage":1.0}]""",
            """[{"ref":"a","percentage":2147483648}]""", """[{"ref":"a","percentage":1,"extra":2}]""",
        )) {
            val tree = json.readTree(invalid)
            assertFalse(wire.accepts(tree), invalid)
            assertThrows(IllegalArgumentException::class.java) { wire.decode(tree) }
        }
        assertThrows(IllegalArgumentException::class.java) { wire.encode(listOf(null)) }
        assertThrows(IllegalArgumentException::class.java) { wire.encode(listOf("a")) }
    }

    @Test
    fun `numbers must be finite in both directions`() {
        val wire = WireType.of(Double::class.java)
        assertEquals(4.0, wire.decode(json.readTree("4")))
        assertFalse(wire.accepts(json.nodeFactory.numberNode(Double.POSITIVE_INFINITY)))
        assertThrows(IllegalArgumentException::class.java) { wire.encode(Double.NaN) }
    }

    data class Tree(val children: List<Tree>)
    data class Maybe(val names: List<String?>)
    data class Generic<T>(val value: T)
    data class PrivateField(val ref: String, private val token: String)
    data class InternalField(internal val ref: String)
    data class InvalidKey(val `a-b`: String)
    @JvmRecord
    data class InvalidRecord(val __proto__: String)
    open class Extensible

    @Test
    fun `private components and unsafe script identifiers cannot become exported fields`() {
        for (type in listOf(PrivateField::class, InternalField::class, InvalidKey::class, InvalidRecord::class)) {
            assertThrows(IllegalArgumentException::class.java) { WireType.of(type.java) }
        }
    }

    @Test
    fun `reject unsupported contracts at registration even with no input`() {
        for (type in listOf(
            Any::class.java, Map::class.java, List::class.java, Long::class.java, Extensible::class.java,
            Tree::class.java, Maybe::class.java, Generic::class.java, Generic::class.java.typeParameters.single(),
        )) {
            assertThrows(IllegalArgumentException::class.java) { WireType.of(type) }
        }
    }
}
