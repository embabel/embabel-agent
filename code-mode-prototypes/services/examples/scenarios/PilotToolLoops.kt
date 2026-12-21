package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.config.ToolLoopConfiguration
import com.embabel.agent.spi.loop.ImmediateThrowPolicy
import com.embabel.agent.spi.loop.LlmMessageResponse
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.loop.ToolInjectionStrategy
import com.embabel.agent.spi.loop.ToolLoopFactory
import com.embabel.agent.spi.support.ExecutorAsyncer
import com.embabel.agent.spi.support.springai.toEmbabelMessage
import com.embabel.agent.spi.support.springai.toSpringAiMessage
import com.embabel.agent.spi.support.springai.toSpringToolCallbacks
import com.embabel.chat.UserMessage
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import java.util.concurrent.Executors

internal fun pilotEmbabel(model: ChatModel, task: String, tools: List<Tool>): String =
    Executors.newVirtualThreadPerTaskExecutor().use { executor ->
        val config = ToolLoopConfiguration(type = ToolLoopConfiguration.ToolLoopType.DEFAULT, maxIterations = 6)
        val factory = ToolLoopFactory.create(config, ExecutorAsyncer(executor), ImmediateThrowPolicy)
        val sender = LlmMessageSender { messages, available ->
            val options = ToolCallingChatOptions.builder().toolCallbacks(available.toSpringToolCallbacks()).build()
            val output = model.call(Prompt(messages.map { it.toSpringAiMessage() }, options)).result.output
            LlmMessageResponse(output.toEmbabelMessage(), output.text.orEmpty())
        }
        val loop = factory.create(
            sender, pilotJson, ToolInjectionStrategy.NONE, config.maxIterations,
            null, emptyList(), emptyList(), emptyList(), ToolCallContext.EMPTY,
        )
        loop.execute(listOf(UserMessage(task)), tools) { it }.result
    }

internal fun pilotSpring(model: ChatModel, task: String, tools: List<Tool>): String {
    // ChatClient starts from the model's option type when attaching tool callbacks.
    val toolModel = object : ChatModel by model {
        override fun getOptions() = ToolCallingChatOptions.builder().build()
        override fun getDefaultOptions() = options
    }
    return checkNotNull(ChatClient.create(toolModel).prompt().user(task)
        .toolCallbacks(tools.toSpringToolCallbacks()).call().content())
}
