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
package com.embabel.agent.spi.support.springai

import com.embabel.chat.*
import org.springframework.ai.content.Media
import org.springframework.core.io.ByteArrayResource
import org.springframework.util.MimeTypeUtils
import java.util.UUID
import org.springframework.ai.chat.messages.AssistantMessage as SpringAiAssistantMessage
import org.springframework.ai.chat.messages.Message as SpringAiMessage
import org.springframework.ai.chat.messages.SystemMessage as SpringAiSystemMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.messages.UserMessage as SpringAiUserMessage

/**
 * Convert one of our messages to a Spring AI message with multimodal support.
 *
 * @param toolResponseContentAdapter Adapts tool response content for provider-specific
 *        format requirements (e.g., JSON wrapping for Google GenAI).
 *        Defaults to [ToolResponseContentAdapter.PASSTHROUGH].
 */
fun Message.toSpringAiMessage(
    toolResponseContentAdapter: ToolResponseContentAdapter = ToolResponseContentAdapter.PASSTHROUGH,
): SpringAiMessage {
    val name = (this as? BaseMessage)?.name
    val metadata: Map<String, Any> = if (name != null) mapOf("name" to name) else emptyMap()
    return when (this) {
        is AssistantMessageWithToolCalls -> {
            val springToolCalls = this.toolCalls.map { toolCall ->
                SpringAiAssistantMessage.ToolCall(
                    toolCall.id,
                    "function",
                    toolCall.name,
                    toolCall.arguments
                )
            }
            SpringAiAssistantMessage.builder()
                .content(this.content)
                .toolCalls(springToolCalls)
                .properties(metadata + this.metadata)
                .build()
        }

        is ToolResultMessage -> {
            val toolResponse = ToolResponseMessage.ToolResponse(
                this.toolCallId,
                this.toolName,
                toolResponseContentAdapter.adapt(this.content)
            )
            ToolResponseMessage.builder().responses(listOf(toolResponse)).metadata(metadata).build()
        }

        is AssistantMessage -> SpringAiAssistantMessage(this.content)

        is SystemMessage -> SpringAiSystemMessage.builder()
            .text(this.content)
            .metadata(metadata)
            .build()

        is UserMessage -> {
            val builder = SpringAiUserMessage.builder()

            // Collect all media (Spring AI UserMessage.Builder.media() takes a List<Media>)
            val mediaList = this.parts.filterIsInstance<MediaPart>().map { mediaPart ->
                try {
                    val mimeType = MimeTypeUtils.parseMimeType(mediaPart.mimeType)
                    val resource = ByteArrayResource(mediaPart.data)
                    val builder = Media.builder()
                        .mimeType(mimeType)
                        .data(resource)
                    if (mediaPart is DocumentPart && mediaPart.filename != null) {
                        builder.name(mediaPart.filename)
                    }
                    builder.build()
                } catch (e: Exception) {
                    throw IllegalArgumentException(
                        "Failed to process media part with MIME type: ${mediaPart.mimeType}", e
                    )
                }
            }

            // Set text content (concatenate all text parts, or use empty string for image-only)
            val textContent = this.content.ifEmpty { " " } // Spring AI requires non-empty text
            builder.text(textContent)

            // Add all media as a single list
            if (mediaList.isNotEmpty()) {
                builder.media(mediaList)
            }

            builder.metadata(metadata).build()
        }

        else -> throw IllegalArgumentException("Unsupported message type: ${this::class.simpleName}")
    }
}

/**
 * Merge consecutive [ToolResponseMessage] entries into a single message
 * containing all [ToolResponseMessage.ToolResponse] entries.
 * Required by Gemini, which expects all function responses for a single
 * tool-calling turn to be in one Content/message.
 */
internal fun List<SpringAiMessage>.mergeConsecutiveToolResponses(): List<SpringAiMessage> {
    if (isEmpty()) return emptyList()
    val result = mutableListOf<SpringAiMessage>()
    var pendingResponses = mutableListOf<ToolResponseMessage.ToolResponse>()
    for (message in this) {
        if (message is ToolResponseMessage) {
            pendingResponses.addAll(message.responses)
        } else {
            if (pendingResponses.isNotEmpty()) {
                result.add(ToolResponseMessage.builder().responses(pendingResponses).build())
                pendingResponses = mutableListOf()
            }
            result.add(message)
        }
    }
    if (pendingResponses.isNotEmpty()) {
        result.add(ToolResponseMessage.builder().responses(pendingResponses).build())
    }
    return result
}

/**
 * Convert a Spring AI AssistantMessage to an Embabel message.
 * Handles both regular messages and messages with tool calls.
 *
 * Preserves assistant metadata during conversion of messages with tool calls.
 * Example metadata includes `thoughtSignatures=List<ByteArray>` when
 * returned by providers such as Google GenAI.
 */
fun SpringAiAssistantMessage.toEmbabelMessage(): Message {
    val toolCalls = this.toolCalls
    val content = this.text ?: ""
    val metadata = this.metadata ?: emptyMap()
    return if (toolCalls.isNullOrEmpty()) {
        // AssistantMessage requires non-empty content (TextPart validation).
        // For empty content, use AssistantMessageWithToolCalls which handles empty content gracefully.
        if (content.isEmpty()) {
            AssistantMessageWithToolCalls(content = "", toolCalls = emptyList(), metadata = metadata)
        } else {
            AssistantMessage(content = content)
        }
    } else {
        AssistantMessageWithToolCalls(
            content = content,
            toolCalls = toolCalls.map { call ->
                // Ollama can omit the ID. Assign it once so the tool result uses the same ID.
                val id = call.id()?.takeUnless { it.isBlank() } ?: UUID.randomUUID().toString()
                ToolCall(id, call.name(), call.arguments())
            },
            metadata = metadata
        )
    }
}
