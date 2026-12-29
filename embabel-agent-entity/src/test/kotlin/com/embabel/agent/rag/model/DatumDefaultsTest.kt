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

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

private class Paragraph(
    override val id: String,
    override val uri: String?,
    override val metadata: Map<String, Any?>,
) : ContentElement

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
    fun `a content element is labelled ContentElement`() {
        assertEquals(setOf("ContentElement"), Paragraph("c1", null, emptyMap()).labels())
    }

    @Test
    fun `deriveRelationshipName keeps a name that is not a getter`() {
        assertEquals("HAS_FRIENDS", deriveRelationshipName("friends"))
        assertEquals("HAS_MANAGER_OF", deriveRelationshipName("managerOf"))
    }
}

class DataDictionaryFromPackagesTest {

    @Test
    fun `blank packages give an empty dictionary`() {
        val dictionary = NamedEntity.dataDictionaryFromPackages("", "  ")

        assertEquals("NamedEntity", dictionary.name)
        assertTrue(dictionary.domainTypes.isEmpty())
    }

    @Test
    fun `scanning a package finds its NamedEntity classes and interfaces`() {
        val classes = NamedEntity.dataDictionaryFromPackages("com.embabel.agent.rag.model")
            .jvmTypes.map { it.clazz }.toSet()

        assertTrue(TestPerson::class.java in classes)
        assertTrue(TestOrganization::class.java in classes)
        assertTrue(Employee::class.java in classes, "interfaces are found too")
        assertTrue(SimpleNamedEntityData::class.java in classes)
        assertFalse(NamedEntity::class.java in classes)
        assertFalse(NamedEntityData::class.java in classes)
        assertFalse(DatumDefaultsTest::class.java in classes)
    }

    @Test
    fun `a package with no classes gives an empty dictionary`() {
        assertTrue(NamedEntity.dataDictionaryFromPackages("com.embabel.no.such.pkg").jvmTypes.isEmpty())
    }
}
