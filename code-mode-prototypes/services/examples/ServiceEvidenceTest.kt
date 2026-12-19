package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.springframework.security.access.AccessDeniedException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.module.kotlin.jacksonObjectMapper

class ServiceEvidenceTest {
    data class Order(val units: Int)

    class Inventory {
        @CodeModeRead fun available() = 4
        val reservations = mutableListOf<Order>()
        @CodeModeWrite fun reserve(order: Order) = order.also { reservations += it }
        @CodeModeWrite fun clear() = reservations.size
    }

    private val json = jacksonObjectMapper()
    private val inventory = Inventory()
    private val catalog = ServiceCatalog.of(inventory)
    private val operation = "inventory.reserve"

    @Test
    fun `independent access and write checks observe the same nested arguments before and after dispatch`() {
        val observations = mutableListOf<String>()
        fun inspect(name: String, args: JsonNode): Boolean {
            val order = args.path("order") as ObjectNode
            observations += "$name ${order.path("units").asInt()}"
            order.put("units", 99)
            return true
        }
        val granted = catalog.allowWrite(Inventory::reserve) { inspect("write", it) }
        val env = ServiceEnvironment(granted, Unit::class.java, Order::class.java)
            .withAccess { _, args -> inspect("first", args) }
            .withAccess { _, args -> inspect("second", args) }
            .withAssessment { _, order, calls ->
                val call = calls.single()
                (call.arguments.path("order") as ObjectNode).put("units", 77)
                (call.value as ObjectNode).put("units", 88)
                assertEquals(2, call.arguments.path("order").path("units").asInt())
                assertEquals(2, call.value.path("units").asInt())
                Assessment.Supported(order)
            }
        val scope = env.contract.bind.apply(Unit)
        val args = json.readTree("""{"order":{"units":2}}""")
        val reply = scope.write(operation, args) as Reply.Released
        assertEquals(listOf(Order(2)), inventory.reservations)
        assertEquals(listOf("first 2", "second 2", "write 2", "write 2", "first 2", "second 2"), observations)
        assertEquals(2, args.path("order").path("units").asInt())
        assertEquals(json.readTree("""{"units":2}"""), reply.value)

        // The scope must still remember the dispatch after its caller reuses both trees.
        (args.path("order") as ObjectNode).put("units", 5)
        (reply.value as ObjectNode).put("units", 6)
        assertEquals(Assessment.Supported(Order(2)), scope.judge(json.readTree("""{"units":2}""")))
    }

    @Test
    fun `an earlier check cannot change what a later check authorizes`() {
        val env = ServiceEnvironment(catalog.allowWrite(Inventory::reserve) { true }, Unit::class.java, Order::class.java)
            .withAccess { _, args -> (args.path("order") as ObjectNode).put("units", 1); true }
            .withAccess { _, args -> args.path("order").path("units").asInt() == 1 }
            .withAssessment { _, order, _ -> Assessment.Supported(order) }
        val scope = env.contract.bind.apply(Unit)
        assertEquals(Reply.AuthorizationDenied(DenialPhase.BEFORE_INVOCATION), scope.write(operation, json.readTree("""{"order":{"units":3}}""")))
        assertEquals(emptyList<Order>(), inventory.reservations)
    }

    @Test
    fun `an access exception in either grant is timed at the check that raised it`() {
        val args = json.readTree("""{"order":{"units":3}}""")
        for (serviceGrant in listOf(true, false)) {
            for (phase in listOf(DenialPhase.BEFORE_INVOCATION, DenialPhase.AFTER_INVOCATION)) {
                inventory.reservations.clear()
                fun checkGrant(): Boolean {
                    if (phase == DenialPhase.BEFORE_INVOCATION || inventory.reservations.isNotEmpty()) {
                        throw AccessDeniedException("Private host policy")
                    }
                    return true
                }
                val granted = catalog.allowWrite(Inventory::reserve) { !serviceGrant || checkGrant() }
                val scope = ServiceEnvironment(granted, Unit::class.java, Order::class.java)
                    .withAccess { _, _ -> serviceGrant || checkGrant() }.contract.bind.apply(Unit)
                assertEquals(Reply.AuthorizationDenied(phase), scope.write(operation, args))
                assertEquals(phase == DenialPhase.AFTER_INVOCATION, inventory.reservations.isNotEmpty())
            }
        }
    }

    @Test
    fun `read and service projections cannot add or restore grants`() {
        val granted = catalog.allowWrite(Inventory::reserve) { true }
        val selected = granted.select(arrayOf(inventory))
        for (view in listOf(catalog.readOnly(), granted.readOnly(), selected.readOnly())) {
            assertEquals(listOf("inventory.available"), view.functions.map { it.operation })
            assertThrows(IllegalArgumentException::class.java) { view.allowWrite(Inventory::reserve) { true } }
        }
        assertThrows(IllegalArgumentException::class.java) { selected.allowWrite(Inventory::clear) { true } }
        assertEquals(listOf(operation), selected.functions.filter { it.isWrite }.map { it.operation })
    }
}
