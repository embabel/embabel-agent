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
package com.embabel.agent.data

import com.embabel.agent.data.filter.InMemoryPropertyFilter
import com.embabel.agent.data.filter.LabelFilter
import com.embabel.agent.data.filter.PropertyFilter
import com.embabel.agent.data.filter.PropertyFilter.Companion.eq
import com.embabel.agent.data.filter.PropertyFilter.Companion.gte
import com.embabel.agent.data.search.FilteringVectorSearch
import com.embabel.common.core.types.SimilarityResult
import com.embabel.common.core.types.TextSimilaritySearchRequest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Runs the Usage example of this module's README, so that the example keeps compiling
 * against the real signatures. Keep the two in step.
 */
class ReadmeExampleTest {

    // As in the README
    private fun <T : Retrievable> searchActivePeople(
        search: FilteringVectorSearch,
        query: String,
        type: Class<T>,
    ): List<SimilarityResult<T>> =
        search.vectorSearchWithFilter(
            request = TextSimilaritySearchRequest(query, 0.7, 10),
            clazz = type,
            metadataFilter = eq("status", "active") and gte("age", 18),
            labelFilter = LabelFilter.hasAnyLabel("Person"),
        )

    private class RecordingSearch : FilteringVectorSearch {
        var request: TextSimilaritySearchRequest? = null
        var metadataFilter: PropertyFilter? = null
        var labelFilter: LabelFilter? = null

        override fun supportsType(type: String) = true

        override fun <T : Retrievable> vectorSearch(
            request: TextSimilaritySearchRequest,
            clazz: Class<T>,
        ): List<SimilarityResult<T>> = vectorSearchWithFilter(request, clazz)

        override fun <T : Retrievable> vectorSearchWithFilter(
            request: TextSimilaritySearchRequest,
            clazz: Class<T>,
            metadataFilter: PropertyFilter?,
            labelFilter: LabelFilter?,
        ): List<SimilarityResult<T>> {
            this.request = request
            this.metadataFilter = metadataFilter
            this.labelFilter = labelFilter
            return emptyList()
        }
    }

    @Test
    fun `the search example passes the request and both filters to the store`() {
        val search = RecordingSearch()

        searchActivePeople(search, "engineers", Retrievable::class.java)

        assertEquals("engineers", search.request?.query)
        assertEquals(0.7, search.request?.similarityThreshold)
        assertEquals(10, search.request?.topK)
        assertEquals(
            PropertyFilter.And(listOf(PropertyFilter.Eq("status", "active"), PropertyFilter.Gte("age", 18))),
            search.metadataFilter,
        )
        assertEquals(LabelFilter.HasAnyLabel("Person"), search.labelFilter)
    }

    @Test
    fun `the in-memory example matches an active adult`() {
        val activeAdult = eq("status", "active") and gte("age", 18)

        assertTrue(InMemoryPropertyFilter.matches(activeAdult, mapOf("status" to "active", "age" to 30)))
    }
}
