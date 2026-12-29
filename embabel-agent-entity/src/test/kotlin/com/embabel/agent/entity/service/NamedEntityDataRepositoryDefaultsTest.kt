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
package com.embabel.agent.entity.service

import com.embabel.agent.core.DataDictionary
import com.embabel.agent.core.JvmType
import com.embabel.agent.entity.model.NamedEntity
import com.embabel.agent.entity.model.NamedEntityData
import com.embabel.agent.entity.model.RelationshipDirection
import com.embabel.agent.entity.model.SimpleNamedEntityData
import com.embabel.agent.entity.model.TestPerson
import com.embabel.agent.entity.model.TestPersonWithAge
import com.embabel.agent.entity.service.support.InMemoryNamedEntityDataRepository
import com.embabel.agent.filter.PropertyFilter
import com.embabel.agent.rag.filter.EntityFilter
import com.embabel.agent.rag.model.Retrievable
import com.embabel.agent.rag.service.FinderOperations
import com.embabel.agent.rag.service.RetrievableIdentifier
import com.embabel.common.ai.model.EmbeddingService
import com.embabel.common.core.types.TextSimilaritySearchRequest
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.ObjectMapper

/**
 * A [Retrievable] that is not a [NamedEntity], so typed lookups and searches must refuse it.
 */
private class PlainRetrievable(
    override val id: String,
) : Retrievable {
    override val uri: String? = null
    override val metadata: Map<String, Any?> = emptyMap()
    override fun embeddableValue(): String = id
    override fun infoString(verbose: Boolean?, indent: Int): String = id
}

/**
 * Implements only the abstract members, so every default of [NamedEntityDataRepository]
 * (including [NamedEntityDataRepository.nativeFinder]) is the interface's own.
 */
private class MinimalRepository(
    private val store: InMemoryNamedEntityDataRepository,
) : NamedEntityDataRepository {
    override val objectMapper: ObjectMapper get() = store.objectMapper
    override val dataDictionary: DataDictionary get() = store.dataDictionary
    override val luceneSyntaxNotes: String get() = store.luceneSyntaxNotes
    override fun save(entity: NamedEntityData) = store.save(entity)
    override fun findById(id: String) = store.findById(id)
    override fun vectorSearch(
        request: TextSimilaritySearchRequest,
        metadataFilter: PropertyFilter?,
        entityFilter: EntityFilter?,
    ) = store.vectorSearch(request, metadataFilter, entityFilter)

    override fun textSearch(
        request: TextSimilaritySearchRequest,
        metadataFilter: PropertyFilter?,
        entityFilter: EntityFilter?,
    ) = store.textSearch(request, metadataFilter, entityFilter)

    override fun createRelationship(a: RetrievableIdentifier, b: RetrievableIdentifier, relationship: RelationshipData) =
        store.createRelationship(a, b, relationship)

    override fun findRelated(source: RetrievableIdentifier, relationshipName: String, direction: RelationshipDirection) =
        store.findRelated(source, relationshipName, direction)

    override fun delete(id: String) = store.delete(id)
    override fun findByLabel(label: String) = store.findByLabel(label)
}

/**
 * Pins the default methods of [NamedEntityDataRepository], run against
 * [InMemoryNamedEntityDataRepository] (which overrides none of them).
 */
class NamedEntityDataRepositoryDefaultsTest {

    private val dictionary = DataDictionary.fromClasses("test", TestPerson::class.java)

    private val embeddingService = mockk<EmbeddingService>().also {
        every { it.embed(any<String>()) } returns floatArrayOf(1f, 0f)
    }

    private lateinit var repository: InMemoryNamedEntityDataRepository

    private val request = TextSimilaritySearchRequest(query = "Ada", similarityThreshold = 0.0, topK = 10)

    private fun person(
        id: String,
        name: String,
        labels: Set<String> = setOf("TestPerson"),
        properties: Map<String, Any> = emptyMap(),
        metadata: Map<String, Any?> = emptyMap(),
    ) = SimpleNamedEntityData(
        id = id,
        name = name,
        description = "$name is a person",
        labels = labels,
        properties = properties,
        metadata = metadata,
    )

    private fun nativeFinder(found: NamedEntity? = null, fails: Boolean = false) = object : NativeFinder {
        @Suppress("UNCHECKED_CAST")
        override fun <T : NamedEntity> findById(id: String, type: Class<T>): T? {
            if (fails) error("native store cannot load $type")
            return found as T?
        }

        @Suppress("UNCHECKED_CAST")
        override fun <T : NamedEntity> findAll(type: Class<T>): List<T>? {
            if (fails) error("native store cannot load $type")
            return found?.let { listOf(it as T) }
        }
    }

    @BeforeEach
    fun setUp() {
        repository = InMemoryNamedEntityDataRepository(dictionary, embeddingService)
    }

