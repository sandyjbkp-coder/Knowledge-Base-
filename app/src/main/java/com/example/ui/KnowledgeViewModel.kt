package com.example.ui

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.ChatMessage
import com.example.data.ChatThread
import com.example.data.CitationSource
import com.example.data.DocumentChunk
import com.example.data.KnowledgeDocument
import com.example.data.KnowledgeRepository
import com.example.data.PreferencesRepository
import com.example.data.RagSettings
import com.example.data.SearchResult
import com.example.network.FastApiClientFactory
import com.example.rag.DocumentProcessor
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

sealed interface RagStreamState {
    data object Idle : RagStreamState
    data object Searching : RagStreamState
    data class Generating(val partialText: String, val sources: List<CitationSource>) : RagStreamState
    data class Error(val message: String) : RagStreamState
}

sealed interface FastApiHealthState {
    data object Idle : FastApiHealthState
    data object Checking : FastApiHealthState
    data class Connected(val status: String, val detail: String) : FastApiHealthState
    data class Failed(val message: String) : FastApiHealthState
}

@OptIn(ExperimentalCoroutinesApi::class)
class KnowledgeViewModel(
    private val repository: KnowledgeRepository,
    private val preferencesRepository: PreferencesRepository,
    private val currentUserId: String
) : ViewModel() {

    private companion object {
        const val TAG = "KnowledgeVM"
        const val STOP_TIMEOUT_MILLIS = 5000L
        const val MODEL_NAME = "gemini-3.8-flash"
        const val UNVERIFIED_FALLBACK = "verified source available nahi"
    }

    private val generativeModel by lazy {
        Firebase.ai.generativeModel(
            modelName = MODEL_NAME,
            generationConfig = generationConfig {
                temperature = 0.2f
                topP = 0.9f
            },
            systemInstruction = content {
                text(
                    "You are a precision Knowledge Base RAG assistant. Answer user questions " +
                        "strictly using the provided [Source N] context excerpts. " +
                        "Cite sources inline as [Source 1], [Source 2], etc. " +
                        "If the provided excerpts do not contain enough information to answer, " +
                        "state that clearly without inventing facts."
                )
            }
        )
    }

    val documentsState: StateFlow<UiState<List<KnowledgeDocument>>> =
        repository.observeDocuments(currentUserId)
            .map<List<KnowledgeDocument>, UiState<List<KnowledgeDocument>>> { UiState.Success(it) }
            .catch { error -> emit(unwrapFirestoreFlowError(error, "Failed to load documents")) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), UiState.Loading)

    val chunksState: StateFlow<List<DocumentChunk>> =
        repository.observeChunks(currentUserId)
            .catch { error ->
                val firestoreError = generateSequence(error) { it.cause }
                    .filterIsInstance<FirebaseFirestoreException>()
                    .firstOrNull()
                if (firestoreError == null && error is CancellationException) throw error
                Log.w(TAG, "Error observing chunks", firestoreError ?: error)
                emit(emptyList())
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), emptyList())

    val threadsState: StateFlow<UiState<List<ChatThread>>> =
        repository.observeThreads(currentUserId)
            .map<List<ChatThread>, UiState<List<ChatThread>>> { UiState.Success(it) }
            .catch { error -> emit(unwrapFirestoreFlowError(error, "Failed to load threads")) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), UiState.Loading)

    val settingsState: StateFlow<RagSettings> = preferencesRepository.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), RagSettings())

    private val _activeThreadId = MutableStateFlow<String?>(null)
    val activeThreadId: StateFlow<String?> = _activeThreadId.asStateFlow()

    val messagesState: StateFlow<UiState<List<ChatMessage>>> = _activeThreadId
        .flatMapLatest { threadId ->
            if (threadId.isNullOrBlank()) {
                flowOf(UiState.Success(emptyList()))
            } else {
                repository.observeMessages(currentUserId, threadId)
                    .map<List<ChatMessage>, UiState<List<ChatMessage>>> { UiState.Success(it) }
                    .catch { error -> emit(unwrapFirestoreFlowError(error, "Failed to load messages")) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), UiState.Success(emptyList()))

    private val _ragStreamState = MutableStateFlow<RagStreamState>(RagStreamState.Idle)
    val ragStreamState: StateFlow<RagStreamState> = _ragStreamState.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchResults = MutableStateFlow<List<SearchResult>>(emptyList())
    val searchResults: StateFlow<List<SearchResult>> = _searchResults.asStateFlow()

    private val _actionBanner = MutableStateFlow<String?>(null)
    val actionBanner: StateFlow<String?> = _actionBanner.asStateFlow()

    private val _isIndexing = MutableStateFlow(false)
    val isIndexing: StateFlow<Boolean> = _isIndexing.asStateFlow()

    private val _fastApiHealthState = MutableStateFlow<FastApiHealthState>(FastApiHealthState.Idle)
    val fastApiHealthState: StateFlow<FastApiHealthState> = _fastApiHealthState.asStateFlow()

    fun selectThread(threadId: String?) {
        _activeThreadId.value = threadId
        _ragStreamState.value = RagStreamState.Idle
    }

    fun startNewThread() {
        _activeThreadId.value = null
        _ragStreamState.value = RagStreamState.Idle
    }

    fun createAndSelectThread(title: String) {
        viewModelScope.launch {
            val result = repository.createThread(title)
            result.onSuccess { newId ->
                _activeThreadId.value = newId
            }.onFailure { err ->
                _actionBanner.value = err.localizedMessage ?: "Failed to create thread."
            }
        }
    }

    fun deleteThread(threadId: String) {
        viewModelScope.launch {
            val result = repository.deleteThread(threadId)
            result.onSuccess {
                if (_activeThreadId.value == threadId) {
                    _activeThreadId.value = null
                }
            }.onFailure { err ->
                _actionBanner.value = err.localizedMessage ?: "Failed to delete thread."
            }
        }
    }

    fun indexDocument(
        title: String,
        fileName: String,
        mimeType: String,
        content: String,
        fileSizeBytes: Long
    ) {
        viewModelScope.launch {
            _isIndexing.value = true
            val result = repository.indexDocument(title, fileName, mimeType, content, fileSizeBytes)
            _isIndexing.value = false
            result.onSuccess {
                _actionBanner.value = "Indexed \"$title\" into local TF-IDF knowledge base."
            }.onFailure { err ->
                _actionBanner.value = err.localizedMessage ?: "Failed to index document."
            }
        }
    }

    fun deleteDocument(documentId: String, title: String) {
        viewModelScope.launch {
            val result = repository.deleteDocument(documentId)
            result.onSuccess {
                _actionBanner.value = "Removed \"$title\" and its chunks."
                if (_searchQuery.value.isNotBlank()) {
                    runSemanticSearch(_searchQuery.value)
                }
            }.onFailure { err ->
                _actionBanner.value = err.localizedMessage ?: "Failed to delete document."
            }
        }
    }

    fun runSemanticSearch(query: String) {
        _searchQuery.value = query
        if (query.isBlank()) {
            _searchResults.value = emptyList()
            return
        }
        val settings = settingsState.value
        val chunks = chunksState.value
        _searchResults.value = DocumentProcessor.search(
            query = query,
            chunks = chunks,
            topK = settings.topK,
            threshold = settings.similarityThreshold
        )
    }

    fun askQuestion(question: String) {
        val cleanQuestion = question.trim()
        if (cleanQuestion.isEmpty()) return

        viewModelScope.launch {
            _ragStreamState.value = RagStreamState.Searching
            try {
                var threadId = _activeThreadId.value
                val existingCount = if (threadId != null) {
                    (threadsState.value as? UiState.Success)?.data
                        ?.firstOrNull { it.id == threadId }
                        ?.messageCount ?: 0L
                } else 0L

                if (threadId.isNullOrBlank()) {
                    val threadTitle = cleanQuestion.take(56).ifEmpty { "Knowledge Q&A" }
                    threadId = repository.createThread(threadTitle).getOrThrow()
                    _activeThreadId.value = threadId
                }

                repository.appendMessage(
                    threadId = threadId,
                    role = "user",
                    content = cleanQuestion,
                    verified = true,
                    sources = emptyList(),
                    newMessageCount = existingCount + 1L
                ).getOrThrow()

                val settings = settingsState.value
                val chunks = chunksState.value
                val ranked = DocumentProcessor.search(
                    query = cleanQuestion,
                    chunks = chunks,
                    topK = settings.topK,
                    threshold = settings.similarityThreshold
                )
                val verifiedHits = ranked.filter { it.meetsThreshold }

                if (verifiedHits.isEmpty()) {
                    repository.appendMessage(
                        threadId = threadId,
                        role = "assistant",
                        content = UNVERIFIED_FALLBACK,
                        verified = false,
                        sources = emptyList(),
                        newMessageCount = existingCount + 2L
                    ).getOrThrow()
                    _ragStreamState.value = RagStreamState.Idle
                    return@launch
                }

                val citations = verifiedHits.map { hit ->
                    CitationSource(
                        documentId = hit.chunk.documentId,
                        documentTitle = hit.chunk.documentTitle,
                        chunkIndex = hit.chunk.chunkIndex,
                        score = hit.score,
                        excerpt = hit.chunk.content.take(450)
                    )
                }

                val contextBlock = buildString {
                    verifiedHits.forEachIndexed { idx, hit ->
                        append("[Source ${idx + 1}: ${hit.chunk.documentTitle} | Chunk #${hit.chunk.chunkIndex + 1} | Similarity ${"%.2f".format(hit.score)}]\n")
                        append(hit.chunk.content)
                        append("\n\n")
                    }
                }

                val prompt = """
                    |Context excerpts from the user's local knowledge base:
                    |$contextBlock
                    |Question: $cleanQuestion
                    |
                    |Instructions: Answer concisely and accurately using ONLY the context excerpts above. Cite each claim with [Source N].
                """.trimMargin()

                val accumulated = StringBuilder()
                _ragStreamState.value = RagStreamState.Generating("", citations)

                withTimeout(60_000L) {
                    generativeModel.generateContentStream(prompt).collect { chunk ->
                        val textPart = chunk.text.orEmpty()
                        if (textPart.isNotEmpty()) {
                            accumulated.append(textPart)
                            _ragStreamState.value = RagStreamState.Generating(
                                partialText = accumulated.toString(),
                                sources = citations
                            )
                        }
                    }
                }

                val finalAnswer = accumulated.toString().trim()
                if (finalAnswer.isEmpty()) {
                    _ragStreamState.value = RagStreamState.Error("Gemini returned an empty response.")
                    return@launch
                }

                repository.appendMessage(
                    threadId = threadId,
                    role = "assistant",
                    content = finalAnswer,
                    verified = true,
                    sources = citations,
                    newMessageCount = existingCount + 2L
                ).getOrThrow()

                _ragStreamState.value = RagStreamState.Idle
            } catch (e: TimeoutCancellationException) {
                Log.e(TAG, "RAG generation timed out", e)
                _ragStreamState.value = RagStreamState.Error("Gemini request timed out after 60 seconds. Please retry.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "RAG question failed", e)
                _ragStreamState.value = RagStreamState.Error(
                    e.localizedMessage ?: "Failed to generate grounded answer."
                )
            }
        }
    }

    fun updateThreshold(value: Double) {
        viewModelScope.launch {
            preferencesRepository.updateThreshold(value)
            if (_searchQuery.value.isNotBlank()) {
                runSemanticSearch(_searchQuery.value)
            }
        }
    }

    fun updateTopK(value: Int) {
        viewModelScope.launch {
            preferencesRepository.updateTopK(value)
            if (_searchQuery.value.isNotBlank()) {
                runSemanticSearch(_searchQuery.value)
            }
        }
    }

    fun updateFastApiConfig(baseUrl: String, enabled: Boolean) {
        viewModelScope.launch {
            preferencesRepository.updateFastApiConfig(baseUrl, enabled)
        }
    }

    fun checkFastApiHealth(baseUrl: String) {
        viewModelScope.launch {
            _fastApiHealthState.value = FastApiHealthState.Checking
            try {
                val service = FastApiClientFactory.create(baseUrl)
                val response = withTimeout(10_000L) { service.health() }
                _fastApiHealthState.value = FastApiHealthState.Connected(
                    status = response.status,
                    detail = listOfNotNull(response.database, response.version).joinToString(" • ")
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "FastAPI health check failed", e)
                _fastApiHealthState.value = FastApiHealthState.Failed(
                    e.localizedMessage ?: "Could not reach FastAPI server."
                )
            }
        }
    }

    fun clearBanner() {
        _actionBanner.value = null
    }

    fun clearRagError() {
        if (_ragStreamState.value is RagStreamState.Error) {
            _ragStreamState.value = RagStreamState.Idle
        }
    }

    private fun <T> unwrapFirestoreFlowError(error: Throwable, fallback: String): UiState<T> {
        val firestoreError = generateSequence(error) { it.cause }
            .filterIsInstance<FirebaseFirestoreException>()
            .firstOrNull()
        if (firestoreError == null && error is CancellationException) throw error
        val rootError = firestoreError ?: error
        Log.w(TAG, fallback, rootError)
        return UiState.Error(rootError.message ?: fallback)
    }
}
