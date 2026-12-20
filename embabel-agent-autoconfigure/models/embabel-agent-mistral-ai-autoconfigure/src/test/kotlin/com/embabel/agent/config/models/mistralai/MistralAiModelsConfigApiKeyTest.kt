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
package com.embabel.agent.config.models.mistralai

import com.embabel.common.util.ObjectProviders
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.support.DefaultListableBeanFactory

/**
 * Docker Compose and similar tools pass `MISTRAL_API_KEY=${MISTRAL_API_KEY:-}`, so the variable is often
 * set but empty. A blank value must count as absent, like the Z.ai, DashScope and MiniMax configs do.
 */
class MistralAiModelsConfigApiKeyTest {

    private fun config(envApiKey: String?, propertyApiKey: String?) =
        MistralAiModelsConfig(
            envBaseUrl = null,
            envApiKey = envApiKey,
            properties = MistralAiProperties().apply { apiKey = propertyApiKey },
            observationRegistry = ObjectProviders.empty(),
            configurableBeanFactory = DefaultListableBeanFactory(),
            restClientBuilderProvider = ObjectProviders.empty(),
            webClientBuilderProvider = ObjectProviders.empty(),
            httpReadTimeout = "5m",
            httpConnectTimeout = "25s",
            httpUseReactorNetty = "true",
        )

    /** The key is private; reading it here leaves the API as it is. */
    private fun apiKeyOf(config: Any): Any? =
        MistralAiModelsConfig::class.java.getDeclaredField("apiKey")
            .apply { isAccessible = true }
            .get(config)

    @Test
    fun `a blank MISTRAL_API_KEY falls back to the configured api-key`() {
        listOf("", "   ").forEach { blank ->
            assertEquals("property-key", apiKeyOf(config(envApiKey = blank, propertyApiKey = "property-key")))
        }
    }

    @Test
    fun `a blank MISTRAL_API_KEY with no configured api-key fails fast`() {
        val e = assertThrows<IllegalStateException> { config(envApiKey = "", propertyApiKey = null) }
        assertTrue(e.message!!.contains("MISTRAL_API_KEY"))
    }

    @Test
    fun `a blank MISTRAL_API_KEY with a blank configured api-key fails fast`() {
        val e = assertThrows<IllegalStateException> { config(envApiKey = "", propertyApiKey = "  ") }
        assertTrue(e.message!!.contains("MISTRAL_API_KEY"))
    }

    @Test
    fun `a set MISTRAL_API_KEY still takes precedence over the configured api-key`() {
        assertEquals("env-key", apiKeyOf(config(envApiKey = "env-key", propertyApiKey = "property-key")))
    }
}
