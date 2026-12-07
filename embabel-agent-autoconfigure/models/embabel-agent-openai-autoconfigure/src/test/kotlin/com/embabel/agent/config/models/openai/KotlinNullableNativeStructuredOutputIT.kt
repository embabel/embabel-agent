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
import com.embabel.common.ai.converters.parseJsonSchema
import com.embabel.common.ai.converters.requiredFieldNames
import com.embabel.common.ai.model.LlmOptions
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Profile
import org.springframework.test.context.ActiveProfiles

@Profile("kotlin-nullable-native-output-test")
@ConfigurationPropertiesScan(basePackages = ["com.embabel.agent"])
@ComponentScan(basePackages = ["com.embabel.agent"])
class KotlinNullableNativeOutputTestConfig

/** The Kotlin result class from the report that DEFAULT mode used to send down the prompt path. */
data class NicknamedPerson(val name: String, val nickname: String?)

/**
 * A Kotlin `T?` property used to switch native structured output off in DEFAULT mode, because it
 * was left out of `required`. This checks both OpenAI transports accept the nullable-union schema
 * and bind `null` and a value.
 *
 * Embabel also puts the schema in the prompt, so a correct object alone does not prove the native
 * path ran. The OpenAI configurer's debug line, which carries the schema it sends, does.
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
class KotlinNullableNativeStructuredOutputIT(
    @param:Autowired private val ai: Ai,
) {

    @Test
    fun `gpt-6-luna over the Responses API binds a nickname natively`() {
        val person = nativeCall(OpenAiModels.GPT_6_LUNA, "Robert Smith, known to friends as Bobby, joined today.")

        assertThat(person.name).contains("Robert")
        assertThat(person.nickname).isEqualTo("Bobby")
    }

    @Test
    fun `gpt-6-luna over the Responses API binds a missing nickname as null natively`() {
        val person = nativeCall(OpenAiModels.GPT_6_LUNA, "Alice Johnson joined today.")

        assertThat(person.name).contains("Alice")
        assertThat(person.nickname).isNull()
    }

    @Test
    fun `gpt-4_1-mini over Chat Completions binds a nickname natively`() {
        val person = nativeCall(OpenAiModels.GPT_41_MINI, "Robert Smith, known to friends as Bobby, joined today.")

        assertThat(person.name).contains("Robert")
        assertThat(person.nickname).isEqualTo("Bobby")
    }

    @Test
    fun `gpt-4_1-mini over Chat Completions binds a missing nickname as null natively`() {
        val person = nativeCall(OpenAiModels.GPT_41_MINI, "Alice Johnson joined today.")

        assertThat(person.name).contains("Alice")
        assertThat(person.nickname).isNull()
    }

    /**
     * Runs createObject with no native-output option, so the mode is DEFAULT, and asserts the
     * OpenAI configurer applied a schema with `nickname` required and typed `["string", "null"]`.
     */
    private fun nativeCall(model: String, text: String): NicknamedPerson {
        val configurerLog = LoggerFactory.getLogger(CONFIGURER_LOGGER) as Logger
        val previousLevel = configurerLog.level
        val events = ListAppender<ILoggingEvent>().apply { start() }
        configurerLog.level = Level.DEBUG
        configurerLog.addAppender(events)
        val person = try {
            ai.withLlm(LlmOptions.withModel(model)).createObject(
                "Extract the person's full name and nickname. Use null when no nickname is given. $text",
                NicknamedPerson::class.java,
            )
        } finally {
            configurerLog.detachAppender(events)
            configurerLog.level = previousLevel
        }

        val applied = events.list.lastOrNull { it.message.startsWith("Applying OpenAI response_format") }
        assertThat(applied).describedAs("native response_format applied for $model").isNotNull
        val schema = parseJsonSchema(applied!!.argumentArray[1].toString())!!
        assertThat(schema.requiredFieldNames()).containsExactlyInAnyOrder("name", "nickname")
        assertThat(schema.path("properties").path("nickname").path("type").values().map { it.asString() })
            .containsExactlyInAnyOrder("string", "null")
        return person
    }

    private companion object {
        const val CONFIGURER_LOGGER = "com.embabel.agent.config.models.openai.OpenAiNativeStructuredOutputConfigurer"
    }
}
