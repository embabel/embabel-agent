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
package com.embabel.agent.config.models.deepseek

import com.embabel.agent.api.models.DeepSeekModels
import com.embabel.agent.autoconfigure.models.deepseek.AgentDeepSeekAutoConfiguration
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.LlmOptions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import java.time.Duration
import java.time.Instant

/**
 * A DeepSeek V4 call is priced at DeepSeek's published peak cache-miss input and output rates, so a
 * cost budget never counts less than DeepSeek bills. Off-peak rates are half of peak.
 * Expected dollars are from https://api-docs.deepseek.com/quick_start/pricing (peak column).
 */
class DeepSeekV4PricingTest {

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        // model, prompt tokens, completion tokens, expected USD
        "${DeepSeekModels.DEEPSEEK_V4_FLASH}, 1000000, 0, 0.30",
        "${DeepSeekModels.DEEPSEEK_V4_FLASH}, 0, 1000000, 1.20",
        "${DeepSeekModels.DEEPSEEK_V4_PRO}, 1000000, 0, 1.32",
        "${DeepSeekModels.DEEPSEEK_V4_PRO}, 0, 1000000, 3.96",
        "${DeepSeekModels.DEEPSEEK_V4_PRO}, 1000000, 1000000, 5.28",
    )
    fun `a call is priced at the published peak rate`(
        model: String,
        promptTokens: Int,
        completionTokens: Int,
        expectedUsd: Double,
    ) {
        val sharedBuilder = RestClient.builder()
        val server = MockRestServiceServer.bindTo(sharedBuilder).build()
        server.expect(requestTo("$BASE_URL/chat/completions"))
            .andRespond(withSuccess(completion(model, promptTokens, completionTokens), MediaType.APPLICATION_JSON))

        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AgentDeepSeekAutoConfiguration::class.java))
            .withBean("aiModelRestClientBuilder", RestClient.Builder::class.java, { sharedBuilder })
            // Both spellings: the configuration reads the environment variables first.
            .withPropertyValues(
                "DEEPSEEK_API_KEY=test-key",
                "DEEPSEEK_BASE_URL=$BASE_URL",
                "embabel.agent.platform.models.deepseek.api-key=test-key",
                "embabel.agent.platform.models.deepseek.base-url=$BASE_URL",
                "embabel.agent.platform.models.deepseek.max-attempts=1",
            )
            .run { context ->
                val llm = context.getBeansOfType(SpringAiLlmService::class.java).values.single { it.name == model }
                val usage = llm.createMessageSender(LlmOptions()).call(listOf(UserMessage("hi")), emptyList()).usage!!
                server.verify()

                val invocation = LlmInvocation(
                    llmMetadata = llm,
                    usage = usage,
                    timestamp = Instant.now(),
                    runningTime = Duration.ZERO,
                )
                assertEquals(expectedUsd, invocation.cost(), 1e-9)
            }
    }

    private companion object {
        const val BASE_URL = "https://api.deepseek.test"

        fun completion(model: String, promptTokens: Int, completionTokens: Int) = """
            {"id":"cmpl-test","object":"chat.completion","created":1700000000,"model":"$model",
            "usage":{"prompt_tokens":$promptTokens,"completion_tokens":$completionTokens,
            "total_tokens":${promptTokens + completionTokens},"prompt_cache_hit_tokens":0,
            "prompt_cache_miss_tokens":$promptTokens},
            "choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"OK"}}]}
        """.trimIndent()
    }
}
