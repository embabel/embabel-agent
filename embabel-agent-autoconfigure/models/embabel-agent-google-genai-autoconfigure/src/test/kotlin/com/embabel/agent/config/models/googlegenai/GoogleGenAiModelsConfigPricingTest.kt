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

import com.embabel.agent.api.models.GoogleGenAiModels
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.common.ai.model.PerTokenPricingModel
import com.embabel.common.util.ObjectProviders
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.support.DefaultListableBeanFactory

class GoogleGenAiModelsConfigPricingTest {

    @Test
    fun `an auto-configured model keeps the cache read price of its definition`() {
        val beanFactory = DefaultListableBeanFactory()
        GoogleGenAiModelsConfig(
            apiKey = "test-key",
            projectId = "",
            location = "",
            properties = GoogleGenAiProperties(),
            observationRegistry = ObjectProviders.empty(),
            configurableBeanFactory = beanFactory,
        ).googleGenAiModelsInitializer()

        val llm = beanFactory.getBeansOfType(SpringAiLlmService::class.java).values
            .single { it.name == GoogleGenAiModels.GEMINI_3_8_FLASH }
        assertEquals(0.075, (llm.pricingModel as PerTokenPricingModel).usdPer1mCacheReadInputTokens)
    }
}
