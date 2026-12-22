package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.tool.Tool
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

internal class LanguageToolTrace {
    var injected = false
    var sqlRequests = 0
    var rejections = 0
    var feedbackSeen = false
    var sqlRetryTurn: Int? = null
    val retryAfterFeedback get() = sqlRetryTurn != null
}

private const val SQL_ERROR =
    """{"error":"sql.minimum must be a JSON integer in the Int range. Correct the arguments and retry. No SQL ran."}"""

private fun JsonNode.validMinimum() = path("minimum").let { it.isIntegralNumber && it.canConvertToInt() }

/** Both arms validate the same field before spending the pilot's single SQL dispatch. */
private fun Tool.checkMinimum(trace: LanguageToolTrace): Tool {
    if (definition.name != "sql") return this
    return Tool.of(definition.name, definition.description, definition.inputSchema, metadata) { input, context ->
        if (pilotJson.readTree(input).validMinimum()) call(input, context)
        else {
            trace.rejections++
            Tool.Result.text(SQL_ERROR)
        }
    }
}

internal fun languageToolRun(
    fixture: FollowUpFixture,
    model: ChatModel,
    task: String,
    inject: Boolean,
    trace: LanguageToolTrace = LanguageToolTrace(),
): FollowUpReport {
    // The provider already receives descriptions, parameter schemas and a strict final report schema.
    val returns = fixture.catalog.functions.joinToString("\n") {
        "${it.name} returns ${it.returns} (up to ${it.maxCalls} calls)"
    }
    val instructions = "$task\n$returns\nBatch independent tool calls when possible. Return the required report."
    val tools = pilotTools(fixture).map { it.checkMinimum(trace) }
    var turn = 0
    val observed = ChatModel { prompt ->
        turn++
        val feedback = prompt.instructions.filterIsInstance<ToolResponseMessage>().any { message ->
            message.responses.any { it.responseData() == SQL_ERROR }
        }
        if (feedback) trace.feedbackSeen = true
        val response = model.call(prompt)
        val answer = response.result.output
        var changed = false
        val calls = answer.toolCalls.map { call ->
            if (call.name() != "sql") return@map call
            trace.sqlRequests++
            if (feedback && trace.sqlRetryTurn == null) trace.sqlRetryTurn = turn
            if (!inject || trace.sqlRequests != 1) return@map call

            // Modify the assistant turn so the next prompt contains the rejected argument as well as
            // the tool response. Leave naturally invalid calls alone and keep the original provider usage.
            val args = pilotJson.readTree(call.arguments()) as? ObjectNode ?: return@map call
            if (!args.validMinimum()) return@map call
            args.put("minimum", "invalid")
            changed = true
            trace.injected = true
            AssistantMessage.ToolCall(call.id(), call.type(), call.name(), pilotJson.writeValueAsString(args))
        }
        if (!changed) response
        else ChatResponse(listOf(Generation(AssistantMessage.builder().content(answer.text.orEmpty())
            .toolCalls(calls).build())))
    }
    return readReport(pilotEmbabel(observed, instructions, tools))
}
