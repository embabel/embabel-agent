package com.embabel.agent.codemode.prototype.f.examples

import com.embabel.agent.codemode.prototype.f.api.CodeMode
import com.embabel.agent.codemode.prototype.f.api.Control
import com.embabel.agent.codemode.prototype.f.api.Disposition
import com.embabel.agent.codemode.prototype.f.api.Draft
import com.embabel.agent.codemode.prototype.f.api.Program
import com.embabel.agent.codemode.prototype.f.api.Sandbox
import com.embabel.agent.codemode.prototype.f.api.Status
import com.embabel.agent.codemode.prototype.f.mock.LoggingProvider
import com.embabel.agent.codemode.prototype.f.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.f.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.codemode.prototype.usecases.RecordVault
import com.embabel.agent.codemode.prototype.usecases.TripRequest
import com.embabel.agent.core.ToolGroupRequirement
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

class CodeModeUseCasesTest {
    private val ghent = TripRequest("Ghent", LocalDate.of(2027, 3, 14), listOf("tea", "books", "gardens"), 5)
    private val antwerp = TripRequest("Antwerp", LocalDate.of(2027, 4, 2), listOf("books", "gardens"), 2)
    private val ranking = Contracts.ranking()
    private val instruction = "Rank only quiet places, nearest first."
    private val context = FakeOperationContext.create()

    @Test
    fun `A - the host reconstructs each place and its evidence from released rows`() {
        val log = FlowLog("F.typed-sandbox/use-case-A")
        context.expectResponse(Draft(Scripts.RANKING))
        val codeMode = CodeMode(context, Sandbox(RhinoProvider(), log), log)
        val result = codeMode.generateAndRun(ranking, instruction, ghent)

        assertEquals(Status.PARTIAL, result.status)
        assertEquals(listOf("3 of 5 places supported"), result.gaps)
        val places = result.value!!.places
        assertEquals(listOf("ghent-1", "ghent-2", "ghent-4"), places.map { it.placeId })
        assertEquals(listOf("search:books", "ambience:model"), places[1].evidence)
        assertEquals(4, result.receipts.count { it.disposition == Disposition.RELEASED })
        assertEquals(1, context.llmInvocations.size)
        log.publish()
    }

    @Test
    fun `B - retained source runs with fresh input and authority and no author`() {
        val log = FlowLog("F.typed-sandbox/use-case-B")
        context.expectResponse(Draft(Scripts.RANKING))
        val sandbox = Sandbox(RhinoProvider(), log)
        val codeMode = CodeMode(context, sandbox, log)
        val first = codeMode.generateAndRun(ranking, instruction, ghent)
        val saved = requireNotNull(first.program)
        val again = sandbox.run(ranking, saved, antwerp)
        assertEquals(Status.ACCEPTED, again.status)
        assertEquals(listOf("antwerp-1", "antwerp-3"), again.value!!.places.map { it.placeId })
        assertEquals(2, again.receipts.size)
        val incompatible = sandbox.run(ranking.without("model.classifyAmbience"), saved, antwerp)
        assertEquals(Status.REFUSED, incompatible.status)
        assertTrue(incompatible.receipts.isEmpty())
        assertEquals(2, log.count("Sandbox.start"))
        assertEquals(1, context.llmInvocations.size)
        log.publish()
    }

    @Test
    fun `C - a normal no-value return cannot conceal a withheld scoped read`() {
        val log = FlowLog("F.typed-sandbox/use-case-C")
        val sandbox = Sandbox(RhinoProvider(), log)
        val access = Contracts.access(RecordVault(setOf("rec-2")))
        val check = Program.supplied(access, Scripts.ACCESS)
        val report = sandbox.run(access, check, listOf("rec-1", "rec-2"))
        assertEquals(Status.PARTIAL, report.status)
        assertEquals(listOf("rec-2"), report.value!!.notChecked)
        assertEquals(listOf(Disposition.RELEASED, Disposition.WITHHELD), report.receipts.map { it.disposition })
        assertEquals(0, context.llmInvocations.size)
        log.publish()
    }

    @Test
    fun `the same artifact sees a revoked grant immediately`() {
        val sandbox = Sandbox(RhinoProvider())
        val access = Contracts.access()
        val program = Program.supplied(access, Scripts.ACCESS)
        val refs = listOf("rec-1", "rec-2")
        assertEquals(Status.ACCEPTED, sandbox.run(access, program, refs).status)
        val restricted = Contracts.access(RecordVault(setOf("rec-2")))
        val again = sandbox.run(restricted, program, refs)
        assertEquals(Status.PARTIAL, again.status)
        assertEquals(listOf("rec-1"), again.value!!.checked)
        assertEquals(listOf("rec-2"), again.value!!.notChecked)
    }

    @Test
    fun `exhausted call budget is enforced even when the program ignores the refusal`() {
        val access = Contracts.access()
        val result = Sandbox(RhinoProvider()).run(
            access, Program.supplied(access, Scripts.ACCESS), listOf("rec-1", "rec-2", "rec-3")
        )
        assertEquals(Status.REJECTED, result.status)
        assertEquals(listOf(Disposition.RELEASED, Disposition.RELEASED, Disposition.DENIED),
            result.receipts.map { it.disposition })
    }