    @Nested
    inner class TypeLookup {

        @Test
        fun `supportsType is true only for a type in the data dictionary`() {
            assertTrue(repository.supportsType("TestPerson"))
            assertFalse(repository.supportsType("Unknown"))
        }

        @Test
        fun `findById by type name hydrates a dictionary type and refuses an unknown one`() {
            repository.save(person("p1", "Ada"))

            val found: TestPerson? = repository.findById("p1", "TestPerson")
            assertEquals(TestPerson("p1", "Ada", "Ada is a person"), found)
            assertNull(repository.findById<TestPerson>("p1", "Unknown"))
        }

        @Test
        fun `findById by class refuses a class that is not a NamedEntity`() {
            repository.save(person("p1", "Ada"))

            // Through FinderOperations: on the repository type, Kotlin resolves a NamedEntity class
            // to the vararg findById(id, vararg candidateInterfaces) overload instead
            val finder: FinderOperations = repository
            assertNull(finder.findById("p1", String::class.java))
            assertEquals("Ada", finder.findById("p1", TestPerson::class.java)?.name)
        }

        @Test
        fun `findByDomainType hydrates rows by their linked domain type`() {
            repository.save(person("p1", "Ada").copy(linkedDomainType = JvmType(TestPerson::class.java)))
            repository.save(person("p2", "Bob"))

            val people: List<TestPerson> = repository.findByDomainType(JvmType(TestPerson::class.java))

            // The row with no linked domain type is found by label but cannot hydrate
            assertEquals(listOf(TestPerson("p1", "Ada", "Ada is a person")), people)
        }

        @Test
        fun `findEntityDataByDomainType returns the raw rows of the type's label`() {
            repository.save(person("p1", "Ada"))
            repository.save(person("o1", "Acme", labels = setOf("Organization")))

            val rows = repository.findEntityDataByDomainType(JvmType(TestPerson::class.java))

            assertEquals(listOf("p1"), rows.map { it.id })
        }

        @Test
        fun `withContextScope is refused by default`() {
            assertThrows<UnsupportedOperationException> { repository.withContextScope("ctx") }
        }

        @Test
        fun `nativeFinder defaults to NONE`() {
            assertSame(NativeFinder.NONE, MinimalRepository(repository).nativeFinder)
        }
    }

    @Nested
    inner class TypedSearch {

        @BeforeEach
        fun saveRows() {
            repository.save(person("p1", "Ada"))
        }

        @Test
        fun `typed searches refuse a class that is not a NamedEntity`() {
            val clazz = PlainRetrievable::class.java
            assertTrue(repository.vectorSearch(request, clazz).isEmpty())
            assertTrue(repository.textSearch(request, clazz).isEmpty())
            assertTrue(repository.vectorSearchWithFilter(request, clazz).isEmpty())
            assertTrue(repository.textSearchWithFilter(request, clazz).isEmpty())
            // Sanity: the row is there, so emptiness is the refusal and not a miss
            assertEquals(1, repository.textSearch(request).size)
        }

        @Test
        fun `typed searches hydrate each match and keep its score`() {
            val expected = TestPerson("p1", "Ada", "Ada is a person")
            val clazz = TestPerson::class.java

            for (results in listOf(
                repository.vectorSearch(request, clazz),
                repository.textSearch(request, clazz),
                repository.vectorSearchWithFilter(request, clazz),
                repository.textSearchWithFilter(request, clazz),
            )) {
                assertEquals(listOf(expected), results.map { it.match })
                assertEquals(1.0, results.single().score, 1e-9)
            }
        }

        @Test
        fun `filtered typed searches apply the metadata and entity filters`() {
            repository.save(person("p2", "Ada Lovelace", metadata = mapOf("era" to "victorian")))
            val clazz = TestPerson::class.java
            val era = PropertyFilter.eq("era", "victorian")
            val people = EntityFilter.hasAnyLabel("TestPerson")
            val organizations = EntityFilter.hasAnyLabel("Organization")

            assertEquals(listOf("p2"), repository.vectorSearchWithFilter(request, clazz, era, people).map { it.match.id })
            assertEquals(listOf("p2"), repository.textSearchWithFilter(request, clazz, era, null).map { it.match.id })
            assertTrue(repository.vectorSearchWithFilter(request, clazz, null, organizations).isEmpty())
            assertTrue(repository.textSearchWithFilter(request, clazz, era, organizations).isEmpty())
        }

        @Test
        fun `typed searches prefer the native finder's instance`() {
            val native = TestPerson("p1", "Native Ada", "from the native store")
            val repo = InMemoryNamedEntityDataRepository(dictionary, embeddingService, nativeFinder = nativeFinder(native))
            repo.save(person("p1", "Ada"))
            val clazz = TestPerson::class.java

            assertEquals(native, repo.vectorSearch(request, clazz).single().match)
            assertEquals(native, repo.textSearch(request, clazz).single().match)
            assertEquals(native, repo.vectorSearchWithFilter(request, clazz).single().match)
            assertEquals(native, repo.textSearchWithFilter(request, clazz).single().match)
        }

        @Test
        fun `typed searches fall back to hydration when the native finder fails`() {
            val repo = InMemoryNamedEntityDataRepository(dictionary, embeddingService, nativeFinder = nativeFinder(fails = true))
            repo.save(person("p1", "Ada"))
            val clazz = TestPerson::class.java

            assertEquals("Ada", repo.vectorSearch(request, clazz).single().match.name)
            assertEquals("Ada", repo.textSearch(request, clazz).single().match.name)
            assertEquals("Ada", repo.vectorSearchWithFilter(request, clazz).single().match.name)
            assertEquals("Ada", repo.textSearchWithFilter(request, clazz).single().match.name)
        }

        @Test
        fun `typed searches drop a match that cannot hydrate`() {
            // TestPersonWithAge needs birthYear, which the row lacks
            val clazz = TestPersonWithAge::class.java
            assertTrue(repository.vectorSearch(request, clazz).isEmpty())
            assertTrue(repository.textSearch(request, clazz).isEmpty())
        }

        @Test
        fun `findAll falls back to label lookup when the native finder fails`() {
            val repo = InMemoryNamedEntityDataRepository(dictionary, nativeFinder = nativeFinder(fails = true))
            repo.save(person("p1", "Ada"))

            assertEquals(listOf("Ada"), repo.findAll(TestPerson::class.java).map { it.name })
        }
    }

