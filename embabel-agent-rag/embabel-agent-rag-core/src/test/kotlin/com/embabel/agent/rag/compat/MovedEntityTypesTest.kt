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
package com.embabel.agent.rag.compat

import com.embabel.agent.core.DataDictionary
import com.embabel.agent.data.Datum
import com.embabel.agent.data.Retrievable
import com.embabel.agent.data.RetrievableIdentifier
import com.embabel.agent.data.embedding.Embeddable
import com.embabel.agent.data.embedding.Embedded
import com.embabel.agent.data.filter.LabelFilter
import com.embabel.agent.data.search.CoreSearchOperations
import com.embabel.agent.data.search.FilteringTextSearch
import com.embabel.agent.data.search.FilteringVectorSearch
import com.embabel.agent.data.search.FinderOperations
import com.embabel.agent.data.search.SearchOperations
import com.embabel.agent.data.search.TextQueryMode
import com.embabel.agent.data.search.TextSearch
import com.embabel.agent.data.search.TypeRetrievalOperations
import com.embabel.agent.data.search.VectorSearch
import com.embabel.agent.entity.filter.EntityPropertyFilter
import com.embabel.agent.entity.filter.matchesEntityFilter
import com.embabel.agent.entity.model.NamedEntity
import com.embabel.agent.entity.model.NamedEntityData
import com.embabel.agent.entity.model.NamedEntityData.Companion.ENTITY_LABEL
import com.embabel.agent.entity.model.Relationship
import com.embabel.agent.entity.model.RelationshipDirection
import com.embabel.agent.entity.model.RelationshipNavigator
import com.embabel.agent.entity.model.SimpleNamedEntityData
import com.embabel.agent.entity.model.deriveRelationshipName
import com.embabel.agent.entity.service.NamedEntityDataRepository
import com.embabel.agent.entity.service.NativeFinder
import com.embabel.agent.entity.service.RelationshipData
import com.embabel.agent.entity.service.support.ChainedNativeFinder
import com.embabel.agent.entity.service.support.InMemoryNamedEntityDataRepository
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.ContentElement
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

interface CompatCompany : NamedEntity

interface CompatPerson : NamedEntity {

    @Relationship(name = "WORKS_AT", direction = RelationshipDirection.OUTGOING)
    fun getEmployer(): CompatCompany?
}

/**
 * Code in rag-core and its users reaches the fundamental types by their com.embabel.agent.data
 * names in embabel-agent-data, and the entity types by their com.embabel.agent.entity
 * names. This file compiles only if every one of them is there.
 */
class MovedEntityTypesTest {

    private val dictionary = DataDictionary.fromClasses("compat", CompatPerson::class.java, CompatCompany::class.java)

    private fun entity(id: String, name: String, label: String): NamedEntityData =
        SimpleNamedEntityData(id = id, name = name, description = name, labels = setOf(label), properties = emptyMap())

    @Nested
    inner class FromKotlin {

        @Test
        fun `the in-memory repository is every search contract`() {
            val repository = InMemoryNamedEntityDataRepository(dictionary, nativeFinder = ChainedNativeFinder(NativeFinder.NONE))
            val contracts: List<Any> = listOf<SearchOperations>(repository) +
                listOf<TypeRetrievalOperations>(repository) +
                listOf<FinderOperations>(repository) +
                listOf<VectorSearch>(repository) +
                listOf<FilteringVectorSearch>(repository) +
                listOf<TextSearch>(repository) +
                listOf<FilteringTextSearch>(repository) +
                listOf<CoreSearchOperations>(repository) +
                listOf<RelationshipNavigator>(repository) +
                listOf<NamedEntityDataRepository>(repository)
            contracts.forEach { assertSame(repository, it) }
            assertTrue(TextQueryMode.LITERAL in TextQueryMode.entries)
        }

        @Test
        fun `relationship navigation works through the entity annotation`() {
            val repository = InMemoryNamedEntityDataRepository(dictionary)
            repository.save(entity("p1", "Ada", "CompatPerson"))
            repository.save(entity("c1", "Acme", "CompatCompany"))
            repository.createRelationship(
                RetrievableIdentifier("p1", "CompatPerson"),
                RetrievableIdentifier("c1", "CompatCompany"),
                RelationshipData("WORKS_AT"),
            )

            val person = repository.findTypedById("p1", CompatPerson::class.java)

            assertEquals("Acme", person?.getEmployer()?.name)
        }

        @Test
        fun `label filters, top-level functions and companion members resolve`() {
            val data = entity("p1", "Ada", "CompatPerson")
            val filter: LabelFilter = LabelFilter.HasAnyLabel("CompatPerson")

            assertTrue(data.matchesEntityFilter(filter))
            assertTrue(EntityPropertyFilter.matchesEntity(filter, data))
            assertTrue(ENTITY_LABEL in data.labels())
            assertEquals("HAS_EMPLOYER", deriveRelationshipName("getEmployer"))
        }

        @Test
        fun `rag-core content types still extend the fundamental types`() {
            val chunk = Chunk.create(text = "text", parentId = "parent")
            val datum: Datum = chunk
            val retrievable: Retrievable = chunk
            val embeddable: Embeddable = chunk
            val element: ContentElement = chunk

            assertSame(datum, retrievable)
            assertSame(embeddable, element)
            assertNotNull(Embedded::class.java)
            assertNotEquals(Retrievable::class.java.protectionDomain.codeSource, Chunk::class.java.protectionDomain.codeSource)
            assertNull(NativeFinder.NONE.findById("x", CompatPerson::class.java))
            assertEquals(RetrievableIdentifier("c1", "Chunk"), Chunk.identifier("c1"))
        }
    }
}
