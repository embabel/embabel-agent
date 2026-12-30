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
package com.embabel.agent.data.search;

import com.embabel.agent.data.Retrievable;
import com.embabel.agent.data.filter.LabelFilter;
import com.embabel.agent.data.filter.PropertyFilter;
import com.embabel.common.core.types.SimilarityResult;
import com.embabel.common.core.types.TextSimilaritySearchRequest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Java stores implement the search contracts as the RAG reference shows: only the abstract methods,
 * overriding {@code getQuerySyntaxNotes} and the filtering overloads' {@code labelFilter} parameter.
 */
class JavaSearchImplementersTest {

    static class MyFullTextStore implements VectorSearch, TextSearch {

        @Override
        public boolean supportsType(String type) {
            return true;
        }

        @Override
        public <T extends Retrievable> List<SimilarityResult<T>> vectorSearch(
                TextSimilaritySearchRequest request,
                Class<T> clazz) {
            return List.of();
        }

        @Override
        public <T extends Retrievable> List<SimilarityResult<T>> textSearch(
                TextSimilaritySearchRequest request,
                Class<T> clazz) {
            return List.of();
        }

        @Override
        public String getQuerySyntaxNotes() {
            return "Full Lucene syntax supported";
        }
    }

    static class MyFilteringStore implements FilteringVectorSearch, FilteringTextSearch {

        LabelFilter lastLabelFilter;

        @Override
        public boolean supportsType(String type) {
            return true;
        }

        @Override
        public <T extends Retrievable> List<SimilarityResult<T>> vectorSearch(
                TextSimilaritySearchRequest request,
                Class<T> clazz) {
            return vectorSearchWithFilter(request, clazz, null, null);
        }

        @Override
        public <T extends Retrievable> List<SimilarityResult<T>> vectorSearchWithFilter(
                TextSimilaritySearchRequest request,
                Class<T> clazz,
                PropertyFilter metadataFilter,
                LabelFilter labelFilter) {
            lastLabelFilter = labelFilter;
            return List.of();
        }

        @Override
        public <T extends Retrievable> List<SimilarityResult<T>> textSearch(
                TextSimilaritySearchRequest request,
                Class<T> clazz) {
            return textSearchWithFilter(request, clazz, null, null);
        }

        @Override
        public <T extends Retrievable> List<SimilarityResult<T>> textSearchWithFilter(
                TextSimilaritySearchRequest request,
                Class<T> clazz,
                PropertyFilter metadataFilter,
                LabelFilter labelFilter) {
            lastLabelFilter = labelFilter;
            return List.of();
        }
    }

    @Test
    void aJavaTextSearchInheritsTheQueryModeDefaults() {
        TextSearch store = new MyFullTextStore();

        assertEquals(Set.of(TextQueryMode.LUCENE_EXPRESSION), store.getSupportedQueryModes());
        assertEquals(TextQueryMode.LUCENE_EXPRESSION, store.getQueryMode());
        assertEquals("Full Lucene syntax supported", store.getQuerySyntaxNotes());
    }

    @Test
    void aJavaFilteringStoreInheritsEmptyQuerySyntaxNotes() {
        var store = new MyFilteringStore();

        assertEquals("", store.getQuerySyntaxNotes());
        LabelFilter people = LabelFilter.hasAnyLabel("Person");
        store.textSearchWithFilter(null, Retrievable.class, null, people);
        assertSame(people, store.lastLabelFilter);
        store.vectorSearch(null, Retrievable.class);
        assertNull(store.lastLabelFilter);
    }
}
