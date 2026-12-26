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
package com.embabel.common.ai.model

import com.embabel.common.util.EmbabelObjectMapperHolder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class LlmOptionsReasoningEffortJsonTest {

    private val mapper = EmbabelObjectMapperHolder.createDefault().get()

    @Test
    fun `unset reasoningEffort is omitted from JSON so older strict readers do not fail`() {
        val json = mapper.writeValueAsString(LlmOptions(model = "gpt-5.5"))
        val tree = mapper.readTree(json)

        assertFalse(
            tree.has("reasoningEffort"),
            "Unset reasoningEffort must be omitted rather than serialized as null: $json",
        )
        assertNull(mapper.readValue(json, LlmOptions::class.java).reasoningEffort)
    }

    @Test
    fun `configured reasoningEffort round-trips through JSON`() {
        val original = LlmOptions(model = "gpt-5.5").withReasoningEffort(ReasoningEffort.HIGH)
        val json = mapper.writeValueAsString(original)
        val restored = mapper.readValue(json, LlmOptions::class.java)

        assertEquals(ReasoningEffort.HIGH, restored.reasoningEffort)
    }
}
