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
package com.embabel.agent.entity.filter

import com.embabel.agent.entity.model.SimpleNamedEntityData
import com.embabel.agent.filter.PropertyFilter
import com.embabel.agent.rag.filter.EntityFilter
import com.embabel.agent.rag.model.Retrievable
import com.embabel.common.core.types.SimilarityResult
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * A [Retrievable] that is not an entity, matched by reflection over its properties.
 * Not private: reflection cannot call the getters of a private class, so every property would read as null.
 */
internal class FilterTestNote(
    override val id: String,
    val topic: String,
    val pages: Int,
    override val metadata: Map<String, Any?> = emptyMap(),
) : Retrievable {
    override val uri: String? = null

    @Suppress("unused")
    val broken: String
        get() = error("getter fails")

    override fun embeddableValue(): String = topic
    override fun infoString(verbose: Boolean?, indent: Int): String = id
}

class InMemoryPropertyFilterTest {

    private val ada = SimpleNamedEntityData(
        id = "p1",
        name = "Ada",
        description = "A person",
        labels = setOf("Person"),
        properties = mapOf("age" to 36),
        metadata = mapOf("source" to "wiki"),
    )

    private val note = FilterTestNote(id = "n1", topic = "graphs", pages = 12, metadata = mapOf("source" to "notes"))

    private fun <T> results(vararg matches: T) = matches.map { SimilarityResult(match = it, score = 0.5) }

    @Nested
    inner class MapMatching {

        @Test
        fun `matches, matchesMetadata and matchesProperties evaluate the filter against the map`() {
            val filter = PropertyFilter.eq("source", "wiki")
            val map = mapOf<String, Any?>("source" to "wiki")
            val other = mapOf<String, Any?>("source" to "notes")

            assertTrue(InMemoryPropertyFilter.matches(filter, map))
            assertFalse(InMemoryPropertyFilter.matches(filter, other))
            assertTrue(InMemoryPropertyFilter.matchesMetadata(filter, map))
            assertFalse(InMemoryPropertyFilter.matchesMetadata(filter, other))
            assertTrue(InMemoryPropertyFilter.matchesProperties(filter, map))
            assertFalse(InMemoryPropertyFilter.matchesProperties(filter, other))
        }
    }

    @Nested
    inner class ObjectMatching {

        @Test
        fun `an entity is matched on its properties, not its metadata`() {
            assertTrue(InMemoryPropertyFilter.matchesObject(PropertyFilter.gt("age", 30), ada))
            assertFalse(InMemoryPropertyFilter.matchesObject(PropertyFilter.eq("source", "wiki"), ada))
        }

        @Test
        fun `an entity is matched on its labels by a label filter`() {
            assertTrue(InMemoryPropertyFilter.matchesObject(EntityFilter.hasAnyLabel("Person", "Place"), ada))
            assertFalse(InMemoryPropertyFilter.matchesObject(EntityFilter.hasAnyLabel("Place"), ada))
        }

        @Test
        fun `a non-entity is matched on its properties by reflection`() {
            assertTrue(InMemoryPropertyFilter.matchesObject(PropertyFilter.eq("topic", "graphs"), note))
            assertTrue(InMemoryPropertyFilter.matchesObject(PropertyFilter.gte("pages", 12), note))
            assertFalse(InMemoryPropertyFilter.matchesObject(PropertyFilter.lt("pages", 12), note))
        }

        @Test
        fun `a property whose getter fails reads as null and does not hide the others`() {
            assertFalse(InMemoryPropertyFilter.matchesObject(PropertyFilter.eq("broken", "x"), note))
            assertTrue(
                InMemoryPropertyFilter.matchesObject(
                    PropertyFilter.eq("topic", "graphs") and PropertyFilter.ne("broken", "x"),
                    note,
                )
            )
        }

        @Test
        fun `a label filter leaves a non-entity in`() {
            assertTrue(InMemoryPropertyFilter.matchesObject(EntityFilter.hasAnyLabel("Place"), note))
        }
    }

    @Nested
    inner class ResultFiltering {

        @Test
        fun `filterByMetadata keeps results whose metadata match, and all of them without a filter`() {
            val all = results<Retrievable>(ada, note)

            assertEquals(listOf("p1"), InMemoryPropertyFilter.filterByMetadata(all, PropertyFilter.eq("source", "wiki")).map { it.match.id })
            assertSame(all, InMemoryPropertyFilter.filterByMetadata(all, null))
        }

        @Test
        fun `filterByProperties keeps results whose properties match, and all of them without a filter`() {
            val all = results<Retrievable>(ada, note)

            assertEquals(listOf("n1"), InMemoryPropertyFilter.filterByProperties(all, PropertyFilter.eq("topic", "graphs")).map { it.match.id })
            assertEquals(listOf("p1"), InMemoryPropertyFilter.filterByProperties(all, PropertyFilter.eq("age", 36)).map { it.match.id })
            assertSame(all, InMemoryPropertyFilter.filterByProperties(all, null))
        }

        @Test
        fun `filterResults applies the metadata filter and the entity filter together`() {
            val all = results<Retrievable>(ada, note)

            assertEquals(
                listOf("n1"),
                InMemoryPropertyFilter.filterResults(all, PropertyFilter.eq("source", "notes"), null).map { it.match.id },
            )
            assertEquals(
                listOf("p1", "n1"),
                InMemoryPropertyFilter.filterResults(all, null, EntityFilter.hasAnyLabel("Person")).map { it.match.id },
            )
            assertTrue(
                InMemoryPropertyFilter.filterResults(all, PropertyFilter.eq("source", "wiki"), EntityFilter.hasAnyLabel("Place")).isEmpty()
            )
            assertEquals(all, InMemoryPropertyFilter.filterResults(all, null, null))
        }

        @Test
        fun `filterResults with entitiesOnly drops results that are not entities`() {
            val all = results<Retrievable>(ada, note)

            assertEquals(
                listOf("p1"),
                InMemoryPropertyFilter.filterResults(all, null, null, entitiesOnly = true).map { it.match.id },
            )
        }
    }
}
