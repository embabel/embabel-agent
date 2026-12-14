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
package com.embabel.agent.spi.loop

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.progressive.UnfoldingTool
import com.embabel.agent.spi.loop.support.DefaultToolLoop
import com.embabel.agent.spi.support.unwrapAs
import com.embabel.chat.Message
import com.embabel.chat.ToolResultMessage
import com.embabel.chat.UserMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.jacksonObjectMapper

/**
 * The guide tool fix for issue #2290, run through the same scenarios as
 * [UnfoldedFacadeRecallDecoratorTest], so the two fixes can be compared.
 *
 * The guide tool was added in 74491a574 and removed in b94c76df2.
 * When a facade opens, a tool with the facade's name is added next to its inner tools.
 * If the model calls the facade again, the guide answers like any other tool:
 * it lists the inner tools, their descriptions and the usage notes.
 *
 * No production code changes. One decorator adds the guide:
 *
 *     GuideToolStrategyDecorator ── wraps the injection strategy (or a chain)
 *       └─ adds a guide tool named like the facade, built as in 74491a574
 *
 * 74491a574 came before exclusive mode, so it added the guide in normal mode only.
 * Here the guide is added in both modes.
 */
class UnfoldedFacadeGuideToolTest {

    /**
     * Wraps the injection strategy. When a facade opens, it adds a guide tool.
     *
     * The inner tools are added by the real strategy, not by this decorator.
     * This decorator only adds one more tool: the guide.
     */
    class GuideToolStrategyDecorator(
        private val delegate: ToolInjectionStrategy,
    ) : ToolInjectionStrategy {

        override fun evaluate(context: ToolInjectionContext): ToolInjectionResult {
            // 1. The real strategy runs first. When a facade opens, its result
            //    removes the facade and adds the facade's inner tools.
            val result = delegate.evaluate(context)

            // 2. Did a facade just open? Yes if the tool the model just called
            //    was removed and is an UnfoldingTool.
            val facade = result.toolsToRemove
                .find { it.definition.name == context.lastToolCall.toolName }
                ?.unwrapAs<UnfoldingTool>()
            if (facade == null) return result

            // 3. Keep only the facade's own inner tools that were added.
            //    In a chain, toolsToAdd also holds tools from other strategies.
            //    A selectable facade adds only some of its inner tools.
            val innerToolNames = facade.innerTools.map { it.definition.name }.toSet()
            val addedInnerTools = result.toolsToAdd.filter { it.definition.name in innerToolNames }
            if (addedInnerTools.isEmpty()) return result

            // 4. Add the guide next to the inner tools.
            //    Nothing else in the result changes.
            return result.copy(toolsToAdd = result.toolsToAdd + guideTool(facade, addedInnerTools))
        }

        /**
         * The guide: a tool with the facade's name.
         * When the model calls it, it returns [guideText].
         * Built the same way as createGuideTool in 74491a574.
         */
        private fun guideTool(facade: UnfoldingTool, addedInnerTools: List<Tool>): Tool {
            val toolNames = addedInnerTools.map { it.definition.name }
            val text = guideText(facade, addedInnerTools)
            return Tool.of(
                name = facade.definition.name,
                description = "Call a specific tool instead: " + toolNames.joinToString(", "),
            ) { Tool.Result.text(text) }
        }

        /**
         * The text the guide returns: each added inner tool with its description,
         * then the facade's usage notes (childToolUsageNotes), if the developer set any.
         *
         * Example, for a facade created with
         * childToolUsageNotes = "Start with fusedSearch. Use textSearch for exact phrases.":
         *
         *     Use one of these tools directly:
         *     - reference_docs_fusedSearch: search
         *     - reference_docs_textSearch: search
         *
         *     Start with fusedSearch. Use textSearch for exact phrases.
         */
        private fun guideText(facade: UnfoldingTool, addedInnerTools: List<Tool>): String {
            val toolLines = addedInnerTools.map { "- ${it.definition.name}: ${it.definition.description}" }
            val notes = facade.childToolUsageNotes?.takeIf { it.isNotBlank() }
            val lines = listOf("Use one of these tools directly:") + toolLines + listOfNotNull(notes?.let { "\n$it" })
            return lines.joinToString("\n")
        }
    }

    /** Passes calls to [delegate] and records the tool names sent with each call. */
    private class ToolRecordingSender(private val delegate: MockLlmMessageSender) : LlmMessageSender {
        val toolsSent = mutableListOf<List<String>>()

        override fun call(messages: List<Message>, tools: List<Tool>): LlmMessageResponse {
            toolsSent += tools.map { it.definition.name }
            return delegate.call(messages, tools)
        }
    }

