package com.example

import com.example.data.DocumentChunk
import com.example.rag.DocumentProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentProcessorTest {

    @Test
    fun chunkText_splitsLongDocumentWithOverlap() {
        val paragraph = "Local-first RAG pipelines compute TF-IDF vectors on device. ".repeat(25)
        val chunks = DocumentProcessor.chunkText(paragraph, maxChunkChars = 300, overlapChars = 50)
        assertTrue("Expected multiple chunks", chunks.size >= 3)
        assertTrue(chunks.all { it.length <= 300 })
    }

    @Test
    fun search_ranksRelevantChunkAboveThresholdAndRejectsIrrelevant() {
        val chunks = listOf(
            DocumentChunk(
                id = "c1",
                documentId = "d1",
                documentTitle = "FastAPI Guide",
                chunkIndex = 0,
                content = "FastAPI provides OAuth2 password login at /auth/token and semantic search at /query."
            ),
            DocumentChunk(
                id = "c2",
                documentId = "d2",
                documentTitle = "Baking Notes",
                chunkIndex = 0,
                content = "Sourdough starter requires flour, water, and warm fermentation overnight."
            )
        )

        val relevant = DocumentProcessor.search(
            query = "FastAPI OAuth2 semantic search",
            chunks = chunks,
            topK = 5,
            threshold = 0.30
        )
        assertTrue(relevant.isNotEmpty())
        assertEquals("c1", relevant.first().chunk.id)
        assertTrue(relevant.first().meetsThreshold)

        val unrelated = DocumentProcessor.search(
            query = "quantum entanglement photonics",
            chunks = chunks,
            topK = 5,
            threshold = 0.30
        )
        assertFalse(unrelated.any { it.meetsThreshold })
    }
}
