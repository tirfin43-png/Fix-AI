package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.FixHistoryItem
import com.example.model.FixMode
import com.example.model.FixSettings
import com.example.model.GeminiModelInfo
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "fix_ai_prefs")

class FixPreferencesRepository(private val context: Context) {

    private object Keys {
        val MODE = stringPreferencesKey("selected_mode")
        val SELECTED_MODEL_ID = stringPreferencesKey("selected_model_id")
        val AVAILABLE_MODELS_JSON = stringPreferencesKey("available_models_json")
        val CONFIRM_BEFORE_REPLACE = booleanPreferencesKey("confirm_before_replace")
        val PRESERVE_LANGUAGE = booleanPreferencesKey("preserve_language")
        val CUSTOM_RULE = stringPreferencesKey("custom_rule")
        val HISTORY_JSON = stringPreferencesKey("history_json")
    }

    val settingsFlow: Flow<FixSettings> = context.dataStore.data.map { prefs ->
        FixSettings(
            mode = FixMode.fromId(prefs[Keys.MODE]),
            selectedModelId = prefs[Keys.SELECTED_MODEL_ID].orEmpty(),
            confirmBeforeReplace = prefs[Keys.CONFIRM_BEFORE_REPLACE] ?: false,
            preserveLanguage = prefs[Keys.PRESERVE_LANGUAGE] ?: true,
            customRule = prefs[Keys.CUSTOM_RULE].orEmpty()
        )
    }

    val availableModelsFlow: Flow<List<GeminiModelInfo>> = context.dataStore.data.map { prefs ->
        parseModels(prefs[Keys.AVAILABLE_MODELS_JSON].orEmpty())
    }

    val historyFlow: Flow<List<FixHistoryItem>> = context.dataStore.data.map { prefs ->
        parseHistory(prefs[Keys.HISTORY_JSON].orEmpty())
    }

    suspend fun setMode(mode: FixMode) {
        context.dataStore.edit { prefs ->
            prefs[Keys.MODE] = mode.id
        }
    }

    suspend fun setSelectedModelId(modelId: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SELECTED_MODEL_ID] = modelId.trim()
        }
    }

    suspend fun saveAvailableModels(models: List<GeminiModelInfo>) {
        context.dataStore.edit { prefs ->
            prefs[Keys.AVAILABLE_MODELS_JSON] = serializeModels(models)
            val currentSelected = prefs[Keys.SELECTED_MODEL_ID].orEmpty()
            val stillAvailable = models.any { it.id == currentSelected }
            if (!stillAvailable && models.isNotEmpty()) {
                prefs[Keys.SELECTED_MODEL_ID] = pickRecommendedModelId(models)
            }
        }
    }

    suspend fun clearAvailableModels() {
        context.dataStore.edit { prefs ->
            prefs.remove(Keys.AVAILABLE_MODELS_JSON)
            prefs.remove(Keys.SELECTED_MODEL_ID)
        }
    }

    suspend fun setConfirmBeforeReplace(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.CONFIRM_BEFORE_REPLACE] = enabled
        }
    }

    suspend fun setPreserveLanguage(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.PRESERVE_LANGUAGE] = enabled
        }
    }

    suspend fun setCustomRule(rule: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.CUSTOM_RULE] = rule.trim()
        }
    }

    suspend fun addHistoryItem(original: String, corrected: String, mode: FixMode) {
        if (original.isBlank() || corrected.isBlank()) return
        context.dataStore.edit { prefs ->
            val current = parseHistory(prefs[Keys.HISTORY_JSON].orEmpty()).toMutableList()
            val newItem = FixHistoryItem(
                id = UUID.randomUUID().toString(),
                original = original,
                corrected = corrected,
                mode = mode,
                timestampMillis = System.currentTimeMillis()
            )
            current.add(0, newItem)
            val trimmed = current.take(15)
            prefs[Keys.HISTORY_JSON] = serializeHistory(trimmed)
        }
    }

    suspend fun clearHistory() {
        context.dataStore.edit { prefs ->
            prefs.remove(Keys.HISTORY_JSON)
        }
    }

    private fun pickRecommendedModelId(models: List<GeminiModelInfo>): String {
        val preferredOrder = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-4-hydrogen",
            "gemini-3-flash-preview",
            "gemini-3-flash",
            "gemini-2.5-flash"
        )
        for (preferred in preferredOrder) {
            models.firstOrNull { it.id == preferred }?.let { return it.id }
        }
        return models.firstOrNull { it.id.contains("flash", ignoreCase = true) }?.id
            ?: models.first().id
    }

    private fun parseModels(raw: String): List<GeminiModelInfo> {
        if (raw.isBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val id = obj.optString("id", "")
                    if (id.isNotBlank()) {
                        add(
                            GeminiModelInfo(
                                id = id,
                                displayName = obj.optString("displayName", id),
                                description = obj.optString("description", "")
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun serializeModels(models: List<GeminiModelInfo>): String {
        val array = JSONArray()
        models.forEach { model ->
            val obj = JSONObject().apply {
                put("id", model.id)
                put("displayName", model.displayName)
                put("description", model.description)
            }
            array.put(obj)
        }
        return array.toString()
    }

    private fun parseHistory(raw: String): List<FixHistoryItem> {
        if (raw.isBlank()) return emptyList()
        return try {
            val array = JSONArray(raw)
            buildList {
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    add(
                        FixHistoryItem(
                            id = obj.optString("id", i.toString()),
                            original = obj.optString("original", ""),
                            corrected = obj.optString("corrected", ""),
                            mode = FixMode.fromId(obj.optString("mode")),
                            timestampMillis = obj.optLong("ts", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun serializeHistory(items: List<FixHistoryItem>): String {
        val array = JSONArray()
        items.forEach { item ->
            val obj = JSONObject().apply {
                put("id", item.id)
                put("original", item.original)
                put("corrected", item.corrected)
                put("mode", item.mode.id)
                put("ts", item.timestampMillis)
            }
            array.put(obj)
        }
        return array.toString()
    }
}
