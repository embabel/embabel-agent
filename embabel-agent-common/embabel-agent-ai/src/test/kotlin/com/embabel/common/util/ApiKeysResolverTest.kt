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
package com.embabel.common.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ApiKeysResolverTest {

    private val missing = "API key required"

    @Test
    fun `a set environment variable is used before the property`() {
        assertEquals("env-key", resolveApiKey("env-key", "property-key", missing))
    }

    @Test
    fun `a blank environment variable falls back to the property`() {
        listOf(null, "", "   ").forEach { env ->
            assertEquals("property-key", resolveApiKey(env, "property-key", missing))
        }
    }

    @Test
    fun `spaces around a key are removed`() {
        assertEquals("env-key", resolveApiKey(" env-key ", null, missing))
        assertEquals("property-key", resolveApiKey(null, " property-key ", missing))
    }

    @Test
    fun `a blank environment variable and a blank property throw`() {
        listOf(null, "", "   ").forEach { blank ->
            val e = assertThrows<IllegalStateException> { resolveApiKey("", blank, missing) }
            assertEquals(missing, e.message)
        }
    }
}
