/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.agent.api.tool.codemode

import com.embabel.agent.api.annotation.CodeModeFunction
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.api.common.createObject
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.fromFunction
import com.embabel.agent.api.tool.progressive.NestedTool
import com.embabel.agent.api.tool.progressive.UnfoldingTool
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.spi.codemode.CodeModeToolFactory
import com.embabel.agent.spi.loop.ToolCallResult
import com.embabel.agent.spi.loop.ToolInjectionContext
import com.embabel.agent.spi.loop.UnfoldingToolInjectionStrategy
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

// Capture the requested contributions without attempting to admit or run a program.
// Only children explicitly selected for inspection are visible outside the program.
internal class RecordingCodeModeTool private constructor(
    val contributions: List<CodeModeContext>,
    private val enumerableChildren: List<Tool>,
) : CodeModeTool {
    constructor(context: CodeModeContext) : this(listOf(context), emptyList())

    val context get() = contributions.last()
    override val innerTools: List<Tool> get() = enumerableChildren
    fun withEnumerableChildren(children: List<Tool>) = RecordingCodeModeTool(contributions, java.util.List.copyOf(children))
    override fun withContext(context: CodeModeContext) =
        RecordingCodeModeTool(contributions + context, enumerableChildren)
    override val definition = Tool.Definition("code_mode", "Registration test", Tool.InputSchema.empty())
    override fun call(input: String, context: ToolCallContext): Tool.Result = error("No program execution")
}

class CodeModeToolTest {

    data class RefundQuery(val region: String)
    data class RefundTotals(val centsByCustomer: Map<String, Long>)

    class Reports {
        fun refunds(region: String): RefundTotals {
            require(region == "west")
            return RefundTotals(mapOf("Ada" to 275L))
        }
    }

    class AnnotatedReports(private val reports: Reports) {
        // tag::refund-method[]
        @CodeModeFunction(description = "Paid-order refunds by customer, in cents", readOnly = true, maxCalls = 2)
        fun refunds(
            @CodeModeFunction.Param(description = "Sales region", name = "region") region: String,
        ): RefundTotals = reports.refunds(region)
        // end::refund-method[]
    }

    private val factory = CodeModeToolFactory(::RecordingCodeModeTool)
    private val reports = Reports()

    @Test
    fun `annotated methods keep their receiver and their own call limit`() {
        val annotatedReports = AnnotatedReports(reports)
        // tag::refund-object[]
        val codeMode = factory.create().withToolObject(annotatedReports)
        // end::refund-object[]

        val context = (codeMode as RecordingCodeModeTool).context
        assertSame(annotatedReports, context.toolObjects.single().objects.single())
        val method = AnnotatedReports::class.java.getMethod("refunds", String::class.java)
        assertEquals(2, method.getAnnotation(CodeModeFunction::class.java).maxCalls)
        assertEquals(1, context.maxCallsPerTool)
    }

    @Test
    fun `ordinary method adapts to a typed Tool with an explicit call limit`() {
        // tag::refund-tool[]
        val tool = Tool.fromFunction<RefundQuery, RefundTotals>(
            "refunds", "Paid-order refunds by customer, in cents",
        ) { query -> reports.refunds(query.region) }
        val codeMode = CodeModeTool.of(factory, innerTools = listOf(tool), maxCallsPerTool = 2)
        // end::refund-tool[]

        val context = (codeMode as RecordingCodeModeTool).context
        assertSame(tool, context.tools.single())
        assertEquals(2, context.maxCallsPerTool)
        assertEquals(
            Tool.Result.text("""{"centsByCustomer":{"Ada":275}}"""),
            context.tools.single().call("""{"region":"west"}"""),
        )
    }

    data class Report(val customer: String)

    private fun investigate(
        context: OperationContext,
        codeMode: CodeModeTool,
        customerLookup: Tool,
        policySearch: Tool,
        request: UserInput,
    ): Report {
        // tag::refund-prompt[]
        val ranking = codeMode.withTool(customerLookup, maxCalls = 3)
        return context.promptRunner()
            .withTool(ranking)
            .withTool(policySearch)
            .createObject<Report>(request.content)
        // end::refund-prompt[]
    }

    @Test
    fun `prompt sees the composite and the separate policy Tool`() {
        val context = FakeOperationContext.create()
        context.expectResponse(Report("Ada"))
        val customer = Tool.create("customerLookup", "Look up tier") { error("No lookup expected") }
        val policy = Tool.create("policySearch", "Find policy") { error("No search expected") }
        val receiver = AnnotatedReports(reports)
        val codeMode = factory.create().withToolObject(receiver)

        val report = investigate(context, codeMode, customer, policy, UserInput("Rank refunds"))

        assertEquals(Report("Ada"), report)
        val offered = context.llmInvocations.single().interaction.tools.toList()
        assertEquals(listOf("code_mode", "policySearch"), offered.map { it.definition.name })
        assertSame(policy, offered.last())
        val ranking = offered.first() as RecordingCodeModeTool
        assertSame(receiver, ranking.contributions.flatMap { it.toolObjects }.single().objects.single())
        assertSame(customer, ranking.context.tools.single())
        assertEquals(3, ranking.context.maxCallsPerTool)
    }

    @Test
    fun `host can recognize a selected read by identity and refuse a different Tool with the same name`() {
        val refunds = Tool.create("refunds", "Approved report") { error("No call expected") }
        val substitute = Tool.create("refunds", "Approved report") { error("No call expected") }
        fun isApprovedRead(candidate: Tool) = candidate === refunds
        fun selected(tool: Tool) = (factory.create().withTool(tool, 2) as RecordingCodeModeTool).context.tools.single()

        assertTrue(isApprovedRead(selected(refunds)))
        assertFalse(isApprovedRead(selected(substitute)))
    }