    private fun inner(name: String) = MockTool(name, "search", { Tool.Result.text("""{"hits": []}""") })

    private val innerTools = listOf(
        inner("reference_docs_fusedSearch"),
        inner("reference_docs_vectorSearch"),
        inner("reference_docs_textSearch"),
        inner("reference_docs_broadenChunk"),
    )

    private val facade = UnfoldingTool.of(
        name = "reference_docs",
        description = "Search the user's documents",
        innerTools = innerTools,
    )

    private fun run(
        sender: LlmMessageSender,
        tools: List<Tool> = listOf(facade),
        strategy: ToolInjectionStrategy = UnfoldingToolInjectionStrategy.INSTANCE,
        maxIterations: Int = 20,
    ) =
        DefaultToolLoop(
            llmMessageSender = sender,
            objectMapper = jacksonObjectMapper(),
            injectionStrategy = GuideToolStrategyDecorator(strategy),
            maxIterations = maxIterations,
            toolNotFoundPolicy = AutoCorrectionPolicy(),
        ).execute(
            initialMessages = listOf(UserMessage("What does the contract say about renewal?")),
            initialTools = tools,
            outputParser = { it },
        )

    /** The last tool result the model saw on LLM call number [callIndex]. */
    private fun lastToolResult(sender: MockLlmMessageSender, callIndex: Int): String =
        sender.historiesSent[callIndex].filterIsInstance<ToolResultMessage>().last().content

    /** The tool names listed by a guide reply, one per "- name: description" line. */
    private fun listedTools(reply: String): Set<String> =
        reply.lines().filter { it.startsWith("- ") }.map { it.removePrefix("- ").substringBefore(":") }.toSet()

    @Test
    fun `repeated facade call gets the guide listing and turn completes`() {
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("again", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("use", "reference_docs_fusedSearch", """{"query":"renewal"}"""),
                MockLlmMessageSender.textResponse("Renews annually."),
            ),
        )

        assertDoesNotThrow { run(sender) }

