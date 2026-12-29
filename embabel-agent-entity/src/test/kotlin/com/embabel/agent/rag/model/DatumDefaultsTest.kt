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
package com.embabel.agent.rag.model

import com.embabel.agent.entity.model.TestPerson
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

private class Paragraph(
    override val id: String,
    override val uri: String?,
    override val metadata: Map<String, Any?>,
) : Datum

class DatumDefaultsTest {

    @Test
    fun `propertiesToPersist holds the id, the uri and the metadata`() {
        val paragraph = Paragraph(id = "c1", uri = "https://example.com/a", metadata = mapOf("page" to 3))

        assertEquals(
            mapOf("id" to "c1", "uri" to "https://example.com/a", "page" to 3),
            paragraph.propertiesToPersist(),
        )
    }

    @Test
    fun `propertiesToPersist of a NamedEntity keeps its null uri`() {
        val person = TestPerson(id = "p1", name = "Ada", description = "A person")

        assertEquals(mapOf("id" to "p1", "uri" to null), person.propertiesToPersist())
    }

    @Test
    fun `a datum has no labels of its own`() {
        assertEquals(emptySet<String>(), Paragraph("c1", null, emptyMap()).labels())
    }
}
