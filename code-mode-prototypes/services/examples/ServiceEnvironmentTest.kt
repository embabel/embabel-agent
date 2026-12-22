package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.api.annotation.CodeModeParam
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeService
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ServiceEnvironmentTest {
    data class Request(val sku: String)
    data class Quote(val cents: Int)

    @CodeModeService(name = "prices", description = "Retail prices in cents")
    class Prices(private val unit: Int) {
        var calls = 0

        @CodeModeRead("Return the total price", maxCalls = 1)
        fun quote(@CodeModeParam(name = "sku", description = "Catalog identifier") sku: String, quantity: Int): Quote {
            calls++
            require(sku.isNotBlank())
            return Quote(unit * quantity)
        }

        fun internalMargin() = 44
    }

    private val prices = Prices(15)
    private val env = environment(prices)
    private val sandbox = ServiceSandbox(RhinoProvider())
    private val source = "function main(input) { return prices.quote(input.sku, 2); }"
    private val request = Request("TEA")

    private fun environment(service: Prices) =
        ServiceEnvironment(ServiceCatalog.of(service), Request::class.java, Quote::class.java)

    @Test
    fun `completion exposes only the selected signatures without invoking a service`() {
        val catalog = ServiceCatalog.of(prices, Inventory()).operations(setOf(Prices::quote))
        val services = ServiceEnvironment(catalog, Request::class.java, Quote::class.java).languageServices
        val quote = services.complete("prices.q").single()
        assertEquals("prices.quote(sku, quantity)", quote.call)
        assertEquals("Catalog identifier", quote.function.parameters.first().description)
        assertEquals("{cents: integer}", quote.function.returns)
        assertEquals(1, quote.function.maxCalls)
        assertEquals(listOf(quote), services.signatures)
        assertTrue(services.complete("inventory").isEmpty())
        assertTrue(services.complete("prices.internal").isEmpty())
        assertFalse(services.instructions.contains("inventory"))
        assertEquals(SourceCheck.Unavailable, services.check(source))
        assertEquals(0, prices.calls)
    }

    class Inventory {
        @CodeModeRead fun count(): Int = error("Completion must not dispatch")
    }

    @Test
    fun `author sees typed signatures without running anything and the exact draft can run elsewhere`() {
        val context = FakeOperationContext.create()
        context.expectResponse(Draft(source))
        val program = ServicePrograms(context).write(env, "Quote two units.")
        assertEquals(source, program.source)
        assertEquals(0, prices.calls)
        val description = env.describe()
        assertTrue(description.contains("Retail prices in cents"))
        assertTrue(description.contains("prices.quote(sku: string, quantity: integer)"))
        assertTrue(description.contains("{cents: integer}"))
        assertTrue(description.contains("Catalog identifier"))
        assertFalse(description.contains("internalMargin"))
        val other = Prices(25)
        val result = sandbox.run(environment(other), program, request)
        assertEquals(Quote(50), result.value)
        assertSame(program, result.program)
        assertEquals(1, other.calls)
        assertEquals(0, prices.calls)
        assertEquals(1, context.llmInvocations.size)
    }

    @Test
    fun `reject unmet provider requirements before the first service call`() {
        val isolated = ServiceSandbox(RhinoProvider(), Control.NO_NETWORK)
        val result = isolated.run(env, env.program(source), request)
        assertEquals(Status.REFUSED, result.status)
        assertEquals(0, prices.calls)
    }

    @Test
    fun `the guest cannot access other members on the selected bean`() {
        val probe = env.program("""
            function main(input) {
              if (typeof prices.internalMargin !== "undefined") throw new Error("unexpected method");
              return prices.quote(input.sku, 2);
            }
        """.trimIndent())
        assertEquals(Quote(30), sandbox.run(env, probe, request).value)
        assertEquals(1, prices.calls)
    }

    @Test
    fun `a saved program cannot regain a removed service or revoked grant`() {
        val program = env.program(source)
        val empty = ServiceEnvironment(ServiceCatalog.of(), Request::class.java, Quote::class.java)
        assertEquals(Status.REFUSED, sandbox.run(empty, program, request).status)
        val revoked = env.withAccess { _, _ -> false }
        val denied = sandbox.run(revoked, program, request)
        assertEquals(Status.AUTHORIZATION_DENIED, denied.status)
        assertEquals(DenialPhase.BEFORE_INVOCATION, denied.receipts.single().denialPhase)
        assertEquals(Disposition.DENIED, denied.receipts.single().disposition)
        assertNull(denied.value)
        assertEquals(0, prices.calls)
    }

    @Test
    fun `revocation after dispatch blocks the reply even if the program catches the error`() {
        val guarded = env.withAccess { _, _ -> prices.calls == 0 }
        val program = env.program("""
            function main(input) {
              try { return prices.quote(input.sku, 2); } catch (ignored) { return {cents: 30}; }
            }
        """.trimIndent())
        val outcome = sandbox.run(guarded, program, request)
        assertEquals(1, prices.calls)
        assertEquals(Status.AUTHORIZATION_DENIED, outcome.status)
        assertEquals(DenialPhase.AFTER_INVOCATION, outcome.receipts.single().denialPhase)
        assertEquals(Disposition.DENIED, outcome.receipts.single().disposition)
        assertNull(outcome.value)
    }

    @Test
    fun `a computation without services uses the supplied source and rejects a changed contract`() {
        val catalog = ServiceCatalog.of()
        val first = ServiceEnvironment(catalog, Int::class.java, Int::class.java, "double/1")
        val second = ServiceEnvironment(catalog, Int::class.java, Int::class.java, "double/2")
        val program = first.program("function main(input) { return input * 2; }")
        assertEquals(16, sandbox.run(first, program, 8).value)
        assertEquals(Status.REFUSED, sandbox.run(second, program, 8).status)
    }

    @Test
    fun `catching an invalid argument or a second call does not erase denial`() {
        val invalid = env.program("""
            function main(input) {
              try { prices.quote(input.sku, "2"); } catch (ignored) {}
              return {cents: 30};
            }
        """.trimIndent())
        assertEquals(Status.REJECTED, sandbox.run(env, invalid, request).status)
        assertEquals(0, prices.calls)
        val excess = env.program("""
            function main(input) {
              var price = prices.quote(input.sku, 2);
              try { prices.quote(input.sku, 1); } catch (ignored) {}
              return price;
            }
        """.trimIndent())
        assertEquals(Status.REJECTED, sandbox.run(env, excess, request).status)
        assertEquals(1, prices.calls)
    }

    @Test
    fun `a correctly shaped invention needs evidence and wrong return types fail before judgment`() {
        val checked = env.withAssessment { _, quote, calls ->
            if (calls.singleOrNull()?.value?.path("cents")?.asInt() == quote.cents) Assessment.Supported(quote)
            else Assessment.Rejected("No matching quote")
        }
        val invented = env.program("function main(input) { return {cents: 30}; }")
        val malformed = env.program("function main(input) { return {cents: '30'}; }")
        assertEquals(Status.REJECTED, sandbox.run(checked, invented, request).status)
        assertEquals(Status.REJECTED, sandbox.run(env, malformed, request).status)
        assertEquals(Status.ACCEPTED, sandbox.run(checked, env.program(source), request).status)
    }
}