        // Call 2 carries the reply to "again". The guide answered, not the policy.
        val reply = lastToolResult(sender, 2)
        assertTrue("Use one of these tools directly" in reply, reply)
        assertEquals(innerTools.map { it.definition.name }.toSet(), listedTools(reply), reply)
        assertFalse("does not exist" in reply, reply)
    }

    @Test
    fun `repeated facade calls beyond DEFAULT_MAX_RETRIES do not exhaust the budget`() {
        val sender = MockLlmMessageSender(
            responses = listOf(MockLlmMessageSender.toolCallResponse("open", "reference_docs", "{}")) +
                List(AutoCorrectionPolicy.DEFAULT_MAX_RETRIES + 1) {
                    MockLlmMessageSender.toolCallResponse("again_$it", "reference_docs", "{}")
                } +
                MockLlmMessageSender.textResponse("Gave up searching."),
        )

        // Same script as the #2290 reproduction, which throws ToolNotFoundException.
        // Each call finds the guide, so no retry is counted.
        assertDoesNotThrow { run(sender) }
    }

    @Test
    fun `unknown tool name still goes through AutoCorrectionPolicy`() {
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("bad", "web_search", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )

        run(sender)

        val reply = lastToolResult(sender, 2)
        assertTrue("does not exist" in reply, reply)
    }

    @Test
    fun `exclusive mode - removed siblings get does not exist, the facade gets the guide`() {
        val exclusiveFacade = UnfoldingTool.of(
            name = "reference_docs",
            description = "Search the user's documents",
            innerTools = innerTools,
            exclusive = true,
        )
        val sibling = MockTool("calculator", "math", { Tool.Result.text("42") })
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("sibling", "calculator", "{}"),
                MockLlmMessageSender.toolCallResponse("again", "reference_docs", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )

        run(sender, tools = listOf(exclusiveFacade, sibling))

        val siblingReply = lastToolResult(sender, 2)
        assertTrue("does not exist" in siblingReply, siblingReply)

        val facadeReply = lastToolResult(sender, 3)
        assertTrue("Use one of these tools directly" in facadeReply, facadeReply)
    }

    @Test
    fun `facade whose tools a later exclusive unfold removed is a normal miss`() {
        val jira = UnfoldingTool.of(
            name = "jira",
            description = "Work with Jira issues",
            innerTools = listOf(inner("jira_get"), inner("jira_create")),
            exclusive = true,
        )
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open_docs", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("open_jira", "jira", "{}"),
                MockLlmMessageSender.toolCallResponse("again", "reference_docs", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )

        run(sender, tools = listOf(facade, jira))

        // jira's exclusive unfold removed the docs tools and the docs guide.
        val reply = lastToolResult(sender, 3)
        assertTrue("does not exist" in reply, reply)
    }

    /**
     * Nested facades.
     *
     *     atlassian               (facade)
     *      ├─ jira                (facade)
     *      │   ├─ jira_get
     *      │   └─ jira_create
     *      └─ confluence_search   (normal tool)
     *
     * The guide for `atlassian` lists `jira`, even after `jira` has opened.
     * That still works: `jira` now has its own guide.
     * The model needs one more call to reach jira_get and jira_create.
     * The registry fix lists those tools in one reply.
     */
    @Test
    fun `repeated call to outer facade lists the inner facade, whose own guide lists its tools`() {
        val jira = UnfoldingTool.of(
            name = "jira",
            description = "Work with Jira issues",
            innerTools = listOf(inner("jira_get"), inner("jira_create")),
        )
        val atlassian = UnfoldingTool.of(
            name = "atlassian",
            description = "Atlassian tools",
            innerTools = listOf(jira, inner("confluence_search")),
        )
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open_outer", "atlassian", "{}"),
                MockLlmMessageSender.toolCallResponse("open_inner", "jira", "{}"),
                MockLlmMessageSender.toolCallResponse("again_outer", "atlassian", "{}"),
                MockLlmMessageSender.toolCallResponse("again_inner", "jira", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )

        run(sender, tools = listOf(atlassian))

        val outerReply = lastToolResult(sender, 3)
        assertEquals(setOf("jira", "confluence_search"), listedTools(outerReply), outerReply)

        val innerReply = lastToolResult(sender, 4)
        assertEquals(setOf("jira_get", "jira_create"), listedTools(innerReply), innerReply)
    }

    /**
     * Outer facade that contains only another facade.
     *
     *     atlassian        (facade)
     *      └─ jira         (facade)
     *          ├─ jira_get
     *          └─ jira_create
     *
     * The guide for `atlassian` lists only `jira`. It does not fall back to "does not exist".
     */
    @Test
    fun `repeated call to outer facade that contains only an inner facade lists the inner facade`() {
        val jira = UnfoldingTool.of(
            name = "jira",
            description = "Work with Jira issues",
            innerTools = listOf(inner("jira_get"), inner("jira_create")),
        )
        val atlassian = UnfoldingTool.of(
            name = "atlassian",
            description = "Atlassian tools",
            innerTools = listOf(jira),
        )
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open_outer", "atlassian", "{}"),
                MockLlmMessageSender.toolCallResponse("open_inner", "jira", "{}"),
                MockLlmMessageSender.toolCallResponse("again", "atlassian", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )

        run(sender, tools = listOf(atlassian))

        val reply = lastToolResult(sender, 3)
        assertEquals(setOf("jira"), listedTools(reply), reply)
    }

    /**
     * The facade `search` has an inner tool that is also named `search`.
     *
     *     search          (facade)
     *      ├─ search      (inner tool, same name as the facade)
     *      └─ search_deep
     *
     * After the unfold, the inner `search` and the guide `search` are both added.
     * The model is sent two tools with the same name.
     * Many providers reject a request like that.
     * This is a gap in the loop, not in the guide:
     * see `without a guide, two new tools with the same name are also both sent`.
     */
    @Test
    fun `facade and one of its inner tools share a name - two tools with the same name are sent`() {
        val search = UnfoldingTool.of(
            name = "search",
            description = "Search tools",
            innerTools = listOf(inner("search"), inner("search_deep")),
        )
        val mock = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open", "search", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )
        val sender = ToolRecordingSender(mock)

        run(sender, tools = listOf(search))

        // Call 1 is the first call after the unfold.
        assertEquals(2, sender.toolsSent[1].count { it == "search" }, sender.toolsSent[1].toString())
    }

    /**
     * Production uses a ChainedToolInjectionStrategy.
     * Here a second strategy adds `audit_log` in the same step as the unfold.
     * The guide is built from the facade's own inner tools, so `audit_log` is not listed.
     */
    @Test
    fun `tools added by another strategy in a chain are not listed by the guide`() {
        val auditLog = inner("audit_log")
        val addsAuditLog = object : ToolInjectionStrategy {
            override fun evaluate(context: ToolInjectionContext): ToolInjectionResult =
                if (context.lastToolCall.toolName == "reference_docs") ToolInjectionResult(toolsToAdd = listOf(auditLog))
                else ToolInjectionResult.noChange()
        }
        val chain = ChainedToolInjectionStrategy(listOf(UnfoldingToolInjectionStrategy.INSTANCE, addsAuditLog))
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("again", "reference_docs", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )

        run(sender, strategy = chain)

        val reply = lastToolResult(sender, 2)
        assertEquals(innerTools.map { it.definition.name }.toSet(), listedTools(reply), reply)
    }

    /**
     * The same gap without a guide tool.
     *
     * The loop drops a new tool whose name is already in the tool list.
     * It does not check new tools against each other.
     * Here the facade has an inner tool `audit_log`, and another strategy in the chain
     * adds its own `audit_log` in the same step. Both are sent.
     */
    @Test
    fun `without a guide, two new tools with the same name are also both sent`() {
        val facadeWithAuditLog = UnfoldingTool.of(
            name = "reference_docs",
            description = "Search the user's documents",
            innerTools = listOf(inner("reference_docs_fusedSearch"), inner("audit_log")),
        )
        val addsAuditLog = object : ToolInjectionStrategy {
            override fun evaluate(context: ToolInjectionContext): ToolInjectionResult =
                if (context.lastToolCall.toolName == "reference_docs") ToolInjectionResult(toolsToAdd = listOf(inner("audit_log")))
                else ToolInjectionResult.noChange()
        }
        val mock = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open", "reference_docs", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )
        val sender = ToolRecordingSender(mock)

        DefaultToolLoop(
            llmMessageSender = sender,
            objectMapper = jacksonObjectMapper(),
            injectionStrategy = ChainedToolInjectionStrategy(listOf(UnfoldingToolInjectionStrategy.INSTANCE, addsAuditLog)),
        ).execute(
            initialMessages = listOf(UserMessage("What does the contract say about renewal?")),
            initialTools = listOf(facadeWithAuditLog),
            outputParser = { it },
        )

        // Call 1 is the first call after the unfold.
        assertEquals(2, sender.toolsSent[1].count { it == "audit_log" }, sender.toolsSent[1].toString())
    }

    // --- Differences from the registry fix ---------------------------------------

    /**
     * The guide is a real tool, so it is sent with every LLM call after the unfold.
     * The registry fix adds no tool.
     */
    @Test
    fun `guide is sent as an extra tool with every call after the unfold`() {
        val mock = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("use", "reference_docs_fusedSearch", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )
        val sender = ToolRecordingSender(mock)

        run(sender)

        assertEquals(listOf("reference_docs"), sender.toolsSent[0])
        // 4 inner tools plus the guide, on each call after the unfold.
        sender.toolsSent.drop(1).forEach { tools ->
            assertEquals(5, tools.size, tools.toString())
            assertTrue("reference_docs" in tools, tools.toString())
        }
    }

    /**
     * The guide reply has each tool's description and the facade's usage notes.
     * The registry fix lists names only.
     */
    @Test
    fun `guide reply includes tool descriptions and usage notes`() {
        val withNotes = UnfoldingTool.of(
            name = "reference_docs",
            description = "Search the user's documents",
            innerTools = innerTools,
            childToolUsageNotes = "Prefer reference_docs_fusedSearch.",
        )
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("again", "reference_docs", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )

        run(sender, tools = listOf(withNotes))

        val reply = lastToolResult(sender, 2)
        assertTrue("- reference_docs_fusedSearch: search" in reply, reply)
        assertTrue("Prefer reference_docs_fusedSearch." in reply, reply)
    }

    /**
     * A selectable facade adds only the inner tools its selector picks.
     * The guide lists only those, as createGuideTool(invokedTool, selectedTools) did in 74491a574.
     */
    @Test
    fun `selectable facade - guide lists only the selected tools`() {
        val selected = innerTools.take(2)
        val selectable = UnfoldingTool.selectable(
            name = "reference_docs",
            description = "Search the user's documents",
            innerTools = innerTools,
            inputSchema = Tool.InputSchema.empty(),
        ) { selected }
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("again", "reference_docs", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )

        run(sender, tools = listOf(selectable))

        val reply = lastToolResult(sender, 2)
        assertEquals(selected.map { it.definition.name }.toSet(), listedTools(reply), reply)
    }

    /**
     * Calling the guide over and over is never stopped early.
     * The loop runs until maxIterations. The registry fix behaves the same way.
     */
    @Test
    fun `model that keeps calling the guide runs until maxIterations`() {
        val sender = MockLlmMessageSender(
            responses = List(10) { MockLlmMessageSender.toolCallResponse("call_$it", "reference_docs", "{}") },
        )

        assertThrows<MaxIterationsExceededException> { run(sender, maxIterations = 5) }
    }
}
