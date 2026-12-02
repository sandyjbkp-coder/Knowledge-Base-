package com.example.rag

import com.example.data.DocumentChunk
import com.example.data.SearchResult
import kotlin.math.ln
import kotlin.math.sqrt

object DocumentProcessor {

    private val STOP_WORDS = setOf(
        "a", "an", "and", "are", "as", "at", "be", "but", "by", "for", "from",
        "has", "have", "he", "in", "is", "it", "its", "of", "on", "or", "that",
        "the", "to", "was", "were", "will", "with", "this", "these", "those",
        "you", "your", "we", "our", "they", "their", "what", "which", "who",
        "how", "when", "where", "why", "can", "could", "would", "should", "do",
        "does", "did", "not", "no", "yes", "if", "then", "than", "so", "such"
    )

    fun chunkText(
        rawText: String,
        maxChunkChars: Int = 550,
        overlapChars: Int = 90,
        maxChunks: Int = 250
    ): List<String> {
        val normalized = rawText
            .replace("\r\n", "\n")
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
        if (normalized.isEmpty()) return emptyList()
        if (normalized.length <= maxChunkChars) return listOf(normalized)

        val chunks = mutableListOf<String>()
        var start = 0
        while (start < normalized.length && chunks.size < maxChunks) {
            val rawEnd = (start + maxChunkChars).coerceAtMost(normalized.length)
            var end = rawEnd

            if (rawEnd < normalized.length) {
                val window = normalized.substring(start, rawEnd)
                val paragraphBreak = window.lastIndexOf("\n\n")
                val sentenceBreak = maxOf(
                    window.lastIndexOf(". "),
                    window.lastIndexOf(".\n"),
                    window.lastIndexOf("? "),
                    window.lastIndexOf("! ")
                )
                val wordBreak = window.lastIndexOf(' ')

                end = when {
                    paragraphBreak >= maxChunkChars / 2 -> start + paragraphBreak + 2
                    sentenceBreak >= maxChunkChars / 2 -> start + sentenceBreak + 1
                    wordBreak >= maxChunkChars / 3 -> start + wordBreak
                    else -> rawEnd
                }
            }

            val slice = normalized.substring(start, end).trim()
            if (slice.isNotEmpty()) {
                chunks.add(slice)
            }
            if (end >= normalized.length) break
            val nextStart = (end - overlapChars).coerceAtLeast(start + 1)
            start = nextStart
        }
        return chunks
    }

    fun countWords(text: String): Long {
        if (text.isBlank()) return 0L
        return text.trim().split(Regex("\\s+")).count { it.isNotBlank() }.toLong()
    }

    fun tokenize(text: String): List<String> {
        val rawTokens = text.lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 2 }
        val filtered = rawTokens.filterNot { it in STOP_WORDS }
        return filtered.ifEmpty { rawTokens }
    }

    fun search(
        query: String,
        chunks: List<DocumentChunk>,
        topK: Int = 5,
        threshold: Double = 0.30
    ): List<SearchResult> {
        val queryTokens = tokenize(query)
        if (queryTokens.isEmpty() || chunks.isEmpty()) return emptyList()

        val chunkTokensList = chunks.map { tokenize(it.content + " " + it.documentTitle) }
        val totalDocs = chunks.size.toDouble()

        val docFrequency = HashMap<String, Int>()
        for (tokens in chunkTokensList) {
            for (term in tokens.toSet()) {
                docFrequency[term] = (docFrequency[term] ?: 0) + 1
            }
        }

        fun idf(term: String): Double {
            val df = docFrequency[term] ?: 0
            return ln((totalDocs + 1.0) / (df + 1.0)) + 1.0
        }

        fun buildVector(tokens: List<String>): Pair<Map<String, Double>, Double> {
            val counts = HashMap<String, Int>()
            for (token in tokens) {
                counts[token] = (counts[token] ?: 0) + 1
            }
            val vec = HashMap<String, Double>(counts.size)
            var sumSq = 0.0
            for ((term, count) in counts) {
                val tf = 1.0 + ln(count.toDouble())
                val weight = tf * idf(term)
                vec[term] = weight
                sumSq += weight * weight
            }
            return vec to sqrt(sumSq)
        }

        val (queryVec, queryNorm) = buildVector(queryTokens)
        if (queryNorm == 0.0) return emptyList()

        val queryTermSet = queryTokens.toSet()

        return chunks.mapIndexedNotNull { idx, chunk ->
            val chunkTokens = chunkTokensList[idx]
            if (chunkTokens.isEmpty()) return@mapIndexedNotNull null
            val (docVec, docNorm) = buildVector(chunkTokens)
            if (docNorm == 0.0) return@mapIndexedNotNull null

            var dot = 0.0
            val matched = mutableListOf<String>()
            for ((term, qWeight) in queryVec) {
                val dWeight = docVec[term]
                if (dWeight != null) {
                    dot += qWeight * dWeight
                    if (term in queryTermSet) matched.add(term)
                }
            }
            val score = (dot / (queryNorm * docNorm)).coerceIn(0.0, 1.0)
            SearchResult(
                chunk = chunk,
                score = score,
                matchedTerms = matched.sorted(),
                meetsThreshold = score >= threshold
            )
        }
            .sortedByDescending { it.score }
            .take(topK.coerceAtLeast(1))
    }
}
