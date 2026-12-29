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

import com.embabel.agent.data.Retrievable
import com.embabel.agent.filter.EntityFilter
import com.embabel.agent.filter.PropertyFilter
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.ContentElement
import com.embabel.agent.search.SearchOperations
import com.embabel.common.core.types.SimilarityResult

interface RegexSearchOperations : SearchOperations {

    /**
     * Perform regex search.
     * @param regex the regex pattern to match
     * @param topK maximum number of results to return
     * @param clazz the type of Retrievable to search for
     * @return matching results
     */
    fun <T : Retrievable> regexSearch(
        regex: Regex,
        topK: Int,
        clazz: Class<T>,
    ): List<SimilarityResult<T>>
}

/**
 * Regex search with native property filtering support.
 */
interface FilteringRegexSearch : RegexSearchOperations {

    /**
     * Perform regex search with property filtering.
     *
     * @param regex the regex pattern to match
     * @param topK maximum number of results to return
     * @param clazz the type of Retrievable to search for
     * @param metadataFilter filter on metadata properties (e.g., source, ingestion date)
     * @param entityFilter filter on object properties (e.g., entity fields) and labels
     * @return matching results
     */
    fun <T : Retrievable> regexSearchWithFilter(
        regex: Regex,
        topK: Int,
        clazz: Class<T>,
        metadataFilter: PropertyFilter? = null,
        entityFilter: EntityFilter? = null,
    ): List<SimilarityResult<T>>
}

/**
 * One section heading of an ingested document, as reported by [SectionReader.listSections].
 */
data class SectionSummary(
    val title: String,
    val documentTitle: String,
    val chunkCount: Int,
)

/**
 * Interface to be implemented by stores that can navigate a document's section
 * structure by NAME: list the section headings of a document (its table of
 * contents) and read every chunk of a named section in document order.
 *
 * Search finds isolated hits; some content is only usable whole. The motivating
 * case is structured data split across chunks — a financial statement whose
 * header row, row labels and values land in different chunks. A model that has
 * seen a section title (from [listSections], or from provenance embedded in a
 * retrieved chunk) can read the complete section in order instead of trying to
 * reassemble it from search results.
 *
 * Tenancy: implementations MUST scope results to their own tenant/context. The
 * tools built over this interface (unlike the vector/text search tools) apply
 * no metadata filter of their own, because section reads are keyed by title
 * rather than similarity and per-store scoping is where multi-tenant stores
 * already enforce isolation.
 */
interface SectionReader : SearchOperations {

    /**
     * The section headings of ingested documents, with chunk counts.
     * @param documentTitle case-insensitive substring filter on the document
     * title; null lists sections for all visible documents
     */
    fun listSections(documentTitle: String? = null): List<SectionSummary>

    /**
     * Every chunk of the named section(s), in document sequence order.
     * @param sectionTitle exact section title, matched case-insensitively
     * @param documentTitle optional case-insensitive substring filter on the
     * document title, to disambiguate when documents share section names
     */
    fun readSection(sectionTitle: String, documentTitle: String? = null): List<Chunk>
}

/**
 * Interface to be implemented by stores that can expand search results
 * to find earlier and later content elements in sequence, or enclosing sections.
 * Works with HierarchicalContentElement types and supporting stores.
 */
interface ResultExpander : SearchOperations {

    enum class Method {
        /** Expand to previous and next chunks in sequence */
        SEQUENCE,

        /** Expand to enclosing section */
        ZOOM_OUT,
    }

    /**
     * Expand the given ContentElement by finding related ContentElements.
     * Could be based on vector similarity, text similarity, or other relationships.
     * @param id the ID of the chunk to expand
     * @param method the expansion method to use
     * @param elementsToAdd number of elements to add
     * @return list of related elements
     */
    fun expandResult(
        id: String,
        method: Method,
        elementsToAdd: Int,
    ): List<ContentElement>
}
