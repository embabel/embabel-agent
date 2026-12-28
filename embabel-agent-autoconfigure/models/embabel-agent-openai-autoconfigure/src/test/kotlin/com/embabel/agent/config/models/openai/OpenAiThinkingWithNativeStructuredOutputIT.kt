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
package com.embabel.agent.config.models.openai

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.models.OpenAiModels
import com.embabel.agent.autoconfigure.models.openai.AgentOpenAiAutoConfiguration
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.NativeStructuredOutputMode
import com.embabel.common.ai.model.Thinking
import com.embabel.common.ai.model.withNativeStructuredOutput
import com.embabel.common.core.thinking.ThinkingOrigin
import com.embabel.common.core.thinking.ThinkingResponse
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles

/**
 * Prompt-based thinking with native structured output (#2396). A native reply is only the JSON, so
 * the reasoning tags cannot appear: in the default mode a result type that qualifies for native
 * output (here a Kotlin `T?` without default, since #2331) returns no prompt-extracted blocks.
 * [NativeStructuredOutputMode.DISABLED] brings them back.
 */
@SpringBootTest(
    properties = [
        "embabel.models.default-llm=gpt-4.1-mini",
        "embabel.agent.platform.models.openai.max-attempts=1",
        "spring.main.allow-bean-definition-overriding=true",
    ]
)
@ActiveProfiles("kotlin-nullable-native-output-test")
@Import(KotlinNullableNativeOutputTestConfig::class, AgentOpenAiAutoConfiguration::class)
@EnabledIfEnvironmentVariable(
    named = "OPENAI_API_KEY",
    matches = ".+",
    disabledReason = "Integration test requires OPENAI_API_KEY",
)
class OpenAiThinkingWithNativeStructuredOutputIT(
    @param:Autowired private val ai: Ai,
) {

    @Test
    fun `gpt-5_4-mini over the Responses API loses prompt reasoning in the default mode`() {
        val (response, nativeApplied) = thinkingCall(LlmOptions.withModel(OpenAiModels.GPT_54_MINI))

        assertThat(nativeApplied).describedAs("native response_format applied").isTrue()
        assertThat(response.result?.nickname).isEqualTo("Bobby")
        assertThat(promptBlocks(response)).isEmpty()
    }

    @Test
    fun `gpt-5_4-mini over the Responses API keeps prompt reasoning with native output disabled`() {
        val (response, nativeApplied) = thinkingCall(
            LlmOptions.withModel(OpenAiModels.GPT_54_MINI)
                .withNativeStructuredOutput(NativeStructuredOutputMode.DISABLED)
        )

        assertThat(nativeApplied).describedAs("native response_format applied").isFalse()
        assertThat(response.result?.nickname).isEqualTo("Bobby")
        assertThat(promptBlocks(response)).isNotEmpty()
    }

    /**
     * Runs the thinking call and reports whether the OpenAI configurer applied a native
     * `response_format`, so each test proves which path ran.
     */
    private fun thinkingCall(llm: LlmOptions): Pair<ThinkingResponse<NicknamedPerson>, Boolean> {
        val configurerLog = LoggerFactory.getLogger(CONFIGURER_LOGGER) as Logger
        val previousLevel = configurerLog.level
        val events = ListAppender<ILoggingEvent>().apply { start() }
        configurerLog.level = Level.DEBUG
        configurerLog.addAppender(events)
        val response = try {
            ai.withLlm(llm.withThinking(Thinking.withIncludedTags(TAG)))
                .thinking()
                .createObject(
                    "Extract the person's full name and nickname. Use null when no nickname is given. " +
                        "Robert Smith, known to friends as Bobby, joined today.",
                    NicknamedPerson::class.java,
                )
        } finally {
            configurerLog.detachAppender(events)
            configurerLog.level = previousLevel
        }
        val nativeApplied = events.list.any { it.message.startsWith("Applying OpenAI response_format") }
        return response to nativeApplied
    }

    private fun promptBlocks(response: ThinkingResponse<*>) =
        response.thinkingBlocks.filter { it.origin == ThinkingOrigin.PROMPT_EXTRACTED && it.tagValue == TAG }

    private companion object {
        const val TAG = "reasoning"
        const val CONFIGURER_LOGGER = "com.embabel.agent.config.models.openai.OpenAiNativeStructuredOutputConfigurer"
    }
}
