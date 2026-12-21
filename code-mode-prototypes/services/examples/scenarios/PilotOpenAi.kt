package com.embabel.agent.codemode.prototype.services.scenarios

import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

internal const val PILOT_OPENAI_MODEL = "gpt-4.1-mini-2025-04-14"

internal fun pilotOpenAiUsage(body: JsonNode): Map<String, Int?> {
    fun count(node: JsonNode) = node.takeIf {
        it.isIntegralNumber && it.canConvertToInt() && it.intValue() >= 0
    }?.intValue()

    val usage = body.path("usage")
    val input = count(usage.path("prompt_tokens"))
    val details = usage.path("prompt_tokens_details")
    val cached = count(details.path("cached_tokens"))
    val written = count(details.path("cache_write_tokens"))
    val uncached = if (input != null && cached != null && cached + (written ?: 0) <= input)
        input - cached - (written ?: 0) else null
    return mapOf(
        "input_tokens" to uncached,
        "output_tokens" to count(usage.path("completion_tokens")),
        "cache_read_input_tokens" to cached,
        "cache_creation_input_tokens" to written,
        "provider_prompt_tokens" to input,
    )
}

/** One Chat Completions call per framework inference, with native tool calls and raw provider accounting. */
internal class PilotOpenAi(
    private val client: HttpClient,
    private val apiKey: String,
    private val structured: Boolean,
    private val modelId: String,
    private val draft: Boolean,
) : PilotModel {
    override val turns = mutableListOf<PilotTurn>()

    override fun call(prompt: Prompt): ChatResponse {
        check(turns.size < 6) { "Per-trial request limit" }
        val messages = prompt.instructions.flatMap { message ->
            when (message.messageType.name) {
                "SYSTEM", "USER" -> listOf(mapOf(
                    "role" to message.messageType.name.lowercase(), "content" to message.text.orEmpty(),
                ))
                "ASSISTANT" -> {
                    val assistant = message as AssistantMessage
                    val wire = mutableMapOf<String, Any>("role" to "assistant", "content" to assistant.text.orEmpty())
                    if (assistant.hasToolCalls()) wire["tool_calls"] = assistant.toolCalls.map {
                        mapOf("id" to it.id(), "type" to "function",
                            "function" to mapOf("name" to it.name(), "arguments" to it.arguments()))
                    }
                    listOf(wire)
                }
                "TOOL" -> (message as ToolResponseMessage).responses.map {
                    mapOf("role" to "tool", "tool_call_id" to it.id(), "content" to it.responseData())
                }
                else -> error("Unsupported chat message")
            }
        }
        val tools = (prompt.options as? ToolCallingChatOptions)?.toolCallbacks.orEmpty().map {
            val definition = it.toolDefinition
            mapOf("type" to "function", "function" to mapOf(
                "name" to definition.name(), "description" to definition.description(),
                "parameters" to pilotJson.readTree(definition.inputSchema()),
            ))
        }
        val payload = mutableMapOf<String, Any>(
            "model" to modelId, "max_completion_tokens" to 1024, "messages" to messages,
        )
        if (modelId == "gpt-6-luna") payload["reasoning_effort"] = "none"
        else payload["temperature"] = 0
        if (tools.isNotEmpty()) payload["tools"] = tools
        if (structured) {
            val name = if (draft) "draft" else "report"
            val schema = if (draft) DRAFT_SCHEMA else REPORT_SCHEMA
            payload["response_format"] = mapOf(
                "type" to "json_schema",
                "json_schema" to mapOf("name" to name, "strict" to true, "schema" to pilotJson.readTree(schema)),
            )
        }
        val bytes = pilotJson.writeValueAsBytes(payload)
        check(bytes.size <= 16_384) { "Request byte limit" }
        val request = HttpRequest.newBuilder(URI.create("https://api.openai.com/v1/chat/completions"))
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(45))
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
            .build()

        val started = Instant.now()
        val timer = System.nanoTime()
        var status: Int? = null
        var body = pilotJson.missingNode()
        var stop: String? = null
        try {
            val reply = client.send(request, HttpResponse.BodyHandlers.ofString())
            status = reply.statusCode()
            body = pilotJson.readTree(reply.body())
            check(status == 200) { "OpenAI HTTP $status" }
            check(body.path("model").stringValue() == modelId)
            val choice = body.path("choices").get(0)
            val message = choice.path("message")
            stop = if (message.path("refusal").isString) "refusal" else choice.path("finish_reason").stringValue()
            check(stop in setOf("stop", "tool_calls")) { "Provider stopped: $stop" }
            val calls = message.path("tool_calls").filter { it.isObject }.map {
                val fn = it.path("function")
                AssistantMessage.ToolCall(it.path("id").stringValue(), "function",
                    fn.path("name").stringValue(), fn.path("arguments").stringValue())
            }
            val content = message.path("content")
            val answer = AssistantMessage.builder().content(if (content.isString) content.stringValue() else "")
                .toolCalls(calls).build()
            return ChatResponse(listOf(Generation(answer)))
        } finally {
            val model = body.path("model")
            turns += PilotTurn(started, Duration.ofNanos(System.nanoTime() - timer).toMillis(), status,
                if (model.isString) model.stringValue() else null, stop, pilotOpenAiUsage(body), body.get("usage"))
        }
    }
}

private const val DRAFT_SCHEMA = """
    {"type":"object","properties":{"source":{"type":"string"}},
     "required":["source"],"additionalProperties":false}
"""

private const val REPORT_SCHEMA = """
    {"type":"object","properties":{"rows":{"type":"array","items":{"type":"object",
     "properties":{"customer":{"type":"string"},"score":{"type":"integer"},"route":{"type":"string"}},
     "required":["customer","score","route"],"additionalProperties":false}}},
     "required":["rows"],"additionalProperties":false}
"""
