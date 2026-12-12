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
import com.embabel.chat.ToolResultMessage
import com.embabel.chat.UserMessage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.concurrent.ConcurrentHashMap

/**
 * Prototype of the fix for issue #2290.
 *
 * The problem: once an [UnfoldingTool] unfolds, its facade is gone.
 * If the model calls the facade again, it gets "does not exist".
 * Enough repeats use up the retries, and the turn fails.
 *
 * The fix tried here: remember which facades have opened.
 * When the model calls one again, reply "already open" and list its tools.
 * This reply does not count as a retry.
 *
 * No production code changes. Two decorators wrap existing parts:
 *
 *     UnfoldedFacadeRegistry (one per run)
 *       ├─ written by UnfoldRecordingStrategyDecorator ── wraps the injection strategy (or a chain)
 *       └─ read by    UnfoldedFacadePolicyDecorator     ── wraps AutoCorrectionPolicy
 *
 * The failing case is reproduced in the issue (UnfoldedFacadeRecallTest).
 */
class UnfoldedFacadeRecallDecoratorTest {

    /**
     * Remembers which facades have opened in one loop run.
     *
     * Key: the facade name. Value: the names of the tools it opened.
     * Create one per run. Do not share it between runs.
     */
    class UnfoldedFacadeRegistry {
        private val unfolded = ConcurrentHashMap<String, List<String>>()

        /** Remember that [facade] opened and showed [innerToolNames]. */
        fun record(facade: String, innerToolNames: List<String>) {
            unfolded[facade] = innerToolNames
        }

        /** Tools that [facade] opened, or null if it has not opened in this run. */
        operator fun get(facade: String): List<String>? = unfolded[facade]
    }

    /**
     * Wraps the injection strategy and records each facade that opens.
     *
     * It calls the real strategy first and returns its result unchanged.
     * It only reads the result to spot an unfold.
     */
    class UnfoldRecordingStrategyDecorator(
        private val delegate: ToolInjectionStrategy,
        private val registry: UnfoldedFacadeRegistry,
    ) : ToolInjectionStrategy {

        override fun evaluate(context: ToolInjectionContext): ToolInjectionResult {
            val result = delegate.evaluate(context)
            // Removal tells us a facade opened. When a facade opens, the strategy
            // removes the tool the model just called and adds its inner tools.
            // Match on the called tool's name: in exclusive mode every other tool
            // is removed too, and those are not facades.
            // Check it is a real UnfoldingTool, so other strategies that swap
            // tools are not mistaken for an unfold.
            val facade = result.toolsToRemove.find {
                it.definition.name == context.lastToolCall.toolName &&
                    it.unwrapAs<UnfoldingTool>() != null
            }
            if (facade != null && result.toolsToAdd.isNotEmpty()) {
                // In a ChainedToolInjectionStrategy, toolsToAdd holds additions from every
                // strategy in the chain. Keep only the facade's own inner tools.
                val ownToolNames = facade.unwrapAs<UnfoldingTool>()!!.innerTools.map { it.definition.name }.toSet()
                val added = result.toolsToAdd.map { it.definition.name }.filter { it in ownToolNames }
                if (added.isNotEmpty()) registry.record(facade.definition.name, added)
            }
            return result
        }
    }

