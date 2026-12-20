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

import com.embabel.agent.api.models.OpenAiModels
import com.embabel.agent.openai.Gpt5ChatOptionsConverter
import com.embabel.agent.openai.OpenAiClientTimeouts
import com.embabel.agent.openai.OpenAiReasoningEffortOptionsConverter
import com.embabel.agent.openai.StandardOpenAiOptionsConverter
import com.embabel.agent.openai.withOpenAiReasoningEffort
import com.embabel.common.ai.model.LlmOptions
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.common.ai.model.LlmOptionsProperties
import com.embabel.common.util.ObjectProviders
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.ByteArrayResource
import org.springframework.core.io.ResourceLoader

/**
 * The catalog decides the transport; this is where that decision reaches production wiring.
 * The tests below drive the real registration path without network calls, so a
 * regression in either direction shows up here rather than as a 404 in front of a user.
 *
 * @see <a href="https://github.com/embabel/embabel-agent/issues/1758">Issue 1758</a>
 */
class OpenAiModelsConfigRoutingTest {

    private val catalog = """
        models:
          - name: proModel
            model_id: gpt-5.5-pro
            api_format: RESPONSES
            special_handling:
              supports_temperature: false
              supports_top_p: false
              supports_frequency_penalty: false
              supports_presence_penalty: false
              uses_max_completion_tokens: true
          - name: chatModel
            model_id: gpt-4o-mini
    """.trimIndent()

    @Test
    fun `a RESPONSES model is wired onto the Responses adapter`() {
        assertInstanceOf(
            OpenAiResponsesChatModel::class.java,
            registeredLlms()["proModel"]?.chatModel,
            "A pro model left on the Chat Completions client 404s on every call",
        )
    }

    @Test
    fun `every other model keeps the Spring AI chat client`() {
        assertInstanceOf(
            OpenAiChatModel::class.java,
            registeredLlms()["chatModel"]?.chatModel,
            "Rerouting a working model onto the adapter changes its behaviour for no reason",
        )
    }

