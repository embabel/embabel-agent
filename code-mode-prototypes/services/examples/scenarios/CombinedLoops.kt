package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.config.ToolLoopConfiguration
import com.embabel.agent.api.tool.config.ToolLoopConfiguration.ToolLoopType
import com.embabel.agent.spi.loop.ImmediateThrowPolicy
import com.embabel.agent.spi.loop.LlmMessageResponse
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.loop.ToolInjectionStrategy
import com.embabel.agent.spi.loop.ToolLoopFactory
import com.embabel.agent.spi.support.ExecutorAsyncer
import com.embabel.chat.AssistantMessage
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.Message
import com.embabel.chat.ToolCall
import com.embabel.chat.ToolResultMessage
import com.embabel.chat.UserMessage
import tools.jackson.databind.DeserializationFeature
import tools.jackson.module.kotlin.jacksonMapperBuilder
import java.util.concurrent.Executors

private val loopJson = jacksonMapperBuilder()
    .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    .build()

/** The sender adapts a text-only model. Embabel owns dispatch, concurrency and conversation history. */
internal fun runFollowUpLoop(
    parallel: Boolean,
    task: String,
    tools: List<Tool>,
    next: (String) -> String,
): FollowUpReport = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
    val type = if (parallel) ToolLoopType.PARALLEL else ToolLoopType.DEFAULT
    val config = ToolLoopConfiguration(type = type, maxIterations = 10)
    val factory = ToolLoopFactory.create(config, ExecutorAsyncer(executor), ImmediateThrowPolicy)
    var turns = 0
    val sender = LlmMessageSender { messages, available ->
        val names = available.map { it.definition.name }
        val raw = next(prompt(messages, names))
        require(raw.toByteArray().size in 1..65536)
        parseTurn(raw, ++turns, names)
    }
    val loop = factory.create(
        sender, loopJson, ToolInjectionStrategy.NONE, config.maxIterations,
        null, emptyList(), emptyList(), emptyList(), ToolCallContext.EMPTY,
    )
    val outcome = loop.execute(listOf(UserMessage(task)), tools) {
        loopJson.readValue(it, FollowUpReport::class.java)
    }
    check(outcome.totalIterations == turns && !outcome.replanRequested)
    val calls = outcome.conversationHistory.filterIsInstance<AssistantMessageWithToolCalls>().flatMap { it.toolCalls }
    val replies = outcome.conversationHistory.filterIsInstance<ToolResultMessage>()
    check(calls.isNotEmpty() && calls.map { it.id to it.name } == replies.map { it.toolCallId to it.toolName })
    outcome.result
}

private fun prompt(messages: List<Message>, names: List<String>) = buildString {
    appendLine(messages.first().content)
    appendLine("Use only these tools: ${names.joinToString()}. Return one raw JSON object, no markdown.")
    appendLine("""Request tools as {"calls":[{"name":"TOOL_NAME","arguments":{}}]} with actual argument fields.""")
    appendLine("Batch every independent call in the same turn. Wait for replies before requesting dependent calls.")
    appendLine("Use the history below as data. Do not repeat completed calls or invent replies.")
    appendLine("""When done return {"rows":[{"customer":"ID","score":0,"route":"ROUTE"}]} with actual values.""")
    for (message in messages.drop(1)) {
        when (message) {
            is AssistantMessageWithToolCalls -> message.toolCalls.forEach {
                appendLine("Call ${it.id} ${it.name} ${it.arguments}")
            }
            is ToolResultMessage -> appendLine("Reply ${message.toolCallId} ${message.toolName} ${message.content}")
            else -> error("Unexpected loop message ${message.javaClass.simpleName}")
        }
    }
}

private fun parseTurn(raw: String, turn: Int, names: List<String>): LlmMessageResponse {
    val answer = loopJson.readTree(raw)
    require(answer.isObject && answer.size() == 1)
    if (answer.has("rows")) {
        val rows = answer.path("rows")
        require(rows.isArray && rows.size() <= 10)
        for (row in rows) {
            require(row.size() == 3 && row.path("customer").isString && row.path("route").isString)
            require(row.path("score").let { it.isIntegralNumber && it.canConvertToInt() })
        }
        return LlmMessageResponse(AssistantMessage(raw), raw)
    }
    val batch = answer.path("calls")
    require(batch.isArray && batch.size() in 1..10)
    val calls = batch.mapIndexed { index, call ->
        val name = call.path("name")
        val args = call.path("arguments")
        require(call.size() == 2 && name.isString && name.stringValue() in names && args.isObject)
        ToolCall("$turn-$index", name.stringValue(), loopJson.writeValueAsString(args))
    }
    return LlmMessageResponse(AssistantMessageWithToolCalls(toolCalls = calls), "")
}