    @Test
    fun `both overloads preserve the registered wrapper`() {
        val tool = Tool.fromFunction<RefundQuery, RefundTotals>("refunds", "Refund totals") {
            reports.refunds(it.region)
        }.withName("regionalRefunds")
        val default = (factory.create().withTool(tool) as RecordingCodeModeTool).context
        assertSame(tool, default.tools.single())
        assertEquals(1, default.maxCallsPerTool)
        val explicit = (factory.create().withTool(tool, 2) as RecordingCodeModeTool).context
        assertSame(tool, explicit.tools.single())
    }

    @Test
    fun `scope retains the selected Tool when the original list changes`() {
        val selected = Tool.create("refunds", "Refund totals") { error("Must never run") }
        val tools = mutableListOf(selected)
        val context = CodeModeContext(tools)
        tools.clear()
        assertSame(selected, context.tools.single())
    }

    @Test
    fun `nonpositive call limits fail at configuration time`() {
        val tool = Tool.create("refunds", "Refund totals") { error("Must never run") }
        assertThrows<IllegalArgumentException> { factory.create().withTool(tool, 0) }
        assertThrows<IllegalArgumentException> { CodeModeContext(maxCallsPerTool = -1) }
    }

    @Test
    fun `of with two arguments uses one call per Tool and keeps guarded identity`() {
        val tool = Tool.create("refunds", "Refund totals") { error("Must never run") }
            .withName("regionalRefunds")
        val codeMode = CodeModeTool.of(factory, listOf(tool)) as RecordingCodeModeTool
        assertSame(tool, codeMode.context.tools.single())
        assertEquals(1, codeMode.context.maxCallsPerTool)
        assertEquals(1, codeMode.contributions.size)
    }

    @Test
    fun `of copies the supplied list`() {
        val tool = Tool.create("refunds", "Refund totals") { error("Must never run") }
        val tools = mutableListOf(tool)
        val codeMode = CodeModeTool.of(factory, tools, 3) as RecordingCodeModeTool
        tools.clear()
        assertSame(tool, codeMode.context.tools.single())
        assertEquals(3, codeMode.context.maxCallsPerTool)
    }

    @Test
    fun `of rejects nonpositive limits before the factory runs`() {
        var invoked = false
        val counting = CodeModeToolFactory { invoked = true; RecordingCodeModeTool(it) }
        val tool = Tool.create("refunds", "Refund totals") { error("Must never run") }
        assertThrows<IllegalArgumentException> { CodeModeTool.of(counting, listOf(tool), 0) }
        assertThrows<IllegalArgumentException> { CodeModeTool.of(counting, listOf(tool), -1) }
        assertFalse(invoked)
    }

    @Test
    fun `of composes with annotated objects`() {
        val tool = Tool.create("lookup", "Refund totals") { error("Must never run") }
        val receiver = AnnotatedReports(reports)
        val codeMode = CodeModeTool.of(factory, listOf(tool), 2).withToolObject(receiver) as RecordingCodeModeTool
        assertEquals(2, codeMode.contributions.size)
        assertSame(tool, codeMode.contributions.first().tools.single())
        assertSame(receiver, codeMode.contributions.last().toolObjects.single().objects.single())
    }

    @Test
    fun `innerTools defaults to empty for an opaque provider`() {
        val opaque = object : CodeModeTool {
            override fun withContext(context: CodeModeContext) = this
            override val definition = Tool.Definition("opaque", "Opaque", Tool.InputSchema.empty())
            override fun call(input: String, context: ToolCallContext): Tool.Result = error("No program execution")
        }
        val nested: NestedTool = opaque
        assertTrue(nested.innerTools.isEmpty())
        assertTrue(factory.create().innerTools.isEmpty())
    }

    @Test
    fun `explicitly enumerable children are exposed without being derived from candidates`() {
        val child = Tool.create("refunds", "Refund totals") { error("Must never run") }
        val other = Tool.create("other", "Other") { error("Must never run") }
        val codeMode = CodeModeTool.of(factory, listOf(child)) as RecordingCodeModeTool
        assertTrue(codeMode.innerTools.isEmpty())
        val source = mutableListOf(child)
        val enumerating = codeMode.withEnumerableChildren(source).withTool(other) as RecordingCodeModeTool
        source.add(other)
        assertSame(child, enumerating.innerTools.single())
    }

    @Test
    fun `injection leaves CodeModeTool unchanged but discloses UnfoldingTool children`() {
        val a = Tool.create("a", "A") { error("Must never run") }
        val b = Tool.create("b", "B") { error("Must never run") }
        val codeMode = (CodeModeTool.of(factory, listOf(a, b)) as RecordingCodeModeTool)
            .withEnumerableChildren(listOf(a, b))
        val unfolding = UnfoldingTool.of("group", "Group", listOf(a, b))
        val strategy = UnfoldingToolInjectionStrategy()

        fun evaluate(tool: Tool) = strategy.evaluate(
            ToolInjectionContext(
                conversationHistory = emptyList(),
                currentTools = listOf(tool),
                lastToolCall = ToolCallResult(tool.definition.name, "{}", "ok", null),
                iterationCount = 1,
            )
        )

        val codeModeResult = evaluate(codeMode)
        assertTrue(codeModeResult.toolsToAdd.isEmpty())
        assertTrue(codeModeResult.toolsToRemove.isEmpty())

        val unfoldingResult = evaluate(unfolding)
        assertTrue(unfoldingResult.toolsToAdd.containsAll(listOf(a, b)))
        assertEquals(listOf(unfolding), unfoldingResult.toolsToRemove)
    }
}
