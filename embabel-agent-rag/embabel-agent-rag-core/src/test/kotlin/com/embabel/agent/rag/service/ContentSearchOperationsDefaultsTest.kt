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
package com.embabel.agent.rag.service

import com.embabel.agent.filter.PropertyFilter
import com.embabel.agent.rag.filter.EntityFilter
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.Retrievable
import com.embabel.common.core.types.SimilarityResult
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/**
 * Records the arguments it is called with, so the interfaces' default arguments can be read.
 */
private class RecordingSearch : FilteringRegexSearch, SectionReader {

    val calls = mutableListOf<List<Any?>>()

    override fun <T : Retrievable> regexSearch(regex: Regex, topK: Int, clazz: Class<T>): List<SimilarityResult<T>> =
        emptyList()

    override fun <T : Retrievable> regexSearchWithFilter(
        regex: Regex,
        topK: Int,
        clazz: Class<T>,
        metadataFilter: PropertyFilter?,
        entityFilter: EntityFilter?,
    ): List<SimilarityResult<T>> {
        calls += listOf(regex.pattern, topK, clazz, metadataFilter, entityFilter)
        return emptyList()
    }

    override fun listSections(documentTitle: String?): List<SectionSummary> {
        calls += listOf("listSections", documentTitle)
        return emptyList()
    }

    override fun readSection(sectionTitle: String, documentTitle: String?): List<Chunk> {
        calls += listOf("readSection", sectionTitle, documentTitle)
        return emptyList()
    }
}

class ContentSearchOperationsDefaultsTest {

    @Test
    fun `regexSearchWithFilter applies no filters by default`() {
        val search = RecordingSearch()

        search.regexSearchWithFilter(Regex("a+"), 5, Chunk::class.java)

        assertEquals(listOf(listOf("a+", 5, Chunk::class.java, null, null)), search.calls)
    }

    @Test
    fun `listSections and readSection span every document by default`() {
        val search = RecordingSearch()

        search.listSections()
        search.readSection("Intro")

        assertEquals(listOf(listOf("listSections", null), listOf("readSection", "Intro", null)), search.calls)
    }
}
