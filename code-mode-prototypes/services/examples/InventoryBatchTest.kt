package com.embabel.agent.codemode.prototype.services.examples

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper

class InventoryBatchTest {
    data class Line(val sku: String, val units: Int) {
        init { require(units > 0) }
    }

    data class Batch(val lines: List<Line>)

    // Legacy packing rules silently promote a partial case to the minimum order.
    data class Pack(var units: Int, val weight: Double) {
        init { units = maxOf(units, 6) }
    }

    class Warehouse {
        val reservations = mutableListOf<Batch>()
        val packs = mutableListOf<Pack>()
        @CodeModeRead fun available() = 8
        @CodeModeWrite fun ship(pack: Pack) = pack.units.also { packs += pack }
        @CodeModeWrite fun reserve(batch: Batch): Int {
            reservations += batch
            val units = batch.lines.sumOf { it.units }
            require(units <= available())
            return units
        }
    }

    private val warehouse = Warehouse()
    private val catalog = ServiceCatalog.of(warehouse).allowWrite(Warehouse::reserve) { true }
    private val sandbox = ServiceSandbox(RhinoProvider())
    private val json = jacksonObjectMapper()

    @Test
    fun `a packing constructor cannot silently change the quantity approved for shipment`() {
        fun ship(units: Int): Reply {
            val shipping = catalog.allowWrite(Warehouse::ship) { it.path("pack").path("units").asInt() == units }
            val args = json.readTree("""{"pack":{"units":$units,"weight":2}}""")
            return shipping.invoke("warehouse.ship", args, isWrite = true)
        }
        assertEquals(Reply.NotDispatched, ship(3))
        assertTrue(warehouse.packs.isEmpty())
        assertEquals(Reply.Released(json.readTree("6")), ship(6))
        assertEquals(listOf(Pack(6, 2.0)), warehouse.packs)
    }

    @Test
    fun `output construction cannot silently replace the proposed quantity`() {
        val scope = ServiceEnvironment(ServiceCatalog.of(), Unit::class.java, Pack::class.java).contract.bind.apply(Unit)
        assertInstanceOf(Assessment.Rejected::class.java, scope.judge(json.readTree("""{"units":3,"weight":2}""")))
        assertEquals(Assessment.Supported(Pack(6, 2.0)), scope.judge(json.readTree("""{"units":6,"weight":2}""")))
    }

    @Test
    fun `an integer weight must survive conversion to double without rounding`() {
        val scope = ServiceEnvironment(ServiceCatalog.of(), Unit::class.java, Pack::class.java).contract.bind.apply(Unit)
        val exact = json.readTree("""{"units":6,"weight":9007199254740992}""")
        val rounded = json.readTree("""{"units":6,"weight":9007199254740993}""")
        assertEquals(Assessment.Supported(Pack(6, 9007199254740992.0)), scope.judge(exact))
        assertInstanceOf(Assessment.Rejected::class.java, scope.judge(rounded))
    }

    @Test
    fun `assessment uses the bound batch even if the caller reuses its line list`() {
        val lines = mutableListOf(Line("A", 2), Line("B", 3))
        val env = ServiceEnvironment(catalog, Batch::class.java, Int::class.java)
            .withAssessment { batch, total, calls ->
                if (batch.lines.sumOf { it.units } == total && calls.single().value.asInt() == total)
                    Assessment.Supported(total)
                else Assessment.Rejected("Reservation does not match the requested batch")
            }
        val scope = env.contract.bind.apply(Batch(lines))
        lines.clear()
        val args = json.createObjectNode().set("batch", scope.input as JsonNode)
        scope.write("warehouse.reserve", args)
        assertEquals(listOf(Batch(listOf(Line("A", 2), Line("B", 3)))), warehouse.reservations)
        assertEquals(Assessment.Supported(5), scope.judge(json.readTree("5")))
    }

    private fun reserve(units: Int) = ServiceEnvironment(catalog, Unit::class.java, Int::class.java)
        .withAssessment { _, total, _ -> Assessment.Supported(total) }
        .let { env ->
            val program = env.program("""
                function main(input) {
                  try { return warehouse.reserve({lines: [{sku: 'A', units: 1}, {sku: 'B', units: $units}]}); }
                  catch (ignored) { return 0; }
                }
            """.trimIndent())
            sandbox.run(env, program, Unit)
        }

    @Test
    fun `constructor rejection on a later line means the batch write was never dispatched`() {
        val outcome = reserve(0)
        assertTrue(warehouse.reservations.isEmpty())
        assertEquals(Status.REJECTED, outcome.status)
        assertEquals(Disposition.DENIED, outcome.receipts.single().disposition)
        assertFalse(outcome.writeMayHaveRun)
        assertNull(outcome.value)
    }

    @Test
    fun `the same validation exception thrown inside the receiver preserves write uncertainty`() {
        val outcome = reserve(8)
        assertEquals(1, warehouse.reservations.size)
        assertEquals(Status.FAILED, outcome.status)
        assertEquals(Disposition.FAILED, outcome.receipts.single().disposition)
        assertTrue(outcome.writeMayHaveRun)
        assertNull(outcome.value)
    }
}
