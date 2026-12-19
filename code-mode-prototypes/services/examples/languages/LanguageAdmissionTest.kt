package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.spi.JavaScript
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import com.embabel.agent.codemode.prototype.services.environment.TestContexts
import com.embabel.agent.spi.codemode.CodeModeRequest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LanguageAdmissionTest {
    private val context = TestContexts.registered()
    private val sandbox = ServiceSandbox(RhinoProvider())
    private val different = object : ServiceLanguage by JavaScript {
        override val id = "another-abi/1"
    }

    class Stock {
        @CodeModeRead fun count() = 4
        @CodeModeWrite fun reset(): Int = error("No access")
    }

    @Test fun `neither selection nor a write grant can silently change the requested language`() {
        val run = ServicePrograms.using(context, sandbox).withLanguage(different)
            .withServices(Stock()).allowWrite(Stock::reset) { true }
        val result = run.run<Int>("Count") { count, _ -> Assessment.Supported(count) }
        assertEquals(Status.REFUSED, result.status)
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `the provider must support the default language of the registered environment`() {
        val stock = Stock()
        val env = ProgrammingEnvironment(sandbox, different) { ServiceCatalog.of(stock) }
        val rejected = assertThrows(CodeModeException::class.java) {
            env.invocation(CodeModeRequest(context)).withServices(stock).createObject<Int>("Count")
        }
        assertEquals(Status.REFUSED, rejected.outcome.status)
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `a program cannot cross language boundaries even if the source is identical`() {
        val env = ServiceEnvironment(ServiceCatalog.of(), Unit::class.java, Int::class.java)
        val source = "function main(input) { return 1; }"
        val original = env.program(source)
        val alternate = env.withLanguage(different).program(source)
        assertNotEquals(original.digest, alternate.digest)
        assertEquals(Status.REFUSED, sandbox.run(env, alternate, Unit).status)
        assertEquals(Status.REFUSED, sandbox.run(env.withLanguage(different), alternate, Unit).status)
        assertEquals(1, sandbox.run(env, original, Unit).value)
    }

    @Test fun `supplied source cannot bypass the renewal worker shape check`() {
        val profile = object : RenewalLanguage() {
            override val id = "renewal-test/1"
            override fun instructions(functions: List<ServiceFunction>, input: String, result: String) = "Unused"
        }
        val env = ServiceEnvironment(ServiceCatalog.of(Stock()), Unit::class.java, Int::class.java)
        assertThrows(IllegalArgumentException::class.java) { env.withLanguage(profile).program("x") }
        assertThrows(IllegalArgumentException::class.java) {
            sandbox.run(env.withLanguage(profile), env.program("x"), Unit)
        }
    }
}
