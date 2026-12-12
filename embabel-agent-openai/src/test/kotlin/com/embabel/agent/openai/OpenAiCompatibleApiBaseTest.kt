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
package com.embabel.agent.openai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class OpenAiCompatibleApiBaseTest {

    @Test
    fun `an explicit version is preserved`() {
        assertEquals(
            "http://localhost:12434/engines/v3",
            openAiCompatibleApiBase("http://localhost:12434/engines/v3", "v1"),
        )
        assertEquals(
            "http://localhost:12434/engines/v3",
            openAiCompatibleApiBase("http://localhost:12434/engines/v3/", "v1"),
        )
    }

    @Test
    fun `a configured version is appended`() {
        assertEquals(
            "http://localhost:1234/v5",
            openAiCompatibleApiBase("http://localhost:1234", "v5"),
        )
        assertEquals(
            "http://localhost:1234/v5",
            openAiCompatibleApiBase("http://localhost:1234/", "v5"),
        )
    }

    @Test
    fun `a leading slash on the version is ignored`() {
        assertEquals(
            "http://localhost:1234/v1",
            openAiCompatibleApiBase("http://localhost:1234", "/v1"),
        )
        assertEquals(
            "http://localhost:1234/v1",
            openAiCompatibleApiBase("http://localhost:1234/", " /v1"),
        )
    }
}
