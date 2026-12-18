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
package com.embabel.agent.config.models.openai.custom

import com.embabel.common.ai.model.LlmOptionsProperties
import com.embabel.common.util.ObjectProviders
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.support.DefaultListableBeanFactory

class OpenAiCustomModelsConfigApiKeyTest {

    @Test
    fun `a blank OPENAI_CUSTOM_API_KEY with a blank configured api-key fails fast`() {
        val e = assertThrows<IllegalStateException> {
            OpenAiCustomModelsConfig(
                envBaseUrl = "http://compatible.example",
                envApiKey = "",
                envCustomModels = null,
                envCompletionsPath = null,
                envEmbeddingsPath = null,
                observationRegistry = ObjectProviders.empty(),
                properties = OpenAiCustomProperties().apply { apiKey = "  " },
                llmOptionsProperties = LlmOptionsProperties(),
                configurableBeanFactory = DefaultListableBeanFactory(),
                restClientBuilder = ObjectProviders.empty(),
                webClientBuilder = ObjectProviders.empty(),
            )
        }
        assertTrue(e.message!!.contains("OPENAI_CUSTOM_API_KEY"))
    }
}
