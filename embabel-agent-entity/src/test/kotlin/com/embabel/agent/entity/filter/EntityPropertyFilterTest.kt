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

import com.embabel.agent.data.Retrievable
import com.embabel.agent.data.filter.LabelFilter
import com.embabel.agent.data.filter.PropertyFilter
import com.embabel.agent.entity.model.SimpleNamedEntityData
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

class EntityPropertyFilterTest {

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

            assertTrue(EntityPropertyFilter.matches(filter, map))
            assertFalse(EntityPropertyFilter.matches(filter, other))
            assertTrue(EntityPropertyFilter.matchesMetadata(filter, map))
            assertFalse(EntityPropertyFilter.matchesMetadata(filter, other))
            assertTrue(EntityPropertyFilter.matchesProperties(filter, map))
            assertFalse(EntityPropertyFilter.matchesProperties(filter, other))
        }
    }

    @Nested
    inner class ObjectMatching {

        @Test
        fun `an entity is matched on its properties, not its metadata`() {
            assertTrue(EntityPropertyFilter.matchesObject(PropertyFilter.gt("age", 30), ada))
            assertFalse(EntityPropertyFilter.matchesObject(PropertyFilter.eq("source", "wiki"), ada))
        }

        @Test
        fun `an entity is matched on its labels by a label filter`() {
            assertTrue(EntityPropertyFilter.matchesObject(LabelFilter.hasAnyLabel("Person", "Place"), ada))
            assertFalse(EntityPropertyFilter.matchesObject(LabelFilter.hasAnyLabel("Place"), ada))
        }

        @Test
        fun `a non-entity is matched on its properties by reflection`() {
            assertTrue(EntityPropertyFilter.matchesObject(PropertyFilter.eq("topic", "graphs"), note))
            assertTrue(EntityPropertyFilter.matchesObject(PropertyFilter.gte("pages", 12), note))
            assertFalse(EntityPropertyFilter.matchesObject(PropertyFilter.lt("pages", 12), note))
        }

        @Test
        fun `a property whose getter fails reads as null and does not hide the others`() {
            assertFalse(EntityPropertyFilter.matchesObject(PropertyFilter.eq("broken", "x"), note))
            assertTrue(
                EntityPropertyFilter.matchesObject(
                    PropertyFilter.eq("topic", "graphs") and PropertyFilter.ne("broken", "x"),
                    note,
                )
            )
        }

        @Test
        fun `a label filter leaves a non-entity in`() {
            assertTrue(EntityPropertyFilter.matchesObject(LabelFilter.hasAnyLabel("Place"), note))
        }
    }

    @Nested
    inner class ResultFiltering {

        @Test
        fun `filterByMetadata keeps results whose metadata match, and all of them without a filter`() {
            val all = results<Retrievable>(ada, note)

            assertEquals(listOf("p1"), EntityPropertyFilter.filterByMetadata(all, PropertyFilter.eq("source", "wiki")).map { it.match.id })
            assertSame(all, EntityPropertyFilter.filterByMetadata(all, null))
        }

        @Test
        fun `filterByProperties keeps results whose properties match, and all of them without a filter`() {
            val all = results<Retrievable>(ada, note)

            assertEquals(listOf("n1"), EntityPropertyFilter.filterByProperties(all, PropertyFilter.eq("topic", "graphs")).map { it.match.id })
            assertEquals(listOf("p1"), EntityPropertyFilter.filterByProperties(all, PropertyFilter.eq("age", 36)).map { it.match.id })
            assertSame(all, EntityPropertyFilter.filterByProperties(all, null))
        }

        @Test
        fun `filterResults applies the metadata filter and the entity filter together`() {
            val all = results<Retrievable>(ada, note)

            assertEquals(
                listOf("n1"),
                EntityPropertyFilter.filterResults(all, PropertyFilter.eq("source", "notes"), null).map { it.match.id },
            )
            assertEquals(
                listOf("p1", "n1"),
                EntityPropertyFilter.filterResults(all, null, LabelFilter.hasAnyLabel("Person")).map { it.match.id },
            )
            assertTrue(
                EntityPropertyFilter.filterResults(all, PropertyFilter.eq("source", "wiki"), LabelFilter.hasAnyLabel("Place")).isEmpty()
            )
            assertEquals(all, EntityPropertyFilter.filterResults(all, null, null))
        }

        @Test
        fun `filterResults with entitiesOnly drops results that are not entities`() {
            val all = results<Retrievable>(ada, note)

            assertEquals(
                listOf("p1"),
                EntityPropertyFilter.filterResults(all, null, null, entitiesOnly = true).map { it.match.id },
            )
        }
    }
}
