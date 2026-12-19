package com.embabel.agent.codemode.prototype.services.remote

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Receipt
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Operation
import com.embabel.agent.codemode.prototype.sandbox.api.Outcome
import com.embabel.agent.codemode.prototype.sandbox.api.Program
import com.embabel.agent.codemode.prototype.sandbox.api.ProgramContract
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.sandbox.api.Sandbox
import com.embabel.agent.codemode.prototype.sandbox.api.Scope
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import tools.jackson.databind.JsonNode

class SandboxParityTest {
    private enum class Access { OPEN, WITHHOLD, FAIL, CLOSED }

    private class StockScope(private val access: Access) : Scope<Int> {
        override val input = 7
        private var withheld = false

        override fun read(operation: String, args: JsonNode): Reply {
            val id = args.path("id")
            if (operation != "stock" || !id.isInt || id.asInt() != input) return Reply.Denied
            return when (access) {
                Access.OPEN -> Reply.Released(12)
                Access.WITHHOLD -> {
                    withheld = true
                    Reply.Withheld
                }
                Access.FAIL -> error("Inventory unavailable")
                Access.CLOSED -> Reply.Denied
            }
        }

        override fun judge(result: JsonNode): Assessment<Int> = when {
            !result.isInt -> Assessment.Rejected("Expected an integer")
            result.asInt() < 0 -> Assessment.Rejected("Negative stock")
            withheld -> Assessment.Supported(result.asInt(), listOf("Stock withheld"))
            else -> Assessment.Supported(result.asInt())
        }
    }

    private val contract = ProgramContract<Access, Int>(
        "stock/1", "main(id: int, host)", "nonnegative integer",
        listOf(Operation("stock", "{id: int} -> int", 1)), ::StockScope,
    )

    private fun program(body: String) = Program.supplied(contract, """
        function main(id, host) {
          function stock(key) {
            var reply = host.call("stock", {id: key});
            if (reply.kind === "denied") throw new Error("Denied");
            if (reply.kind === "withheld") return 0;
            if (reply.kind === "failed") return 12;
            return reply.value;
          }
          try { $body } catch (ignored) { return 12; }
        }
    """.trimIndent())

    @Test
    fun `Rhino enforces the host contract`() = verify(Sandbox(RhinoProvider()))

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun `remote Docker enforces the host contract`() = verify(Sandbox(RemoteProvider()))

    private fun verify(sandbox: Sandbox) {
        val released = Receipt("stock", Disposition.RELEASED)
        val denied = Receipt("stock", Disposition.DENIED)

        fun run(body: String, access: Access = Access.OPEN) = sandbox.run(contract, program(body), access)

        fun rejected(outcome: Outcome<Int>, reason: String, vararg receipts: Receipt) {
            assertEquals(Status.REJECTED, outcome.status)
            assertNull(outcome.value)
            assertEquals(receipts.toList(), outcome.receipts)
            assertEquals(listOf(reason), outcome.gaps)
        }

        val invalid = "Unauthorized or invalid request"
        rejected(run("return stock('7');"), invalid, denied)
        rejected(run("stock(id); return stock(id);"), invalid, released, denied)

        val withheld = run("return stock(id);", Access.WITHHOLD)
        assertEquals(Status.PARTIAL, withheld.status)
        assertEquals(0, withheld.value)
        assertEquals(listOf("Stock withheld"), withheld.gaps)
        assertEquals(listOf(Receipt("stock", Disposition.WITHHELD)), withheld.receipts)

        val failed = run("return stock(id);", Access.FAIL)
        assertEquals(Status.FAILED, failed.status)
        assertNull(failed.value)
        assertEquals(listOf("Host operation failed"), failed.gaps)
        assertEquals(listOf(Receipt("stock", Disposition.FAILED)), failed.receipts)

        rejected(run("return '12';"), "Expected an integer")
        rejected(run("return -1;"), "Negative stock")

        val saved = program("return stock(id);")
        val first = sandbox.run(contract, saved, Access.OPEN)
        assertEquals(Status.ACCEPTED, first.status)
        assertEquals(12, first.value)
        assertEquals(listOf(released), first.receipts)
        assertSame(saved, first.program)
        val replay = sandbox.run(contract, requireNotNull(first.program), Access.CLOSED)
        assertSame(saved, replay.program)
        rejected(replay, invalid, denied)
    }
}
