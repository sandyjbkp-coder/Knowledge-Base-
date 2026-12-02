package com.example.data

import android.content.Context
import com.example.R
import com.example.firebase.OperationType
import com.example.firebase.handleFirestoreError
import com.example.rag.DocumentProcessor
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

class KnowledgeRepository(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {
    constructor(context: Context) : this(
        FirebaseFirestore.getInstance(
            context.applicationContext.getString(R.string.firestore_database_id)
        )
    )

    private fun requireUserId(): String {
        return auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")
    }

    private fun documentsCol(uid: String) =
        db.collection("users").document(uid).collection("documents")

    private fun chunksCol(uid: String) =
        db.collection("users").document(uid).collection("chunks")

    private fun threadsCol(uid: String) =
        db.collection("users").document(uid).collection("threads")

    private fun messagesCol(uid: String, threadId: String) =
        threadsCol(uid).document(threadId).collection("messages")

    fun observeDocuments(userId: String): Flow<List<KnowledgeDocument>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Signed-in user mismatch." }
        val path = "users/$uid/documents"
        emitAll(
            documentsCol(uid)
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        KnowledgeDocument::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    handleFlowError(error, OperationType.LIST, path, uid)
                    throw error
                }
        )
    }

    fun observeChunks(userId: String): Flow<List<DocumentChunk>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Signed-in user mismatch." }
        val path = "users/$uid/chunks"
        emitAll(
            chunksCol(uid)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        DocumentChunk::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    handleFlowError(error, OperationType.LIST, path, uid)
                    throw error
                }
        )
    }

    fun observeThreads(userId: String): Flow<List<ChatThread>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Signed-in user mismatch." }
        val path = "users/$uid/threads"
        emitAll(
            threadsCol(uid)
                .orderBy("updatedAt", Query.Direction.DESCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        ChatThread::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    handleFlowError(error, OperationType.LIST, path, uid)
                    throw error
                }
        )
    }

    fun observeMessages(userId: String, threadId: String): Flow<List<ChatMessage>> = flow {
        val uid = requireUserId()
        check(uid == userId) { "Signed-in user mismatch." }
        require(threadId.isNotBlank()) { "Thread ID must not be blank" }
        val path = "users/$uid/threads/$threadId/messages"
        emitAll(
            messagesCol(uid, threadId)
                .orderBy("createdAt", Query.Direction.ASCENDING)
                .snapshots()
                .map { snapshot ->
                    snapshot.toObjects(
                        ChatMessage::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    handleFlowError(error, OperationType.LIST, path, uid)
                    throw error
                }
        )
    }

    suspend fun indexDocument(
        title: String,
        fileName: String,
        mimeType: String,
        rawContent: String,
        fileSizeBytes: Long
    ): Result<String> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/documents"
        return try {
            val uid = requireUserId()
            val cleanTitle = title.trim().take(160).ifEmpty { "Untitled Document" }
            val cleanFileName = fileName.trim().take(160).ifEmpty { "note.txt" }
            val cleanMime = mimeType.trim().take(80).ifEmpty { "text/plain" }
            val cleanContent = rawContent.trim().take(200_000)
            require(cleanContent.isNotEmpty()) { "Document content cannot be empty." }

            val chunkTexts = DocumentProcessor.chunkText(cleanContent)
            val preview = cleanContent.replace('\n', ' ').take(500)
            val wordCount = DocumentProcessor.countWords(cleanContent)

            val docRef = documentsCol(uid).document()
            docPath = docRef.path

            val batch = db.batch()
            val docPayload = mapOf(
                "userId" to uid,
                "title" to cleanTitle,
                "fileName" to cleanFileName,
                "mimeType" to cleanMime,
                "contentPreview" to preview,
                "rawContent" to cleanContent,
                "chunkCount" to chunkTexts.size.toLong(),
                "wordCount" to wordCount,
                "fileSizeBytes" to fileSizeBytes.coerceAtLeast(cleanContent.length.toLong()),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            batch.set(docRef, docPayload)

            chunkTexts.forEachIndexed { index, chunkText ->
                val boundedChunk = chunkText.take(4000)
                val tokenCount = DocumentProcessor.tokenize(boundedChunk).size.toLong()
                val chunkRef = chunksCol(uid).document()
                batch.set(
                    chunkRef,
                    mapOf(
                        "userId" to uid,
                        "documentId" to docRef.id,
                        "documentTitle" to cleanTitle,
                        "chunkIndex" to index.toLong(),
                        "content" to boundedChunk,
                        "tokenCount" to tokenCount.coerceIn(0L, 2000L),
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                )
            }

            batch.commit().await()
            Result.success(docRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, docPath)
            Result.failure(e)
        }
    }

    suspend fun deleteDocument(documentId: String): Result<Unit> {
        var docPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/documents/$documentId"
        return try {
            val uid = requireUserId()
            require(documentId.isNotBlank()) { "Document ID cannot be blank" }
            val docRef = documentsCol(uid).document(documentId)
            docPath = docRef.path

            val chunkSnap = chunksCol(uid)
                .whereEqualTo("documentId", documentId)
                .get()
                .await()

            val batch = db.batch()
            chunkSnap.documents.forEach { batch.delete(it.reference) }
            batch.delete(docRef)
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, docPath)
            Result.failure(e)
        }
    }

    suspend fun createThread(title: String): Result<String> {
        var threadPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/threads"
        return try {
            val uid = requireUserId()
            val cleanTitle = title.trim().take(160).ifEmpty { "New Research Thread" }
            val threadRef = threadsCol(uid).document()
            threadPath = threadRef.path

            threadRef.set(
                mapOf(
                    "userId" to uid,
                    "title" to cleanTitle,
                    "lastMessagePreview" to "",
                    "messageCount" to 0L,
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            ).await()
            Result.success(threadRef.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, threadPath)
            Result.failure(e)
        }
    }

    suspend fun deleteThread(threadId: String): Result<Unit> {
        var threadPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/threads/$threadId"
        return try {
            val uid = requireUserId()
            require(threadId.isNotBlank()) { "Thread ID cannot be blank" }
            val threadRef = threadsCol(uid).document(threadId)
            threadPath = threadRef.path

            val msgSnap = messagesCol(uid, threadId).get().await()
            val batch = db.batch()
            msgSnap.documents.forEach { batch.delete(it.reference) }
            batch.delete(threadRef)
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, threadPath)
            Result.failure(e)
        }
    }

    suspend fun appendMessage(
        threadId: String,
        role: String,
        content: String,
        verified: Boolean,
        sources: List<CitationSource>,
        newMessageCount: Long
    ): Result<Unit> {
        var msgPath = "users/${auth.currentUser?.uid ?: "unauthenticated"}/threads/$threadId/messages"
        return try {
            val uid = requireUserId()
            require(threadId.isNotBlank()) { "Thread ID cannot be blank" }
            val cleanRole = if (role == "user") "user" else "assistant"
            val cleanContent = content.trim().take(30_000).ifEmpty { " " }
            val boundedSources = sources.take(10).map { it.toFirestoreMap() }

            val threadRef = threadsCol(uid).document(threadId)
            val msgRef = messagesCol(uid, threadId).document()
            msgPath = msgRef.path

            val batch = db.batch()
            batch.set(
                msgRef,
                mapOf(
                    "userId" to uid,
                    "threadId" to threadId,
                    "role" to cleanRole,
                    "content" to cleanContent,
                    "verified" to verified,
                    "sources" to boundedSources,
                    "createdAt" to FieldValue.serverTimestamp()
                )
            )
            batch.update(
                threadRef,
                mapOf(
                    "lastMessagePreview" to cleanContent.replace('\n', ' ').take(300),
                    "messageCount" to newMessageCount.coerceIn(0L, 5000L),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
            )
            batch.commit().await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, msgPath)
            Result.failure(e)
        }
    }

    private fun handleFlowError(
        error: Throwable,
        operationType: OperationType,
        path: String,
        uid: String
    ) {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) return
        val exceptionToLog = firestoreError ?: (error as? Exception)
        if (exceptionToLog != null && auth.currentUser?.uid == uid) {
            handleFirestoreError(exceptionToLog, operationType, path)
        }
    }
}
