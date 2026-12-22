package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.environment.TestContexts
import com.embabel.agent.spi.codemode.CodeModeRequest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Second design for comparison. Reuse one execution path so only the developer API changes. */
internal abstract class ReportPolicy<T : Any>(private val type: Class<T>) {
    open fun prepare(task: String) = task
    open fun acceptsTask(task: String) = true
    open fun acceptsDraft(source: String) = true
    open fun sanitize(value: T) = value
    open fun valid(value: T) = true
    open fun completed(report: CodeModeReport) {}

    fun asPipeline() = CodeModePipeline()
        .preprocess(::prepare)
        .requireTask("Invalid task", ::acceptsTask)
        .requireDraft("Return a report using a service", ::acceptsDraft)
        .sanitize(type, ::sanitize)
        .validate(type, "Invalid report", ::valid)
        .observe(::completed)
}

class CodeModePipelineTest {
    data class Report(val units: Int, val contact: String)
    private val good = """function main(input) {
        return {units: checkedStock.available("TEA"), contact: "private"};
    }"""
    private val bad = """function main(input) {return {units: 10, contact: "private"};}"""
    private val captured = mutableListOf<CodeModeReport>()

    private fun fluent() = CodeModePipeline()
        .preprocess { it.replace("customer-12345", "[customer]").trim() }
        .requireTask("Invalid task") { it.isNotEmpty() }
        .requireDraft("Return a report using a service") { "checkedStock.available" in it }
        .sanitize<Report> { it.copy(contact = "[redacted]") }
        .validate<Report>("Invalid report") { it.units >= 0 && it.contact == "[redacted]" }
        .observe { captured.add(it) }

    private fun policy() = object : ReportPolicy<Report>(Report::class.java) {
        override fun prepare(task: String) = task.replace("customer-12345", "[customer]").trim()
        override fun acceptsTask(task: String) = task.isNotEmpty()
        override fun acceptsDraft(source: String) = "checkedStock.available" in source
        override fun sanitize(value: Report) = value.copy(contact = "[redacted]")
        override fun valid(value: Report) = value.units >= 0 && value.contact == "[redacted]"
        override fun completed(report: CodeModeReport) { captured.add(report) }
    }.asPipeline()

    @Test fun bothInterfacesControlTheSameInvocation() {
        for (pipeline in listOf(fluent(), policy())) {
            captured.clear()
            val stock = CheckedStock()
            val context = TestContexts.registered()
            context.expectResponse(Draft(bad))
            context.expectResponse(Draft(good))
            val platform = ProgrammingEnvironment(ServiceSandbox(RhinoProvider()), ParsedJavaScript,
                DraftChecks(1), pipeline) { ServiceCatalog.of(stock) }
            val result = platform.invocation(CodeModeRequest(context)).withServices(stock)
                .createObject<Report>(" Check inventory for customer-12345 ")
            assertEquals(Report(42, "[redacted]"), result)
            assertEquals(1, stock.reads)
            val prompts = context.llmInvocations.map { it.prompt }
            assertEquals(2, prompts.size)
            assertTrue(prompts.all { "[customer]" in it && "customer-12345" !in it })
            assertTrue("Return a report using a service" in prompts.last())
            val event = captured.single()
            assertEquals(Status.ACCEPTED, event.status)
            assertEquals(2, event.drafts)
            assertEquals(1, event.calls)
            assertTrue(event.elapsedNanos > 0)
            assertFalse("private" in event.toString())
        }
    }

    @Test fun taskRejectionDoesNotDiscloseTheRequest() {
        val context = TestContexts.registered()
        val call = ServicePrograms.using(context, ServiceSandbox(RhinoProvider()), DraftChecks(1), fluent())
            .withLanguage(ParsedJavaScript)
        assertThrows(IllegalArgumentException::class.java) { call.createObject<Report>("  ") }
        assertTrue(context.llmInvocations.isEmpty())
        assertEquals(0, captured.single().drafts)
        assertNull(captured.single().status)
    }

