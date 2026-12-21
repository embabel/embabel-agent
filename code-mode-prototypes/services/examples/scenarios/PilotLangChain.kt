package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.spi.support.springai.toSpringToolCallbacks
import dev.langchain4j.agent.tool.ToolExecutionRequest
import dev.langchain4j.agent.tool.ToolSpecification
import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.data.message.ToolExecutionResultMessage
import dev.langchain4j.model.chat.request.ChatRequest
import dev.langchain4j.model.chat.request.json.JsonObjectSchema
import dev.langchain4j.model.chat.response.ChatResponse
import dev.langchain4j.service.AiServices
import dev.langchain4j.service.tool.ToolExecutor
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions

// Leave report formatting and strict validation to the common provider adapter and grader.
internal interface PilotAssistant {
    fun answer(task: String): String
}

/** AiServices owns the conversation, execution of tool requests and subsequent model calls. */
internal fun pilotLangChain(model: ChatModel, task: String, tools: List<Tool>): String {
    val callbacks = tools.toSpringToolCallbacks()
    val executors = callbacks.associate { callback ->
        val definition = callback.toolDefinition
        val schema = pilotJson.readTree(definition.inputSchema())
        val parameters = JsonObjectSchema.builder()
        for ((name, field) in schema.path("properties").properties()) {
            when (field.path("type").stringValue()) {
                "string" -> parameters.addStringProperty(name)
                "integer" -> parameters.addIntegerProperty(name)
                else -> error("Unsupported pilot parameter")
            }
        }
        parameters.required(schema.path("required").asSequence().map { it.stringValue() }.toList())
        val spec = ToolSpecification.builder().name(definition.name()).description(definition.description())
            .parameters(parameters.build()).build()
        spec to ToolExecutor { request, _ -> callback.call(request.arguments()) }
    }
    val adapter = object : dev.langchain4j.model.chat.ChatModel {
        override fun doChat(request: ChatRequest): ChatResponse {
            // Send precisely the common wire definitions in the frozen order on every route.
            check(request.toolSpecifications().toSet() == executors.keys)
            val options = ToolCallingChatOptions.builder().toolCallbacks(callbacks).build()
            val messages = request.messages().map { message ->
                when (message) {
                    is dev.langchain4j.data.message.UserMessage -> UserMessage(message.singleText())
                    is AiMessage -> AssistantMessage.builder().content(message.text().orEmpty())
                        .toolCalls(message.toolExecutionRequests().map {
                            AssistantMessage.ToolCall(it.id(), "function", it.name(), it.arguments())
                        }).build()
                    is ToolExecutionResultMessage -> ToolResponseMessage.builder().responses(listOf(
                        ToolResponseMessage.ToolResponse(message.id(), message.toolName(), message.text())
                    )).build()
                    else -> error("Unsupported pilot message")
                }
            }
            val answer = model.call(Prompt(messages, options)).result.output
            val calls = answer.toolCalls.map {
                ToolExecutionRequest.builder().id(it.id()).name(it.name()).arguments(it.arguments()).build()
            }
            val ai = if (calls.isEmpty()) AiMessage.from(checkNotNull(answer.text))
                else AiMessage.from(answer.text.orEmpty(), calls)
            return ChatResponse.builder().aiMessage(ai).build()
        }
    }
    return AiServices.builder(PilotAssistant::class.java).chatModel(adapter).tools(executors).build().answer(task)
}