    /**
     * Wraps the tool-not-found policy and answers repeated facade calls.
     *
     * If the missing name is a facade that already opened, it replies
     * "already open" with its tools. It does not call the real policy,
     * so no retry is counted. Any other missing name goes to the real policy.
     *
     * The list only shows tools the model can call right now.
     * If an inner tool is a facade that has also opened, its own tools are listed instead.
     * If none are left, the facade is treated as a normal miss.
     * This happens when a later exclusive unfold removed them.
     */
    class UnfoldedFacadePolicyDecorator(
        private val delegate: ToolNotFoundPolicy,
        private val registry: UnfoldedFacadeRegistry,
    ) : ToolNotFoundPolicy {

        override fun handle(requestedName: String, availableTools: List<Tool>): ToolNotFoundAction {
            if (registry[requestedName] == null) return delegate.handle(requestedName, availableTools)
            val availableNow = availableTools.map { it.definition.name }.toSet()
            val callable = callableTools(requestedName, availableNow)
            // Its tools are gone, so "already open" would be wrong.
            if (callable.isEmpty()) return delegate.handle(requestedName, availableTools)
            return ToolNotFoundAction.FeedbackToModel(
                "'$requestedName' is already open. Call one of: $callable"
            )
        }

        override fun onToolFound() = delegate.onToolFound()

        /**
         * Tools of [facade] the model can call now, without duplicates.
         * An inner facade that has opened is replaced by its own tools.
         * [visited] stops endless loops: a facade and one of its inner tools can share a name.
         */
        private fun callableTools(
            facade: String,
            availableNow: Set<String>,
            visited: MutableSet<String> = mutableSetOf(),
        ): List<String> {
            if (!visited.add(facade)) return emptyList()
            return registry[facade].orEmpty().flatMap { inner ->
                if (registry[inner] != null) callableTools(inner, availableNow, visited)
                else listOfNotNull(inner.takeIf { it in availableNow })
            }.distinct()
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

    /** A loop with a fresh registry and fresh decorators, as one run would have. */
    private fun loopWithDecorators(sender: MockLlmMessageSender, strategy: ToolInjectionStrategy): DefaultToolLoop {
        val registry = UnfoldedFacadeRegistry()
        return DefaultToolLoop(
            llmMessageSender = sender,
            objectMapper = jacksonObjectMapper(),
            injectionStrategy = UnfoldRecordingStrategyDecorator(strategy, registry),
            toolNotFoundPolicy = UnfoldedFacadePolicyDecorator(AutoCorrectionPolicy(), registry),
        )
    }

    private fun run(
        sender: MockLlmMessageSender,
        tools: List<Tool> = listOf(facade),
        strategy: ToolInjectionStrategy = UnfoldingToolInjectionStrategy.INSTANCE,
    ) =
        loopWithDecorators(sender, strategy).execute(
            initialMessages = listOf(UserMessage("What does the contract say about renewal?")),
            initialTools = tools,
            outputParser = { it },
        )

    /** The last tool result the model saw on LLM call number [callIndex]. */
    private fun lastToolResult(sender: MockLlmMessageSender, callIndex: Int): String =
        sender.historiesSent[callIndex].filterIsInstance<ToolResultMessage>().last().content

    @Test
    fun `repeated facade call gets already-open listing and turn completes`() {
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("again", "reference_docs", "{}"),
                MockLlmMessageSender.toolCallResponse("use", "reference_docs_fusedSearch", """{"query":"renewal"}"""),
                MockLlmMessageSender.textResponse("Renews annually."),
            ),
        )

        assertDoesNotThrow { run(sender) }

        // Call 2 carries the reply to "again".
        val feedback = lastToolResult(sender, 2)
        assertTrue("already open" in feedback, feedback)
        assertTrue("reference_docs_fusedSearch" in feedback, feedback)
        assertFalse("does not exist" in feedback, feedback)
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

        val feedback = lastToolResult(sender, 2)
        assertTrue("does not exist" in feedback, feedback)
        assertFalse("already open" in feedback, feedback)
    }

    @Test
    fun `exclusive mode records only the facade, not removed siblings`() {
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

        // The sibling was removed but never opened, so it gets the normal reply.
        val siblingFeedback = lastToolResult(sender, 2)
        assertTrue("does not exist" in siblingFeedback, siblingFeedback)
        assertFalse("already open" in siblingFeedback, siblingFeedback)

        // The facade is still known as open.
        val facadeFeedback = lastToolResult(sender, 3)
        assertTrue("already open" in facadeFeedback, facadeFeedback)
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

        // jira's exclusive unfold removed the docs tools. Don't claim docs is open.
        val feedback = lastToolResult(sender, 3)
        assertTrue("does not exist" in feedback, feedback)
        assertFalse("already open" in feedback, feedback)
    }