    @Test
    fun `configured response storage is applied to catalog Responses models`() {
        for (store in listOf(false, true)) {
            ApplicationContextRunner()
                .withUserConfiguration(OpenAiPropertiesBinding::class.java)
                .withPropertyValues("embabel.agent.platform.models.openai.responses-store=$store")
                .run { context ->
                    val properties = context.getBean(OpenAiProperties::class.java)
                    assertEquals(store, properties.responsesStore)

                    val llms = registeredLlms(properties = properties)
                    val responsesOptions = llms.getValue("proModel").chatModel.defaultOptions as OpenAiChatOptions
                    val chatOptions = llms.getValue("chatModel").chatModel.defaultOptions as OpenAiChatOptions
                    assertEquals(store, responsesOptions.extraBody?.get(OpenAiResponsesOptions.STORE))
                    assertEquals(null, chatOptions.extraBody?.get(OpenAiResponsesOptions.STORE))
                }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(OpenAiProperties::class)
    class OpenAiPropertiesBinding

    @Test
    fun `a model transport can be overridden for application compatibility`() {
        val properties = OpenAiProperties().apply {
            apiFormatOverrides = mapOf(OpenAiModels.GPT_55_PRO to OpenAiApiFormat.CHAT_COMPLETIONS)
        }

        assertInstanceOf(
            OpenAiChatModel::class.java,
            registeredLlms(properties = properties)["proModel"]?.chatModel,
            "An application must be able to retain streaming when a model supports both transports",
        )
    }

    /** Issue 2260: a cache rate set in the YAML entry must survive registration, not fall back to the input rate. */
    @Test
    fun `a registered model bills cache reads and writes at the rates its entry sets`() {
        val pricing = registeredLlms(
            inMemoryLoader(
                """
                models:
                  - name: cachedModel
                    model_id: gpt-6.2-astra
                    pricing_model:
                      usd_per1m_input_tokens: 8.00
                      usd_per1m_output_tokens: 40.00
                      usd_per1m_cache_read_input_tokens: 0.40
                      usd_per1m_cache_write_input_tokens: 10.00
                      usd_per1m_cache_write_long_input_tokens: 15.00
                """.trimIndent()
            )
        ).getValue("cachedModel").pricingModel!!

        assertEquals(0.40 / 1_000_000, pricing.usdPerCacheReadInputToken(), 1e-15)
        assertEquals(10.00 / 1_000_000, pricing.usdPerCacheWriteInputToken(), 1e-15)
        assertEquals(15.00 / 1_000_000, pricing.usdPerCacheWriteLongInputToken(), 1e-15)
    }

    /**
     * The transport switch sits next to the converter switch in `createOpenAiLlm`, and both read
     * the same model definition. Keeping this assertion alongside the transport one pins that
     * adding the first did not disturb the second.
     */
    @Test
    fun `special handling still selects the options converter independently of transport`() {
        val llms = registeredLlms()

        // Every model's converter is wrapped to carry the per-call timeout, here the unconfigured default.
        val timeouts = OpenAiClientTimeouts.DEFAULT
        assertEquals(
            timeouts.optionsConverter(OpenAiReasoningEffortOptionsConverter(Gpt5ChatOptionsConverter)),
            llms["proModel"]?.optionsConverter,
        )
        assertEquals(
            timeouts.optionsConverter(OpenAiReasoningEffortOptionsConverter(StandardOpenAiOptionsConverter)),
            llms["chatModel"]?.optionsConverter,
        )
    }

    @Test
    fun `OpenAI models forward a configured reasoning effort`() {
        val options = LlmOptions().withOpenAiReasoningEffort("low")

        registeredLlms().values.forEach { llm ->
            val converted = llm.optionsConverter.convertOptions(options, llm.name) as OpenAiChatOptions
            assertEquals("low", converted.reasoningEffort, llm.name)
        }
    }

    @Test
    fun `both models are registered under their catalog names`() {
        assertEquals(setOf("proModel", "chatModel"), registeredLlms().keys)
    }

    /**
     * The same registration path, driven by the catalog that actually ships rather than the
     * synthetic one above. That one proves the switch works; this proves the shipped entries reach
     * it. Neither needs a Spring context or the network, so both run on every build.
     */
    @Nested
    inner class ShippedCatalog {

        private val shipped = registeredLlms(OpenAiModelLoader())

        /**
         * Every entry, rather than a list of the names that happened to be new: the invariant is
         * that the catalog and the registry cannot drift, and it holds for models not yet written.
         */
        @Test
        fun `every catalog entry becomes a bean`() {
            val declared = OpenAiModelLoader().loadAutoConfigMetadata().effectiveModels().map { it.name }

            assertEquals(declared.toSet(), shipped.keys)
        }

        /**
         * Input, cache read and cache write rates typed from developers.openai.com/api/docs/models/<model-id>,
         * 2026-12-10, per 1M tokens. A null write means the page lists none, so writes bill at input.
         */
        @Test
        fun `GPT-6 and GPT-5-6 models bill cache tokens at the published rates`() {
            data class Rates(val input: Double, val read: Double, val write: Double?)
            val published = mapOf(
                "gpt6astra" to Rates(10.0, 1.0, 12.5),
                "gpt6sol" to Rates(2.0, 0.2, 2.5),
                "gpt6luna" to Rates(0.10, 0.01, 0.125),
                "gpt61sol" to Rates(2.0, 0.1, 2.5),
                "gpt61terra" to Rates(1.0, 0.05, 1.25),
                "gpt62astra" to Rates(8.0, 0.4, 10.0),
                "gpt62sol" to Rates(2.0, 0.1, 2.5),
                "gpt56sol" to Rates(5.0, 0.5, 6.25),
                "gpt56terra" to Rates(2.0, 0.2, null),
                "gpt56luna" to Rates(0.20, 0.02, null),
            )
            published.forEach { (name, rates) ->
                val pricing = shipped.getValue(name).pricingModel!!
                assertEquals(rates.input / 1_000_000, pricing.usdPerInputToken(), 1e-15, "$name input")
                assertEquals(rates.read / 1_000_000, pricing.usdPerCacheReadInputToken(), 1e-15, "$name read")
                assertEquals(
                    (rates.write ?: rates.input) / 1_000_000,
                    pricing.usdPerCacheWriteInputToken(), 1e-15, "$name write",
                )
            }
        }

        @Test
        fun `the pro tier is wired onto the Responses adapter`() {
            assertInstanceOf(
                OpenAiResponsesChatModel::class.java,
                shipped.values.single { it.name == "gpt-5.5-pro" }.chatModel,
                "gpt-5.5-pro left on the Chat Completions client fails on every call",
            )
        }
    }

    /** Runs the real bean-registration path and returns the LLM services it registered. */
    private fun registeredLlms(
        modelLoader: OpenAiModelLoader = inMemoryLoader(catalog),
        properties: OpenAiProperties = OpenAiProperties(),
    ): Map<String, SpringAiLlmService> {
        val registered = mutableMapOf<String, Any>()
        val beanFactory = mockk<ConfigurableBeanFactory>()
        every { beanFactory.registerSingleton(any(), any()) } answers {
            registered[firstArg()] = secondArg()
        }

        OpenAiModelsConfig(
            envBaseUrl = null,
            envApiKey = "test-key",
            envCompletionsPath = null,
            envEmbeddingsPath = null,
            observationRegistry = ObjectProviders.empty(),
            restClientBuilder = ObjectProviders.empty(),
            properties = properties,
            llmOptionsProperties = LlmOptionsProperties(),
            configurableBeanFactory = beanFactory,
            modelLoader = modelLoader,
            webClientBuilder = ObjectProviders.empty(),
        ).openAiModelsInitializer()

        // The shipped catalog also registers embedding services, which are not LLMs.
        return registered
            .mapNotNull { (name, bean) -> (bean as? SpringAiLlmService)?.let { name to it } }
            .toMap()
    }

    private fun inMemoryLoader(yaml: String): OpenAiModelLoader {
        val resource = ByteArrayResource(yaml.toByteArray())
        val resourceLoader = object : ResourceLoader {
            override fun getResource(location: String) = resource
            override fun getClassLoader(): ClassLoader = javaClass.classLoader
        }
        return OpenAiModelLoader(resourceLoader, "memory:routing-test.yml")
    }
}
