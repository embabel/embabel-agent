package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeScope
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.PlatformServices
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.core.Agent as RegisteredAgent
import com.embabel.agent.core.Operation
import com.embabel.agent.spi.codemode.CodeModeRequest
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyProcessContext
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class DeclaredScopeTest {
    class Stock {
        var remaining = 7
        @CodeModeRead fun count() = remaining
        @CodeModeRead fun cost() = 100
        @CodeModeWrite fun reserve() = --remaining
    }

    @Agent(name = "warehouse", description = "Inspect and reserve stock")
    @CodeModeScope("stock.count", "stock.reserve", actions = ["open"], agents = ["support"])
    class Warehouse {
        @Action @CodeModeScope("stock.count")
        fun inspect(request: UserRequest) = CaseFile(request.text, "tea")

        @Action @AchievesGoal(description = "Issue a reservation")
        fun reserve(item: CaseFile) = Ticket(item.customerId)
    }

    @Agent(description = "Inspect stock and prepare a quote")
    class Quotes {
        @Action @CodeModeScope("stock.count")
        fun inspect(request: UserRequest) = CaseFile(request.text, "tea")

        @Action @AchievesGoal(description = "Issue a quote")
        fun quote(item: CaseFile) = Ticket(item.customerId)
    }

    private val stock = Stock()
    private var checks = 0
    private var granted = true
    private val environment = ProgrammingEnvironment(ServiceSandbox(RhinoProvider())) { context ->
        val catalog = ServiceCatalog.of(stock, ActionCatalog(context, setOf("open", "close")),
            AgentCatalog(context, setOf("support", "billing")))
        if (granted) catalog.allowWrite("stock.reserve") {
            checks++
            true
        } else catalog
    }

    private fun context(bean: Any, method: String): FakeOperationContext {
        val agent = metadata(bean)
        return caller(agent, agent.actions.single { it.name == "${bean.javaClass.name}.$method" })
    }

    private fun caller(agent: RegisteredAgent, operation: Operation): FakeOperationContext {
        val process = dummyProcessContext(agent)
        val services = object : PlatformServices by dummyPlatformServices() {
            override fun codeModeProvider() = environment
        }
        return FakeOperationContext(agent, process.copy(platformServices = services), operation)
    }

    @Test fun `agent default retains the current grant but never supplies one itself`() {
        val caller = context(Warehouse(), "reserve")
        caller.expectResponse(Draft("function main(input) { return stock.reserve(); }"))
        val result = caller.codeMode().run<Int>("Reserve one") { value, calls ->
            assertEquals("stock.reserve", calls.single().operation)
            Assessment.Supported(value)
        }
        assertEquals(Status.ACCEPTED, result.status)
        assertEquals(6, stock.remaining)
        assertEquals(2, checks)
        assertFalse("stock.cost" in caller.llmInvocations.single().prompt)
        granted = false
        val denied = assertThrows(IllegalArgumentException::class.java) { caller.codeMode() }
        assertTrue(denied.message.orEmpty().contains("stock.reserve"))
        assertEquals(6, stock.remaining)
        assertEquals(2, checks)
        assertEquals(1, caller.llmInvocations.size)
    }

    @Test fun `invocation selectors cannot restore omitted operations or metadata rows`() {
        val caller = context(Warehouse(), "reserve")
        val root = caller.codeMode()
        root.withActions("open").withAgents("support")
        assertThrows(IllegalArgumentException::class.java) { root.withAgents("billing") }
        assertThrows(IllegalArgumentException::class.java) { root.withActions("close") }
        assertThrows(IllegalArgumentException::class.java) { root.withOperations("stock.cost") }
        assertTrue(caller.llmInvocations.isEmpty())
    }

    @Test fun `an Action ceiling applies to all approved and to whole receivers even on assessed runs`() {
        val caller = context(Warehouse(), "inspect")
        val root = caller.codeMode()
        assertThrows(IllegalArgumentException::class.java) { root.withOperations("stock.reserve") }
        assertThrows(IllegalArgumentException::class.java) { root.withActions("open") }
        for (request in listOf(root.withAllApproved(), root.withServices(stock))) {
            caller.expectResponse(Draft("""
                function main(input) {
                  if (typeof stock.reserve !== 'undefined' || typeof stock.cost !== 'undefined'
                      || typeof actions !== 'undefined' || typeof agents !== 'undefined') throw new Error("Scope");
                  return stock.count();
                }
            """.trimIndent()))
            val result = request.run<Int>("Reserve stock") { count, _ -> Assessment.Supported(count) }
            assertEquals(Status.ACCEPTED, result.status)
            assertEquals(7, result.value)
            val prompt = caller.llmInvocations.last().prompt
            assertTrue("stock.count" in prompt)
            assertFalse(listOf("stock.reserve", "stock.cost", "actions.list", "agents.list").any(prompt::contains))
        }
        assertEquals(0, checks)
    }

    @Test fun `an Action declaration does not become a default for its sibling`() {
        val inspect = context(Quotes(), "inspect")
        val quote = context(Quotes(), "quote")
        inspect.expectResponse(Draft("function main(input) { return stock.count(); }"))
        assertEquals(7, inspect.codeMode().createObject<Int>("Count stock"))
        assertThrows(IllegalStateException::class.java) { quote.codeMode().createObject<Int>("Count stock") }
        assertTrue(quote.llmInvocations.isEmpty())
    }

    @Test fun `the exact Action must be uniquely registered on this process`() {
        val owner = context(Warehouse(), "inspect")
        val other = context(Quotes(), "inspect")
        val sameName = context(Warehouse(), "inspect")
        for (caller in listOf(
            caller(owner.agent.copy(actions = emptyList()), owner.operation),
            caller(owner.agent, other.operation),
            caller(owner.agent, sameName.operation),
            caller(owner.agent.copy(actions = owner.agent.actions + sameName.agent.actions), owner.operation),
        )) {
            assertThrows(IllegalArgumentException::class.java) { caller.codeMode() }
            assertThrows(IllegalArgumentException::class.java) { environment.invocation(CodeModeRequest(caller)) }
            assertTrue(caller.llmInvocations.isEmpty())
        }
    }

    @Agent(description = "Invalid empty declaration") @CodeModeScope
    class Empty {
        @Action @AchievesGoal(description = "Issue a ticket")
        fun issue(request: UserRequest) = Ticket(request.text)
    }

    @Agent(description = "Invalid unknown operation")
    class Unknown {
        @Action @CodeModeScope("stock.missing") @AchievesGoal(description = "Issue a ticket")
        fun issue(request: UserRequest) = Ticket(request.text)
    }

    @Agent(description = "Invalid read extension") @CodeModeScope("stock.count")
    class Wider {
        @Action @CodeModeScope("stock.cost") @AchievesGoal(description = "Issue a ticket")
        fun issue(request: UserRequest) = Ticket(request.text)
    }

    @Agent(description = "Invalid metadata extension") @CodeModeScope("stock.count", agents = ["support"])
    class WiderMetadata {
        @Action @CodeModeScope("stock.count", agents = ["billing"]) @AchievesGoal(description = "Issue a ticket")
        fun issue(request: UserRequest) = Ticket(request.text)
    }

    @Test fun `empty unknown and wider declarations fail before authoring`() {
        for ((bean, reason) in listOf(Empty() to "at least one", Wider() to "exceeds", WiderMetadata() to "exceeds")) {
            val error = assertThrows(IllegalArgumentException::class.java) { metadata(bean) }
            assertTrue(error.message.orEmpty().contains(reason), error.message)
        }
        val caller = context(Unknown(), "issue")
        val unknown = assertThrows(IllegalArgumentException::class.java) { caller.codeMode() }
        assertTrue(unknown.message.orEmpty().contains("stock.missing"), unknown.message)
        assertTrue(caller.llmInvocations.isEmpty())
    }
}
