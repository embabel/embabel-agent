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
package com.embabel.agent.config.models.googlegenai

import com.embabel.agent.api.annotation.LlmTool
import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.models.GoogleGenAiModels
import com.embabel.agent.autoconfigure.models.googlegenai.AgentGoogleGenAiAutoConfiguration
import com.embabel.agent.spi.LlmService
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ReasoningEffort
import com.embabel.common.ai.model.Thinking
import com.embabel.common.core.thinking.ThinkingOrigin
import com.embabel.common.core.thinking.ThinkingResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.opentest4j.TestAbortedException
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Profile
import org.springframework.test.context.ActiveProfiles

@Profile("google-genai-chat-test")
@ConfigurationPropertiesScan(
    basePackages = [
        "com.embabel.agent",
        "com.embabel.example",
    ]
)
@ComponentScan(
    basePackages = [
        "com.embabel.agent",
        "com.embabel.example",
    ]
)
class GoogleGenAiChatTestConfig

@SpringBootTest(
    properties = [
        "embabel.models.default-llm=gemini-3.8-flash",
        "embabel.agent.platform.models.googlegenai.max-attempts=1",
        "embabel.agent.platform.models.googlegenai.api-key=\${GOOGLE_API_KEY:\${GEMINI_API_KEY:dummy-key-for-context-loading}}",
        "spring.main.allow-bean-definition-overriding=true",
    ]
)
@ActiveProfiles("google-genai-chat-test")
@Import(GoogleGenAiChatTestConfig::class, AgentGoogleGenAiAutoConfiguration::class)
@EnabledIfEnvironmentVariable(named = "GEMINI_API_KEY", matches = ".+", disabledReason = "Integration test requires GEMINI_API_KEY")
class GoogleGenAiChatIntegrationIT(
    @param:Autowired private val ai: Ai,
    @param:Autowired private val llms: List<LlmService<*>>,
    @param:Autowired private val applicationContext: ApplicationContext,
) {

    data class MonthItem(
        val name: String,
        val temperature: Int?,
    )

    data class SumItem(
        val sum: Int,
    )

    class Adder {
        @Volatile
        var called = false

        @LlmTool(description = "Add two numbers. Always use this rather than adding them yourself.")
        fun add(a: Int, b: Int): Int {
            called = true
            return a + b
        }
    }

    @Test
    fun `registers all google genai model beans`() {
        val expectedBeans = listOf(
            "gemini_3_5_flash",
            "gemini_3_1_pro_preview",
            "gemini_3_1_pro_preview_customtools",
            "gemini_3_flash_preview",
            "gemini_3_1_flash_lite",
            "gemini_3_1_flash_lite_preview",
            "gemini_25_pro",
            "gemini_25_flash",
            "gemini_25_flash_lite",
        )
        expectedBeans.forEach { beanName ->
            assertTrue(applicationContext.containsBean(beanName), "Expected bean '$beanName' to be registered")
        }
    }

    @ParameterizedTest(name = "calls real Google GenAI API for {0}")
    @MethodSource("allGoogleGenAiModelIds")
    fun `calls real Google GenAI API for model`(modelId: String) {
        val llm = llms.find { it.name == modelId }
        assertNotNull(llm, "Expected LLM service to be registered for $modelId")

        val response = runGoogleCall(modelId) {
            ai.withLlm(modelId).generateText("Reply with exactly the word READY.").trim()
        }

        assertTrue(response.isNotBlank(), "Expected non-empty response from $modelId")
        assertTrue(response.contains("READY", ignoreCase = true), "Expected $modelId to reply with READY, got: $response")
    }

    @ParameterizedTest(name = "calls real Google GenAI API for {0} at each reasoning effort")
    @MethodSource("thinkingLevelModelIds")
    fun `calls real Google GenAI API at each reasoning effort`(modelId: String) {
        listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH).forEach { effort ->
            val response = runGoogleCall(modelId) {
                ai.withLlm(LlmOptions(modelId).withReasoningEffort(effort))
                    .generateText("Reply with exactly the word READY.").trim()
            }

            assertTrue(response.contains("READY", ignoreCase = true), "Expected $modelId to reply with READY at $effort, got: $response")
        }
    }

    @Test
    fun `supports thinking mode for google genai prompt runner`() {
        val runner = ai.withLlm(
            LlmOptions(GoogleGenAiModels.GEMINI_3_8_FLASH)
                .withThinking(Thinking.withExtraction())
        )

        assertTrue(runner.supportsThinking(), "Expected Google GenAI prompt runner to advertise thinking support")
    }

    @Test
    fun `creates typed object through google genai thinking mode`() {
        val modelId = GoogleGenAiModels.GEMINI_3_8_FLASH
        val runner = ai.withLlm(
            LlmOptions(modelId)
                .withThinking(Thinking.withExtraction())
        )

        val response = runGoogleCall(modelId) {
            runner.thinking().createObject(HOTTEST_MONTH_PROMPT, MonthItem::class.java)
        }

        assertNotNull(response, "Expected Google thinking mode to return a ThinkingResponse")
        assertTrue(response.hasResult(), "Expected Google thinking mode to return a typed result")
        assertHottestMonth(response, "extraction")
        assertNativeThoughts(response, "extraction")
    }

    /**
     * thinking() turns on extraction, which sends includeThoughts. The effort is sent as thinkingLevel, and
     * is all the request needs to get Gemini's thoughts back.
     */
    @ParameterizedTest(name = "effort {0}")
    @EnumSource(value = ReasoningEffort::class, names = ["LOW", "HIGH"])
    fun `thinking with a reasoning effort returns Gemini's thoughts`(effort: ReasoningEffort) {
        val response = runGoogleCall(THINKING_MODEL) {
            ai.withLlm(LlmOptions(THINKING_MODEL).withReasoningEffort(effort))
                .thinking()
                .createObject(HOTTEST_MONTH_PROMPT, MonthItem::class.java)
        }

        assertHottestMonth(response, "effort $effort")
        assertNativeThoughts(response, "effort $effort")
    }

    /** As above, with a token budget instead of an effort: the budget is sent as thinkingBudget. */
    @Test
    fun `thinking with a token budget returns Gemini's thoughts`() {
        val response = runGoogleCall(THINKING_MODEL) {
            ai.withLlm(LlmOptions(THINKING_MODEL).withThinking(Thinking.withTokenBudget(1024)))
                .thinking()
                .createObject(HOTTEST_MONTH_PROMPT, MonthItem::class.java)
        }

        assertHottestMonth(response, "a 1024-token budget")
        assertNativeThoughts(response, "a 1024-token budget")
    }

    /**
     * With extraction on, Gemini sends a thought part before the answer. Before #1813 was fixed, a plain
     * createObject parsed the thought and failed.
     */
    @Test
    fun `createObject parses the answer when Gemini also returns its thoughts`() {
        val result = runGoogleCall(THINKING_MODEL) {
            ai.withLlm(LlmOptions(THINKING_MODEL).withThinking(Thinking.withExtraction()))
                .createObject(HOTTEST_MONTH_PROMPT, MonthItem::class.java)
        }

        assertTrue(
            result.name.lowercase() in setOf("july", "august"),
            "Expected a plausible hottest month, got: ${result.name}"
        )
    }

    @Test
    fun `completes a tool loop with thinking on and returns the thoughts`() {
        val adder = Adder()

        val response = runGoogleCall(THINKING_MODEL) {
            ai.withLlm(LlmOptions(THINKING_MODEL).withThinking(Thinking.withExtraction()))
                .withToolObject(adder)
                .thinking()
                .createObject("Use the add tool to compute 20 + 22, then return the sum.", SumItem::class.java)
        }

        assertTrue(adder.called, "Expected Gemini to call the add tool")
        assertEquals(42, response.result?.sum, "Expected the sum that the add tool returned")
        assertNativeThoughts(response, "a tool call")
    }

    private fun assertHottestMonth(response: ThinkingResponse<MonthItem>, invocation: String) {
        val result = requireNotNull(response.result) { "Expected a MonthItem with $invocation" }
        assertTrue(
            result.name.lowercase() in setOf("july", "august"),
            "Expected a plausible hottest month with $invocation, got: ${result.name}"
        )
        assertNotNull(result.temperature, "Expected a temperature with $invocation")
    }

    private fun assertNativeThoughts(response: ThinkingResponse<*>, invocation: String) {
        assertTrue(
            response.thinkingBlocks.any { it.origin == ThinkingOrigin.NATIVE && it.content.isNotBlank() },
            "Expected Gemini's thoughts as NATIVE thinking blocks with $invocation, got: ${response.thinkingBlocks}"
        )
    }

    private fun <T> runGoogleCall(modelId: String, block: () -> T): T =
        try {
            block()
        } catch (ex: Exception) {
            if (isModelAccessError(ex)) {
                throw TestAbortedException("GOOGLE_API_KEY is set, but the configured Google project does not have access to $modelId", ex)
            }
            throw ex
        }

    private fun isModelAccessError(ex: Exception): Boolean {
        val message = generateSequence<Throwable>(ex) { it.cause }.mapNotNull { it.message }.joinToString(" | ")
        return message.contains("does not have access to model", ignoreCase = true)
            || message.contains("model_not_found", ignoreCase = true)
            || message.contains("PERMISSION_DENIED", ignoreCase = true)
            || message.contains("404", ignoreCase = false)
            || message.contains("no longer available", ignoreCase = true)
    }

    companion object {
        private const val THINKING_MODEL = GoogleGenAiModels.GEMINI_3_8_FLASH

        private val HOTTEST_MONTH_PROMPT = """
            Think through the climate question carefully, then return a JSON object.
            What is typically the hottest month in Florida and an approximate average high temperature in Fahrenheit?
            Return:
            - name: the month name
            - temperature: an integer temperature in Fahrenheit
            """.trimIndent()

        @JvmStatic
        fun allGoogleGenAiModelIds(): List<String> = listOf(
            GoogleGenAiModels.GEMINI_4_NEON,
            GoogleGenAiModels.GEMINI_4_CARBON,
            GoogleGenAiModels.GEMINI_4_ARGON,
            GoogleGenAiModels.GEMINI_3_8_FLASH,
            GoogleGenAiModels.GEMINI_3_6_FLASH,
            GoogleGenAiModels.GEMINI_3_5_FLASH_LITE,
            GoogleGenAiModels.GEMINI_3_5_FLASH,
            GoogleGenAiModels.GEMINI_3_1_PRO_PREVIEW,
            GoogleGenAiModels.GEMINI_3_1_PRO_PREVIEW_CUSTOMTOOLS,
            GoogleGenAiModels.GEMINI_3_FLASH_PREVIEW,
            GoogleGenAiModels.GEMINI_3_1_FLASH_LITE,
            GoogleGenAiModels.GEMINI_3_1_FLASH_LITE_PREVIEW,
            GoogleGenAiModels.GEMINI_2_5_PRO,
            GoogleGenAiModels.GEMINI_2_5_FLASH,
            GoogleGenAiModels.GEMINI_2_5_FLASH_LITE,
        )

        /**
         * The models that take a thinking level. Gemini 2.5 takes a budget only and is left out, since Google is
         * retiring it (2.5 Pro and 2.5 Flash shut down on 2026-12-01).
         */
        @JvmStatic
        fun thinkingLevelModelIds(): List<String> = listOf(
            GoogleGenAiModels.GEMINI_4_HYDROGEN,
            GoogleGenAiModels.GEMINI_4_NEON,
            GoogleGenAiModels.GEMINI_4_CARBON,
            GoogleGenAiModels.GEMINI_4_ARGON,
            GoogleGenAiModels.GEMINI_3_8_FLASH,
            GoogleGenAiModels.GEMINI_3_6_FLASH,
            GoogleGenAiModels.GEMINI_3_5_FLASH_LITE,
            GoogleGenAiModels.GEMINI_3_5_FLASH,
            GoogleGenAiModels.GEMINI_3_1_PRO_PREVIEW,
            GoogleGenAiModels.GEMINI_3_1_PRO_PREVIEW_CUSTOMTOOLS,
            GoogleGenAiModels.GEMINI_3_FLASH_PREVIEW,
            GoogleGenAiModels.GEMINI_3_1_FLASH_LITE,
            GoogleGenAiModels.GEMINI_3_1_FLASH_LITE_PREVIEW,
        )
    }
}
