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
package com.embabel.agent.a2a.server.support

import com.embabel.agent.a2a.A2A_EXTENSIONS_HEADER
import com.embabel.agent.a2a.A2A_EXTENSIONS_HEADER_V0_3
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Reading the extension URIs a client asked for from the request headers, under either A2A name. */
class A2AExtensionHeadersTest {

    private fun headers(vararg entries: Pair<String, String>): (String) -> List<String> =
        { name -> entries.filter { it.first == name }.map { it.second } }

    @Test
    fun `reads comma-separated URIs and trims them`() {
        val uris = requestedExtensionUris(headers(A2A_EXTENSIONS_HEADER to "urn:a, urn:b ,urn:c"))
        assertEquals(setOf("urn:a", "urn:b", "urn:c"), uris)
    }

    @Test
    fun `ignores blank entries`() {
        val uris = requestedExtensionUris(headers(A2A_EXTENSIONS_HEADER to "urn:a,,  ,urn:b"))
        assertEquals(setOf("urn:a", "urn:b"), uris)
    }

    @Test
    fun `reads every value of a repeated header`() {
        val uris = requestedExtensionUris(headers(A2A_EXTENSIONS_HEADER to "urn:a", A2A_EXTENSIONS_HEADER to "urn:b"))
        assertEquals(setOf("urn:a", "urn:b"), uris)
    }

    @Test
    fun `merges the A2A 1_0 and 0_3 header names`() {
        val uris = requestedExtensionUris(
            headers(A2A_EXTENSIONS_HEADER to "urn:a", A2A_EXTENSIONS_HEADER_V0_3 to "urn:b"),
        )
        assertEquals(setOf("urn:a", "urn:b"), uris)
    }

    @Test
    fun `no header gives no URIs`() {
        assertEquals(emptySet<String>(), requestedExtensionUris(headers()))
    }

    @Test
    fun `echo uses the header names the client sent`() {
        assertEquals(
            listOf(A2A_EXTENSIONS_HEADER_V0_3),
            extensionHeaderNamesUsed(headers(A2A_EXTENSIONS_HEADER_V0_3 to "urn:a")),
        )
        assertEquals(emptyList<String>(), extensionHeaderNamesUsed(headers()))
    }
}
