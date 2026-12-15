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
package com.embabel.agent.spi.support.nativeoutput

import com.embabel.agent.spi.loop.LlmMessageRequest
import com.embabel.agent.spi.loop.NativeStructuredOutputRequest
import com.embabel.agent.spi.loop.StructuredOutputRequest
import com.embabel.chat.UserMessage
import com.embabel.common.ai.autoconfig.NativeStructuredOutputCapability
import com.embabel.common.ai.autoconfig.NativeSupport
import com.embabel.common.ai.converters.JacksonOutputConverter
import com.embabel.common.ai.model.NativeStructuredOutputMode
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

class NativeStructuredOutputSupportTest {

    @Nested
    inner class PolicyTests {

        @Test
        fun `uses native structured output for compatible flat objects`() {
            val nativeSupport = nativeSupport(true)
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "name": { "type": "string" },
                        "temperature": { "type": "integer" }
                      },
                      "required": ["name", "temperature"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            )

            assertThat(nativeSupport.shouldUseNativeStructuredOutput(request)).isTrue()
        }

        @Test
        fun `disables native structured output when mode is disabled`() {
            val nativeSupport = nativeSupport(true)
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "name": { "type": "string" }
                      },
                      "required": ["name"],
                      "additionalProperties": false
                    }
                """.trimIndent(),
                mode = NativeStructuredOutputMode.DISABLED,
            )

            assertThat(nativeSupport.shouldUseNativeStructuredOutput(request)).isFalse()
        }

        @Test
        fun `disables native structured output when capability is off`() {
            val nativeSupport = nativeSupport(false)
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "name": { "type": "string" }
                      },
                      "required": ["name"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            )

            assertThat(nativeSupport.shouldUseNativeStructuredOutput(request)).isFalse()
        }

        @Test
        fun `disables native structured output when request has no native metadata`() {
            val request = LlmMessageRequest(
                messages = listOf(UserMessage("prompt")),
                tools = emptyList(),
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isFalse()
        }

        @Test
        fun `rejects invalid schemas`() {
            val request = nativeRequest("{ not-json")

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isFalse()
        }

        @Test
        fun `rejects object schemas missing required properties`() {
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "name": { "type": "string" }
                      },
                      "additionalProperties": false
                    }
                """.trimIndent()
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isFalse()
        }

        @Test
        fun `uses native structured output for compatible nested objects`() {
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "month": {
                          "type": "object",
                          "properties": {
                            "name": { "type": "string" }
                          },
                          "required": ["name"],
                          "additionalProperties": false
                        }
                      },
                      "required": ["month"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isTrue()
        }

        @Test
        fun `uses native structured output for arrays of primitive values`() {
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "names": {
                          "type": "array",
                          "items": { "type": "string" }
                        }
                      },
                      "required": ["names"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isTrue()
        }

        @Test
        fun `ENABLED mode bypasses schema compatibility check`() {
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "name": { "type": "string" }
                      },
                      "additionalProperties": false
                    }
                """.trimIndent(),
                mode = NativeStructuredOutputMode.ENABLED,
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isTrue()
        }

        @Test
        fun `DEFAULT mode still rejects incompatible schemas`() {
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "name": { "type": "string" }
                      },
                      "additionalProperties": false
                    }
                """.trimIndent(),
                mode = NativeStructuredOutputMode.DEFAULT,
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isFalse()
        }

        @Test
        fun `DEFAULT mode uses native output for a Kotlin data class with a nullable property`() {
            val schema = JacksonOutputConverter(Person::class.java, jacksonObjectMapper()).getJsonSchema()

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(schema))).isTrue()
        }

        @Test
        fun `rejects object schemas with additionalProperties schema`() {
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "name": { "type": "string" }
                      },
                      "required": ["name"],
                      "additionalProperties": { "type": "string" }
                    }
                """.trimIndent()
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isFalse()
        }
    }

    @Nested
    inner class ArrayCompatibilityTests {

        @Test
        fun `accepts array of objects with valid item schema`() {
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "items": {
                          "type": "array",
                          "items": {
                            "type": "object",
                            "properties": {
                              "name": { "type": "string" }
                            },
                            "required": ["name"],
                            "additionalProperties": false
                          }
                        }
                      },
                      "required": ["items"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isTrue()
        }

        @Test
        fun `rejects array of objects when item schema has unsupported keyword`() {
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "items": {
                          "type": "array",
                          "items": {
                            "${'$'}ref": "#/definitions/Item"
                          }
                        }
                      },
                      "required": ["items"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isFalse()
        }

        @Test
        fun `rejects nested arrays`() {
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "matrix": {
                          "type": "array",
                          "items": {
                            "type": "array",
                            "items": { "type": "string" }
                          }
                        }
                      },
                      "required": ["matrix"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isFalse()
        }

        @Test
        fun `accepts array of primitive values`() {
            val request = nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "names": {
                          "type": "array",
                          "items": { "type": "string" }
                        }
                      },
                      "required": ["names"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            )

            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(request)).isTrue()
        }
    }

    @Nested
    inner class NullableUnionCompatibilityTests {

        @Test
        fun `accepts nullable string property`() {
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "name": { "type": ["string", "null"] }
                      },
                      "required": ["name"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isTrue()
        }

        @Test
        fun `accepts nullable integer property`() {
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "count": { "type": ["integer", "null"] }
                      },
                      "required": ["count"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isTrue()
        }

        @Test
        fun `accepts nullable number property`() {
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "score": { "type": ["number", "null"] }
                      },
                      "required": ["score"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isTrue()
        }

        @Test
        fun `accepts nullable boolean property`() {
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "active": { "type": ["boolean", "null"] }
                      },
                      "required": ["active"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isTrue()
        }

        @Test
        fun `accepts nullable object property with valid schema`() {
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "address": {
                          "type": ["object", "null"],
                          "properties": {
                            "city": { "type": "string" }
                          },
                          "required": ["city"],
                          "additionalProperties": false
                        }
                      },
                      "required": ["address"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isTrue()
        }

        @Test
        fun `rejects nullable array union`() {
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "tags": { "type": ["array", "null"] }
                      },
                      "required": ["tags"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isFalse()
        }

        @Test
        fun `rejects multi-type union beyond two elements`() {
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "value": { "type": ["string", "integer", "null"] }
                      },
                      "required": ["value"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isFalse()
        }

        @Test
        fun `rejects union without null`() {
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "value": { "type": ["string", "integer"] }
                      },
                      "required": ["value"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isFalse()
        }

        @Test
        fun `does not crash on double-null union type`() {
            // ["null","null"] — isValidNullableUnion used singleOrNull to avoid NoSuchElementException
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "value": { "type": ["null", "null"] }
                      },
                      "required": ["value"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isFalse()
        }
    }

    @Nested
    inner class ArrayItemsUnionCompatibilityTests {

        @Test
        fun `rejects array whose items have a non-nullable union type`() {
            // items with "type": ["string","integer"] must be rejected, not silently accepted
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "values": {
                          "type": "array",
                          "items": { "type": ["string", "integer"] }
                        }
                      },
                      "required": ["values"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isFalse()
        }

        @Test
        fun `accepts array whose items have a valid nullable union type`() {
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """
                    {
                      "type": "object",
                      "properties": {
                        "tags": {
                          "type": "array",
                          "items": { "type": ["string", "null"] }
                        }
                      },
                      "required": ["tags"],
                      "additionalProperties": false
                    }
                """.trimIndent()
            ))).isTrue()
        }
    }

    @Nested
    inner class MapAndUntypedCompatibilityTests {

        @Test
        fun `rejects closed object schema — type object with no properties`() {
            // A closed object without named properties, such as a Map from a customized generator
            // OpenAI strict mode requires a non-empty properties field; fall back to prompt-based
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """{"type":"object","additionalProperties":false}"""
            ))).isFalse()
        }

        @Test
        fun `rejects open Map schema — type object without properties`() {
            // JacksonOutputConverter emits {"type":"object"} for Map<String, Any>
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """{"type":"object"}"""
            ))).isFalse()
        }

        @Test
        fun `rejects typed Map schema — additionalProperties holds the value schema`() {
            // JacksonOutputConverter emits this for Map<String, Child>
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """{"type":"object","additionalProperties":{"type":"object","properties":{"count":{"type":"integer"}},"required":["count"],"additionalProperties":false}}"""
            ))).isFalse()
        }

        @Test
        fun `rejects empty schema — untyped Any or Object`() {
            // Any/Object with no schema annotation produces {} — no type, no properties
            assertThat(nativeSupport(true).shouldUseNativeStructuredOutput(nativeRequest(
                """{}"""
            ))).isFalse()
        }
    }

    data class Person(val name: String, val nickname: String?)

    private fun nativeSupport(supported: Boolean): NativeSupport =
        NativeSupport(
            structuredOutput = NativeStructuredOutputCapability(
                supported = supported,
            )
        )

    private fun nativeRequest(
        schema: String,
        mode: NativeStructuredOutputMode = NativeStructuredOutputMode.DEFAULT,
    ): LlmMessageRequest =
        LlmMessageRequest(
            messages = listOf(UserMessage("prompt")),
            tools = emptyList(),
            nativeStructuredOutputRequest = NativeStructuredOutputRequest(
                structuredOutputRequest = StructuredOutputRequest(
                    name = "Answer",
                    schema = schema,
                ),
                nativeStructuredOutputMode = mode,
            ),
        )
}
