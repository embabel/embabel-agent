package com.embabel.agent.codemode.prototype.sandbox.examples

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.sandbox.api.ValueProjection
import com.embabel.agent.codemode.prototype.sandbox.api.ValueSandbox
import com.embabel.agent.codemode.prototype.sandbox.spi.ValueEvaluator
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.module.kotlin.jacksonMapperBuilder
import java.math.BigDecimal

class ValueReconciliationTest {
    private val ledger = """{"sales":[9007199254740992.01,1.00],"refunds":[0.11]}"""
    private val net = BigDecimal("9007199254740992.90")

    // A closed test language with a single instruction. No general scripting engine is needed.
    private val decimalEngine = ValueEvaluator { source, json ->
        require(source == "sales - refunds")
        val input = jacksonMapperBuilder().enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS).build().readTree(json)
        val sales = input["sales"].sumOf { it.decimalValue() }
        val refunds = input["refunds"].sumOf { it.decimalValue() }
        (sales - refunds).setScale(2).toPlainString()
    }

    private val ledgerProjection = ValueProjection("ledger/1") { input ->
        input.isObject && input.propertyNames().toSet() == setOf("sales", "refunds") && input.all { amounts ->
            amounts.isArray && amounts.all {
                it.isNumber && it.decimalValue().scale() == 2 && it.decimalValue().signum() >= 0
            }
        }
    }

    private fun settlement(
        engine: ValueEvaluator,
        projection: ValueProjection? = ledgerProjection,
    ) = ValueSandbox<BigDecimal>(
        engine, "settlement/1", "Return sales minus refunds in USD with two decimal places.", projection,
        { input, result ->
            var expected = BigDecimal("0.00")
            for (sale in input["sales"]) expected += sale.decimalValue()
            for (refund in input["refunds"]) expected -= refund.decimalValue()
            if (result.isNumber && result.decimalValue() == expected) Assessment.Supported(expected)
            else Assessment.Rejected("Net settlement differs")
        },
    )

    @Test fun `settlement preserves cents and scale on both sides of the evaluator`() {
        val sandbox = settlement(decimalEngine)
        val program = sandbox.program("sales - refunds")
        val day = """{"sales":[79.90,29.99,12.50],"refunds":[5.10,3.25]}"""
        assertEquals(BigDecimal("114.04"), sandbox.run(program, day).value)
        assertEquals(net, sandbox.run(program, ledger).value)
        assertEquals(BigDecimal("0.00"), sandbox.run(program, """{"sales":[],"refunds":[]}""").value)
        assertEquals(BigDecimal("0.00"), sandbox.run(program, """{"sales":[1.00],"refunds":[1.00]}""").value)
    }

    @Test fun `one cent difference cannot disappear during assessment`() {
        val sandbox = settlement(engine = { _, _ -> "9007199254740992.91" })
        val oneSale = """{"sales":[9007199254740992.90],"refunds":[]}"""
        assertEquals(Status.REJECTED, sandbox.run(sandbox.program("sales - refunds"), oneSale).status)
    }

    @Test fun `invalid Unicode and out-of-bounds decimal scales cannot reach either callback`() {
        val invalid = listOf(
            """{"id":"\ud800"}""", """{"\udc00":2}""", "[1e-9000]", "[1e9000]",
            "[1e999999999999]", """{"a":1,"a":2}""", "null 1",
        )
        for (bad in invalid) {
            val refused = ValueSandbox<Int>({ _, _ -> fail("Unexpected evaluation") }, "test/1", "Return 1", { _, _ -> fail() })
            val program = refused.program("1")
            assertEquals(Status.REFUSED, refused.run(program, bad).status)
            val rejected = ValueSandbox<Int>({ _, _ -> bad }, "test/1", "Return 1", { _, _ -> fail("Unexpected assessment") })
            assertEquals(Status.REJECTED, rejected.run(program, "[1]").status)
        }
    }

    @Test fun `shape errors and stale projection versions stop before disclosing a ledger`() {
        val noCalls = ValueEvaluator { _, _ -> fail("No ledger should be sent") }
        val sandbox = settlement(noCalls)
        val program = sandbox.program("sales - refunds")
        for (bad in listOf(
            """{"sales":[1.00],"refunds":[],"customer":"unprojected"}""",
            """{"sales":[1.00],"refunds":null}""",
            """{"sales":[1.00],"refunds":["2.10"]}""",
            """{"sales":[0.001],"refunds":[]}""",
            """{"sales":[-3.00],"refunds":[]}""",
        )) {
            assertEquals(Status.REFUSED, sandbox.run(program, bad).status)
        }
        for (projection in listOf(null, ValueProjection("ledger/2") { true })) {
            val other = settlement(noCalls, projection)
            assertEquals(Status.REFUSED, other.run(program, ledger).status)
            assertEquals(Status.REFUSED, sandbox.run(other.program(program.source), ledger).status)
        }
    }

    @Test fun `projection check cannot mutate input evidence and exceptions withhold it`() {
        val sandbox = settlement(decimalEngine, ValueProjection("ledger/1") {
            it["sales"].asArray().removeAll()
            true
        })
        val program = sandbox.program("sales - refunds")
        assertEquals(net, sandbox.run(program, ledger).value)

        val unavailable = settlement({ _, _ -> fail("No ledger should be sent") }, ValueProjection("ledger/1") {
            error("private")
        })
        val failed = unavailable.run(program, ledger)
        assertEquals(Status.REFUSED, failed.status)
        assertFalse(failed.gaps.toString().contains("private"))
    }

    @Test fun `a grant ending during validation or assessment withholds the ledger or the result`() {
        var authorized = true
        var calls = 0
        var revokeOnInput = true
        val sandbox = ValueSandbox<Int>(
            { _, _ -> calls++; "1" }, "count/1", "Return the number of sales",
            ValueProjection("sales/1") {
                if (revokeOnInput) authorized = false
                it.isArray
            },
            { _, _ ->
                authorized = false
                Assessment.Supported(1, listOf("private"))
            },
            SandboxPolicy(maxCalls = 0) { authorized },
        )
        val program = sandbox.program("count")
        assertEquals(Status.REFUSED, sandbox.run(program, "[1.25]").status)
        assertEquals(0, calls)

        authorized = true
        revokeOnInput = false
        val outcome = sandbox.run(program, "[1.25]")
        assertEquals(1, calls)
        assertEquals(Status.REJECTED, outcome.status)
        assertNull(outcome.value)
        assertFalse(outcome.gaps.toString().contains("private"))
    }

    @Test fun `input and output limits count UTF-8 bytes and cannot be enlarged by policy`() {
        for (limit in listOf(8, 16384)) {
            val policy = SandboxPolicy(limit, limit, 0)
            val exact = "\"" + "é".repeat(minOf(8192, limit) / 2 - 1) + "\""
            val long = exact + " "
            var answer = exact
            val sandbox = ValueSandbox<String>({ _, _ -> answer }, "id/1", "Return the ID",
                { _, candidate -> Assessment.Supported(candidate.stringValue()) }, policy)
            val source = "é".repeat(minOf(4096, limit) / 2)
            val program = sandbox.program(source)
            assertThrows(IllegalArgumentException::class.java) { sandbox.program(source + "x") }
            assertEquals(Status.ACCEPTED, sandbox.run(program, exact).status)
            assertEquals(Status.REFUSED, sandbox.run(program, long).status)
            answer = long
            assertEquals(Status.REJECTED, sandbox.run(program, exact).status)
        }
    }
}
