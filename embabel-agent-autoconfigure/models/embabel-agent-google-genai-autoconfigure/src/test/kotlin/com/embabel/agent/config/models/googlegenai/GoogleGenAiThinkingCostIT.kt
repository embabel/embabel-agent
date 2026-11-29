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
import com.embabel.agent.api.common.streaming.asStreaming
import com.embabel.agent.api.event.AgentProcessEvent
import com.embabel.agent.api.event.AgenticEventListener
import com.embabel.agent.api.event.LlmInvocationEvent
import com.embabel.agent.api.models.GoogleGenAiModels
import com.embabel.agent.autoconfigure.models.googlegenai.AgentGoogleGenAiAutoConfiguration
import com.embabel.agent.core.LlmInvocation
import com.embabel.common.ai.model.PerTokenPricingModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Thinking tokens and cost with a real Gemini model.
 *
 * Gemini reports its thinking apart from the completion, in `thoughtsTokenCount`. It is counted in the completion, as
 * OpenAI and Anthropic count it, and billed as output. Before, a call's cost left it out.
 */
@SpringBootTest(
    properties = [
        "embabel.models.default-llm=${GoogleGenAiModels.GEMINI_3_8_FLASH}",
        "embabel.agent.platform.models.googlegenai.max-attempts=1",
        "embabel.agent.platform.models.googlegenai.api-key=\${GOOGLE_API_KEY:\${GEMINI_API_KEY:dummy-key-for-context-loading}}",
        "spring.main.allow-bean-definition-overriding=true",
    ]
)
@ActiveProfiles("google-genai-chat-test")
@Import(
    GoogleGenAiChatTestConfig::class,
    AgentGoogleGenAiAutoConfiguration::class,
    GoogleGenAiThinkingCostIT.InvocationListenerConfig::class,
)
@EnabledIfEnvironmentVariable(
    named = "GEMINI_API_KEY",
    matches = ".+",
    disabledReason = "Live Google GenAI integration test requires GEMINI_API_KEY",
)
class GoogleGenAiThinkingCostIT(
    @param:Autowired private val ai: Ai,
    @param:Autowired private val listener: InvocationListener,
) {

    private val question = "A bat and a ball cost 1.10 dollars in total. The bat costs 1.00 dollar more than the ball. " +
        "How many cents does the ball cost? Reply with the number only."

    private val logger = LoggerFactory.getLogger(GoogleGenAiThinkingCostIT::class.java)

    @Test
    fun `thinking is counted in the completion and billed as output`() {
        listener.reset()

        ai.withLlm(MODEL).generateText(question)

        assertThinkingBilled()
    }

    @Test
    fun `streamed thinking is counted in the completion and billed as output`() {
        listener.reset()

        val answer = ai.withLlm(MODEL).asStreaming().withPrompt(question).generateStream()
            .collectList().block(Duration.ofSeconds(120))!!.joinToString("")
        logger.info("streamed answer: '{}'", answer)

        assertThinkingBilled()
    }

    @Test
    fun `a cache hit is billed at the cache price`() {
        listener.reset()

        // A cold cache takes a few seconds to fill: ask until a call hits it.
        for (attempt in 1..6) {
            askWithLongPrompt(1)
            if (listener.invocations().any { it.usage.billableUsage!!.cacheReadInputTokens > 0 }) break
            Thread.sleep(5_000)
        }

        logUsage()
        assertThinkingIsPartOfOutput()
        val cached = listener.invocations().filter { (it.usage.billableUsage!!.cacheReadInputTokens) > 0 }
        assertTrue(cached.isNotEmpty(), "Gemini caches a long repeated prompt implicitly: a call must report cache reads")
        cached.forEach { invocation ->
            val usage = invocation.usage
            val billable = usage.billableUsage!!
            assertEquals(usage.cacheReadInputTokens, billable.cacheReadInputTokens)
            val pricing = invocation.llmMetadata.pricingModel as PerTokenPricingModel
            assertEquals(
                (billable.inputTokens * pricing.usdPer1mInputTokens +
                    billable.cacheReadInputTokens * pricing.usdPer1mCacheReadInputTokens!! +
                    billable.outputTokens * pricing.usdPer1mOutputTokens) / 1_000_000,
                invocation.cost(), 1e-12, "Cache reads are billed at the cache price",
            )
            assertTrue(invocation.cost() < pricing.costOf(usage.promptTokens!!, usage.completionTokens!!),
                "A call that hit the cache must cost less than its whole prompt at the input price")
        }
    }

    @Test
    fun `a tool call's tokens are counted in the prompt and the completion`() {
        val question = "What is 1234 + 5678? Use the add tool."
        listener.reset()
        ai.withLlm(MODEL).generateText(question)
        val promptWithoutTool = listener.invocations().first().usage.promptTokens!!

        listener.reset()
        val adder = Adder()
        ai.withLlm(MODEL).withToolObject(adder).generateText(question)

        assertTrue(adder.called, "The model must call the tool")
        val calls = listener.invocations()
        assertTrue(calls.size >= 2, "A tool call takes one call for the tool and one for the answer")
        logUsage()
        val toolCall = calls.first().usage
        assertTrue(toolCall.promptTokens!! > promptWithoutTool, "The tool definition is counted in the prompt")
        assertTrue(toolCall.completionTokens!! > 0, "The tool call is counted in the completion")
        assertTrue(calls.last().usage.promptTokens!! > toolCall.promptTokens!!,
            "The tool call and its result are counted in the next prompt")
        assertThinkingIsPartOfOutput()
    }

    private fun logUsage() = listener.invocations().forEach {
        logger.info("{} usage: prompt={}, completion={}, billable={}, cost={}",
            MODEL, it.usage.promptTokens, it.usage.completionTokens, it.usage.billableUsage, it.cost())
    }

    private fun assertThinkingIsPartOfOutput() {
        assertTrue(listener.invocations().isNotEmpty(), "At least one LlmInvocationEvent must fire for the real call")
        listener.invocations().forEach {
            val billable = it.usage.billableUsage!!
            assertTrue(billable.thinkingTokens <= billable.outputTokens, "The thinking is a part of the output")
        }
    }

    private fun askWithLongPrompt(times: Int) = repeat(times) {
        ai.withLlm(MODEL).withSystemPrompt(LONG_PROMPT)
            .generateText("How many clauses are there? Reply with the number only. ($it)")
    }

    private fun assertThinkingBilled() {
        val invocations = listener.invocations()
        assertTrue(invocations.isNotEmpty(), "At least one LlmInvocationEvent must fire for the real call")
        for (invocation in invocations) {
            val usage = invocation.usage
            logger.info(
                "{} usage: prompt={}, completion={}, thinking={}, cost={}",
                MODEL, usage.promptTokens, usage.completionTokens, usage.billableUsage?.thinkingTokens, invocation.cost(),
            )
            val pricing = invocation.llmMetadata.pricingModel!!
            assertEquals(
                pricing.costOf(usage.promptTokens!!, usage.completionTokens!!), invocation.cost(), 1e-12,
                "The cost must be the prompt and the completion at their prices",
            )
            assertTrue((usage.billableUsage?.thinkingTokens ?: 0) <= usage.completionTokens!!, "The thinking is a part of the completion")
        }
        val thought = invocations.filter { (it.usage.billableUsage?.thinkingTokens ?: 0) > 0 }
        assertTrue(thought.isNotEmpty(), "Gemini thinks on a reasoning question: a call must report its thinking")
        thought.forEach { invocation ->
            val usage = invocation.usage
            val answerOnly = invocation.llmMetadata.pricingModel!!
                .costOf(usage.promptTokens!!, usage.completionTokens!! - usage.billableUsage!!.thinkingTokens)
            assertTrue(invocation.cost() > answerOnly, "A call that thought must cost more than its answer alone")
        }
    }

    companion object {
        /** About 10,000 tokens: long enough for Gemini's implicit cache. */
        private val LONG_PROMPT = (0 until 400).joinToString(" ") {
            "Clause $it: the lender may adjust the rate on day $it only if the borrower agrees in writing."
        }
        private const val MODEL = GoogleGenAiModels.GEMINI_3_8_FLASH
    }

    class Adder {
        @Volatile
        var called = false

        @LlmTool(description = "Add two numbers. Always use this rather than adding them yourself.")
        fun add(a: Int, b: Int): Int {
            called = true
            return a + b
        }
    }

    /** Exposes an [InvocationListener] bean, auto-discovered by embabel. */
    @Configuration
    class InvocationListenerConfig {
        @Bean
        fun invocationListener() = InvocationListener()
    }

    /** Keeps each [LlmInvocation] a real call records. */
    class InvocationListener : AgenticEventListener {

        private val received = CopyOnWriteArrayList<LlmInvocation>()

        override fun onProcessEvent(event: AgentProcessEvent) {
            if (event is LlmInvocationEvent) received += event.invocation
        }

        fun invocations(): List<LlmInvocation> = received.toList()

        fun reset() = received.clear()
    }
}
