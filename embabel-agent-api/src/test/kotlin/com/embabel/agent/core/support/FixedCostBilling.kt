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
package com.embabel.agent.core.support

import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.core.Usage
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.ai.model.PricingModel
import java.time.Duration
import java.time.Instant
import org.springframework.ai.chat.metadata.Usage as SpringAiUsage

/**
 * Records one LLM call on this process that costs exactly [cost] and reports [usage], so aggregation
 * tests can pin round totals without choosing token prices.
 */
internal fun AbstractAgentProcess.recordFixedBilling(
    cost: Double,
    usage: Usage = Usage(0, 0, null),
    modelName: String = "fixed-cost-llm",
) {
    val pricing = object : PricingModel {
        override fun usdPerInputToken(): Double = 0.0
        override fun usdPerOutputToken(): Double = 0.0
        override fun costOf(usage: SpringAiUsage): Double = cost
    }
    recordLlmInvocation(
        LlmInvocation(
            llmMetadata = LlmMetadata(name = modelName, provider = "test", pricingModel = pricing),
            usage = usage,
            timestamp = Instant.now(),
            runningTime = Duration.ZERO,
        ),
    )
}