    @Test
    fun `D - new weights reuse source and a new formula needs new source`() {
        val log = FlowLog("F.typed-sandbox/use-case-D")
        val sandbox = Sandbox(RhinoProvider(), log)
        val codeMode = CodeMode(context, sandbox, log)
        val scoring = Contracts.scoring()
        val input = Scoring.sample()
        val refused = codeMode.generateAndRun(scoring.requiring(Control.NO_NETWORK), "Score", input)
        assertEquals(Status.REFUSED, refused.status)
        assertEquals(0, context.llmInvocations.size)
        assertEquals(0, log.count("Sandbox.start"))

        context.expectResponse(Draft(Scripts.SCORING))
        val result = codeMode.generateAndRun(scoring, "Score by walk time and price.", input)
        assertEquals(Status.ACCEPTED, result.status)
        assertEquals(listOf(listOf("a", "b")), result.value!!.ties)
        assertTrue(result.receipts.isEmpty())
        val adjusted = sandbox.run(scoring, result.program!!, input.copy(walk = 1.0))
        assertTrue(adjusted.value!!.ties.isEmpty())
        assertEquals(1, context.llmInvocations.size)
        context.expectResponse(Draft(Scripts.SCORING.replace("r.price * input.price", "r.price * input.price * 2")))
        val revised = codeMode.generateAndRun(scoring, "Double the price component.", input)
        assertEquals(2, context.llmInvocations.size)
        assertNotEquals(result.program.digest, revised.program!!.digest)
        assertNotEquals(result.value!!.scores, revised.value!!.scores)
        log.publish()
    }

    @Test
    fun `coverage counts the requested categories even when enough places were found`() {
        val log = FlowLog("F.typed-sandbox/missing-search")
        val source = Scripts.RANKING.replace("input.interests.length", "2")
        val result = Sandbox(RhinoProvider(), log).run(
            ranking, Program.supplied(ranking, source), antwerp.copy(interests = antwerp.interests + "tea")
        )
        assertEquals(2, result.value!!.places.size)
        assertEquals(Status.PARTIAL, result.status)
        assertEquals(listOf("missing search: tea"), result.gaps)
        log.publish()
    }

    @Test
    fun `the program cannot supply its own city, labels or citations`() {
        val log = FlowLog("F.typed-sandbox/rejected")
        val sandbox = Sandbox(RhinoProvider(), log)
        fun run(body: String) = sandbox.run(ranking, Program.supplied(ranking, "function main(input, host) { $body }"), antwerp)
        val scope = run("""host.call("places.search", {category:"books",city:"Ghent"}); return {refs:[]};""")
        assertEquals(Disposition.DENIED, scope.receipts.single().disposition)
        assertEquals(Status.REJECTED, scope.status)
        val label = run("""host.call("model.classifyAmbience", {refs:["invented"]}); return {refs:[]};""")
        assertEquals(Disposition.DENIED, label.receipts.single().disposition)
        assertEquals(Status.REJECTED, run("""return {refs:["invented"]};""").status)
        assertEquals(Status.REJECTED, run("""return {refs:[], evidence:["fake"]};""").status)
        log.publish()
    }

    @Test
    fun `a supported but incorrectly ranked selection is rejected`() {
        val sandbox = Sandbox(RhinoProvider())
        val descending = Scripts.RANKING.replace("a.metres - b.metres", "b.metres - a.metres")
        val program = Program.supplied(ranking, descending)
        assertEquals(Status.REJECTED, sandbox.run(ranking, program, antwerp).status)
        assertEquals(Status.REJECTED, sandbox.run(ranking, program, antwerp.copy(maxPlaces = 1)).status)
    }

    @Test
    fun `missing labels leave a gap even when there are enough known results`() {
        val source = Scripts.RANKING.replace("if (unknown.length)", "if (false)")
        val outcome = Sandbox(RhinoProvider()).run(ranking, Program.supplied(ranking, source), ghent.copy(maxPlaces = 1))
        assertEquals(Status.PARTIAL, outcome.status)
        assertEquals(listOf("2 places without an ambience label"), outcome.gaps)
    }

    @Test
    fun `an Action with inherited tools cannot author a program`() {
        val withTools = FakeOperationContext.create(toolGroups = setOf(ToolGroupRequirement("travel")))
        val author = CodeMode(withTools, Sandbox(RhinoProvider()))
        assertThrows(IllegalArgumentException::class.java) { author.generateAndRun(ranking, instruction, ghent) }
        assertTrue(withTools.llmInvocations.isEmpty())
    }

    @Test
    fun `lost worker stays indeterminate and never triggers another generation`() {
        val log = FlowLog("F.typed-sandbox/lost-worker")
        val provider = LoggingProvider(log, AttemptEnd.Lost)
        context.expectResponse(Draft(Scripts.RANKING))
        val result = CodeMode(context, Sandbox(provider, log), log)
            .generateAndRun(ranking, instruction, ghent)
        assertEquals(Status.INDETERMINATE, result.status)
        assertEquals(1, log.count("Sandbox.start"))
        assertEquals(1, context.llmInvocations.size)
        log.publish()
    }
}
