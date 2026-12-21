package com.embabel.agent.codemode.prototype.services.scenarios

import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.metadata.ChatGenerationMetadata
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

internal const val PILOT_MODEL = "claude-haiku-4-5-20251001"
internal val pilotJson = jacksonObjectMapper()
private val usageFields = listOf(
    "input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens",
)

internal data class PilotTurn(
    val startedAt: Instant,
    val elapsedMs: Long,
    val status: Int?,
    val model: String?,
    val stopReason: String?,
    val usage: Map<String, Int?>,
    val rawUsage: JsonNode? = null,
)

internal fun pilotUsage(usage: JsonNode): Map<String, Int?> = usageFields.associateWith { name ->
    usage.path(name).takeIf { it.isIntegralNumber && it.canConvertToInt() && it.intValue() >= 0 }?.intValue()
}

internal interface PilotModel : ChatModel {
    val turns: List<PilotTurn>
}

/** Benchmark transport shared by the author and both tool loops. No SDK fallback or retries. */
internal class PilotAnthropic(private val client: HttpClient, private val apiKey: String) : PilotModel {
    override val turns = mutableListOf<PilotTurn>()

    override fun call(prompt: Prompt): ChatResponse {
        check(turns.size < 6) { "Per-trial request limit" }
        val messages = mutableListOf<WireMessage>()
        val system = mutableListOf<String>()
        for (message in prompt.instructions) {
            when (message.messageType.name) {
                "SYSTEM" -> system += message.text.orEmpty()
                "USER" -> messages += WireMessage("user", listOf(text(message.text.orEmpty())))
                "ASSISTANT" -> {
                    val assistant = message as AssistantMessage
                    val content = buildList {
                        if (!assistant.text.isNullOrBlank()) add(text(assistant.text!!))
                        for (call in assistant.toolCalls) {
                            add(mapOf("type" to "tool_use", "id" to call.id(), "name" to call.name(),
                                "input" to pilotJson.readTree(call.arguments())))
                        }
                    }
                    messages += WireMessage("assistant", content)
                }
                "TOOL" -> {
                    val results = (message as ToolResponseMessage).responses.map {
                        mapOf("type" to "tool_result", "tool_use_id" to it.id(), "content" to it.responseData())
                    }
                    val preceding = messages.lastOrNull()
                    if (preceding?.role == "user") {
                        messages[messages.lastIndex] = preceding.copy(content = preceding.content + results)
                    } else {
                        messages += WireMessage("user", results)
                    }
                }
                else -> error("Unsupported chat message")
            }
        }
        val tools = (prompt.options as? ToolCallingChatOptions)?.toolCallbacks.orEmpty().map {
            val definition = it.toolDefinition
            mapOf("name" to definition.name(), "description" to definition.description(),
                "input_schema" to pilotJson.readTree(definition.inputSchema()))
        }
        val payload = mutableMapOf<String, Any>(
            "model" to PILOT_MODEL, "max_tokens" to 1024, "temperature" to 0, "messages" to messages,
        )
        if (system.isNotEmpty()) payload["system"] = system.joinToString("\n")
        if (tools.isNotEmpty()) payload["tools"] = tools
        val bytes = pilotJson.writeValueAsBytes(payload)
        check(bytes.size <= 16_384) { "Request byte limit" }
        val request = HttpRequest.newBuilder(URI.create("https://api.anthropic.com/v1/messages"))
            .header("x-api-key", apiKey)
            .header("anthropic-version", "2023-06-01")
            .header("content-type", "application/json")
            .timeout(Duration.ofSeconds(45))
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
            .build()
        val started = Instant.now()
        val timer = System.nanoTime()
        var status: Int? = null
        var body = pilotJson.missingNode()
        try {
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            status = response.statusCode()
            body = pilotJson.readTree(response.body())
            check(status == 200) {
                "Anthropic HTTP $status (${body.path("error").path("type").asString("unknown")})"
            }
        } finally {
            turns += PilotTurn(
                started, Duration.ofNanos(System.nanoTime() - timer).toMillis(), status,
                body.path("model").let { if (it.isString) it.stringValue() else null },
                body.path("stop_reason").let { if (it.isString) it.stringValue() else null },
                pilotUsage(body.path("usage")),
            )
        }
        check(body.path("model").stringValue() == PILOT_MODEL)
        val stopReason = body.path("stop_reason").stringValue()
        check(stopReason == "end_turn" || stopReason == "tool_use") { "Provider stopped: $stopReason" }
        val blocks = body.path("content")
        val answer = blocks.filter { it.path("type").stringValue() == "text" }
            .joinToString("\n") { it.path("text").stringValue() }
        val calls = blocks.filter { it.path("type").stringValue() == "tool_use" }.map {
            AssistantMessage.ToolCall(it.path("id").stringValue(), "function",
                it.path("name").stringValue(), pilotJson.writeValueAsString(it.path("input")))
        }
        val assistant = AssistantMessage.builder().content(answer).toolCalls(calls).build()
        val metadata = ChatGenerationMetadata.builder().finishReason(stopReason).build()
        return ChatResponse(listOf(Generation(assistant, metadata)))
    }

    private fun text(value: String) = mapOf("type" to "text", "text" to value)
    private data class WireMessage(val role: String, val content: List<Map<String, Any>>)
}
