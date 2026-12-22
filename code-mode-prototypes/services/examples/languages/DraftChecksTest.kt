package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Boundary
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.sandbox.spi.*
import com.embabel.agent.codemode.prototype.sandbox.worker.GraalProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.environment.TestContexts
import com.embabel.agent.codemode.prototype.services.spi.*
import com.embabel.agent.spi.codemode.CodeModeRequest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.util.concurrent.atomic.AtomicInteger

internal class CheckedStock {
    var reads = 0
    @CodeModeRead fun available(sku: String): Int {
        reads++
        require(sku == "TEA")
        return 42
    }
    fun hidden() = 43
}

internal class DraftRun(
    server: LanguageServer, provider: SandboxProvider = RhinoProvider(),
    language: ServiceLanguage = JavaScript, repairs: Int = 1,
) {
    val stock = CheckedStock()
    val starts = AtomicInteger()
    val context = TestContexts.registered()
    private val counted = object : SandboxProvider by provider {
        override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
            starts.incrementAndGet()
            return provider.start(attempt, port)
        }
    }
    private val platform = ProgrammingEnvironment(ServiceSandbox(counted), language, DraftChecks(server, repairs)) {
        ServiceCatalog.of(stock)
    }

    fun run(vararg drafts: String): Int {
        drafts.forEach { context.expectResponse(Draft(it)) }
        return platform.invocation(CodeModeRequest(context)).withServices(stock).createObject<Int>("Count TEA")
    }

    fun verifyCorrection(bad: String, fixed: String) {
        assertEquals(42, run(bad, fixed))
        assertEquals(1, starts.get())
        assertEquals(1, stock.reads)
        val prompts = context.llmInvocations.map { it.prompt }
        assertEquals(2, prompts.size)
        assertFalse(prompts.first().contains("hidden"))
        assertTrue(prompts.last().contains(bad) && prompts.last().contains("Diagnostic"))
    }
}

class DraftChecksTest {
    private val good = """function main(input) { return checkedStock.available("TEA"); }"""

    @Test fun javaScriptSyntaxAndEntryPoint() {
        DraftRun(javaScriptServer).verifyCorrection("function main(input) {", good)
        DraftRun(javaScriptServer).verifyCorrection("function other(input) {return 1}", good)
    }

    @Test fun limitAppliesBeforeTheParserInUtf8Bytes() {
        val env = ServiceEnvironment(ServiceCatalog.of(), Unit::class.java, Int::class.java)
        val server = object : LanguageServer by javaScriptServer {
            override fun prepare(source: String, schema: ServiceSchema): Preparation = error("Parser should not run")
        }
        assertInstanceOf(Preparation.Invalid::class.java, env.languageServices(server).prepare("é".repeat(8193)))
    }

    @Test fun exhaustedChecksNeverStartAnAttempt() {
        val trial = DraftRun(javaScriptServer)
        val failure = assertThrows(DraftRejectedException::class.java) { trial.run("(", "function main(") }
        assertEquals(2, failure.drafts)
        assertEquals(1, failure.diagnostic.line)
        assertEquals(0, trial.starts.get())
        assertEquals(0, trial.stock.reads)
    }

    @Test fun requiredCheckerCannotFallBackOrChangeRuntime() {
        val missing = DraftRun(NativeLanguageServer(JavaScript))
        assertThrows(IllegalStateException::class.java) { missing.run(good) }
        assertEquals(0, missing.starts.get())
        val mismatch = DraftRun(object : LanguageServer by javaScriptServer {
            override val targetLanguageId = "other/1"
        })
        assertThrows(IllegalArgumentException::class.java) { mismatch.run(good) }
        assertTrue(mismatch.context.llmInvocations.isEmpty())
        assertEquals(0, mismatch.starts.get())
        assertThrows(IllegalArgumentException::class.java) { DraftChecks(javaScriptServer, -1) }
    }

    @Test fun revokeAuthoringBeforeCorrection() {
        val prompts = AtomicInteger()
        val sandbox = ServiceSandbox(RhinoProvider(), SandboxPolicy {
            it != Boundary.AUTHOR || prompts.incrementAndGet() == 1
        })
        val context = TestContexts.registered()
        context.expectResponse(Draft("("))
        context.expectResponse(Draft(good))
        val stock = CheckedStock()
        val failure = assertThrows(CodeModeException::class.java) {
            ServicePrograms.using(context, sandbox, DraftChecks(javaScriptServer, 1))
                .withServices(stock).createObject<Int>("Count TEA")
        }
        assertEquals(Status.REFUSED, failure.outcome.status)
        assertEquals(1, context.llmInvocations.size)
        assertEquals(0, stock.reads)
    }

    @Test fun neverRepairAfterDispatch() {
        val trial = DraftRun(javaScriptServer)
        assertThrows(CodeModeException::class.java) { trial.run(good.replace("TEA", "OTHER"), good) }
        assertEquals(1, trial.context.llmInvocations.size)
        assertEquals(1, trial.starts.get())
        assertEquals(1, trial.stock.reads)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TYPESCRIPT_HOME", matches = ".+")
    fun compilerFindsBadArgumentsAndExcludedMembers() {
        val env = ServiceEnvironment(ServiceCatalog.of(CheckedStock()), Unit::class.java, Int::class.java)
        val services = env.languageServices(TypeScriptServer)
        assertEquals("checkedStock.available(sku)", services.complete("checkedStock.av").single().call)
        for ((source, code) in listOf("return checkedStock.available(3)" to "TS2345",
            "return checkedStock.hidden()" to "TS2339", "return false" to "TS2322")) {
            val failure = assertInstanceOf(Preparation.Invalid::class.java, services.prepare(source)).diagnostic
            assertEquals(1, failure.line)
            assertTrue(failure.message.contains(code), failure.message)
        }
        assertInstanceOf(Preparation.Invalid::class.java, services.prepare("let x = ;"))
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "TYPESCRIPT_HOME", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_GRAAL_HOME", matches = ".+")
    fun repairTheBodyAndExecuteEmittedJavaScriptOnce() {
        val trial = DraftRun(TypeScriptServer, GraalProvider())
        trial.verifyCorrection("return checkedStock.available(7);",
            """const sku: string = "TEA"; return checkedStock.available(sku);""")
        assertTrue("TS2345" in trial.context.llmInvocations.last().prompt)
    }
}
