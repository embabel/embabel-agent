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
package com.embabel.agent.rag.tools

import com.embabel.agent.api.reference.prefixedTools
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolObject
import com.embabel.agent.core.support.safelyGetToolsFrom
import com.embabel.agent.data.Retrievable
import com.embabel.agent.data.filter.LabelFilter
import com.embabel.agent.data.filter.PropertyFilter
import com.embabel.agent.data.search.CoreSearchOperations
import com.embabel.agent.data.search.FilteringTextSearch
import com.embabel.agent.data.search.FinderOperations
import com.embabel.agent.data.search.TextSearch
import com.embabel.agent.data.search.TypeRetrievalOperations
import com.embabel.agent.data.search.VectorSearch
import com.embabel.agent.entity.model.NamedEntityData.Companion.ENTITY_LABEL
import com.embabel.agent.entity.model.SimpleNamedEntityData
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.ContentElement
import com.embabel.agent.rag.service.*
import com.embabel.common.core.types.SimpleSimilaritySearchResult
import com.embabel.common.core.types.TextSimilaritySearchRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class ToolishRagTest {

    @Nested
    inner class TryHyDETests {

        @Test
        fun `contribution should include context and word count`() {
            val hyde = TryHyDE(context = "The history of the Roman Empire", maxWords = 100)

            val contribution = hyde.contribution()

            assertTrue(contribution.contains("The history of the Roman Empire"))
            assertTrue(contribution.contains("100 words"))
        }

        @Test
        fun `should use default word count of 50`() {
            val hyde = TryHyDE(context = "Test context")

            assertEquals(50, hyde.maxWords)
            assertTrue(hyde.contribution().contains("50 words"))
        }

        @Test
        fun `contribution should include HyDE instructions`() {
            val hyde = TryHyDE(context = "Quantum computing basics")

            val contribution = hyde.contribution()

            assertTrue(contribution.contains("hypothetical document"))
            assertTrue(contribution.contains("vector search"))
        }
    }

    @Nested
    inner class HintsTests {

        @Test
        fun `withHint should add hint to ToolishRag`() {
            val vectorSearch = mockk<VectorSearch>()
            val hint = TryHyDE(context = "Test context")

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = vectorSearch
            ).withHint(hint)

            assertEquals(1, toolishRag.hints.size)
            assertTrue(toolishRag.hints[0] is TryHyDE)
        }

        @Test
        fun `withHint should accumulate multiple hints`() {
            val vectorSearch = mockk<VectorSearch>()
            val hint1 = TryHyDE(context = "Context 1")
            val hint2 = TryHyDE(context = "Context 2")

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = vectorSearch
            ).withHint(hint1).withHint(hint2)

            assertEquals(2, toolishRag.hints.size)
        }

        @Test
        fun `notes should include hint contributions`() {
            val vectorSearch = mockk<VectorSearch>()
            val hint = TryHyDE(context = "Roman Empire history", maxWords = 75)

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = vectorSearch,
                hints = listOf(hint)
            )

            val notes = toolishRag.notes()

            assertTrue(notes.contains("Roman Empire history"))
            assertTrue(notes.contains("75 words"))
        }

        @Test
        fun `should have empty hints by default`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = vectorSearch
            )

            assertTrue(toolishRag.hints.isEmpty())
        }
    }

    // Renders the ids it receives; see https://github.com/embabel/embabel-agent/issues/2069
    private val customFormatter = RetrievableResultsFormatter { similarityResults ->
        "CUSTOM " + similarityResults.results.joinToString(",") { it.match.id }
    }

    private fun createChunk(
        id: String,
        text: String,
    ): Chunk =
        Chunk(id = id, text = text, parentId = "parent", metadata = emptyMap())

    private fun createEntity(
        id: String,
        name: String,
    ): SimpleNamedEntityData =
        SimpleNamedEntityData(
            id = id,
            name = name,
            description = "Test entity",
            labels = setOf("Person"),
            properties = mapOf("name" to name),
        )

    @Nested
    inner class LazyInitTests {

        @Test
        fun `tools are stable - repeated calls return same tool names`() {
            val vectorSearch = mockk<VectorSearch>()
            val rag = ToolishRag(name = "test-rag", description = "Test RAG", searchOperations = vectorSearch)

            val first = rag.tools().map { it.definition.name }
            val second = rag.tools().map { it.definition.name }

            assertEquals(first, second)
        }

        @Test
        fun `copy via withHint does not change tool structure of original`() {
            val vectorSearch = mockk<VectorSearch>()
            val rag = ToolishRag(name = "test-rag", description = "Test RAG", searchOperations = vectorSearch)

            val toolsBefore = rag.tools().map { it.definition.name }
            rag.withHint(TryHyDE(context = "ctx"))
            val toolsAfter = rag.tools().map { it.definition.name }

            assertEquals(toolsBefore, toolsAfter)
        }

        @Test
        fun `copy via withHint produces correctly initialized independent tools`() {
            val vectorSearch = mockk<VectorSearch>()
            val rag = ToolishRag(name = "test-rag", description = "Test RAG", searchOperations = vectorSearch)
            val copy = rag.withHint(TryHyDE(context = "ctx"))

            val originalToolNames = rag.tools().map { it.definition.name }
            val copyToolNames = copy.tools().map { it.definition.name }

            assertEquals(originalToolNames, copyToolNames)
            assertNotSame(rag.tools(), copy.tools())
        }

        @Test
        fun `validHints are cached consistently with toolObjects`() {
            val vectorSearch = mockk<VectorSearch>()
            val hint = TryHyDE(context = "test context")
            val rag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = vectorSearch,
                hints = listOf(hint),
            )

            val notes1 = rag.notes()
            val notes2 = rag.notes()

            assertEquals(notes1, notes2)
            assertTrue(notes1.contains("test context"))
        }
    }

    @Nested
    inner class ToolsTests {

        @Test
        fun `should add vectorSearch tool when searchOperations is VectorSearch`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = vectorSearch
            )

            val tools = toolishRag.tools()
            val toolNames = tools.map { it.definition.name }

            assertTrue(toolNames.any { it == "vectorSearch" })
        }

        @Test
        fun `should add textSearch tool when searchOperations is TextSearch`() {
            val textSearch = mockk<TextSearch>()
            every { textSearch.querySyntaxNotes } returns ""

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = textSearch
            )

            val tools = toolishRag.tools()
            val toolNames = tools.map { it.definition.name }

            assertTrue(toolNames.any { it == "textSearch" })
        }

        @Test
        fun `should add both tools when searchOperations is CoreSearchOperations`() {
            val coreSearch = mockk<CoreSearchOperations>()
            every { coreSearch.querySyntaxNotes } returns ""

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = coreSearch
            )

            val tools = toolishRag.tools()
            val toolNames = tools.map { it.definition.name }

            assertTrue(toolNames.any { it == "vectorSearch" })
            assertTrue(toolNames.any { it == "textSearch" })
        }

        @Test
        fun `should add finder tools when searchOperations is FinderOperations`() {
            val retrievalOps = mockk<FinderOperations>()

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = retrievalOps
            )

            val tools = toolishRag.tools()
            val toolNames = tools.map { it.definition.name }

            assertTrue(toolNames.any { it == "findById" })
        }

        @Test
        fun `multiple ToolishRag instances should have unique namespaced tools`() {
            val coreSearch1 = mockk<CoreSearchOperations>()
            val coreSearch2 = mockk<CoreSearchOperations>()
            every { coreSearch1.querySyntaxNotes } returns ""
            every { coreSearch2.querySyntaxNotes } returns ""

            val rag1 = ToolishRag(
                name = "books",
                description = "Book search",
                searchOperations = coreSearch1
            )

            val rag2 = ToolishRag(
                name = "movies",
                description = "Movie search",
                searchOperations = coreSearch2
            )

            val tools1 = rag1.tools()
            val tools2 = rag2.tools()

            val toolNames1 = tools1.map { it.definition.name }
            val toolNames2 = tools2.map { it.definition.name }

            // After prefixing, each RAG's tools must carry its own namespace
            val prefixed1 = rag1.prefixedTools().map { it.definition.name }
            val prefixed2 = rag2.prefixedTools().map { it.definition.name }
            assertTrue(prefixed1.contains("books_vectorSearch"))
            assertTrue(prefixed1.contains("books_textSearch"))
            assertTrue(prefixed2.contains("movies_vectorSearch"))
            assertTrue(prefixed2.contains("movies_textSearch"))

            // Prefixed names must not overlap across instances
            assertFalse(prefixed1.any { it in prefixed2 })
        }

        @Test
        fun `tool prefix should handle special characters in name`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "My Special RAG!",
                description = "Test RAG",
                searchOperations = vectorSearch
            )

            // Prefixed names: spaces and special chars all become underscores (toolPrefix() fix)
            val prefixed = toolishRag.prefixedTools().map { it.definition.name }
            assertTrue(prefixed.any { it == "my_special_rag__vectorSearch" })
        }
    }

    @Nested
    inner class NotesTests {

        @Test
        fun `should include default goal in notes`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = vectorSearch
            )

            val notes = toolishRag.notes()

            assertTrue(notes.contains("Search acceptance criteria:"))
            assertTrue(notes.contains("Continue search until the question is answered"))
        }

        @Test
        fun `notes does NOT duplicate lucene syntax notes (now lives on the textSearch tool description)`() {
            // Issue embabel/embabel-agent#1298: the lucene syntax notes used to be
            // emitted both in `notes()` AND in the hardcoded `@LlmTool` description
            // on `textSearch`, with the two free to disagree. Single source of truth
            // is now the tool's own description (composed from the store's
            // `querySyntaxNotes`); `notes()` no longer mentions them.
            val textSearch = mockk<TextSearch>()
            val support = "basic +, -, and quotes for phrases"
            every { textSearch.querySyntaxNotes } returns support

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = textSearch
            )

            assertFalse(
                toolishRag.notes().contains(support),
                "notes() must not duplicate the syntax notes — they belong on the textSearch tool's description.",
            )
            val textTool = toolishRag.tools().first { it.definition.name == "textSearch" }
            assertTrue(
                textTool.definition.description.contains(support),
                "tool description must carry the store's syntax notes; was: ${textTool.definition.description}",
            )
        }

        @Test
        fun `should include custom goal in notes`() {
            val vectorSearch = mockk<VectorSearch>()
            val customGoal = "Find all relevant documents about Kotlin"

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = vectorSearch,
                goal = customGoal
            )

            val notes = toolishRag.notes()

            assertTrue(notes.contains(customGoal))
        }
    }

    @Nested
    inner class VectorSearchToolsTests {

        @Test
        fun `vectorSearch should delegate to VectorSearch with correct parameters`() {
            val vectorSearch = mockk<VectorSearch>()
            val chunk = createChunk("chunk1", "Test content")

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.9))

            val tools = VectorSearchTools(vectorSearch)
            val result = tools.vectorSearch("test query", 10, 0.5)

            verify {
                vectorSearch.vectorSearch(
                    match<TextSimilaritySearchRequest> { request ->
                        request.query == "test query" &&
                                request.topK == 10 &&
                                request.similarityThreshold == 0.5
                    },
                    Chunk::class.java
                )
            }

            assertTrue(result.contains("1 results:"))
            assertTrue(result.contains("Test content"))
            assertTrue(result.contains("0.90"))
        }

        @Test
        fun `vectorSearch should return formatted empty results`() {
            val vectorSearch = mockk<VectorSearch>()

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns emptyList()

            val tools = VectorSearchTools(vectorSearch)
            val result = tools.vectorSearch("test query", 10, 0.5)

            assertEquals("0 results:", result)
        }

        @Test
        fun `vectorSearch should handle multiple results`() {
            val vectorSearch = mockk<VectorSearch>()
            val chunk1 = createChunk("chunk1", "First content")
            val chunk2 = createChunk("chunk2", "Second content")

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(
                SimpleSimilaritySearchResult(match = chunk1, score = 0.9),
                SimpleSimilaritySearchResult(match = chunk2, score = 0.8)
            )

            val tools = VectorSearchTools(vectorSearch)
            val result = tools.vectorSearch("test query", 10, 0.5)

            assertTrue(result.contains("2 results:"))
            assertTrue(result.contains("First content"))
            assertTrue(result.contains("Second content"))
        }

        @Test
        fun `vectorSearch should use the supplied formatter`() {

            // Arrange
            val vectorSearch = mockk<VectorSearch>()
            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(
                SimpleSimilaritySearchResult(match = createChunk("chunk1", "Low"), score = 0.5),
                SimpleSimilaritySearchResult(match = createChunk("chunk2", "High"), score = 0.9),
            )
            val tools = VectorSearchTools(vectorSearch, formatter = customFormatter)

            // Act
            val result = tools.vectorSearch("test query", 10, 0.5)

            // Assert
            assertEquals("CUSTOM chunk2,chunk1", result)
        }

        @Test
        fun `ToolishRag should pass its formatter to the vectorSearch tool`() {

            // Arrange
            val vectorSearch = mockk<VectorSearch>()
            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = createChunk("chunk1", "Content"), score = 0.9))
            val rag = ToolishRag("fmt", "Formatter RAG", vectorSearch, formatter = customFormatter)
            val tool = rag.tools().first { it.definition.name == "vectorSearch" }

            // Act
            val result = tool.call("""{"query": "test", "topK": 5, "threshold": 0.5}""")

            // Assert
            assertEquals("CUSTOM chunk1", (result as Tool.Result.Text).content)
        }
    }

    @Nested
    inner class FilterDispatchExtensionsTests {

        @Test
        fun `entities-only selection inflates topK before filtering mixed vector results`() {
            val vectorSearch = mockk<VectorSearch>()
            val request = TextSimilaritySearchRequest("test query", 0.5, 1)
            every {
                vectorSearch.vectorSearch(
                    match<TextSimilaritySearchRequest> { it.topK == 3 },
                    Retrievable::class.java,
                )
            } returns listOf(
                SimpleSimilaritySearchResult(match = createChunk("chunk", "content"), score = 0.9),
                SimpleSimilaritySearchResult(match = createEntity("person", "Alice"), score = 0.8),
            )

            val results = vectorSearch.vectorSearchWithFilterDispatch(
                request,
                Retrievable::class.java,
                metadataFilter = null,
                labelFilter = null,
                entitiesOnly = true,
            )

            assertEquals(listOf("person"), results.map { it.match.id })
        }

        @Test
        fun `filter dispatch extensions should default filters to null`() {
            val searchOperations = mockk<CoreSearchOperations>()
            val request = TextSimilaritySearchRequest("test query", 0.5, 5)
            every {
                searchOperations.vectorSearch(request, Chunk::class.java)
            } returns emptyList()
            every {
                searchOperations.textSearch(request, Chunk::class.java)
            } returns emptyList()

            val vectorResults = searchOperations.vectorSearchWithFilterDispatch(request, Chunk::class.java)
            val textResults = searchOperations.textSearchWithFilterDispatch(request, Chunk::class.java)

            assertTrue(vectorResults.isEmpty())
            assertTrue(textResults.isEmpty())
        }
    }

    @Nested
    inner class TextSearchToolsTests {

        @Test
        fun `textSearch should delegate to TextSearch with correct parameters`() {
            val textSearch = mockk<TextSearch>()
            val chunk = createChunk("chunk1", "Test content")

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.85))

            val tools = TextSearchTools(textSearch)
            val result = tools.textSearch("+kotlin +coroutines", 5, 0.7)

            verify {
                textSearch.textSearch(
                    match<TextSimilaritySearchRequest> { request ->
                        request.query == "+kotlin +coroutines" &&
                                request.topK == 5 &&
                                request.similarityThreshold == 0.7
                    },
                    Chunk::class.java
                )
            }

            assertTrue(result.contains("1 results:"))
            assertTrue(result.contains("Test content"))
        }

        @Test
        fun `textSearch should return formatted empty results`() {
            val textSearch = mockk<TextSearch>()

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns emptyList()

            val tools = TextSearchTools(textSearch)
            val result = tools.textSearch("nonexistent", 10, 0.5)

            assertEquals("0 results:", result)
        }

        @Test
        fun `textSearch should use native filtering when supported`() {
            val textSearch = mockk<FilteringTextSearch>()
            val metadataFilter = PropertyFilter.eq("ownerId", "alice")
            val chunk = createChunk("chunk1", "Alice's content")
            every {
                textSearch.textSearchWithFilter(
                    any<TextSimilaritySearchRequest>(),
                    Chunk::class.java,
                    metadataFilter,
                    null,
                )
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.9))
            val tools = TextSearchTools(textSearch, metadataFilter = metadataFilter)

            val result = tools.textSearch("test query", 5, 0.5)

            verify(exactly = 1) {
                textSearch.textSearchWithFilter(
                    match<TextSimilaritySearchRequest> { it.topK == 5 },
                    Chunk::class.java,
                    metadataFilter,
                    null,
                )
            }
            assertTrue(result.contains("Alice's content"))
        }

        @Test
        fun `textSearch should inflate topK and post-filter when native filtering is unavailable`() {
            val textSearch = mockk<TextSearch>()
            val metadataFilter = PropertyFilter.eq("ownerId", "alice")
            val included = Chunk(
                id = "included",
                text = "Alice's content",
                parentId = "parent",
                metadata = mapOf("ownerId" to "alice"),
            )
            val excluded = Chunk(
                id = "excluded",
                text = "Bob's content",
                parentId = "parent",
                metadata = mapOf("ownerId" to "bob"),
            )
            val truncated = Chunk(
                id = "truncated",
                text = "Alice's lower-ranked content",
                parentId = "parent",
                metadata = mapOf("ownerId" to "alice"),
            )
            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(
                SimpleSimilaritySearchResult(match = excluded, score = 0.9),
                SimpleSimilaritySearchResult(match = included, score = 0.8),
                SimpleSimilaritySearchResult(match = truncated, score = 0.7),
            )
            val tools = TextSearchTools(textSearch, metadataFilter = metadataFilter)

            val result = tools.textSearch("test query", 1, 0.5)

            verify(exactly = 1) {
                textSearch.textSearch(
                    match<TextSimilaritySearchRequest> { it.topK == 3 },
                    Chunk::class.java,
                )
            }
            assertTrue(result.contains("Alice's content"))
            assertFalse(result.contains("Bob's content"))
            assertFalse(result.contains("Alice's lower-ranked content"))
        }

        @Test
        fun `textSearch should use the supplied formatter`() {

            // Arrange
            val textSearch = mockk<TextSearch>()
            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(
                SimpleSimilaritySearchResult(match = createChunk("chunk1", "Low"), score = 0.5),
                SimpleSimilaritySearchResult(match = createChunk("chunk2", "High"), score = 0.85),
            )
            val tools = TextSearchTools(textSearch, formatter = customFormatter)

            // Act
            val result = tools.textSearch("+kotlin", 5, 0.4)

            // Assert
            assertEquals("CUSTOM chunk2,chunk1", result)
        }

        @Test
        fun `ToolishRag should pass its formatter to the textSearch tool`() {

            // Arrange
            val textSearch = mockk<TextSearch>()
            every { textSearch.querySyntaxNotes } returns ""
            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = createChunk("chunk1", "Content"), score = 0.85))
            val rag = ToolishRag("fmt", "Formatter RAG", textSearch, formatter = customFormatter)
            val tool = rag.tools().first { it.definition.name == "textSearch" }

            // Act
            val result = tool.call("""{"query": "test", "topK": 5, "threshold": 0.5}""")

            // Assert
            assertEquals("CUSTOM chunk1", (result as Tool.Result.Text).content)
        }

    }

    @Nested
    inner class RegexSearchToolsTests {

        @Test
        fun `regexSearch should delegate to RegexSearchOperations with correct parameters`() {
            val regexSearch = mockk<RegexSearchOperations>()
            val chunk = createChunk("chunk1", "Error E001 occurred")

            every {
                regexSearch.regexSearch(any<Regex>(), any(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 1.0))

            val tools = RegexSearchTools(regexSearch)
            val result = tools.regexSearch("E\\d{3}", 10)

            verify {
                regexSearch.regexSearch(
                    match<Regex> { it.pattern == "E\\d{3}" },
                    10,
                    Chunk::class.java
                )
            }

            assertTrue(result.contains("1 results:"))
            assertTrue(result.contains("Error E001 occurred"))
        }

        @Test
        fun `regexSearch should return formatted empty results`() {
            val regexSearch = mockk<RegexSearchOperations>()

            every {
                regexSearch.regexSearch(any<Regex>(), any(), Chunk::class.java)
            } returns emptyList()

            val tools = RegexSearchTools(regexSearch)
            val result = tools.regexSearch("nonexistent pattern", 10)

            assertEquals("0 results:", result)
        }

        @Test
        fun `regexSearch should handle multiple matches`() {
            val regexSearch = mockk<RegexSearchOperations>()
            val chunk1 = createChunk("chunk1", "Error E001")
            val chunk2 = createChunk("chunk2", "Error E002")

            every {
                regexSearch.regexSearch(any<Regex>(), any(), Chunk::class.java)
            } returns listOf(
                SimpleSimilaritySearchResult(match = chunk1, score = 1.0),
                SimpleSimilaritySearchResult(match = chunk2, score = 1.0)
            )

            val tools = RegexSearchTools(regexSearch)
            val result = tools.regexSearch("E\\d{3}", 10)

            assertTrue(result.contains("2 results:"))
            assertTrue(result.contains("Error E001"))
            assertTrue(result.contains("Error E002"))
        }

        @Test
        fun `regexSearch should use the supplied formatter`() {

            // Arrange
            val regexSearch = mockk<RegexSearchOperations>()
            every {
                regexSearch.regexSearch(any<Regex>(), any(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = createChunk("chunk1", "Error E001"), score = 1.0))
            val tools = RegexSearchTools(regexSearch, formatter = customFormatter)

            // Act
            val result = tools.regexSearch("E\\d{3}", 10)

            // Assert
            assertEquals("CUSTOM chunk1", result)
        }

        @Test
        fun `ToolishRag should pass its formatter to the regexSearch tool`() {

            // Arrange
            val regexSearch = mockk<RegexSearchOperations>()
            every {
                regexSearch.regexSearch(any<Regex>(), any(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = createChunk("chunk1", "Error E001"), score = 1.0))
            val rag = ToolishRag("fmt", "Formatter RAG", regexSearch, formatter = customFormatter)
            val tool = rag.tools().first { it.definition.name == "regexSearch" }

            // Act
            val result = tool.call("""{"regex": "E\\d{3}", "topK": 10}""")

            // Assert
            assertEquals("CUSTOM chunk1", (result as Tool.Result.Text).content)
        }
    }

    @Nested
    inner class ResultExpanderToolsTests {

        @Test
        fun `broadenChunk should return message when expansion has no chunks`() {
            val resultExpander = mockk<ResultExpander>()
            every {
                resultExpander.expandResult("chunk-1", ResultExpander.Method.SEQUENCE, 2)
            } returns emptyList()

            val tools = ResultExpanderTools(resultExpander)
            val result = tools.broadenChunk("chunk-1")

            assertEquals("No adjacent chunks found for this section.", result)
        }

        @Test
        fun `broadenChunk should ignore non chunk elements and return empty message`() {
            val resultExpander = mockk<ResultExpander>()
            val nonChunkElement = mockk<ContentElement>(relaxed = true)
            every {
                resultExpander.expandResult("chunk-1", ResultExpander.Method.SEQUENCE, 2)
            } returns listOf(nonChunkElement)

            val tools = ResultExpanderTools(resultExpander)
            val result = tools.broadenChunk("chunk-1")

            assertEquals("No adjacent chunks found for this section.", result)
        }

        @Test
        fun `zoomOut should return message when expansion has no embeddables`() {
            val resultExpander = mockk<ResultExpander>()
            every {
                resultExpander.expandResult("node-1", ResultExpander.Method.ZOOM_OUT, 1)
            } returns emptyList()

            val tools = ResultExpanderTools(resultExpander)
            val result = tools.zoomOut("node-1")

            assertEquals("No parent section found.", result)
        }

        @Test
        fun `zoomOut should ignore non embeddable elements and return empty message`() {
            val resultExpander = mockk<ResultExpander>()
            val nonEmbeddableElement = mockk<ContentElement>(relaxed = true)
            every {
                resultExpander.expandResult("node-1", ResultExpander.Method.ZOOM_OUT, 1)
            } returns listOf(nonEmbeddableElement)

            val tools = ResultExpanderTools(resultExpander)
            val result = tools.zoomOut("node-1")

            assertEquals("No parent section found.", result)
        }

        @Test
        fun `zoomOut truncates result exceeding maxZoomOutChars`() {
            val resultExpander = mockk<ResultExpander>()
            val largeContent = "x".repeat(1000)
            val chunk = mockk<Chunk>(relaxed = true)
            every { chunk.id } returns "chunk-1"
            every { chunk.embeddableValue() } returns largeContent
            every {
                resultExpander.expandResult("chunk-1", ResultExpander.Method.ZOOM_OUT, 1)
            } returns listOf(chunk)

            val tools = ResultExpanderTools(resultExpander, maxZoomOutChars = 100)
            val result = tools.zoomOut("chunk-1")

            assertTrue(result.contains("[TRUNCATED"))
            assertTrue(result.contains("broadenChunk"))
        }

        @Test
        fun `zoomOut does not truncate result within maxZoomOutChars`() {
            val resultExpander = mockk<ResultExpander>()
            val chunk = mockk<Chunk>(relaxed = true)
            every { chunk.id } returns "chunk-1"
            every { chunk.embeddableValue() } returns "short content"
            every {
                resultExpander.expandResult("chunk-1", ResultExpander.Method.ZOOM_OUT, 1)
            } returns listOf(chunk)

            val tools = ResultExpanderTools(resultExpander, maxZoomOutChars = 50_000)
            val result = tools.zoomOut("chunk-1")

            assertFalse(result.contains("[TRUNCATED"))
        }

        @Test
        fun `default maxZoomOutChars is 25000`() {
            assertEquals(25_000, ResultExpanderTools.DEFAULT_MAX_ZOOM_OUT_CHARS)
        }

        @Test
        fun `broadenChunk uses custom chunksToAdd parameter`() {
            val resultExpander = mockk<ResultExpander>()
            val chunk = mockk<Chunk>(relaxed = true)
            every { chunk.id } returns "chunk-1"
            every { chunk.text } returns "Adjacent content"
            every {
                resultExpander.expandResult("chunk-1", ResultExpander.Method.SEQUENCE, 5)
            } returns listOf(chunk)

            val tools = ResultExpanderTools(resultExpander)
            val result = tools.broadenChunk("chunk-1", chunksToAdd = 5)

            assertTrue(result.contains("Adjacent content"))
            verify { resultExpander.expandResult("chunk-1", ResultExpander.Method.SEQUENCE, 5) }
        }

        @Test
        fun `broadenChunk returns formatted content for multiple chunks`() {
            val resultExpander = mockk<ResultExpander>()
            val chunk1 = mockk<Chunk>(relaxed = true)
            val chunk2 = mockk<Chunk>(relaxed = true)
            every { chunk1.id } returns "chunk-1"
            every { chunk1.text } returns "First chunk"
            every { chunk2.id } returns "chunk-2"
            every { chunk2.text } returns "Second chunk"
            every {
                resultExpander.expandResult("chunk-1", ResultExpander.Method.SEQUENCE, 2)
            } returns listOf(chunk1, chunk2)

            val tools = ResultExpanderTools(resultExpander)
            val result = tools.broadenChunk("chunk-1")

            assertTrue(result.contains("Chunk ID: chunk-1"))
            assertTrue(result.contains("Chunk ID: chunk-2"))
            assertTrue(result.contains("First chunk"))
            assertTrue(result.contains("Second chunk"))
        }
    }

    @Nested
    inner class ResultsListenerTests {

        @Test
        fun `vectorSearch should publish event with non-negative running time`() {
            val vectorSearch = mockk<VectorSearch>()
            val chunk = createChunk("chunk1", "Test content")
            var capturedEvent: ResultsEvent? = null

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.9))

            val listener = ResultsListener { event -> capturedEvent = event }
            val tools = VectorSearchTools(vectorSearch, resultsListener = listener)
            tools.vectorSearch("test query", 10, 0.5)

            assertTrue(capturedEvent != null)
            assertTrue(capturedEvent!!.runningTime >= java.time.Duration.ZERO)
            assertTrue(capturedEvent!!.timestamp <= java.time.Instant.now())
            assertEquals("test query", capturedEvent!!.query)
            assertEquals(1, capturedEvent!!.results.size)
        }

        @Test
        fun `textSearch should publish event with non-negative running time`() {
            val textSearch = mockk<TextSearch>()
            val chunk = createChunk("chunk1", "Test content")
            var capturedEvent: ResultsEvent? = null

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.85))

            val listener = ResultsListener { event -> capturedEvent = event }
            val tools = TextSearchTools(textSearch, resultsListener = listener)
            tools.textSearch("+kotlin", 5, 0.7)

            assertTrue(capturedEvent != null)
            assertTrue(capturedEvent!!.runningTime >= java.time.Duration.ZERO)
            assertTrue(capturedEvent!!.timestamp <= java.time.Instant.now())
            assertEquals("+kotlin", capturedEvent!!.query)
            assertEquals(1, capturedEvent!!.results.size)
        }

        @Test
        fun `regexSearch should publish event with non-negative running time`() {
            val regexSearch = mockk<RegexSearchOperations>()
            val chunk = createChunk("chunk1", "Error E001")
            var capturedEvent: ResultsEvent? = null

            every {
                regexSearch.regexSearch(any<Regex>(), any(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 1.0))

            val listener = ResultsListener { event -> capturedEvent = event }
            val tools =
                RegexSearchTools(regexSearch, metadataFilter = null, labelFilter = null, resultsListener = listener)
            tools.regexSearch("E\\d{3}", 10)

            assertTrue(capturedEvent != null)
            assertTrue(capturedEvent!!.runningTime >= java.time.Duration.ZERO)
            assertTrue(capturedEvent!!.timestamp <= java.time.Instant.now())
            assertEquals("E\\d{3}", capturedEvent!!.query)
            assertEquals(1, capturedEvent!!.results.size)
        }

        @Test
        fun `timestamp should represent start time calculated from running time`() {
            val vectorSearch = mockk<VectorSearch>()
            val chunk = createChunk("chunk1", "Test content")
            var capturedEvent: ResultsEvent? = null

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } answers {
                Thread.sleep(50) // Simulate 50ms search time
                listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.9))
            }

            val beforeSearch = java.time.Instant.now()
            val listener = ResultsListener { event -> capturedEvent = event }
            val tools = VectorSearchTools(vectorSearch, resultsListener = listener)
            tools.vectorSearch("test query", 10, 0.5)
            val afterSearch = java.time.Instant.now()

            assertTrue(capturedEvent != null)
            assertTrue(capturedEvent!!.runningTime >= java.time.Duration.ofMillis(50))
            assertTrue(capturedEvent!!.runningTime < java.time.Duration.ofSeconds(1))
            // Timestamp should be the start time (before or at beforeSearch)
            assertTrue(capturedEvent!!.timestamp >= beforeSearch.minusMillis(10))
            assertTrue(capturedEvent!!.timestamp <= afterSearch.minus(capturedEvent!!.runningTime).plusMillis(10))
        }
    }

    @Nested
    inner class IntegrationTests {

        @Test
        fun `tools should return working tools that delegate correctly`() {
            val coreSearch = mockk<CoreSearchOperations>()
            val chunk = createChunk("chunk1", "Integration test content")

            every {
                coreSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.95))

            every {
                coreSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.85))

            // Required since #1298 fix: textSearch tool's description is composed
            // from the store's querySyntaxNotes at first definition access.
            every { coreSearch.querySyntaxNotes } returns "test syntax"

            val toolishRag = ToolishRag(
                name = "integration-test",
                description = "Integration Test RAG",
                searchOperations = coreSearch
            )

            val tools = toolishRag.tools()
            val toolNames = tools.map { it.definition.name }
            assertTrue(toolNames.contains("vectorSearch"))
            assertTrue(toolNames.contains("textSearch"))

            // Get and use vectorSearch tool
            val vectorTool = tools.first { it.definition.name == "vectorSearch" }
            val vectorResult = vectorTool.call("""{"query": "test", "topK": 5, "threshold": 0.5}""")
            assertTrue((vectorResult as com.embabel.agent.api.tool.Tool.Result.Text).content.contains("Integration test content"))

            // Get and use textSearch tool
            val textTool = tools.first { it.definition.name == "textSearch" }
            val textResult = textTool.call("""{"query": "test", "topK": 5, "threshold": 0.5}""")
            assertTrue((textResult as com.embabel.agent.api.tool.Tool.Result.Text).content.contains("Integration test content"))

            verify(exactly = 1) { coreSearch.vectorSearch(any(), Chunk::class.java) }
            verify(exactly = 1) { coreSearch.textSearch(any(), Chunk::class.java) }
        }
    }

    @Nested
    inner class ConstructorTests {

        @Test
        fun `should use default goal when not specified`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "test",
                description = "Test",
                searchOperations = vectorSearch
            )

            assertEquals(ToolishRag.DEFAULT_GOAL, toolishRag.goal)
        }

        @Test
        fun `should use default formatter when not specified`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "test",
                description = "Test",
                searchOperations = vectorSearch
            )

            assertEquals(SimpleRetrievableResultsFormatter, toolishRag.formatter)
        }

        @Test
        fun `should accept custom formatter`() {
            val vectorSearch = mockk<VectorSearch>()
            val customFormatter = mockk<RetrievableResultsFormatter>()

            val toolishRag = ToolishRag(
                name = "test",
                description = "Test",
                searchOperations = vectorSearch,
                formatter = customFormatter
            )

            assertEquals(customFormatter, toolishRag.formatter)
        }

        @Test
        fun `withFormatter returns new instance with updated formatter`() {

            // Arrange
            val vectorSearch = mockk<VectorSearch>()
            val original = ToolishRag(name = "test", description = "Test", searchOperations = vectorSearch)

            // Act
            val updated = original.withFormatter(customFormatter)

            // Assert
            assertSame(customFormatter, updated.formatter)
            assertSame(SimpleRetrievableResultsFormatter, original.formatter)
        }

        @Test
        fun `withFormatter applies the formatter to the search tools`() {

            // Arrange
            val vectorSearch = mockk<VectorSearch>()
            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = createChunk("chunk1", "Content"), score = 0.9))
            val rag = ToolishRag("fmt", "Formatter RAG", vectorSearch).withFormatter(customFormatter)
            val tool = rag.tools().first { it.definition.name == "vectorSearch" }

            // Act
            val result = tool.call("""{"query": "test", "topK": 5, "threshold": 0.5}""")

            // Assert
            assertEquals("CUSTOM chunk1", (result as Tool.Result.Text).content)
        }

        @Test
        fun `should expose name and description`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "my-rag",
                description = "My RAG description",
                searchOperations = vectorSearch
            )

            assertEquals("my-rag", toolishRag.name)
            assertEquals("My RAG description", toolishRag.description)
        }

        @Test
        fun `should use default maxZoomOutChars`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "test",
                description = "Test",
                searchOperations = vectorSearch,
            )

            assertEquals(ResultExpanderTools.DEFAULT_MAX_ZOOM_OUT_CHARS, toolishRag.maxZoomOutChars)
        }

        @Test
        fun `withMaxZoomOutChars returns new instance with updated value`() {
            val vectorSearch = mockk<VectorSearch>()

            val original = ToolishRag(
                name = "test",
                description = "Test",
                searchOperations = vectorSearch,
            )
            val updated = original.withMaxZoomOutChars(50_000)

            assertEquals(50_000, updated.maxZoomOutChars)
            assertEquals(ResultExpanderTools.DEFAULT_MAX_ZOOM_OUT_CHARS, original.maxZoomOutChars)
        }

        @Test
        fun `withLabelFilter returns new instance with updated labelFilter`() {
            val vectorSearch = mockk<VectorSearch>()
            val original = ToolishRag(name = "test", description = "Test", searchOperations = vectorSearch)
            val metadataFilter = PropertyFilter.eq("ownerId", "alice")
            val labelFilter = LabelFilter.hasAnyLabel("Person")

            val updated = original
                .withMetadataFilter(metadataFilter)
                .withLabelFilter(labelFilter)

            assertEquals(labelFilter, updated.labelFilter)
            assertEquals(metadataFilter, updated.metadataFilter)
            assertNull(original.labelFilter)
        }
    }

    @Nested
    inner class MultiTypeVectorSearchTests {

        @Test
        fun `vectorSearch should search for all types in searchFor list`() {
            val vectorSearch = mockk<VectorSearch>()
            val chunk = createChunk("chunk1", "Chunk content")
            val entity = createEntity("entity1", "Entity name")

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.9))

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), SimpleNamedEntityData::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = entity, score = 0.8))

            val tools = VectorSearchTools(
                vectorSearch,
                searchFor = listOf(Chunk::class.java, SimpleNamedEntityData::class.java)
            )
            val result = tools.vectorSearch("test query", 10, 0.5)

            verify { vectorSearch.vectorSearch(any(), Chunk::class.java) }
            verify { vectorSearch.vectorSearch(any(), SimpleNamedEntityData::class.java) }

            assertTrue(result.contains("2 results:"))
            assertTrue(result.contains("Chunk content"))
            assertTrue(result.contains(ENTITY_LABEL))
        }

        @Test
        fun `vectorSearch should deduplicate results by id keeping highest score`() {
            val vectorSearch = mockk<VectorSearch>()
            val chunkLowScore = createChunk("shared-id", "Chunk content")
            val chunkHighScore = createChunk("shared-id", "Chunk content")

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunkLowScore, score = 0.7))

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), SimpleNamedEntityData::class.java)
            } returns listOf(
                SimpleSimilaritySearchResult(
                    match = createEntity("shared-id", "Entity name"),
                    score = 0.9
                )
            )

            val tools = VectorSearchTools(
                vectorSearch,
                searchFor = listOf(Chunk::class.java, SimpleNamedEntityData::class.java)
            )
            val result = tools.vectorSearch("test query", 10, 0.5)

            assertTrue(result.contains("1 results:"))
            assertTrue(result.contains("0.90"))
        }

        @Test
        fun `vectorSearch should return results sorted by score descending`() {
            val vectorSearch = mockk<VectorSearch>()
            val chunk1 = createChunk("chunk1", "First chunk")
            val chunk2 = createChunk("chunk2", "Second chunk")
            val entity = createEntity("entity1", "Entity")

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(
                SimpleSimilaritySearchResult(match = chunk1, score = 0.5),
                SimpleSimilaritySearchResult(match = chunk2, score = 0.9)
            )

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), SimpleNamedEntityData::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = entity, score = 0.7))

            val tools = VectorSearchTools(
                vectorSearch,
                searchFor = listOf(Chunk::class.java, SimpleNamedEntityData::class.java)
            )
            val result = tools.vectorSearch("test query", 10, 0.5)

            assertTrue(result.contains("3 results:"))
            val score09Index = result.indexOf("0.90")
            val score07Index = result.indexOf("0.70")
            val score05Index = result.indexOf("0.50")
            assertTrue(score09Index < score07Index)
            assertTrue(score07Index < score05Index)
        }

        @Test
        fun `vectorSearch should publish event with deduplicated results`() {
            val vectorSearch = mockk<VectorSearch>()
            val chunk = createChunk("shared-id", "Content")
            val entity = createEntity("shared-id", "Entity")
            var capturedEvent: ResultsEvent? = null

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.6))

            every {
                vectorSearch.vectorSearch(any<TextSimilaritySearchRequest>(), SimpleNamedEntityData::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = entity, score = 0.8))

            val listener = ResultsListener { event -> capturedEvent = event }
            val tools = VectorSearchTools(
                vectorSearch,
                searchFor = listOf(Chunk::class.java, SimpleNamedEntityData::class.java),
                resultsListener = listener
            )
            tools.vectorSearch("test query", 10, 0.5)

            assertTrue(capturedEvent != null)
            assertEquals(1, capturedEvent!!.results.size)
            assertEquals(0.8, capturedEvent!!.results[0].score)
        }
    }

    @Nested
    inner class MultiTypeTextSearchTests {

        @Test
        fun `textSearch should search for all types in searchFor list`() {
            val textSearch = mockk<TextSearch>()
            val chunk = createChunk("chunk1", "Chunk content")
            val entity = createEntity("entity1", "Entity name")

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.85))

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), SimpleNamedEntityData::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = entity, score = 0.75))

            val tools = TextSearchTools(
                textSearch,
                searchFor = listOf(Chunk::class.java, SimpleNamedEntityData::class.java)
            )
            val result = tools.textSearch("+kotlin", 5, 0.7)

            verify { textSearch.textSearch(any(), Chunk::class.java) }
            verify { textSearch.textSearch(any(), SimpleNamedEntityData::class.java) }

            assertTrue(result.contains("2 results:"))
            assertTrue(result.contains("Chunk content"))
            assertTrue(result.contains(ENTITY_LABEL))
        }

        @Test
        fun `textSearch should deduplicate results by id keeping highest score`() {
            val textSearch = mockk<TextSearch>()
            val chunk = createChunk("shared-id", "Chunk content")
            val entity = createEntity("shared-id", "Entity name")

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.6))

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), SimpleNamedEntityData::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = entity, score = 0.9))

            val tools = TextSearchTools(
                textSearch,
                searchFor = listOf(Chunk::class.java, SimpleNamedEntityData::class.java)
            )
            val result = tools.textSearch("+test", 10, 0.5)

            assertTrue(result.contains("1 results:"))
            assertTrue(result.contains("0.90"))
        }

        @Test
        fun `textSearch should return results sorted by score descending`() {
            val textSearch = mockk<TextSearch>()
            val chunk1 = createChunk("chunk1", "First chunk")
            val chunk2 = createChunk("chunk2", "Second chunk")
            val entity = createEntity("entity1", "Entity")

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(
                SimpleSimilaritySearchResult(match = chunk1, score = 0.4),
                SimpleSimilaritySearchResult(match = chunk2, score = 0.8)
            )

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), SimpleNamedEntityData::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = entity, score = 0.6))

            val tools = TextSearchTools(
                textSearch,
                searchFor = listOf(Chunk::class.java, SimpleNamedEntityData::class.java)
            )
            val result = tools.textSearch("+test", 10, 0.3)

            assertTrue(result.contains("3 results:"))
            val score08Index = result.indexOf("0.80")
            val score06Index = result.indexOf("0.60")
            val score04Index = result.indexOf("0.40")
            assertTrue(score08Index < score06Index)
            assertTrue(score06Index < score04Index)
        }

        @Test
        fun `textSearch should publish event with deduplicated results`() {
            val textSearch = mockk<TextSearch>()
            val chunk = createChunk("shared-id", "Content")
            val entity = createEntity("shared-id", "Entity")
            var capturedEvent: ResultsEvent? = null

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.5))

            every {
                textSearch.textSearch(any<TextSimilaritySearchRequest>(), SimpleNamedEntityData::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = entity, score = 0.9))

            val listener = ResultsListener { event -> capturedEvent = event }
            val tools = TextSearchTools(
                textSearch,
                searchFor = listOf(Chunk::class.java, SimpleNamedEntityData::class.java),
                resultsListener = listener
            )
            tools.textSearch("+kotlin", 5, 0.4)

            assertTrue(capturedEvent != null)
            assertEquals(1, capturedEvent!!.results.size)
            assertEquals(0.9, capturedEvent!!.results[0].score)
        }
    }

    @Nested
    inner class TypeRetrievalToolsTests {

        @Test
        fun `isTypeSupported should return supported when type is supported`() {
            val typeRetrievalOps = mockk<TypeRetrievalOperations>()

            every { typeRetrievalOps.supportsType("Chunk") } returns true

            val tools = TypeRetrievalTools(typeRetrievalOps)
            val result = tools.isTypeSupported("Chunk")

            assertEquals("Type 'Chunk' is supported", result)
        }

        @Test
        fun `isTypeSupported should return not supported when type is not supported`() {
            val typeRetrievalOps = mockk<TypeRetrievalOperations>()

            every { typeRetrievalOps.supportsType("Chunk") } returns false

            val tools = TypeRetrievalTools(typeRetrievalOps)
            val result = tools.isTypeSupported("Chunk")

            assertEquals("Type 'Chunk' is not supported by this store", result)
        }
    }

    @Nested
    inner class FinderToolsTests {

        @Test
        fun `findById should return formatted result when found`() {
            val retrievalOps = mockk<FinderOperations>()
            val chunk = createChunk("chunk1", "Test content")

            every { retrievalOps.supportsType("Chunk") } returns true
            every { retrievalOps.findById<Retrievable>("chunk1", "Chunk") } returns chunk

            val tools = FinderTools(retrievalOps)
            val result = tools.findById("chunk1", "Chunk")

            assertTrue(result.contains("Found"))
            assertTrue(result.contains("chunk1"))
            assertTrue(result.contains("chunk: Test content"))
        }

        @Test
        fun `findById should return not found message when item not found`() {
            val retrievalOps = mockk<FinderOperations>()

            every { retrievalOps.supportsType("Chunk") } returns true
            every { retrievalOps.findById<Retrievable>("nonexistent", "Chunk") } returns null

            val tools = FinderTools(retrievalOps)
            val result = tools.findById("nonexistent", "Chunk")

            assertEquals("No item found with id 'nonexistent' of type 'Chunk'", result)
        }

        @Test
        fun `findById should return error when type not supported`() {
            val retrievalOps = mockk<FinderOperations>()

            every { retrievalOps.supportsType("Chunk") } returns false

            val tools = FinderTools(retrievalOps)
            val result = tools.findById("id1", "Chunk")

            assertTrue(result.contains("Type 'Chunk' is not supported"))
        }

        @Test
        fun `findById should work with entity types`() {
            val retrievalOps = mockk<FinderOperations>()
            val entity = createEntity("entity1", "Test Entity")

            every { retrievalOps.supportsType("SimpleNamedEntityData") } returns true
            every { retrievalOps.findById<Retrievable>("entity1", "SimpleNamedEntityData") } returns entity

            val tools = FinderTools(retrievalOps)
            val result = tools.findById("entity1", "SimpleNamedEntityData")

            assertTrue(result.contains("Found SimpleNamedEntityData with id 'entity1'"))
        }
    }

    @Nested
    inner class ToolInterfaceTests {

        @Test
        fun `ToolishRag implements Tool interface`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG description",
                searchOperations = vectorSearch
            )

            // ToolishRag should be usable as a Tool
            assertTrue(toolishRag is Tool)
        }

        @Test
        fun `definition has correct name and description`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "my-rag",
                description = "Search my knowledge base",
                searchOperations = vectorSearch
            )

            assertEquals("my-rag", toolishRag.definition.name)
            assertEquals("Search my knowledge base", toolishRag.definition.description)
        }

        @Test
        fun `tools returns flat list of namespaced inner tools`() {
            val coreSearch = mockk<CoreSearchOperations>()
            every { coreSearch.querySyntaxNotes } returns ""

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = coreSearch
            )

            val tools = toolishRag.tools()
            val toolNames = tools.map { it.definition.name }

            // tools() returns bare names; namingStrategy is applied by withReference()
            assertTrue(toolNames.contains("vectorSearch"))
            assertTrue(toolNames.contains("textSearch"))
        }

        @Test
        fun `Tool interface wraps inner tools in MatryoshkaTool`() {
            val coreSearch = mockk<CoreSearchOperations>()
            every { coreSearch.querySyntaxNotes } returns ""

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = coreSearch
            )

            // When used as Tool directly, definition comes from UnfoldingTool facade
            assertEquals("test-rag", toolishRag.definition.name)
            assertEquals("Test RAG", toolishRag.definition.description)
        }

        @Test
        fun `call delegates to MatryoshkaTool`() {
            val coreSearch = mockk<CoreSearchOperations>()
            every { coreSearch.querySyntaxNotes } returns ""
            val chunk = Chunk(id = "chunk1", text = "Test content", parentId = "parent", metadata = emptyMap())

            every {
                coreSearch.vectorSearch(any<TextSimilaritySearchRequest>(), Chunk::class.java)
            } returns listOf(SimpleSimilaritySearchResult(match = chunk, score = 0.9))

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = coreSearch
            )

            // Call with vectorSearch inner tool
            val result = toolishRag.call("""{"tool": "vectorSearch", "input": {"query": "test", "topK": 5, "threshold": 0.5}}""")

            assertTrue(result is Tool.Result.Text)
            val textResult = result as Tool.Result.Text
            assertTrue(textResult.content.contains("vectorSearch"))
        }

        @Test
        fun `Tool facade is cached and reused`() {
            val vectorSearch = mockk<VectorSearch>()

            val toolishRag = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = vectorSearch
            )

            // Multiple calls to definition should return the same cached facade
            val definition1 = toolishRag.definition
            val definition2 = toolishRag.definition

            assertSame(definition1, definition2)
        }

        @Test
        fun `can use ToolishRag directly as Tool`() {
            val vectorSearch = mockk<VectorSearch>()

            val tool: Tool = ToolishRag(
                name = "test-rag",
                description = "Test RAG",
                searchOperations = vectorSearch
            )

            assertNotNull(tool.definition)
            assertEquals("test-rag", tool.definition.name)
        }
    }

    /**
     * Issue [embabel/embabel-agent#1298](https://github.com/embabel/embabel-agent/issues/1298):
     * `textSearch`'s tool description used to be hardcoded ("+term required, * wildcard,
     * ~ fuzzy", etc.) regardless of what the backing store actually supported. Stores
     * could override `querySyntaxNotes` to describe their real capabilities (e.g.
     * `PgVectorStore` → "PostgreSQL substring matching only", `DirectoryTextSearch` →
     * "Not supported"), but the LLM saw the hardcoded description AND those notes,
     * potentially in conflict.
     *
     * Fix: build the textSearch tool dynamically with the description composed from
     * the store's `querySyntaxNotes` at construction time. Single source of truth.
     */
    @Nested
    inner class TextSearchDynamicDescription {

        @Test
        fun `tool description includes the store's querySyntaxNotes verbatim`() {
            val textSearch = mockk<TextSearch>()
            every { textSearch.querySyntaxNotes } returns "PostgreSQL substring matching only"

            val rag = ToolishRag(
                name = "pg-store",
                description = "PG-backed store",
                searchOperations = textSearch,
            )
            val textTool = rag.tools().first { it.definition.name == "textSearch" }

            assertTrue(
                textTool.definition.description.contains("PostgreSQL substring matching only"),
                "tool description must include the store's querySyntaxNotes; was: ${textTool.definition.description}",
            )
        }

        @Test
        fun `description varies when stores report different syntax`() {
            val luceneStore = mockk<TextSearch>()
            every { luceneStore.querySyntaxNotes } returns "Full Lucene syntax supported"
            val substringStore = mockk<TextSearch>()
            every { substringStore.querySyntaxNotes } returns "Substring matching only — no operators"

            val luceneRag = ToolishRag("lucene", "lucene", searchOperations = luceneStore)
            val substringRag = ToolishRag("substring", "substring", searchOperations = substringStore)

            val luceneDesc = luceneRag.tools()
                .first { it.definition.name == "textSearch" }.definition.description
            val substringDesc = substringRag.tools()
                .first { it.definition.name == "textSearch" }.definition.description

            assertTrue(luceneDesc.contains("Full Lucene"), luceneDesc)
            assertTrue(substringDesc.contains("Substring matching only"), substringDesc)
            // The two descriptions must NOT both leak each other's syntax — that's
            // the contradiction the old hardcoded description caused.
            assertFalse(luceneDesc.contains("Substring matching only"))
            assertFalse(substringDesc.contains("Full Lucene"))
        }

        @Test
        fun `description omits the syntax line entirely when store reports nothing`() {
            val textSearch = mockk<TextSearch>()
            every { textSearch.querySyntaxNotes } returns ""

            val rag = ToolishRag("blank", "blank", searchOperations = textSearch)
            val textTool = rag.tools().first { it.definition.name == "textSearch" }

            // The base sentence is still there...
            assertTrue(textTool.definition.description.contains("Perform BM25 text search"))
            // ...but no dangling "Query syntax: " with empty contents that would
            // confuse the LLM ("syntax = nothing? do I just type random words?").
            assertFalse(
                textTool.definition.description.contains("Query syntax:"),
                "should not emit a 'Query syntax: ' line when the store reports nothing",
            )
        }

        @Test
        fun `query parameter description also reflects the store's syntax`() {
            val textSearch = mockk<TextSearch>()
            every { textSearch.querySyntaxNotes } returns "PostgreSQL `LIKE` patterns with %"

            val rag = ToolishRag("pg", "pg", searchOperations = textSearch)
            val textTool = rag.tools().first { it.definition.name == "textSearch" }
            val queryParam = textTool.definition.inputSchema.parameters.first { it.name == "query" }

            assertTrue(
                queryParam.description.contains("PostgreSQL `LIKE` patterns with %"),
                "query parameter description must reflect the store's syntax; was: ${queryParam.description}",
            )
        }

        @Test
        fun `notes does not contain the syntax notes (single source of truth is the tool description)`() {
            val textSearch = mockk<TextSearch>()
            val syntax = "Some-very-distinctive-token-only-this-test-uses"
            every { textSearch.querySyntaxNotes } returns syntax

            val rag = ToolishRag("test", "test", searchOperations = textSearch)

            assertFalse(
                rag.notes().contains(syntax),
                "notes() must not duplicate the syntax notes; the textSearch tool description owns them.",
            )
        }
    }

    @Nested
    inner class ToolNaming {

        private val mockVectorSearch = mockk<VectorSearch>(relaxed = true)

        @Test
        fun `tools returns bare names`() {
            val rag = ToolishRag("docs", "Documentation", mockVectorSearch)

            val names = rag.tools().map { it.definition.name }

            assertTrue(names.isNotEmpty())
            assertFalse(names.any { it.startsWith("docs_") }, "tools() must return bare names; got: $names")
        }

        @Test
        fun `withReference applies prefix exactly once - no double-prefix`() {
            val rag = ToolishRag("docs", "Documentation", mockVectorSearch)

            // withReference passes tools() bare names through namingStrategy.
            val tools = safelyGetToolsFrom(ToolObject(rag.tools(), rag.namingStrategy))

            assertTrue(tools.isNotEmpty())
            assertTrue(tools.all { it.definition.name.startsWith("docs_") }, "All tools must be prefixed with docs_; got: ${tools.map { it.definition.name }}")
            assertFalse(tools.any { it.definition.name.startsWith("docs_docs_") }, "No tool must be double-prefixed; got: ${tools.map { it.definition.name }}")
        }
    }
}
