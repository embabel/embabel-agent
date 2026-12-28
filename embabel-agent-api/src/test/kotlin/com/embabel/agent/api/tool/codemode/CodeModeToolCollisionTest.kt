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

import com.embabel.agent.api.common.SupplierActionContext
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.core.ProcessContext
import com.embabel.agent.core.ToolGroup
import com.embabel.agent.core.ToolGroupMetadata
import com.embabel.agent.core.ToolGroupRequirement
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.spi.codemode.CodeModeToolFactory
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.loop.MockLlmMessageSender
import com.embabel.agent.spi.loop.ToolCallResult
import com.embabel.agent.spi.loop.ToolInjectionContext
import com.embabel.agent.spi.loop.ToolInjectionStrategy
import com.embabel.agent.spi.loop.support.DefaultToolLoop
import com.embabel.agent.spi.support.RegistryToolGroupResolver
import com.embabel.agent.test.unit.FakeAction
import com.embabel.chat.ToolResultMessage
import com.embabel.chat.UserMessage
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

class CodeModeToolCollisionTest {

    private val calls = mutableListOf<String>()

    private fun refunds(source: String) = Tool.create("refunds", "Get refunds") {
        calls += source
        Tool.Result.text(source)
    }

    private val child = refunds("program")

    // Stand in for a host running a one-operation program against the supplied instance.
    private val factory = CodeModeToolFactory { selection ->
        object : CodeModeTool by RecordingCodeModeTool(selection) {
            override fun call(input: String) = call(input, ToolCallContext.EMPTY)
            override fun call(input: String, context: ToolCallContext): Tool.Result =
                selection.tools.single().call(input, context)
        }
    }
    private val codeMode = CodeModeTool.of(factory, listOf(child))

    @Test
    fun `direct and program calls reach different refunds tools`() {
        val direct = refunds("direct")
        val tools = resolvePrompt(direct = listOf(direct))

        exerciseLoop(tools, direct)
        assertEquals(listOf("direct", "program", "direct"), calls)
    }

    @Test
    fun `inherited refunds stays callable before and after Code Mode`() {
        val inherited = refunds("inherited")
        val tools = resolvePrompt(inherited = listOf(inherited))

        exerciseLoop(tools, inherited)
        assertEquals(listOf("inherited", "program", "inherited"), calls)
    }

    @Test
    fun `enumerable refunds child neither replaces nor removes the direct refunds tool`() {
        val direct = refunds("direct")
        val enumerable = RecordingCodeModeTool(CodeModeContext(tools = listOf(child)))
            .withEnumerableChildren(listOf(child))
        val result = ToolInjectionStrategy.DEFAULT.evaluate(
            ToolInjectionContext(
                conversationHistory = emptyList(),
                currentTools = listOf(enumerable, direct),
                lastToolCall = ToolCallResult(enumerable.definition.name, "{}", "ok", null),
                iterationCount = 1,
            )
        )

        // Check before the loop can hide an erroneous addition by deduplicating names.
        assertFalse(result.hasChanges())
    }

    @Test
    fun `explicit composite wins over an inherited tool with the composite name`() {
        val duplicate = Tool.create(codeMode.definition.name, "Other tool") { error("Wrong dispatch") }
        val policy = Tool.create("policySearch", "Find policy") { error("Unexpected search") }
        val tools = resolvePrompt(inherited = listOf(duplicate, policy))

        assertSame(codeMode, tools.single { it.definition.name == "code_mode" })
        assertSame(policy, tools.single { it.definition.name == "policySearch" })
    }

    // Capture the real Action prompt before model execution, then resolve its group requirements.
    private fun resolvePrompt(direct: List<Tool> = emptyList(), inherited: List<Tool> = emptyList()): List<Tool> {
        val groups = if (inherited.isEmpty()) emptySet() else setOf(ToolGroupRequirement("reports"))
        val action = FakeAction("report", toolGroups = groups)
        val process = mockk<ProcessContext>(relaxed = true)
        val interaction = slot<LlmInteraction>()
        every { process.createObject<String>(any(), capture(interaction), any(), any(), any()) } returns "ok"

        SupplierActionContext(process, action, String::class.java).promptRunner()
            .withTool(codeMode)
            .withTools(direct)
            .createObject(listOf(UserMessage("Get refunds")), String::class.java)

        val metadata = ToolGroupMetadata("Reports", "reports", "reports", "test", emptySet())
        val resolver = RegistryToolGroupResolver("test", listOf(ToolGroup(metadata, inherited)))
        return interaction.captured.resolveTools(resolver)
    }

    private fun exerciseLoop(tools: List<Tool>, sibling: Tool) {
        val sender = MockLlmMessageSender(
            listOf(
                MockLlmMessageSender.toolCallResponse("before", "refunds", "{}"),
                MockLlmMessageSender.toolCallResponse("program", "code_mode", "{}"),
                MockLlmMessageSender.toolCallResponse("after", "refunds", "{}"),
                MockLlmMessageSender.textResponse("done"),
            )
        )
        val loop = DefaultToolLoop(
            llmMessageSender = LlmMessageSender { messages, offered ->
                assertEquals(2, offered.size)
                assertSame(codeMode, offered.single { it.definition.name == "code_mode" })
                assertSame(sibling, offered.single { it.definition.name == "refunds" })
                sender.call(messages, offered)
            },
            objectMapper = jacksonObjectMapper(),
            injectionStrategy = ToolInjectionStrategy.DEFAULT,
        )

        val result = loop.execute(listOf(UserMessage("Get refunds")), tools) { it }
        assertEquals("done", result.result)
        val replies = result.conversationHistory.filterIsInstance<ToolResultMessage>()
        assertEquals(calls, replies.map { it.content })
    }
}
