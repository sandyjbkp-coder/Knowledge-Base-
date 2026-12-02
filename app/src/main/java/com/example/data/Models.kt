package com.example.data

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class KnowledgeDocument(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val fileName: String = "",
    val mimeType: String = "text/plain",
    val contentPreview: String = "",
    val rawContent: String = "",
    val chunkCount: Long = 0L,
    val wordCount: Long = 0L,
    val fileSizeBytes: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class DocumentChunk(
    @DocumentId val id: String = "",
    val userId: String = "",
    val documentId: String = "",
    val documentTitle: String = "",
    val chunkIndex: Long = 0L,
    val content: String = "",
    val tokenCount: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class CitationSource(
    val documentId: String = "",
    val documentTitle: String = "",
    val chunkIndex: Long = 0L,
    val score: Double = 0.0,
    val excerpt: String = ""
) {
    fun toFirestoreMap(): Map<String, Any> = mapOf(
        "documentId" to documentId,
        "documentTitle" to documentTitle,
        "chunkIndex" to chunkIndex,
        "score" to score,
        "excerpt" to excerpt
    )
}

@Keep
@IgnoreExtraProperties
data class ChatThread(
    @DocumentId val id: String = "",
    val userId: String = "",
    val title: String = "",
    val lastMessagePreview: String = "",
    val messageCount: Long = 0L,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class ChatMessage(
    @DocumentId val id: String = "",
    val userId: String = "",
    val threadId: String = "",
    val role: String = "user",
    val content: String = "",
    val verified: Boolean = false,
    val sources: List<CitationSource> = emptyList(),
    @ServerTimestamp val createdAt: Timestamp? = null
)

data class SearchResult(
    val chunk: DocumentChunk,
    val score: Double,
    val matchedTerms: List<String>,
    val meetsThreshold: Boolean
)