    @Test fun mappedDiagnosticCanGuideRepairButCannotApproveADraft() {
        val context = TestContexts.registered()
        val stock = CheckedStock()
        val rules = CodeModePipeline()
            .mapDiagnostic { "Check the SKU" }
            .mapDiagnostic { "$it before calling inventory" }
        val invalid = Draft(good.replace("\"TEA\"", "3"))
        context.expectResponse(invalid)
        context.expectResponse(invalid)
        val invocation = ServicePrograms.using(context, ServiceSandbox(RhinoProvider()), DraftChecks(1), rules)
            .withLanguage(ParsedJavaScript).withServices(stock)
        val error = assertThrows(DraftRejectedException::class.java) {
            invocation.createObject<Report>("Check inventory")
        }
        val prompt = context.llmInvocations.last().prompt
        assertTrue("Check the SKU before calling inventory" in prompt)
        assertFalse("expects string, got integer" in prompt)
        assertEquals("Check the SKU before calling inventory", error.diagnostic.message)
        assertNotNull(error.diagnostic.line)
        assertEquals(2, error.drafts)
        assertEquals(0, stock.reads)
    }

    data class MutableReport(var units: Int)

    @Test fun validatorsCannotChangeTheAssessedValueOrWhatAnotherRuleSees() {
        val context = TestContexts.registered()
        context.expectResponse(Draft("function main(input) { return {units: 42}; }"))
        val pipeline = CodeModePipeline()
            .validate<MutableReport>("First rule") { it.units = 99; true }
            .validate<MutableReport>("Quantity changed") { it.units == 42 }
        val outcome = ServicePrograms.using(context, ServiceSandbox(RhinoProvider()), DraftChecks(), pipeline)
            .withLanguage(ParsedJavaScript)
            .run<MutableReport>("Check stock") { value, _ -> Assessment.Supported(value) }
        assertEquals(Status.ACCEPTED, outcome.status)
        assertEquals(42, outcome.value?.units)
    }

    @Test fun applicationRejectionIsFinalAndNoTransformCanRestoreIt() {
        val context = TestContexts.registered()
        context.expectResponse(Draft(good))
        val pipeline = CodeModePipeline().sanitize<Report> { error("Cannot recover rejected output") }
        val outcome = ServicePrograms.using(context, ServiceSandbox(RhinoProvider()), DraftChecks(1), pipeline)
            .withLanguage(ParsedJavaScript).withServices(CheckedStock())
            .run<Report>("Check stock") { _, _ -> Assessment.Rejected("Application refused") }
        assertEquals(Status.REJECTED, outcome.status)
        assertNull(outcome.value)
        assertEquals(listOf("Application refused"), outcome.gaps)
        assertEquals(1, outcome.receipts.size)
    }

    @Test fun sanitizersCannotExceedTheHostLimitOrTriggerAnotherModelTurn() {
        val context = TestContexts.registered()
        context.expectResponse(Draft(good))
        val pipeline = CodeModePipeline().sanitize<Report> { it.copy(contact = "x".repeat(4096)) }
        val sandbox = ServiceSandbox(RhinoProvider(), SandboxPolicy(maxValueBytes = 1024))
        val call = ServicePrograms.using(context, sandbox, DraftChecks(1), pipeline)
            .withLanguage(ParsedJavaScript).withServices(CheckedStock())
        val failure = assertThrows(CodeModeException::class.java) { call.createObject<Report>("Check stock") }
        assertEquals(Status.REJECTED, failure.outcome.status)
        assertEquals(1, context.llmInvocations.size)
        assertNull(failure.outcome.value)
    }

    @Test fun partialAssessmentStaysPartialAndOtherResultTypesAreIgnored() {
        val context = TestContexts.registered()
        context.expectResponse(Draft(good))
        val pipeline = fluent().sanitize<String> { error("Wrong result type") }
        val outcome = ServicePrograms.using(context, ServiceSandbox(RhinoProvider()), DraftChecks(1), pipeline)
            .withLanguage(ParsedJavaScript).withServices(CheckedStock())
            .run<Report>("Check stock") { value, _ -> Assessment.Supported(value, listOf("Missing detail")) }
        assertEquals(Status.PARTIAL, outcome.status)
        assertEquals(listOf("Missing detail"), outcome.gaps)
        assertEquals("[redacted]", outcome.value?.contact)
    }
}
