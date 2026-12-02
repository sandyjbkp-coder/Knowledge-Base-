package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "kb_preferences")

data class RagSettings(
    val similarityThreshold: Double = 0.30,
    val topK: Int = 5,
    val fastApiBaseUrl: String = "http://10.0.2.2:8000",
    val fastApiEnabled: Boolean = false
)

class PreferencesRepository(private val context: Context) {

    private object Keys {
        val SIMILARITY_THRESHOLD = doublePreferencesKey("similarity_threshold")
        val TOP_K = intPreferencesKey("top_k")
        val FASTAPI_BASE_URL = stringPreferencesKey("fastapi_base_url")
        val FASTAPI_ENABLED = booleanPreferencesKey("fastapi_enabled")
    }

    val settings: Flow<RagSettings> = context.dataStore.data.map { prefs ->
        RagSettings(
            similarityThreshold = (prefs[Keys.SIMILARITY_THRESHOLD] ?: 0.30).coerceIn(0.05, 0.90),
            topK = (prefs[Keys.TOP_K] ?: 5).coerceIn(1, 10),
            fastApiBaseUrl = prefs[Keys.FASTAPI_BASE_URL] ?: "http://10.0.2.2:8000",
            fastApiEnabled = prefs[Keys.FASTAPI_ENABLED] ?: false
        )
    }

    suspend fun updateThreshold(value: Double) {
        context.dataStore.edit { it[Keys.SIMILARITY_THRESHOLD] = value.coerceIn(0.05, 0.90) }
    }

    suspend fun updateTopK(value: Int) {
        context.dataStore.edit { it[Keys.TOP_K] = value.coerceIn(1, 10) }
    }

    suspend fun updateFastApiConfig(baseUrl: String, enabled: Boolean) {
        context.dataStore.edit {
            it[Keys.FASTAPI_BASE_URL] = baseUrl.trim().ifEmpty { "http://10.0.2.2:8000" }
            it[Keys.FASTAPI_ENABLED] = enabled
        }
    }
}