    @Nested
    inner class Writes {

        @Test
        fun `saveAll saves every entity and returns them`() {
            val saved = repository.saveAll(listOf(person("p1", "Ada"), person("p2", "Bob")))

            assertEquals(listOf("p1", "p2"), saved.map { it.id })
            assertEquals(2, repository.size)
        }

        @Test
        fun `update replaces an existing entity`() {
            repository.save(person("p1", "Ada"))

            repository.update(person("p1", "Ada Lovelace"))

            assertEquals("Ada Lovelace", repository.findById("p1")?.name)
        }

        @Test
        fun `update refuses an entity that does not exist`() {
            val e = assertThrows<NoSuchElementException> { repository.update(person("p9", "Nobody")) }
            assertEquals("Entity not found: p9", e.message)
            assertNull(repository.findById("p9"))
        }
    }

    @Nested
    inner class Relationships {

        private val ada = RetrievableIdentifier("p1", "TestPerson")
        private val bob = RetrievableIdentifier("p2", "TestPerson")
        private val knows = RelationshipData("KNOWS")

        @BeforeEach
        fun saveRows() {
            repository.save(person("p1", "Ada"))
            repository.save(person("p2", "Bob"))
        }

        @Test
        fun `mergeRelationship creates an edge once however often it is merged`() {
            repository.mergeRelationship(ada, bob, knows)
            repository.mergeRelationship(ada, bob, knows)

            assertEquals(listOf("p2"), repository.findRelated(ada, "KNOWS", RelationshipDirection.OUTGOING).map { it.id })
            assertEquals(listOf("p1"), repository.findRelated(bob, "KNOWS", RelationshipDirection.INCOMING).map { it.id })
        }

        @Test
        fun `findRelated in both directions joins outgoing and incoming edges without duplicates`() {
            repository.createRelationship(ada, bob, knows)
            repository.createRelationship(bob, ada, knows)

            assertEquals(listOf("p2"), repository.findRelated(ada, "KNOWS", RelationshipDirection.BOTH).map { it.id })
            assertTrue(repository.findRelated(ada, "OWNS", RelationshipDirection.BOTH).isEmpty())
        }

        @Test
        fun `findRelatedSingle follows outgoing edges by default and is null when there are none`() {
            repository.createRelationship(ada, bob, knows)

            assertEquals("p2", repository.findRelatedSingle(ada, "KNOWS")?.id)
            assertNull(repository.findRelatedSingle(bob, "KNOWS"))
            assertEquals("p1", repository.findRelatedSingle(bob, "KNOWS", RelationshipDirection.INCOMING)?.id)
        }
    }

    @Nested
    inner class Find {

        @BeforeEach
        fun saveRows() {
            repository.save(person("p1", "Ada", properties = mapOf("age" to 36)))
            repository.save(person("p2", "Bob", properties = mapOf("age" to 20)))
            repository.save(person("m1", "Cy", labels = setOf("TestPerson", "Manager"), properties = mapOf("age" to 50)))
            repository.save(person("o1", "Acme", labels = setOf("Organization"), properties = mapOf("age" to 99)))
        }

        @Test
        fun `find by label returns every row of the label without a filter`() {
            assertEquals(setOf("p1", "p2", "m1"), repository.find("TestPerson").map { it.id }.toSet())
        }

        @Test
        fun `find by label keeps only rows matching the filter`() {
            val older = repository.find("TestPerson", PropertyFilter.gt("age", 30))

            assertEquals(setOf("p1", "m1"), older.map { it.id }.toSet())
        }

        @Test
        fun `find by any label deduplicates a row carrying several of the labels`() {
            val rows = repository.find(EntityFilter.hasAnyLabel("TestPerson", "Manager", "Organization"))

            assertEquals(listOf("m1", "o1", "p1", "p2"), rows.map { it.id }.sorted())
        }

        @Test
        fun `find by any label keeps only rows matching the filter`() {
            val rows = repository.find(EntityFilter.hasAnyLabel("Manager", "Organization"), PropertyFilter.lt("age", 60))

            assertEquals(listOf("m1"), rows.map { it.id })
        }
    }
}
