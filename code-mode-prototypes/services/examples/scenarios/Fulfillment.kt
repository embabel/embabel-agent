package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.ServiceCall
import com.embabel.agent.codemode.prototype.services.api.CodeModeRead
import com.embabel.agent.codemode.prototype.services.api.CodeModeWrite
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import java.util.UUID

data class ShipmentRequest(val orderId: String)
data class ShipmentResult(val orderId: String, val holdId: String, val status: String, val bookingId: String)
enum class CarrierMode { BOOK, DECLINE, LOSE_REPLY }
enum class Resolution { CONFIRMED, RELEASED, UNKNOWN }

@Service
class StockService {
    private data class Hold(val id: String = UUID.randomUUID().toString(), var released: Boolean = false)
    private val holds = mutableMapOf<String, Hold>()

    @CodeModeRead("Whether stock is currently held for this order")
    @Synchronized
    fun isHeld(orderId: String) = holds[orderId]?.released == false

    @CodeModeWrite("Reserve stock for the order and return its hold ID")
    @Synchronized
    fun hold(orderId: String): String {
        val hold = holds.getOrPut(orderId) { Hold() }
        check(!hold.released) { "Order already closed" }
        return hold.id
    }

    @Synchronized
    fun active(orderId: String, holdId: String) = isHeld(orderId) && holds[orderId]?.id == holdId

    @Synchronized
    fun release(orderId: String, holdId: String) {
        val hold = holds.getValue(orderId)
        require(hold.id == holdId)
        hold.released = true
    }
}

/** In-memory carrier simulator. Its decision can survive a failed service call. */
@Service
class CarrierService(private val stock: StockService, private val mode: CarrierMode) {
    private val decisions = mutableMapOf<String, ShipmentResult>()
    @Volatile var lookupAvailable = true

    @CodeModeRead("The carrier's shipping service level")
    fun serviceLevel() = "STANDARD"

    @CodeModeWrite("Book against the order's stock hold. Return BOOKED or DECLINED with an empty bookingId on decline")
    @Synchronized
    fun book(orderId: String, holdId: String): ShipmentResult {
        require(stock.active(orderId, holdId)) { "Missing or mismatched stock hold" }
        decisions[orderId]?.let { return it }
        val result = when (mode) {
            CarrierMode.DECLINE -> ShipmentResult(orderId, holdId, "DECLINED", "")
            else -> ShipmentResult(orderId, holdId, "BOOKED", UUID.randomUUID().toString())
        }
        decisions[orderId] = result
        if (mode == CarrierMode.LOSE_REPLY) error("Carrier reply lost after booking")
        return result
    }

    @Synchronized
    fun lookup(orderId: String): ShipmentResult? = if (lookupAvailable) decisions[orderId] else null
}

class Fulfillment(private val stock: StockService, private val carrier: CarrierService, private val orderId: String) {
    private fun allowed(args: JsonNode) = args.path("orderId").asString() == orderId

    fun environment(): ServiceEnvironment<ShipmentRequest, ShipmentResult> {
        val catalog = ServiceCatalog.of(stock, carrier)
            .allowWrite("stockService.hold", ::allowed)
            .allowWrite("carrierService.book", ::allowed)
        return ServiceEnvironment(catalog, ShipmentRequest::class.java, ShipmentResult::class.java)
            .withAccess { operation, args -> operation == "carrierService.serviceLevel" || allowed(args) }
            .withAssessment(::confirm)
    }

    private fun confirm(request: ShipmentRequest, result: ShipmentResult, calls: List<ServiceCall>): Assessment<ShipmentResult> {
        val writes = calls.filter { it.isWrite }
        if (request.orderId != orderId || result != carrier.lookup(orderId) || !stock.active(orderId, result.holdId) ||
            writes.map { it.operation } != listOf("stockService.hold", "carrierService.book") ||
            writes.any { !allowed(it.arguments) } || writes.first().value.asString() != result.holdId ||
            writes.last().arguments.path("holdId").asString() != result.holdId ||
            writes.last().value.path("orderId").asString() != orderId ||
            writes.last().value.path("holdId").asString() != result.holdId ||
            writes.last().value.path("bookingId").asString() != result.bookingId ||
            writes.last().value.path("status").asString() != result.status
        ) return Assessment.Rejected("Shipment does not match the stock hold and carrier decision")
        return Assessment.Supported(result)
    }

    /** Only a confirmed decline authorizes the host to release stock. */
    fun reconcile(): Resolution {
        val result = carrier.lookup(orderId) ?: return Resolution.UNKNOWN
        return when (result.status) {
            "BOOKED" -> Resolution.CONFIRMED
            "DECLINED" -> {
                stock.release(orderId, result.holdId)
                Resolution.RELEASED
            }
            else -> Resolution.UNKNOWN
        }
    }
}
