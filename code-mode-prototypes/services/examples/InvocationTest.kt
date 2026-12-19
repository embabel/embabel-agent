package com.embabel.agent.codemode.prototype.services.examples

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class InvocationTest {
    private val sandbox = ServiceSandbox(RhinoProvider())
    private val context = FakeOperationContext.create()

    class Stock {
        @CodeModeRead fun count() = 5
        @CodeModeWrite fun reset(): Unit = error("Must stay on the host")
        fun diagnose(): Unit = error("Internal")
    }

    class Rates {
        @CodeModeRead fun percent() = 12
    }

    @Test
    fun `a selection is immutable and scoped to one invocation`() {
        val stock = ServicePrograms.using(context, sandbox).withServices(Stock())
        val rateService = Rates()
        assertThrows(IllegalArgumentException::class.java) { stock.withServices(rateService) }
        assertThrows(IllegalArgumentException::class.java) { stock.withServices(ServiceCatalog.of(rateService)) }
        val rates = ServicePrograms.using(context, sandbox).withServices(listOf(rateService))
        context.expectResponse(Draft("""
            function main(input) {
              if (typeof stock !== 'undefined') throw new Error('Prior scope');
              return rates.percent();
            }
        """.trimIndent()))
        assertEquals(12, rates.createObject<Int>("Read the rate"))
        context.expectResponse(Draft("""
            function main(input) {
              if (typeof rates !== 'undefined' || typeof stock.reset !== 'undefined'
                  || typeof stock.diagnose !== 'undefined') throw new Error('Outside scope');
              return stock.count();
            }
        """.trimIndent()))
        assertEquals(5, stock.createObject<Int>("Read the count"))
        val prompts = context.llmInvocations.map { it.prompt }
        assertEquals(2, prompts.size)
        assertTrue("rates.percent()" in prompts[0] && "stock." !in prompts[0])
        assertTrue("stock.count()" in prompts[1] && "rates." !in prompts[1])
        assertFalse(prompts.any { "reset" in it || "diagnose" in it })
    }

    @Test
    fun `a service without opted in methods fails before authoring`() {
        assertThrows(IllegalArgumentException::class.java) { ServicePrograms.using(context, sandbox).withServices(Any()) }
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test
    fun `invalid typed results retain the exact program and receipt`() {
        val js = "function main(input) { stock.count(); return 'wrong'; }"
        context.expectResponse(Draft(js))
        val failure = assertThrows(CodeModeException::class.java) {
            ServicePrograms.using(context, sandbox).withServices(ServiceCatalog.of(Stock())).createObject<Int>("Read the count")
        }
        assertEquals(Status.REJECTED, failure.outcome.status)
        assertEquals(js, failure.outcome.program?.source)
        assertEquals("stock.count", failure.outcome.receipts.single().operation)
        assertEquals(1, context.llmInvocations.size)
    }

    @Test
    fun `a missing provider control refuses before authoring`() {
        val required = ServiceSandbox(RhinoProvider(), Control.NO_NETWORK)
        val failure = assertThrows(CodeModeException::class.java) {
            ServicePrograms.using(context, required).withServices(Stock()).createObject<Int>("Read the count")
        }
        assertEquals(Status.REFUSED, failure.outcome.status)
        assertTrue(context.llmInvocations.isEmpty())
    }
}
