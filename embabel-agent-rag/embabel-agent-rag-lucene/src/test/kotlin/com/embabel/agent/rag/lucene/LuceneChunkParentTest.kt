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
package com.embabel.agent.rag.lucene

import com.embabel.agent.rag.ingestion.ContentChunker
import com.embabel.agent.rag.model.Chunk
import com.embabel.agent.rag.model.LeafSection
import com.embabel.agent.rag.model.MaterializedDocument
import com.embabel.agent.rag.service.RagRequest
import org.apache.lucene.document.Document
import org.apache.lucene.document.Field
import org.apache.lucene.document.StringField
import org.apache.lucene.document.TextField
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class LuceneChunkParentTest : LuceneSearchOperationsTestBase() {

    @Test
    fun `text vector and hybrid search preserve chunk parentId`() {
        val doc = MaterializedDocument(
            id = "doc-1",
            uri = "https://example.com/doc",
            title = "Test Doc",
            children = listOf(
                LeafSection(
                    id = "sec-1",
                    title = "Alpha",
                    text = "Unique lucene parent preservation content for section alpha",
                    parentId = "doc-1",
                ),
            ),
        )
        val chunkIds = ragServiceWithEmbedding.writeAndChunkDocument(doc)
        val expectedParents = ragServiceWithEmbedding.findAllChunksById(chunkIds).associate { it.id to it.parentId }

        val request = RagRequest.query("lucene parent preservation")
            .withSimilarityThreshold(0.0)
            .withTopK(5)

        val textResults = ragServiceWithEmbedding.textSearch(request, Chunk::class.java)
        assertTrue(textResults.isNotEmpty())
        textResults.forEach { result ->
            assertEquals(expectedParents[result.match.id], result.match.parentId)
            assertFalse(result.match.parentId == result.match.id)
            assertFalse(result.match.metadata.containsKey(LuceneFields.PARENT_ID_FIELD))
        }

        val vectorResults = ragServiceWithEmbedding.vectorSearch(request, Chunk::class.java)
        assertTrue(vectorResults.isNotEmpty())
        vectorResults.forEach { result ->
            assertEquals(expectedParents[result.match.id], result.match.parentId)
            assertFalse(result.match.parentId == result.match.id)
            assertFalse(result.match.metadata.containsKey(LuceneFields.PARENT_ID_FIELD))
        }

        val hybridResults = ragServiceWithEmbedding.hybridSearch(request).results
        assertTrue(hybridResults.isNotEmpty())
        hybridResults.forEach { result ->
            assertEquals(expectedParents[result.match.id], result.match.parentId)
            assertFalse(result.match.parentId == result.match.id)
            assertFalse(result.match.metadata.containsKey(LuceneFields.PARENT_ID_FIELD))
        }
    }

    @Test
    fun `updateKeywords preserves chunk parentId in index`() {
        val doc = MaterializedDocument(
            id = "doc-2",
            uri = "https://example.com/doc2",
            title = "Keywords Doc",
            children = listOf(
                LeafSection(
                    id = "sec-kw",
                    title = "Keywords Section",
                    text = "Keyword update persistence check for lucene chunks",
                    parentId = "doc-2",
                ),
            ),
        )
        val chunkIds = ragService.writeAndChunkDocument(doc)
        assertTrue(chunkIds.isNotEmpty())
        val expectedParents = ragService.findAllChunksById(chunkIds).associate { it.id to it.parentId }

        ragService.updateKeywords(chunkIds.associateWith { listOf("lucene", "keywords") })

        val request = RagRequest.query("Keyword update persistence")
            .withSimilarityThreshold(0.0)
            .withTopK(5)
        val results = ragService.textSearch(request, Chunk::class.java)
        assertTrue(results.isNotEmpty())
        results.forEach { result ->
            assertEquals(expectedParents[result.match.id], result.match.parentId)
            assertFalse(result.match.parentId == result.match.id)
            assertFalse(result.match.metadata.containsKey(LuceneFields.PARENT_ID_FIELD))
        }
    }

    @Test
    fun `deleteRootAndDescendants removes chunks after restart when sections have their own uri`(@TempDir tempDir: Path) {
        val doc = MaterializedDocument(
            id = "doc-restart",
            uri = "https://example.com/restart",
            title = "Restart Doc",
            children = listOf(
                LeafSection(
                    id = "sec-r1",
                    uri = "https://example.com/restart#sec-r1",
                    title = "One",
                    text = "Unique restart deletion content in section one. ".repeat(30),
                    parentId = "doc-restart",
                ),
                LeafSection(
                    id = "sec-r2",
                    uri = "https://example.com/restart#sec-r2",
                    title = "Two",
                    text = "Unique restart deletion content in section two. ".repeat(30),
                    parentId = "doc-restart",
                ),
            ),
        )

        val chunkIds = LuceneSearchOperations(name = "restart-test", indexPath = tempDir).use { store ->
            store.writeAndChunkDocument(doc)
        }
        assertTrue(chunkIds.isNotEmpty())

        LuceneSearchOperations(name = "restart-test", indexPath = tempDir).use { reopened ->
            val deleted = reopened.deleteRootAndDescendants(doc.uri)
            assertEquals(1 + 2 + chunkIds.size, deleted?.deletedCount)
            val request = RagRequest.query("restart deletion content")
                .withSimilarityThreshold(0.0)
                .withTopK(10)
            assertTrue(reopened.textSearch(request, Chunk::class.java).isEmpty())
        }
    }

    @Test
    fun `mapper falls back to leaf_section_id then container_section_id then id for legacy index documents`() {
        val withLeaf = Document().apply {
            add(StringField(LuceneFields.ID_FIELD, "chunk-1", Field.Store.YES))
            add(TextField(LuceneFields.CONTENT_FIELD, "text", Field.Store.YES))
            add(StringField(ContentChunker.LEAF_SECTION_ID, "leaf-1", Field.Store.YES))
            add(StringField(ContentChunker.CONTAINER_SECTION_ID, "container-1", Field.Store.YES))
        }
        assertEquals("leaf-1", LuceneDocumentMapper.createChunkFromLuceneDocument(withLeaf).parentId)

        val withContainerOnly = Document().apply {
            add(StringField(LuceneFields.ID_FIELD, "chunk-2", Field.Store.YES))
            add(TextField(LuceneFields.CONTENT_FIELD, "text", Field.Store.YES))
            add(StringField(ContentChunker.CONTAINER_SECTION_ID, "container-2", Field.Store.YES))
        }
        assertEquals("container-2", LuceneDocumentMapper.createChunkFromLuceneDocument(withContainerOnly).parentId)

        val withNeither = Document().apply {
            add(StringField(LuceneFields.ID_FIELD, "chunk-3", Field.Store.YES))
            add(TextField(LuceneFields.CONTENT_FIELD, "text", Field.Store.YES))
        }
        assertEquals("chunk-3", LuceneDocumentMapper.createChunkFromLuceneDocument(withNeither).parentId)
    }
}
