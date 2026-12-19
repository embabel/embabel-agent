package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Outcome
import com.embabel.agent.codemode.prototype.sandbox.api.Program
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServicePrograms
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.core.ActionRetryPolicy
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

internal data class ShipmentAttempt(val outcome: Outcome<ShipmentResult>)

@Agent(description = "Fulfill one approved order")
internal class ShipmentAgent(
    private val environment: ServiceEnvironment<ShipmentRequest, ShipmentResult>,
    private val sandbox: ServiceSandbox,
) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Record the outcome of one fulfillment attempt")
    fun fulfill(request: ShipmentRequest, context: OperationContext): ShipmentAttempt {
        val program = ServicePrograms(context).write(environment,
            "Reserve stock for this order, then book its shipment using the reservation. " +
                "Return the carrier's exact decision, including a decline. Never retry a call.")
        return ShipmentAttempt(sandbox.run(environment, program, request))
    }
}

class FulfillmentTest {
    @Test
    fun `the recorded draft distinguishes decline from a missing reply`() = exercise(null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SCENARIO_AUTHOR", matches = ".+")
    fun `one live draft runs against three independent orders on remote workers`(@TempDir directory: Path) =
        exercise(directory)

    private fun exercise(directory: Path?) {
        val proof = ScenarioProof("fulfillment", directory)
        lateinit var saved: Program
        val orders = mapOf("ORD-501" to CarrierMode.BOOK, "ORD-502" to CarrierMode.DECLINE, "ORD-503" to CarrierMode.LOSE_REPLY)
        for ((id, mode) in orders) {
            val stock = StockService()
            val inventory = proof.proxy(stock)
            val carrier = proof.proxy(CarrierService(inventory, mode))
            val flow = Fulfillment(inventory, carrier, id)
            val env = flow.environment()
            val request = ShipmentRequest(id)
            val outcome = if (mode == CarrierMode.BOOK) {
                val agent = ShipmentAgent(env, proof.sandbox)
                proof.action(agent, request, ShipmentAttempt::class.java).outcome.also { saved = requireNotNull(it.program) }
            } else proof.sandbox.run(env, saved, request)
            proof.record("$id $mode", outcome, saved)
            assertTrue(stock.isHeld(id))
            val writes = outcome.receipts.filter { it.isWrite }
            assertEquals(listOf("stockService.hold", "carrierService.book"), writes.map { it.operation })
            assertEquals(Disposition.RELEASED, writes.first().disposition)
            if (mode == CarrierMode.LOSE_REPLY) {
                assertEquals(Disposition.FAILED, writes.last().disposition)
                assertEquals(Status.FAILED, outcome.status)
                assertNull(outcome.value)
                carrier.lookupAvailable = false
                assertEquals(Resolution.UNKNOWN, flow.reconcile())
                assertTrue(stock.isHeld(id))
                proof.log.existing("Lookup unavailable", "UNKNOWN, stock still held. No release or retry.")
                carrier.lookupAvailable = true
            } else {
                assertEquals(Status.ACCEPTED, outcome.status)
                assertEquals(Disposition.RELEASED, writes.last().disposition)
                assertEquals(carrier.lookup(id), outcome.value)
            }
            val decision = requireNotNull(carrier.lookup(id))
            val declined = mode == CarrierMode.DECLINE
            assertEquals(if (declined) "DECLINED" else "BOOKED", decision.status)
            assertEquals(declined, decision.bookingId.isEmpty())
            val resolution = flow.reconcile()
            assertEquals(if (declined) Resolution.RELEASED else Resolution.CONFIRMED, resolution)
            assertEquals(!declined, stock.isHeld(id))
            proof.log.existing("Host reconciliation", "$decision -> $resolution, stock held=${stock.isHeld(id)}")
        }
        proof.finish(saved, "ORD-501")
    }

    @Test
    fun `a grant for one order cannot reserve stock for another`() {
        val stock = StockService()
        val carrier = CarrierService(stock, CarrierMode.BOOK)
        val env = Fulfillment(stock, carrier, "APPROVED").environment()
        val program = env.program("""
            function main(input) {
              var hold = stockService.hold('OTHER');
              return carrierService.book('OTHER', hold);
            }
        """.trimIndent())
        val attempt = ServiceSandbox(RhinoProvider()).run(env, program, ShipmentRequest("APPROVED"))
        assertEquals(Disposition.DENIED, attempt.receipts.single().disposition)
        assertNull(attempt.value)
        assertFalse(stock.isHeld("OTHER"))
        assertNull(carrier.lookup("OTHER"))
    }

    @Test
    fun `a booking cannot use a hold for another order`() {
        val stock = StockService()
        val carrier = CarrierService(stock, CarrierMode.BOOK)
        val wrongHold = stock.hold("OTHER")
        val env = Fulfillment(stock, carrier, "CURRENT").environment()
        val program = env.program("function main(input) { return carrierService.book(input.orderId, '$wrongHold'); }")
        val result = ServiceSandbox(RhinoProvider()).run(env, program, ShipmentRequest("CURRENT"))
        assertEquals(Disposition.FAILED, result.receipts.single().disposition)
        assertNull(carrier.lookup("CURRENT"))
        assertTrue(stock.isHeld("OTHER"))
    }

    @Test
    fun `catching the booking error and reporting a decline cannot authorize release`() {
        val stock = StockService()
        val carrier = CarrierService(stock, CarrierMode.LOSE_REPLY)
        val flow = Fulfillment(stock, carrier, "CURRENT")
        val env = flow.environment()
        val program = env.program("""
            function main(input) {
              var hold = stockService.hold(input.orderId);
              try { return carrierService.book(input.orderId, hold); }
              catch (e) { return {orderId:input.orderId, holdId:hold, status:'DECLINED', bookingId:''}; }
            }
        """.trimIndent())
        val result = ServiceSandbox(RhinoProvider()).run(env, program, ShipmentRequest("CURRENT"))
        assertEquals(Status.FAILED, result.status)
        assertNull(result.value)
        assertEquals(Resolution.CONFIRMED, flow.reconcile())
        assertTrue(stock.isHeld("CURRENT"))
    }
}