    /**
     * Nested facades: one facade inside another.
     *
     *     atlassian               (facade)
     *      ├─ jira                (facade)
     *      │   ├─ jira_get
     *      │   └─ jira_create
     *      └─ confluence_search   (normal tool)
     *
     * The model calls `atlassian`. The tool list becomes [jira, confluence_search].
     * Then it calls `jira`. The tool list becomes [confluence_search, jira_get, jira_create].
     * Then it calls `atlassian` again.
     *
     * The reply must list jira_get, jira_create and confluence_search.
     * It must not list `jira`, because `jira` is no longer in the tool list.
     * Its own tools are listed in its place. This works at any depth.
     */
    @Test
    fun `repeated call to outer facade lists the tools of an inner facade that was opened`() {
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
                MockLlmMessageSender.toolCallResponse("again", "atlassian", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )

        run(sender, tools = listOf(atlassian))

        // jira was replaced by its tools, so list those instead of jira itself.
        val feedback = lastToolResult(sender, 3)
        assertTrue("already open" in feedback, feedback)
        assertEquals(setOf("jira_get", "jira_create", "confluence_search"), listedTools(feedback), feedback)
    }

    /**
     * Outer facade that contains only another facade.
     *
     *     atlassian        (facade)
     *      └─ jira         (facade)
     *          ├─ jira_get
     *          └─ jira_create
     *
     * After both open, `jira` is gone from the tool list.
     * A repeated call to `atlassian` must list jira_get and jira_create.
     * It must not fall back to "does not exist".
     */
    @Test
    fun `repeated call to outer facade that contains only an inner facade lists the inner tools`() {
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

        val feedback = lastToolResult(sender, 3)
        assertTrue("already open" in feedback, feedback)
        assertEquals(setOf("jira_get", "jira_create"), listedTools(feedback), feedback)
    }

    /**
     * The facade `search` has an inner tool that is also named `search`.
     *
     *     search          (facade)
     *      ├─ search      (inner tool, same name as the facade)
     *      └─ search_deep
     *
     * The model opens the facade `search`. Then it opens `lock`, an exclusive facade.
     * `lock` removes every other tool. Then the model calls `search` again.
     *
     * To list what `search` opened, the lookup reads the inner tools of `search`.
     * One of them is named `search`, so the lookup starts over with `search`.
     * Without the visited check this never ends (StackOverflowError).
     * With the check, nothing is callable, so the reply is the normal "does not exist".
     */
    @Test
    fun `facade and one of its inner tools share a name - no endless loop`() {
        val search = UnfoldingTool.of(
            name = "search",
            description = "Search tools",
            innerTools = listOf(inner("search"), inner("search_deep")),
        )
        val lock = UnfoldingTool.of(
            name = "lock",
            description = "Lock the session",
            innerTools = listOf(inner("lock_confirm")),
            exclusive = true,
        )
        val sender = MockLlmMessageSender(
            responses = listOf(
                MockLlmMessageSender.toolCallResponse("open_search", "search", "{}"),
                MockLlmMessageSender.toolCallResponse("open_lock", "lock", "{}"),
                MockLlmMessageSender.toolCallResponse("again", "search", "{}"),
                MockLlmMessageSender.textResponse("ok"),
            ),
        )

        assertDoesNotThrow { run(sender, tools = listOf(search, lock)) }

        val feedback = lastToolResult(sender, 3)
        assertTrue("does not exist" in feedback, feedback)
        assertFalse("already open" in feedback, feedback)
    }

    /**
     * Production uses a ChainedToolInjectionStrategy. Its result merges the
     * additions of every strategy in the chain.
     *
     * Here a second strategy adds `audit_log` in the same step as the unfold.
     * `audit_log` is not one of the facade's tools, so it must not be listed
     * when the model calls the facade again.
     */
    @Test
    fun `tools added by another strategy in a chain are not recorded as facade tools`() {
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

        val feedback = lastToolResult(sender, 2)
        assertTrue("already open" in feedback, feedback)
        assertEquals(innerTools.map { it.definition.name }.toSet(), listedTools(feedback), feedback)
    }

    /** The tool names listed after "Call one of:" in an "already open" reply. */
    private fun listedTools(feedback: String): Set<String> =
        feedback.substringAfter("Call one of: [").substringBefore("]").split(", ").toSet()
}
